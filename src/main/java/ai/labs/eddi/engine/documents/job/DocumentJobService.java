/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentNotFoundException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Requests, cancels and reports {@link DocumentJob}s, and guards every write a
 * runner makes to one.
 * <p>
 * <b>Requests</b> are idempotent: the same work (owner, root, stages, config
 * hash) returns the job that exists, whatever its state, except that a FAILED
 * or CANCELLED job is put back in the queue. A new job is refused — with the
 * limit named — when the user's or the deployment's queue is full, when the
 * user's processing is restricted, or when the root does not exist.
 * <p>
 * <b>Every write a runner makes</b> ({@link #heartbeat}, {@link #finish}) first
 * re-checks that the root still exists and that the user the job acts as is not
 * restricted (GDPR Art. 18); if either fails the job is CANCELLED and the
 * runner told to stop. An erased user's jobs are cancelled and deleted by
 * {@link DocumentJobGdprParticipant}, so a runner's next write finds nothing to
 * write to. When the check itself cannot be made (the attachment store or the
 * restriction flag unreadable), nothing is cancelled: the write is withheld and
 * the job is left to the sweeper's staleness rule.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobService {

    private static final Logger LOGGER = Logger.getLogger(DocumentJobService.class);

    /** The longest root reference a job accepts (the column width). */
    static final int MAX_REF_LENGTH = 255;
    /** The most jobs {@link #statusOfRoot} returns. */
    static final int MAX_STATUS = 50;

    /** Why a request was refused. */
    public enum Refusal {
        /** The request was malformed (no owner, root, stage or config hash). */
        INVALID,
        /** The user's processing is restricted (GDPR Art. 18). */
        PROCESSING_RESTRICTED,
        /** The root does not exist, or its owner cannot read it. */
        ROOT_NOT_FOUND,
        /** {@code eddi.documents.processing.max-queued-per-user} reached. */
        QUEUED_PER_USER,
        /** {@code eddi.documents.processing.max-queued} reached. */
        QUEUED_DEPLOYMENT,
        /**
         * The job store, the attachment store or the restriction flag could not be
         * read.
         */
        UNAVAILABLE
    }

    /** What the sweeper and a runner may do with a job now. */
    public enum Allowance {
        ALLOWED,
        /** The root is gone (deleted, or a library document removed): cancel. */
        ROOT_GONE,
        /** The user the job acts as is restricted: cancel. */
        RESTRICTED,
        /** Could not tell: leave the job alone and write nothing. */
        UNKNOWN
    }

    /**
     * A request for background work on one root.
     *
     * @param ownerScope
     *            the scope of the root's owner
     * @param ownerKey
     *            the root's owner key
     * @param rootRef
     *            the root
     * @param stages
     *            the stages to run
     * @param configHash
     *            a hash of the configuration the outputs depend on
     * @param actingAs
     *            the owner snapshot the job acts as
     * @param requestedBy
     *            the user asking, if any
     */
    public record Request(OwnerScope ownerScope, String ownerKey, String rootRef, Collection<Stage> stages, String configHash,
            ActingAs actingAs, String requestedBy) {
    }

    /**
     * The answer to {@link #request}.
     *
     * @param job
     *            the job (new, existing or re-queued); null when refused
     * @param refusal
     *            why not; null when accepted
     * @param message
     *            one sentence naming the limit; null when accepted
     */
    public record RequestResult(DocumentJob job, Refusal refusal, String message) {

        public boolean accepted() {
            return job != null;
        }

        static RequestResult refused(Refusal refusal, String message) {
            return new RequestResult(null, refusal, message);
        }
    }

    private final IDocumentJobStore store;
    private final Instance<IAttachmentStore> attachmentStore;
    private final GdprComplianceService gdpr;
    private final Supplier<DocumentJobLimits> limits;
    private final DocumentJobMetrics metrics;
    private final DocumentJobSweeperSchedule schedule;
    private final Clock clock;
    /** Null: no nudge, the next sweep starts a queued job. */
    private final Event<DocumentJobRequested> requested;

    @Inject
    public DocumentJobService(IDocumentJobStore store, Instance<IAttachmentStore> attachmentStore, GdprComplianceService gdpr,
            DocumentSettings settings, DocumentJobMetrics metrics, DocumentJobSweeperSchedule schedule, Event<DocumentJobRequested> requested) {
        this(store, attachmentStore, gdpr, settings::jobLimits, metrics, schedule, Clock.systemUTC(), requested);
    }

    /** Explicit limits and clock, without the nudge (tests). */
    public DocumentJobService(IDocumentJobStore store, Instance<IAttachmentStore> attachmentStore, GdprComplianceService gdpr,
            Supplier<DocumentJobLimits> limits, DocumentJobMetrics metrics, DocumentJobSweeperSchedule schedule, Clock clock) {
        this(store, attachmentStore, gdpr, limits, metrics, schedule, clock, null);
    }

    /** Explicit limits, clock and nudge (tests). */
    public DocumentJobService(IDocumentJobStore store, Instance<IAttachmentStore> attachmentStore, GdprComplianceService gdpr,
            Supplier<DocumentJobLimits> limits, DocumentJobMetrics metrics, DocumentJobSweeperSchedule schedule, Clock clock,
            Event<DocumentJobRequested> requested) {
        this.store = store;
        this.attachmentStore = attachmentStore;
        this.gdpr = gdpr;
        this.limits = limits;
        this.metrics = metrics;
        this.schedule = schedule;
        this.clock = clock;
        this.requested = requested;
    }

    /** The limits in force now. */
    DocumentJobLimits limits() {
        return limits.get();
    }

    /**
     * Requests background work on a root. Never throws: a failure is a refusal.
     */
    public RequestResult request(Request request) {
        String invalid = invalid(request);
        if (invalid != null) {
            return refuse(Refusal.INVALID, invalid);
        }
        if (schedule != null) {
            schedule.ensureThrottled();
        }
        ActingAs actingAs = request.actingAs() == null ? ActingAs.NOBODY : request.actingAs();
        try {
            Allowance restricted = restriction(actingAs.userId());
            if (restricted == Allowance.RESTRICTED) {
                return refuse(Refusal.PROCESSING_RESTRICTED,
                        "Document processing was not started: processing of this user's data is restricted (GDPR Art. 18).");
            }
            if (restricted == Allowance.UNKNOWN) {
                return refuse(Refusal.UNAVAILABLE, "Document processing was not started: the processing restriction could not be checked.");
            }
            Optional<DocumentJob> existing = store.findByKey(request.ownerKey(), request.rootRef(), request.stages(), request.configHash());
            if (existing.isPresent() && !reopenable(existing.get())) {
                return new RequestResult(existing.get(), null, null);
            }
            Allowance root = rootAllowance(request.ownerScope(), request.ownerKey(), request.rootRef());
            if (root == Allowance.ROOT_GONE) {
                return refuse(Refusal.ROOT_NOT_FOUND, "Document processing was not started: the document does not exist.");
            }
            if (root == Allowance.UNKNOWN) {
                return refuse(Refusal.UNAVAILABLE, "Document processing was not started: the document could not be looked up.");
            }
            RequestResult full = queueFull(actingAs.userId());
            if (full != null) {
                return full;
            }
            if (existing.isPresent()) {
                Optional<DocumentJob> reopened = store.reopen(existing.get().id(), actingAs, request.requestedBy(), clock.instant());
                // Lost a race with another request that re-opened it first: that one is the
                // job.
                return nudged(new RequestResult(reopened.or(() -> store.read(existing.get().id())).orElse(existing.get()), null, null));
            }
            DocumentJob job = DocumentJob.queued(request.ownerScope(), request.ownerKey(), request.rootRef(), request.stages(),
                    request.configHash(), actingAs, request.requestedBy(), clock.instant());
            return nudged(new RequestResult(store.create(job), null, null));
        } catch (DocumentJobStoreException e) {
            LOGGER.warnf("A document job request failed: %s", sanitize(e.getMessage()));
            return refuse(Refusal.UNAVAILABLE, "Document processing was not started: the job store is unavailable.");
        }
    }

    /**
     * Tells this node's runner about a queued job, which it may start through the
     * sweeper's claim path. Never fails the request.
     */
    private RequestResult nudged(RequestResult result) {
        if (requested != null && result.job() != null && result.job().state() == State.QUEUED && result.job().id() != null) {
            try {
                requested.fire(new DocumentJobRequested(result.job().id()));
            } catch (RuntimeException e) {
                LOGGER.debugf("Could not nudge the document job runner; the next sweep starts the job: %s", sanitize(e.getMessage()));
            }
        }
        return result;
    }

    private static boolean reopenable(DocumentJob job) {
        return job.state() == State.FAILED || job.state() == State.CANCELLED;
    }

    private RequestResult queueFull(String userId) {
        DocumentJobLimits current = limits.get();
        if (userId != null && store.countForUser(userId, State.QUEUED) >= current.maxQueuedPerUser()) {
            return refuse(Refusal.QUEUED_PER_USER,
                    "Document processing was not started: this user already has " + current.maxQueuedPerUser()
                            + " document job(s) waiting (eddi.documents.processing.max-queued-per-user). "
                            + "The document can still be read page by page.");
        }
        if (store.count(State.QUEUED) >= current.maxQueued()) {
            return refuse(Refusal.QUEUED_DEPLOYMENT,
                    "Document processing was not started: " + current.maxQueued()
                            + " document jobs are already waiting on this deployment (eddi.documents.processing.max-queued). "
                            + "The document can still be read page by page.");
        }
        return null;
    }

    private static String invalid(Request request) {
        if (request == null) {
            return "Document processing was not started: no request.";
        }
        if (request.ownerScope() == null || blank(request.ownerKey())) {
            return "Document processing was not started: the document's owner is unknown.";
        }
        if (blank(request.rootRef()) || request.rootRef().length() > MAX_REF_LENGTH) {
            return "Document processing was not started: no valid document reference.";
        }
        if (DocumentJob.canonical(request.stages()).isEmpty()) {
            return "Document processing was not started: no stage was requested.";
        }
        if (blank(request.configHash()) || request.configHash().length() > DocumentJob.MAX_CONFIG_HASH_LENGTH) {
            return "Document processing was not started: no valid configuration hash.";
        }
        return null;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private RequestResult refuse(Refusal refusal, String message) {
        if (metrics != null) {
            metrics.refused(refusal);
        }
        return RequestResult.refused(refusal, message);
    }

    /** Cancels a queued or running job; the runner stops at its next heartbeat. */
    public boolean cancel(String jobId) {
        return jobId != null && store.cancel(jobId, DocumentJob.REASON_CANCELLED);
    }

    /** A job by id. */
    public Optional<DocumentJob> status(String jobId) {
        return jobId == null ? Optional.empty() : store.read(jobId);
    }

    /**
     * The jobs of a root, newest first. The caller has checked that it may read the
     * root.
     */
    public List<DocumentJob> statusOfRoot(String rootRef) {
        return rootRef == null ? List.of() : store.findByRoot(rootRef, MAX_STATUS);
    }

    /**
     * As {@link #statusOfRoot}, without the jobs that have one of {@code excluded}
     * among their stages, however many there are.
     */
    public List<DocumentJob> statusOfRootWithout(String rootRef, Set<Stage> excluded) {
        return rootRef == null ? List.of() : store.findByRootWithout(rootRef, excluded, MAX_STATUS);
    }

    // --------------------------------------------------------- guarded writes

    /**
     * Whether a job may still run: its root exists and the user it acts as is not
     * restricted.
     */
    public Allowance allowance(DocumentJob job) {
        Allowance restricted = restriction(job.actingAs().userId());
        if (restricted != Allowance.ALLOWED) {
            return restricted;
        }
        return rootAllowance(job.ownerScope(), job.ownerKey(), job.rootRef());
    }

    /**
     * Cancels a job the {@link #allowance} check refused, with the reason that
     * matches; does nothing for {@link Allowance#ALLOWED} or
     * {@link Allowance#UNKNOWN}.
     *
     * @return whether it was cancelled now
     */
    boolean cancelFor(DocumentJob job, Allowance allowance) {
        return switch (allowance) {
            case ROOT_GONE -> store.cancelQueued(job.id(), job.updatedAt(), DocumentJob.REASON_ROOT_DELETED);
            case RESTRICTED -> store.cancelQueued(job.id(), job.updatedAt(), DocumentJob.REASON_PROCESSING_RESTRICTED);
            default -> false;
        };
    }

    /**
     * A runner's heartbeat for a job it claimed ({@code claimed} as returned by the
     * claim): re-checks the job may still run, then records the progress.
     *
     * @return false when the runner must stop and write nothing more
     */
    public boolean heartbeat(DocumentJob claimed, String instanceId, Progress progress) {
        if (!stillAllowed(claimed, instanceId)) {
            return false;
        }
        return store.heartbeat(claimed.id(), instanceId, claimed.claims(), progress, clock.instant());
    }

    /**
     * Ends a job the runner claimed. Re-checks first, like {@link #heartbeat}.
     *
     * @return false when the job was not finished by this call
     */
    public boolean finish(DocumentJob claimed, String instanceId, State terminal, Progress progress, String reason) {
        if (!stillAllowed(claimed, instanceId)) {
            return false;
        }
        return store.finish(claimed.id(), instanceId, claimed.claims(), terminal, progress, reason);
    }

    /**
     * Puts a job the runner claimed back in the queue, to continue later where it
     * stopped (a limit that frees up by itself). Re-checks first, like
     * {@link #heartbeat}.
     *
     * @param countsAsAttempt
     *            whether the run counts toward
     *            {@code eddi.documents.processing.max-attempts}
     * @return false when the job was not put back by this call
     */
    public boolean postpone(DocumentJob claimed, String instanceId, Progress progress, boolean countsAsAttempt) {
        if (!stillAllowed(claimed, instanceId)) {
            return false;
        }
        return store.postpone(claimed.id(), instanceId, claimed.claims(), progress, countsAsAttempt);
    }

    private boolean stillAllowed(DocumentJob job, String instanceId) {
        Allowance allowance = allowance(job);
        if (allowance == Allowance.ALLOWED) {
            return true;
        }
        if (cancelClaimedFor(job, instanceId, allowance)) {
            LOGGER.infof("Cancelled document job %s: %s", sanitize(job.id()), allowance);
        }
        return false;
    }

    /**
     * Cancels the job on a runner's behalf, but only while that runner still holds
     * the claim it ran under: a stalled run whose job was re-queued, claimed again
     * or re-opened by a request must not cancel the successor's run by id.
     */
    private boolean cancelClaimedFor(DocumentJob job, String instanceId, Allowance allowance) {
        String reason = switch (allowance) {
            case ROOT_GONE -> DocumentJob.REASON_ROOT_DELETED;
            case RESTRICTED -> DocumentJob.REASON_PROCESSING_RESTRICTED;
            default -> null;
        };
        return reason != null && store.cancelClaimed(job.id(), instanceId, job.claims(), reason);
    }

    /**
     * Whether the runner still holds the claim it ran under: the job exists, is
     * {@code RUNNING}, and was claimed by this instance with this claim counter. An
     * erased user's jobs are deleted, so a runner that charged pages for an erased
     * user finds its job gone here.
     */
    public boolean holdsClaim(DocumentJob claimed, String instanceId) {
        try {
            return store.read(claimed.id()).filter(current -> held(current, claimed, instanceId)).isPresent();
        } catch (DocumentJobStoreException e) {
            LOGGER.warnf("Could not check a document job's claim: %s", sanitize(e.getMessage()));
            return false;
        }
    }

    private static boolean held(DocumentJob current, DocumentJob claimed, String instanceId) {
        return current.state() == State.RUNNING && Objects.equals(current.claimedBy(), instanceId) && current.claims() == claimed.claims();
    }

    /**
     * Whether a runner may store a derived part of the root now: it still holds its
     * claim, the job still has the owner it was claimed under, and the root itself
     * is still owned by that owner. Promoting a conversation document to a library
     * moves the root's owner (and re-keys the job) while a run may be mid-window; a
     * run that sees the owner change stops instead of publishing into the library.
     * When the check cannot be made, nothing is published.
     */
    public boolean mayPublish(DocumentJob claimed, String instanceId) {
        try {
            Optional<DocumentJob> current = store.read(claimed.id());
            if (current.isEmpty() || !held(current.get(), claimed, instanceId) || current.get().ownerScope() != claimed.ownerScope()
                    || !Objects.equals(current.get().ownerKey(), claimed.ownerKey())) {
                return false;
            }
            OwnerRef owner = attachmentStore.get().ownerOf(claimed.rootRef(), claimed.ownerKey());
            OwnerScope scope = claimed.ownerScope() == null ? OwnerScope.CONVERSATION : claimed.ownerScope();
            return owner.scope() == scope && Objects.equals(owner.ownerKey(), claimed.ownerKey());
        } catch (AttachmentNotFoundException e) {
            return false;
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Could not check who owns the document of a document job; nothing is published: %s", sanitize(e.getMessage()));
            return false;
        }
    }

    private Allowance restriction(String userId) {
        if (userId == null || gdpr == null) {
            return Allowance.ALLOWED;
        }
        try {
            return gdpr.isProcessingRestricted(userId) ? Allowance.RESTRICTED : Allowance.ALLOWED;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the processing restriction for a document job; it waits: %s", sanitize(e.getMessage()));
            return Allowance.UNKNOWN;
        }
    }

    /**
     * Whether the root exists for its owner. A conversation-owned root is looked up
     * as its owning conversation; a library root by its owner key (a soft-removed
     * library document counts as gone). A derived blob is not a root.
     */
    private Allowance rootAllowance(OwnerScope scope, String ownerKey, String rootRef) {
        try {
            IAttachmentStore attachments = attachmentStore.get();
            if (scope == null || scope == OwnerScope.CONVERSATION) {
                // A derived ref answers with its root: a job works on roots only.
                return rootRef.equals(attachments.rootOf(rootRef, ownerKey)) ? Allowance.ALLOWED : Allowance.ROOT_GONE;
            }
            Optional<LibraryEntry> entry = attachments.getLibraryEntry(ownerKey, rootRef);
            return entry.isPresent() && !entry.get().removed() ? Allowance.ALLOWED : Allowance.ROOT_GONE;
        } catch (AttachmentNotFoundException e) {
            return Allowance.ROOT_GONE;
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Could not look up the document of a document job; it waits: %s", sanitize(e.getMessage()));
            return Allowance.UNKNOWN;
        }
    }
}
