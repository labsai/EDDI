/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory;
import ai.labs.eddi.engine.documents.index.DocumentIndexLifecycleListener;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.Collections;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.mockito.Mockito.mock;
import java.util.function.UnaryOperator;

/**
 * A thread-safe in-memory {@link IDocumentJobStore} with the semantics of the
 * database implementations (every method one atomic step). Runs
 * {@link DocumentJobStoreContract} in the unit suite and serves as the fake for
 * the sweeper and service tests.
 */
public class InMemoryDocumentJobStore implements IDocumentJobStore {

    private final Map<String, DocumentJob> jobs = new LinkedHashMap<>();
    /**
     * What a write stamps as the job's update time; a test with its own clock sets
     * it.
     */
    Supplier<Instant> written = Instant::now;
    /** Daily page counts by user, then day. */
    private final Map<String, Map<LocalDate, Long>> pages = new LinkedHashMap<>();

    private DocumentJob with(DocumentJob j, State state, String claimedBy, Instant heartbeatAt, int attempts, Progress progress,
                             String reason, ActingAs actingAs, String requestedBy) {
        return new DocumentJob(j.id(), j.ownerScope(), j.ownerKey(), j.rootRef(), j.stages(), j.configHash(), state, actingAs, requestedBy,
                claimedBy, heartbeatAt, attempts, state == State.RUNNING && j.state() == State.QUEUED ? j.claims() + 1 : j.claims(), j.reopens(),
                progress,
                reason, j.createdAt(), written.get());
    }

    @Override
    public synchronized DocumentJob create(DocumentJob job) {
        Optional<DocumentJob> existing = findByKey(job.ownerKey(), job.rootRef(), job.stages(), job.configHash());
        if (existing.isPresent()) {
            return existing.get();
        }
        DocumentJob stored = job.withId(UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        jobs.put(stored.id(), stored);
        return stored;
    }

    @Override
    public synchronized Optional<DocumentJob> read(String jobId) {
        return Optional.ofNullable(jobs.get(jobId));
    }

    @Override
    public synchronized Optional<DocumentJob> findByKey(String ownerKey, String rootRef, Collection<Stage> stages, String configHash) {
        String key = DocumentJob.stagesKey(stages);
        return jobs.values().stream().filter(j -> Objects.equals(j.ownerKey(), ownerKey) && Objects.equals(j.rootRef(), rootRef)
                && j.stagesKey().equals(key) && Objects.equals(j.configHash(), configHash)).findFirst();
    }

    @Override
    public synchronized Optional<DocumentJob> reopen(String jobId, ActingAs actingAs, String requestedBy, Instant now,
                                                     DocumentJob judged) {
        DocumentJob j = jobs.get(jobId);
        if (j == null || (j.state() != State.FAILED && j.state() != State.CANCELLED)
                || judged != null && !j.sameEndAs(judged)) {
            return Optional.empty();
        }
        DocumentJob reopened = with(j, State.QUEUED, null, null, 0, new Progress(0, List.of(), 0, null, j.progress().costUsd()), null,
                actingAs == null ? ActingAs.NOBODY : actingAs,
                requestedBy);
        reopened = new DocumentJob(reopened.id(), reopened.ownerScope(), reopened.ownerKey(), reopened.rootRef(), reopened.stages(),
                reopened.configHash(), reopened.state(), reopened.actingAs(), reopened.requestedBy(), reopened.claimedBy(), reopened.heartbeatAt(),
                reopened.attempts(), reopened.claims(), j.reopens() + 1, reopened.progress(), reopened.reason(), reopened.createdAt(), now);
        jobs.put(jobId, reopened);
        return Optional.of(reopened);
    }

    @Override
    public synchronized Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam) {
        DocumentJob j = jobs.get(jobId);
        if (j == null || j.state() != State.QUEUED
                || j.actingAs().userId() != null && countForUser(j.actingAs().userId(), State.RUNNING) >= maxPerUser
                || j.ownerScope() == OwnerScope.TEAM && countForTeam(j.ownerKey(), State.RUNNING) >= maxPerTeam) {
            return Optional.empty();
        }
        DocumentJob claimed = with(j, State.RUNNING, instanceId, now, j.attempts() + 1, j.progress(), null, j.actingAs(), j.requestedBy());
        jobs.put(jobId, claimed);
        return Optional.of(claimed);
    }

