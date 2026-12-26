/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.impl.VaultSecretProvider.BindingMigration;
import ai.labs.eddi.secrets.model.SecretReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
