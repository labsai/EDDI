/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets tests outside this package build a real {@link AuditLedgerService} over
 * a store of their own: the factory it wraps is package-private.
 */
public final class AuditLedgerTestFactory {

    /**
     * Ledgers {@link #signing} started and {@link #shutdownAll} has not stopped
     * yet.
     */
    private static final List<AuditLedgerService> STARTED = new ArrayList<>();

    private AuditLedgerTestFactory() {
    }

    /**
     * A started ledger that signs with a key derived from {@code masterKey} and
     * holds entries until {@link AuditLedgerService#flush()} is called.
     */
    public static AuditLedgerService signing(IAuditStore store, String masterKey) {
        AuditLedgerService ledger = AuditLedgerService.createForTesting(store, true, 3600, masterKey, new SimpleMeterRegistry());
        ledger.init();
        synchronized (STARTED) {
            STARTED.add(ledger);
        }
        return ledger;
    }

    /** Writes everything queued to the store. */
    public static void flush(AuditLedgerService ledger) {
        ledger.flush();
    }

    /**
     * Stops the ledger's writer thread, which {@link #signing} started. Call it
     * when the test is done with the ledger.
     */
    public static void shutdown(AuditLedgerService ledger) {
        if (ledger != null) {
            synchronized (STARTED) {
                STARTED.remove(ledger);
            }
            ledger.shutdown();
        }
    }

    /**
     * Stops every ledger {@link #signing} started, for tests that do not keep a
     * reference.
     */
    public static void shutdownAll() {
        List<AuditLedgerService> started;
        synchronized (STARTED) {
            started = new ArrayList<>(STARTED);
            STARTED.clear();
        }
        started.forEach(AuditLedgerService::shutdown);
    }
}
