/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties;

import java.time.Instant;
import java.util.Objects;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;

import java.util.List;
import java.util.Optional;

/**
 * Unified store for all user-scoped persistent data. Supports both structured
 * memory entries (with visibility, categories, agent scoping) and a flat
 * key-value property view for REST and backward compatibility.
 *
 * <p>
 * Flat property methods ({@link #readProperties}, {@link #mergeProperties},
 * {@link #deleteProperties}) provide a simplified view of {@code global}
 * entries in the {@code usermemories} collection.
 *
 * <p>
 * Structured entry methods operate on the full {@code usermemories} collection
 * with visibility, categories, and agent scoping.
 *
 * @since 6.0.0
 */
public interface IUserMemoryStore {

    /**
     * Prefix of the keys EDDI keeps for its own GDPR bookkeeping, such as the Art.
     * 18 processing-restriction flag. See {@link #isReservedKey}.
     */
    String RESERVED_KEY_PREFIX = "_gdpr_";

    /**
     * Whether a key belongs to EDDI's GDPR bookkeeping rather than to the user's
     * memories. Such keys are written only through {@link #upsertReserved}, are
     * never evicted, pruned or consolidated, and survive
     * {@link #deleteOlderThan}/{@link #deleteProperties}; only the erasure cascade
     * ({@link #deleteAllForUser}) and the admin unrestrict path remove them.
     * <p>
     * Exact prefix match, case-sensitive, like the retention sweep's filter.
     */
    static boolean isReservedKey(String key) {
        return key != null && key.startsWith(RESERVED_KEY_PREFIX);
    }

    /**
     * Prefix of the conversation properties the engine keeps for itself, such as
     * the rolling summary ({@code conversation:running_summary}) and the step it
     * covers ({@code conversation:summary_through_step}). See {@link #isEngineKey}.
     */
    String ENGINE_KEY_PREFIX = "conversation:";

    /**
     * Whether a key names one of the engine's own conversation properties. User
     * memories are loaded into the conversation's properties, so a memory under
     * such a key would overwrite the engine's value — a planted
     * {@code conversation:summary_through_step} hid the whole history from the
     * model, a planted {@code conversation:running_summary} put text into the
     * system prompt (A6). Such keys are refused on every write and skipped when
     * memories are loaded into a conversation; unlike {@linkplain #isReservedKey
     * reserved GDPR keys} an existing entry under one may still be deleted.
     * <p>
     * Exact prefix match, case-sensitive, after trimming.
     */
    static boolean isEngineKey(String key) {
        return key != null && key.trim().startsWith(ENGINE_KEY_PREFIX);
    }

    /**
     * Whether no memory may be written under {@code key}: a
     * {@linkplain #isReservedKey GDPR key} (written only through
     * {@link #upsertReserved}) or an {@linkplain #isEngineKey engine key}.
     */
    static boolean isRefusedWriteKey(String key) {
        return isReservedKey(key) || isEngineKey(key);
    }

    /**
     * Refuses a {@linkplain #isRefusedWriteKey key no memory may be written under}.
     * The stores call it on every ordinary write; callers that validate before
     * reaching the store (REST, MCP, the LLM tool) call it too, so they can answer
     * with a readable refusal rather than a store failure.
     *
     * @throws ReservedMemoryKeyException
     *             if {@code key} is reserved
     */
    static void rejectReservedKey(String key) {
        if (isRefusedWriteKey(key)) {
            throw new ReservedMemoryKeyException(key);
        }
    }

    /**
     * A write named a key reserved for GDPR bookkeeping or for the engine's own
     * conversation properties. Unchecked, and an {@link IllegalArgumentException},
     * because it is a caller error that no retry fixes — REST surfaces map it to
     * 400.
     */
    final class ReservedMemoryKeyException extends IllegalArgumentException {

        public ReservedMemoryKeyException(String key) {
            super(isEngineKey(key)
                    ? "Memory keys starting with '" + ENGINE_KEY_PREFIX + "' are the engine's own conversation properties and cannot be "
                            + "stored as memories (key: '" + key + "')."
                    : "Memory keys starting with '" + RESERVED_KEY_PREFIX + "' are reserved for GDPR bookkeeping and cannot be written "
                            + "or deleted here (key: '" + key + "').");
        }
    }

