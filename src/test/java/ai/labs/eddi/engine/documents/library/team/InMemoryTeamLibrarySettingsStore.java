/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The team library register and settings, in memory, for unit tests. */
public class InMemoryTeamLibrarySettingsStore implements ITeamLibrarySettingsStore {

    public final Map<String, TeamLibrarySettings> rows = new HashMap<>();
    public final Map<String, TeamLibraryRecord> register = new LinkedHashMap<>();
    public final Map<String, Instant> checked = new HashMap<>();
    /** Every call then fails, as with the database down. */
    public boolean failing;

    private void requireUp() {
        if (failing) {
            throw new IllegalStateException("down");
        }
    }

    @Override
    public Optional<TeamLibrarySettings> read(String ownerKey) {
        requireUp();
        return Optional.ofNullable(rows.get(ownerKey));
    }

    @Override
    public void write(String ownerKey, TeamLibrarySettings settings) {
        requireUp();
        rows.put(ownerKey, settings);
    }

    @Override
    public void note(String ownerKey, String spaceId) {
        requireUp();
        TeamLibraryRecord old = register.get(ownerKey);
        register.put(ownerKey, new TeamLibraryRecord(ownerKey, spaceId, old == null ? null : old.orphanedSince()));
    }

    @Override
    public Optional<TeamLibraryRecord> record(String ownerKey) {
        requireUp();
        return Optional.ofNullable(register.get(ownerKey));
    }

    @Override
    public List<TeamLibraryRecord> leastRecentlyChecked(int limit) {
        requireUp();
        return register.values().stream().sorted(Comparator.comparing(r -> checked.getOrDefault(r.ownerKey(), Instant.MIN))).limit(limit).toList();
    }

    @Override
    public void checked(String ownerKey, Instant when) {
        requireUp();
        checked.put(ownerKey, when);
    }

    @Override
    public boolean markOrphaned(String ownerKey, Instant since) {
        requireUp();
        TeamLibraryRecord old = register.get(ownerKey);
        if (old == null || old.orphanedSince() != null) {
            return false;
        }
        register.put(ownerKey, new TeamLibraryRecord(ownerKey, old.spaceId(), since));
        return true;
    }

    @Override
    public boolean restartOrphaned(String ownerKey, Instant since) {
        requireUp();
        TeamLibraryRecord old = register.get(ownerKey);
        if (old == null || old.orphanedSince() == null) {
            return false;
        }
        register.put(ownerKey, new TeamLibraryRecord(ownerKey, old.spaceId(), since));
        return true;
    }

    @Override
    public boolean clearOrphaned(String ownerKey) {
        requireUp();
        TeamLibraryRecord old = register.get(ownerKey);
        if (old == null || old.orphanedSince() == null) {
            return false;
        }
        register.put(ownerKey, new TeamLibraryRecord(ownerKey, old.spaceId(), null));
        return true;
    }
}
