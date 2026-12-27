/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import ai.labs.eddi.engine.gdpr.erasure.DrainBarrier;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.time.Instant;

/**
 * Writes a long-term memory an earlier turn still owes ({@code Conversation}),
 * as a guarded write of the erasure guarantee ({@link AsyncErasureWriter}): the
 * memory was said before now, and an erasure of its user may have run since, or
 * run while it is written. The guard keeps its records in whichever database
 * the deployment uses, so the rule is the same on both.
 * <p>
 * Only filling an empty slot needs it. A write over an existing entry is
 * conditional on that entry, which an erasure deletes.
 */
@ApplicationScoped
public class OwedMemoryWriter implements AsyncErasureWriter {

    /** Recorded in pending removals: never rename. */
    public static final String NAME = "owedUserMemories";

    /** What became of an owed write. */
    public enum Outcome {
        WRITTEN,
        /** The slot no longer holds what the caller read; nothing was written. */
        SLOT_CHANGED,
        /** The user was erased after the memory was said; nothing was written. */
        ERASED
    }

    private final IUserMemoryStore store;
    private final ErasureGuard guard;
    private final DrainBarrier barrier = new DrainBarrier();

    @Inject
    public OwedMemoryWriter(IUserMemoryStore store, ErasureGuard guard) {
        this.store = store;
        this.guard = guard;
    }

    /**
     * {@link IUserMemoryStore#upsertIfUnchanged}, refused for an erased user.
     *
     * @param expected
     *            the entry read at {@code entry}'s slot, {@code null} for none
     * @param changedAt
     *            when the conversation changed the memory; {@code null}, not
     *            recorded, counts as before any erasure
     * @throws ResourceStoreException
     *             when the store failed or the erasure records could not be read:
     *             nothing is stored and the write stays owed
     */
    public Outcome write(UserMemoryEntry entry, UserMemoryEntry expected, Instant changedAt) throws ResourceStoreException {
        IUserMemoryStore.checkConditionalUpsert(entry, expected);
        if (expected != null) {
            return store.upsertIfUnchanged(entry, expected) ? Outcome.WRITTEN : Outcome.SLOT_CHANGED;
        }
        var result = new Outcome[1];
        var failure = new ResourceStoreException[1];
        // On this thread, but known to the barrier an erasure waits at: a write whose
        // check passed before the erasure began has ended before its deletes start.
        barrier.execute(Runnable::run, () -> {
            try {
                result[0] = insert(entry, changedAt);
            } catch (ResourceStoreException e) {
                failure[0] = e;
            }
        });
        if (failure[0] != null) {
            throw failure[0];
        }
        return result[0];
    }

    private Outcome insert(UserMemoryEntry entry, Instant changedAt) throws ResourceStoreException {
        // No conversation: a memory outlives the one it was said in.
        ErasureGuard.Admission admission = guard.beforeWrite(entry.userId(), null, changedAt);
        if (admission.checkFailed()) {
            throw new ResourceStoreException("The erasure records could not be read; the owed memory was not written");
        }
        if (!admission.allowed()) {
            return Outcome.ERASED;
        }
        String id = store.insertIfAbsent(entry);
        if (id == null) {
            return Outcome.SLOT_CHANGED;
        }
        if (guard.afterWrite(NAME, id, admission, () -> store.deleteEntry(id))) {
            // Erased meanwhile, or that could not be read. Still owed: the next attempt
            // is refused above in the first case and written in the second.
            throw new ResourceStoreException("The owed memory was withdrawn again: its user may have been erased while it was written");
        }
        return Outcome.WRITTEN;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean awaitDrained(Duration timeout) throws InterruptedException {
        return barrier.awaitDrained(timeout);
    }

    @Override
    public void removeRow(String rowId) throws ResourceStoreException {
        store.deleteEntry(rowId);
    }

    /** A user's memories are not part of a conversation's delete. */
    @Override
    public long eraseConversation(String conversationId) {
        return 0;
    }

    @Override
    public long countForConversation(String conversationId) {
        return 0;
    }
}
