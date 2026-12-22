/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.health.model.HealthDeletedRows;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The daily Agent Health housekeeping: deletes turn rows older than
 * {@code eddi.health.facts-retention} (90 days by default), daily rows and
 * change markers older than {@code eddi.health.daily-retention} (730 days), and
 * removes the rows of conversations that no longer exist (the orphan sweep).
 * <p>
 * <b>Why a plain {@code @Scheduled} sweep and not a
 * {@code ScheduleFireExecutor} system job</b> (the {@code alerts-maintenance}
 * pattern): the system-job path exists for work that must run on exactly one
 * node — a CAS claim, a fire log, retries. This sweep needs none of it. It is
 * one indexed {@code delete where day < cutoff}, idempotent (a second node
 * deleting the same rows deletes nothing), cheap, and harmless when missed (the
 * next day's sweep takes what was left; nothing reads past the retention
 * anyway). That is exactly the shape {@code ToolQuotaMaintenance} uses for the
 * same reason. The H2b rollups, which recompute and must not run twice, are the
 * ones that will take the system-job path.
 * <p>
 * <b>The orphan sweep</b> has the same shape, so it runs in the same job. Every
 * delete of a conversation but one goes through the GDPR erasure guarantee
 * ({@link HealthErasureWriter}), which keeps a queued row from landing after
 * it. The exception is the purge of an agent-test conversation, which takes no
 * tombstone (its user is synthetic): a row that waited on a node's health queue
 * can land after it and would otherwise stay until the retention. So once a day
 * this reads the distinct conversations of rows written within
 * {@code eddi.health.orphan-sweep-window} (48 hours by default: such a write is
 * recent by construction, and the slack covers a missed day), asks the
 * conversation store which of them still exist — one batch read of the ids per
 * {@value #BATCH}, from the authoritative copy
 * ({@link IConversationMemoryStore#existingConversationIds}: on MongoDB the
 * primary, never a secondary that may not have seen a new conversation yet) —
 * and deletes the rows of the ones that do not, counting them as
 * {@code eddi_health_dropped_total{reason="orphaned"}}. Only a definite "does
 * not exist" deletes: a batch the conversation store cannot answer keeps its
 * rows (a WARN; the next sweep asks again while the rows are inside the window,
 * and the retention takes them in the end). At most
 * {@code eddi.health.orphan-sweep-max} conversations per run, with a WARN when
 * there were more. Every node runs it; two nodes deleting the same orphan's
 * rows is one delete and one no-op.
 * <p>
 * <b>The full scan.</b> The window above finds rows that land after a delete.
 * It cannot find rows a delete never reached: an erasure or a permanent
 * conversation delete coordinated by a node of a release without session
 * outcomes (during a rolling upgrade, or after a rollback) deletes the
 * conversations but does not know {@link IHealthOutcomeStore}, so their
 * sessions stay, however long ago they were evaluated. So each run also checks
 * one page of up to {@code eddi.health.orphan-sweep-max} conversations of the
 * session outcomes, walking the whole table in id order from where the previous
 * run stopped ({@link IHealthOutcomeStore#orphanScanPosition}, kept in the
 * database and shared by every node), and removes the rows of those that no
 * longer exist the same way — turn rows (their days marked dirty), sessions and
 * pending rating marks. A user erasure deletes all of the user's conversations,
 * so its leftover sessions are orphans too; no list of erased users is needed
 * (the erased-subject record holds one-way tokens only and cannot be listed),
 * and a returning user's newer conversations, which exist, are never touched.
 * The same rules hold: only a definite "does not exist" deletes, and the
 * position does not move past a batch the conversation store could not answer.
 * Two nodes scanning the same page delete once. A whole pass takes about
 * (conversations with sessions / {@code orphan-sweep-max}) days; the retention
 * takes the rest in any case.
 * <p>
 * Runs whether or not {@code eddi.health.enabled} is set: switching collection
 * off must not keep old rows forever.
 */
@ApplicationScoped
public class HealthTurnRetention {

    private static final Logger LOGGER = Logger.getLogger(HealthTurnRetention.class);

    /** Conversations checked per conversation-store read. */
    static final int BATCH = 500;

    private final IHealthTurnStore store;
    private final Instance<IConversationMemoryStore> conversations;
    private final IHealthDailyStore dailyStore;
    private final IHealthMarkerStore markerStore;
    private final HealthSettings settings;
    private final HealthMetrics metrics;
    private final Clock clock;

    /** Marks the days of orphaned rows for a re-roll; null when built by hand. */
    @Inject
    Instance<HealthDirtyDays> dirtyDays;

    /**
     * The session outcomes, which share the turn rows' retention and orphan sweep;
     * null when built by hand.
     */
    @Inject
    Instance<IHealthOutcomeStore> outcomeStore;

    /**
     * The business events (H5), which share the retention; null when built by hand.
     */
    @Inject
    Instance<IHealthEventStore> eventStore;

    private IHealthEventStore events() {
        return eventStore != null && eventStore.isResolvable() ? eventStore.get() : null;
    }

    private IHealthOutcomeStore outcomes() {
        return outcomeStore != null && outcomeStore.isResolvable() ? outcomeStore.get() : null;
    }

    @Inject
    public HealthTurnRetention(IHealthTurnStore store, Instance<IConversationMemoryStore> conversations, IHealthDailyStore dailyStore,
            IHealthMarkerStore markerStore, HealthSettings settings, HealthMetrics metrics) {
        this(store, conversations, dailyStore, markerStore, settings, metrics, Clock.systemUTC());
    }

    /** Turn rows and orphans only — for tests. */
    HealthTurnRetention(IHealthTurnStore store, Instance<IConversationMemoryStore> conversations, HealthSettings settings, HealthMetrics metrics,
            Clock clock) {
        this(store, conversations, null, null, settings, metrics, clock);
    }

    HealthTurnRetention(IHealthTurnStore store, Instance<IConversationMemoryStore> conversations, IHealthDailyStore dailyStore,
            IHealthMarkerStore markerStore, HealthSettings settings, HealthMetrics metrics, Clock clock) {
        this.store = store;
        this.conversations = conversations;
        this.dailyStore = dailyStore;
        this.markerStore = markerStore;
        this.settings = settings;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(every = "24h", delayed = "15m", identity = "health-turn-retention")
    void sweep() {
        OrgJobs.run("job:HealthTurnRetention.sweep", () -> sweepBound());
    }

    private void sweepBound() {
        deleteExpired();
        removeOrphans();
        scanForOrphans();
    }

    void deleteExpired() {
        LocalDate cutoff = cutoff();
        try {
            long deleted = store.deleteOlderThan(cutoff);
            if (deleted > 0) {
                LOGGER.infof("Deleted %d Agent Health turn row(s) from before %s", deleted, cutoff);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Failed to delete expired Agent Health turn rows; the next daily sweep retries");
        }
        IHealthOutcomeStore sessions = outcomes();
        if (sessions != null) {
            try {
                long deleted = sessions.deleteOlderThan(cutoff);
                if (deleted > 0) {
                    LOGGER.infof("Deleted %d Agent Health session outcome(s) that ended before %s", deleted, cutoff);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Failed to delete expired Agent Health session outcomes; the next daily sweep retries");
            }
        }
        IHealthEventStore businessEvents = events();
        if (businessEvents != null) {
            try {
                long deleted = businessEvents.deleteOlderThan(cutoff);
                if (deleted > 0) {
                    LOGGER.infof("Deleted %d Agent Health business event(s) from before %s", deleted, cutoff);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Failed to delete expired Agent Health business events; the next daily sweep retries");
            }
        }
        LocalDate dailyCutoff = dailyCutoff();
        if (dailyStore != null) {
            try {
                long deleted = dailyStore.deleteOlderThan(dailyCutoff);
                if (deleted > 0) {
                    LOGGER.infof("Deleted %d Agent Health daily row(s) from before %s", deleted, dailyCutoff);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Failed to delete expired Agent Health daily rows; the next daily sweep retries");
            }
        }
        if (markerStore != null) {
            try {
                markerStore.deleteOlderThan(dailyCutoff.atStartOfDay(ZoneOffset.UTC).toInstant());
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Failed to delete expired Agent Health change markers; the next daily sweep retries");
            }
        }
    }

    /** The first UTC day whose daily rows and markers are kept. */
    LocalDate dailyCutoff() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(settings.dailyRetentionDays());
    }

    /**
     * The orphan sweep (see the class comment).
     *
     * @return the rows removed
     */
    long removeOrphans() {
        if (conversations == null || !conversations.isResolvable()) {
            LOGGER.warn("Agent Health orphan sweep skipped: no conversation store to check against; rows of deleted "
                    + "conversations expire with eddi.health.facts-retention");
            return 0L;
        }
        Instant since = clock.instant().minus(settings.orphanSweepWindow());
        int max = settings.orphanSweepMax();
        // Conversation -> the agents of its recent rows, so an orphan whose days cannot
        // be read at delete time can still have its agents' days re-rolled.
        Map<String, Set<String>> agentsOf = new LinkedHashMap<>();
        IHealthOutcomeStore sessions = outcomes();
        // Both reads ask for one more conversation than the cap, to tell "exactly the
        // cap" from "more than it". The turn read counts conversations, not
        // (conversation, agent) pairs, so the ones it shares with the evaluated
        // conversations cannot use up the capacity the cap leaves free: with more
        // than the cap answered, more are left than can be checked.
        int limit = (int) Math.min(Integer.MAX_VALUE, max + 1L);
        List<String> evaluated = new ArrayList<>();
        if (sessions != null) {
            // An evaluation that read a conversation's rows before its delete can write
            // its sessions after it. Read on its own: a failure here must not cost
            // the turn rows their sweep.
            try {
                sessions.forEachConversationEvaluatedSince(since, limit, evaluated::add);
            } catch (RuntimeException e) {
                evaluated.clear();
                LOGGER.warnf("Could not read the conversations of recent Agent Health session outcomes; this sweep checks the turn rows' "
                        + "conversations only, the next daily sweep retries: %s", sanitize(e.getMessage()));
            }
        }
        try {
            store.forEachConversationAgentUpdatedSince(since, limit, (conversationId, agentId) -> {
                Set<String> agents = agentsOf.computeIfAbsent(conversationId, k -> new LinkedHashSet<>());
                if (agentId != null) {
                    agents.add(agentId);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the conversations of recent Agent Health turn rows; the next daily sweep retries: %s",
                    sanitize(e.getMessage()));
            return 0L;
        }
        // With session outcomes the cap is shared fairly: evaluated conversations first
        // fill up to half of it, the turn rows the rest, and evaluated ones fill
        // whatever the turn rows leave unused.
        int share = Math.max(1, max / 2);
        Set<String> unique = new LinkedHashSet<>();
        boolean truncated = addUpTo(unique, evaluated.subList(0, Math.min(evaluated.size(), share)), max);
        truncated |= addUpTo(unique, agentsOf.keySet(), max);
        truncated |= addUpTo(unique, evaluated.subList(Math.min(evaluated.size(), share), evaluated.size()), max);
        // A read cut at its limit has more behind it, even when duplicates in its
        // answer left room here.
        truncated |= evaluated.size() >= limit || agentsOf.size() >= limit;
        List<String> candidates = new ArrayList<>(unique);
        if (truncated) {
            LOGGER.warnf("The Agent Health orphan sweep checks %d conversations, not every conversation written since %s; the rest wait for "
                    + "the next daily sweep (raise eddi.health.orphan-sweep-max)", max, since);
        }

        IConversationMemoryStore conversationStore = conversations.get();
        long removed = 0;
        int unanswered = 0;
        int[] counts = new int[2];
        for (int from = 0; from < candidates.size(); from += BATCH) {
            List<String> batch = candidates.subList(from, Math.min(candidates.size(), from + BATCH));
            long batchRemoved = removeOrphansOf(batch, agentsOf, sessions, conversationStore, counts);
            if (batchRemoved < 0) {
                unanswered += batch.size();
            } else {
                removed += batchRemoved;
            }
        }
        metrics.dropped(HealthMetrics.REASON_ORPHANED, removed);
        if (removed > 0) {
            LOGGER.infof("Removed %d Agent Health row(s) (turns and sessions) of conversations that no longer exist", removed);
        }
        int noAgent = counts[NO_AGENT];
        int failedDeletes = counts[FAILED_DELETES];
        if (noAgent > 0) {
            LOGGER.warnf("The Agent Health orphan sweep left %d orphaned conversation(s) whose rows name no agent and whose days could not "
                    + "be read: their daily rows could not be re-rolled, so the rows and sessions are kept for the next sweep", noAgent);
        }
        if (unanswered > 0 || failedDeletes > 0) {
            LOGGER.warnf("The Agent Health orphan sweep could not check %d conversation(s) and could not clean up %d; the next daily sweep "
                    + "retries while their rows are within eddi.health.orphan-sweep-window, after that they stay until "
                    + "eddi.health.facts-retention", unanswered, failedDeletes);
        }
        return removed;
    }

    /**
     * Checks one batch of conversations against the conversation store's
     * authoritative copy ({@link IConversationMemoryStore#existingConversationIds})
     * and removes the rows (turns, then sessions) of those that no longer exist.
     * Both the window sweep and the full scan come through here.
     *
     * @return the rows removed, or {@code -1} when the conversation store could not
     *         answer — then nothing was deleted: never delete on uncertainty
     */
    private long removeOrphansOf(List<String> batch, Map<String, Set<String>> agentsOf, IHealthOutcomeStore sessions,
                                 IConversationMemoryStore conversationStore, int[] counts) {
        Set<String> existing;
        try {
            existing = conversationStore.existingConversationIds(batch);
        } catch (Exception e) {
            return -1L;
        }
        if (existing == null) {
            return -1L;
        }
        long removed = 0;
        for (String conversationId : batch) {
            if (existing.contains(conversationId)) {
                continue;
            }
            // A conversation found only by its sessions has no recent turn rows, but
            // may have older ones a failed purge left: they are deleted here too.
            long turnRows = deleteOrphanTurns(conversationId, agentsOf.getOrDefault(conversationId, Set.of()), counts);
            if (turnRows < 0) {
                // Turn rows kept: so are the sessions, the next sweep's way back to them.
                continue;
            }
            removed += turnRows;
            // Business events go before the sessions: a session row is the sweeps' only
            // way back to the conversation, so it stays until the events are gone and a
            // failed delete here is retried by the next sweep.
            IHealthEventStore businessEvents = events();
            if (businessEvents != null) {
                try {
                    removed += businessEvents.deleteByConversationId(conversationId);
                } catch (RuntimeException e) {
                    counts[FAILED_DELETES]++;
                    continue;
                }
            }
            if (sessions != null) {
                // Session outcomes are not rolled up into daily rows: deleting them
                // marks no day, and a failure here cannot skip the turn rows' marks.
                try {
                    removed += sessions.deleteByConversationId(conversationId);
                } catch (RuntimeException e) {
                    counts[FAILED_DELETES]++;
                }
            }
        }
        return removed;
    }

    /**
     * The full scan (see the class comment): one page of at most
     * {@code eddi.health.orphan-sweep-max} of the conversations that have session
     * outcomes, from where the previous run stopped, checked like the recent ones.
     * The position moves past a batch only once the conversation store answered for
     * it; a page shorter than the cap reached the end, and the next run starts
     * again from the first conversation.
     *
     * @return the rows removed
     */
    long scanForOrphans() {
        IHealthOutcomeStore sessions = outcomes();
        if (sessions == null || conversations == null || !conversations.isResolvable()) {
            return 0L;
        }
        int max = settings.orphanSweepMax();
        String after;
        List<String> page;
        try {
            after = sessions.orphanScanPosition().orElse(null);
            page = sessions.conversationsAfter(after, max);
        } catch (RuntimeException e) {
            LOGGER.warnf("The Agent Health orphan scan could not read its page of session outcomes; the next daily sweep retries: %s",
                    sanitize(e.getMessage()));
            return 0L;
        }
        IConversationMemoryStore conversationStore = conversations.get();
        long removed = 0;
        int[] counts = new int[2];
        String reached = after;
        boolean complete = true;
        for (int from = 0; from < page.size(); from += BATCH) {
            List<String> batch = page.subList(from, Math.min(page.size(), from + BATCH));
            long batchRemoved = removeOrphansOf(batch, Map.of(), sessions, conversationStore, counts);
            if (batchRemoved < 0) {
                // Cannot tell: stop here, so the next run asks again from this batch.
                complete = false;
                LOGGER.warnf("The Agent Health orphan scan could not check %d conversation(s) against the conversation store; the next daily "
                        + "sweep continues from there", page.size() - from);
                break;
            }
            removed += batchRemoved;
            reached = batch.get(batch.size() - 1);
        }
        // At the end of the table, start over next time.
        String next = complete && page.size() < max ? null : reached;
        if (next == null ? after != null : !next.equals(after)) {
            try {
                // Only from the position read: a node that read the same position and got
                // less far must not set back another node's advance.
                if (!sessions.advanceOrphanScanPosition(after, next)) {
                    LOGGER.debugf("The Agent Health orphan scan position was moved by another node meanwhile; kept as it is");
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("The Agent Health orphan scan could not store its position; the next daily sweep repeats this page: %s",
                        sanitize(e.getMessage()));
            }
        }
        metrics.dropped(HealthMetrics.REASON_ORPHANED, removed);
        if (removed > 0) {
            LOGGER.infof("The Agent Health orphan scan removed %d row(s) (turns and sessions) of conversations that no longer exist", removed);
        }
        if (counts[NO_AGENT] > 0 || counts[FAILED_DELETES] > 0) {
            LOGGER.warnf("The Agent Health orphan scan kept the rows of %d orphaned conversation(s) whose days could not be read and could not "
                    + "clean up %d; the scan reaches them again on its next pass over the table", counts[NO_AGENT], counts[FAILED_DELETES]);
        }
        return removed;
    }

    /**
     * Adds the {@code ids} not yet in {@code into} while it holds fewer than
     * {@code max}.
     *
     * @return whether an id was left out for want of room
     */
    private static boolean addUpTo(Set<String> into, Collection<String> ids, int max) {
        for (String id : ids) {
            if (into.contains(id)) {
                continue;
            }
            if (into.size() >= max) {
                return true;
            }
            into.add(id);
        }
        return false;
    }

    private static final int NO_AGENT = 0;
    private static final int FAILED_DELETES = 1;

    /**
     * Deletes an orphan's turn rows and marks their days for re-roll at once. With
     * no agent known (the recent rows name none, or there are no recent rows — a
     * conversation found by its sessions) the rows are deleted only if their days
     * can be read; otherwise nothing could be re-rolled, so they are kept for the
     * next sweep (or the retention).
     *
     * @return the rows removed, or {@code -1} when they were kept or the delete
     *         failed
     */
    private long deleteOrphanTurns(String conversationId, Set<String> agents, int[] counts) {
        HealthDeletedRows deleted;
        try {
            deleted = agents.isEmpty() ? deleteIfDaysKnown(conversationId) : store.deleteConversationReturningDays(conversationId);
        } catch (RuntimeException e) {
            counts[FAILED_DELETES]++;
            // Part of the rows may be gone already: have their days recomputed.
            if (e instanceof HealthStoreException failure && failure.mayHaveDeleted() != null && dirtyDays != null && dirtyDays.isResolvable()) {
                try {
                    dirtyDays.get().markDeletedRows(conversationId, agents, failure.mayHaveDeleted());
                } catch (RuntimeException markFailure) {
                    LOGGER.debugf("Could not mark the days of partly deleted Agent Health rows dirty: %s", markFailure.getMessage());
                }
            }
            return -1L;
        }
        if (deleted == null && agents.isEmpty()) {
            counts[NO_AGENT]++;
            return -1L;
        }
        if (dirtyDays != null && dirtyDays.isResolvable()) {
            dirtyDays.get().markDeletedRows(conversationId, agents, deleted);
        }
        return deleted == null ? 0L : deleted.deleted();
    }

    /**
     * Deletes a conversation's turn rows only if their (agent, day) pairs can be
     * read first, and answers {@code null} — deleting nothing — when they cannot:
     * with no agent known either, nothing could be re-rolled, so the rows are kept
     * for the next sweep (or the retention). A store's own delete always deletes
     * (the purge's rule), so the read comes first here.
     */
    private HealthDeletedRows deleteIfDaysKnown(String conversationId) {
        Map<String, Set<LocalDate>> days;
        try {
            days = store.agentDaysOfConversation(conversationId);
        } catch (RuntimeException e) {
            return null;
        }
        if (days == null) {
            return null;
        }
        HealthDeletedRows deleted = store.deleteConversationReturningDays(conversationId);
        if (deleted == null || deleted.agentDays() == null) {
            return new HealthDeletedRows(deleted == null ? 0L : deleted.deleted(), days);
        }
        return deleted;
    }

    /**
     * The first UTC day kept: today minus the retention in days. Rows of earlier
     * days are deleted.
     */
    LocalDate cutoff() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(settings.factsRetentionDays());
    }
}
