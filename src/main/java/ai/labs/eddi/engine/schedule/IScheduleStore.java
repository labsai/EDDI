/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule;

import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.datastore.IResourceStore;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Store interface for schedule configurations and fire logs. Implementations
 * must provide atomic CAS (compare-and-swap) claiming so exactly one instance
 * owns a schedule per fire. Note this yields <strong>at-least-once</strong>
 * delivery, not exactly-once: an expired lease may be stolen (see
 * {@link #tryClaim}) while a wedged original fire can still commit, so fire
 * targets must be idempotent.
 *
 * @author ginccc
 * @since 6.0.0
 */
public interface IScheduleStore {

    // --- CRUD ---

    String createSchedule(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException;

    /**
     * Inserts the schedule under the id it already carries, unless a schedule with
     * that id exists. The insert and the existence check are one atomic operation
     * (MongoDB's unique {@code _id}, PostgreSQL's primary key with
     * {@code ON CONFLICT DO NOTHING}), so two writers that derive the same id — the
     * original arm of a continuation and the recovery sweep, or two nodes sweeping
     * at once — write one row between them.
     *
     * @param schedule
     *            a schedule whose {@code id} is set by the caller
     * @return {@code true} when this call wrote the row, {@code false} when a
     *         schedule with that id already existed
     * @throws IllegalArgumentException
     *             when the schedule carries no id
     */
    boolean createScheduleIfAbsent(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException;

    /**
     * Reads a schedule as it is stored now — from the primary where the backend has
     * replicas. A fire resolves its run from this row, and {@code /enable} and
     * {@code /dismiss} re-arm from it, so a read that lags a claim or an edit must
     * not answer.
     */
    ScheduleConfiguration readSchedule(String scheduleId) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * {@link #readSchedule}, answered by the copy every write lands on first, so a
     * row written or changed a moment ago is seen as it is now. For a decision that
     * reads a missing row as "gone" or a stale reason as "withdrawn": a MongoDB
     * read from a secondary could otherwise be answered by one that has not seen
     * the insert yet. A store with one copy (PostgreSQL) answers it like
     * {@link #readSchedule}.
     */
    default ScheduleConfiguration readScheduleFromPrimary(String scheduleId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return readSchedule(scheduleId);
    }

    /**
     * Replace the editable configuration of a schedule.
     * <p>
     * Writes neither {@code enabled} nor the fire lifecycle ({@code fireStatus},
     * {@code failCount}, the claim record): the stored values are kept by the same
     * atomic write. {@code enabled} changes only through
     * {@link #setScheduleEnabled} (and {@code markCompleted} for a finished
     * one-shot), so a caller holding a copy read before a concurrent disable cannot
     * re-enable the schedule by writing that copy back.
     * <p>
     * {@code nextFire} is written only while the row is not on an unresolved run
     * ({@link ScheduleConfiguration.FireStatus#holdsUnresolvedRun}), judged on the
     * row's status when it is written: a {@code CLAIMED}, {@code FAILED} or
     * {@code DEAD_LETTERED} row keeps the due time that names its run, so the run's
     * retries, a takeover of its claim and a reset's check keep its idempotency
     * key. The rest of the update, the edited timing included, is written in the
     * same atomic operation, so the configuration and the due time can never be
     * split across two writes. The resolution of the run computes the next due time
     * from the timing stored by then, not from the configuration it fired with (see
     * {@link #completeIfTimingUnchanged}).
     */
    void updateSchedule(String scheduleId, ScheduleConfiguration schedule)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * Atomic field-level update to enable/disable a schedule. Avoids
     * read-then-write races.
     * <p>
     * Enabling always clears the failure state — {@code fireStatus} back to
     * PENDING, {@code failCount} to 0, {@code nextRetryAt} cleared — whether or not
     * a {@code nextFire} is supplied. Gating that reset on a non-null nextFire left
     * a re-enabled schedule stuck in FAILED/DEAD_LETTERED and therefore
     * unclaimable.
     * <p>
     * The one exception is a row a fire holds at that moment (CLAIMED): its fire
     * state, {@code nextFire} and the occurrence ids included, is left to that
     * fire. Resetting it would let a second fire start while the first is still
     * running. This is the deploy hook's enable (an agent redeployed while one of
     * its schedules fires); the operator's {@code /enable} goes through
     * {@link #enableIfTimingUnchanged}, which releases the claim instead.
     *
     * @param scheduleId
     *            the schedule to update
     * @param enabled
     *            new enabled state
     * @param nextFire
     *            recomputed nextFire (only applied when enabling), may be null
     */
    default void setScheduleEnabled(String scheduleId, boolean enabled, Instant nextFire)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        setScheduleEnabled(scheduleId, enabled, nextFire, null);
    }

    /**
     * {@link #setScheduleEnabled(String, boolean, Instant)}, recording why the
     * system disabled the schedule ({@code ScheduleConfiguration#disabledReason}).
     * Enabling always clears the reason; disabling stores {@code disabledReason},
     * where {@code null} means a person switched it off.
     */
    void setScheduleEnabled(String scheduleId, boolean enabled, Instant nextFire, String disabledReason)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * Moves a schedule that is disabled for exactly {@code expectedReason} on to
     * {@code newReason}, or enables it when {@code newReason} is {@code null} — one
     * conditional write, never an insert. Nothing else about the row changes: its
     * next fire, fire status and fail count stay as they are, unlike
     * {@link #setScheduleEnabled}, which resets them.
     * <p>
     * Self-continuation's crash recovery writes its row disabled and enables it
     * only through this, and a cancel moves such a row to a withdrawn reason
     * through it, so whichever of the two writes first decides whether the row can
     * ever fire.
     *
     * @return whether this call changed the row — {@code false} when it is missing,
     *         enabled, or disabled for another reason
     */
    boolean transitionDisabledSchedule(String scheduleId, String expectedReason, String newReason) throws IResourceStore.ResourceStoreException;

    /**
     * Gives a next fire time to a schedule that has none — and only to one that has
     * none.
     *
     * <p>
     * A repair sweep runs on every node, so the same unarmed row is read by all of
     * them at once and each computes its own next occurrence from its own
     * {@code Instant.now()}. Those values are NOT equal across a cron boundary: for
     * {@code * * * * *} a node at 10:00:59 computes 10:01:00 and one at 10:01:00
     * computes 10:02:00, so an unconditional write lets the slower node replace the
     * earlier occurrence with the later one and the schedule skips a fire. Writing
     * only while {@code nextFire} is still absent makes the first write win and
     * every other one a no-op.
     *
     * @param scheduleId
     *            the schedule to arm
     * @param nextFire
     *            the fire time to set, never null
     * @return whether THIS call armed it. {@code false} means it was already armed
     *         — by another node, or because it never needed arming — which is a
     *         success for the caller: the row is armed either way. It does not
     *         distinguish a missing schedule from an already-armed one, because
     *         neither is something a repair can act on.
     */
    boolean armIfUnarmed(String scheduleId, Instant nextFire) throws IResourceStore.ResourceStoreException;

    /**
     * Atomically record the conversation a {@code conversationStrategy=persistent}
     * schedule reuses across fires. Writes that ONE field and nothing else.
     * <p>
     * This exists because the fire path must never write a whole schedule back. The
     * object a fire holds is the copy {@link #findDueSchedules} returned
     * <em>before</em> {@link #tryClaim} ran, so its {@code fireStatus} is still
     * PENDING and its claim columns are still empty. Persisting it with
     * {@link #updateSchedule} un-claimed the row mid-fire, with {@code nextFire}
     * still in the past — the next poll (15s by default) then re-claimed and
     * re-fired a schedule that was still running, pushing a second turn into the
     * very same persistent conversation and billing the LLM twice.
     *
     * @param scheduleId
     *            the schedule to update
     * @param conversationId
     *            the persistent conversation id to store
     */
    void setPersistentConversationId(String scheduleId, String conversationId) throws IResourceStore.ResourceStoreException;

    /**
     * Atomically stamp the origin taint (email plan v3 §5.3) into the stored
     * schedule's metadata: sets {@code metadata.turnOrigin} to {@code origin} and
     * nothing else — every other metadata key and every configuration field stays
     * as currently stored. A {@code null} origin writes nothing.
     * <p>
     * For the paths that taint a schedule they do not edit — a retry, a dismissal,
     * an enable from a tainted turn. Writing the whole schedule back with
     * {@link #updateSchedule} reverted a configuration edit committed between the
     * read and the write.
     *
     * @throws IResourceStore.ResourceNotFoundException
     *             when no schedule has {@code scheduleId}
     */
    void setTurnOrigin(String scheduleId, String origin) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * {@link #setPersistentConversationId} for the fire path: the conversation an
     * attempt just started for a {@code conversationStrategy=persistent} schedule,
     * written only while the row still holds the attempt's claim, the same fence as
     * {@link #recordOccurrenceConversation}. An attempt whose schedule was deleted
     * while it started the conversation, or whose lease was taken over, must not
     * send its turn: unfenced, the late attempt overwrote the replacement's pointer
     * and sent the occurrence's turn into a second conversation, where the
     * occurrence's key (scoped to one conversation) could not stop it running
     * twice.
     *
     * @param expectedFireId
     *            the attempt's claim ({@link #fireIdOf}); {@code null} does not
     *            fence
     * @return whether this call recorded it; {@code false} when the row no longer
     *         exists or no longer holds the attempt's claim
     */
    boolean recordPersistentConversation(String scheduleId, String conversationId, String expectedFireId)
            throws IResourceStore.ResourceStoreException;

    /**
     * Clears the persistent conversation of a schedule
     * ({@code reset-conversation}), only while the row still names
     * {@code expectedConversationId}, is still in {@code expectedFireStatus} and
     * still carries {@code expectedFireId} — what the caller read and judged safe.
     * A fire that claimed the row since, or that recorded another conversation,
     * makes this a no-op, so its retry keeps the conversation that holds its turn.
     * <p>
     * The status alone is not a fence: a retry can claim a FAILED row after the
     * caller read it and time out back to FAILED before the clear lands, with its
     * turn still able to commit in the old conversation. Every claim writes a new
     * {@code fireId} and a failure keeps it ({@link #markFailed}), so the
     * {@code fireId} read tells whether any claim came in between; a row with no
     * claim since still matches, in this one conditional write.
     *
     * @param expectedFireStatus
     *            the status read; {@code null} matches a row that has none
     * @param expectedFireId
     *            the {@code fireId} read; {@code null} matches a row that has none
     * @return whether this call cleared it
     */
    boolean clearPersistentConversation(String scheduleId, String expectedConversationId, ScheduleConfiguration.FireStatus expectedFireStatus,
                                        String expectedFireId)
            throws IResourceStore.ResourceStoreException;

    /**
     * Records the conversation an attempt of one due occurrence started
     * ({@code conversationStrategy=new}), so every later attempt of that occurrence
     * continues it instead of starting another. Writes those two fields and nothing
     * else, for the reason {@link #setPersistentConversationId} gives.
     * <p>
     * Conditional: it is written only while the row records no conversation for
     * {@code runId} yet, or still records {@code replacedConversationId} for it. So
     * when two attempts of one occurrence race (a stolen lease), the first record
     * wins, and the loser adopts it rather than running the turn in a second
     * conversation.
     * <p>
     * Fenced to the attempt's claim, like the outcome writes: an attempt still
     * starting up after its lease was taken over must not replace the record of the
     * attempt (or later occurrence) that holds the claim now. A manual fire records
     * its run here whatever its strategy, so that a polled retry of it keeps that
     * run ({@code ScheduleFireExecutor.runIdOf}). An occurrence that ends —
     * {@link #markCompleted}, {@link #markSkipped}, a requeued or dismissed dead
     * letter, a re-enable — clears the record, so it never reaches the next
     * occurrence; a failed attempt keeps it for its retry.
     *
     * @param runId
     *            the occurrence ({@code ScheduleFireExecutor.runIdOf})
     * @param conversationId
     *            the conversation this attempt started
     * @param replacedConversationId
     *            the conversation recorded for {@code runId} that this attempt
     *            found unusable and replaces; {@code null} when it found none
     * @param expectedFireId
     *            the attempt's claim ({@link #fireIdOf}); the write is a no-op
     *            unless the row still holds it. {@code null} does not fence.
     * @return whether this call recorded it; {@code false} when the row records
     *         another conversation for {@code runId}, no longer holds the attempt's
     *         claim, or no longer exists
     */
    boolean recordOccurrenceConversation(String scheduleId, String runId, String conversationId, String replacedConversationId,
                                         String expectedFireId)
            throws IResourceStore.ResourceStoreException;

    void deleteSchedule(String scheduleId) throws IResourceStore.ResourceStoreException;

    /**
     * Delete all schedules for an agent (cascade delete).
     *
     * @return number of deleted schedules
     */
    int deleteSchedulesByAgentId(String agentId) throws IResourceStore.ResourceStoreException;

    /**
     * Delete all schedules with the given name. Used to clean up HITL timeout
     * schedules when a conversation is resumed or cancelled.
     *
     * @return number of deleted schedules
     */
    int deleteSchedulesByName(String name) throws IResourceStore.ResourceStoreException;

    /**
     * How many schedules with the given name can still fire: enabled ones, and
     * those switched off only because their agent was undeployed (a redeploy
     * restores them). A one-shot that already fired is disabled by
     * {@link #markCompleted} and stays behind under its name, so a plain count by
     * name cannot tell "something is pending" from "something ran".
     * <p>
     * Read from the authoritative copy (the replica-set primary on MongoDB), never
     * a lagging replica: a cancel whose delete failed reads a count of 0 as
     * "nothing left that can fire".
     *
     * @return number of pending schedules with that name
     */
    int countPendingSchedulesByName(String name) throws IResourceStore.ResourceStoreException;

    /**
     * How many enabled schedules have a {@code createdBy} — the figure the
     * per-owner and the overall schedule caps are judged on. Every schedule created
     * through the API carries one: the caller's principal, or
     * {@code system:scheduler} when the create had no authenticated principal (so
     * with authorization off the overall cap still counts them). Schedules the
     * engine minted itself carry none and are not counted.
     *
     * @param createdBy
     *            count only this creator's schedules; {@code null} for every
     *            creator
     */
    int countEnabledSchedulesCreatedBy(String createdBy) throws IResourceStore.ResourceStoreException;

    /**
     * Deletes the used-up one-shots with the given name, with their fire logs:
     * exactly the rows {@link #markCompleted} left behind after a one-shot fired
     * (disabled, {@code PENDING}, no next fire, a last fire, unclaimed, no disabled
     * reason). A pending, claimed or executing, failed, dead-lettered,
     * undeploy-disabled or hand-disabled row is never touched — a hand-disabled row
     * keeps its next fire. Self-continuation calls it so a long job does not leave
     * one spent row per turn behind.
     *
     * @return number of deleted schedules
     */
    int deleteUsedUpOneShotsByName(String name) throws IResourceStore.ResourceStoreException;

    /**
     * The schedule with the given name, for the system schedules whose name is
     * their identity (an ingestion source's {@code rag-ingestion:<kb>:<source>}).
     * When several share the name — which their writers prevent by deleting by name
     * before creating — any one of them.
     */
    Optional<ScheduleConfiguration> readScheduleByName(String name) throws IResourceStore.ResourceStoreException;

    /**
     * Every schedule with the given name, up to {@code limit}, in no particular
     * order. For a caller that must judge all the rows sharing a name rather than
     * an arbitrary one of them — the HITL crash-recovery sweep, which decides
     * whether a pause still has a timeout that can fire, and deletes what it judged
     * by id. Read from the primary where the store has replicas. A row that cannot
     * be decoded is skipped (logged at WARN with its id) instead of failing the
     * read: the poller cannot fire it either, and one broken row must not stop the
     * sweep from judging — and repairing — the rest. The store reads past skipped
     * rows until it has {@code limit} decodable ones, so a result shorter than
     * {@code limit} holds every decodable row of the name; when too many rows
     * cannot be decoded to tell (a store-defined allowance), the read fails rather
     * than return a short result that looks complete. A {@code limit} of zero or
     * less returns nothing.
     */
    List<ScheduleConfiguration> readSchedulesByName(String name, int limit) throws IResourceStore.ResourceStoreException;

    /**
     * Delete all schedules owned by a user (GDPR Art. 17 erasure).
     * <p>
     * A schedule carries the {@code userId} it fires conversations as. Left behind,
     * it keeps starting new conversations under an erased user's identity —
     * recreating the very data the erasure just removed, indefinitely.
     * <p>
     * The default implementation is a portable scan-and-delete over
     * {@link #readAllSchedules}. It is correct only for a backend that actually
     * persists {@code userId} — Postgres did not, so the scan compared against a
     * column that did not exist and erased nothing while reporting success. A
     * backend must therefore either persist the field or override this method;
     * those with an index on {@code userId} should override it with a single bulk
     * delete regardless, since a deployment holding more schedules than the scan
     * limit would otherwise erase only part of the user's data. The scan is bounded
     * by {@link #ERASURE_SCAN_LIMIT} — an explicit number rather than a "no limit"
     * sentinel, because the backends disagree on what 0 means ({@code LIMIT 0}
     * returns nothing on PostgreSQL, everything on MongoDB), and an erasure that
     * silently deletes nothing is the worst possible failure here.
     *
     * @param userId
     *            the user whose schedules to delete
     * @return number of deleted schedules
     */
    default int deleteSchedulesByUserId(String userId) throws IResourceStore.ResourceStoreException {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        int deleted = 0;
        List<ScheduleConfiguration> scanned = readAllSchedules(ERASURE_SCAN_LIMIT);
        for (ScheduleConfiguration schedule : scanned) {
            if (userId.equals(schedule.getUserId())) {
                deleteSchedule(schedule.getId());
                deleted++;
            }
        }
        // A full page means the scan hit its ceiling and there may be schedules it
        // never looked at. Returning a count here would report a complete erasure
        // that is not one — the worst outcome available, because the caller records
        // the request as satisfied and the remaining schedules keep firing under the
        // erased user's id. A backend holding more schedules than this must override
        // the method with an indexed delete (PostgresScheduleStore does).
        if (scanned.size() >= ERASURE_SCAN_LIMIT) {
            throw new IResourceStore.ResourceStoreException(
                    "Erasure incomplete: the portable scan reached its limit of " + ERASURE_SCAN_LIMIT
                            + " schedules, so schedules belonging to this user may remain. "
                            + "This backend must override deleteSchedulesByUserId with an indexed delete.");
        }
        return deleted;
    }

    /** Bound for the portable {@link #deleteSchedulesByUserId} scan. */
    int ERASURE_SCAN_LIMIT = 10_000;

    List<ScheduleConfiguration> readAllSchedules(int limit) throws IResourceStore.ResourceStoreException;

    /**
     * One page of schedules, ordered deterministically (newest created first, ties
     * broken by id) so that paging through them cannot skip or repeat a row.
     * <p>
     * Without an offset the listing surface was a single hard-capped page: a
     * deployment holding more schedules than the cap showed an arbitrary, unordered
     * subset, and the schedules outside it could not be found, disabled or deleted
     * through the list at all. HITL timeouts, per-user dream schedules and team
     * cadences are all created programmatically, so the cap is reachable without
     * anyone creating a schedule by hand.
     *
     * {@code excludeHitlTimeouts} is part of the QUERY rather than something the
     * caller filters out afterwards, and that is the whole point of the parameter.
     * The REST layer redacts HITL approval-timeout schedules from non-admins; when
     * it did so after the page came back, {@code limit} and {@code offset} were
     * counted over rows the caller could not see. HITL timeouts are created
     * programmatically — one per paused conversation, in bursts, sorting
     * newest-first — so an editor's first page could legitimately come back short
     * or entirely empty while later pages held their own schedules, and a client
     * following the documented "a full page may be truncated, ask for the next one"
     * rule stopped paging and never saw them.
     *
     * @param limit
     *            maximum rows to return
     * @param offset
     *            rows to skip; 0 for the first page
     * @param excludeHitlTimeouts
     *            when true, rows whose metadata marks them as HITL approval
     *            timeouts are excluded by the query, so limit/offset apply to the
     *            visible set
     */
    default List<ScheduleConfiguration> readAllSchedules(int limit, int offset, boolean excludeHitlTimeouts)
            throws IResourceStore.ResourceStoreException {
        return readAllSchedules(limit, offset, excludeHitlTimeouts, ScheduleOwnerScope.ALL);
    }

    /**
     * {@link #readAllSchedules(int, int, boolean)} restricted to the schedules
     * {@code ownerScope} admits. The owner filter is part of the QUERY for the same
     * reason as {@code excludeHitlTimeouts}: filtering a fetched page counts
     * {@code limit}/{@code offset} over other users' rows, so a non-admin's page
     * comes back short or empty while their own schedules sit on later pages, and a
     * short page tells a client following the documented paging rule to stop.
     *
     * @param ownerScope
     *            which owners are visible; {@link ScheduleOwnerScope#ALL} for no
     *            owner filter
     */
    List<ScheduleConfiguration> readAllSchedules(int limit, int offset, boolean excludeHitlTimeouts, ScheduleOwnerScope ownerScope)
            throws IResourceStore.ResourceStoreException;

    /**
     * Every schedule row of the agent, however many there are. The callers act on
     * the whole set (the deploy and undeploy hooks, export, import), and spent
     * one-shot rows are kept, so a busy agent has more rows than any fixed page: a
     * capped read left the rows beyond it enabled after an undeploy and out of an
     * export. For a listing, use the paged variant.
     */
    List<ScheduleConfiguration> readSchedulesByAgentId(String agentId) throws IResourceStore.ResourceStoreException;

    /**
     * Paged, deterministically ordered variant — see
     * {@link #readAllSchedules(int, int, boolean)}.
     */
    default List<ScheduleConfiguration> readSchedulesByAgentId(String agentId, int limit, int offset, boolean excludeHitlTimeouts)
            throws IResourceStore.ResourceStoreException {
        return readSchedulesByAgentId(agentId, limit, offset, excludeHitlTimeouts, ScheduleOwnerScope.ALL);
    }

    /**
     * Owner-scoped variant, see
     * {@link #readAllSchedules(int, int, boolean, ScheduleOwnerScope)}.
     */
    List<ScheduleConfiguration> readSchedulesByAgentId(String agentId, int limit, int offset, boolean excludeHitlTimeouts,
                                                       ScheduleOwnerScope ownerScope)
            throws IResourceStore.ResourceStoreException;

    // --- Polling & Claiming ---

    /**
     * Find schedules that are due to fire: enabled, {@code nextFire <= now}, and
     * either PENDING, CLAIMED with an expired lease, or FAILED with
     * {@code nextRetryAt <= now} and {@code failCount < maxRetries}.
     * <p>
     * A lease is expired when {@code claimedAt} is at least {@code lease} old
     * <em>by the database's clock</em>, which also writes {@code claimedAt} (see
     * {@link #tryClaim}).
     *
     * @param now
     *            current time on this instance; decides due-ness and retry
     *            readiness only
     * @param lease
     *            how long a claim is held before another instance may take it over
     * @param maxRetries
     *            maximum retry attempts before dead-lettering
     * @return list of due schedules
     */
    List<ScheduleConfiguration> findDueSchedules(Instant now, Duration lease, int maxRetries) throws IResourceStore.ResourceStoreException;

    /**
     * Atomically claim a due schedule for this instance — the poller's claim. Uses
     * CAS (compare-and-swap): succeeds only if the schedule is still enabled, still
     * due ({@code nextFire <= now}) and still in a claimable state — PENDING, a
     * retryable FAILED (retryAt <= now), or a CLAIMED row whose lease has expired.
     * The lease-expired CLAIMED case lets a crashed or wedged instance's schedule
     * be reclaimed; it MUST match what {@link #findDueSchedules} returns, or such
     * rows are fetched every poll but never re-fired.
     * <p>
     * <b>Why the claim re-checks due-ness.</b> A poll batch is read once and then
     * claimed row by row. A row that another instance claimed, fired and re-armed
     * in between is PENDING again, but with a future {@code nextFire}; a claim on
     * state alone took it and fired the same slot a second time, under a new
     * {@code fireId} nothing downstream could tell apart from the first. A caller
     * that may fire before the due time uses {@link #tryClaimAnyTime}.
     * <p>
     * <b>Leases are judged by the database's clock.</b> {@code claimedAt} is
     * written by the database and the lease's age is measured against the same
     * clock, so instances whose clocks disagree cannot take over each other's live
     * claims. Judged on the claimers' own clocks, an instance running ahead by more
     * than the lease minus the fire timeout stole a claim whose fire was still
     * running.
     *
     * @param scheduleId
     *            schedule to claim
     * @param instanceId
     *            this instance's unique identifier
     * @param now
     *            current time on this instance; decides due-ness and retry
     *            readiness, and keys the claim's {@link #fireIdOf fireId}
     * @param lease
     *            how long a claim is held: a CLAIMED row whose {@code claimedAt} is
     *            at least this old by the database's clock is reclaimable
     * @return the row as it stood immediately before this claim — read by the same
     *         atomic write, so from the primary — when this instance claimed it;
     *         empty when it did not. See
     *         {@link #tryClaim(String, String, Instant, Duration, Instant)} for why
     *         the caller fires that row and not the copy it polled.
     */
    Optional<ScheduleConfiguration> tryClaim(String scheduleId, String instanceId, Instant now, Duration lease)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #tryClaim(String, String, Instant, Duration)} that also requires the
     * row's {@code nextFire} to still be {@code expectedNextFire} — the due time
     * the poller read. The fire's run id and idempotency key derive from that due
     * time ({@code ScheduleFireExecutor.runIdOf}); an edit between the poller's
     * read and its claim that moved {@code nextFire} but left the row due (a
     * one-time schedule whose {@code oneTimeAt} is set to the past is stored as due
     * now) would otherwise fire under the stale due time's run id and be answered
     * by a turn an earlier attempt stored under it, instead of sending the edited
     * message. A refused claim is picked up by the next poll with the current row.
     *
     * <p>
     * <b>The claim returns the row it claimed.</b> The copy of a due row the poller
     * read can lag the claim (another node may claim or change it in between). The
     * fire derives its run id from the row's {@code fireStatus} and
     * {@code occurrenceRunId}, and its conversation from
     * {@code persistentConversationId} / {@code occurrenceConversationId}; from a
     * stale copy a retry of a manual fire missed that fire's run id, and a
     * persistent schedule started a new conversation and overwrote the pointer an
     * earlier attempt had recorded — either way the occurrence's key could not find
     * the turn that attempt committed, and the input ran twice. The row returned is
     * the pre-claim state of the row the claim matched, read by the same write; the
     * caller sets the new {@code fireId} itself ({@link #fireIdOf}).
     *
     * @param expectedNextFire
     *            the {@code nextFire} the caller read; {@code null} does not check
     * @return the claimed row as it stood immediately before the claim; empty when
     *         the claim was refused
     */
    Optional<ScheduleConfiguration> tryClaim(String scheduleId, String instanceId, Instant now, Duration lease, Instant expectedNextFire)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #tryClaim} without the due check: claims a schedule whose
     * {@code nextFire} has not arrived yet. For a manual fire ({@code POST
     * /schedules/{id}/fire}, {@code fire_schedule_now}), which an operator may
     * trigger at any time. Every other condition of the claim — enabled, claimable
     * state, a live lease never taken over — applies unchanged, and so does the
     * returned row.
     */
    Optional<ScheduleConfiguration> tryClaimAnyTime(String scheduleId, String instanceId, Instant now, Duration lease)
            throws IResourceStore.ResourceStoreException;

    /**
     * The idempotency key {@link #tryClaim} persists for a claim.
     * <p>
     * Single source of truth for the formula. {@code tryClaim} returns the row as
     * it stood before the claim, so the poller has to reconstruct the value it just
     * wrote in order to correlate the fire log and the agent context with the
     * claimed row — and it did so by re-typing the expression, in a third place.
     * Any edit to one copy silently broke that correlation.
     */
    static String fireIdOf(String scheduleId, Instant claimedAt) {
        return scheduleId + "_" + claimedAt;
    }

    /**
     * The fire whose outcome an unfenced transition belongs to cannot be named, so
     * the write applies to whatever claim the row currently holds.
     * <p>
     * Only for callers that hold no claim at all and are not reporting the outcome
     * of a fire. Every caller that DID fire must pass its {@code fireId}; see
     * {@link #markCompleted(String, String, Instant)}. Clearing a dead letter is
     * NOT such a caller any more — an unfenced write matches whatever state the row
     * is in, including a live claim; use {@link #dismissDeadLetter}.
     */
    String UNFENCED = null;

    /**
     * Mark a schedule fire as completed. Resets fire state and sets nextFire. If
     * nextFire is null (one-shot schedule), the schedule is disabled.
     *
     * @param expectedFireId
     *            the {@code fireId} of the claim this outcome belongs to (see
     *            {@link #fireIdOf}); the write is a no-op unless the row still
     *            holds exactly that claim. {@link #UNFENCED} skips the check.
     *            <p>
     *            Lease stealing is explicitly supported ({@link #tryClaim} reclaims
     *            a CLAIMED row whose lease expired), so a slow fire A and its
     *            replacement fire B can be in flight at once. Without the fence, A
     *            finishing afterwards writes over B's live claim by schedule id
     *            alone: the row goes back to PENDING with B still running, and the
     *            next poll fires a third copy into the same conversation. Fencing
     *            makes the stale write land nowhere, which is the correct outcome —
     *            B owns the row and will report its own result.
     *            <p>
     *            "Still holds" means the row is {@code CLAIMED} as well as carrying
     *            that {@code fireId}: {@code /enable} and {@code /retry} release a
     *            claim without clearing its {@code fireId}, and the late outcome of
     *            a fire still running then must not undo that release.
     */
    default void markCompleted(String scheduleId, String expectedFireId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        markCompleted(scheduleId, expectedFireId, nextFire, null);
    }

    /**
     * {@link #markCompleted(String, String, Instant)} that, when {@code nextFire}
     * is null, also records why the schedule is disabled — in the same fenced
     * write. A cron with no further match is completed and disabled with
     * {@code disabledReason=no-next-fire} as ONE operation that applies only while
     * this fire still holds the claim: a second, unfenced write by id would
     * overwrite an operator who re-enabled the schedule, or changed its cron, in
     * between.
     *
     * @param disabledReason
     *            stored with the disable when {@code nextFire} is null;
     *            {@code null} leaves the reason as it is (a used-up one-shot)
     */
    void markCompleted(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason)
            throws IResourceStore.ResourceStoreException;

    /** @see #markCompleted(String, String, Instant) */
    default void markCompleted(String scheduleId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        markCompleted(scheduleId, UNFENCED, nextFire);
    }

    /**
     * Mark a schedule fire as failed. Increments failCount and sets nextRetryAt.
     *
     * @param expectedFireId
     *            fences the write to the claim that fired — see
     *            {@link #markCompleted(String, String, Instant)}. A stale failure
     *            that landed anyway would increment {@code failCount} against a
     *            healthy running fire and could dead-letter it.
     */
    void markFailed(String scheduleId, String expectedFireId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException;

    /** @see #markFailed(String, String, Instant) */
    default void markFailed(String scheduleId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException {
        markFailed(scheduleId, UNFENCED, nextRetryAt);
    }

    /**
     * {@link #markFailed} without the count: releases the claim of a fire this node
     * could not finish because it is shutting down. The row becomes FAILED with
     * {@code nextRetryAt}, so the next claim is a retry of the same run, and
     * {@code failCount}, {@code nextFire} and the occurrence record are untouched.
     *
     * @param expectedFireId
     *            fences the write to the claim that fired
     */
    void releaseClaim(String scheduleId, String expectedFireId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException;

    /**
     * Release the claim of a fire that was SKIPPED and re-arm the schedule at
     * {@code nextFire}.
     * <p>
     * Deliberately neither {@link #markCompleted} nor {@link #markFailed}. A
     * skipped turn is one the coordinator dropped without consuming the input,
     * because the conversation was busy or paused on a human approval — so:
     * <ul>
     * <li>it is not a completion: {@code lastFired} must not move and
     * {@code failCount} must not be CLEARED, or a schedule that alternates between
     * failing and being skipped could never reach {@code max-retries};</li>
     * <li>it is not a failure either: {@code failCount} must not be INCREMENTED, or
     * a persistent heartbeat is dead-lettered by any human pause longer than the
     * backoff budget (~21 minutes with the defaults) even though nothing about it
     * is broken.</li>
     * </ul>
     * So this writes exactly two things: the claim is released (fireStatus back to
     * PENDING, claim columns and fireId cleared) and {@code nextFire} is moved to
     * the next cadence. Everything about the retry state is left exactly as the
     * fire found it.
     *
     * @param expectedFireId
     *            fences the write to the claim that fired — see
     *            {@link #markCompleted(String, String, Instant)}
     * @param nextFire
     *            the next cadence, never null — a schedule with nothing to re-arm
     *            to (a one-shot) is not routed here; see
     *            {@code SchedulePollerService.onFireSkipped}
     */
    void markSkipped(String scheduleId, String expectedFireId, Instant nextFire) throws IResourceStore.ResourceStoreException;

    /** @see #markSkipped(String, String, Instant) */
    default void markSkipped(String scheduleId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        markSkipped(scheduleId, UNFENCED, nextFire);
    }

    /**
     * Mark a schedule as dead-lettered (retries exhausted).
     *
     * @param expectedFireId
     *            fences the write to the claim that fired — see
     *            {@link #markCompleted(String, String, Instant)}. It is the other
     *            half of {@code markFailed}: a stale fire whose final failure lands
     *            on the retry ceiling must not be able to dead-letter a row that a
     *            replacement fire now owns, or fencing {@code markFailed} alone
     *            just moves the damage to the last attempt.
     */
    void markDeadLettered(String scheduleId, String expectedFireId) throws IResourceStore.ResourceStoreException;

    /** @see #markDeadLettered(String, String) */
    default void markDeadLettered(String scheduleId) throws IResourceStore.ResourceStoreException {
        markDeadLettered(scheduleId, UNFENCED);
    }

    /**
     * Re-queue a dead-lettered schedule for another attempt.
     */
    void requeueDeadLetter(String scheduleId) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * Clear a dead-lettered schedule WITHOUT retrying it: back to PENDING with
     * {@code failCount} reset, the claim fields cleared and the next regular fire
     * at {@code nextFire}. A null {@code nextFire} (a one-shot with nothing left to
     * fire) disables the schedule instead. {@code lastFired} is left alone —
     * nothing fired.
     * <p>
     * With a non-null {@code nextFire} the {@code enabled} flag is left exactly as
     * it is. Dead-lettering never clears it, so a schedule that simply ran out of
     * retries is still enabled and the poller picks it up at {@code nextFire}. A
     * dead-lettered row that is disabled got that way on purpose — an operator's
     * {@code /disable}, or the agent being undeployed — and dismissing the failure
     * must not quietly override that. {@code /enable} is the re-arm for such a row;
     * it also clears the failure state.
     * <p>
     * The write is conditional on the row being DEAD_LETTERED at the moment it
     * lands. This used to be an unfenced {@code markCompleted}, which matched the
     * row in any state: dismissing a schedule that had meanwhile been requeued and
     * claimed reset the live claim to PENDING, and the next poll fired it a second
     * time while the first fire was still running.
     *
     * @throws IResourceStore.ResourceNotFoundException
     *             if no schedule with this id is currently DEAD_LETTERED
     */
    void dismissDeadLetter(String scheduleId, Instant nextFire)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    // --- Resolutions that re-arm from the stored timing ---
    //
    // A run's resolution computes the next due time from the schedule's timing. A
    // PUT
    // that lands on an unresolved run stores the new timing but keeps the run's due
    // time (see updateSchedule), so the timing that counts is the one stored when
    // the
    // resolution writes - not the one the fire was dispatched with, nor the one the
    // resolver read a moment earlier. Each method below is its unconditional
    // counterpart plus one more condition: the timing fields must still equal
    // expectedTiming, the values the deadline was computed from. On false the
    // caller
    // reads the row again and decides: the claim gone (or the row no longer
    // dead-lettered) means there is nothing left to resolve; otherwise it
    // recomputes
    // from the timing it now reads and tries again.

    /**
     * {@link #markCompleted(String, String, Instant, String)}, applied only while
     * the row's timing equals {@code expectedTiming}.
     *
     * @return whether the row was written; {@code false} when the claim is gone or
     *         the timing changed since it was read
     */
    boolean completeIfTimingUnchanged(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason,
                                      ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #markSkipped(String, String, Instant)}, applied only while the row's
     * timing equals {@code expectedTiming}.
     *
     * @return whether the row was written
     */
    boolean skipIfTimingUnchanged(String scheduleId, String expectedFireId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #dismissDeadLetter(String, Instant)}, applied only while the row's
     * timing equals {@code expectedTiming}.
     *
     * @param turnOrigin
     *            the origin taint of the request ({@link TurnOrigin#EMAIL} or
     *            {@link TurnOrigin#FEED}) or {@code null}; merged into the row's
     *            metadata in the SAME write, so a dismissal that is written is
     *            tainted and one that is not written leaves the stored origin as it
     *            was. Never clears a taint.
     * @return whether the row was written; {@code false} when it is missing, no
     *         longer dead-lettered, or its timing changed since it was read
     */
    boolean dismissDeadLetterIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException;

    /**
     * {@link #dismissDeadLetterIfTimingUnchanged} for a request with no origin
     * taint.
     */
    default boolean dismissDeadLetterIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        return dismissDeadLetterIfTimingUnchanged(scheduleId, nextFire, expectedTiming, null);
    }

    /**
     * {@link #setScheduleEnabled(String, boolean, Instant)} with
     * {@code enabled=true}, applied only while the row's timing equals
     * {@code expectedTiming}, in one write.
     * <p>
     * Unlike {@code setScheduleEnabled}, it resets a CLAIMED row too: the
     * operator's {@code /enable} releases a claim. The fireId stays, and the
     * outcome writes of a fire still running then match only a CLAIMED row, so that
     * fire's late outcome cannot undo the release (a finished one-shot does not
     * disable the schedule {@code /enable} just re-armed).
     *
     * @param turnOrigin
     *            the origin taint of the request ({@link TurnOrigin#EMAIL} or
     *            {@link TurnOrigin#FEED}) or {@code null}; merged into the row's
     *            metadata in the SAME write, so an enable that is written is
     *            tainted and one that is not written leaves the stored origin as it
     *            was. Never clears a taint.
     * @return whether the row was written; {@code false} when it is missing or its
     *         timing changed since it was read
     */
    boolean enableIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException;

    /** {@link #enableIfTimingUnchanged} for a request with no origin taint. */
    default boolean enableIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        return enableIfTimingUnchanged(scheduleId, nextFire, expectedTiming, null);
    }

    // --- Fire Log ---

    /**
     * Record one fire attempt — <em>if</em> its schedule still exists.
     * <p>
     * A fire log carries the conversationId of the turn it started, and it is only
     * findable by its scheduleId, so a log whose schedule has been deleted is
     * personal data no erasure path can reach again. Implementations must therefore
     * make the write conditional on the schedule, so a fire that is in flight when
     * a cascade delete or GDPR erasure runs cannot commit its log afterwards.
     * Writing no row in that case is the correct outcome, not an error — the fire's
     * own result is unaffected.
     */
    void logFire(ScheduleFireLog fireLog) throws IResourceStore.ResourceStoreException;

    List<ScheduleFireLog> readFireLogs(String scheduleId, int limit) throws IResourceStore.ResourceStoreException;

    List<ScheduleFireLog> readFailedFireLogs(int limit) throws IResourceStore.ResourceStoreException;

    /**
     * Delete the fire logs of a schedule. Called whenever the schedule itself is
     * deleted, so a removed agent, an erased user or a resolved HITL pause does not
     * leave orphaned fire logs (each carrying a conversationId) behind forever.
     *
     * @return number of fire logs deleted
     */
    int deleteFireLogsByScheduleId(String scheduleId) throws IResourceStore.ResourceStoreException;

    /**
     * Delete fire logs that started before {@code cutoff} — the retention sweep.
     * <p>
     * Nothing used to prune this collection: a 60-second heartbeat writes ~525,600
     * rows a year, per schedule, and {@code readFailedFireLogs} then scans an
     * ever-growing table. AGENTS.md §4.7 ("Unbounded growth") asks for a
     * configurable cap; {@code eddi.schedule.fire-log-retention} is it.
     *
     * @return number of fire logs deleted
     */
    int deleteFireLogsOlderThan(Instant cutoff) throws IResourceStore.ResourceStoreException;
}
