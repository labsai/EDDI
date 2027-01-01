/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditEntryRef;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Write-once, append-only contract for the audit ledger.
 * <p>
 * Implementations <strong>MUST NOT</strong> provide delete operations, and no
 * update beyond the two GDPR mutations described below. This is a deliberate
 * design constraint for EU AI Act record-keeping: once an audit entry is
 * persisted, it must remain otherwise unmodifiable.
 * <p>
 * <strong>GDPR Art. 17 exception:</strong> Audit entries are retained under the
 * legal obligation to maintain decision traceability (EU AI Act Articles
 * 12/19), but not with the erased person's data in them. Upon an erasure the
 * user identifier is pseudonymized ({@link #pseudonymizeByUserId}) and the
 * recorded content — prompt, response, LLM detail, tool calls — is replaced by
 * a redaction marker ({@link #redactEntry}). Rows are never deleted, so the
 * per-conversation chain stays gap-free. Those two are the only permitted
 * mutations.
 * <p>
 * Both MongoDB and PostgreSQL implementations enforce insert-only semantics
 * apart from those two mutations.
 *
 * @author ginccc
 * @since 6.0.0
 */
public interface IAuditStore {

    /**
     * Append a single audit entry to the ledger.
     *
     * @param entry
     *            the entry to persist (its HMAC is null when no signing key is
     *            configured)
     */
    void appendEntry(AuditEntry entry);

    /**
     * Append a batch of audit entries to the ledger in a single operation.
     *
     * @param entries
     *            the entries to persist
     */
    void appendBatch(List<AuditEntry> entries);

    /**
     * The text this store holds for a string it is given, when that is not always
     * the string itself; {@code null} (the default) when every string is stored as
     * given.
     * <p>
     * PostgreSQL cannot hold U+0000 or an unpaired surrogate and stores U+FFFD in
     * their place; MongoDB keeps them. The ledger applies this function to every
     * identifier and to every string (map keys included) of the normalised payload
     * <em>before</em> it assigns the chain position and signs: what is signed must
     * be exactly what is stored, or the row would read back as tampered. It must
     * therefore be the very function the store's write path applies, and
     * idempotent.
     */
    default UnaryOperator<String> storableText() {
        return null;
    }

    /**
     * Retrieve audit entries for a conversation, ordered by timestamp descending.
     *
     * @param conversationId
     *            the conversation to query
     * @param skip
     *            number of entries to skip (pagination)
     * @param limit
     *            maximum entries to return
     * @return list of audit entries, newest first
     */
    List<AuditEntry> getEntries(String conversationId, int skip, int limit);

    /**
     * A conversation's entries in chain order — sequence descending, the newest
     * position first — for verifying the chain.
     * <p>
     * {@link #getEntries} orders by timestamp, which is floored to milliseconds:
     * entries of one turn's fast tasks share it, and a window that cut through such
     * a tie group kept some of its sequences and dropped others, which the chain
     * check then reported as a deleted entry in an intact conversation. Ordered by
     * sequence, every window is a contiguous stretch of the chain.
     * <p>
     * The default falls back to {@link #getEntries}, for stores that keep no
     * sequence.
     */
    default List<AuditEntry> getEntriesInChainOrder(String conversationId, int skip, int limit) {
        return getEntries(conversationId, skip, limit);
    }

    /**
     * Retrieve audit entries for a specific Agent version, ordered by timestamp
     * descending.
     *
     * @param agentId
     *            the Agent identifier
     * @param agentVersion
     *            the Agent version (null = all versions)
     * @param skip
     *            number of entries to skip
     * @param limit
     *            maximum entries to return
     * @return list of audit entries, newest first
     */
    List<AuditEntry> getEntriesByAgent(String agentId, Integer agentVersion, int skip, int limit);

    /**
     * Count the total number of audit entries for a conversation.
     *
     * @param conversationId
     *            the conversation to count
     * @return the number of entries
     */
    long countByConversation(String conversationId);

    /**
     * Retrieve audit entries for a specific user, ordered by timestamp descending.
     * Used by GDPR Art. 15 export to include processing records.
     *
     * @param userId
     *            the user to query
     * @param skip
     *            number of entries to skip (pagination)
     * @param limit
     *            maximum entries to return
     * @return list of audit entries, newest first
     */
    List<AuditEntry> getEntriesByUserId(String userId, int skip, int limit);

    /**
     * Retrieve the entries one kind of task wrote, ordered by timestamp descending
     * — optionally only those of one user. Backs the administrative-action listing
     * ({@code taskId} {@code ai.labs.admin}, {@code userId} the actor): those
     * records have no conversation and no agent, so neither of the other queries
     * reaches them.
     *
     * @param taskId
     *            the task id to select
     * @param userId
     *            the user (for an admin action, the actor) to narrow to, or null
     *            for all
     * @param skip
     *            number of entries to skip
     * @param limit
     *            maximum entries to return
     * @return list of audit entries, newest first
     */
    default List<AuditEntry> getEntriesByTask(String taskId, String userId, int skip, int limit) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot list entries by task");
    }

    /**
     * {@link #getEntriesByTask(String, String, int, int)}, narrowed to the entries
     * whose {@code output.documentId} is {@code documentId}: the team-library
     * records of one document. The store selects before it pages. The task index
     * already narrows the read to that task's own entries, so there is no index of
     * its own for the document.
     *
     * @param documentId
     *            the document digest a record carries, or null for all
     * @return list of audit entries, newest first
     */
    default List<AuditEntry> getEntriesByTask(String taskId, String userId, String documentId, int skip, int limit) {
        if (documentId == null) {
            return getEntriesByTask(taskId, userId, skip, limit);
        }
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot list entries by document");
    }

    // === GDPR ===

    /**
     * Pseudonymize all audit entries for a user (GDPR Art. 17). This is the first
     * of the two permitted mutations on the otherwise immutable ledger (the other
     * is {@link #redactEntry}), justified by GDPR Art. 17(3)(e) — legal obligation
     * to retain records while removing personally identifiable information.
     *
     * @param userId
     *            the original user identifier
     * @param pseudonym
     *            the pseudonymized replacement for rows that are not covered by a
     *            keyed pseudonym (the unkeyed SHA-256 form or the ledger's own);
     *            stores that know the audit keys write each v5 row's keyed
     *            pseudonym instead
     * @return number of entries pseudonymized
     */
    long pseudonymizeByUserId(String userId, String pseudonym);

    /**
     * Replace one stored entry with its GDPR-redacted form (Art. 17) — the second,
     * and last, permitted mutation of the ledger.
     * <p>
     * Pseudonymising {@code userId} alone left the verbatim prompt, response, LLM
     * detail and tool calls of an erased user in the ledger. Erasure therefore
     * rewrites exactly these fields of each of the user's rows, and nothing else:
     * {@code userId}, {@code input}, {@code output}, {@code llmDetail},
     * {@code toolCalls}, {@code hmac} and {@code agentSignature}. The id,
     * conversation, agent, task, timing, cost, actions, timestamp and — the chain
     * position — {@code sequence} are kept, so the conversation's chain stays
     * gap-free and the record of <em>what ran when</em> survives. The redacted form
     * itself is built and, when the original verified, re-signed by
     * {@code AuditLedgerService.eraseUser}; a store only persists it.
     * <p>
     * The write is conditional on the stored HMAC still being {@code expectedHmac}
     * (null matches a row stored without one), so a row that changed after it was
     * read is never overwritten blindly.
     *
     * @param redacted
     *            the redacted entry, carrying the id of the row to replace
     * @param expectedHmac
     *            the HMAC the row carried when it was read
     * @return true if the row was replaced, false if it no longer matched
     * @throws UnsupportedOperationException
     *             from a store that cannot redact; erasure then reports the audit
     *             step as failed instead of claiming a complete erasure
     */
    default boolean redactEntry(AuditEntry redacted, String expectedHmac) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot redact audit entries");
    }

    // === Tamper detection ===

    /**
     * Whether this store round-trips {@link AuditEntry#sequence()}.
     * <p>
     * The sequence is part of the signed payload, so a store that silently dropped
     * it on write would make every one of its rows verify as tampered.
     * Implementations therefore <em>opt in</em>: only when this returns true does
     * {@code AuditLedgerService} assign a real sequence — otherwise entries are
     * signed as {@link AuditEntry#UNSEQUENCED} and stay verifiable, at the cost of
     * not being chained.
     *
     * @return true if the sequence survives a write/read round trip
     */
    default boolean supportsSequence() {
        return false;
    }

    /**
     * The highest chain position this store holds for a conversation, or
     * {@link AuditEntry#UNSEQUENCED} when it holds none (or cannot answer).
     * <p>
     * This is what a sequence counter must be seeded from.
     * {@link #countByConversation} counts <em>persisted rows</em>, which is a
     * different number the moment any position was handed out but never stored:
     * with positions 0-9 issued and 3 and 5 dead-lettered, the count is 8 while the
     * next free position is 10 — so a re-seed from the count hands 8 and 9 out a
     * second time, and {@code /auditstore/verify} grades duplicates exactly like
     * deletions ({@code BROKEN}). The ledger would then accuse the deployment of
     * tampering because of its own bookkeeping. Seeding from {@code max + 1} cannot
     * do that, and unlike the in-memory "undelivered" pin it survives a restart.
     * <p>
     * <strong>KNOWN LIMITATION — sequence allocation is not cluster-safe.</strong>
     * This is a read, not an atomic reservation: entries sit in a node-local queue
     * for up to {@code eddi.audit.flush-interval-seconds} before the store can see
     * them, so two nodes serving consecutive turns of one conversation inside that
     * window both read the same maximum and both hand out the positions after it.
     * Neither backend indexes {@code (conversationId, sequence)} uniquely, so the
     * duplicate is accepted and {@code /auditstore/verify} grades the conversation
     * {@code BROKEN}. <strong>A multi-replica deployment therefore needs
     * conversation affinity for chain integrity today</strong> — individual HMACs
     * still verify; it is the chain-continuity check that is affected.
     * <p>
     * <strong>Deferred fix, and why.</strong> Removing that requirement needs a
     * storage-level atomic counter — PostgreSQL {@code UPDATE ... RETURNING} on a
     * per-conversation counter row, MongoDB {@code findOneAndUpdate} with
     * {@code $inc} — plus a unique {@code (conversationId, sequence)} constraint
     * and a retry on collision. It is a separate change because it moves a store
     * round trip from once per conversation to once per <em>entry</em>, on the
     * pipeline thread, and it is a schema change on both backends. The unique
     * constraint must not be added on its own either: without the allocator that
     * makes collisions impossible, a rejected insert silently drops an audit
     * record, which is worse than the duplicate it prevents — a duplicate at least
     * surfaces as a detectable {@code BROKEN} verdict.
     * <p>
     * <strong>Until then the condition is detected, not silent.</strong>
     * {@code AuditLedgerService.detectForeignSequenceAllocation} re-reads this
     * value after each flush and, when the store already holds a position this node
     * has not handed out yet, logs a WARN naming the conversation and increments
     * {@code eddi_audit_sequence_collisions_total}. A non-zero counter means
     * "multi-replica without conversation affinity". It is a partial detector — two
     * nodes that hand out an identical range are still only caught at verify time —
     * and no substitute for the fix above.
     * <p>
     * The default returns {@link AuditEntry#UNSEQUENCED} so a store that does not
     * implement it falls back to the count — the previous behaviour, and harmless
     * for stores that do not persist a sequence at all.
     *
     * @param conversationId
     *            the conversation to ask about
     * @return the highest stored sequence, or {@link AuditEntry#UNSEQUENCED}
     */
    default long maxSequence(String conversationId) {
        return AuditEntry.UNSEQUENCED;
    }

    /**
     * What {@link #maxSequenceOrNoEntries} returns when the store holds no entry at
     * all for the conversation.
     */
    long NO_ENTRIES = -2L;

    /**
     * {@link #maxSequence}, plus one more answer from the same read:
     * {@link #NO_ENTRIES} when the store holds no row for the conversation at all.
     * <p>
     * The ledger seeds a counter from {@code max + 1} and falls back to
     * {@link #countByConversation} when the maximum is
     * {@link AuditEntry#UNSEQUENCED} — legacy rows that predate the sequence, or a
     * store that cannot answer. For a brand-new conversation that fallback is a
     * second read that can only return 0; this lets a store say "nothing here" so
     * the count is skipped.
     * <p>
     * The default delegates to {@link #maxSequence} and so never answers
     * {@link #NO_ENTRIES}: a store that does not override this keeps the count
     * fallback exactly as before. An override must return {@link #NO_ENTRIES} only
     * when it KNOWS there are no rows — an UNSEQUENCED answer for rows that exist
     * must stay UNSEQUENCED, or a legacy chain would be re-seeded at 0 and re-issue
     * positions its rows already hold. So {@link #NO_ENTRIES} is decided by whether
     * a row was found, never by the value read: a stored sequence of -2 — a corrupt
     * or hand-edited row — must not read as "no rows". Every negative maximum
     * answers {@link AuditEntry#UNSEQUENCED}.
     *
     * @param conversationId
     *            the conversation to ask about
     * @return the highest stored sequence; {@link AuditEntry#UNSEQUENCED} when rows
     *         exist but none carries one (or the store cannot tell);
     *         {@link #NO_ENTRIES} when there is no row
     */
    default long maxSequenceOrNoEntries(String conversationId) {
        long max = maxSequence(conversationId);
        return max < 0 ? AuditEntry.UNSEQUENCED : max;
    }

    /**
     * {@link #maxSequence} for several conversations in one round trip.
     * <p>
     * {@code AuditLedgerService.detectForeignSequenceAllocation} asks after every
     * flush for every conversation in the batch; one query per conversation was
     * about one read per turn under load. Backends override this with a single
     * query; the default asks per conversation, as before.
     *
     * @param conversationIds
     *            the conversations to ask about
     * @return the highest stored sequence per conversation — every requested id is
     *         a key, with {@link AuditEntry#UNSEQUENCED} where none is stored
     */
    default Map<String, Long> maxSequences(Collection<String> conversationIds) {
        Map<String, Long> result = new LinkedHashMap<>();
        for (String conversationId : conversationIds) {
            result.put(conversationId, maxSequence(conversationId));
        }
        return result;
    }

    /**
     * The lowest sequence number whose entry carries a signature, for several
     * conversations in one round trip. Verification asks when the entries it was
     * given do not tell.
     * <p>
     * The read ends at the first signed entry of each conversation; a conversation
     * without one is read to its end.
     *
     * @return only the conversations that have a signed entry with a sequence
     *         number; empty when the store cannot tell (the default)
     */
    default Map<String, Long> firstSignedSequences(Collection<String> conversationIds) {
        return Map.of();
    }

    // === Checkpoints ===

    /**
     * The integrity fields of the entries whose timestamp lies in
     * {@code [fromInclusive, toExclusive)}, oldest first, without their content.
     * Backs the audit checkpoints, which walk the ledger by time.
     * <p>
     * The order among entries of one timestamp is unspecified, and {@code limit}
     * may cut such a group in two: a caller that needs whole groups drops the last
     * timestamp of a full page and reads on from it.
     *
     * @param fromInclusive
     *            start of the range
     * @param toExclusive
     *            end of the range
     * @param limit
     *            maximum entries to return, at least 1
     * @return the first {@code limit} entries of the range by timestamp
     * @throws UnsupportedOperationException
     *             from a store that cannot read by time; checkpoints then report a
     *             failed run instead of an empty ledger
     */
    default List<AuditEntryRef> getEntryRefsByTimeRange(Instant fromInclusive, Instant toExclusive, int limit) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot read audit entries by time");
    }

    /**
     * The stored entries with these ids, in no particular order; an id the ledger
     * does not hold is simply absent from the result. Backs checkpoint
     * verification, which names each entry it expects.
     *
     * @throws UnsupportedOperationException
     *             from a store that cannot read by id
     */
    default List<AuditEntry> getEntriesByIds(Collection<String> ids) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot read audit entries by id");
    }
}
