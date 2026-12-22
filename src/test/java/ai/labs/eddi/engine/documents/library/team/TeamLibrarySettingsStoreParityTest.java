/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ITeamLibrarySettingsStore} on MongoDB and PostgreSQL: the same
 * sequence through both real stores (the Testcontainers of
 * {@link MongoTestBase} and {@link PostgresTestBase}), which must read back
 * exactly what was written — including "not set", which each encodes
 * differently and which a PUT relies on to clear a value.
 */
@DisplayName("Team library settings store — MongoDB and PostgreSQL agree")
class TeamLibrarySettingsStoreParityTest extends MongoTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();

    static Stream<Arguments> stores() {
        Supplier<ITeamLibrarySettingsStore> mongo = () -> new MongoTeamLibrarySettingsStore(getDatabase());
        Supplier<ITeamLibrarySettingsStore> postgres = () -> new PostgresTeamLibrarySettingsStore(PostgresTestBase.createDataSourceInstance());
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static TeamSpace freshTeam(String storeName) {
        return TeamSpace.parse("parity-" + storeName + "-" + SEQ.incrementAndGet() + "/backend").orElseThrow();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a team with nothing stored reads as empty")
    void unknown(String storeName, Supplier<ITeamLibrarySettingsStore> factory) {
        assertEquals(Optional.empty(), factory.get().read(freshTeam(storeName).ownerKey()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("every value round-trips, bytes beyond 2^31 included")
    void fullRoundTrip(String storeName, Supplier<ITeamLibrarySettingsStore> factory) {
        ITeamLibrarySettingsStore store = factory.get();
        TeamSpace team = freshTeam(storeName);
        var written = new TeamLibrarySettings(team.spaceId(), 120, 12_884_901_888L, 90, true, 1);

        store.write(team.ownerKey(), written);

        assertEquals(Optional.of(written), store.read(team.ownerKey()), storeName);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("writing nulls over stored values clears them, and false over true")
    void overwriteClears(String storeName, Supplier<ITeamLibrarySettingsStore> factory) {
        ITeamLibrarySettingsStore store = factory.get();
        TeamSpace team = freshTeam(storeName);
        store.write(team.ownerKey(), new TeamLibrarySettings(team.spaceId(), 120, 1_000L, 90, true, 1));

        store.write(team.ownerKey(), TeamLibrarySettings.none(team.spaceId()));

        TeamLibrarySettings read = store.read(team.ownerKey()).orElseThrow();
        assertNull(read.maxDocuments(), storeName);
        assertNull(read.maxTotalBytes(), storeName);
        assertNull(read.retentionDays(), storeName);
        assertNull(read.maxConcurrentJobs(), storeName);
        assertFalse(read.allowExternalShare(), storeName + ": a cleared share must not stay in force");
        assertEquals(team.spaceId(), read.spaceId(), storeName);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("teams do not see each other's settings")
    void isolated(String storeName, Supplier<ITeamLibrarySettingsStore> factory) {
        ITeamLibrarySettingsStore store = factory.get();
        TeamSpace first = freshTeam(storeName);
        TeamSpace second = freshTeam(storeName);

        store.write(first.ownerKey(), new TeamLibrarySettings(first.spaceId(), 5, null, null, true, null));
        store.write(second.ownerKey(), new TeamLibrarySettings(second.spaceId(), 7, null, null, false, null));

        assertEquals(5, store.read(first.ownerKey()).orElseThrow().maxDocuments(), storeName);
        assertTrue(store.read(first.ownerKey()).orElseThrow().allowExternalShare(), storeName);
        assertEquals(7, store.read(second.ownerKey()).orElseThrow().maxDocuments(), storeName);
        assertFalse(store.read(second.ownerKey()).orElseThrow().allowExternalShare(), storeName);
    }
}
