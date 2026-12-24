/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Whether a team's space still exists (WP-5b.3), in three values, because
 * documents are deleted on the strength of one of them.
 * <p>
 * EDDI keeps no register of teams: they come from the groups on people's
 * sign-in, and the user directory remembers them per person. A space is
 * therefore <b>gone</b> when a working directory that does know teams knows
 * nobody in this one. Everything else is <b>unknown</b>: the directory is off,
 * it cannot be read, or it knows no team at all — as after a claim mapping
 * broke, when every team would look gone at once.
 * <p>
 * The directory replaces a person's teams at each sign-in and forgets nobody by
 * itself, so somebody who left the company without being removed from the
 * directory keeps their teams alive. That errs towards keeping documents.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamSpaceLookup {

    private static final Logger LOGGER = Logger.getLogger(TeamSpaceLookup.class);

    /** What is known about a space. */
    public enum State {
        EXISTS,
        /** Positively not there. */
        GONE,
        /** Nobody can tell now; never a reason to delete anything. */
        UNKNOWN
    }

    private final BooleanSupplier active;
    private final Supplier<IUserDirectoryStore> store;

    @Inject
    public TeamSpaceLookup(Instance<UserDirectory> directory, Instance<IUserDirectoryStore> store) {
        this(() -> directory.isResolvable() && directory.get().isActive(), () -> store.isResolvable() ? store.get() : null);
    }

    /** For tests: explicit parts. */
    public TeamSpaceLookup(BooleanSupplier active, Supplier<IUserDirectoryStore> store) {
        this.active = active;
        this.store = store;
    }

    /** What is known about the space {@code spaceId} now. Never throws. */
    public State lookup(String spaceId) {
        if (spaceId == null || spaceId.isBlank()) {
            return State.UNKNOWN;
        }
        try {
            if (!active.getAsBoolean()) {
                return State.UNKNOWN;
            }
            IUserDirectoryStore directory = store.get();
            if (directory == null) {
                return State.UNKNOWN;
            }
            // Another team first, this one last: a sign-in between the two reads then
            // shows as the team, never as gone.
            boolean knowsOthers = directory.searchTeams("", 2).stream().anyMatch(team -> !spaceId.equals(team));
            if (directory.teamExists(spaceId)) {
                return State.EXISTS;
            }
            return knowsOthers ? State.GONE : State.UNKNOWN;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not look up a team's space; its library is left as it is: %s", e.getClass().getSimpleName());
            return State.UNKNOWN;
        }
    }
}
