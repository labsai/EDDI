/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Answers "who would this grant change break?" before an operator makes it.
 * <p>
 * <b>Advisory at resolution; a gate only at creation.</b> The grant is enforced
 * by {@link SecretResolver}, for the asking agent, every time a secret is
 * resolved — from the vault or from a cache (#1179). Nothing here lets a secret
 * through at resolution. What this adds is foresight: narrowing a grant, or
 * creating a secret with a grant that leaves out an agent already configured to
 * use it, refuses those agents the secret from the next resolution on, and an
 * operator should see who that is before making the change rather than in the
 * next failed turn. The one place it still decides is the creation of a secret,
 * under {@code enforce}: see {@link #checkCreate} for why that is refused
 * unless every node is known to enforce.
 * <p>
 * <b>Why it is a separate bean from {@link VaultGrantChecker}.</b> The checker
 * sits underneath {@code AgentFactory}, which consults it on every deployment.
 * Giving the checker an {@link IAgentFactory} of its own would close that loop.
 * This class is injected only by the REST layer, which nothing in the
 * deployment path depends on.
 * <p>
 * <b>Where it looks.</b> Two sources, because neither is the whole fleet on its
 * own. {@link IAgentFactory} is a per-node runtime registry: it alone sees a
 * deployment still coming up, or one made with {@code autoDeploy=false}, which
 * is never recorded. The deployment records in {@link IDeploymentStore} live in
 * the shared database, so they also name the agents deployed on every other
 * node — on a cluster, the runtime registry alone answered for one node while
 * the vault it guards is shared by all of them. What neither source holds is a
 * deployment racing the scan, one whose record is written at READY on another
 * node a moment after the scan read the records, and an
 * {@code autoDeploy=false} deployment on another node that has not been
 * announced here. So the answer is never "every deployment in the cluster", and
 * {@link GrantImpact#complete} does not claim it is; those agents are refused
 * at resolution like any other.
 * <p>
 * <b>What it cannot read.</b> An agent whose configuration cannot be read is
 * not listed as losing access — naming it would be a guess — but it marks the
 * answer incomplete and is returned as unverified, so "nothing breaks" is never
 * claimed on the strength of a config nobody managed to read.
 */
@ApplicationScoped
public class VaultGrantImpactAnalyzer {

    private static final Logger LOGGER = Logger.getLogger(VaultGrantImpactAnalyzer.class);

    private final VaultGrantChecker checker;
    private final IAgentFactory agentFactory;
    private final IDeploymentStore deploymentStore;
    /**
     * Whether a create whose grant leaves out a deployed agent may be stored with a
     * warning; null (tests) keeps the refusal.
     */
    private final VaultGrantCreatePolicy createPolicy;

    @Inject
    public VaultGrantImpactAnalyzer(VaultGrantChecker checker, IAgentFactory agentFactory, IDeploymentStore deploymentStore,
            VaultGrantCreatePolicy createPolicy) {
        this.checker = checker;
        this.agentFactory = agentFactory;
        this.deploymentStore = deploymentStore;
        this.createPolicy = createPolicy;
    }

    /** Without a create policy: under enforce a create is refused, never warned. */
    public VaultGrantImpactAnalyzer(VaultGrantChecker checker, IAgentFactory agentFactory, IDeploymentStore deploymentStore) {
        this(checker, agentFactory, deploymentStore, null);
    }

    /**
     * A deployed agent that references a secret and would not be on its grant list
     * any more.
     *
     * @param agentId
     *            the deployed agent's id
     * @param agentVersion
     *            the deployed version — the one whose configuration was scanned, so
     *            the operator can tell a stale deployment from the current config
     * @param environment
     *            which environment it is deployed in
     */
    public record AffectedAgent(String agentId, Integer agentVersion, String environment) {
    }

    /**
     * What the scan found, and whether it managed to look everywhere.
     * <p>
     * The two travel together because "no affected agents" and "could not tell"
     * must not arrive as the same answer. They did: a failed environment listing
     * was skipped and the remaining list returned as though complete, so a caller —
     * and then the operator in front of the Manager — read an empty list as
     * "nothing breaks" when the truth was "not known".
     *
     * @param agentsLosingAccess
     *            the deployed agents that reference the secret and would not be
     *            granted it, as far as the scan got
     * @param complete
     *            whether every SOURCE was read: false when any environment or the
     *            deployment records could not be listed, or any deployed agent's
     *            configuration could not be read, so the list may be short. True
     *            does not mean every deployment in the cluster was seen — see the
     *            class comment for the two a scan cannot see
     * @param unverifiedAgents
     *            the deployed agents whose configuration could not be read — the
     *            ones that make the answer incomplete, when it is an agent and not
     *            a listing that failed
     */
    public record GrantImpact(List<AffectedAgent> agentsLosingAccess, boolean complete, List<AffectedAgent> unverifiedAgents) {

        /** An answer with no agent whose configuration went unread. */
        public GrantImpact(List<AffectedAgent> agentsLosingAccess, boolean complete) {
            this(agentsLosingAccess, complete, List.of());
        }
    }

    /**
     * The runtime states that count as deployed. {@code IN_PROGRESS} counts: the
     * deploy gate has already let the agent through by the time it is registered,
     * so a secret created while it comes up is one it will resolve.
     */
    private static final Set<Deployment.Status> DEPLOYED = EnumSet.of(Deployment.Status.READY, Deployment.Status.IN_PROGRESS);

    /**
     * The deployed agents that reference {@code secret} and are not granted it by
     * {@code proposedAllowedAgents}.
     *
     * @param proposedAllowedAgents
     *            the grant list the operator is about to store, in any of the
     *            shapes {@link SecretMetadata#grantsAllAgents} accepts
     * @return the affected agents, plus whether every environment was actually
     *         scanned. The list is empty when the proposed grant is the wildcard
     *         (nothing can lose access to a secret everyone may use) or when
     *         nothing deployed references the secret — those are complete answers.
     *         An environment that could not be listed leaves {@code complete}
     *         false, so a caller can tell that apart from "nothing breaks". Never
     *         null and never an exception: this feeds a warning on an operation
     *         that must not fail because the warning could not be computed
     */
    public GrantImpact agentsLosingAccess(SecretReference secret, List<String> proposedAllowedAgents) {
        if (secret == null || SecretMetadata.grantsAllAgents(proposedAllowedAgents)) {
            return new GrantImpact(List.of(), true);
        }
        Set<String> granted = new LinkedHashSet<>(proposedAllowedAgents);

        List<AffectedAgent> affected = new ArrayList<>();
        List<AffectedAgent> unverified = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        boolean complete = true;
        for (Deployment.Environment environment : Deployment.Environment.values()) {
            List<IAgent> deployed;
            try {
                // Every registered version, not the latest per id: the latest can be
                // registered but not READY while an older version is the one serving,
                // and two versions can be READY at once. Either would be a silent miss.
                deployed = agentFactory.getAllDeployedAgents(environment);
            } catch (Exception e) {
                LOGGER.warnf("Could not list deployed agents in %s while assessing the grant change for %s: %s", environment,
                        sanitize(secret.toReferenceString()), sanitize(e.getMessage()));
                complete = false;
                continue;
            }
            for (IAgent agent : deployed) {
                if (agent.getAgentId() != null && DEPLOYED.contains(agent.getDeploymentStatus())) {
                    complete &= assess(secret, granted, environment, agent.getAgentId(), agent.getAgentVersion(), seen, affected, unverified);
                }
            }
        }
        List<DeploymentInfo> records;
        try {
            // The shared database's view: the agents deployed on every node, not only
            // on the one answering this request.
            records = deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
        } catch (Exception e) {
            LOGGER.warnf("Could not read the deployment records while assessing the grant change for %s: %s",
                    sanitize(secret.toReferenceString()), sanitize(e.getMessage()));
            records = List.of();
            complete = false;
        }
        for (DeploymentInfo deployment : records == null ? List.<DeploymentInfo>of() : records) {
            if (deployment != null && deployment.getAgentId() != null && deployment.getEnvironment() != null) {
                complete &= assess(secret, granted, deployment.getEnvironment(), deployment.getAgentId(), deployment.getAgentVersion(), seen,
                        affected, unverified);
            }
        }
        return new GrantImpact(affected, complete, unverified);
    }

    /**
     * Checks one deployed agent version, once, and files it.
     *
     * @return false when its configuration could not be read
     */
    private boolean assess(SecretReference secret, Set<String> granted, Deployment.Environment environment, String agentId,
                           Integer agentVersion, Set<String> seen, List<AffectedAgent> affected, List<AffectedAgent> unverified) {
        if (granted.contains(agentId) || !seen.add(environment.name() + "/" + agentId + "/" + agentVersion)) {
            return true;
        }
        switch (checker.checkReferences(agentId, agentVersion, secret)) {
            case REFERENCES -> affected.add(new AffectedAgent(agentId, agentVersion, environment.name()));
            // Not listed as losing access — naming it would be a guess — but the
            // answer is no longer complete: an agent whose config could not be read
            // may well be one that loses access.
            case UNKNOWN -> {
                unverified.add(new AffectedAgent(agentId, agentVersion, environment.name()));
                return false;
            }
            case DOES_NOT_REFERENCE -> {
                // nothing to report
            }
        }
        return true;
    }

    /**
     * What a create of a secret that does not exist yet meets: a refusal, a
     * warning, or nothing.
     *
     * @param refused
     *            true when the create must not go ahead (answered 409)
     * @param message
     *            the text for the caller — names only the agents the caller may
     *            view, never an agent whose configuration could not be read — or
     *            null when there is nothing to say
     */
    public record CreateCheck(boolean refused, String message) {

        static final CreateCheck NOTHING = new CreateCheck(false, null);
    }

    /**
     * Checks the creation of a secret that does not exist yet against the agents
     * already deployed with a reference to it.
     * <p>
     * The deploy-time check lets a reference to an absent secret through: agent
     * sync promotes a workflow to an instance that does not hold the source's
     * secrets, and deploys it before anyone creates them. No deployment check has
     * seen the grant such an agent meets when the secret is created. The resolver
     * refuses it at resolution (#1179) — on a node that enforces grants there. On
     * one that does not ({@code warn} or {@code off}, or an earlier EDDI version
     * after a rollback or mid-upgrade) the agent would get the value, and the vault
     * is shared by every node.
     * <p>
     * So under {@code enforce} the create is <b>refused</b> unless
     * {@link VaultGrantCreatePolicy} says every node enforces; then it is stored
     * and the answer <b>warns</b>, naming the agents to add. A scan that could not
     * look everywhere refuses too, under the same condition: refusing a creation is
     * a retry, a value handed to an unread agent cannot be taken back. Under
     * {@code warn} the create always goes ahead and the warning is logged as well;
     * {@code off} does not look. An agent named on the grant, or the wildcard,
     * needs no scan.
     * <p>
     * <b>What the caller is told.</b> The message reaches whoever may write the
     * secret — on the space endpoint, a member of that space, not an administrator
     * — so it names only the agents {@code callerMayView} admits, and counts the
     * others. An agent whose configuration could not be read is never named: that
     * it references this secret is unknown, so naming it would tell the caller
     * about an agent that may have nothing to do with them. The server log carries
     * every id.
     *
     * @param mode
     *            the deployment's grant-enforcement mode
     * @param callerMayView
     *            whether the caller may see an agent's id
     * @return never null
     */
    public CreateCheck checkCreate(SecretReference secret, List<String> allowedAgents, VaultGrantGate.Mode mode,
                                   Predicate<String> callerMayView) {
        if (mode == VaultGrantGate.Mode.OFF) {
            return CreateCheck.NOTHING;
        }
        GrantImpact impact = agentsLosingAccess(secret, allowedAgents);
        if (impact.agentsLosingAccess().isEmpty() && impact.complete()) {
            return CreateCheck.NOTHING;
        }
        String whyRefuse = null;
        if (mode == VaultGrantGate.Mode.ENFORCE) {
            whyRefuse = createPolicy == null ? "no create policy is available" : createPolicy.whyCreatesMustRefuse();
        }
        boolean refuse = whyRefuse != null;
        String forCaller = compose(secret, impact, mode, refuse, callerMayView, false);
        String forLog = compose(secret, impact, mode, refuse, id -> true, true);
        if (refuse) {
            LOGGER.warnf("Creation of %s refused: %s (stored with a warning only when every node enforces grants at resolution; here %s)",
                    sanitize(secret.toReferenceString()), sanitize(forLog), sanitize(whyRefuse));
        } else {
            LOGGER.warnf("%s", sanitize(forLog));
        }
        return new CreateCheck(refuse, forCaller);
    }

    private static String compose(SecretReference secret, GrantImpact impact, VaultGrantGate.Mode mode, boolean refuse,
                                  Predicate<String> callerMayView, boolean nameUnverified) {
        String reference = secret.toReferenceString();
        String cause = impact.unverifiedAgents().isEmpty()
                ? "the deployed agents could not all be listed"
                : "the configuration of " + (nameUnverified
                        ? "deployed agent(s) " + agentIds(ids(impact.unverifiedAgents()))
                        : distinctCount(impact.unverifiedAgents()) + " deployed agent(s)") + " could not be read";
        if (refuse) {
            if (!impact.agentsLosingAccess().isEmpty()) {
                String message = agentList(impact.agentsLosingAccess(), callerMayView) + " already reference " + reference
                        + ", and the grant this secret is being created with leaves them out. Deployed while the secret did not exist, "
                        + "they were never checked against its grant, and a node that does not check grants when a secret is resolved "
                        + "would hand them the value. Add them to allowedAgents, or undeploy them first.";
                if (!impact.complete()) {
                    message += " Not every deployed agent could be checked (" + cause + "), so others may be affected too.";
                }
                return message;
            }
            return "Could not confirm that no deployed agent left out of this grant references " + reference + ": " + cause + ". An "
                    + "agent deployed while the secret did not exist was never checked against its grant, so the creation is refused "
                    + "rather than risk a node that does not check grants when a secret is resolved handing it the value. Retry, add the "
                    + "agent(s) to allowedAgents, or undeploy them first.";
        }
        String consequence = mode == VaultGrantGate.Mode.ENFORCE
                ? "they are refused the secret when they resolve it, and their next deployment is refused too"
                : "under eddi.vault.grant-enforcement=enforce they would be refused it; under warn this is logged";
        if (!impact.agentsLosingAccess().isEmpty()) {
            String message = agentList(impact.agentsLosingAccess(), callerMayView) + " already reference " + reference
                    + ", and the grant it was created with leaves them out: " + consequence + ". Add them to allowedAgents if they "
                    + "should use it.";
            if (!impact.complete()) {
                // Both at once: a named casualty must not hide that the list may be short.
                message += " Not every deployed agent could be checked (" + cause + "), so others may be affected too.";
            }
            return message;
        }
        return "Could not check which deployed agents reference " + reference + ": " + cause + ". Any that do and are left out of the "
                + "grant: " + consequence + ".";
    }

    /**
     * "Deployed agent(s) a, b and 2 other deployed agent(s) you may not view": the
     * ids the caller may see, and a count of the rest.
     */
    private static String agentList(List<AffectedAgent> agents, Predicate<String> callerMayView) {
        Set<String> all = ids(agents);
        List<String> visible = all.stream().filter(id -> mayView(callerMayView, id)).toList();
        int hidden = all.size() - visible.size();
        if (visible.isEmpty()) {
            return hidden + " deployed agent(s) you may not view (an administrator can see which)";
        }
        String named = "Deployed agent(s) " + agentIds(new LinkedHashSet<>(visible));
        return hidden == 0 ? named : named + " and " + hidden + " other deployed agent(s) you may not view";
    }

    /** A check that fails hides the id: an unanswered question is not a yes. */
    private static boolean mayView(Predicate<String> callerMayView, String agentId) {
        try {
            return callerMayView != null && callerMayView.test(agentId);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Set<String> ids(List<AffectedAgent> agents) {
        Set<String> ids = new LinkedHashSet<>();
        agents.forEach(agent -> ids.add(agent.agentId()));
        return ids;
    }

    private static int distinctCount(List<AffectedAgent> agents) {
        return ids(agents).size();
    }

    /**
     * How many agent ids a message names before it summarises the rest. The warning
     * also travels as a response header ({@code X-Eddi-Warnings}), and a proxy with
     * a default 4–8 KB header buffer answers 502 to a longer one — after the secret
     * was stored.
     */
    static final int MAX_NAMED_AGENTS = 20;

    private static String agentIds(Set<String> ids) {
        if (ids.size() <= MAX_NAMED_AGENTS) {
            return String.join(", ", ids);
        }
        return String.join(", ", ids.stream().limit(MAX_NAMED_AGENTS).toList()) + " and " + (ids.size() - MAX_NAMED_AGENTS) + " more";
    }
}
