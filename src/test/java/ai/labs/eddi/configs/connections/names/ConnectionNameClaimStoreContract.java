/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.NameClaim;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Withdrawal;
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
 * integration test (and against the in-memory model by a unit test): a reliance
 * and a withdrawal on one claim exclude each other, a reliance taken back by a
 * failed import no longer keeps the connection, the last one taken back after
 * its creator gave the connection up withdraws it, and a takeover leaves no
 * mark behind.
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
    @DisplayName("a reliance on the held connection is marked, and the connection can then not be withdrawn: its creator gives it up instead")
    default void relianceBlocksWithdrawal() {
        String tenant = tenant();
        held(tenant, "c1");

        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"));

        assertTrue(store().find(tenant, "jira").orElseThrow().reliedOn());
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"), "marking twice is harmless");
        assertEquals(1, store().find(tenant, "jira").orElseThrow().reliants().size(), "and adds nothing");
        assertEquals(Withdrawal.LEFT_TO_RELIERS, store().withdraw(tenant, "jira", "c1"));
        NameClaim claim = store().find(tenant, "jira").orElseThrow();
        assertTrue(claim.abandoned());
        assertFalse(claim.withdrawing());
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-b"), "an abandoned connection can still be relied on");
    }

    @Test
    @DisplayName("a withdrawn connection cannot be relied on, and is not marked by the attempt")
    default void withdrawalBlocksReliance() {
        String tenant = tenant();
        held(tenant, "c1");

        assertEquals(Withdrawal.WITHDRAWN, store().withdraw(tenant, "jira", "c1"));

        assertEquals(Reliance.WITHDRAWING, store().markReliedOn(tenant, "jira", "c1", "import-a"));
        NameClaim claim = store().find(tenant, "jira").orElseThrow();
        assertTrue(claim.withdrawing());
        assertFalse(claim.reliedOn());
        assertEquals(Withdrawal.REFUSED, store().withdraw(tenant, "jira", "c1"), "a second withdrawal does not win again");
    }

    @Test
    @DisplayName("a cancelled withdrawal leaves the connection held normally, so it can be relied on again")
    default void cancelledWithdrawalAllowsReliance() {
        String tenant = tenant();
        held(tenant, "c1");
        assertEquals(Withdrawal.WITHDRAWN, store().withdraw(tenant, "jira", "c1"));

        assertTrue(store().cancelWithdrawal(tenant, "jira", "c1"));

        assertFalse(store().cancelWithdrawal(tenant, "jira", "c1"));
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"));
    }

    @Test
    @DisplayName("no claim, and a claim on another connection, are reported and mark nothing")
    default void noClaimAndOtherHolder() {
        String tenant = tenant();
        assertEquals(Reliance.NO_CLAIM, store().markReliedOn(tenant, "jira", "c1", "import-a"));
        assertEquals(Withdrawal.REFUSED, store().withdraw(tenant, "jira", "c1"));

        held(tenant, "c2");
        assertEquals(Reliance.OTHER_HOLDER, store().markReliedOn(tenant, "jira", "c1", "import-a"));
        assertFalse(store().find(tenant, "jira").orElseThrow().reliedOn());
        assertEquals(Withdrawal.REFUSED, store().withdraw(tenant, "jira", "c1"));
        assertFalse(store().find(tenant, "jira").orElseThrow().abandoned());
    }

    @Test
    @DisplayName("a claim with no connection recorded yet is another holder: a create in flight is not relied on")
    default void unrecordedClaimIsAnotherHolder() {
        String tenant = tenant();
        assertTrue(store().claim(tenant, "jira", "token-1"));

        assertEquals(Reliance.OTHER_HOLDER, store().markReliedOn(tenant, "jira", "c1", "import-a"));
    }

    @Test
    @DisplayName("a takeover leaves no mark to the next holder")
    default void takeOverClearsTheMarks() {
        String tenant = tenant();
        NameClaim first = held(tenant, "c1");
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"));
        assertTrue(store().confirmReliance(tenant, "jira", "c1", "import-a"));
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-b"));
        assertEquals(Withdrawal.LEFT_TO_RELIERS, store().withdraw(tenant, "jira", "c1"));
        first = store().find(tenant, "jira").orElseThrow();

        assertTrue(store().takeOver(first, "token-c2", Duration.ofMinutes(2)));
        assertTrue(store().recordConnection(tenant, "jira", "token-c2", "c2"));

        NameClaim next = store().find(tenant, "jira").orElseThrow();
        assertFalse(next.reliedOn());
        assertFalse(next.withdrawing());
        assertFalse(next.abandoned());
        assertTrue(next.reliants().isEmpty());
        assertEquals(Withdrawal.WITHDRAWN, store().withdraw(tenant, "jira", "c2"));
    }

    @Test
    @DisplayName("releaseConnection after a withdrawal frees the name")
    default void releaseAfterWithdrawal() {
        String tenant = tenant();
        held(tenant, "c1");
        assertEquals(Withdrawal.WITHDRAWN, store().withdraw(tenant, "jira", "c1"));

        assertTrue(store().releaseConnection(tenant, "jira", "c1"));

        assertTrue(store().find(tenant, "jira").isEmpty());
        assertEquals(Reliance.NO_CLAIM, store().markReliedOn(tenant, "jira", "c1", "import-a"));
    }

    @Test
    @DisplayName("a reliance taken back by a failed import no longer keeps the connection: its creator can withdraw it")
    default void releasedRelianceAllowsWithdrawal() {
        String tenant = tenant();
        held(tenant, "c1");
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"));

        assertFalse(store().releaseReliance(tenant, "jira", "c1", "import-a"), "the creator has not given it up: nothing to hand off");

        assertFalse(store().find(tenant, "jira").orElseThrow().reliedOn());
        assertEquals(Withdrawal.WITHDRAWN, store().withdraw(tenant, "jira", "c1"));
        assertFalse(store().releaseReliance(tenant, "jira", "c1", "import-a"), "taking it back twice is harmless");
    }

    @Test
    @DisplayName("a reliance taken back leaves another import's: the connection is still relied on")
    default void releaseKeepsOtherReliances() {
        String tenant = tenant();
        held(tenant, "c1");
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"));
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-b"));
        assertEquals(Withdrawal.LEFT_TO_RELIERS, store().withdraw(tenant, "jira", "c1"));

        assertFalse(store().releaseReliance(tenant, "jira", "c1", "import-a"), "import-b still relies on it");

        NameClaim claim = store().find(tenant, "jira").orElseThrow();
        assertTrue(claim.reliedOn());
        assertFalse(claim.withdrawing());
        assertTrue(store().releaseReliance(tenant, "jira", "c1", "import-b"), "the last reliance taken back withdraws it");
        assertTrue(store().find(tenant, "jira").orElseThrow().withdrawing());
        assertEquals(Reliance.WITHDRAWING, store().markReliedOn(tenant, "jira", "c1", "import-c"));
        assertFalse(store().releaseReliance(tenant, "jira", "c1", "import-b"), "already being withdrawn: no second hand-off");
    }

    @Test
    @DisplayName("a confirmed reliance is permanent: taking back the others never hands the connection off, and it cannot be withdrawn")
    default void confirmedRelianceIsPermanent() {
        String tenant = tenant();
        held(tenant, "c1");
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-a"));
        assertEquals(Reliance.MARKED, store().markReliedOn(tenant, "jira", "c1", "import-b"));

        assertTrue(store().confirmReliance(tenant, "jira", "c1", "import-a"));
        assertEquals(Withdrawal.LEFT_TO_RELIERS, store().withdraw(tenant, "jira", "c1"));
        assertFalse(store().releaseReliance(tenant, "jira", "c1", "import-b"));

        NameClaim claim = store().find(tenant, "jira").orElseThrow();
        assertTrue(claim.permanentlyReliedOn());
        assertTrue(claim.reliants().isEmpty(), "the confirmed entry is moved, the released one removed");
        assertFalse(claim.withdrawing());
        assertEquals(Withdrawal.LEFT_TO_RELIERS, store().withdraw(tenant, "jira", "c1"));
    }

    @Test
    @DisplayName("a confirmation on a claim that holds another connection marks nothing")
    default void confirmOnAnotherHolderMarksNothing() {
        String tenant = tenant();
        held(tenant, "c2");

        assertFalse(store().confirmReliance(tenant, "jira", "c1", "import-a"));

        assertFalse(store().find(tenant, "jira").orElseThrow().reliedOn());
        assertFalse(store().confirmReliance(tenant, "nobody", "c1", "import-a"), "no claim");
        assertFalse(store().releaseReliance(tenant, "nobody", "c1", "import-a"), "no claim");
    }
}
