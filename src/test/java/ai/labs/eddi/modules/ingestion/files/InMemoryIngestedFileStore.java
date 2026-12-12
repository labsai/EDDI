/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.files;

import ai.labs.eddi.modules.ingestion.ContentHashes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.function.Supplier;

/**
 * An {@link IIngestedFileStore} that keeps everything in a map.
 *
 * <p>
 * Held to the same contract as the MongoDB and PostgreSQL stores by
 * {@code IngestedFileStoreContract}, so a test using this double is testing the
 * behaviour the real stores are required to have — not a convenient
 * approximation of it.
 */
public class InMemoryIngestedFileStore implements IIngestedFileStore {

    private final Map<String, Map<String, Entry>> bySourceKey = new ConcurrentHashMap<>();

    private final Map<String, ReentrantLock> admissions = new ConcurrentHashMap<>();

    private record Entry(StoredFile metadata, byte[] content) {
    }

    @Override
    public <T> T withUploadAdmission(String sourceKey, Supplier<T> action) {
        ReentrantLock lock = admissions.computeIfAbsent(sourceKey, key -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public synchronized StoredFile store(String sourceKey, String fileName, String mimeType, byte[] content) {
        String fileId = IngestedFileIds.forFileName(fileName);
        StoredFile metadata = new StoredFile(fileId, sourceKey, fileName, mimeType, content.length,
                ContentHashes.sha256Bytes(content), Instant.now(), UUID.randomUUID().toString());
        // LinkedHashMap so listing order is upload order, as the real stores sort it.
        bySourceKey.computeIfAbsent(sourceKey, key -> new LinkedHashMap<>())
                .put(fileId, new Entry(metadata, content.clone()));
        return metadata;
    }

    @Override
    public synchronized List<StoredFile> list(String sourceKey) {
        synchronized (this) {
            return new ArrayList<>(files(sourceKey).values().stream().map(Entry::metadata).toList());
        }
    }

    @Override
    public synchronized Optional<StoredFile> find(String sourceKey, String fileId) {
        return Optional.ofNullable(files(sourceKey).get(fileId)).map(Entry::metadata);
    }

    @Override
    public synchronized Optional<byte[]> load(String sourceKey, String fileId) {
        return Optional.ofNullable(files(sourceKey).get(fileId)).map(entry -> entry.content().clone());
    }

    @Override
    public synchronized boolean delete(String sourceKey, String fileId) {
        return files(sourceKey).remove(fileId) != null;
    }

    /**
     * The compare and the remove under one lock, as the real stores do in one step.
     */
    @Override
    public synchronized boolean deleteVersion(String sourceKey, StoredFile listed) {
        if (listed == null || listed.version() == null) {
            return false;
        }
        Map<String, Entry> files = files(sourceKey);
        Entry current = files.get(listed.fileId());
        if (current == null || !listed.version().equals(current.metadata().version())) {
            return false;
        }
        files.remove(listed.fileId());
        return true;
    }

    /**
     * Whether a claim is held, as the real stores ask their database: {@code null}
     * (the default) means every claim is held. A test wires it to the state store
     * (or a flag) to lose a claim.
     */
    private volatile BiPredicate<String, String> claimHeld;

    public void useClaimCheck(BiPredicate<String, String> claimHeld) {
        this.claimHeld = claimHeld;
    }

    /** The claim check and the delete under one lock, as the real stores do. */
    @Override
    public synchronized boolean deleteVersionUnderClaim(String sourceKey, StoredFile listed, String claimId) {
        BiPredicate<String, String> check = claimHeld;
        if (check != null && !check.test(sourceKey, claimId)) {
            throw new ClaimNotHeldException(sourceKey, claimId);
        }
        return deleteVersion(sourceKey, listed);
    }

    @Override
    public synchronized long deleteAll(String sourceKey) {
        Map<String, Entry> files = bySourceKey.remove(sourceKey);
        return files == null ? 0 : files.size();
    }

    @Override
    public synchronized Usage usage(String sourceKey) {
        Map<String, Entry> files = files(sourceKey);
        long bytes = files.values().stream().mapToLong(entry -> entry.metadata().sizeBytes()).sum();
        return new Usage(files.size(), bytes);
    }

    private Map<String, Entry> files(String sourceKey) {
        return bySourceKey.computeIfAbsent(sourceKey, key -> new LinkedHashMap<>());
    }
}