    private boolean held(DocumentJob j, String instanceId, int claim) {
        return j != null && j.state() == State.RUNNING && Objects.equals(j.claimedBy(), instanceId) && j.claims() == claim;
    }

    @Override
    public synchronized boolean heartbeat(String jobId, String instanceId, int claim, Progress progress, Instant now) {
        DocumentJob j = jobs.get(jobId);
        if (!held(j, instanceId, claim)) {
            return false;
        }
        jobs.put(jobId, with(j, State.RUNNING, instanceId, now, j.attempts(), progress, j.reason(), j.actingAs(), j.requestedBy()));
        return true;
    }

    @Override
    public synchronized boolean finish(String jobId, String instanceId, int claim, State terminal, Progress progress, String reason) {
        if (terminal != State.READY && terminal != State.PARTIAL && terminal != State.FAILED) {
            throw new IllegalArgumentException("A job finishes READY, PARTIAL or FAILED, not " + terminal);
        }
        DocumentJob j = jobs.get(jobId);
        if (!held(j, instanceId, claim) && !failedStale(j, instanceId, claim)) {
            return false;
        }
        jobs.put(jobId, with(j, terminal, instanceId, j.heartbeatAt(), j.attempts(), progress, reason, j.actingAs(), j.requestedBy()));
        return true;
    }

    private static boolean failedStale(DocumentJob j, String instanceId, int claim) {
        return j != null && j.state() == State.FAILED && DocumentJob.REASON_ATTEMPTS_EXHAUSTED.equals(j.reason())
                && Objects.equals(j.claimedBy(), instanceId) && j.claims() == claim;
    }

    private int updateWhere(Predicate<DocumentJob> filter, UnaryOperator<DocumentJob> change) {
        int changed = 0;
        for (var entry : jobs.entrySet()) {
            if (filter.test(entry.getValue())) {
                entry.setValue(change.apply(entry.getValue()));
                changed++;
            }
        }
        return changed;
    }

    private static boolean active(DocumentJob j) {
        return j.state() == State.QUEUED || j.state() == State.RUNNING;
    }

    private DocumentJob cancelled(DocumentJob j, String reason) {
        return with(j, State.CANCELLED, j.claimedBy(), j.heartbeatAt(), j.attempts(), j.progress(), reason, j.actingAs(), j.requestedBy());
    }

    @Override
    public synchronized boolean cancel(String jobId, String reason) {
        return updateWhere(j -> j.id().equals(jobId) && active(j), j -> cancelled(j, reason)) > 0;
    }

    @Override
    public synchronized boolean cancelQueued(String jobId, Instant updatedAt, String reason) {
        return updateWhere(j -> j.id().equals(jobId) && j.state() == State.QUEUED && j.updatedAt().equals(updatedAt), j -> cancelled(j, reason)) > 0;
    }

    @Override
    public synchronized boolean cancelClaimed(String jobId, String instanceId, int claim, String reason) {
        return updateWhere(j -> j.id().equals(jobId) && held(j, instanceId, claim), j -> cancelled(j, reason)) > 0;
    }

    private static boolean stale(DocumentJob j, Instant staleBefore) {
        return j.state() == State.RUNNING && j.heartbeatAt() != null && j.heartbeatAt().isBefore(staleBefore);
    }

    @Override
    public synchronized int requeueStale(Instant staleBefore, int maxAttempts) {
        return updateWhere(j -> stale(j, staleBefore) && j.attempts() < maxAttempts,
                j -> with(j, State.QUEUED, null, j.heartbeatAt(), j.attempts(), j.progress(), DocumentJob.REASON_INTERRUPTED, j.actingAs(),
                        j.requestedBy()));
    }

    @Override
    public synchronized int failStale(Instant staleBefore, int maxAttempts) {
        return updateWhere(j -> stale(j, staleBefore) && j.attempts() >= maxAttempts, j -> with(j, State.FAILED, j.claimedBy(), j.heartbeatAt(),
                j.attempts(), j.progress(), DocumentJob.REASON_ATTEMPTS_EXHAUSTED, j.actingAs(), j.requestedBy()));
    }

    @Override
    public synchronized List<DocumentJob> queuedRoundRobin(int limit) {
        List<DocumentJob> oldestFirst = jobs.values().stream().filter(j -> j.state() == State.QUEUED)
                .sorted(Comparator.comparing(DocumentJob::createdAt).thenComparing(DocumentJob::id)).limit(QUEUE_SCAN).toList();
        return IDocumentJobStore.roundRobin(oldestFirst, limit);
    }

