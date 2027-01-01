/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * An in-memory {@link IIngestionStateStore} for tests that exercise something
 * else — the pipeline, mostly — without paying for a container.
 *
 * <p>
 * Held honest by {@code InMemoryIngestionStateStoreTest}, which runs the same
 * {@link IngestionStateStoreContract} as the MongoDB and PostgreSQL backends. A
 * test double that quietly behaves differently from production turns a green
 * suite into a lie, which is exactly the trap the two real stores fell into
 * before the shared contract existed.
 */
public class InMemoryIngestionStateStore implements IIngestionStateStore {

    private final Map<String, DocumentState> documents = new LinkedHashMap<>();
    private final Map<String, IngestionRun> runs = new LinkedHashMap<>();

    /**
     * The fence, kept beside the documents because {@link DocumentState} does not
     * expose it: production keeps it in fields of its own and no caller reads it
     * back. A document with no entry here is unowned.
     */
    private final Map<String, String> fencingRunIds = new LinkedHashMap<>();
    private final Map<String, Long> fencingGenerations = new LinkedHashMap<>();

    /** Each run's generation, which production keeps on the run row. */
    private final Map<String, Long> runGenerations = new LinkedHashMap<>();

    /** Neither a source key nor a document URL can contain a newline. */
    private static final String KEY_SEPARATOR = "\n";

    private static String key(String sourceId, String documentId) {
        return sourceId + KEY_SEPARATOR + documentId;
    }

    /** Whether {@code runId} currently holds this document's fence. */
    private boolean owns(String documentKey, String runId) {
        return runId != null && runId.equals(fencingRunIds.get(documentKey));
    }

    /**
     * The generation a new run gets: one past the highest this source has issued.
     * Production reads it off the newest run row.
     */
    private long nextGeneration(String sourceId) {
        long highest = runs.values().stream()
                .filter(run -> run.sourceId().equals(sourceId))
                .map(run -> runGenerations.getOrDefault(run.runId(), 0L))
                .max(Comparator.naturalOrder())
                .orElse(0L);
        return highest + 1;
    }

    /**
     * Claims every document of the source that no newer run already holds, exactly
     * as both backends do when a run starts.
     */
    private void takeOwnership(String sourceId, String runId, long generation) {
        for (DocumentState state : documents.values()) {
            if (!state.sourceId().equals(sourceId)) {
                continue;
            }
            String documentKey = key(state.sourceId(), state.documentId());
            Long held = fencingGenerations.get(documentKey);
            if (held == null || held < generation) {
                fencingRunIds.put(documentKey, runId);
                fencingGenerations.put(documentKey, generation);
            }
        }
    }

    /**
     * Sets a document's fence directly, for the one contract property that cannot
     * be reached through the interface. Mirrors the backends' test hooks.
     */
    public synchronized void forceDocumentOwner(String sourceId, String documentId, String runId) {
        fencingRunIds.put(key(sourceId, documentId), runId);
    }

