/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthProfile;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The agents' health profiles — MongoDB {@code healthprofiles}, PostgreSQL
 * {@code health_profiles}; one row per agent, keyed by its id. Unversioned and
 * not part of agent export or sync (plan §4.5). Every method throws
 * {@link HealthStoreException} when the store fails.
 */
public interface IHealthProfileStore {

    /** The agent's stored profile, or empty. */
    Optional<HealthProfile> read(String agentId);

    /**
     * {@link #read} from the authoritative copy: a store that reads from replicas
     * answers from the primary, so a change another node just stored is never
     * missed. For a recount that must run under the current profile. Defaults to
     * {@link #read} for a store that has no replicas to lag.
     */
    default Optional<HealthProfile> readFromPrimary(String agentId) {
        return read(agentId);
    }

    /** The stored profiles of the given agents; agents without one are absent. */
    Map<String, HealthProfile> readAll(Collection<String> agentIds);

    /**
     * Inserts or replaces the profile of {@code profile.agentId()} — with its
     * {@code updatedAt} and {@code updatedBy} as given.
     *
     * @return the profile this write replaced, read in the same atomic step as the
     *         write (empty when none was stored) — what a caller compares against
     *         to see what the write changed; a cached copy may predate a write from
     *         another node
     */
    Optional<HealthProfile> write(HealthProfile profile);

    /**
     * Deletes the agent's profile.
     *
     * @return the profile deleted, read in the same atomic step; empty when none
     *         was stored
     */
    Optional<HealthProfile> delete(String agentId);

    /**
     * GDPR erasure: blanks {@code updatedBy} wherever it is {@code userId}.
     *
     * @return the profiles changed
     */
    long clearAuthor(String userId);

    /** The profiles {@code userId} saved last — for the GDPR export. */
    List<HealthProfile> listByAuthor(String userId);
}