    @Override
    public synchronized int cancelByRoot(String rootRef) {
        return updateWhere(j -> Objects.equals(j.rootRef(), rootRef) && active(j), j -> cancelled(j, DocumentJob.REASON_ROOT_DELETED));
    }

    @Override
    public synchronized long deleteByRoot(String rootRef) {
        return removeWhere(j -> Objects.equals(j.rootRef(), rootRef));
    }

    /** Every record held here is readable. */
    @Override
    public synchronized long deleteReadableByRoot(String rootRef) {
        return deleteByRoot(rootRef);
    }

    private static boolean ofUser(DocumentJob j, String userId) {
        return userId != null && (userId.equals(j.actingAs().userId()) || userId.equals(j.requestedBy()));
    }

    @Override
    public synchronized int cancelByUser(String userId) {
        return updateWhere(j -> ofUser(j, userId) && active(j), j -> cancelled(j, DocumentJob.REASON_USER_ERASED));
    }

    @Override
    public synchronized long deleteByUser(String userId) {
        Map<LocalDate, Long> counts = userId == null ? null : pages.remove(userId);
        return removeWhere(j -> ofUser(j, userId)) + (counts == null ? 0 : counts.size());
    }

    @Override
    public synchronized boolean postpone(String jobId, String instanceId, int claim, Progress progress, boolean countsAsAttempt,
                                         String reason) {
        DocumentJob j = jobs.get(jobId);
        if (!held(j, instanceId, claim) && !failedStale(j, instanceId, claim)) {
            return false;
        }
        int attempts = countsAsAttempt ? j.attempts() : Math.max(0, j.attempts() - 1);
        jobs.put(jobId, with(j, State.QUEUED, null, j.heartbeatAt(), attempts, progress, reason, j.actingAs(), j.requestedBy()));
        return true;
    }

    @Override
    public synchronized boolean chargePages(String userId, LocalDate day, int count, long limit) {
        if (userId == null || day == null || count <= 0) {
            return true;
        }
        Map<LocalDate, Long> days = pages.computeIfAbsent(userId, u -> new TreeMap<>());
        long now = days.getOrDefault(day, 0L);
        if (days.containsKey(day) && now >= limit) {
            return false;
        }
        days.put(day, now + count);
        return true;
    }

    @Override
    public synchronized void refundPages(String userId, LocalDate day, int count) {
        Map<LocalDate, Long> days = userId == null ? null : pages.get(userId);
        if (days == null || day == null || count <= 0 || !days.containsKey(day)) {
            return;
        }
        long left = days.get(day) - count;
        if (left <= 0) {
            days.remove(day);
        } else {
            days.put(day, left);
        }
    }

    @Override
    public synchronized long pagesCharged(String userId, LocalDate day) {
        return userId == null ? 0L : pages.getOrDefault(userId, Map.of()).getOrDefault(day, 0L);
    }

    @Override
    public synchronized long prunePageCounts(LocalDate before) {
        long removed = 0;
        for (Map<LocalDate, Long> days : pages.values()) {
            long size = days.size();
            days.keySet().removeIf(day -> day.isBefore(before));
            removed += size - days.size();
        }
        return removed;
    }

    @Override
    public synchronized Map<LocalDate, Long> pageCountsOfUser(String userId) {
        return userId == null ? Map.of() : new LinkedHashMap<>(pages.getOrDefault(userId, Map.of()));
    }

    private long removeWhere(Predicate<DocumentJob> filter) {
        long before = jobs.size();
        jobs.values().removeIf(filter);
        return before - jobs.size();
    }

    @Override
    public synchronized int rekeyOwner(String rootRef, String newOwnerKey, OwnerScope newScope) {
        int moved = 0;
        for (DocumentJob j : List.copyOf(jobs.values())) {
            if (Objects.equals(j.rootRef(), rootRef) && !Objects.equals(j.ownerKey(), newOwnerKey)
                    && rekeyJob(j.id(), j.ownerKey(), newOwnerKey, newScope)) {
                moved++;
            }
        }
        return moved;
    }