    /** Recall order that ranks primarily by {@code accessCount}. */
    String RECALL_ORDER_MOST_ACCESSED = "most_accessed";

    /**
     * How a {@link #RECALL_ORDER_MOST_ACCESSED} recall window is split between its
     * two ranking terms. Lives on the contract rather than in one store, because
     * every backend must answer the same recall order with the same entries —
     * otherwise {@code most_accessed} means something different depending on which
     * database a deployment happens to use.
     *
     * @param accessSlots
     *            slots filled by {@code accessCount} descending; {@code -1} means
     *            unlimited, {@code 0} means "skip that query entirely"
     * @param recencySlots
     *            slots reserved for the most recently updated entries, same
     *            encoding
     */
    record RecallWindow(int accessSlots, int recencySlots) {

        /**
         * Share of the window reserved for recency: 1/5th.
         * <p>
         * Without the reservation {@code most_accessed} is self-reinforcing: only
         * entries already inside the window get their {@code accessCount} incremented,
         * so a freshly written entry (count 0) can never climb in once the window is
         * full. The reserved slots are the recency term of the ranking — a new entry
         * always gets at least one chance to be recalled, and thereby to start
         * accumulating access counts.
         */
        private static final int RECENCY_RESERVATION_DIVISOR = 5;

        /**
         * @param maxEntries
         *            the caller's recall window; {@code <= 0} means "no limit"
         */
        public static RecallWindow forMaxEntries(int maxEntries) {
            if (maxEntries <= 0) {
                return new RecallWindow(-1, 0);
            }
            // Reserve recency slots only when the window can hold BOTH terms. At
            // maxEntries == 1 an unconditional Math.max(1, ...) consumed the entire
            // window, leaving zero access slots — so a `most_accessed` recall never
            // queried by access count at all and returned the most RECENT entry, the
            // exact opposite of the requested ordering. maxEntries is reachable as 1
            // from the agent's maxRecallEntries, the REST query param and the MCP
            // tool argument.
            int recencySlots = maxEntries > 1 ? Math.max(1, maxEntries / RECENCY_RESERVATION_DIVISOR) : 0;
            return new RecallWindow(maxEntries - recencySlots, recencySlots);
        }
    }

    // === Flat property view (global entries) ===

    Properties readProperties(String userId) throws IResourceStore.ResourceStoreException;

    /**
     * Upserts each pair as a {@code global} entry. Refuses a
     * {@linkplain #isReservedKey reserved key} with
     * {@link ReservedMemoryKeyException} before writing anything. The entries are
     * untainted ({@link UserMemoryEntry#origin()} cleared).
     */
    void mergeProperties(String userId, Properties properties) throws IResourceStore.ResourceStoreException;

    /**
     * {@link #mergeProperties(String, Properties)} by a writer of {@code origin}
     * ({@code null}: untainted). A store that cannot record origins refuses a
     * tainted write rather than store it as untainted.
     */
    default void mergeProperties(String userId, Properties properties, String origin) throws IResourceStore.ResourceStoreException {
        if (origin != null) {
            throw new IResourceStore.ResourceStoreException(getClass().getSimpleName() + " cannot record the origin of a property write");
        }
        mergeProperties(userId, properties);
    }

    /**
     * Deletes the user's {@code global} entries, <strong>except</strong>
     * {@linkplain #isReservedKey reserved ones}: a "clear my properties" call must
     * not lift a GDPR Art. 18 restriction that only the admin unrestrict endpoint
     * may lift, and must not do it without an audit entry.
     */
    void deleteProperties(String userId) throws IResourceStore.ResourceStoreException;

    // === Structured entries ===

