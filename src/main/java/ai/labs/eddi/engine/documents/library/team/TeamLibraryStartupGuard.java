/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.documents.library.team.TeamLifecycleSettings.ContributorErasure;
import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;

import java.util.Optional;

/**
 * Refuses to start with the team library on and no decision on what erasing a
 * contributor does (WP-5b.3). Keeping a leaver's documents and deleting them
 * are both defensible and neither can be undone for the other, so EDDI does not
 * choose: {@value TeamLifecycleSettings#ON_CONTRIBUTOR_ERASURE} has no default.
 * With the team library off — the default — nothing is checked.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamLibraryStartupGuard {

    void onStart(@Observes
    @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent event) {
        OrgJobs.run("startup:team-library-guard", () -> check(ConfigProvider.getConfig()));
    }

    /**
     * @throws IllegalStateException
     *             when the team library is on and the decision is missing or is not
     *             one of the two values; the message names both
     */
    static void check(Config config) {
        boolean enabled = config.getOptionalValue(TeamLibraryLimits.ENABLED, String.class).map(v -> "true".equalsIgnoreCase(v.strip()))
                .orElse(false);
        if (!enabled) {
            return;
        }
        Optional<ContributorErasure> decided = TeamLifecycleSettings.onContributorErasure(config);
        if (decided.isPresent()) {
            return;
        }
        String found = config.getOptionalValue(TeamLifecycleSettings.ON_CONTRIBUTOR_ERASURE, String.class).filter(v -> !v.isBlank())
                .map(v -> "it is set to '" + v.strip() + "'").orElse("it is not set");
        throw new IllegalStateException(("%s=true needs %s, and %s. Set it to 'keep' (a person's erasure leaves the documents they added with "
                + "the team, pseudonymizes the contributor and lists each document for review; recommended) or 'delete' (the erasure deletes "
                + "every document they added).").formatted(TeamLibraryLimits.ENABLED, TeamLifecycleSettings.ON_CONTRIBUTOR_ERASURE, found));
    }
}
