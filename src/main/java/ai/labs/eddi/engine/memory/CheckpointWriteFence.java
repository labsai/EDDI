/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import org.jboss.logging.Logger;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps a checkpoint of a conversation under permanent deletion from being
 * written after the deletion has removed the conversation's checkpoints.
 * <p>
 * The turn thread writes a checkpoint before each tool call, and neither
 * checkpoint store refuses an insert for a deleted conversation. Without a
 * fence an insert that had started before the purge's last delete could commit
 * after it and keep the conversation's properties behind. A write runs under
 * the conversation's read lock and is refused once the conversation is sealed;
 * {@link #sealAndDrain} takes the write lock, which waits for the writes in
 * flight, and then seals. A sealed id stays sealed: a deleted conversation
 * takes no turn, so nothing legitimate writes for it again.
 * <p>
 * Scope: this node. On another node a turn is stopped by the cancel signal its
 * end raises; a write that node still has in flight is not waited for.
 */
public final class CheckpointWriteFence {

    private static final Logger LOGGER = Logger.getLogger(CheckpointWriteFence.class);

    /** How long a purge waits for the writes in flight. */
    static final long DRAIN_SECONDS = 10;
    /** Striped, so no lock is kept per conversation. */
    private static final ReentrantReadWriteLock[] LOCKS = new ReentrantReadWriteLock[64];
    /** Sealed conversations, with the time they were sealed at (epoch ms). */
    private static final ConcurrentHashMap<String, Long> SEALED = new ConcurrentHashMap<>();
    private static final long SEAL_RETENTION_MS = TimeUnit.HOURS.toMillis(6);
    private static final int PRUNE_ABOVE = 10_000;

    static {
        for (int i = 0; i < LOCKS.length; i++) {
            LOCKS[i] = new ReentrantReadWriteLock();
        }
    }

    private CheckpointWriteFence() {
    }

    private static ReentrantReadWriteLock lockOf(String conversationId) {
        return LOCKS[Math.floorMod(conversationId.hashCode(), LOCKS.length)];
    }

    /**
     * Runs {@code write} unless the conversation is sealed.
     *
     * @return {@code false} when the conversation is sealed and nothing was written
     */
    public static boolean write(String conversationId, Runnable write) {
        if (conversationId == null) {
            write.run();
            return true;
        }
        var lock = lockOf(conversationId).readLock();
        lock.lock();
        try {
            if (SEALED.containsKey(conversationId)) {
                return false;
            }
            write.run();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Seals the conversation, after the writes in flight have finished (waits at
     * most {@link #DRAIN_SECONDS}; a purge that cannot wait longer goes on, as its
     * last delete is best effort).
     */
    public static void sealAndDrain(String conversationId) {
        if (conversationId == null) {
            return;
        }
        // Sealed first: a write that starts now is refused, and only the ones already
        // in
        // flight are waited for.
        SEALED.put(conversationId, System.currentTimeMillis());
        prune();
        var lock = lockOf(conversationId).writeLock();
        try {
            if (lock.tryLock(DRAIN_SECONDS, TimeUnit.SECONDS)) {
                lock.unlock();
            } else {
                LOGGER.warnf("A checkpoint write of conversation %s was still running after %ds; deleting its checkpoints regardless",
                        sanitize(conversationId), DRAIN_SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Whether {@link #sealAndDrain} was called for the conversation. */
    static boolean isSealed(String conversationId) {
        return conversationId != null && SEALED.containsKey(conversationId);
    }

    private static void prune() {
        if (SEALED.size() > PRUNE_ABOVE) {
            long cutoff = System.currentTimeMillis() - SEAL_RETENTION_MS;
            SEALED.values().removeIf(sealedAt -> sealedAt < cutoff);
        }
    }
}
