/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.tools;

import ai.labs.eddi.engine.org.OrgSecurityException;

import java.time.Instant;
import java.util.Optional;

/**
 * Write-ahead journal for HITL-approved tool executions. Guarantees a human
 * approval is executed at most once, across pod crashes and re-approvals:
 * insert EXECUTING before running the tool, mark EXECUTED with the capped
 * result after. On resume, EXECUTED entries replay their stored result;
 * EXECUTING entries (crash mid-tool) yield an honest outcome-unknown. Key
 * includes pauseEpoch because providers may reuse tool-call ids across
 * different pauses in one conversation.
 */
public interface IHitlToolJournalStore {
    /** What both stores keep of a tool result, in UTF-8 bytes. */
    int RESULT_CAPPED_MAX_BYTES = 32 * 1024;

    enum Status {
        EXECUTING, EXECUTED
    }

    record JournalEntry(String conversationId, String pauseEpoch, String callId,
            String toolName, Status status, String resultCapped,
            Instant executedAt, String decidedBy) {
    }

    /**
     * @return true if this call claimed execution; false ONLY if an entry already
     *         exists (duplicate key — crashed or completed attempt). Any other
     *         write or connectivity failure is NOT a duplicate and is propagated as
     *         an unchecked exception rather than returned as {@code false}. The
     *         same holds for a key that another org's entry holds: {@code false}
     *         would skip the approved tool with no entry to report, so it is
     *         refused with an {@code OrgCollisionException}.
     *         <p>
     *         The caller must not run the tool after an exception, and must not
     *         claim again in place: the entry may have been written although the
     *         call failed. The resume wraps the exception in a
     *         {@link JournalFailedException}, which no {@code onError: fallback}
     *         and no {@code continueOnFailure} absorbs. After an outage the pause
     *         is restored and the decision can be given again; the entry of a claim
     *         that did land then answers {@code false}, and the call is reported as
     *         outcome-unknown instead of being run. A refused key stays refused, so
     *         that resume ends in {@code ERROR}.
     */
    boolean tryClaim(String conversationId, String pauseEpoch, String callId, String toolName, String decidedBy);

    void markExecuted(String conversationId, String pauseEpoch, String callId, String resultCapped);

    /**
     * Removes the claim of a call that was refused before its tool ran, so it is
     * not reported as carried out. An {@code EXECUTED} entry is never removed.
     */
    void releaseClaim(String conversationId, String pauseEpoch, String callId);

    /**
     * Starts the retention clock of the completed entries of one pause. Called once
     * the resume that consumed the pause is stored: until then the pause can be
     * open again, and the entries are what stops an approved call from running
     * twice, so they do not expire.
     */
    void startRetention(String conversationId, String pauseEpoch);

    Optional<JournalEntry> find(String conversationId, String pauseEpoch, String callId);

    /**
     * Delete all journal entries for a conversation (GDPR erasure cascade).
     *
     * @return the number of entries deleted
     */
    long deleteByConversationId(String conversationId);

    /**
     * Repairs storage-level retention drift. The MongoDB store keeps its retention
     * as a partial TTL index and, during a rolling update, an old pod can recreate
     * the previous unfiltered one (which also expires crash-orphaned EXECUTING
     * claims); this finds and removes it and makes sure the right one exists.
     * Called periodically by {@code HitlToolJournalMaintenance}. Stores without
     * such an index have nothing to repair.
     *
     * @return how many stale indexes were removed
     */
    default int reconcileRetention() {
        return 0;
    }

    /**
     * The journal could not be asked, or not be written, while a resume carried out
     * a decision, so the resume stops: going on would skip a call a person
     * approved, or report it without knowing what happened to it. It is not a
     * failure of the model phase, and nothing may absorb it as one.
     */
    final class JournalFailedException extends RuntimeException {

        private static final int MAX_CAUSE_DEPTH = 16;

        public JournalFailedException(String message, RuntimeException cause) {
            super(message, cause);
        }

        /**
         * Whether the same decision can succeed later: true for an outage, false for a
         * refused key, which another org's entry goes on holding.
         */
        public boolean retryable() {
            return !(getCause() instanceof OrgSecurityException);
        }

        /** The journal failure in {@code failure}'s cause chain, if there is one. */
        public static Optional<JournalFailedException> in(Throwable failure) {
            Throwable current = failure;
            for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
                if (current instanceof JournalFailedException journalFailed) {
                    return Optional.of(journalFailed);
                }
                current = current.getCause();
            }
            return Optional.empty();
        }
    }
}
