/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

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
     * before.
     */
    void write(String ownerKey, TeamLibrarySettings settings);
}
