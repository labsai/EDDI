/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.audit;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Writes the audit-ledger records of a team library (D§12.7): added, opened,
 * searched, shared onward, downloaded, removed, restored, moved, expired and
 * settings changed.
 * <p>
 * Modelled on {@code AdminActionRecorder} and {@code TeamBudgetAudit}: a record
 * needs no conversation (it takes no chain position), is HMAC-signed like every
 * other entry, and never fails the operation it describes.
 * <p>
 * <b>Best effort.</b> The operation has committed by the time its record is
 * handed to the ledger, and nothing re-creates a record the ledger did not take
 * (its queue is full, or the hand-off threw). Each such record is logged at
 * WARN and counted in {@value #METER_LOST}. A record the ledger did take goes
 * through its retry and dead-letter path like any other.
 * <p>
 * <b>What a record holds, and what it never does.</b>
 * <ul>
 * <li>The <b>actor</b> goes into the entry's {@code userId}, so a GDPR erasure
 * pseudonymises it like every other record of that person. The actor is passed
 * in explicitly: a tool runs on a thread with no request identity.</li>
 * <li>Any <b>other person</b> (the administrator who approved an add, the user
 * they approved it for) is written as the ledger's keyed pseudonym
 * ({@link AuditLedgerService#pseudonymOf}), never raw.</li>
 * <li>The team as its space id ({@code team:<path>}) — a group name, not a
 * person.</li>
 * <li>The document as {@code documentId}: a SHA-256 digest of its storage
 * reference (16 bytes, hex) — an administrator holding the reference can find
 * its records; the record itself is no capability.</li>
 * <li><b>Never</b> a search query, a title, a file name or document text.</li>
 * </ul>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentLibraryAudit {

    private static final Logger LOGGER = Logger.getLogger(DocumentLibraryAudit.class);

    /** Task id of a team library record. */
    public static final String TASK_ID = "ai.labs.documents.library";
    /** Task type of a team library record. */
    public static final String TASK_TYPE = "documentlibrary";
    /** Records the ledger did not take; no tag. */
    static final String METER_LOST = "eddi.document.library.audit.lost";

    private static final String SYSTEM_ACTOR = "system:document-library";

    /** The events of D§12.7, as the record's single action. */
    public enum Event {
        ADDED, OPENED, SEARCHED, SHARED_ONWARD, DOWNLOADED, REMOVED, RESTORED, MOVED, EXPIRED, SETTINGS_CHANGED, DELETED, CONTRIBUTOR_PSEUDONYMIZED, ORPHANED, RETURNED;

        /** The action written into the record, e.g. {@code TEAM_LIBRARY_ADDED}. */
        public String action() {
            return "TEAM_LIBRARY_" + name();
        }
    }

    /** Through which surface the event happened. */
    public enum Surface {
        TOOL, REST, MCP, SYSTEM;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final Instance<AuditLedgerService> ledgerInstance;
    private final AuditLedgerService directLedger;

    private final Counter lost;

    @Inject
    public DocumentLibraryAudit(Instance<AuditLedgerService> ledger, MeterRegistry meterRegistry) {
        this.ledgerInstance = ledger;
        this.directLedger = null;
        this.lost = meterRegistry.counter(METER_LOST);
    }

    /** For tests: a ledger, or {@code null} for none. */
    public DocumentLibraryAudit(AuditLedgerService ledger) {
        this(ledger, new SimpleMeterRegistry());
    }

    /** For tests: with the registry the lost records are counted in. */
    public DocumentLibraryAudit(AuditLedgerService ledger, MeterRegistry meterRegistry) {
        this.ledgerInstance = null;
        this.directLedger = ledger;
        this.lost = meterRegistry.counter(METER_LOST);
    }

    /** A team document was added. */
    public void added(String actor, Surface surface, String teamSpaceId, String storageRef, MandatoryApprovalAttribution approval) {
        Map<String, Object> output = base(surface, teamSpaceId, storageRef);
        if (approval != null) {
            output.put("actingAs", approval.actingAs().name());
            AuditLedgerService ledger = ledger();
            if (ledger != null && approval.approvedBy() != null && !approval.approvedBy().equals(actor)) {
                // The administrator who confirmed for the user: a person who is not the
                // record's actor, so as the ledger's keyed pseudonym.
                output.put("approvedBy", ledger.pseudonymOf(approval.approvedBy()));
            }
            if (ledger != null && approval.onBehalfOf() != null) {
                output.put("onBehalfOf", ledger.pseudonymOf(approval.onBehalfOf()));
            }
        }
        submit(actor, Event.ADDED, output);
    }

    /** A team document was opened in a conversation (or read over REST). */
    public void opened(String actor, Surface surface, String teamSpaceId, String storageRef) {
        submit(actor, Event.OPENED, base(surface, teamSpaceId, storageRef));
    }

    /**
     * A team library was searched or listed with a filter. The query is
     * deliberately not a parameter: it never reaches the ledger.
     */
    public void searched(String actor, Surface surface, String teamSpaceId, int matched) {
        Map<String, Object> output = base(surface, teamSpaceId, null);
        output.put("matched", matched);
        submit(actor, Event.SEARCHED, output);
    }

    /**
     * A standing team's scheduled run opened a document. Nobody signed in for it,
     * so the record names no person as having opened it: the actor is
     * {@value TeamCadenceService#FALLBACK_USER_ID}, and the discussion says which
     * run.
     */
    public void openedByRun(String discussionId, String teamSpaceId, String storageRef) {
        Map<String, Object> output = base(Surface.TOOL, teamSpaceId, storageRef);
        output.put("discussionId", bounded(discussionId));
        submit(TeamCadenceService.FALLBACK_USER_ID, Event.OPENED, output);
    }

    /** {@link #searched} by a standing team's scheduled run. */
    public void searchedByRun(String discussionId, String teamSpaceId, int matched) {
        Map<String, Object> output = base(Surface.TOOL, teamSpaceId, null);
        output.put("matched", matched);
        output.put("discussionId", bounded(discussionId));
        submit(TeamCadenceService.FALLBACK_USER_ID, Event.SEARCHED, output);
    }

    /** A team document was handed on to another agent, group or peer. */
    public void sharedOnward(String actor, Surface surface, String teamSpaceId, String storageRef, String target) {
        Map<String, Object> output = base(surface, teamSpaceId, storageRef);
        if (target != null && !target.isBlank()) {
            output.put("target", bounded(target));
        }
        submit(actor, Event.SHARED_ONWARD, output);
    }

    /** A team document's bytes were downloaded. */
    public void downloaded(String actor, Surface surface, String teamSpaceId, String storageRef) {
        submit(actor, Event.DOWNLOADED, base(surface, teamSpaceId, storageRef));
    }

    /** A team document was soft-removed. */
    public void removed(String actor, Surface surface, String teamSpaceId, String storageRef) {
        submit(actor, Event.REMOVED, base(surface, teamSpaceId, storageRef));
    }

    /** A soft-removed team document was restored. */
    public void restored(String actor, Surface surface, String teamSpaceId, String storageRef) {
        submit(actor, Event.RESTORED, base(surface, teamSpaceId, storageRef));
    }

    /** A team document moved from one team to another. */
    public void moved(String actor, Surface surface, String fromSpaceId, String toSpaceId, String storageRef) {
        Map<String, Object> output = base(surface, fromSpaceId, storageRef);
        output.put("toTeam", toSpaceId);
        submit(actor, Event.MOVED, output);
    }

    /** A team document expired (retention); the actor is the system. */
    public void expired(String teamSpaceId, String storageRef) {
        submit(SYSTEM_ACTOR, Event.EXPIRED, base(Surface.SYSTEM, teamSpaceId, storageRef));
    }

    /** Why the system deleted a team document other than by its retention. */
    public enum DeletionReason {
        /** The person who added it was erased, under {@code delete}. */
        CONTRIBUTOR_ERASED,
        /** The team's space no longer exists, and the grace period is over. */
        ORPHANED,
        /** It had been removed, and the grace period for restoring it is over. */
        REMOVED
    }

    /** A team document was deleted by the system, not by its retention. */
    public void deleted(String teamSpaceId, String storageRef, DeletionReason reason) {
        Map<String, Object> output = base(Surface.SYSTEM, teamSpaceId, storageRef);
        output.put("reason", reason.name().toLowerCase(Locale.ROOT));
        submit(SYSTEM_ACTOR, Event.DELETED, output);
    }

    /**
     * The contributor of a team document that stays was pseudonymized by their
     * erasure. Written after the ledger's own erasure ran, so it names nobody.
     */
    public void contributorPseudonymized(String teamSpaceId, String storageRef) {
        submit(SYSTEM_ACTOR, Event.CONTRIBUTOR_PSEUDONYMIZED, base(Surface.SYSTEM, teamSpaceId, storageRef));
    }

    /** The team's space no longer exists: the grace period of its library began. */
    public void orphaned(String teamSpaceId) {
        submit(SYSTEM_ACTOR, Event.ORPHANED, base(Surface.SYSTEM, teamSpaceId, null));
    }

    /** The team's space exists again: the grace period ended. */
    public void returned(String teamSpaceId) {
        submit(SYSTEM_ACTOR, Event.RETURNED, base(Surface.SYSTEM, teamSpaceId, null));
    }

    /** A team's library settings were changed. */
    public void settingsChanged(String actor, Surface surface, String teamSpaceId) {
        submit(actor, Event.SETTINGS_CHANGED, base(surface, teamSpaceId, null));
    }

    private static Map<String, Object> base(Surface surface, String teamSpaceId, String storageRef) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("surface", surface == null ? Surface.SYSTEM.wire() : surface.wire());
        if (teamSpaceId != null) {
            output.put("team", bounded(teamSpaceId));
        }
        if (storageRef != null && !storageRef.isBlank()) {
            output.put("documentId", documentId(storageRef));
        }
        return output;
    }

    /**
     * The {@code documentId} a record carries for {@code storageRef}: the first 16
     * bytes of its SHA-256, hex.
     */
    public static String documentId(String storageRef) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(storageRef.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String bounded(String value) {
        String cleaned = value.replaceAll("\\p{Cntrl}", "?");
        return cleaned.length() > 256 ? cleaned.substring(0, 256) : cleaned;
    }

    private AuditLedgerService ledger() {
        if (ledgerInstance != null) {
            return ledgerInstance.isResolvable() ? ledgerInstance.get() : null;
        }
        return directLedger;
    }

    private void submit(String actor, Event event, Map<String, Object> output) {
        try {
            AuditLedgerService ledger = ledger();
            if (ledger == null || !ledger.isEnabled()) {
                return;
            }
            String who = actor == null || actor.isBlank() ? "anonymous" : actor;
            boolean taken = ledger.submit(new AuditEntry(UUID.randomUUID().toString(), null, null, null, who, null, 0, TASK_ID, TASK_TYPE,
                    0, 0, Map.of("action", event.action()), output, null, null, List.of(event.action()), 0.0, Instant.now(), null, null));
            if (!taken) {
                lost.increment();
                LOGGER.warnf("The audit ledger did not take the %s record of %s; the operation itself was done and no record of it "
                        + "exists", event.action(), LogSanitizer.sanitize(String.valueOf(output.get("team"))));
            }
        } catch (Exception e) {
            // Recording must never change the outcome of what it records.
            lost.increment();
            LOGGER.warnf("Could not write the %s audit entry: %s", event.action(), LogSanitizer.sanitize(e.getClass().getSimpleName()));
        }
    }
}
