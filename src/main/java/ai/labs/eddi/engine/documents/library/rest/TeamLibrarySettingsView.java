/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.rest;

import ai.labs.eddi.engine.documents.library.team.TeamLibraryLimits;
import ai.labs.eddi.engine.documents.library.team.TeamLibrarySettings;

/**
 * A team library's settings as an administrator sees them: {@code GET|PUT
 * /documentlibrary/teams/{spaceId}/settings}.
 *
 * @param settings
 *            what the team stored; {@code null} values are the operator's
 * @param effective
 *            what the team runs with: the operator's values, tightened by the
 *            team's
 * @param operatorMaximum
 *            the operator's values — the most a team setting may be; a zero or
 *            negative count, byte limit or retention means "no limit"
 * @since 6.8.0
 */
public record TeamLibrarySettingsView(TeamLibrarySettings settings, TeamLibraryLimits effective, TeamLibraryLimits operatorMaximum) {
}