    /**
     * Insert or update a memory entry. Upsert key depends on visibility:
     * <ul>
     * <li>{@code self/group}: {@code (userId, key, sourceAgentId)}</li>
     * <li>{@code global}: {@code (userId, key)}</li>
     * </ul>
     * Whatever {@linkplain UserMemoryEntry#assessment() assessment} the entry
     * carries, it is stored as {@code ACCEPTED} with no {@code supersededBy} and
     * {@code conflicted=false} ({@link UserMemoryEntry#asStatement()}) — so
     * rewriting a contested or superseded key resolves it, and an edited entry sent
     * back by a client cannot keep its old verdict. The same holds for
     * {@link #insertIfAbsent}, {@link #upsertIfOwnedBy},
     * {@link #replaceIfUnchanged} and {@link #upsertReserved}; only
     * {@link #setAssessmentIfUnchanged} records a verdict, and
     * {@link #insertCopyIfAbsent} carries one over.
     *
     * <strong>Refuses a {@linkplain #isReservedKey reserved key}</strong> with
     * {@link ReservedMemoryKeyException}, whatever the entry's category. Those keys
     * are GDPR bookkeeping written only through {@link #upsertReserved}; a global
     * entry is keyed on {@code (userId, key)}, so an ordinary upsert of
     * {@code _gdpr_processing_restricted} would not merely add a row — it would
     * overwrite the admin's restriction in place. The check sits here, at the
     * store, so that every write path (LLM tool, property setter, MCP, REST,
     * migration, Dream) is covered, including the ones added later.
     *
     * @return the entry ID (generated or existing)
     */
    String upsert(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException;

    /**
     * Writes {@code entry} only when nothing exists yet at its upsert identity —
     * {@code (userId, key)} for a {@code global} entry, {@code (userId, key,
     * sourceAgentId)} for a self or group one — and never replaces a value that is
     * there. For writers whose value must lose to anything already stored, such as
     * a migration of frozen legacy data, or that must never land on an entry they
     * did not account for, such as Dream's newly consolidated entries.
     * <p>
     * This default checks and then writes, so a concurrent writer can slip in
     * between; stores that can do it atomically override it.
     *
     * @return the id of the inserted entry, or {@code null} when one already
     *         existed
     */
    default String insertIfAbsent(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        boolean global = entry.visibility() == Visibility.global;
        boolean exists = getAllEntries(entry.userId()).stream()
                .anyMatch(e -> entry.key().equals(e.key()) && (global
                        ? e.visibility() == Visibility.global
                        : e.visibility() != Visibility.global && Objects.equals(entry.sourceAgentId(), e.sourceAgentId())));
        return exists ? null : upsert(entry);
    }

    /**
     * {@link #insertIfAbsent} for an entry copied from another user id of the same
     * person: what is stored is what {@code entry} says, its
     * {@linkplain UserMemoryEntry#assessment() assessment}, access count and
     * timestamps included (a missing timestamp is now). A copy is no new statement
     * of the fact, so a superseded entry must not become the accepted one. An
     * entry's {@code supersededBy} must already name an entry of the new user id:
     * the caller maps it. Refuses a reserved key like every other write.
     *
     * @return the id of the inserted entry, or {@code null} when one already
     *         existed
     * @throws UnsupportedOperationException
     *             from a store that does not implement it
     */
    default String insertCopyIfAbsent(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " does not copy memories");
    }

    /**
     * Writes a {@code global} entry only if its key is free or already owned by
     * {@code agentId}, deciding both in one atomic write. A global entry is keyed
     * on {@code (userId, key)} and shared across agents, so {@link #upsert} applies
     * any agent's value to it (keeping the original owner). Checking ownership
     * first and then calling {@link #upsert} leaves a window in which two agents
     * both see the key as free and the later write wins; here the store decides in
     * the write itself.
     * <p>
     * An existing entry that records no owner (null or blank {@code sourceAgentId},
     * e.g. legacy or migrated data) counts as not owned, so the write is refused. A
     * new entry is stamped with {@code agentId} as its owner. Refuses a
     * {@linkplain #isReservedKey reserved key} like {@link #upsert}.
     *
     * @param entry
     *            a {@code global} entry whose {@code sourceAgentId} is
     *            {@code agentId}
     * @param agentId
     *            the writing agent; must not be null or blank
     * @return {@code true} if the entry was inserted or updated; {@code false} if
     *         another agent, or no recorded owner, holds the key and nothing was
     *         written
     * @throws IllegalArgumentException
     *             if the entry is not {@code global}, or {@code agentId} is blank
     *             or differs from the entry's {@code sourceAgentId}
     */
    boolean upsertIfOwnedBy(UserMemoryEntry entry, String agentId) throws IResourceStore.ResourceStoreException;

