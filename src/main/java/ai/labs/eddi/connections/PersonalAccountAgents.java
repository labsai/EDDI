/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.secrets.VaultGrantChecker;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Says, for one agent version, whether it acts with people's own accounts and
 * whether it may: which {@code PER_USER} and {@code CALLER_SUPPLIED}
 * connections its configuration names, and which parts of it no author role
 * saved ({@link CallerTokenChainPolicy#requireAuthorAssembledForConnection}
 * refuses such an account at run time).
 * <p>
 * Asked before anybody chats: by the deployment preflight and the deployment
 * itself, which warn; by the startup check, which lists the agents an upgrade
 * left unapproved; and by the approval call, which shows an administrator what
 * they vouch for. It decides nothing itself.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class PersonalAccountAgents {

    /** Stable code of the notice a preflight and a deployment carry. */
    public static final String NEEDS_APPROVAL = "PERSONAL_ACCOUNTS_NEED_APPROVAL";

    private final VaultGrantChecker references;
    private final IConnectionStore connectionStore;
    private final CallerTokenChainPolicy chainPolicy;

    @Inject
    public PersonalAccountAgents(VaultGrantChecker references, IConnectionStore connectionStore, CallerTokenChainPolicy chainPolicy) {
        this.references = references;
        this.connectionStore = connectionStore;
        this.chainPolicy = chainPolicy;
    }

    /**
     * What one agent version does with people's own accounts.
     *
     * @param agentId
     *            the agent
     * @param version
     *            the version looked at
     * @param connections
     *            the {@code PER_USER} and {@code CALLER_SUPPLIED} connections its
     *            configuration names, sorted; empty when it names none
     * @param notSavedByAnAuthor
     *            the agent version and the workflows no author role saved, in
     *            words; empty when all were, and whenever {@code connections} is
     *            empty (nothing to approve)
     * @param needsApproval
     *            it names such a connection and part of it was not saved by an
     *            author: calls with those connections are refused until it is
     *            approved
     * @param message
     *            one sentence for whoever is about to deploy, or null when nothing
     *            needs saying
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Assessment(String agentId, int version, List<String> connections, List<String> notSavedByAnAuthor, boolean needsApproval,
            String message) {

        static Assessment nothing(String agentId, int version) {
            return new Assessment(agentId, version, List.of(), List.of(), false, null);
        }
    }

    /**
     * @throws VaultGrantChecker.UnverifiableReferencesException
     *             when part of the agent's configuration cannot be read
     * @throws IllegalStateException
     *             when a connection or the agent's workflows cannot be read
     */
    public Assessment assess(String agentId, int version) {
        if (!chainPolicy.isActive()) {
            return Assessment.nothing(agentId, version);
        }
        TreeSet<String> personal = new TreeSet<>();
        for (ConnectionReference reference : references.referencedConnections(agentId, version)) {
            ConnectionConfiguration connection;
            try {
                connection = connectionStore.readByName(reference.tenantId(), reference.name());
            } catch (IResourceStore.ResourceStoreException e) {
                throw new IllegalStateException("Could not read connection '" + reference.name() + "'", e);
            }
            if (connection != null && (connection.getBinding() == Binding.PER_USER || connection.getBinding() == Binding.CALLER_SUPPLIED)) {
                personal.add(reference.name());
            }
        }
        if (personal.isEmpty()) {
            return Assessment.nothing(agentId, version);
        }
        List<String> connections = new ArrayList<>(personal);
        List<String> blockers = chainPolicy.personalAccountBlockers(agentId, version);
        if (blockers.isEmpty()) {
            return new Assessment(agentId, version, connections, List.of(), false, null);
        }
        String named = "'" + String.join("', '", connections) + "'";
        return new Assessment(agentId, version, connections, blockers, true,
                "This agent acts with people's own accounts (" + (connections.size() == 1 ? "connection " : "connections ") + named
                        + "). Calls with " + (connections.size() == 1 ? "it" : "them") + " are refused until an administrator has "
                        + "approved this agent version, because whoever builds the agent decides where the answers go. An administrator "
                        + "checks what the agent runs and approves it with POST /agentstore/agents/" + agentId
                        + "/personal-accounts/approval?version=" + version + "; the approved version is then deployed. Everything "
                        + "else in the agent works without approval.");
    }
}
