/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.NameClaim;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link IConnectionNameClaimStore} must do with the reliance and
 * withdrawal marks, run against a real database by each implementation's
 * integration test: a reliance and a withdrawal on one claim exclude each
 * other, and a takeover leaves neither behind.
 * <p>
 * Each test uses a tenant of its own, so the tests share the table without
 * cleaning it.
 */
interface ConnectionNameClaimStoreContract {

    IConnectionNameClaimStore store();

    private static String tenant() {
        return "contract-" + UUID.randomUUID();
    }

    private NameClaim held(String tenant, String connectionId) {
        assertTrue(store().claim(tenant, "jira", "token-" + connectionId));
        assertTrue(store().recordConnection(tenant, "jira", "token-" + connectionId, connectionId));
        return store().find(tenant, "jira").orElseThrow();
    }

    @Test
    @DisplayName("a reliance on the held connection is marked, and the connection can then not be withdrawn")
    default void relianceBlocksWithdrawal() {
        String tenant = tenant();
        held(tenant, "c1");

        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1"));

        assertTrue(store().find(tenant, "jira").orElseThrow().reliedOn());
        assertFalse(store().withdraw(tenant, "jira", "c1"));
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1"), "marking twice is harmless");
    }

    @Test
    @DisplayName("a withdrawn connection cannot be relied on, and is not marked by the attempt")
    default void withdrawalBlocksReliance() {
        String tenant = tenant();
        held(tenant, "c1");

        assertTrue(store().withdraw(tenant, "jira", "c1"));

        assertEquals(Reliance.WITHDRAWING, store().markReliedOn(tenant, "jira", "c1"));
        NameClaim claim = store().find(tenant, "jira").orElseThrow();
        assertTrue(claim.withdrawing());
        assertFalse(claim.reliedOn());
        assertFalse(store().withdraw(tenant, "jira", "c1"), "a second withdrawal does not win again");
    }

    @Test
    @DisplayName("a cancelled withdrawal leaves the connection held normally, so it can be relied on again")
    default void cancelledWithdrawalAllowsReliance() {
        String tenant = tenant();
        held(tenant, "c1");
        assertTrue(store().withdraw(tenant, "jira", "c1"));

        assertTrue(store().cancelWithdrawal(tenant, "jira", "c1"));

        assertFalse(store().cancelWithdrawal(tenant, "jira", "c1"));
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1"));
    }

    @Test
    @DisplayName("no claim, and a claim on another connection, are reported and mark nothing")
    default void noClaimAndOtherHolder() {
        String tenant = tenant();
        assertEquals(Reliance.NO_CLAIM, store().markReliedOn(tenant, "jira", "c1"));
        assertFalse(store().withdraw(tenant, "jira", "c1"));

        held(tenant, "c2");
        assertEquals(Reliance.OTHER_HOLDER, store().markReliedOn(tenant, "jira", "c1"));
        assertFalse(store().find(tenant, "jira").orElseThrow().reliedOn());
        assertFalse(store().withdraw(tenant, "jira", "c1"));
    }

    @Test
    @DisplayName("a claim with no connection recorded yet is another holder: a create in flight is not relied on")
    default void unrecordedClaimIsAnotherHolder() {
        String tenant = tenant();
        assertTrue(store().claim(tenant, "jira", "token-1"));

        assertEquals(Reliance.OTHER_HOLDER, store().markReliedOn(tenant, "jira", "c1"));
    }

    @Test
    @DisplayName("a takeover leaves neither mark to the next holder")
    default void takeOverClearsTheMarks() {
        String tenant = tenant();
        NameClaim first = held(tenant, "c1");
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1"));

        assertTrue(store().takeOver(first, "token-c2", Duration.ofMinutes(2)));
        assertTrue(store().recordConnection(tenant, "jira", "token-c2", "c2"));

        NameClaim next = store().find(tenant, "jira").orElseThrow();
        assertFalse(next.reliedOn());
        assertFalse(next.withdrawing());
        assertTrue(store().withdraw(tenant, "jira", "c2"));
    }

    @Test
    @DisplayName("releaseConnection after a withdrawal frees the name")
    default void releaseAfterWithdrawal() {
        String tenant = tenant();
        held(tenant, "c1");
        assertTrue(store().withdraw(tenant, "jira", "c1"));

        assertTrue(store().releaseConnection(tenant, "jira", "c1"));

        assertTrue(store().find(tenant, "jira").isEmpty());
        assertEquals(Reliance.NO_CLAIM, store().markReliedOn(tenant, "jira", "c1"));
    }
}
