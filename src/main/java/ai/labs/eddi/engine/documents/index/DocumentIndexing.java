/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.ConfigurationReferenceAccess;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Whether a root has a semantic index for its current owner, and the one way
 * one is asked for: an index job ({@link DocumentIndexJobs#STAGES}) under the
 * hash {@link DocumentIndexJobs#configHash}, acting as the conversation's user.
 * <p>
 * <b>The job record is the authority.</b> A root is indexed in an index when a
 * job of that root, with that hash computed for the root's <em>current</em>
 * owner, ended READY or PARTIAL. A job moved to a new owner keeps the old
 * owner's digest in its hash and so no longer counts; until a job for the new
 * owner is ready, search is lexical.
 * <p>
 * <b>Which index.</b> The task's {@code documents.index.rag}, else the
 * deployment's {@code eddi.documents.index.default-rag}; with neither, nothing
 * is indexed and search stays lexical.
 * <p>
 * <b>Callers check access first</b>, as for {@link DocumentProcessing}: the
 * root has been resolved through the attachment store with the conversation.
 * Like a reading job, an index job that ended is re-run by a request only as
 * {@link DocumentJobService#mayRunAgain} allows.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentIndexing {

    private static final Logger LOGGER = Logger.getLogger(DocumentIndexing.class);

    /** Where a root's semantic index stands. */
    public enum State {
        /** Indexed for its current owner: search is semantic. */
        READY,
        /** An index job is queued or running. */
        PENDING,
        /** No index job exists for the current owner. */
        NOT_REQUESTED,
        /** An index cannot exist here; {@link Availability#sentence()} says why. */
        UNAVAILABLE
    }

    /**
     * Where one root's semantic index stands.
     *
     * @param state
     *            the state
     * @param index
     *            the document index
     * @param config
     *            its current configuration; set when {@link State#READY}
     * @param ownerKey
     *            the root's owner key now; null when unknown
     * @param job
     *            the index job, when there is one
     * @param sentence
     *            one sentence for a model, when not ready
     */
    public record Availability(State state, Reference index, RagConfiguration config, String ownerKey, DocumentJob job, String sentence) {

        static Availability unavailable(Reference index, String sentence) {
            return new Availability(State.UNAVAILABLE, index, null, null, null, sentence);
        }
    }

    private final Supplier<DocumentJobService> jobs;
    private final Supplier<IAttachmentStore> store;
    private final Supplier<String> structureHash;
    private final Function<Reference, RagConfiguration> ragLookup;
    private final Supplier<Optional<String>> defaultIndex;

    @Inject
    public DocumentIndexing(Instance<DocumentJobService> jobs, Instance<IAttachmentStore> store, DocumentProcessing processing,
            IRagStore ragStore, DocumentSettings settings) {
        this(() -> jobs.isResolvable() ? jobs.get() : null, () -> store.isResolvable() ? store.get() : null, processing::configHash,
                DocumentIndexLookup.of(ragStore), settings::indexDefaultRag);
    }

    /** Explicit collaborators (tests); a supplier may return {@code null}. */
    public DocumentIndexing(Supplier<DocumentJobService> jobs, Supplier<IAttachmentStore> store, Supplier<String> structureHash,
            Function<Reference, RagConfiguration> ragLookup, Supplier<Optional<String>> defaultIndex) {
        this.jobs = jobs;
        this.store = store;
        this.structureHash = structureHash;
        this.ragLookup = ragLookup;
        this.defaultIndex = defaultIndex;
    }

    /**
     * The index a task indexes into: its {@code documents.index.rag}, else the
     * deployment's default; empty when neither names one (or it does not parse —
     * save and startup validation refuse that, so it is only logged).
     */
    public Optional<Reference> indexFor(String taskIndexRag) {
        String reference = taskIndexRag != null && !taskIndexRag.isBlank() ? taskIndexRag : defaultIndex.get().orElse(null);
        if (reference == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(DocumentIndexEligibility.parseReference(reference));
        } catch (IllegalArgumentException e) {
            LOGGER.warnf("A document index reference could not be read; search stays lexical: %s", sanitize(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * Whether an agent may use the document index its task names. Field-injected so
     * the constructors keep their shape; null in tests built by hand, which skips
     * the check.
     */
    @Inject
    ConfigurationReferenceAccess referenceAccess;

    /**
     * {@link #indexFor(String)} for a task of {@code agentId}: an index the task
     * names but the agent may not use (now, whatever was checked when it was saved)
     * is not used, and search stays lexical. The deployment's default is the
     * operator's choice and needs no access.
     */
    public Optional<Reference> indexFor(String taskIndexRag, String agentId) {
        Optional<Reference> index = indexFor(taskIndexRag);
        if (index.isEmpty() || taskIndexRag == null || taskIndexRag.isBlank() || referenceAccess == null
                || referenceAccess.agentMayUse(agentId, index.get().id())) {
            return index;
        }
        LOGGER.warnf("Agent %s names a document index (documents.index.rag) that its owner may not view; search stays lexical", sanitize(agentId));
        return Optional.empty();
    }

    /** Where the root's index stands for its current owner. Never throws. */
    public Availability availability(String rootRef, String conversationId, Reference index) {
        DocumentJobService service = jobs.get();
        IAttachmentStore attachments = store.get();
        if (service == null || attachments == null) {
            return Availability.unavailable(index, "background processing is not available on this server");
        }
        try {
            OwnerRef owner = attachments.ownerOf(rootRef, conversationId);
            if (owner == null || owner.ownerKey() == null) {
                return Availability.unavailable(index, "the document could not be found");
            }
            String hash = DocumentIndexJobs.configHash(structureHash.get(), index, owner.ownerKey());
            // Without summary jobs: many newer ones must not push the index job out.
            Optional<DocumentJob> job = service.statusOfRootWithout(rootRef, Set.of(Stage.SUMMARY)).stream()
                    .filter(candidate -> DocumentIndexJobs.isIndexJob(candidate) && hash.equals(candidate.configHash())
                            && owner.ownerKey().equals(candidate.ownerKey()))
                    .findFirst();
            if (job.isEmpty()) {
                return new Availability(owner.scope() == null || owner.scope() == OwnerScope.CONVERSATION
                        ? State.NOT_REQUESTED
                        : State.UNAVAILABLE, index, null, owner.ownerKey(), null, notIndexedSentence(owner.scope()));
            }
            DocumentJob found = job.get();
            return switch (found.state()) {
                case READY, PARTIAL -> ready(index, owner.ownerKey(), found);
                case QUEUED, RUNNING -> new Availability(State.PENDING, index, null, owner.ownerKey(), found, pendingSentence(service, found));
                case FAILED, CANCELLED -> new Availability(State.UNAVAILABLE, index, null, owner.ownerKey(), found,
                        "its semantic index could not be built" + (found.reason() != null ? ": " + found.reason() : "")
                                + DocumentJobService.whenRunAgain(found));
            };
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("The semantic index of a document could not be looked up: %s", sanitize(e.getMessage()));
            return Availability.unavailable(index, "its semantic index could not be looked up");
        }
    }

    /**
     * Asks for the root to be indexed for its current owner, as the user of
     * {@code conversationId}, unless an index job for that owner exists — then its
     * state is the answer, unless {@link DocumentJobService#mayRunAgain} lets it
     * run again. Never throws.
     */
    public Availability request(String rootRef, String conversationId, String userId, Reference index) {
        Availability now = availability(rootRef, conversationId, index);
        boolean again = now.state() == State.UNAVAILABLE && now.job() != null && jobs.get().mayRunAgain(now.job());
        if (now.state() != State.NOT_REQUESTED && !again) {
            return now;
        }
        DocumentJobService.RequestResult result = requestFor(OwnerScope.CONVERSATION, now.ownerKey(), rootRef, index,
                new ActingAs(userId, List.of(), null), userId, again ? now.job() : null);
        if (result == null || !result.accepted()) {
            return new Availability(State.UNAVAILABLE, index, null, now.ownerKey(), null,
                    result != null && result.message() != null
                            ? "its semantic index was not started: " + result.message()
                            : "its semantic index was not started");
        }
        if (result.job().state().terminal()) {
            // The end judged is gone: another request's run has ended since.
            return availability(rootRef, conversationId, index);
        }
        return new Availability(State.PENDING, index, null, now.ownerKey(), result.job(),
                pendingSentence(jobs.get(), result.job()));
    }

    /**
     * Requests an index job for an owner. Only an owner a job can read — a
     * conversation — is requested; any other returns {@code null}.
     */
    public DocumentJobService.RequestResult requestFor(OwnerScope scope, String ownerKey, String rootRef, Reference index, ActingAs actingAs,
                                                       String requestedBy) {
        return requestFor(scope, ownerKey, rootRef, index, actingAs, requestedBy, null);
    }

    private DocumentJobService.RequestResult requestFor(OwnerScope scope, String ownerKey, String rootRef, Reference index, ActingAs actingAs,
                                                        String requestedBy, DocumentJob judged) {
        DocumentJobService service = jobs.get();
        if (service == null || ownerKey == null || (scope != null && scope != OwnerScope.CONVERSATION)) {
            return null;
        }
        return service.request(new DocumentJobService.Request(scope == null ? OwnerScope.CONVERSATION : scope, ownerKey, rootRef,
                DocumentIndexJobs.STAGES, DocumentIndexJobs.configHash(structureHash.get(), index, ownerKey), actingAs, requestedBy, judged));
    }

    private Availability ready(Reference index, String ownerKey, DocumentJob job) {
        RagConfiguration config;
        try {
            config = ragLookup.apply(index);
        } catch (RuntimeException e) {
            config = null;
        }
        if (config == null || !DocumentIndexEligibility.isEligible(config)) {
            return new Availability(State.UNAVAILABLE, index, null, ownerKey, job, "its document index is no longer available");
        }
        return new Availability(State.READY, index, config, ownerKey, job, null);
    }

    private static String pendingSentence(DocumentJobService service, DocumentJob job) {
        if (service != null && service.waitsForDailyPages(job)) {
            return "its semantic index is waiting: " + DocumentProcessing.WAITS_FOR_DAILY_PAGES;
        }
        return job.delayed() ? "its semantic index is delayed: " + DocumentProcessing.delay(job) : "its semantic index is being built";
    }

    private static String notIndexedSentence(OwnerScope scope) {
        return scope == null || scope == OwnerScope.CONVERSATION
                ? "it has no semantic index yet"
                : "a library document is not indexed in this version";
    }
}
