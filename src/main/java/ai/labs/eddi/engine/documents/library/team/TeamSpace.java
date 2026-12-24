/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.security.spaces.SpaceTenants;
import ai.labs.eddi.engine.security.spaces.Subjects;

import java.util.Collection;
import java.util.Optional;

/**
 * A team space as the team library names it: the space id
 * ({@code team:<group path>}), the group path shown in document names, and the
 * owner key its library is stored under.
 * <p>
 * The one derivation of a team library's owner key:
 * {@code SpaceTenants.tenantFor(Subjects.teamSpace(path))}. A team is always
 * given by name (a request, a token's team subjects); an owner key is never
 * parsed back into a team — {@link #memberTeamFor} recomputes the keys of the
 * caller's own teams and compares.
 *
 * @param spaceId
 *            the canonical space id, {@code team:<encoded path>}
 * @param path
 *            the group path without surrounding slashes, e.g.
 *            {@code engineering/backend}
 * @param ownerKey
 *            the team space's tenant id: the library's owner key
 * @since 6.8.0
 */
public record TeamSpace(String spaceId, String path, String ownerKey) {

    /**
     * The team a request or a token names: {@code team:<path>} (as
     * {@code GET /workspaces} lists it and team subjects are spelled) or the bare
     * group path, with or without surrounding slashes — {@code team:eng},
     * {@code eng} and {@code /eng} are one team. Empty for a blank value, a
     * personal space ({@code user:…}) or anything without a group name.
     */
    public static Optional<TeamSpace> parse(String spaceOrPath) {
        if (spaceOrPath == null || spaceOrPath.isBlank()) {
            return Optional.empty();
        }
        String text = spaceOrPath.strip();
        if (text.startsWith(Subjects.USER_PREFIX)) {
            return Optional.empty();
        }
        String raw = text.startsWith(Subjects.TEAM_PREFIX) ? Subjects.decode(text.substring(Subjects.TEAM_PREFIX.length())) : text;
        String path = Subjects.normalizeGroup(raw);
        String spaceId = Subjects.teamSpace(path);
        if (spaceId == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new TeamSpace(spaceId, path, SpaceTenants.tenantFor(spaceId)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * The one of {@code teamSubjects} whose library is stored under
     * {@code ownerKey}; empty when the caller is in no such team.
     *
     * @param teamSubjects
     *            the current token's team subjects, never a directory's last-seen
     *            memberships; for a cadence run, which has no token, the teams
     *            recorded for its creator
     */
    public static Optional<TeamSpace> memberTeamFor(Collection<String> teamSubjects, String ownerKey) {
        if (teamSubjects == null || ownerKey == null || ownerKey.isBlank()) {
            return Optional.empty();
        }
        for (String subject : teamSubjects) {
            Optional<TeamSpace> team = parse(subject);
            if (team.isPresent() && team.get().ownerKey().equals(ownerKey)) {
                return team;
            }
        }
        return Optional.empty();
    }
}
