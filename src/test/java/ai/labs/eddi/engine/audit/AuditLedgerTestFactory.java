/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Lets tests outside this package build a real {@link AuditLedgerService} over
 * a store of their own: the factory it wraps is package-private.
 */
public final class AuditLedgerTestFactory {

    private AuditLedgerTestFactory() {
    }

    /**
     * A started ledger that signs with a key derived from {@code masterKey} and
     * holds entries until {@link AuditLedgerService#flush()} is called.
     */
    public static AuditLedgerService signing(IAuditStore store, String masterKey) {
        AuditLedgerService ledger = AuditLedgerService.createForTesting(store, true, 3600, masterKey, new SimpleMeterRegistry());
        ledger.init();
        return ledger;
    }

    /** Writes everything queued to the store. */
    public static void flush(AuditLedgerService ledger) {
        ledger.flush();
    }
}
