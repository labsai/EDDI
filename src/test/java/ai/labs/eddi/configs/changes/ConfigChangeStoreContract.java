/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.configs.changes.IConfigChangeStore.VersionRef;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour every {@link IConfigChangeStore} must show, run against MongoDB
 * and PostgreSQL by their integration tests.
 */
public interface ConfigChangeStoreContract {

    IConfigChangeStore changeStore();

    Instant T0 = Instant.parse("2026-12-06T10:00:00.123Z");

    static ConfigChange row(String id, int version, ChangeKind kind, Instant at, String actor) {
        return new ConfigChange(null, "ai.labs.agent", id, version, kind, at, actor, ChangeOrigin.API, "manager", null, "note " + version,
                "cs-" + version,
                version > 1 ? version - 1 : null, null, version == 2 ? Boolean.TRUE : null);
    }

    @Test
    default void anAppendedRowReadsBackWhole() {
        ConfigChange appended = changeStore().append(row("a1", 2, ChangeKind.UPDATE, T0, "alice"));

        assertNotNull(appended.id());
        List<ConfigChange> history = changeStore().history("a1", 0, 10);
        assertEquals(List.of(appended), history);
    }

    @Test
    default void historyIsNewestFirstAndPaged() {
        IConfigChangeStore store = changeStore();
        store.append(row("h1", 1, ChangeKind.CREATE, T0, "alice"));
        store.append(row("h1", 2, ChangeKind.UPDATE, T0.plusSeconds(1), "bob"));
        store.append(row("h1", 2, ChangeKind.RENAME, T0.plusSeconds(1), "bob"));
        store.append(row("h1", 3, ChangeKind.UPDATE, T0.plusSeconds(2), "alice"));
        store.append(row("other", 1, ChangeKind.CREATE, T0.plusSeconds(3), "carol"));

        List<ConfigChange> all = store.history("h1", 0, 10);
        assertEquals(List.of(3, 2, 2, 1), all.stream().map(ConfigChange::resourceVersion).toList());
        assertEquals(ChangeKind.RENAME, all.get(1).kind(), "same instant: the later append first");
        assertEquals(List.of(2, 2), store.history("h1", 1, 2).stream().map(ConfigChange::resourceVersion).toList());
        assertTrue(store.history("h1", 4, 10).isEmpty());
    }

    @Test
    default void forVersionsFindsExactlyTheNamedVersions() {
        IConfigChangeStore store = changeStore();
        store.append(row("v1", 1, ChangeKind.CREATE, T0, "alice"));
        store.append(row("v1", 2, ChangeKind.UPDATE, T0.plusSeconds(1), "alice"));
        store.append(row("v2", 5, ChangeKind.UPDATE, T0.plusSeconds(2), "bob"));

        List<ConfigChange> found = store.forVersions(Set.of(new VersionRef("v1", 2), new VersionRef("v2", 5), new VersionRef("v2", 4)));

        assertEquals(Set.of("v1:2", "v2:5"), Set.copyOf(found.stream().map(c -> c.resourceId() + ":" + c.resourceVersion()).toList()));
        assertTrue(store.forVersions(Set.of()).isEmpty());
    }

    @Test
    default void latestForReturnsTheNewestRowPerResource() {
        IConfigChangeStore store = changeStore();
        store.append(row("l1", 1, ChangeKind.CREATE, T0, "alice"));
        store.append(row("l1", 2, ChangeKind.UPDATE, T0.plusSeconds(5), "bob"));
        store.append(row("l2", 1, ChangeKind.CREATE, T0.plusSeconds(1), "carol"));

        Map<String, ConfigChange> latest = store.latestFor(List.of("l1", "l2", "none"));

        assertEquals(2, latest.size());
        assertEquals("bob", latest.get("l1").actor());
        assertEquals("carol", latest.get("l2").actor());
        assertTrue(store.latestFor(List.of()).isEmpty());
    }

    /**
     * The ledger signs a keyed digest of the note as the request carried it, so the
     * store must hand back exactly the string it was given: any normalisation would
     * make every recorded note fail its check.
     */
    @Test
    default void aNoteReadsBackByteForByte() {
        String note = "Ünïcode ✓ — 'quotes' \"double\" \\ trailing space ";
        ConfigChange row = new ConfigChange(null, "ai.labs.agent", "n1", 1, ChangeKind.UPDATE, T0, "alice", ChangeOrigin.API, null, null, note,
                "cs-n", null, null, null);

        changeStore().append(row);

        assertEquals(note, changeStore().history("n1", 0, 1).get(0).note());
    }

    @Test
    default void aRowWithoutOptionalFieldsReadsBack() {
        ConfigChange bare = new ConfigChange(null, null, "bare", null, ChangeKind.DELETE_PERMANENT, T0, "system", ChangeOrigin.SYSTEM, null, null,
                null, null, null, null, null);

        ConfigChange appended = changeStore().append(bare);

        assertEquals(List.of(appended), changeStore().history("bare", 0, 5));
    }
}
