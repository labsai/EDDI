/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.model;

import java.util.List;
import java.util.Map;

/**
 * Result of re-checking a range of audit checkpoints against the ledger.
 *
 * @param verifiedAt
 *            when the check ran, epoch milliseconds
 * @param totalCheckpoints
 *            how many checkpoints the deployment holds
 * @param fromNumber
 *            first checkpoint number asked for
 * @param verified
 *            how many checkpoints this report covers
 * @param allValid
 *            true when every checkpoint in the report is {@link Status#VALID}
 *            and the store holds no checkpoint row outside the chain
 * @param uncoveredEntries
 *            sum of {@link Result#uncoveredEntries()}
 * @param strayCheckpointRows
 *            checkpoint rows with a number below 0. The chain starts at 0 and
 *            no writer stores such a row, so any is a row written into the
 *            database by hand; it covers nothing and makes {@code allValid}
 *            false
 * @param truncated
 *            true when the call stopped before the checkpoints asked for
 *            because it reached its budget of leaves per call
 * @param nextFrom
 *            number of the first checkpoint this call did not verify, to pass
 *            as {@code from} of the next call; null when the chain was verified
 *            to its end
 * @param checkpoints
 *            one result per checkpoint, oldest first
 * @since 6.8.0
 */
public record AuditCheckpointVerification(long verifiedAt, long totalCheckpoints, long fromNumber, int verified, boolean allValid,
        long uncoveredEntries, long strayCheckpointRows, boolean truncated, Long nextFrom, List<Result> checkpoints) {

    /**
     * Verdict on one checkpoint: the first check that failed, in this order.
     */
    public enum Status {
        /**
         * The signature, the chain link, the root and every leaf check out. Leaves of
         * entries redacted since are counted separately and do not change this.
         */
        VALID,
        /**
         * The checkpoint's key version is not in the vault, or the vault is
         * unavailable: the signature could not be checked here.
         */
        KEY_UNAVAILABLE,
        /**
         * The signature does not verify under the key the vault holds for the
         * checkpoint's key version, the key id differs, or a signed field is malformed:
         * the checkpoint was altered or was not made by this deployment.
         */
        SIGNATURE_INVALID,
        /**
         * The checkpoint does not continue the one before it: the predecessor is
         * missing, its statement hash is not this checkpoint's {@code previous}, or the
         * windows do not join. A checkpoint was removed, replaced or inserted.
         */
        CHAIN_BROKEN,
        /**
         * The stored leaves do not hash to the signed root, their number differs from
         * the signed count, or a leaf row is stored at a position the checkpoint does
         * not sign: the leaf list was altered.
         */
        ROOT_MISMATCH,
        /**
         * The checkpoint itself is intact, but the ledger no longer matches it: a
         * covered entry is gone, or its identity, chain position, HMAC or agent
         * signature changed other than by a recorded erasure.
         */
        ENTRIES_CHANGED,
        /**
         * The checkpoint is intact and every covered row still matches its leaf, but a
         * covered row fails the ledger's own check under the deployment's keys: its
         * HMAC does not match its content, names a key the deployment no longer holds,
         * or its agent signature does not verify. The leaf binds the HMAC, not the
         * content, so this is how rewritten content shows: under an untouched HMAC, or
         * behind a redaction marker that was written by hand.
         */
        LEDGER_CHECK_FAILED
    }

    /**
     * @param number
     *            the checkpoint's number
     * @param status
     *            the verdict
     * @param detail
     *            one sentence on what failed; null for {@link Status#VALID}
     * @param createdAt
     *            when the checkpoint was signed, epoch milliseconds
     * @param leafCount
     *            leaves the checkpoint signs
     * @param intactEntries
     *            entries whose leaf recomputes from the stored row
     * @param redactedEntries
     *            entries redacted by an erasure since the checkpoint was made: the
     *            leaf recomputes from the original HMAC the redaction marker names
     *            and the signature digest kept with the leaf. Their content is gone
     *            by design; the checkpoint still proves the original entry and its
     *            agent signature existed
     * @param missingEntries
     *            entries the ledger no longer holds
     * @param changedEntries
     *            entries whose leaf does not recompute
     * @param uncoveredEntries
     *            entries the ledger holds with a timestamp inside this checkpoint's
     *            window that are a leaf of no checkpoint: they arrived after the
     *            window was closed and too late for the look-back, or were inserted
     *            with an old timestamp. Not counted against the checkpoint, which
     *            never claimed them; nothing proves when they were written
     * @param ledgerFailedEntries
     *            covered entries that match their leaf (intact or redacted) but
     *            whose {@code /auditstore/verify} status is {@code INVALID},
     *            {@code UNKNOWN_KEY} or {@code AGENT_SIGNATURE_INVALID}. Any makes
     *            the status {@link Status#LEDGER_CHECK_FAILED}
     * @param ledgerIntegrity
     *            for the covered entries still in the ledger, how many have each
     *            {@code /auditstore/verify} status (HMAC and agent signature,
     *            checked with the deployment's keys); empty when the ledger has no
     *            signing key
     * @param missingEntryIds
     *            up to {@value #SAMPLE} ids of missing entries
     * @param changedEntryIds
     *            up to {@value #SAMPLE} ids of changed entries
     * @param uncoveredEntryIds
     *            up to {@value #SAMPLE} ids of uncovered entries
     * @param ledgerFailedEntryIds
     *            up to {@value #SAMPLE} ids of the entries counted in
     *            {@code ledgerFailedEntries}
     */
    public record Result(long number, Status status, String detail, long createdAt, long leafCount, long intactEntries, long redactedEntries,
            long missingEntries, long changedEntries, long uncoveredEntries, long ledgerFailedEntries, Map<String, Long> ledgerIntegrity,
            List<String> missingEntryIds, List<String> changedEntryIds, List<String> uncoveredEntryIds, List<String> ledgerFailedEntryIds) {

        /** How many entry ids each list names at most. */
        public static final int SAMPLE = 20;
    }
}
