/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.groups.evidence;

import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Evidence sheets in the erasure guarantee (see {@link AsyncErasureWriter}). A
 * sheet is created by a discussion's tool, which can still be running when the
 * erasure of its user sweeps the sheets. So a create is refused once the user
 * is tombstoned, the erasure waits for creates already under way, and a sheet
 * stored across the tombstone removes itself.
 * <p>
 * Only creation matters: every later write replaces an existing sheet and
 * cannot bring a deleted one back.
 */
@ApplicationScoped
public class EvidenceSheetErasureWriter implements AsyncErasureWriter {

    /** Recorded in pending removals: never rename. */
    static final String NAME = "evidenceSheets";

    private final IEvidenceSheetStore store;
    private final Instance<ErasureGuard> erasureGuard;
    /** Creates share it; the drain barrier takes it alone. */
    private final ReentrantReadWriteLock inFlight = new ReentrantReadWriteLock(true);

    @Inject
    public EvidenceSheetErasureWriter(IEvidenceSheetStore store, Instance<ErasureGuard> erasureGuard) {
        this.store = store;
        this.erasureGuard = erasureGuard;
    }

    /**
     * Stores a new sheet unless the erasure of its {@code createdBy} user forbids
     * it.
     *
     * @param capturedAt
     *            when the work that creates the sheet began
     * @return {@code false} when the sheet must be treated as not stored
     */
    boolean create(EvidenceSheet sheet, Instant capturedAt) throws IResourceStore.ResourceStoreException {
        if (!erasureGuard.isResolvable()) {
            store.create(sheet);
            return true;
        }
        ErasureGuard guard = erasureGuard.get();
        inFlight.readLock().lock();
        try {
            ErasureGuard.Admission admission = guard.beforeWrite(sheet.getCreatedBy(), null, capturedAt);
            if (!admission.allowed()) {
                return false;
            }
            String id = store.create(sheet);
            return !guard.afterWrite(NAME, id, admission, () -> store.delete(id));
        } finally {
            inFlight.readLock().unlock();
        }
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean awaitDrained(Duration timeout) throws InterruptedException {
        if (!inFlight.writeLock().tryLock(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
            return false;
        }
        inFlight.writeLock().unlock();
        return true;
    }

    @Override
    public void removeRow(String rowId) throws IResourceStore.ResourceStoreException {
        store.delete(rowId);
    }

    /** Sheets belong to a group and a user, never to one conversation. */
    @Override
    public long eraseConversation(String conversationId) {
        return 0L;
    }

    @Override
    public long countForConversation(String conversationId) {
        return 0L;
    }
}
