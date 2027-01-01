/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import io.quarkus.security.identity.SecurityIdentity;

import java.util.List;

/**
 * Whether one caller may read why an agent's configuration refused to run: an
 * administrator (or anyone, with authorization off), or an editor who may also
 * VIEW the agent. Anyone else may talk to the agent but is told a generic
 * sentence, because the full one names the agent's vault references.
 * <p>
 * Taken from the request with {@link #of} on the request thread and asked later
 * on the pipeline's thread, where the request's identity is gone. The agent is
 * only looked up when there is something to disclose, so a turn that does not
 * fail costs nothing.
 */
public final class ConfigurationDetailAudience {

    /** A caller who is never told: no identity to judge, so fail closed. */
    public static final ConfigurationDetailAudience NOBODY = new ConfigurationDetailAudience(null, false, false, null, List.of());

    private final ResourceAccessGuard guard;
    private final boolean admin;
    private final boolean editor;
    private final String principal;
    private final List<String> teamSubjects;

    private ConfigurationDetailAudience(ResourceAccessGuard guard, boolean admin, boolean editor, String principal, List<String> teamSubjects) {
        this.guard = guard;
        this.admin = admin;
        this.editor = editor;
        this.principal = principal;
        this.teamSubjects = teamSubjects;
    }

    /** Captures the current request's caller. Call it on the request thread. */
    public static ConfigurationDetailAudience of(SecurityIdentity identity, ResourceAccessGuard guard) {
        if (guard == null) {
            return NOBODY;
        }
        if (guard.isAdmin()) {
            return new ConfigurationDetailAudience(guard, true, false, null, List.of());
        }
        if (identity == null || !identity.hasRole("eddi-editor")) {
            return NOBODY;
        }
        return new ConfigurationDetailAudience(guard, false, true, guard.currentPrincipal(), guard.currentTeamSubjects());
    }

    /**
     * Whether the captured caller may read the configuration of {@code agentId}. An
     * access that cannot be checked is a no.
     */
    public boolean sees(String agentId) {
        if (admin) {
            return true;
        }
        if (!editor) {
            return false;
        }
        try {
            return guard.checkPrincipalLevel(agentId, principal, teamSubjects, false, AccessLevel.VIEW) == UseCheck.ALLOWED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * {@code snapshot} as this caller may read it: with the full text of its
     * withheld task errors for a caller who {@link #sees} its agent, unchanged for
     * anyone else.
     */
    public SimpleConversationMemorySnapshot render(SimpleConversationMemorySnapshot snapshot) {
        return RestrictedTaskErrors.hasDetail(snapshot) && sees(snapshot.getAgentId()) ? RestrictedTaskErrors.reveal(snapshot) : snapshot;
    }
}
