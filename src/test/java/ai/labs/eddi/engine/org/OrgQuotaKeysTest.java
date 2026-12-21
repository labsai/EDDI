/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrgQuotaKeysTest {

    static final OrgId ACME = OrgId.of("acme");

    @AfterEach
    void reset() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
    }

    @Test
    void singleModeKeepsTheConfiguredTenantKeyByteForByte() {
        AtomicReference<String> key = new AtomicReference<>();

        List<String> fallbacks = OrgTestRequests.fallbacksDuring(() -> OrgContext.runAs(OrgId.DEFAULT,
                () -> key.set(OrgQuotaKeys.current("Tenant-X "))));

        assertEquals("Tenant-X ", key.get(), "existing counters and budgets stay on their key");
        assertTrue(fallbacks.isEmpty(), "a bound caller is no fallback: " + fallbacks);
    }

    @Test
    void anUnboundSingleModeCallerGetsTheKeyAndIsNamedAsAFallback() {
        AtomicReference<String> key = new AtomicReference<>();

        List<String> fallbacks = OrgTestRequests.fallbacksDuring(() -> key.set(OrgQuotaKeys.current("default")));

        assertEquals("default", key.get());
        assertEquals(1, fallbacks.size());
        assertTrue(fallbacks.get(0).contains("OrgQuotaKeysTest"), "the caller is named, not the helper: " + fallbacks);
    }

    @Test
    void multiModeKeysByTheOrgAndFailsClosedUnbound() throws Exception {
        OrgContext.configure(OrgMode.MULTI, null);

        assertEquals("acme", OrgContext.callAs(ACME, () -> OrgQuotaKeys.current("default")));
        assertEquals("acme", OrgContext.callAs(ACME, () -> new OrgQuotaKeys("default").current()));
        assertThrows(OrgContextMissingException.class, () -> OrgQuotaKeys.current("default"));
    }
}
