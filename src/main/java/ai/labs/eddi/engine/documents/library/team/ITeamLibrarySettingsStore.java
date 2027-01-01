/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence for the per-team library settings: one record per team library.
 * <p>
 * A new store because {@code IWorkspaceSettingsStore} is keyed by tenant and
 * holds deployment policy, not per-team values. Records are keyed by the team
 * library's <b>owner key</b> (the team space's tenant id), because the code
 * that enforces them — the attachment stores, the egress gate, the job sweeper
 * — holds only that; the space id is kept beside it for display.
 * <p>
 * Beside the settings a record says which team the library is, and since when
 * that team's space is gone (WP-5b.3).
 * <p>
 * Holds no personal data: no user id, no "updated by". Who changed a team's
 * settings is an audit record (WP-5b.2), which erasure can pseudonymize.
 *
 * @since 6.8.0
 */
public interface ITeamLibrarySettingsStore {

    /**
     * What is stored for the team library {@code ownerKey}; empty when nothing is.
     */
    Optional<TeamLibrarySettings> read(String ownerKey);

    /**
     * Replaces the team's settings: a {@code null} field clears a value stored
     * before. What {@link #note} and the orphan methods recorded stays.
     */
    void write(String ownerKey, TeamLibrarySettings settings);

    // ------------------------------------------------ the register (WP-5b.3)

    /**
     * Records that the team library {@code ownerKey} belongs to {@code spaceId}.
     * Before a document goes into it: an owner key cannot be turned back into a
     * team, so a library nobody noted can neither be named nor be told from one
     * whose team is gone. A running grace period and the settings stay: the write
     * that follows may fail ({@link #restartOrphaned} once it succeeded).
     */
    void note(String ownerKey, String spaceId);

    /**
     * Starts a running grace period over at {@code since}, after a document went
     * into the library of a team that is gone: it gets a whole period of its own.
     * The library stays orphaned.
     *
     * @return whether one was running
     */
    boolean restartOrphaned(String ownerKey, Instant since);

    /** The record of {@code ownerKey}; empty when the library was never noted. */
    Optional<TeamLibraryRecord> record(String ownerKey);

    /**
     * Up to {@code limit} records, those {@link #checked} longest ago (or never)
     * first — so that every node and every pass goes on where the last one stopped.
     */
    List<TeamLibraryRecord> leastRecentlyChecked(int limit);

    /** Records that a maintenance pass dealt with the library at {@code when}. */
    void checked(String ownerKey, Instant when);

    /**
     * Starts the grace period of a library whose space is gone, unless one runs
     * already: the first start counts, whoever notices later.
     *
     * @return whether this call started it
     */
    boolean markOrphaned(String ownerKey, Instant since);

    /**
     * Ends the grace period: the space is back.
     *
     * @return whether one was running
     */
    boolean clearOrphaned(String ownerKey);
}
