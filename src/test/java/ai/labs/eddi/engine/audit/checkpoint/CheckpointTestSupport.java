/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditEntryRef;
import ai.labs.eddi.secrets.ISecretProvider;
import jakarta.enterprise.inject.Instance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * Fakes shared by the checkpoint tests: a vault that holds system values in
 * memory, a ledger store, a checkpoint store, and a clock that is set by hand.
 */
public final class CheckpointTestSupport {

    private CheckpointTestSupport() {
    }

    /** A vault whose system values live in {@code values}. */
    @SuppressWarnings("unchecked")
    public static Instance<ISecretProvider> vault(Map<String, String> values) {
        ISecretProvider provider = mock(ISecretProvider.class);
        try {
            lenient().when(provider.isAvailable()).thenReturn(true);
            lenient().when(provider.pinSystemValue(anyString(), anyString())).thenAnswer(call -> {
                values.putIfAbsent(call.getArgument(0), call.getArgument(1));
                return values.get(call.<String>getArgument(0));
            });
            lenient().when(provider.readSystemValue(anyString())).thenAnswer(call -> Optional.ofNullable(values.get(call.<String>getArgument(0))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Instance<ISecretProvider> instance = mock(Instance.class);
        lenient().when(instance.isUnsatisfied()).thenReturn(false);
        lenient().when(instance.get()).thenReturn(provider);
        return instance;
    }

    /**
     * The same vault as {@link #vault} seen by a replica whose reads all come too
     * early: {@code readSystemValue} finds nothing, while a pin still meets what
     * another replica pinned first.
     */
    @SuppressWarnings("unchecked")
    public static Instance<ISecretProvider> vaultWhoseReadsMiss(Map<String, String> values) {
        Instance<ISecretProvider> instance = vault(values);
        try {
            lenient().when(instance.get().readSystemValue(anyString())).thenReturn(Optional.empty());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return instance;
    }

    public static AuditCheckpointKeys keys() {
        return new AuditCheckpointKeys(vault(new ConcurrentHashMap<>()));
    }

    public static AuditCheckpointSettings settings(Duration settleDelay, Duration lookback, int maxEntries) {
        return new AuditCheckpointSettings(true, Duration.ofHours(1), settleDelay, lookback, maxEntries, 1);
    }

    /** An entry with the fields a checkpoint reads; the content is filler. */
    public static AuditEntry entry(String conversationId, long sequence, Instant timestamp, String hmac, String agentSignature) {
        return new AuditEntry(UUID.randomUUID().toString(), conversationId, "agent-1", 1, "user-1", "production", 0, "ai.labs.llm", "llm", 0, 5L,
                Map.of("input", "hello"), Map.of("output", "hi"), null, null, List.of("reply"), 0.0, timestamp, hmac, agentSignature, sequence);
    }

    /** A clock that only moves when told to. */
    public static final class TestClock extends Clock {
        private volatile Instant now;

        public TestClock(Instant start) {
            this.now = start;
        }

        public void set(Instant instant) {
            this.now = instant;
        }

        public void advance(Duration duration) {
            this.now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /**
     * A ledger store in memory. Reads by time return entries of one timestamp in
     * insertion order, which is not id order, so a caller that relied on the
     * store's order within a millisecond would be caught.
     */
    public static final class InMemoryLedger implements IAuditStore {
        private final Map<String, AuditEntry> rows = new LinkedHashMap<>();

        public synchronized List<AuditEntry> rows() {
            return new ArrayList<>(rows.values());
        }

        public synchronized AuditEntry byId(String id) {
            return rows.get(id);
        }

        /** Overwrites a row in place: what someone with database access can do. */
        public synchronized void tamper(AuditEntry entry) {
            rows.put(entry.id(), entry);
        }

        public synchronized void delete(String id) {
            rows.remove(id);
        }

        @Override
        public synchronized void appendEntry(AuditEntry entry) {
            rows.putIfAbsent(entry.id(), entry);
        }

        @Override
        public synchronized void appendBatch(List<AuditEntry> entries) {
            entries.forEach(e -> rows.putIfAbsent(e.id(), e));
        }

        private synchronized List<AuditEntry> page(Predicate<AuditEntry> filter, int skip, int limit) {
            return rows.values().stream().filter(filter)
                    .sorted(Comparator.comparing(AuditEntry::timestamp).reversed().thenComparing(AuditEntry::id)).skip(skip).limit(limit).toList();
        }

        @Override
        public List<AuditEntry> getEntries(String conversationId, int skip, int limit) {
            return page(e -> Objects.equals(conversationId, e.conversationId()), skip, limit);
        }

        @Override
        public List<AuditEntry> getEntriesByAgent(String agentId, Integer agentVersion, int skip, int limit) {
            return page(e -> Objects.equals(agentId, e.agentId()), skip, limit);
        }

        @Override
        public synchronized long countByConversation(String conversationId) {
            return rows.values().stream().filter(e -> Objects.equals(conversationId, e.conversationId())).count();
        }

        @Override
        public List<AuditEntry> getEntriesByUserId(String userId, int skip, int limit) {
            return page(e -> Objects.equals(userId, e.userId()), skip, limit);
        }

        @Override
        public synchronized long pseudonymizeByUserId(String userId, String pseudonym) {
            long changed = 0;
            for (AuditEntry row : new ArrayList<>(rows.values())) {
                if (userId.equals(row.userId())) {
                    rows.put(row.id(), row.withUserId(pseudonym));
                    changed++;
                }
            }
            return changed;
        }

        @Override
        public synchronized boolean redactEntry(AuditEntry redacted, String expectedHmac) {
            AuditEntry current = rows.get(redacted.id());
            if (current == null || !Objects.equals(current.hmac(), expectedHmac)) {
                return false;
            }
            rows.put(redacted.id(), current.withUserId(redacted.userId())
                    .withPayload(redacted.input(), redacted.output(), redacted.llmDetail(), redacted.toolCalls()).withHmac(redacted.hmac())
                    .withAgentSignature(redacted.agentSignature()));
            return true;
        }

        @Override
        public boolean supportsSequence() {
            return true;
        }

        @Override
        public synchronized long maxSequence(String conversationId) {
            return rows.values().stream().filter(e -> Objects.equals(conversationId, e.conversationId())).mapToLong(AuditEntry::sequence).max()
                    .orElse(AuditEntry.UNSEQUENCED);
        }

        @Override
        public synchronized List<AuditEntryRef> getEntryRefsByTimeRange(Instant fromInclusive, Instant toExclusive, int limit) {
            return rows.values().stream().filter(e -> !e.timestamp().isBefore(fromInclusive) && e.timestamp().isBefore(toExclusive))
                    .sorted(Comparator.comparing(AuditEntry::timestamp)).limit(limit).map(AuditEntryRef::of).toList();
        }

        @Override
        public synchronized List<AuditEntry> getEntriesByIds(Collection<String> ids) {
            return ids.stream().map(rows::get).filter(Objects::nonNull).toList();
        }
    }

    /** A publication store in memory. */
    public static final class InMemoryPublicationStore implements IAuditCheckpointPublicationStore {
        private final Map<String, TreeMap<Long, AuditCheckpointDelivery>> deliveries = new LinkedHashMap<>();

        @Override
        public synchronized Optional<AuditCheckpointDelivery> latest(String sink) {
            TreeMap<Long, AuditCheckpointDelivery> bySink = deliveries.get(sink);
            return bySink == null || bySink.isEmpty() ? Optional.empty() : Optional.of(bySink.lastEntry().getValue());
        }

        @Override
        public synchronized Optional<AuditCheckpointDelivery> byNumber(String sink, long number) {
            return Optional.ofNullable(deliveries.getOrDefault(sink, new TreeMap<>()).get(number));
        }

        @Override
        public synchronized void record(AuditCheckpointDelivery delivery) {
            deliveries.computeIfAbsent(delivery.sink(), k -> new TreeMap<>()).put(delivery.number(), delivery);
        }

        @Override
        public synchronized void deleteAbove(String sink, long number) {
            TreeMap<Long, AuditCheckpointDelivery> bySink = deliveries.get(sink);
            if (bySink != null) {
                bySink.tailMap(number, false).clear();
            }
        }
    }

    /** A checkpoint store in memory, with the real store's commit rule. */
    public static final class InMemoryCheckpointStore implements IAuditCheckpointStore {
        private final TreeMap<Long, AuditCheckpoint> checkpoints = new TreeMap<>();
        private final Map<String, List<AuditCheckpointLeaf>> leaves = new LinkedHashMap<>();
        /** Runs between {@link #insertLeaves} and {@link #commit}, once. */
        public volatile Runnable beforeCommit;
        /** The next commit stores its checkpoint and then throws, once. */
        public volatile boolean failAfterCommit;

        public synchronized void tamper(AuditCheckpoint checkpoint) {
            checkpoints.put(checkpoint.number(), checkpoint);
        }

        public synchronized void remove(long number) {
            checkpoints.remove(number);
        }

        public synchronized void tamperLeaf(String checkpointId, int index, AuditCheckpointLeaf leaf) {
            leaves.get(checkpointId).set(index, leaf);
        }

        public synchronized void removeLeaf(String checkpointId, int index) {
            leaves.get(checkpointId).remove(index);
        }

        public synchronized Set<String> leafOwners() {
            return new HashSet<>(leaves.keySet());
        }

        @Override
        public synchronized Optional<AuditCheckpoint> latest() {
            return checkpoints.isEmpty() ? Optional.empty() : Optional.of(checkpoints.lastEntry().getValue());
        }

        @Override
        public synchronized Optional<AuditCheckpoint> byNumber(long number) {
            return Optional.ofNullable(checkpoints.get(number));
        }

        @Override
        public synchronized List<AuditCheckpoint> list(int skip, int limit) {
            return checkpoints.tailMap(0L, true).descendingMap().values().stream().skip(skip).limit(limit).toList();
        }

        @Override
        public synchronized List<AuditCheckpoint> range(long fromNumber, int limit) {
            return checkpoints.tailMap(fromNumber, true).values().stream().limit(limit).toList();
        }

        @Override
        public synchronized long count() {
            return checkpoints.tailMap(0L, true).size();
        }

        @Override
        public synchronized void insertLeaves(List<AuditCheckpointLeaf> batch) {
            for (AuditCheckpointLeaf leaf : batch) {
                leaves.computeIfAbsent(leaf.checkpointId(), k -> new ArrayList<>()).add(leaf);
            }
        }

        @Override
        public boolean commit(AuditCheckpoint checkpoint) {
            Runnable hook = beforeCommit;
            if (hook != null) {
                beforeCommit = null;
                hook.run();
            }
            boolean stored;
            synchronized (this) {
                stored = checkpoints.putIfAbsent(checkpoint.number(), checkpoint) == null;
            }
            if (failAfterCommit) {
                failAfterCommit = false;
                throw new IllegalStateException("write concern timeout: the acknowledgement was lost");
            }
            return stored;
        }

        @Override
        public synchronized void deleteLeaves(String checkpointId) {
            if (checkpoints.values().stream().noneMatch(c -> c.id().equals(checkpointId))) {
                leaves.remove(checkpointId);
            }
        }

        @Override
        public synchronized List<AuditCheckpointLeaf> leaves(String checkpointId, long skip, int limit) {
            return leaves.getOrDefault(checkpointId, List.of()).stream().filter(leaf -> leaf.index() >= skip)
                    .sorted(Comparator.comparingLong(AuditCheckpointLeaf::index)).limit(limit).toList();
        }

        @Override
        public synchronized Map<String, Set<Long>> coveringCheckpoints(Collection<String> entryIds) {
            Map<String, Set<Long>> covering = new LinkedHashMap<>();
            for (AuditCheckpoint checkpoint : checkpoints.tailMap(0L, true).values()) {
                for (AuditCheckpointLeaf leaf : leaves.getOrDefault(checkpoint.id(), List.of())) {
                    if (leaf.index() >= 0 && leaf.index() < checkpoint.leafCount() && entryIds.contains(leaf.entryId())) {
                        covering.computeIfAbsent(leaf.entryId(), k -> new HashSet<>()).add(checkpoint.number());
                    }
                }
            }
            return covering;
        }

        @Override
        public synchronized long strayLeafCount(String checkpointId, long leafCount) {
            return leaves.getOrDefault(checkpointId, List.of()).stream().filter(leaf -> leaf.index() < 0 || leaf.index() >= leafCount).count();
        }

        @Override
        public synchronized long countOutsideChain() {
            return checkpoints.headMap(0L).size();
        }

        @Override
        public synchronized Optional<AuditCheckpoint> anySignedWithKeyVersion(int keyVersion) {
            return checkpoints.tailMap(0L, true).descendingMap().values().stream().filter(c -> c.keyVersion() == keyVersion).findFirst();
        }

        @Override
        public synchronized List<Integer> signingKeyVersions() {
            return checkpoints.tailMap(0L, true).values().stream().map(AuditCheckpoint::keyVersion).distinct().sorted().toList();
        }
    }
}
