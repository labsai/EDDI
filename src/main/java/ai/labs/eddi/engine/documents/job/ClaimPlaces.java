/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.OwnerScope;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The place a claimed job takes among the running jobs of its user, and of its
 * team library: {@code "<n>:<id>"}, with {@code n} below the limit. A unique
 * index over the places of the {@code RUNNING} jobs lets each be taken once, so
 * however many nodes claim at the same time, no more jobs run than there are
 * places. Counting alone cannot do that: two nodes that count together both
 * find room.
 * <p>
 * Two that pick the same place are told apart by the index; the other one looks
 * again. It lost to a claim that succeeded, so of all who claim one gets
 * through each time, and nobody has to give a claim back.
 *
 * @param user
 *            the user's place; null for a job without a user
 * @param team
 *            the team's place; null for a job that is not a team library's
 * @since 6.8.0
 */
public record ClaimPlaces(String user, String team) {

    /** For a claim made while the unique indexes are missing. */
    public static final ClaimPlaces NONE = new ClaimPlaces(null, null);

    /**
     * How often one claim looks for a free place. A claim that finds none keeps the
     * job queued, for the next look.
     */
    public static final int TRIES = 20;

    /**
     * What a running job takes; read from the record as it is, so one that a later
     * release wrote counts too.
     *
     * @param userId
     *            the user it acts as
     * @param ownerScope
     *            the stored scope
     * @param ownerKey
     *            the owner
     * @param places
     *            the places it took; {@link #NONE} for a job claimed without the
     *            indexes, which counts all the same
     */
    public record Running(String userId, String ownerScope, String ownerKey, ClaimPlaces places) {
    }

    /** The lowest free places for {@code job}, or empty when a limit is reached. */
    public static Optional<ClaimPlaces> free(DocumentJob job, List<Running> running, int maxPerUser, int maxPerTeam) {
        String user = job.actingAs().userId();
        String team = job.ownerScope() == OwnerScope.TEAM ? job.ownerKey() : null;
        String userPlace = user == null ? null : lowest(user, running, r -> user.equals(r.userId()), ClaimPlaces::user, maxPerUser);
        String teamPlace = team == null
                ? null
                : lowest(team, running, r -> OwnerScope.TEAM.name().equals(r.ownerScope()) && team.equals(r.ownerKey()), ClaimPlaces::team,
                        maxPerTeam);
        return user != null && userPlace == null || team != null && teamPlace == null
                ? Optional.empty()
                : Optional.of(new ClaimPlaces(userPlace, teamPlace));
    }

    private static String lowest(String id, List<Running> running, Predicate<Running> counts, Function<ClaimPlaces, String> place, int max) {
        if (running.stream().filter(counts).count() >= max) {
            return null;
        }
        Set<String> taken = running.stream().map(Running::places).map(place).filter(Objects::nonNull).collect(Collectors.toSet());
        for (int n = 0; n < max; n++) {
            if (!taken.contains(n + ":" + id)) {
                return n + ":" + id;
            }
        }
        return null;
    }
}