    /**
     * Argument checks shared by every {@link #upsertIfOwnedBy} implementation.
     */
    static void checkOwnedWrite(UserMemoryEntry entry, String agentId) {
        if (entry == null) {
            throw new IllegalArgumentException("entry must not be null");
        }
        if (entry.visibility() != Visibility.global) {
            throw new IllegalArgumentException("upsertIfOwnedBy accepts only global entries, got " + entry.visibility());
        }
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("upsertIfOwnedBy needs the writing agent's id");
        }
        if (!agentId.equals(entry.sourceAgentId())) {
            throw new IllegalArgumentException("upsertIfOwnedBy: the entry's sourceAgentId must be the writing agent");
        }
        if (entry.userId() == null || entry.key() == null) {
            throw new IllegalArgumentException("upsertIfOwnedBy needs a userId and a key");
        }
        rejectReservedKey(entry.key());
    }

    /**
     * The one write path for {@linkplain #isReservedKey reserved keys}, for
     * {@code GdprComplianceService} alone. Refuses any other key with
     * {@link ReservedMemoryKeyException}, so it cannot be used as a way around the
     * checks {@link #upsert} applies to ordinary entries.
     *
     * @return the entry ID (generated or existing)
     */
    String upsertReserved(UserMemoryEntry entry) throws IResourceStore.ResourceStoreException;

    void deleteEntry(String entryId) throws IResourceStore.ResourceStoreException;

    /**
     * Deletes an entry only if it has not been written since it was read — its
     * {@code updatedAt} still equals {@code expectedUpdatedAt} (null matches an
     * entry stored without one).
     * <p>
     * For a background writer that decided to delete an entry from a snapshot and
     * must not delete a newer fact written in the meantime: Dream reads a user's
     * memories, spends seconds in an LLM call, then deletes by id — and a plain
     * {@link #deleteEntry} there removed whatever the conversation had stored under
     * that id since. This default checks and then deletes, so a concurrent writer
     * can still slip in between; both stores override it with a single conditional
     * delete.
     *
     * @return true if the entry was deleted; false if it changed or is gone
     */
    default boolean deleteEntryIfUnchanged(String entryId, Instant expectedUpdatedAt) throws IResourceStore.ResourceStoreException {
        Optional<UserMemoryEntry> current = findEntryById(entryId);
        if (current.isEmpty() || !Objects.equals(current.get().updatedAt(), expectedUpdatedAt)) {
            return false;
        }
        deleteEntry(entryId);
        return true;
    }

    /**
     * Overwrites the value, category, visibility, group ids, source conversation
     * conflict flag and assessment of the entry {@code entryId} with those of
     * {@code entry} — only if the stored entry's {@code updatedAt} still equals
     * {@code expectedUpdatedAt}. Its id, user, key, owner, creation time and access
     * count are kept; {@code updatedAt} becomes now. The compare-and-set
     * counterpart of {@link #upsert} onto an existing entry, for the same reason as
     * {@link #deleteEntryIfUnchanged}. Refuses a reserved key like {@link #upsert}.
     *
     * @return true if the entry was written; false if it changed or is gone
     */
    default boolean replaceIfUnchanged(String entryId, UserMemoryEntry entry, Instant expectedUpdatedAt)
            throws IResourceStore.ResourceStoreException {
        rejectReservedKey(entry.key());
        Optional<UserMemoryEntry> current = findEntryById(entryId);
        if (current.isEmpty() || !Objects.equals(current.get().updatedAt(), expectedUpdatedAt)) {
            return false;
        }
        upsert(entry);
        return true;
    }

    /**
     * Writes {@code entry} at its upsert identity (see {@link #upsert}) only if
     * that identity still holds what the caller read: nothing at all when
     * {@code expected} is {@code null}, otherwise the entry {@code expected} — the
     * same id with the same {@code updatedAt}. The compare-and-set counterpart of
     * {@link #upsert}, for a writer that decided from a read that its value may be
     * written and must lose to anything written after that read.
     * <p>
     * The owed long-term make-up write of a conversation is such a writer: it reads
     * the user's entries, finds nothing newer than its change, and writes. With a
     * plain {@link #upsert} another conversation's value written between the read
     * and the write was overwritten by the older one.
     * <p>
     * An empty slot is filled with {@link #insertIfAbsent}, an occupied one through
     * {@link #replaceIfUnchanged}, so the write is atomic in every store that
     * overrides both — the MongoDB and PostgreSQL stores do. On MongoDB, filling an
     * empty slot is atomic only under its unique identity indexes
     * ({@code UserMemoryIdentityIndexes}), which a deployment still holding
     * duplicate entries it could not merge runs without. A {@code null}
     * {@code updatedAt} on {@code expected} matches an entry stored without one.
     * Refuses a {@linkplain #isRefusedWriteKey reserved key} like {@link #upsert}.
     *
     * @param expected
     *            the entry read at {@code entry}'s identity, or {@code null} if the
     *            read found none
     * @return true if the entry was written; false if the identity changed since
     *         the read (an entry appeared, was rewritten, or was deleted) and
     *         nothing was written
     * @throws IllegalArgumentException
     *             if {@code expected} is not at {@code entry}'s identity
     */
    default boolean upsertIfUnchanged(UserMemoryEntry entry, UserMemoryEntry expected) throws IResourceStore.ResourceStoreException {
        checkConditionalUpsert(entry, expected);
        if (expected == null) {
            return insertIfAbsent(entry) != null;
        }
        return replaceIfUnchanged(expected.id(), entry, expected.updatedAt());
    }

    /**
     * Argument checks of {@link #upsertIfUnchanged}: {@code expected}, when given,
     * must be the entry an {@link #upsert} of {@code entry} would replace — same
     * user and key, and the shared global entry for a global write or the writing
     * agent's own non-global entry otherwise.
     */
    static void checkConditionalUpsert(UserMemoryEntry entry, UserMemoryEntry expected) {
        if (entry == null) {
            throw new IllegalArgumentException("entry must not be null");
        }
        if (entry.userId() == null || entry.key() == null) {
            throw new IllegalArgumentException("upsertIfUnchanged needs a userId and a key");
        }
        rejectReservedKey(entry.key());
        if (expected == null) {
            return;
        }
        if (expected.id() == null) {
            throw new IllegalArgumentException("upsertIfUnchanged: the expected entry has no id");
        }
        if (!atUpsertIdentity(entry, expected)) {
            throw new IllegalArgumentException("upsertIfUnchanged: the expected entry is not at the entry's upsert identity");
        }
    }

    /**
     * Whether {@code other} is the entry an {@link #upsert} of {@code entry} would
     * replace: same user and key, and the shared global entry for a global write or
     * the writing agent's own non-global entry otherwise.
     */
    static boolean atUpsertIdentity(UserMemoryEntry entry, UserMemoryEntry other) {
        if (entry == null || other == null || entry.userId() == null || entry.key() == null) {
            return false;
        }
        boolean global = entry.visibility() == Visibility.global;
        return entry.userId().equals(other.userId()) && entry.key().equals(other.key()) && (global
                ? other.visibility() == Visibility.global
                : other.visibility() != Visibility.global && Objects.equals(entry.sourceAgentId(), other.sourceAgentId()));
    }

    /**
     * Sets the {@linkplain UserMemoryEntry#assessment() assessment} (and
     * {@code supersededBy}) of the entry {@code entryId} only if its
     * {@code updatedAt} still equals {@code expectedUpdatedAt}; {@code conflicted}
     * follows it ({@code true} exactly for {@code CONTESTED}). Nothing else changes
     * — <strong>{@code updatedAt} included</strong>: an assessment is Dream's
     * verdict about the fact, not a new statement of it, so it must not make a
     * stale entry look fresh to pruning or move it in a {@code most_recent} recall.
     * A conversation write in the meantime bumps {@code updatedAt}, so the
     * compare-and-set still loses to it.
     * <p>
     * There is no default built on {@link #upsert}: every value write stores
     * {@code ACCEPTED} ({@link UserMemoryEntry#asStatement()}), so this is the one
     * write that can record a verdict, and a store must implement it as one
     * conditional update. Both stores do; this default refuses.
     *
     * @return true if the entry was written; false if it changed or is gone
     * @throws UnsupportedOperationException
     *             from a store that does not implement it
     */
    default boolean setAssessmentIfUnchanged(String entryId, UserMemoryEntry.Assessment assessment, String supersededBy,
                                             Instant expectedUpdatedAt)
            throws IResourceStore.ResourceStoreException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " does not record memory assessments");
    }

    /**
     * Finds a memory entry by its ID. Used for ownership validation before
     * deletion.
     *
     * @return the entry, or empty if not found
     * @since 6.1.0
     */
    Optional<UserMemoryEntry> findEntryById(String entryId) throws IResourceStore.ResourceStoreException;

    // === Queries ===

    /**
     * Returns entries visible to the given agent in the given groups. Combines the
     * user's own scope — self(agentId) + group(groupIds) + global — with,
     * additively, TEAM-OWNED entries (I8): lessons stored under the synthetic owner
     * {@link #TEAM_OWNER_PREFIX}{@code +groupId} with {@code group} visibility, for
     * each supplied group. The team branch never widens the user's own scope — a
     * personal entry of another human user is unreachable through it, because team
     * owner ids are derived from the supplied group ids, not caller-supplied.
     * <p>
     * A document library's memory cards (category
     * {@code UserMemoryWriteRules.DOCUMENT_CATEGORY}) are never returned: they
     * would take places in the recall window, and a conversation loads them on
     * their own, capped ({@link #getEntriesByCategory}). Left out in the query, so
     * {@code maxEntries} counts memories only.
     *
     * @param recallOrder
     *            "most_recent" (updatedAt DESC) or "most_accessed" (accessCount
     *            DESC)
     * @param maxEntries
     *            maximum entries to return
     *            <p>
     *            Leaves out every {@linkplain UserMemoryEntry#isTainted() tainted}
     *            entry, in the query and before {@code maxEntries}: the view of a
     *            reader no mail started. A tainted reader, an administrator's view
     *            and the engine's own bookkeeping use
     *            {@link #getVisibleEntries(String, String, List, String, int, boolean)}.
     */
    List<UserMemoryEntry> getVisibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #getVisibleEntries}, with the tainted entries too when
     * {@code includeTainted}. A store that cannot filter by origin answers the
     * untainted view: a reader shown too little is safe, one shown too much is not.
     */
    default List<UserMemoryEntry> getVisibleEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                    boolean includeTainted)
            throws IResourceStore.ResourceStoreException {
        return getVisibleEntries(userId, agentId, groupIds, recallOrder, maxEntries);
    }

    /**
     * {@link #getVisibleEntries} for an agent that requires peer verification:
     * without the user's entries whose value another agent wrote
     * ({@link UserMemoryEntry#writtenByAgentOtherThan}), since no signature covers
     * them. The team's lessons are kept. The entries are left out in the query,
     * before {@code maxEntries} is applied, so other agents' entries do not take
     * the places of the ones the reader is shown. Tainted entries are left out as
     * well, as {@link #getVisibleEntries} does.
     */
    List<UserMemoryEntry> getVisibleEntriesForVerifyingReader(String userId, String agentId, List<String> groupIds, String recallOrder,
                                                              int maxEntries)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #getVisibleEntriesForVerifyingReader}, with the tainted entries too
     * when {@code includeTainted}; the untainted view where a store cannot filter.
     */
    default List<UserMemoryEntry> getVisibleEntriesForVerifyingReader(String userId, String agentId, List<String> groupIds, String recallOrder,
                                                                      int maxEntries, boolean includeTainted)
            throws IResourceStore.ResourceStoreException {
        return getVisibleEntriesForVerifyingReader(userId, agentId, groupIds, recallOrder, maxEntries);
    }

    /**
     * The entries the given groups share, and nothing else: of what
     * {@link #getVisibleEntries} (or, for {@code verifyingReader},
     * {@link #getVisibleEntriesForVerifyingReader}) would return, only those with
     * {@code group} visibility — the user's own group entries and the team's
     * lessons. What a turn recalls when somebody other than the user reads its
     * answer.
     * <p>
     * The restriction is part of the query, so the recall window — the limit, and
     * for {@code most_accessed} its recency reservation and the access counts it
     * raises — is computed over the group's entries alone: a personal entry never
     * takes the place of a group one, and is never counted as accessed by a turn
     * that was not shown it. No groups: nothing.
     * <p>
     * This default serves a store that cannot put the restriction into its query:
     * it filters the bounded result, which may show too little and never too much.
     * Both shipped stores override it.
     */
    default List<UserMemoryEntry> getGroupEntries(String userId, String agentId, List<String> groupIds, String recallOrder, int maxEntries,
                                                  boolean includeTainted, boolean verifyingReader)
            throws IResourceStore.ResourceStoreException {
        if (groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<UserMemoryEntry> visible = verifyingReader
                ? getVisibleEntriesForVerifyingReader(userId, agentId, groupIds, recallOrder, maxEntries, includeTainted)
                : getVisibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, includeTainted);
        return visible.stream().filter(entry -> entry.visibility() == Visibility.group).toList();
    }

    /**
     * {@link #filterEntries} over the entries the given groups share (see
     * {@link #getGroupEntries}): the same search rule, newest first, with the
     * restriction in the query so the page counts group entries only. A search is
     * not a recall: it raises no access count. A blank query matches every such
     * entry; one without a letter or digit matches nothing, as in
     * {@link #filterEntries}. Never more than {@link #MAX_FILTER_RESULTS}, a blank
     * query included. No groups: nothing.
     * <p>
     * This default filters {@link #filterEntries}' page (too little, never too
     * much); both shipped stores override it.
     */
    default List<UserMemoryEntry> searchGroupEntries(String userId, String agentId, List<String> groupIds, String query, boolean includeTainted,
                                                     boolean verifyingReader)
            throws IResourceStore.ResourceStoreException {
        if (groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        return filterEntries(userId, query).stream()
                .filter(entry -> entry.visibility() == Visibility.group && entry.groupIds() != null
                        && entry.groupIds().stream().anyMatch(groupIds::contains))
                .filter(entry -> includeTainted || !entry.isTainted()).filter(entry -> !verifyingReader || !entry.writtenByAgentOtherThan(agentId))
                .filter(entry -> !UserMemoryWriteRules.isDocumentCategory(entry.category())).limit(MAX_FILTER_RESULTS).toList();
    }

    /**
     * Owner prefix for TEAM-OWNED memory (I8): a group's retro lessons are stored
     * under the synthetic user {@code "group:"+groupId} so they belong to the team,
     * not to whichever human happened to run the discussion — and survive that
     * human's GDPR erasure without carrying their identity.
     */
    String TEAM_OWNER_PREFIX = "group:";

    /**
     * Most entries {@link #filterEntries} returns for a non-blank query. The search
     * is reachable by an LLM tool and by MCP, and a one-letter query matches almost
     * every entry of a user who has many.
     */
    int MAX_FILTER_RESULTS = 200;

    /**
     * Text filter across keys and values: every term of {@code query} (see
     * {@code MemorySearchTerms}) must appear, case-insensitively, in the entry's
     * key, in its value when that is a string, or in a string element of its value
     * when that is an array. Numbers, booleans and the keys or values of an object
     * value are not searched — the same on both datastores (PostgreSQL used to
     * match against the value's JSON text, so {@code "true"} found every boolean
     * and a key name inside an object value matched). Newest first, at most
     * {@link #MAX_FILTER_RESULTS} entries. A blank query returns every entry.
     */
    List<UserMemoryEntry> filterEntries(String userId, String query) throws IResourceStore.ResourceStoreException;

    List<UserMemoryEntry> getEntriesByCategory(String userId, String category) throws IResourceStore.ResourceStoreException;

    /**
     * A page of every user's document memory cards (category
     * {@code UserMemoryWriteRules.DOCUMENT_CATEGORY}), in the order of their ids.
     * For reconciliation only.
     *
     * @param afterEntryIdOrNull
     *            the last id of the page before; {@code null} for the first page
     */
    List<UserMemoryEntry> pageOfDocumentCards(String afterEntryIdOrNull, int limit) throws IResourceStore.ResourceStoreException;

    Optional<UserMemoryEntry> getByKey(String userId, String key) throws IResourceStore.ResourceStoreException;

    /**
     * Returns all entries for a user (admin/export use case).
     */
    List<UserMemoryEntry> getAllEntries(String userId) throws IResourceStore.ResourceStoreException;

    /**
     * One page of a user's entries, <b>newest first</b> (by last update, then by
     * id, so entries updated at the same instant keep their places and no entry is
     * skipped or repeated between two pages of an unchanged store), read in the
     * store so that only the page is loaded. Scoped exactly as
     * {@link #getAllEntries}: the user's own entries, nothing else. The default
     * reads everything and slices; both datastores override it, with an index on
     * that order.
     *
     * @param offset
     *            entries to skip (negative counts as 0)
     * @param limit
     *            most entries to return (below 1 returns none)
     */
    default List<UserMemoryEntry> getEntriesPage(String userId, int offset, int limit) throws IResourceStore.ResourceStoreException {
        List<UserMemoryEntry> all = getAllEntries(userId);
        int from = Math.min(Math.max(offset, 0), all.size());
        int to = limit < 1 ? from : (int) Math.min((long) from + limit, all.size());
        return List.copyOf(all.subList(from, to));
    }

    // === GDPR ===

    /**
     * Deletes every entry of the user, reserved keys included. For the GDPR erasure
     * cascade; a "delete all my memories" surface uses
     * {@link #deleteAllExceptReserved} instead.
     */
    void deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException;

    /**
     * Deletes every entry of the user except the {@linkplain #isReservedKey
     * reserved ones}, for the REST and MCP "delete all memories" surfaces. Those
     * are memory housekeeping, not an Art. 17 erasure: going through
     * {@link #deleteAllForUser} let a restricted user lift their own Art. 18
     * restriction by clearing their memories, with no admin and no audit entry.
     * <p>
     * A document library's memory cards are kept too: a card goes with its library
     * document, and only the library (or the erasure cascade) removes it.
     * <p>
     * Entry by entry rather than one filtered delete so the contract needs no new
     * query in every backend; a user's memories are bounded by
     * {@code maxEntriesPerUser}.
     *
     * @return how many entries were deleted
     */
    default long deleteAllExceptReserved(String userId) throws IResourceStore.ResourceStoreException {
        long deleted = 0;
        for (UserMemoryEntry entry : getAllEntries(userId)) {
            if (entry.id() != null && !isReservedKey(entry.key()) && !UserMemoryWriteRules.isDocumentCategory(entry.category())
                    && !UserMemoryWriteRules.isDocumentCardKey(entry.key())) {
                deleteEntry(entry.id());
                deleted++;
            }
        }
        return deleted;
    }

    long countEntries(String userId) throws IResourceStore.ResourceStoreException;

    /**
     * Delete user memory entries older than the given number of days. Used by
     * scheduled retention cleanup.
     * <p>
     * <strong>Important:</strong> Entries with keys starting with {@code _gdpr_}
     * are excluded from deletion to prevent accidental lifting of GDPR processing
     * restrictions (Art. 18).
     *
     * @param olderThanDays
     *            entries with updatedAt older than this many days ago are deleted
     * @return number of entries deleted
     */
    long deleteOlderThan(int olderThanDays) throws IResourceStore.ResourceStoreException;
}
