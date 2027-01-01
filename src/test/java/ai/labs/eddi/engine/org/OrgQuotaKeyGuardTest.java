/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build guard (plan Phase 1 task 4): a usage or quota counter is keyed by the
 * bound org through {@link OrgQuotaKeys}, not by the configured default tenant.
 * <p>
 * {@code TenantQuotaService.getDefaultTenantId()} stays as the single-mode key
 * {@link OrgQuotaKeys#current(String)} takes. Anywhere else it means "the
 * default tenant" whatever org is bound, which in multi mode charges one org's
 * usage to another.
 * <p>
 * A ratchet. The {@link #NOT_YET_CONVERTED} classes still call it directly,
 * because their paths do not carry the org yet (group fan-out outside the
 * identity wrappers), or because the caller names a tenant itself (spend
 * control). A new direct use fails; a converted class must leave the list.
 */
class OrgQuotaKeyGuardTest {

    private static final Path MAIN = Path.of("src", "main", "java");
    /** A call, or a method reference that calls it later. */
    private static final Pattern DIRECT_USE = Pattern.compile("getDefaultTenantId\\(\\)|::getDefaultTenantId\\b");
    private static final Pattern KEYED_USE = Pattern.compile("OrgQuotaKeys\\.current\\(\\s*[\\w.]*getDefaultTenantId\\(\\)\\s*\\)");

    private static final Set<String> NOT_YET_CONVERTED = Set.of("SpendControlChangeService", "SystemSpendMeter", "TeamBudgetService");

    @Test
    void quotaKeysComeFromTheBoundOrg() throws IOException {
        Set<String> direct = new TreeSet<>();
        int keyed = 0;
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                String name = f.getFileName().toString().replace(".java", "");
                if (name.equals("TenantQuotaService") || f.toString().replace('\\', '/').contains("/engine/org/")) {
                    continue; // the declaration, and OrgQuotaKeys' own documentation
                }
                String text = read(f);
                Matcher k = KEYED_USE.matcher(text);
                while (k.find()) {
                    keyed++;
                }
                String rest = KEYED_USE.matcher(text).replaceAll("");
                if (DIRECT_USE.matcher(rest).find()) {
                    direct.add(name);
                }
            }
        }
        assertTrue(keyed >= 17,
                "the scan found only " + keyed + " OrgQuotaKeys.current(…getDefaultTenantId()) sites; the pattern is probably broken");

        Set<String> added = new TreeSet<>(direct);
        added.removeAll(NOT_YET_CONVERTED);
        assertTrue(added.isEmpty(), "Key usage and quota counters by the bound org: OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId()) "
                + "instead of getDefaultTenantId() on its own (plan Phase 1 task 4): " + added);

        Set<String> done = new TreeSet<>(NOT_YET_CONVERTED);
        done.removeAll(direct);
        assertTrue(done.isEmpty(), "These classes no longer use getDefaultTenantId() directly; remove them from NOT_YET_CONVERTED: " + done);
    }

    private static String read(Path f) {
        try {
            return Files.readString(f);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