    @Override
    public synchronized Optional<DocumentState> lookup(String sourceId, String documentId) {
        if (sourceId == null || documentId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(documents.get(key(sourceId, documentId))).map(this::withChain);
    }

    /** Folder chains, kept beside the rows as production keeps them on the row. */
    private final Map<String, String> folderChains = new HashMap<>();

    /** Change-feed cursors, one per source. */
    private final Map<String, String> changeCursors = new HashMap<>();

    private DocumentState withChain(DocumentState state) {
        String documentKey = key(state.sourceId(), state.documentId());
        String chain = folderChains.get(documentKey);
        Work row = work.get(documentKey);
        return new DocumentState(state.sourceId(), state.documentId(), state.contentHash(), state.etag(),
                state.lastModified(), state.firstIngestedAt(), state.lastIngestedAt(), state.lastRunId(),
                state.missedRuns(), state.tombstoned(), state.citationHash(), chain, pending(row),
                deletionPending(row));
    }

    private static boolean pending(Work row) {
        // A poisoned row is still retryable work: it counts as held.
        return row != null && (row.state == WorkState.PENDING || row.state == WorkState.CLAIMED
                || row.state == WorkState.POISON);
    }

    private static boolean deletionPending(Work row) {
        return row != null && (pending(row) || row.state == WorkState.POISON) && DELETE_TOKEN.equals(row.token);
    }

    @Override
    public synchronized Optional<String> changeCursor(String sourceId) {
        return Optional.ofNullable(changeCursors.get(sourceId));
    }

    @Override
    public synchronized boolean recordChangeCursor(String sourceId, String expected, String cursor) {
        if (!Objects.equals(changeCursors.get(sourceId), expected)) {
            return false;
        }
        if (cursor == null) {
            changeCursors.remove(sourceId);
        } else {
            changeCursors.put(sourceId, cursor);
        }
        return true;
    }

    @Override
    public synchronized List<FolderMember> documentsUnderFolder(String sourceId, String folderId,
                                                                String afterDocumentId, int limit) {
        if (folderId == null || folderId.isEmpty()) {
            return List.of();
        }
        String segment = "/" + folderId + "/";
        List<FolderMember> members = new ArrayList<>();
        for (DocumentState state : documents.values()) {
            String documentKey = key(state.sourceId(), state.documentId());
            String chain = folderChains.get(documentKey);
            if (!state.sourceId().equals(sourceId) || chain == null || !chain.contains(segment)) {
                continue;
            }
            Work row = work.get(documentKey);
            boolean pending = pending(row);
            if (state.tombstoned() && !pending) {
                continue;
            }
            if (afterDocumentId != null && state.documentId().compareTo(afterDocumentId) <= 0) {
                continue;
            }
            members.add(new FolderMember(state.documentId(), chain, deletionPending(row)));
        }
        members.sort(Comparator.comparing(FolderMember::documentId));
        return members.size() > Math.max(1, limit) ? List.copyOf(members.subList(0, Math.max(1, limit))) : members;
    }

    @Override
    public synchronized void recordFolderChain(String sourceId, String documentId, String runId,
                                               String folderChain) {
        String documentKey = key(sourceId, documentId);
        if (documents.containsKey(documentKey) && owns(documentKey, runId)) {
            folderChains.put(documentKey, folderChain);
        }
    }

    /**
     * Makes the next {@code recordIngested} calls fail, as a lost database write
     * does.
     */
    public volatile boolean failRecordIngested;

    @Override
    public synchronized void recordIngested(String sourceId, String documentId, String contentHash,
                                            String etag, String lastModified, String runId,
                                            String citationHash) {
        if (failRecordIngested) {
            throw new IllegalStateException("state write failed");
        }

        Instant now = Instant.now();
        String documentKey = key(sourceId, documentId);
        DocumentState existing = documents.get(documentKey);
        if (existing != null && !owns(documentKey, runId)) {
            // Fenced: a run that has been superseded writes nothing.
            return;
        }
        if (existing == null) {
            // A document this source has never held. Production upserts it through a
            // filter that carries the fence, so the new row lands owned by this run --
            // and, deliberately mirrored here, with no generation stamped on it.
            fencingRunIds.put(documentKey, runId);
        }
        Instant firstIngestedAt = existing == null || existing.firstIngestedAt() == null
                ? now
                : existing.firstIngestedAt();

        documents.put(documentKey, new DocumentState(sourceId, documentId, contentHash,
                etag, lastModified, firstIngestedAt, now, runId, 0, false, citationHash));
        appendChunkRun(documentKey, runId, KEPT_CHUNK_RUNS);
        chunkRunsComplete.add(documentKey);
    }

    private void appendChunkRun(String documentKey, String runId, int kept) {
        List<String> known = chunkRuns.computeIfAbsent(documentKey, any -> new ArrayList<>());
        known.add(runId);
        known.subList(0, Math.max(0, known.size() - kept)).clear();
    }

    /** Documents whose {@link #chunkRuns} count. */
    private final Set<String> chunkRunsComplete = new HashSet<>();
    /** The runs that may have written each document's chunks. */
    private final Map<String, List<String>> chunkRuns = new HashMap<>();

    @Override
    public synchronized Optional<Set<String>> chunkRuns(String sourceId, String documentId) {
        String documentKey = key(sourceId, documentId);
        return Optional.ofNullable(chunkRuns.get(documentKey)).filter(any -> chunkRunsComplete.contains(documentKey)).map(Set::copyOf);
    }

    /** For a test: a document as ingested before the runs were recorded. */
    public synchronized void forgetChunkRuns(String sourceId, String documentId) {
        chunkRuns.remove(key(sourceId, documentId));
        chunkRunsComplete.remove(key(sourceId, documentId));
    }

    @Override
    public synchronized void startPublishing(String sourceId, String documentId, String runId) {
        recordContentVersion(sourceId, documentId, runId, null, null, null);
        String documentKey = key(sourceId, documentId);
        if (documents.containsKey(documentKey) && owns(documentKey, runId)) {
            if (chunkRuns.getOrDefault(documentKey, List.of()).size() >= MAX_CHUNK_RUNS) {
                chunkRunsComplete.remove(documentKey);
            }
            appendChunkRun(documentKey, runId, MAX_CHUNK_RUNS);
        }
    }

    /** What each source owes that its work queue cannot hold. */
    private final Map<String, Set<OwedRemoval>> owedRemovals = new HashMap<>();

    private boolean running(String sourceId, String runId) {
        IngestionRun run = runId == null ? null : runs.get(runId);
        return run != null && run.sourceId().equals(sourceId) && run.status() == IngestionRun.Status.RUNNING;
    }

    @Override
    public synchronized boolean oweRemovals(String sourceId, String runId, List<OwedRemoval> removals) {
        IIngestionStateStore.requireFenceFor(runId, removals);
        if (runId != null && !running(sourceId, runId)) {
            return false;
        }
        Set<OwedRemoval> owed = owedRemovals.computeIfAbsent(sourceId, any -> new LinkedHashSet<>());
        for (OwedRemoval removal : removals) {
            if (owed.size() < MAX_OWED_REMOVALS) {
                owed.add(removal);
            }
        }
        return owed.containsAll(removals);
    }

    @Override
    public synchronized List<OwedRemoval> owedRemovals(String sourceId) {
        return List.copyOf(owedRemovals.getOrDefault(sourceId, Set.of()));
    }

    @Override
    public synchronized void settleOwedRemovals(String sourceId, String runId, List<OwedRemoval> removals) {
        if (running(sourceId, runId) && owedRemovals.containsKey(sourceId)) {
            removals.forEach(owedRemovals.get(sourceId)::remove);
        }
    }

    @Override
    public synchronized void recordCitation(String sourceId, String documentId, String runId, String citationHash) {
        DocumentState existing = documents.get(key(sourceId, documentId));
        if (existing == null || !owns(key(sourceId, documentId), runId)) {
            return;
        }
        documents.put(key(sourceId, documentId), new DocumentState(sourceId, documentId, existing.contentHash(),
                existing.etag(), existing.lastModified(), existing.firstIngestedAt(), existing.lastIngestedAt(),
                existing.lastRunId(), existing.missedRuns(), existing.tombstoned(), citationHash));
        if (loseFingerprintAcknowledgement && !IngestionPipeline.CITATION_PENDING.equals(citationHash)) {
            throw new IllegalStateException("acknowledgement lost");
        }
    }

    /**
     * Makes a {@code recordCitation} that writes a fingerprint, not the pending
     * mark, apply its write and then throw, as a write whose acknowledgement is
     * lost does.
     */
    public volatile boolean loseFingerprintAcknowledgement;

    @Override
    public synchronized void recordSeen(String sourceId, String documentId, String runId) {
        DocumentState existing = documents.get(key(sourceId, documentId));
        if (existing == null || !owns(key(sourceId, documentId), runId)) {
            return;
        }
        documents.put(key(sourceId, documentId), new DocumentState(sourceId, documentId, existing.contentHash(),
                existing.etag(), existing.lastModified(), existing.firstIngestedAt(), existing.lastIngestedAt(),
                runId, 0, false, existing.citationHash()));
    }

    @Override
    public synchronized void recordSeen(String sourceId, String documentId, String runId, String etag,
                                        String lastModified) {
        DocumentState existing = documents.get(key(sourceId, documentId));
        if (existing == null || !owns(key(sourceId, documentId), runId)) {
            return;
        }
        // Validators only while the hash is there, as both backends do.
        boolean keepValidators = existing.contentHash() == null;
        documents.put(key(sourceId, documentId), new DocumentState(sourceId, documentId, existing.contentHash(),
                keepValidators ? existing.etag() : etag, keepValidators ? existing.lastModified() : lastModified,
                existing.firstIngestedAt(), existing.lastIngestedAt(), runId, 0, false, existing.citationHash()));
    }

    @Override
    public synchronized void recordUnreachable(String sourceId, String documentId, String runId) {
        DocumentState existing = documents.get(key(sourceId, documentId));
        if (existing == null || !owns(key(sourceId, documentId), runId)) {
            return;
        }
        // Not recordSeen: the miss counter and the tombstone flag stay as they are.
        documents.put(key(sourceId, documentId), new DocumentState(sourceId, documentId, existing.contentHash(),
                existing.etag(), existing.lastModified(), existing.firstIngestedAt(), existing.lastIngestedAt(),
                runId, existing.missedRuns(), existing.tombstoned(), existing.citationHash()));
    }

    @Override
    public synchronized List<DocumentState> bumpAndFindMissing(String sourceId, String runId,
                                                               int missedRunsThreshold) {
        int threshold = Math.max(1, missedRunsThreshold);
        List<DocumentState> missing = new ArrayList<>();

        for (Map.Entry<String, DocumentState> entry : documents.entrySet()) {
            DocumentState state = entry.getValue();
            if (!state.sourceId().equals(sourceId) || state.tombstoned()) {
                continue;
            }
            // Fenced like both backends: a superseded run raises nobody's miss
            // counter and reports nobody as gone, so it deletes no vectors.
            if (!owns(entry.getKey(), runId)) {
                continue;
            }
            int missed = state.missedRuns();
            if (!runId.equals(state.lastRunId())) {
                missed++;
            }
            DocumentState updated = new DocumentState(state.sourceId(), state.documentId(), state.contentHash(),
                    state.etag(), state.lastModified(), state.firstIngestedAt(), state.lastIngestedAt(),
                    state.lastRunId(), missed, false, state.citationHash());
            entry.setValue(updated);
            if (missed >= threshold) {
                missing.add(updated);
            }
        }
        return missing;
    }

    @Override
    public synchronized void markTombstoned(String sourceId, String runId, List<String> documentIds) {
        for (String documentId : documentIds) {
            DocumentState state = documents.get(key(sourceId, documentId));
            if (state == null || !owns(key(sourceId, documentId), runId)) {
                continue;
            }
            documents.put(key(sourceId, documentId), new DocumentState(state.sourceId(), state.documentId(),
                    state.contentHash(), state.etag(), state.lastModified(), state.firstIngestedAt(),
                    state.lastIngestedAt(), state.lastRunId(), state.missedRuns(), true, state.citationHash()));
        }
    }

    @Override
    public synchronized void recordContentVersion(String sourceId, String documentId, String runId,
                                                  String contentHash, String etag, String lastModified) {
        DocumentState existing = documents.get(key(sourceId, documentId));
        if (existing == null || !owns(key(sourceId, documentId), runId)) {
            return;
        }
        documents.put(key(sourceId, documentId), new DocumentState(sourceId, documentId, contentHash, etag,
                lastModified, existing.firstIngestedAt(), existing.lastIngestedAt(), existing.lastRunId(),
                existing.missedRuns(), existing.tombstoned(), existing.citationHash()));
    }

    @Override
    public synchronized void invalidateContent(String sourceId) {
        clearCursors(sourceId);
        chunkRunsComplete.removeIf(documentKey -> documentKey.startsWith(sourceId + KEY_SEPARATOR));
        for (Map.Entry<String, DocumentState> entry : documents.entrySet()) {
            DocumentState state = entry.getValue();
            if (state.sourceId().equals(sourceId)) {
                entry.setValue(new DocumentState(state.sourceId(), state.documentId(), null, null, null,
                        state.firstIngestedAt(), state.lastIngestedAt(), state.lastRunId(), state.missedRuns(),
                        state.tombstoned(), state.citationHash()));
            }
        }
    }

    /** Production keeps these in a table of their own, one row per source. */
    private final Map<String, String> storeFingerprints = new HashMap<>();
    private final Map<String, String> resolvedScopes = new HashMap<>();
    private final Map<String, String> scopeSignatures = new HashMap<>();

    @Override
    public synchronized Optional<String> resolvedScope(String sourceId) {
        return Optional.ofNullable(resolvedScopes.get(sourceId));
    }

    @Override
    public synchronized void recordResolvedScope(String sourceId, String resolvedScope) {
        resolvedScopes.put(sourceId, resolvedScope);
    }

    @Override
    public synchronized Optional<String> scopeSignature(String sourceId) {
        return Optional.ofNullable(scopeSignatures.get(sourceId));
    }

    @Override
    public synchronized void recordScopeSignature(String sourceId, String signature) {
        scopeSignatures.put(sourceId, signature);
    }

    @Override
    public synchronized Optional<String> storeFingerprint(String sourceId) {
        return Optional.ofNullable(storeFingerprints.get(sourceId));
    }

    @Override
    public synchronized void recordStoreFingerprint(String sourceId, String fingerprint) {
        storeFingerprints.put(sourceId, fingerprint);
    }

    /** Per source and month; not touched by purgeSource, as in production. */
    private final Map<String, Double> spend = new HashMap<>();

    @Override
    public synchronized double monthlySpend(String sourceId, YearMonth month) {
        return spend.getOrDefault(key(sourceId, month.toString()), 0.0);
    }

    @Override
    public synchronized void addSpend(String sourceId, YearMonth month, double usd) {
        if (usd > 0 && Double.isFinite(usd)) {
            spend.merge(key(sourceId, month.toString()), usd, Double::sum);
        }
    }

    /** Per source, per partition. */
    private final Map<String, Map<String, PartitionCursor>> cursors = new HashMap<>();

    @Override
    public synchronized List<PartitionCursor> cursors(String sourceId) {
        return List.copyOf(cursors.getOrDefault(sourceId, Map.of()).values());
    }

    @Override
    public synchronized boolean saveCursor(String sourceId, String partitionId, String cursor,
                                           Instant listingStartedAt, String runId) {
        if (cursor == null || cursor.length() > MAX_CURSOR_LENGTH || runId == null) {
            return false;
        }
        // The fence both backends apply: only the source's RUNNING run may write.
        IngestionRun run = runs.get(runId);
        if (run == null || !run.sourceId().equals(sourceId) || run.status() != IngestionRun.Status.RUNNING) {
            return false;
        }
        cursors.computeIfAbsent(sourceId, k -> new LinkedHashMap<>())
                .put(partitionId, new PartitionCursor(partitionId, cursor, listingStartedAt, Instant.now()));
        return true;
    }

    @Override
    public synchronized boolean clearCursorOwnedBy(String sourceId, String partitionId, String runId) {
        IngestionRun run = runId == null ? null : runs.get(runId);
        if (run == null || !run.sourceId().equals(sourceId) || run.status() != IngestionRun.Status.RUNNING) {
            return false;
        }
        clearCursor(sourceId, partitionId);
        return true;
    }

    @Override
    public synchronized void clearCursor(String sourceId, String partitionId) {
        Map<String, PartitionCursor> forSource = cursors.get(sourceId);
        if (forSource != null) {
            forSource.remove(partitionId);
        }
    }

    @Override
    public synchronized void clearCursors(String sourceId) {
        cursors.remove(sourceId);
    }

    @Override
    public synchronized boolean clearCursorsOwnedBy(String sourceId, String runId) {
        IngestionRun run = runId == null ? null : runs.get(runId);
        if (run == null || !run.sourceId().equals(sourceId) || run.status() != IngestionRun.Status.RUNNING) {
            return false;
        }
        cursors.remove(sourceId);
        return true;
    }

    @Override
    public synchronized boolean recordStoreFingerprintIfAbsent(String sourceId, String fingerprint) {
        String held = storeFingerprints.get(sourceId);
        if (held != null && !held.isEmpty()) {
            return false;
        }
        storeFingerprints.put(sourceId, fingerprint);
        return true;
    }

    /**
     * Production keeps these on the same per-source row as the fingerprint, so
     * {@link #purgeSource} takes both.
     */
    private final Map<String, StateGeneration> stateGenerations = new HashMap<>();

    @Override
    public synchronized boolean recordStoreFingerprintUnderClaim(String sourceId, String fingerprint, String claimSourceId,
                                                                 String claimId) {
        IngestionRun claim = runs.get(claimId);
        if (claim == null || !claim.sourceId().equals(claimSourceId) || claim.status() != IngestionRun.Status.RUNNING) {
            return false;
        }
        storeFingerprints.put(sourceId, fingerprint);
        return true;
    }

    @Override
    public synchronized Optional<StateGeneration> stateGeneration(String sourceId) {
        return Optional.ofNullable(stateGenerations.get(sourceId));
    }

    @Override
    public synchronized void recordStateGeneration(String sourceId, StateGeneration generation) {
        stateGenerations.put(sourceId, generation);
    }

    @Override
    public synchronized boolean recordStateGeneration(String sourceId, StateGeneration generation, String runId) {
        IngestionRun claim = runs.get(runId);
        if (claim == null || !claim.sourceId().equals(sourceId) || claim.status() != IngestionRun.Status.RUNNING) {
            return false;
        }
        stateGenerations.put(sourceId, generation);
        return true;
    }

    @Override
    public synchronized PurgeOutcome purgeSourceGeneration(String sourceId, String expectedGeneration, String claimId) {
        IngestionRun claim = runs.get(claimId);
        if (claim == null || !claim.sourceId().equals(sourceId) || claim.status() != IngestionRun.Status.RUNNING) {
            return PurgeOutcome.CLAIM_LOST;
        }
        StateGeneration current = stateGenerations.get(sourceId);
        if (!Objects.equals(current == null ? null : current.generation(), expectedGeneration)) {
            return PurgeOutcome.NOT_CURRENT;
        }
        // The rows the claim owns, as both backends fence the delete.
        String prefix = sourceId + KEY_SEPARATOR;
        List<String> owned = fencingRunIds.entrySet().stream()
                .filter(fence -> fence.getKey().startsWith(prefix) && claimId.equals(fence.getValue()))
                .map(Map.Entry::getKey)
                .toList();
        for (String documentKey : owned) {
            documents.remove(documentKey);
            fencingRunIds.remove(documentKey);
            fencingGenerations.remove(documentKey);
            folderChains.remove(documentKey);
            chunkRuns.remove(documentKey);
            chunkRunsComplete.remove(documentKey);
        }
        owedRemovals.remove(sourceId);
        long claimGeneration = runGenerations.getOrDefault(claimId, 0L);
        runs.values().removeIf(run -> run.sourceId().equals(sourceId)
                && runGenerations.getOrDefault(run.runId(), 0L) < claimGeneration);
        storeFingerprints.remove(sourceId);
        stateGenerations.remove(sourceId);
        resolvedScopes.remove(sourceId);
        scopeSignatures.remove(sourceId);
        // A cursor vouches for the state just purged: kept, the next run would resume a
        // change feed over an empty source and never list what came before it.
        cursors.remove(sourceId);
        changeCursors.remove(sourceId);
        return PurgeOutcome.PURGED;
    }

    /** For a test: state as it was before generations were recorded. */
    synchronized void forgetStateGeneration(String sourceId) {
        stateGenerations.remove(sourceId);
    }

    /**
     * For a test: state as it was before a fingerprint was recorded under this key.
     */
    synchronized void forgetStoreFingerprint(String key) {
        storeFingerprints.remove(key);
    }

    /** Production keeps these in a table of their own, which purgeSource leaves. */
    private final Map<String, PendingCleanup> pendingCleanups = new LinkedHashMap<>();

    @Override
    public synchronized void recordPendingCleanup(PendingCleanup cleanup) {
        PendingCleanup earlier = pendingCleanups.get(cleanup.cleanupKey());
        pendingCleanups.put(cleanup.cleanupKey(),
                cleanup.erasureToken() == null && earlier != null ? linked(cleanup, earlier.erasureToken()) : cleanup);
    }

    private static PendingCleanup linked(PendingCleanup cleanup, String token) {
        return new PendingCleanup(cleanup.cleanupKey(), cleanup.ragConfigId(), cleanup.knowledgeBase(), cleanup.source(),
                cleanup.recordedAt(), cleanup.destination(), cleanup.attempts(), cleanup.lastAttemptAt(), cleanup.vectorsRemoved(),
                cleanup.recordId(), cleanup.stateGeneration(), token, cleanup.contentForgotten());
    }

    @Override
    public synchronized List<PendingCleanup> pendingCleanups(String ragConfigId) {
        return pendingCleanups.values().stream()
                .filter(cleanup -> cleanup.ragConfigId().equals(ragConfigId))
                .sorted(PENDING_CLEANUP_ORDER)
                .toList();
    }

    @Override
    public synchronized List<PendingCleanup> listPendingCleanups(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return pendingCleanups.values().stream()
                .sorted(SWEEP_ORDER)
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized List<String> knowledgeBasesOwed(String cleanupKeyPrefix) {
        return pendingCleanups.values().stream().filter(cleanup -> cleanup.cleanupKey().startsWith(cleanupKeyPrefix))
                .map(PendingCleanup::ragConfigId).distinct().toList();
    }

    @Override
    public synchronized void linkPendingCleanupsToErasure(String ragConfigId, String erasureToken) {
        pendingCleanups(ragConfigId).forEach(cleanup -> pendingCleanups.put(cleanup.cleanupKey(), linked(cleanup, erasureToken)));
    }

    @Override
    public synchronized List<String> knowledgeBasesOwedWithoutLink() {
        return pendingCleanups.values().stream()
                .filter(cleanup -> cleanup.erasureToken() == null && !cleanup.isWholeKnowledgeBase() && !cleanup.isByHand())
                .map(PendingCleanup::ragConfigId).distinct().toList();
    }

    @Override
    public synchronized List<String> knowledgeBasesOwedToErasure(String erasureToken) {
        return pendingCleanups.values().stream().filter(cleanup -> erasureToken.equals(cleanup.erasureToken()))
                .map(PendingCleanup::ragConfigId).distinct().toList();
    }

    /**
     * As both backends sort: never attempted first, then least recently attempted.
     */
    private static final Comparator<PendingCleanup> SWEEP_ORDER = Comparator
            .comparing(PendingCleanup::lastAttemptAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PendingCleanup::recordedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PendingCleanup::cleanupKey);

    @Override
    public synchronized Optional<PendingCleanup> pendingCleanup(String cleanupKey) {
        return Optional.ofNullable(pendingCleanups.get(cleanupKey));
    }

    @Override
    public synchronized boolean notePendingCleanupAttempt(PendingCleanup cleanup, Instant at) {
        PendingCleanup existing = pendingCleanups.get(cleanup.cleanupKey());
        if (!cleanup.sameRecord(existing)) {
            return false;
        }
        // Only the attempt, the minimal form and an unpinned destination -- never the
        // progress, which another retry may have acknowledged meanwhile.
        pendingCleanups.put(cleanup.cleanupKey(), new PendingCleanup(existing.cleanupKey(), existing.ragConfigId(),
                cleanup.knowledgeBase(), cleanup.source(), existing.recordedAt(),
                existing.destination() != null ? existing.destination() : cleanup.destination(), existing.attempts() + 1, at,
                existing.vectorsRemoved(), existing.recordId(), existing.stateGeneration(), existing.erasureToken(),
                existing.contentForgotten()));
        return true;
    }

    @Override
    public synchronized boolean markPendingCleanupVectorsRemoved(PendingCleanup cleanup) {
        PendingCleanup existing = pendingCleanups.get(cleanup.cleanupKey());
        if (!cleanup.sameRecord(existing)) {
            return false;
        }
        // A record pinned to another destination than the one the vectors were removed
        // at is not acknowledged: it stays owed for the destination it names.
        if (existing.destination() != null && !existing.destination().equals(cleanup.destination())) {
            return false;
        }
        pendingCleanups.put(cleanup.cleanupKey(), new PendingCleanup(existing.cleanupKey(), existing.ragConfigId(),
                existing.knowledgeBase(), existing.source(), existing.recordedAt(),
                existing.destination() != null ? existing.destination() : cleanup.destination(), existing.attempts(),
                existing.lastAttemptAt(), true, existing.recordId(), existing.stateGeneration(), existing.erasureToken(),
                existing.contentForgotten()));
        return true;
    }

    @Override
    public synchronized boolean markPendingCleanupContentForgotten(PendingCleanup cleanup) {
        PendingCleanup existing = pendingCleanups.get(cleanup.cleanupKey());
        if (!cleanup.sameRecord(existing)) {
            return false;
        }
        pendingCleanups.put(cleanup.cleanupKey(), new PendingCleanup(existing.cleanupKey(), existing.ragConfigId(),
                existing.knowledgeBase(), existing.source(), existing.recordedAt(), existing.destination(), existing.attempts(),
                existing.lastAttemptAt(), existing.vectorsRemoved(), existing.recordId(), existing.stateGeneration(),
                existing.erasureToken(), true));
        return true;
    }

    private static final Comparator<PendingCleanup> PENDING_CLEANUP_ORDER = Comparator
            .comparing(PendingCleanup::recordedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PendingCleanup::cleanupKey);

    @Override
    public synchronized void clearPendingCleanup(String cleanupKey, String recordId) {
        PendingCleanup existing = pendingCleanups.get(cleanupKey);
        if (existing != null && Objects.equals(existing.recordId(), recordId)) {
            pendingCleanups.remove(cleanupKey);
        }
    }

    @Override
    public synchronized List<DocumentState> listDocuments(String sourceId, int limit) {
        return documents.values().stream()
                .filter(state -> state.sourceId().equals(sourceId))
                .limit(Math.max(1, limit))
                .map(this::withChain)
                .toList();
    }

    @Override
    public synchronized long countHeldDocuments(String sourceId, int limit) {
        return documents.values().stream()
                .filter(state -> state.sourceId().equals(sourceId) && !SWEEP_MARKER.equals(state.documentId()))
                .map(this::withChain)
                .filter(DocumentState::holdsAnything)
                .limit(Math.max(1, limit))
                .count();
    }

    @Override
    public synchronized void purgeSource(String sourceId) {
        documents.values().removeIf(state -> state.sourceId().equals(sourceId));
        runs.values().removeIf(run -> run.sourceId().equals(sourceId));
        storeFingerprints.remove(sourceId);
        cursors.remove(sourceId);
        stateGenerations.remove(sourceId);
        resolvedScopes.remove(sourceId);
        scopeSignatures.remove(sourceId);
        changeCursors.remove(sourceId);
        String prefix = sourceId + KEY_SEPARATOR;
        folderChains.keySet().removeIf(documentKey -> documentKey.startsWith(prefix));
        fencingRunIds.keySet().removeIf(documentKey -> documentKey.startsWith(prefix));
        fencingGenerations.keySet().removeIf(documentKey -> documentKey.startsWith(prefix));
        work.keySet().removeIf(documentKey -> documentKey.startsWith(prefix));
        chunkRuns.keySet().removeIf(documentKey -> documentKey.startsWith(prefix));
        chunkRunsComplete.removeIf(documentKey -> documentKey.startsWith(prefix));
        owedRemovals.remove(sourceId);
    }

    @Override
    public synchronized Optional<String> startRun(String sourceId, Instant staleAfter) {
        if (activeRun(sourceId).isPresent()) {
            return Optional.empty();
        }
        String runId = UUID.randomUUID().toString();
        if (staleAfter != null) {
            staleAfters.put(runId, staleAfter);
        }
        long generation = nextGeneration(sourceId);
        runs.put(runId, new IngestionRun(runId, sourceId, IngestionRun.Status.RUNNING, Instant.now(), null,
                0, 0, 0, 0, 0, 0, 0.0, null));
        runGenerations.put(runId, generation);
        takeOwnership(sourceId, runId, generation);
        return Optional.of(runId);
    }

    @Override
    public synchronized boolean renewRun(String sourceId, String runId, Instant staleAfter) {
        IngestionRun run = runs.get(runId);
        if (run == null || !run.sourceId().equals(sourceId) || run.status() != IngestionRun.Status.RUNNING) {
            return false;
        }
        staleAfters.merge(runId, staleAfter, (stored, proposed) -> proposed.isAfter(stored) ? proposed : stored);
        return true;
    }

    @Override
    public synchronized void finishRun(IngestionRun run) {
        // A finished run holds no claims, as in both real backends.
        if (run.sourceId() != null) {
            releaseClaims(run.sourceId(), run.runId());
        }
        IngestionRun existing = runs.get(run.runId());
        if (existing == null || existing.status() != IngestionRun.Status.RUNNING) {
            // Already closed — reaped while this worker was still going. Both real
            // backends compare-and-set on RUNNING, so the double must too, or it
            // hides the divergence it exists to catch.
            return;
        }
        runs.put(run.runId(), new IngestionRun(run.runId(), existing.sourceId(), run.status(),
                existing.startedAt(), run.finishedAt() == null ? Instant.now() : run.finishedAt(),
                run.documentsSeen(), run.documentsIngested(), run.documentsUnchanged(), run.documentsFailed(),
                run.documentsTombstoned(), run.segmentsStored(), run.costUsd(), run.error(),
                run.documentsSkipped(),
                run.stopReason() != null ? run.stopReason() : existing.stopReason(),
                run.trigger() != null ? run.trigger() : existing.trigger(),
                run.documentsThrottled(), run.resumeAfter(),
                run.changeFeed() != null ? run.changeFeed() : existing.changeFeed(), run.changesSeen(),
                run.media()));
    }

    @Override
    public synchronized void reportProgress(IngestionRun progress) {
        IngestionRun existing = runs.get(progress.runId());
        if (existing == null || existing.status() != IngestionRun.Status.RUNNING) {
            return;
        }
        runs.put(progress.runId(), new IngestionRun(existing.runId(), existing.sourceId(), existing.status(),
                existing.startedAt(), null, progress.documentsSeen(), progress.documentsIngested(),
                progress.documentsUnchanged(), progress.documentsFailed(), progress.documentsTombstoned(),
                progress.segmentsStored(), progress.costUsd(), existing.error(), progress.documentsSkipped(),
                existing.stopReason(), progress.trigger() != null ? progress.trigger() : existing.trigger(),
                progress.documentsThrottled(), existing.resumeAfter(), existing.changeFeed(), existing.changesSeen(),
                progress.media()));
    }

    @Override
    public synchronized Optional<IngestionRun> activeRun(String sourceId) {
        return runs.values().stream()
                .filter(run -> run.sourceId().equals(sourceId) && run.status() == IngestionRun.Status.RUNNING)
                .findFirst();
    }

    @Override
    public synchronized List<IngestionRun> listRuns(String sourceId, int limit) {
        return runs.values().stream()
                .filter(run -> run.sourceId().equals(sourceId))
                .filter(run -> run.status() != IngestionRun.Status.MAINTENANCE)
                .sorted(Comparator.comparing(IngestionRun::startedAt).reversed())
                .limit(Math.max(1, limit))
                .toList();
    }

    /**
     * Backdates a run, so a test can produce the one state that matters here: a
     * RUNNING row older than the stale threshold, left by a process that died.
     * Without it a reaping test can only reap runs it started moments ago, which
     * the production threshold would never touch.
     */
    /** Each run's recorded deadline, when it was claimed with one. */
    private final Map<String, Instant> staleAfters = new HashMap<>();

    public synchronized void backdateRun(String runId, Instant startedAt) {
        IngestionRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("no such run: " + runId);
        }
        runs.put(runId, new IngestionRun(run.runId(), run.sourceId(), run.status(), startedAt, run.finishedAt(),
                run.documentsSeen(), run.documentsIngested(), run.documentsUnchanged(), run.documentsFailed(),
                run.documentsTombstoned(), run.segmentsStored(), run.costUsd(), run.error(), run.documentsSkipped(),
                run.stopReason(), run.trigger(), run.documentsThrottled(), run.resumeAfter(), run.changeFeed(),
                run.changesSeen(), run.media()));
    }

    /**
     * Lets every RUNNING run of {@code sourceId} that was claimed with a deadline
     * pass it, without reaping it: a claim whose lease ran out and that nobody has
     * reaped yet, the one state in which a renewal has something to write.
     */
    public synchronized void expireClaimDeadlines(String sourceId) {
        for (IngestionRun run : runs.values()) {
            if (run.sourceId().equals(sourceId) && run.status() == IngestionRun.Status.RUNNING && staleAfters.containsKey(run.runId())) {
                staleAfters.put(run.runId(), Instant.now().minusSeconds(60));
            }
        }
    }

    @Override
    public synchronized int reapStaleRuns(String sourceId, Instant startedBefore) {
        List<String> reaped = new ArrayList<>();
        for (Map.Entry<String, IngestionRun> entry : runs.entrySet()) {
            IngestionRun run = entry.getValue();
            Instant deadline = staleAfters.get(run.runId());
            boolean stale = deadline != null ? deadline.isBefore(Instant.now()) : run.startedAt().isBefore(startedBefore);
            if (run.sourceId().equals(sourceId) && run.status() == IngestionRun.Status.RUNNING && stale) {
                entry.setValue(new IngestionRun(run.runId(), run.sourceId(), IngestionRun.Status.FAILED,
                        run.startedAt(), Instant.now(), run.documentsSeen(), run.documentsIngested(),
                        run.documentsUnchanged(), run.documentsFailed(), run.documentsTombstoned(),
                        run.segmentsStored(), run.costUsd(),
                        "Run abandoned — no completion recorded before the stale threshold",
                        run.documentsSkipped(), run.stopReason(), run.trigger(), run.documentsThrottled(), run.resumeAfter(),
                        run.changeFeed(), run.changesSeen(), run.media()));
                reaped.add(run.runId());
            }
        }
        // Scoped to the runs this call reaped, and to nobody else. A source-wide
        // release would wipe the fence of a replacement run that claimed the source
        // between the two writes, and every write it made afterwards would silently
        // match nothing.
        if (!reaped.isEmpty()) {
            String prefix = sourceId + KEY_SEPARATOR;
            fencingRunIds.entrySet().removeIf(
                    fence -> fence.getKey().startsWith(prefix) && reaped.contains(fence.getValue()));
            // The dead runs' claims go back to pending at once, as in production.
            for (Work row : work.values()) {
                if (row.sourceId.equals(sourceId) && row.state == WorkState.CLAIMED
                        && reaped.contains(row.claimedBy)) {
                    row.state = WorkState.PENDING;
                    row.claimedBy = null;
                    row.claimUntil = null;
                }
            }
        }
        return reaped.size();
    }

    // === the work table ===

    /**
     * A row's work columns, kept beside its DocumentState as production keeps them
     * on the row.
     */
    private static final class Work {
        final String sourceId;
        final String documentId;
        WorkState state;
        long version;
        String token;
        String payload;
        Instant notBefore;
        int attempts;
        String lastError;
        String claimedBy;
        Instant claimUntil;
        boolean started;

        Work(String sourceId, String documentId) {
            this.sourceId = sourceId;
            this.documentId = documentId;
        }
    }

    private final Map<String, Work> work = new LinkedHashMap<>();

    /** Sets a claimed row's claimer directly — see the work-queue contract. */
    public synchronized void forceClaimedBy(String sourceId, String documentId, String claimer) {
        Work row = work.get(key(sourceId, documentId));
        if (row != null) {
            row.claimedBy = claimer;
        }
    }

    /** Lets a test see a row's error without a getter in the interface. */
    public synchronized String lastWorkError(String sourceId, String documentId) {
        Work row = work.get(key(sourceId, documentId));
        return row == null ? null : row.lastError;
    }

    /** Every request ever written to the work table, for tests. */
    public final List<WorkRequest> enqueued = new ArrayList<>();

    /** When set, the next page written to the work table fails with it. */
    public volatile RuntimeException enqueueFailure;

    @Override
    public synchronized List<EnqueueOutcome> enqueueWork(String sourceId, String runId, List<WorkRequest> requests,
                                                         Instant now) {
        if (enqueueFailure != null) {
            throw enqueueFailure;
        }
        if (requests.size() > MAX_ENQUEUE_BATCH) {
            throw new IllegalArgumentException("At most " + MAX_ENQUEUE_BATCH + " documents are queued at a time");
        }
        // Every payload, before the collapse drops any: as both database stores do.
        for (WorkRequest request : requests) {
            if (request.payload() != null && request.payload().length() > MAX_PAYLOAD_LENGTH) {
                throw new IllegalArgumentException("A work payload is limited to " + MAX_PAYLOAD_LENGTH + " characters");
            }
        }
        enqueued.addAll(requests);
        return IngestionWorkQueue.lastPerDocument(requests,
                latest -> latest.stream().map(request -> enqueueOne(sourceId, runId, request, now)).toList());
    }

    private EnqueueOutcome enqueueOne(String sourceId, String runId, WorkRequest request, Instant now) {
        String documentKey = key(sourceId, request.documentId());
        DocumentState existing = documents.get(documentKey);
        if (existing == null) {
            documents.put(documentKey, new DocumentState(sourceId, request.documentId(), null, null, null, null,
                    null, runId, 0, true, null));
            fencingRunIds.put(documentKey, runId);
            if (request.folderChain() != null) {
                folderChains.put(documentKey, request.folderChain());
            }
            Work row = new Work(sourceId, request.documentId());
            arm(row, request, now, 1);
            work.put(documentKey, row);
            return EnqueueOutcome.QUEUED;
        }
        if (!owns(documentKey, runId)) {
            return EnqueueOutcome.FENCED;
        }
        documents.put(documentKey, withRunId(existing, runId));
        if (request.folderChain() != null) {
            folderChains.put(documentKey, request.folderChain());
        }
        Work row = work.computeIfAbsent(documentKey, ignored -> new Work(sourceId, request.documentId()));
        boolean doneNeverIngested = row.state == WorkState.DONE && existing.lastIngestedAt() == null;
        boolean equal = (row.state == WorkState.PENDING || row.state == WorkState.CLAIMED
                || row.state == WorkState.POISON || doneNeverIngested)
                && Objects.equals(row.token, request.versionToken())
                && (!DELETE_TOKEN.equals(row.token) || Objects.equals(row.payload, request.payload()));
        if (equal) {
            return EnqueueOutcome.ALREADY_QUEUED;
        }
        arm(row, request, now, row.version + 1);
        return EnqueueOutcome.QUEUED;
    }

    private static void arm(Work row, WorkRequest request, Instant now, long version) {
        row.state = WorkState.PENDING;
        row.version = version;
        row.token = request.versionToken();
        row.payload = request.payload();
        row.notBefore = now;
        row.attempts = 0;
        row.lastError = null;
        row.claimedBy = null;
        row.claimUntil = null;
        row.started = false;
    }

    private static DocumentState withRunId(DocumentState state, String runId) {
        return new DocumentState(state.sourceId(), state.documentId(), state.contentHash(), state.etag(),
                state.lastModified(), state.firstIngestedAt(), state.lastIngestedAt(), runId, state.missedRuns(),
                state.tombstoned(), state.citationHash());
    }

    @Override
    public synchronized List<WorkClaim> claimWork(String sourceId, String claimer, int limit, Instant now,
                                                  Instant claimUntil) {
        List<Work> due = new ArrayList<>();
        for (Map.Entry<String, Work> entry : work.entrySet()) {
            Work row = entry.getValue();
            if (!row.sourceId.equals(sourceId) || !owns(entry.getKey(), claimer)) {
                continue;
            }
            boolean pending = row.state == WorkState.PENDING && !row.notBefore.isAfter(now);
            boolean lapsed = row.state == WorkState.CLAIMED
                    && (!row.claimUntil.isAfter(now) || !claimer.equals(row.claimedBy));
            if (pending || lapsed) {
                due.add(row);
            }
        }
        due.sort(Comparator.comparing((Work row) -> !DELETE_TOKEN.equals(row.token))
                .thenComparing(row -> row.notBefore, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(row -> row.documentId));
        List<WorkClaim> claims = new ArrayList<>();
        for (Work row : due) {
            if (claims.size() >= limit) {
                break;
            }
            row.state = WorkState.CLAIMED;
            row.claimedBy = claimer;
            row.claimUntil = claimUntil;
            boolean interrupted = row.started;
            row.started = false;
            row.attempts += interrupted ? 1 : 0;
            claims.add(new WorkClaim(row.documentId, row.version, row.token, row.payload, row.attempts, interrupted));
        }
        return claims;
    }

    private Work held(String sourceId, String documentId, String claimer, long workVersion) {
        Work row = work.get(key(sourceId, documentId));
        if (row == null || row.state != WorkState.CLAIMED || !claimer.equals(row.claimedBy)
                || row.version != workVersion) {
            return null;
        }
        return row;
    }

    @Override
    public synchronized boolean startWork(String sourceId, String documentId, String claimer, long workVersion) {
        Work row = held(sourceId, documentId, claimer, workVersion);
        if (row == null) {
            return false;
        }
        row.started = true;
        return true;
    }

    @Override
    public synchronized boolean completeWork(String sourceId, String documentId, String claimer, long workVersion) {
        Work row = held(sourceId, documentId, claimer, workVersion);
        if (row == null) {
            return false;
        }
        row.state = WorkState.DONE;
        row.started = false;
        row.claimedBy = null;
        row.claimUntil = null;
        row.notBefore = null;
        row.attempts = 0;
        row.lastError = null;
        row.payload = null;
        return true;
    }

    @Override
    public synchronized boolean deferWork(String sourceId, String documentId, String claimer, long workVersion,
                                          Instant notBefore) {
        Work row = held(sourceId, documentId, claimer, workVersion);
        if (row == null) {
            return false;
        }
        row.state = WorkState.PENDING;
        row.started = false;
        row.notBefore = notBefore;
        row.claimedBy = null;
        row.claimUntil = null;
        return true;
    }

    @Override
    public synchronized FailOutcome failWork(String sourceId, String documentId, String claimer, long workVersion,
                                             String error, Instant notBefore, int maxAttempts) {
        Work row = held(sourceId, documentId, claimer, workVersion);
        if (row == null) {
            return FailOutcome.NOT_CLAIMED;
        }
        row.attempts++;
        row.started = false;
        row.lastError = error;
        row.claimedBy = null;
        row.claimUntil = null;
        if (row.attempts >= Math.max(1, maxAttempts)) {
            row.state = WorkState.POISON;
            row.notBefore = null;
            return FailOutcome.POISONED;
        }
        row.state = WorkState.PENDING;
        row.notBefore = notBefore;
        return FailOutcome.RETRY;
    }

    @Override
    public synchronized int releaseClaims(String sourceId, String claimer) {
        int released = 0;
        for (Work row : work.values()) {
            if (row.sourceId.equals(sourceId) && row.state == WorkState.CLAIMED && claimer.equals(row.claimedBy)) {
                row.state = WorkState.PENDING;
                row.started = false;
                row.claimedBy = null;
                row.claimUntil = null;
                released++;
            }
        }
        return released;
    }

    @Override
    public synchronized int resumeDeferredWork(String sourceId, String runId, Instant deferredUntil, Instant now) {
        int resumed = 0;
        for (Work row : work.values()) {
            if (row.sourceId.equals(sourceId) && row.state == WorkState.PENDING && deferredUntil.equals(row.notBefore)
                    && owns(key(sourceId, row.documentId), runId)) {
                row.notBefore = now;
                resumed++;
            }
        }
        return resumed;
    }

    @Override
    public synchronized int deferDueWork(String sourceId, String runId, Instant notBefore) {
        int deferred = 0;
        for (Work row : work.values()) {
            if (row.sourceId.equals(sourceId) && row.state == WorkState.PENDING && !DELETE_TOKEN.equals(row.token)
                    && owns(key(sourceId, row.documentId), runId)
                    && (row.notBefore == null || row.notBefore.isBefore(notBefore))) {
                row.notBefore = notBefore;
                deferred++;
            }
        }
        return deferred;
    }

    @Override
    public synchronized boolean cancelQueuedDeletion(String sourceId, String documentId, String runId) {
        String documentKey = key(sourceId, documentId);
        Work row = work.get(documentKey);
        if (row == null || !owns(documentKey, runId) || !DELETE_TOKEN.equals(row.token)
                || (row.state != WorkState.PENDING && row.state != WorkState.CLAIMED && row.state != WorkState.POISON)) {
            return false;
        }
        row.state = null;
        row.payload = null;
        row.notBefore = null;
        row.attempts = 0;
        row.lastError = null;
        row.claimedBy = null;
        row.claimUntil = null;
        return true;
    }

    @Override
    public synchronized int cancelUnlistedWork(String sourceId, String runId) {
        int cancelled = 0;
        for (Map.Entry<String, Work> entry : work.entrySet()) {
            Work row = entry.getValue();
            DocumentState state = documents.get(entry.getKey());
            if (!row.sourceId.equals(sourceId) || !owns(entry.getKey(), runId)
                    || (row.state != WorkState.PENDING && row.state != WorkState.POISON
                            && !(row.state == WorkState.CLAIMED && !runId.equals(row.claimedBy)))
                    || DELETE_TOKEN.equals(row.token)
                    || (state != null && runId.equals(state.lastRunId()))) {
                continue;
            }
            row.state = null;
            row.payload = null;
            row.notBefore = null;
            row.attempts = 0;
            row.lastError = null;
            row.claimedBy = null;
            row.claimUntil = null;
            cancelled++;
        }
        return cancelled;
    }

    @Override
    public synchronized boolean cancelWork(String sourceId, String documentId, String runId) {
        String documentKey = key(sourceId, documentId);
        Work row = work.get(documentKey);
        boolean inherited = row != null && row.state == WorkState.CLAIMED && !runId.equals(row.claimedBy);
        if (row == null || !owns(documentKey, runId)
                || (row.state != WorkState.PENDING && row.state != WorkState.POISON && !inherited)) {
            return false;
        }
        row.state = null;
        row.payload = null;
        row.notBefore = null;
        row.attempts = 0;
        row.lastError = null;
        row.claimedBy = null;
        row.claimUntil = null;
        return true;
    }

    @Override
    public synchronized WorkCounts workCounts(String sourceId, Instant now) {
        long queued = 0;
        long waiting = 0;
        long inFlight = 0;
        long done = 0;
        long failed = 0;
        Instant next = null;
        for (Work row : work.values()) {
            if (!row.sourceId.equals(sourceId) || row.state == null) {
                continue;
            }
            switch (row.state) {
                case PENDING -> {
                    if (row.notBefore.isAfter(now)) {
                        waiting++;
                        next = next == null || row.notBefore.isBefore(next) ? row.notBefore : next;
                    } else {
                        queued++;
                    }
                }
                case CLAIMED -> {
                    if (row.claimUntil.isAfter(now)) {
                        inFlight++;
                    } else {
                        queued++;
                    }
                }
                case DONE -> done++;
                case POISON -> failed++;
            }
        }
        return new WorkCounts(queued, waiting, inFlight, done, failed, next);
    }

    @Override
    public synchronized boolean completeWorkPricedOut(String sourceId, String documentId, String claimer,
                                                      long workVersion, long costMicros) {
        Work row = held(sourceId, documentId, claimer, workVersion);
        if (!completeWork(sourceId, documentId, claimer, workVersion)) {
            return false;
        }
        row.lastError = IngestionWorkQueue.pricedOutNote(costMicros);
        return true;
    }

    @Override
    public synchronized int forgetPricedOut(String sourceId, String runId, long affordableMicros) {
        String limit = IngestionWorkQueue.pricedOutNote(affordableMicros);
        int forgotten = 0;
        for (var entry : work.entrySet()) {
            Work row = entry.getValue();
            if (row.sourceId.equals(sourceId) && row.state == WorkState.DONE && owns(entry.getKey(), runId)
                    && row.lastError != null && row.lastError.startsWith(IngestionWorkQueue.PRICED_OUT_PREFIX)
                    && row.lastError.compareTo(limit) <= 0) {
                row.token = "";
                row.lastError = null;
                forgotten++;
            }
        }
        return forgotten;
    }

    @Override
    public synchronized int rearmFailedDeletions(String sourceId, String runId, Instant now) {
        int rearmed = 0;
        for (var entry : work.entrySet()) {
            Work row = entry.getValue();
            if (row.sourceId.equals(sourceId) && row.state == WorkState.POISON && owns(entry.getKey(), runId)
                    && IngestionWorkQueue.DELETE_TOKEN.equals(row.token)) {
                row.state = WorkState.PENDING;
                row.notBefore = now;
                rearmed++;
            }
        }
        return rearmed;
    }

    @Override
    public synchronized int retryFailedWork(String sourceId, Instant now) {
        int rearmed = 0;
        for (Work row : work.values()) {
            if (row.sourceId.equals(sourceId) && row.state == WorkState.POISON) {
                row.state = WorkState.PENDING;
                row.attempts = 0;
                row.lastError = null;
                row.notBefore = now;
                rearmed++;
            }
        }
        return rearmed;
    }
}
