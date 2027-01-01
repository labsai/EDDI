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
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
     * @param alsoForwardsSignInToken
     *            the agent also runs a configuration that forwards the sign-in
     *            token of whoever chats (a {@code caller:token} reference). The
     *            approval that lets it act with personal accounts is the same one
     *            that releases that token, so an approver vouches for both
     * @param message
     *            for whoever is about to deploy or approve, or null when nothing
     *            needs saying
     * @param mayApprove
     *            whether the caller holds a role that approves; null (and absent
     *            from the answer) where nobody asked for a caller
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Assessment(String agentId, int version, List<String> connections, List<String> notSavedByAnAuthor, boolean needsApproval,
            boolean alsoForwardsSignInToken, String message, Boolean mayApprove) {

        public Assessment(String agentId, int version, List<String> connections, List<String> notSavedByAnAuthor, boolean needsApproval,
                boolean alsoForwardsSignInToken, String message) {
            this(agentId, version, connections, notSavedByAnAuthor, needsApproval, alsoForwardsSignInToken, message, null);
        }

        public Assessment withMayApprove(boolean may) {
            return new Assessment(agentId, version, connections, notSavedByAnAuthor, needsApproval, alsoForwardsSignInToken, message, may);
        }

        static Assessment nothing(String agentId, int version) {
            return new Assessment(agentId, version, List.of(), List.of(), false, false, null);
        }
    }

    /** What an approver is told when the agent also forwards the sign-in token. */
    public static final String SIGN_IN_TOKEN_NOTE = "This agent also forwards the sign-in token of whoever chats with it (a caller:token "
            + "reference in one of its configurations). The same approval releases that token, so approving vouches for those calls "
            + "too: check where each of them sends it.";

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
        boolean forwardsToken = chainPolicy.forwardsCallerToken(agentId, version);
        if (blockers.isEmpty()) {
            return new Assessment(agentId, version, connections, List.of(), false, forwardsToken, null);
        }
        String named = "'" + String.join("', '", connections) + "'";
        return new Assessment(agentId, version, connections, blockers, true, forwardsToken,
                "This agent acts with people's own accounts (" + (connections.size() == 1 ? "connection " : "connections ") + named
                        + "). Until an administrator has approved this agent version, a linked account (a PER_USER connection) "
                        + "is used only for the person who saved the agent and its workflows, so it can be built and tried out; "
                        + "for everybody else, and for a credential a caller hands over (CALLER_SUPPLIED), calls with "
                        + (connections.size() == 1 ? "it" : "them") + " are refused, because whoever builds the agent decides "
                        + "where the answers go. An administrator "
                        + "checks what the agent runs and approves it with POST /agentstore/agents/" + agentId
                        + "/personal-accounts/approval?version=" + version + "; the approved version is then deployed. Everything "
                        + "else in the agent works without approval." + (forwardsToken ? " " + SIGN_IN_TOKEN_NOTE : ""));
    }

    /** Stable code of the warning a save of such a configuration carries. */
    public static final String SAVED_NEEDS_APPROVAL = "PERSONAL_ACCOUNTS_NEED_APPROVAL";

    /**
     * What somebody without an author role is told when they save a configuration
     * (API calls, MCP calls, a language-model task) that names a personal-account
     * connection: the save went through, and what an agent using it needs before
     * those calls work. Never a refusal. {@code null} when there is nothing to say
     * — no such connection, an author is saving, the rule is inactive — and when
     * the document's references cannot be read (the deployment says it then).
     */
    public String saveNotice(Object configuration) {
        if (configuration == null || !chainPolicy.isActive() || Boolean.TRUE.equals(chainPolicy.authorMark())) {
            return null;
        }
        TreeSet<String> personal = new TreeSet<>();
        try {
            for (ConnectionReference reference : references.referencedConnectionsOf(configuration)) {
                ConnectionConfiguration connection = connectionStore.readByName(reference.tenantId(), reference.name());
                if (connection != null && (connection.getBinding() == Binding.PER_USER || connection.getBinding() == Binding.CALLER_SUPPLIED)) {
                    personal.add(reference.name());
                }
            }
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            return null;
        }
        if (personal.isEmpty()) {
            return null;
        }
        boolean one = personal.size() == 1;
        return "Saved. This configuration uses " + (one ? "a connection that carries" : "connections that carry") + " people's own accounts ('"
                + String.join("', '", personal) + "'). You can try it out yourself with your own linked account (a PER_USER connection), in an "
                + "agent whose parts you saved yourself. For everybody else, calls with " + (one ? "it" : "them")
                + " work only in an agent version an "
                + "administrator has approved, because whoever builds the agent decides where the answers go. Once the agent is ready, "
                + "ask an administrator to approve it (they see what it runs first); nothing else has to change.";
    }

    /**
     * {@code response} with {@link #saveNotice} attached, when there is one: the
     * code in {@code X-Eddi-Warnings}, the sentence in the body's {@code warnings}
     * (only where the response has no body of its own). The status stays.
     */
    public Response withSaveNotice(Response response, Object configuration) {
        if (response == null || response.getStatus() >= 300) {
            return response;
        }
        String notice = saveNotice(configuration);
        if (notice == null) {
            return response;
        }
        Response.ResponseBuilder answered = Response.fromResponse(response).header("X-Eddi-Warnings", SAVED_NEEDS_APPROVAL);
        if (!response.hasEntity()) {
            answered.type(MediaType.APPLICATION_JSON_TYPE).entity(Map.of("warnings", List.of(notice)));
        }
        return answered.build();
    }
}
