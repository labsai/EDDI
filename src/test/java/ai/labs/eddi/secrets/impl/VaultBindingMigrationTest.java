/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.impl.VaultSecretProvider.BindingMigration;
import ai.labs.eddi.secrets.impl.VaultSecretProvider.LastPass;
import ai.labs.eddi.secrets.model.SecretReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the startup pass tells the operator: nothing when there is nothing to
 * say, and for a secret that needs a decision its name and the call that
 * settles it.
 */
class VaultBindingMigrationTest {

    private static final Instant LATER = Instant.parse("2026-12-26T08:00:00Z");

    @Test
    @DisplayName("a deployment with nothing to migrate and nothing pending logs nothing")
    void quietWhenThereIsNothingToSay() {
        assertEquals(List.of(), VaultBindingMigration.report(new BindingMigration(0, List.of(), null, 0, 0, null), true));
    }

    @Test
    @DisplayName("the first start after the upgrade says what was tagged and until when untagged rows are accepted")
    void firstStartSaysWhatItDid() {
        List<String> lines = VaultBindingMigration.report(new BindingMigration(12, List.of(), LATER, 3, 0, LATER), false);

        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("12 secret(s)") && lines.get(0).contains(LATER.toString()), lines.get(0));
        assertTrue(lines.get(1).contains("Re-sealed 3"), lines.get(1));
        assertTrue(lines.get(2).contains("eddi.vault.accept-unbound-legacy-data=false"), lines.get(2));
        assertTrue(lines.stream().noneMatch(line -> line.startsWith("[SECURITY]")));
    }

    @Test
    @DisplayName("secrets that are not handed out are named, with the calls that settle them, as one security line")
    void refusedSecretsAreNamed() {
        List<String> lines = VaultBindingMigration
                .report(new BindingMigration(0, List.of(new SecretReference("default", "openai"), new SecretReference("acme", "crm")), null, 0, 0,
                        null), true);

        assertEquals(1, lines.size());
        String line = lines.getFirst();
        assertTrue(line.startsWith("[SECURITY] 2 secret(s)"), line);
        assertTrue(line.contains("default/openai") && line.contains("acme/crm"), line);
        assertTrue(line.contains("/grant/accept") && line.contains("/admin/accept-stored-grants"), line);
    }

    @Test
    @DisplayName("a long list is cut, and a name cannot break the line")
    void longListsAreCutAndNamesAreSanitised() {
        List<SecretReference> many = IntStream.range(0, 60).mapToObj(i -> new SecretReference("default", "key-" + i)).toList();
        String cut = VaultBindingMigration.report(new BindingMigration(0, many, null, 0, 0, null), true).getFirst();
        assertTrue(cut.contains("and 10 more"), cut);
        assertFalse(cut.contains("key-59"), cut);

        String forged = VaultBindingMigration
                .report(new BindingMigration(0, List.of(new SecretReference("default", "a\n[SECURITY] forged")), null, 0, 0, null), true).getFirst();
        assertFalse(forged.contains("\n"), forged);
    }

    @Test
    @DisplayName("values left unbound are reported with what to do, which differs once they are no longer opened")
    void leftoversSayWhatToDo() {
        String stillOpening = VaultBindingMigration.report(new BindingMigration(0, List.of(), null, 0, 2, null), false).getFirst();
        assertTrue(stillOpening.contains("could not be confirmed as bound") && stillOpening.contains("next start looks again"), stillOpening);
        // No promise that every such row can be read, or that a rotation repairs it.
        assertFalse(stillOpening.contains("keep opening") || stillOpening.contains("rotate-dek"), stillOpening);

        String refused = VaultBindingMigration.report(new BindingMigration(0, List.of(), null, 0, 2, null), true).getFirst();
        assertTrue(refused.contains("eddi.vault.accept-unbound-legacy-data=true"), refused);
    }

    // ─── When the pass runs again ───

    private static BindingMigration owedAt(Instant due) {
        return new BindingMigration(0, List.of(), due, 0, 0, null, due);
    }

    private static final BindingMigration SETTLED = new BindingMigration(0, List.of(), null, 0, 0, null);

    /** A runner over a mocked vault whose waits are recorded, not slept. */
    private static VaultBindingMigration runner(VaultSecretProvider vault, List<Duration> waits) {
        VaultBindingMigration migration = new VaultBindingMigration(vault);
        migration.sleeper = waits::add;
        migration.launcher = Runnable::run;
        return migration;
    }

    @Test
    @DisplayName("a pass that reports a last pass owed is followed by one at the end of the period, and then it is over")
    void theLastPassRunsWhenThePeriodEnds() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        Instant start = LATER.minus(Duration.ofHours(24));
        when(vault.bindingClock()).thenReturn(start);
        when(vault.claimLastPass()).thenReturn(true);
        when(vault.migrateBindings()).thenReturn(owedAt(LATER), SETTLED);
        List<Duration> waits = new ArrayList<>();

        runner(vault, waits).runUntilSettled();

        assertEquals(List.of(Duration.ofHours(24)), waits);
        verify(vault, times(2)).migrateBindings();
    }

    @Test
    @DisplayName("while grant lists are owed an unfinished last pass goes on hourly after the listed waits, until nothing is owed")
    void forGrantListsTheLastPassIsRepeatedUntilItIsOver() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.claimLastPass()).thenReturn(true);
        BindingMigration owed = owedAt(LATER);
        when(vault.migrateBindings()).thenReturn(owed, owed, owed, owed, owed, owed, owed, owed, SETTLED);
        List<Duration> waits = new ArrayList<>();

        runner(vault, waits).runUntilSettled();

        List<Duration> expected = new ArrayList<>(VaultBindingMigration.RETRY_AFTER);
        expected.addAll(List.of(Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(1)));
        assertEquals(expected, waits);
        verify(vault, times(9)).migrateBindings();
    }

    @Test
    @DisplayName("when only sealed values are owed, a pass that does not finish, or fails, is repeated further apart and then left alone")
    void anUnfinishedLastPassIsRepeatedAndThenLeft() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.claimLastPass()).thenReturn(true);
        BindingMigration valuesOwed = new BindingMigration(0, List.of(), null, 0, 1, null, LATER);
        when(vault.migrateBindings()).thenReturn(valuesOwed).thenThrow(new IllegalStateException("store unreachable"))
                .thenReturn(valuesOwed);
        List<Duration> waits = new ArrayList<>();
        VaultBindingMigration migration = runner(vault, waits);

        migration.runUntilSettled();

        assertEquals(VaultBindingMigration.RETRY_AFTER, waits);
        verify(vault, times(1 + VaultBindingMigration.RETRY_AFTER.size())).migrateBindings();
        // A read that asks for the pass right after that does not start it again.
        migration.requestLastPass();
        verify(vault, times(1 + VaultBindingMigration.RETRY_AFTER.size())).migrateBindings();
    }

    @Test
    @DisplayName("when every pass fails, the worker does not take the missing answer for 'nothing owed': it goes on hourly until the records say so")
    void aMissingAnswerIsNotNothingOwed() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.claimLastPass()).thenReturn(true);
        // The store is unreachable: no pass finishes, and the records cannot be read.
        when(vault.migrateBindings()).thenThrow(new IllegalStateException("store unreachable"));
        LastPass unknown = LastPass.UNKNOWN;
        // Seven times unknown, then the store is back and the records say the pass
        // has been done (by another node, or the clock ran out).
        when(vault.grantListsLastPass()).thenReturn(unknown, unknown, unknown, unknown, unknown, unknown, unknown, LastPass.NOT_OWED);
        List<Duration> waits = new ArrayList<>();
        VaultBindingMigration migration = runner(vault, waits);

        migration.runUntilSettled();

        List<Duration> expected = new ArrayList<>(VaultBindingMigration.RETRY_AFTER);
        expected.addAll(List.of(Duration.ofHours(1), Duration.ofHours(1)));
        assertEquals(expected, waits, "the listed waits, then the longest one, and never a wait of nothing");
        verify(vault, times(8)).migrateBindings();
    }

    @Test
    @DisplayName("a pass that finished but could not tell whether grant lists are owed is repeated, too")
    void anUnknownAnswerFromAFinishedPassIsRepeated() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.claimLastPass()).thenReturn(true);
        BindingMigration unknown = new BindingMigration(0, List.of(), null, 0, 0, null, LATER, LastPass.UNKNOWN);
        when(vault.migrateBindings()).thenReturn(unknown, unknown, unknown, unknown, unknown, unknown, unknown, SETTLED);
        List<Duration> waits = new ArrayList<>();

        runner(vault, waits).runUntilSettled();

        assertEquals(7, waits.size());
        assertEquals(Duration.ofHours(1), waits.getLast());
        verify(vault, times(8)).migrateBindings();
    }

    @Test
    @DisplayName("while another node holds the pass this one stands back, then looks whether anything is left")
    void standsBackForAnotherNode() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.claimLastPass()).thenReturn(false);
        when(vault.lastPass()).thenReturn(LastPass.OWED);
        when(vault.migrateBindings()).thenReturn(owedAt(LATER), SETTLED);
        List<Duration> waits = new ArrayList<>();

        runner(vault, waits).runUntilSettled();

        assertEquals(List.of(VaultBindingMigration.RETRY_AFTER.getFirst(), VaultBindingMigration.CLAIMED_ELSEWHERE), waits);
        verify(vault, times(2)).migrateBindings();
    }

    @Test
    @DisplayName("when the other node finished the pass, this one does not walk the rows again")
    void doesNotRepeatWhatAnotherNodeFinished() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.claimLastPass()).thenReturn(false);
        when(vault.lastPass()).thenReturn(LastPass.NOT_OWED);
        when(vault.migrateBindings()).thenReturn(owedAt(LATER));

        runner(vault, new ArrayList<>()).runUntilSettled();

        verify(vault, times(1)).migrateBindings();
    }

    @Test
    @DisplayName("a read that met a row accepted only because the last pass is owed starts it, once")
    void aReadAsksForTheLastPass() throws Exception {
        VaultSecretProvider vault = mock(VaultSecretProvider.class);
        when(vault.bindingClock()).thenReturn(LATER.plusSeconds(5));
        when(vault.migrateBindings()).thenReturn(SETTLED);
        List<Runnable> started = new ArrayList<>();
        VaultBindingMigration migration = new VaultBindingMigration(vault);
        migration.launcher = started::add;

        migration.requestLastPass();
        migration.requestLastPass();

        assertEquals(1, started.size(), "a second request while one runs is ignored");
        started.getFirst().run();
        verify(vault, times(1)).migrateBindings();
        migration.requestLastPass();
        assertEquals(2, started.size(), "and after it ended a new one may start");
    }
}
