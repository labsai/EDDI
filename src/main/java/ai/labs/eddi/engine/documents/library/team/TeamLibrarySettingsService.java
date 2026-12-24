/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.attachments.TeamExternalShare;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The team library's switch and its per-team settings (WP-5b.1): reading,
 * validating and storing them, and answering what the enforcing code asks — the
 * attachment stores (quota), the job sweeper (concurrency) and the egress gate
 * ({@link TeamExternalShare}).
 * <p>
 * <b>Off unless both:</b> {@value TeamLibraryLimits#ENABLED} and enforced
 * workspaces (which need authorization). Without them there are no team
 * libraries (D§12.1).
 * <p>
 * <b>Fail closed where it matters.</b> A team's settings that cannot be read
 * leave the operator's limits in force (they are a bound either way) and answer
 * {@code false} for external sharing.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamLibrarySettingsService implements TeamExternalShare, TeamLibraryPolicy {

    private static final Logger LOGGER = Logger.getLogger(TeamLibrarySettingsService.class);

    private final Supplier<ITeamLibrarySettingsStore> store;
    private final BooleanSupplier enabled;
    private final Supplier<TeamLibraryLimits> operator;

    @Inject
    public TeamLibrarySettingsService(Instance<ITeamLibrarySettingsStore> store, WorkspaceSettings workspaces) {
        this(() -> store.isResolvable() ? store.get() : null,
                () -> workspaces != null && workspaces.isEnforcing()
                        && ConfigProvider.getConfig().getOptionalValue(TeamLibraryLimits.ENABLED, String.class)
                                .map(v -> "true".equalsIgnoreCase(v.strip()))
                                .orElse(false),
                () -> TeamLibraryLimits.operator(ConfigProvider.getConfig()));
    }

    /** For tests: explicit parts. */
    public TeamLibrarySettingsService(Supplier<ITeamLibrarySettingsStore> store, BooleanSupplier enabled, Supplier<TeamLibraryLimits> operator) {
        this.store = store;
        this.enabled = enabled;
        this.operator = operator;
    }

    /** Whether team libraries exist on this deployment at all. */
    public boolean enabled() {
        return enabled.getAsBoolean();
    }

    /** The operator's values: the most any team may have. */
    public TeamLibraryLimits operatorLimits() {
        return operator.get();
    }

    /**
     * What the team stored; empty when nothing is.
     *
     * @throws IllegalStateException
     *             when the store cannot be read
     */
    public Optional<TeamLibrarySettings> stored(TeamSpace team) {
        ITeamLibrarySettingsStore s = store.get();
        if (s == null) {
            throw new IllegalStateException("No team library settings store");
        }
        return s.read(team.ownerKey()).map(found -> found.withSpaceId(team.spaceId()));
    }

    /**
     * The values the team runs with: the operator's, tightened by the team's
     * settings.
     *
     * @throws IllegalStateException
     *             when the store cannot be read
     */
    public TeamLibraryLimits effective(TeamSpace team) {
        return operatorLimits().tightenedBy(stored(team).orElse(null));
    }

    /**
     * Stores the team's settings after checking that each value only tightens the
     * operator's.
     *
     * @return what was stored, filed under the team's canonical space id
     * @throws InvalidSettings
     *             naming every value that is out of bounds; nothing is stored
     */
    public TeamLibrarySettings write(TeamSpace team, TeamLibrarySettings settings) {
        TeamLibrarySettings toStore = (settings == null ? TeamLibrarySettings.none(team.spaceId()) : settings).withSpaceId(team.spaceId());
        List<String> problems = operatorLimits().violations(toStore);
        if (!problems.isEmpty()) {
            throw new InvalidSettings(problems);
        }
        ITeamLibrarySettingsStore s = store.get();
        if (s == null) {
            throw new IllegalStateException("No team library settings store");
        }
        s.write(team.ownerKey(), toStore);
        return toStore;
    }

    // ------------------------------------------------------------------ register

    /**
     * Records which team a library is, before a document goes into it
     * ({@link ITeamLibrarySettingsStore#note}).
     *
     * @throws IllegalStateException
     *             when it cannot be recorded: the document must then not go in
     */
    public void noteTeam(TeamSpace team) {
        register().note(team.ownerKey(), team.spaceId());
    }

    /**
     * Gives a document that just went into the library of a team that is gone a
     * grace period of its own. After the write, never before: a write that fails
     * must change nothing. Never throws — the reaper keeps what was put in after a
     * period started, and starts one over for it.
     */
    public void restartGrace(TeamSpace team) {
        try {
            register().restartOrphaned(team.ownerKey(), Instant.now());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not restart a team library's grace period; the next pass does: %s", e.getClass().getSimpleName());
        }
    }

    /**
     * Whether the team's space is known to be gone. {@code true} also when that
     * cannot be read: a run nobody's token started must not read the documents of a
     * team that may not exist any more.
     */
    public boolean orphaned(TeamSpace team) {
        try {
            return register().record(team.ownerKey()).map(TeamLibraryRecord::orphanedSince).isPresent();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read whether a team's space still exists; its library stays closed to runs without a user: %s",
                    e.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * The register of team libraries, whether or not the feature is on: erasure
     * names teams with it after the library was switched off.
     *
     * @throws IllegalStateException
     *             without a store
     */
    public ITeamLibrarySettingsStore register() {
        ITeamLibrarySettingsStore s = store.get();
        if (s == null) {
            throw new IllegalStateException("No team library settings store");
        }
        return s;
    }

    // ------------------------------------------------------------------ enforcing
    // code

    @Override
    public boolean allowsExternalShare(String teamOwnerKey) {
        if (!enabled() || teamOwnerKey == null) {
            return false;
        }
        try {
            if (!operatorLimits().allowExternalShare()) {
                return false;
            }
            ITeamLibrarySettingsStore s = store.get();
            return s != null && s.read(teamOwnerKey).map(TeamLibrarySettings::allowExternalShare).orElse(false);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read a team library's settings; its files do not leave the deployment: %s", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public LibraryStoreSupport.Limits libraryLimits(String teamOwnerKey, LibraryStoreSupport.Limits operatorLimits) {
        Optional<TeamLibrarySettings> team = readQuietly(teamOwnerKey);
        if (team.isEmpty()) {
            return operatorLimits;
        }
        return new TeamLibraryLimits(operatorLimits.maxPerOwner(), operatorLimits.maxTotalBytesPerOwner(), operatorLimits.defaultRetentionDays(),
                false, 0).tightenedBy(team.get()).asStoreLimits(operatorLimits.maxGrantsPerDocument());
    }

    @Override
    public int maxConcurrentJobs(String teamOwnerKey, int operatorMax) {
        Integer team = readQuietly(teamOwnerKey).map(TeamLibrarySettings::maxConcurrentJobs).orElse(null);
        return team == null ? operatorMax : Math.min(operatorMax, team);
    }

    /** The team's settings, or empty — also when they cannot be read (logged). */
    private Optional<TeamLibrarySettings> readQuietly(String teamOwnerKey) {
        if (teamOwnerKey == null) {
            return Optional.empty();
        }
        try {
            ITeamLibrarySettingsStore s = store.get();
            return s == null ? Optional.empty() : s.read(teamOwnerKey);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read a team library's settings; the operator's limits apply: %s", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** Settings that would loosen an operator value, or are not a value at all. */
    public static final class InvalidSettings extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient List<String> problems;

        public InvalidSettings(List<String> problems) {
            super(String.join(" ", problems));
            this.problems = List.copyOf(problems);
        }

        /** One message per value. */
        public List<String> problems() {
            return problems;
        }
    }
}
