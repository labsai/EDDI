/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IRestAgentGroupStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Names, at startup, every agent whose {@code ${caller:token}} calls will be
 * refused because its chain was not saved by an author — so an operator sees
 * what stops working before its users do.
 * <p>
 * The usual cause is an upgrade: agent and workflow versions saved before
 * {@link CallerTokenChainPolicy} existed carry no {@code callerTokenAuthor}
 * mark. The warning says how to fix it (an administrator saves the agent again,
 * or upgrades the Platform Operator) and names the opt-out.
 * <p>
 * Only the current version of each agent is checked, which is what a redeploy
 * would run; a group is judged with every deployed version of the agents it
 * seats, and the warning names the versions that block it. Advisory and never
 * fatal: it runs off the startup thread, only with authorization on, and any
 * failure ends in a DEBUG line.
 * <p>
 * The sweep runs under the organisation binding the startup thread has
 * ({@link OrgPropagation}), so it reads exactly what that thread would: in
 * single mode the default organisation, which is every agent and group there
 * is. Multi mode cannot be started in this release ({@code OrgConfig} refuses
 * it). Nothing binds an organisation at startup, so when multi mode arrives
 * this sweep reads for no organisation and has to be run once per organisation
 * instead.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class CallerTokenChainStartupCheck {

    private static final Logger LOGGER = Logger.getLogger(CallerTokenChainStartupCheck.class);

    static final String AGENT_TYPE = RestUtilities.extractDescriptorType(IRestAgentStore.resourceURI);

    /** Page size of the agent sweep. */
    private static final int BATCH_SIZE = 200;

    /** Pages read at most: 100 000 agents, far beyond any deployment. */
    private static final int MAX_PAGES = 500;

    /** Agents named in the warning; the rest are counted. */
    static final int MAX_NAMED = 50;

    /** Blockers named per group; the rest are counted. */
    static final int MAX_BLOCKERS_NAMED = 5;

    private final CallerTokenChainPolicy chainPolicy;
    private final IDocumentDescriptorStore descriptorStore;
    private final IAgentStore agentStore;

    @Inject
    public CallerTokenChainStartupCheck(CallerTokenChainPolicy chainPolicy, IDocumentDescriptorStore descriptorStore, IAgentStore agentStore) {
        this.chainPolicy = chainPolicy;
        this.descriptorStore = descriptorStore;
        this.agentStore = agentStore;
    }

    // CDI requires the @Observes parameter for event discovery; not read directly
    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:CallerTokenChainStartupCheck.onStart", () -> onStartBound(event));
    }

    private void onStartBound(StartupEvent event) {
        if (!chainPolicy.isActive()) {
            return;
        }
        Thread.ofVirtual().name("caller-token-chain-check").start(OrgPropagation.wrap(() -> {
            try {
                check();
                checkGroups();
                checkPersonalAccounts();
            } catch (RuntimeException e) {
                LOGGER.debugf(e, "[CALLER-TOKEN] Could not check which agents release ${caller:token}: %s", e.getMessage());
            }
        }));
    }

    static final String GROUP_TYPE = RestUtilities.extractDescriptorType(IRestAgentGroupStore.resourceURI);

    /**
     * Logs the groups whose member turns run with the caller's credentials withheld
     * and returns them, as {@code "name (id): what blocks it"} — the group's own
     * version, or the agent version that was not saved by an author, which is how
     * an operator finds an older version of a seat that is still deployed.
     * <p>
     * After the upgrade that is every group saved before it, and every group that
     * seats an agent an editor saved last — whether or not a member makes a
     * {@code ${caller:token}} call, because a withheld turn also loses
     * {@code CALLER_SUPPLIED} connection credentials and the token of tools that
     * call EDDI back. Nothing else names them before the first turn fails (A-d3).
     * Deployments still starting are not judged yet, so the list can be short by a
     * group whose only editor-saved seat is a deployed older version.
     */
    List<String> checkGroups() {
        List<String> affected = new ArrayList<>();
        int[] counts = new int[2]; // checked, unreadable
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> batch;
            try {
                batch = descriptorStore.readDescriptors(GROUP_TYPE, "", page, BATCH_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.warnf("[CALLER-TOKEN] Could not list groups to check which ones withhold the caller's credentials: %s",
                        sanitize(e.getMessage()));
                break;
            }
            if (batch == null || batch.isEmpty()) {
                break;
            }
            for (DocumentDescriptor descriptor : batch) {
                var resourceId = descriptor == null || descriptor.getResource() == null
                        ? null
                        : RestUtilities.extractResourceId(descriptor.getResource());
                if (resourceId == null || resourceId.getId() == null) {
                    continue;
                }
                counts[0]++;
                try {
                    List<String> blockers = chainPolicy.groupWithholdingBlockers(resourceId.getId());
                    if (blockers != null && !blockers.isEmpty()) {
                        String name = descriptor.getName() == null || descriptor.getName().isBlank() ? "(unnamed)" : descriptor.getName();
                        List<String> namedBlockers = blockers.size() > MAX_BLOCKERS_NAMED ? blockers.subList(0, MAX_BLOCKERS_NAMED) : blockers;
                        String moreBlockers = blockers.size() > MAX_BLOCKERS_NAMED ? " and " + (blockers.size() - MAX_BLOCKERS_NAMED) + " more" : "";
                        affected.add(sanitize(name) + " (" + resourceId.getId() + "): " + sanitize(String.join("; ", namedBlockers))
                                + moreBlockers);
                    }
                } catch (RuntimeException e) {
                    counts[1]++;
                }
            }
            if (batch.size() < BATCH_SIZE) {
                break;
            }
        }
        if (!affected.isEmpty()) {
            List<String> named = affected.size() > MAX_NAMED ? affected.subList(0, MAX_NAMED) : affected;
            String more = affected.size() > MAX_NAMED ? " and " + (affected.size() - MAX_NAMED) + " more" : "";
            LOGGER.warnf("[CALLER-TOKEN] %d group(s) run their member turns without the chatting user's bearer token and connection "
                    + "credentials: the group, or an agent it seats, was not saved by an administrator since the upgrade. In them, "
                    + "${caller:token} calls, CALLER_SUPPLIED connections and tools that call EDDI back (such as creating a sub-agent) "
                    + "fail. Affected groups, each with what blocks it: %s%s. An administrator who has checked the group and every "
                    + "agent it seats re-saves them. Re-saving and redeploying an agent does not retire its older deployed version: "
                    + "a version named here as deployed blocks the group until it is undeployed "
                    + "(docs/httpcalls.md#who-may-assemble-around-it).", affected.size(), String.join(" | ", named), more);
        }
        LOGGER.infof("[CALLER-TOKEN] Checked %d group(s): %d withhold the caller's credentials from member turns, %d could not be read.",
                counts[0], affected.size(), counts[1]);
        return affected;
    }

    /**
     * Logs the affected agents and returns them, as {@code "name (id vN)"}.
     */
    List<String> check() {
        List<String> affected = new ArrayList<>();
        int[] counts = new int[2]; // checked, unreadable
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> batch;
            try {
                batch = descriptorStore.readDescriptors(AGENT_TYPE, "", page, BATCH_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.warnf("[CALLER-TOKEN] Could not list agents to check which ones release ${caller:token}: %s",
                        sanitize(e.getMessage()));
                break;
            }
            if (batch == null || batch.isEmpty()) {
                break;
            }
            for (DocumentDescriptor descriptor : batch) {
                String entry = affectedEntry(descriptor, counts);
                if (entry != null) {
                    affected.add(entry);
                }
            }
            if (batch.size() < BATCH_SIZE) {
                break;
            }
        }
        if (!affected.isEmpty()) {
            List<String> named = affected.size() > MAX_NAMED ? affected.subList(0, MAX_NAMED) : affected;
            String more = affected.size() > MAX_NAMED ? " and " + (affected.size() - MAX_NAMED) + " more" : "";
            // The list comes after "Affected agents", never right after the word "token":
            // the log scrubber reads "token: <value>" as a credential and redacted the
            // first agent's name.
            LOGGER.warnf("[CALLER-TOKEN] %d agent(s) run a caller-token configuration in a chain that no administrator saved since "
                    + "the upgrade, so their calls will NOT send the chatting user's credentials. Affected agents (current version "
                    + "only): %s%s. Before an administrator saves one again and redeploys, check what it runs: re-saving vouches "
                    + "for every call in it, including one an editor added to forward data (for the Platform Operator: Upgrade "
                    + "in the Manager). eddi.caller-identity.grandfather-pre-upgrade-versions=true accepts every version saved "
                    + "before the upgrade instead (docs/httpcalls.md#who-may-assemble-around-it).", affected.size(),
                    String.join(", ", named), more);
        }
        // Said either way, so an empty list is visibly a finished check rather than one
        // that never ran; and an agent that could not be read is not silently "fine".
        LOGGER.infof("[CALLER-TOKEN] Checked %d agent(s) for ${caller:token} chains: %d will not release the token, %d could not be "
                + "read.", counts[0], affected.size(), counts[1]);
        return affected;
    }

    /**
     * Which of an agent's connections carry people's own accounts, and whether the
     * version may use them. Field-injected so the constructor keeps its shape; null
     * in a check built by hand, where this sweep is skipped.
     */
    @Inject
    PersonalAccountAgents personalAccountAgents;

    /**
     * Logs the agents that name a {@code PER_USER} or {@code CALLER_SUPPLIED}
     * connection in a version no author approved, and returns them as
     * {@code "name (id vN): connections"} — so an administrator sees after an
     * upgrade which agents stopped using people's linked accounts, with the call
     * that approves each, before a user finds out in a chat. The current version of
     * each agent, as in {@link #check()}.
     */
    List<String> checkPersonalAccounts() {
        if (personalAccountAgents == null) {
            return List.of();
        }
        List<String> affected = new ArrayList<>();
        int[] counts = new int[2]; // checked, unreadable
        for (int page = 0; page < MAX_PAGES; page++) {
            List<DocumentDescriptor> batch;
            try {
                batch = descriptorStore.readDescriptors(AGENT_TYPE, "", page, BATCH_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                LOGGER.warnf("[PERSONAL-ACCOUNT] Could not list agents to check which ones use people's own accounts: %s",
                        sanitize(e.getMessage()));
                break;
            }
            if (batch == null || batch.isEmpty()) {
                break;
            }
            for (DocumentDescriptor descriptor : batch) {
                var resourceId = descriptor == null || descriptor.getResource() == null
                        ? null
                        : RestUtilities.extractResourceId(descriptor.getResource());
                if (resourceId == null || resourceId.getId() == null) {
                    continue;
                }
                counts[0]++;
                try {
                    IResourceStore.IResourceId current = agentStore.getCurrentResourceId(resourceId.getId());
                    PersonalAccountAgents.Assessment assessment = personalAccountAgents.assess(current.getId(), current.getVersion());
                    if (assessment.needsApproval()) {
                        String name = descriptor.getName() == null || descriptor.getName().isBlank() ? "(unnamed)" : descriptor.getName();
                        affected.add(sanitize(name) + " (" + current.getId() + " v" + current.getVersion() + "): "
                                + sanitize(String.join(", ", assessment.connections())));
                    }
                } catch (Exception e) {
                    counts[1]++;
                    LOGGER.debugf("[PERSONAL-ACCOUNT] Could not check agent %s: %s", sanitize(resourceId.getId()), sanitize(e.getMessage()));
                }
            }
            if (batch.size() < BATCH_SIZE) {
                break;
            }
        }
        if (!affected.isEmpty()) {
            List<String> named = affected.size() > MAX_NAMED ? affected.subList(0, MAX_NAMED) : affected;
            String more = affected.size() > MAX_NAMED ? " and " + (affected.size() - MAX_NAMED) + " more" : "";
            LOGGER.warnf("[PERSONAL-ACCOUNT] %d agent(s) name a connection that carries people's own accounts (PER_USER or "
                    + "CALLER_SUPPLIED) in a version no administrator approved. A PER_USER connection then works only for the person who "
                    + "saved the agent and its workflows; for everybody else calls with it are refused and their linked accounts are "
                    + "NOT used. A CALLER_SUPPLIED connection is refused for everybody. Affected agents (current version only), each with the connections "
                    + "concerned: %s%s. An administrator who has checked what an agent runs — every call, and where each one sends "
                    + "its data — approves it with POST /agentstore/agents/{agentId}/personal-accounts/approval?version={version} and "
                    + "deploys the approved version; GET /agentstore/agents/{agentId}/personal-accounts?version={version} shows what "
                    + "the approval vouches for (docs/connections.md#who-may-build-agents-that-use-them).", affected.size(),
                    String.join(" | ", named), more);
        }
        LOGGER.infof("[PERSONAL-ACCOUNT] Checked %d agent(s) for personal-account connections: %d need an administrator's approval, "
                + "%d could not be read.", counts[0], affected.size(), counts[1]);
        return affected;
    }

    private String affectedEntry(DocumentDescriptor descriptor, int[] counts) {
        if (descriptor == null || descriptor.getResource() == null) {
            return null;
        }
        var resourceId = RestUtilities.extractResourceId(descriptor.getResource());
        if (resourceId == null || resourceId.getId() == null) {
            return null;
        }
        counts[0]++;
        try {
            IResourceStore.IResourceId current = agentStore.getCurrentResourceId(resourceId.getId());
            AgentConfiguration agent = agentStore.read(current.getId(), current.getVersion());
            if (!chainPolicy.releasesNoCallerToken(agent)) {
                return null;
            }
            String name = descriptor.getName() == null || descriptor.getName().isBlank() ? "(unnamed)" : descriptor.getName();
            return sanitize(name) + " (" + current.getId() + " v" + current.getVersion() + ")";
        } catch (Exception e) {
            counts[1]++;
            LOGGER.debugf("[CALLER-TOKEN] Could not check agent %s: %s", sanitize(resourceId.getId()), sanitize(e.getMessage()));
            return null;
        }
    }
}