    @Override
    public synchronized boolean rekeyJob(String jobId, String expectedOwnerKey, String newOwnerKey, OwnerScope newScope) {
        DocumentJob j = jobs.get(jobId);
        if (j == null || !Objects.equals(j.ownerKey(), expectedOwnerKey)) {
            return false;
        }
        DocumentJob rekeyed = new DocumentJob(j.id(), newScope, newOwnerKey, j.rootRef(), j.stages(), j.configHash(), j.state(), j.actingAs(),
                j.requestedBy(), j.claimedBy(), j.heartbeatAt(), j.attempts(), j.claims(), j.reopens(), j.progress(), j.reason(), j.createdAt(),
                written.get());
        if (jobs.values().stream().anyMatch(other -> !other.id().equals(j.id()) && other.sameKeyAs(rekeyed))) {
            jobs.remove(j.id());
            return false;
        }
        jobs.put(j.id(), rekeyed);
        return true;
    }

    @Override
    public synchronized JobPage page(String afterJobIdOrNull, int limit) {
        List<DocumentJob> found = jobs.values().stream().filter(j -> afterJobIdOrNull == null || j.id().compareTo(afterJobIdOrNull) > 0)
                .sorted(Comparator.comparing(DocumentJob::id)).limit(Math.max(0, limit)).toList();
        return new JobPage(found, found.isEmpty() || found.size() < limit ? null : found.getLast().id());
    }

    private List<DocumentJob> newestFirst(Predicate<DocumentJob> filter, int max) {
        return jobs.values().stream().filter(filter)
                .sorted(Comparator.comparing(DocumentJob::createdAt).thenComparing(DocumentJob::id).reversed()).limit(Math.max(0, max)).toList();
    }

    @Override
    public synchronized List<DocumentJob> findByRootWithout(String rootRef, Set<Stage> excluded, int max) {
        return findByRoot(rootRef, Integer.MAX_VALUE).stream().filter(job -> Collections.disjoint(job.stages(), excluded)).limit(Math.max(0, max))
                .toList();
    }

    @Override
    public synchronized List<DocumentJob> findByRoot(String rootRef, int max) {
        return newestFirst(j -> Objects.equals(j.rootRef(), rootRef), max);
    }

    @Override
    public synchronized List<DocumentJob> findByUser(String userId, int max) {
        return newestFirst(j -> ofUser(j, userId), max);
    }

    @Override
    public synchronized long count(State state) {
        return jobs.values().stream().filter(j -> j.state() == state).count();
    }

    @Override
    public synchronized long countRunningOn(String instanceId) {
        return jobs.values().stream().filter(j -> j.state() == State.RUNNING && Objects.equals(j.claimedBy(), instanceId)).count();
    }

    @Override
    public synchronized long countForUser(String userId, State state) {
        return userId == null ? 0 : jobs.values().stream().filter(j -> j.state() == state && userId.equals(j.actingAs().userId())).count();
    }

    @Override
    public synchronized long countWaitingPlaces(String userId, String exceptRoot) {
        if (userId == null) {
            return 0;
        }
        List<DocumentJob> waiting = jobs.values().stream().filter(j -> j.state() == State.QUEUED && userId.equals(j.actingAs().userId()))
                .toList();
        return waiting.stream().filter(j -> j.stages().contains(Stage.SUMMARY)).count()
                + waiting.stream().filter(j -> !j.stages().contains(Stage.SUMMARY)).map(DocumentJob::rootRef)
                        .filter(root -> !root.equals(exceptRoot)).distinct().count();
    }

    @Override
    public synchronized long countForTeam(String teamOwnerKey, State state) {
        return jobs.values().stream()
                .filter(j -> j.state() == state && j.ownerScope() == OwnerScope.TEAM && Objects.equals(j.ownerKey(), teamOwnerKey)).count();
    }

    /** Test hook: replaces a stored job (e.g. to age its heartbeat). */
    public synchronized void put(DocumentJob job) {
        jobs.put(job.id(), job);
    }

    /**
     * Hands store announcements to the real lifecycle listeners, as CDI would: for
     * tests outside this package. Both observe a deletion, in this order: the job
     * listener cancels, the index listener removes the chunks and then the job
     * records. Here no document index exists, so nothing can keep the records.
     */
    public void deliverDeletions(List<AttachmentRootDeleted> deletions) {
        DocumentJobLifecycleListener jobListener = new DocumentJobLifecycleListener(this);
        var indexListener = new DocumentIndexLifecycleListener(mock(DocumentIndexDirectory.class), mock(RagIngestionService.class), this,
                mock(DocumentIndexing.class), Runnable::run, Duration.ZERO);
        deletions.forEach(event -> {
            jobListener.onRootDeleted(event);
            indexListener.onRootDeleted(event);
        });
    }
}
