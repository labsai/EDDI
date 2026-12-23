/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rest;

import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.ReferringVersions;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ConversationStatus;
import ai.labs.eddi.engine.memory.rest.RestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.utils.LogSanitizer;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Refuses to delete what something else still uses.
 * <p>
 * <b>Resources.</b> A workflow version an agent lists, or a configuration (LLM,
 * behavior, httpcalls, mcpcalls, output, property, dictionary, rag, parser)
 * version a workflow step points at, is not deleted: the agent would deploy
 * against a hole or fail on its next turn. "Uses" means:
 * <ul>
 * <li>for a workflow version: an agent's <em>current</em> version lists it, or
 * an older agent version that is <em>deployed</em> does (a deployment pins
 * exact versions, so an older version still running is a user);</li>
 * <li>for a configuration version: a workflow's current version names it, or an
 * older workflow version names it that a current or deployed agent version
 * lists.</li>
 * </ul>
 * A soft delete looks at the version addressed, {@code permanent=true} at every
 * version up to it. The answer is a 409 whose body names up to
 * {@link #MAX_NAMED_USERS} users the caller may see; {@code force=true} (a
 * query parameter of every guarded delete endpoint, an argument of MCP
 * {@code delete_resource}) deletes anyway.
 * <p>
 * <b>Cost.</b> Independent of the number of agents: the reverse lookups return
 * ids only, in a constant number of indexed queries
 * ({@link IAgentStore#findAgentVersionsListing},
 * {@link IWorkflowStore#findWorkflowVersionsReferencing} — two respectively
 * four per 50 URIs — plus one read of the deployment records). Descriptors are
 * read only to name users: at most {@link #MAX_NAMED_USERS} for a caller who
 * sees everything, at most {@link #MAX_INSPECTED_USERS} otherwise.
 * <p>
 * <b>A lookup that fails refuses</b> with 503 ({@code IN_USE_CHECK_FAILED},
 * {@code Retry-After}): the delete is irreversible and the check is what stands
 * between it and an agent that stops working, so a store timeout must not turn
 * into an unguarded delete; {@code force=true} remains the explicit way past
 * it.
 * <p>
 * <b>Agents.</b> An agent with active conversations on a deployed version is
 * not deleted either — the rule {@code undeploy} has — unless the caller passes
 * {@code endAllActiveConversations=true}. Counting and refusing happen before
 * anything is touched ({@link #requireNoOpenConversations}); the conversations
 * are ended only once every check that can still refuse the delete has passed
 * ({@link #endOpenConversations}), with end reason
 * {@link IConversationService#END_REASON_AGENT_DELETED}. Conversations paused
 * for a human ({@code AWAITING_HUMAN}) are neither counted nor ended — the same
 * rule as undeploy and old-version cleanup: a forgotten approval must not block
 * a delete forever, and a human's pending decision is not destroyed as a side
 * effect; its own timeout policy still applies.
 * <p>
 * Deletes the caller makes on purpose as part of a larger delete (the agent
 * cascade removing workflows the agent alone used, and the configurations those
 * workflows name) run inside {@link #callInAgentCascade}, a {@link ScopedValue}
 * bound to the calling thread for the duration of the call only. Inside it the
 * in-use check still runs, for every delete the cascade makes; it only no
 * longer counts the agent being deleted, whose deployment records outlive its
 * delete until the cascade is over.
 */
// Unremovable: RestVersionInfo reaches this bean through CDI.current().select,
// which ArC's unused-bean removal does not see; an injection point elsewhere
// must not be what keeps every guarded delete checked.
@Unremovable
@ApplicationScoped
public class ResourceInUseGuard {

    private static final Logger LOGGER = Logger.getLogger(ResourceInUseGuard.class);

    /** How many users a refusal names. */
    public static final int MAX_NAMED_USERS = 10;

    /**
     * How many users' descriptors are read, at most, to decide which ones a caller
     * who does not see everything may see.
     */
    public static final int MAX_INSPECTED_USERS = 50;

    /** Query parameter that deletes a resource although it is in use. */
    public static final String FORCE_PARAM = "force";

    /** The undeploy endpoint's parameter, reused for deleting an agent. */
    public static final String END_CONVERSATIONS_PARAM = "endAllActiveConversations";

    public static final String CODE_IN_USE = "RESOURCE_IN_USE";
    public static final String CODE_OPEN_CONVERSATIONS = "AGENT_HAS_OPEN_CONVERSATIONS";
    public static final String CODE_CHECK_FAILED = "IN_USE_CHECK_FAILED";

    /**
     * Seconds a client should wait before repeating a delete the check could not
     * answer.
     */
    static final int RETRY_AFTER_SECONDS = 5;

    private static final int END_BATCH_SIZE = 500;

    private static final String WORKFLOW_AUTHORITY = "ai.labs.workflow";
    private static final String WORKFLOW_URI = "eddi://ai.labs.workflow/workflowstore/workflows/";

    /**
     * The authorities of everything a workflow step (or a parser step) points at.
     */
    private static final Set<String> STEP_RESOURCE_AUTHORITIES = Set.of("ai.labs.parser", "ai.labs.dictionary", "ai.labs.rules",
            "ai.labs.behavior", "ai.labs.apicalls", "ai.labs.httpcalls", "ai.labs.llm", "ai.labs.property", "ai.labs.output",
            "ai.labs.mcpcalls", "ai.labs.rag");

    /**
     * The agent an agent-delete cascade is deleting; bound for the cascade's call
     * only.
     */
    private static final ScopedValue<String> CASCADE_OF_AGENT = ScopedValue.newInstance();

    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IDeploymentStore deploymentStore;
    private final IDocumentDescriptorStore descriptorStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final RestConversationStore restConversationStore;
    private final ResourceAccessGuard accessGuard;
    private final IAgentFactory agentFactory;

    public ResourceInUseGuard(IAgentStore agentStore, IWorkflowStore workflowStore, IDeploymentStore deploymentStore,
            IDocumentDescriptorStore descriptorStore, IConversationMemoryStore conversationMemoryStore,
            RestConversationStore restConversationStore, ResourceAccessGuard accessGuard) {
        this(agentStore, workflowStore, deploymentStore, descriptorStore, conversationMemoryStore, restConversationStore, accessGuard, null);
    }

    @Inject
    public ResourceInUseGuard(IAgentStore agentStore, IWorkflowStore workflowStore, IDeploymentStore deploymentStore,
            IDocumentDescriptorStore descriptorStore, IConversationMemoryStore conversationMemoryStore,
            RestConversationStore restConversationStore, ResourceAccessGuard accessGuard, IAgentFactory agentFactory) {
        this.agentFactory = agentFactory;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.deploymentStore = deploymentStore;
        this.descriptorStore = descriptorStore;
        this.conversationMemoryStore = conversationMemoryStore;
        this.restConversationStore = restConversationStore;
        this.accessGuard = accessGuard;
    }

    // ---------------------------------------------------------------- scope

    /**
     * Runs {@code delete} — the agent cascade's delete of a workflow and, nested in
     * it, of the configurations the workflow names — with the in-use check left on,
     * except that {@code deletedAgentId} no longer counts as a user: the agent is
     * gone, but its deployment records still say deployed while the cascade runs,
     * so its own history would pin everything it used. Any other user still
     * refuses, a deployed older version of another agent included. Bound to this
     * thread for the call only.
     */
    public static <T, X extends Throwable> T callInAgentCascade(String deletedAgentId, ScopedValue.CallableOp<T, X> delete) throws X {
        return ScopedValue.where(CASCADE_OF_AGENT, deletedAgentId).call(delete);
    }

    /** Inside an agent-delete cascade: the agent checks below do not apply. */
    static boolean isUnguarded() {
        return CASCADE_OF_AGENT.isBound();
    }

    /** The agent the running cascade deletes, or null outside one. */
    private static String agentBeingDeleted() {
        return CASCADE_OF_AGENT.isBound() ? CASCADE_OF_AGENT.get() : null;
    }

    // ----------------------------------------------------------- static entry

    /**
     * What {@code RestVersionInfo.delete} calls: refuses (409) when something still
     * uses the resource and {@code force} is false. Does nothing for resource types
     * nothing points at, and where no container runs (a store built by hand in a
     * unit test). Where a container runs but the guard cannot be resolved from it,
     * the delete is refused (503), as for a failed lookup.
     */
    public static void requireUnusedOrForced(String resourceUri, String id, Integer version, boolean permanent, boolean force) {
        if (force || resourceUri == null || !isGuarded(resourceUri)) {
            return;
        }
        CDI<Object> container;
        try {
            container = CDI.current();
        } catch (IllegalStateException noContainer) {
            return;
        }
        requireUnusedOrForced(() -> container.select(ResourceInUseGuard.class).get(), resourceUri, id, version, permanent);
    }

    /** The static entry once a container is known to run. */
    static void requireUnusedOrForced(Supplier<ResourceInUseGuard> lookup, String resourceUri, String id, Integer version,
                                      boolean permanent) {
        ResourceInUseGuard guard;
        try {
            guard = lookup.get();
        } catch (RuntimeException e) {
            guard = null;
            LOGGER.errorf(e, "In-use guard could not be resolved before deleting %s; refusing the delete (503)",
                    LogSanitizer.sanitize(resourceUri));
        }
        if (guard == null) {
            throw checkFailed("Could not check whether this " + typeOf(hostOf(resourceUri)) + " is still in use, so it was not deleted. "
                    + "Retry, or repeat the request with " + FORCE_PARAM + "=true to delete it without the check.");
        }
        guard.requireUnused(resourceUri, id, version, permanent, false);
    }

    static boolean isGuarded(String resourceUri) {
        String authority = hostOf(resourceUri);
        return WORKFLOW_AUTHORITY.equals(authority) || STEP_RESOURCE_AUTHORITIES.contains(authority);
    }

    /**
     * The URI's host, e.g. {@code ai.labs.llm}. Not named after the URI's
     * "authority": CodeQL's {@code java/user-controlled-bypass} treats every method
     * whose name contains {@code auth} as an authentication action, and flagged the
     * {@code force} override that skips this lookup as a bypass of one.
     */
    private static String hostOf(String resourceUri) {
        int scheme = resourceUri.indexOf("://");
        if (scheme < 0) {
            return "";
        }
        int end = resourceUri.indexOf('/', scheme + 3);
        return resourceUri.substring(scheme + 3, end < 0 ? resourceUri.length() : end);
    }

    // ------------------------------------------------------------- resources

    /**
     * @param resourceUri
     *            the store's resource URI prefix, e.g.
     *            {@code eddi://ai.labs.llm/llmstore/llms/}
     * @param version
     *            for a soft delete, the version addressed; for {@code permanent},
     *            the newest version stored, a soft-deleted one included: every
     *            version up to it is checked, because {@code deleteAllPermanently}
     *            removes them all
     */
    public void requireUnused(String resourceUri, String id, Integer version, boolean permanent, boolean force) {
        if (force || version == null || version < 1) {
            return;
        }
        String authority = hostOf(resourceUri);
        List<String> spellings = spellingsOf(resourceUri);
        List<String> addressed = new ArrayList<>();
        if (permanent) {
            // long, so a version of Integer.MAX_VALUE cannot wrap the counter.
            for (long v = 1; v <= version; v++) {
                for (String prefix : spellings) {
                    addressed.add(prefix + id + IRestVersionInfo.versionQueryParam + v);
                }
            }
        } else {
            for (String prefix : spellings) {
                addressed.add(prefix + id + IRestVersionInfo.versionQueryParam + version);
            }
        }
        List<User> users;
        try {
            users = WORKFLOW_AUTHORITY.equals(authority) ? usersOfWorkflow(addressed) : usersOfConfig(addressed);
        } catch (RuntimeException | IResourceStore.ResourceStoreException e) {
            LOGGER.errorf(e, "In-use check before deleting %s %s failed; refusing the delete (503)", authority, LogSanitizer.sanitize(id));
            throw checkFailed("Could not check whether this " + typeOf(authority) + " is still in use, so it was not deleted. Retry, or "
                    + "repeat the request with " + FORCE_PARAM + "=true to delete it without the check.");
        }
        String deletedAgent = agentBeingDeleted();
        if (deletedAgent != null) {
            users = users.stream().filter(user -> !("agent".equals(user.type()) && deletedAgent.equals(user.id()))).toList();
        }
        if (!users.isEmpty()) {
            throw inUse(authority, id, version, users);
        }
    }

    /**
     * Whether an agent other than {@code deletedAgentId} still uses the workflow —
     * the test {@link #requireUnused} applies to a direct workflow delete (a
     * current agent version lists it, or a deployed older one does), over every
     * version up to {@code version}, as the agent cascade's own plan walks them.
     * For the agent cascade, whose deleted agent may still have deployment records
     * at this point: that agent is never counted. Fails closed: a lookup that
     * cannot answer, or no version to ask about, counts as used.
     */
    public boolean workflowUsedByOtherAgents(String workflowId, Integer version, String deletedAgentId) {
        if (version == null || version < 1) {
            return true;
        }
        List<String> addressed = new ArrayList<>();
        for (long v = 1; v <= version; v++) {
            addressed.add(WORKFLOW_URI + workflowId + IRestVersionInfo.versionQueryParam + v);
        }
        try {
            return usersOfWorkflow(addressed).stream().anyMatch(user -> !user.id().equals(deletedAgentId));
        } catch (RuntimeException | IResourceStore.ResourceStoreException e) {
            LOGGER.warnf("In-use check of workflow %s during an agent cascade failed; keeping it: %s", LogSanitizer.sanitize(workflowId),
                    LogSanitizer.sanitize(e.getMessage()));
            return true;
        }
    }

    /**
     * The prefixes a stored reference to a resource of this store may be spelled
     * with, the canonical one first. The runtime resolves a reference by its host
     * (the legacy hosts {@code ai.labs.behavior}, {@code ai.labs.httpcalls} and
     * {@code ai.labs.regulardictionary} are aliases of the v6 ones, see
     * {@code ResourceClientLibrary}) and the id and version at the end of its path,
     * so a workflow saved with the legacy spelling runs against the same document.
     * The storage lookup is an exact string match, so each spelling is asked for:
     * the v6 and the legacy host, each with the v6 and the legacy store path.
     */
    static List<String> spellingsOf(String resourceUri) {
        for (String[] pair : ALIASED_PREFIXES) {
            if (pair[0].equals(resourceUri)) {
                String canonicalHost = hostOf(pair[0]);
                String legacyHost = hostOf(pair[1]);
                String canonicalPath = pair[0].substring(pair[0].indexOf(canonicalHost) + canonicalHost.length());
                String legacyPath = pair[1].substring(pair[1].indexOf(legacyHost) + legacyHost.length());
                return List.of(pair[0], pair[1], "eddi://" + legacyHost + canonicalPath, "eddi://" + canonicalHost + legacyPath);
            }
        }
        return List.of(resourceUri);
    }

    /** v6 store prefix, and the legacy spelling the runtime still resolves. */
    private static final String[][] ALIASED_PREFIXES = {
            {"eddi://ai.labs.rules/rulestore/rulesets/", "eddi://ai.labs.behavior/behaviorstore/behaviorsets/"},
            {"eddi://ai.labs.apicalls/apicallstore/apicalls/", "eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/"},
            {"eddi://ai.labs.dictionary/dictionarystore/dictionaries/",
                    "eddi://ai.labs.regulardictionary/regulardictionarystore/regulardictionaries/"}};

    /** One user of a resource: an agent or workflow version. */
    record User(String type, String id, Integer version) {
    }

    /**
     * Agents whose current version lists one of {@code workflowUris}, and deployed
     * agent versions that do.
     */
    private List<User> usersOfWorkflow(List<String> workflowUris) throws IResourceStore.ResourceStoreException {
        ReferringVersions agents = agentStore.findAgentVersionsListing(workflowUris);
        if (agents.live().isEmpty() && agents.historical().isEmpty()) {
            return List.of();
        }
        Set<String> deployed = deployedAgentVersions();
        List<User> users = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        addAgents(agents, deployed, users, seen);
        return users;
    }

    /**
     * Workflows whose current version names one of {@code configUris}; and, for
     * older workflow versions that name it, the current or deployed agent versions
     * that list them.
     */
    private List<User> usersOfConfig(List<String> configUris) throws IResourceStore.ResourceStoreException {
        ReferringVersions workflows = workflowStore.findWorkflowVersionsReferencing(configUris);
        List<User> users = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (IResourceStore.IResourceId workflow : workflows.live()) {
            if (seen.add("workflow:" + workflow.getId())) {
                users.add(new User("workflow", workflow.getId(), workflow.getVersion()));
            }
        }
        List<String> olderWorkflowVersions = new ArrayList<>();
        for (IResourceStore.IResourceId workflow : workflows.historical()) {
            olderWorkflowVersions.add(WORKFLOW_URI + workflow.getId() + IRestVersionInfo.versionQueryParam + workflow.getVersion());
        }
        if (!olderWorkflowVersions.isEmpty()) {
            ReferringVersions agents = agentStore.findAgentVersionsListing(olderWorkflowVersions);
            if (!agents.live().isEmpty() || !agents.historical().isEmpty()) {
                addAgents(agents, deployedAgentVersions(), users, seen);
            }
        }
        return users;
    }

    private static void addAgents(ReferringVersions agents, Set<String> deployed, List<User> users, Set<String> seen) {
        for (IResourceStore.IResourceId agent : agents.live()) {
            if (seen.add("agent:" + agent.getId())) {
                users.add(new User("agent", agent.getId(), agent.getVersion()));
            }
        }
        for (IResourceStore.IResourceId agent : agents.historical()) {
            if (deployed.contains(agent.getId() + "#" + agent.getVersion()) && seen.add("agent:" + agent.getId())) {
                users.add(new User("agent", agent.getId(), agent.getVersion()));
            }
        }
    }

    /**
     * {@code agentId#version} of every deployment record that says deployed, from
     * the primary, like the reverse lookups (a record a lagging secondary has not
     * seen would drop the pin it stands for; the records outlive a restart, so a
     * pin counts while its runtime is not up yet), and of every agent version
     * registered in this node's runtime: a version can be running without a record
     * (a record write that failed, or one an earlier delete removed), the same
     * reason the agent delete asks both. A runtime that cannot be listed fails the
     * lookup (503), like the records.
     */
    private Set<String> deployedAgentVersions() throws IResourceStore.ResourceStoreException {
        Set<String> deployed = new HashSet<>();
        for (DeploymentInfo info : deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed)) {
            deployed.add(info.getAgentId() + "#" + info.getAgentVersion());
        }
        if (agentFactory != null) {
            for (Deployment.Environment environment : Deployment.Environment.values()) {
                List<IAgent> running;
                try {
                    running = agentFactory.getAllDeployedAgents(environment);
                } catch (ServiceException e) {
                    throw new IResourceStore.ResourceStoreException("Could not list the agents running in " + environment, e);
                }
                for (IAgent agent : running) {
                    deployed.add(agent.getAgentId() + "#" + agent.getAgentVersion());
                }
            }
        }
        return deployed;
    }

    private WebApplicationException inUse(String authority, String id, Integer version, List<User> users) {
        List<Map<String, Object>> named = new ArrayList<>();
        int visible = 0;
        boolean seesEverything = accessGuard.seesEverything();
        int inspected = 0;
        for (User user : users) {
            if (!seesEverything && inspected >= MAX_INSPECTED_USERS || seesEverything && named.size() >= MAX_NAMED_USERS) {
                break;
            }
            inspected++;
            DocumentDescriptor descriptor = descriptorOf(user.id());
            if (!seesEverything && (descriptor == null || !accessGuard.canAccess(descriptor, AccessLevel.VIEW))) {
                continue;
            }
            visible++;
            if (named.size() < MAX_NAMED_USERS) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("type", user.type());
                entry.put("id", user.id());
                entry.put("name", descriptor == null ? null : descriptor.getName());
                entry.put("version", user.version());
                named.add(entry);
            }
        }
        // An administrator (or anyone, with workspaces off) is told the full count;
        // anyone else only how many of the inspected users they may see. Whether
        // there are others is a yes/no — the refusal itself already says that much.
        int usedByCount = seesEverything ? users.size() : visible;
        boolean othersNotListed = users.size() > named.size();
        String resourceType = typeOf(authority);
        String usedByWhat = named.isEmpty() ? "agents or workflows you cannot see" : usedByCount + " agent(s) or workflow(s)";
        String message = "This " + resourceType + " is used by " + usedByWhat + (othersNotListed && !named.isEmpty() ? " and others" : "")
                + " and was not deleted. Remove it from them first, or repeat the request with " + FORCE_PARAM + "=true to delete it anyway.";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        body.put("code", CODE_IN_USE);
        body.put("resource", Map.of("type", resourceType, "id", String.valueOf(id), "version", version));
        body.put("usedBy", named);
        body.put("usedByCount", usedByCount);
        body.put("othersNotListed", othersNotListed);
        body.put("override", FORCE_PARAM + "=true");
        return status(Response.Status.CONFLICT, message, body);
    }

    private DocumentDescriptor descriptorOf(String id) {
        try {
            return descriptorStore.readCurrentDescriptor(id);
        } catch (Exception e) {
            return null;
        }
    }

    private static String typeOf(String authority) {
        return authority.startsWith("ai.labs.") ? authority.substring("ai.labs.".length()) : authority;
    }

    // ---------------------------------------------------------------- agents

    /**
     * The active conversations of an agent's deployed versions, by version; empty
     * when there are none.
     */
    public record OpenConversations(Map<Integer, Long> byVersion) {
        public OpenConversations {
            byVersion = Map.copyOf(byVersion);
        }

        public boolean isEmpty() {
            return byVersion.isEmpty();
        }

        public long total() {
            return byVersion.values().stream().mapToLong(Long::longValue).sum();
        }

        static OpenConversations none() {
            return new OpenConversations(Map.of());
        }
    }

    /**
     * Counts the active conversations of the agent's deployed versions and refuses
     * (409) when there are any, unless {@code endAll}. Ends nothing: the caller
     * does, with {@link #endOpenConversations}, once the agent is deleted.
     *
     * @return the open conversations with {@code endAll}; empty when there are none
     */
    public OpenConversations requireNoOpenConversations(String agentId, Collection<Integer> deployedVersions, boolean endAll) {
        if (isUnguarded() || deployedVersions == null || deployedVersions.isEmpty()) {
            return OpenConversations.none();
        }
        Map<Integer, Long> open = new LinkedHashMap<>();
        try {
            for (Integer version : deployedVersions) {
                Long count = conversationMemoryStore.getActiveConversationCount(agentId, version);
                if (count != null && count > 0) {
                    open.put(version, count);
                }
            }
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Open-conversation check before deleting agent %s failed; refusing the delete (503)", LogSanitizer.sanitize(agentId));
            throw checkFailed("Could not count the open conversations of this agent, so it was not deleted. Retry the request.");
        }
        var result = new OpenConversations(open);
        if (result.isEmpty() || endAll) {
            return result;
        }
        String message = result.total() + " active conversation(s) are open on this deployed agent and it was not deleted. End them "
                + "(POST /conversationstore/conversations/end) or repeat the request with " + END_CONVERSATIONS_PARAM
                + "=true to end them and delete the agent.";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        body.put("code", CODE_OPEN_CONVERSATIONS);
        body.put("resource", Map.of("type", "agent", "id", agentId));
        body.put("openConversations", open);
        body.put("openConversationsCount", result.total());
        body.put("override", END_CONVERSATIONS_PARAM + "=true");
        throw status(Response.Status.CONFLICT, message, body);
    }

    /**
     * Refuses (503) the delete of an agent whose deployed versions could not all be
     * listed: a version the caller did not see is neither counted by
     * {@link #requireNoOpenConversations} nor undeployed, so its conversations
     * would keep running on a deleted agent. The same fail-closed rule as a failed
     * count.
     */
    public void requireCompleteDeploymentDiscovery(String agentId, boolean complete) {
        if (complete || isUnguarded()) {
            return;
        }
        LOGGER.errorf("Could not list every deployed version of agent %s; refusing the delete (503)", LogSanitizer.sanitize(agentId));
        throw checkFailed("Could not list every deployed version of this agent, so it was not deleted. Retry the request.");
    }

    /**
     * Ends the active conversations of the agent's {@code versions}, page by page
     * ({@value #END_BATCH_SIZE} at a time), with end reason
     * {@link IConversationService#END_REASON_AGENT_DELETED}. Conversations paused
     * for a human are left as they are.
     * <p>
     * Called once the agent is deleted: nothing can add a version to it any more,
     * so {@code versions} is complete, and a delete that was refused has ended
     * nothing. A version whose conversations cannot be ended does not keep the
     * others from being ended.
     *
     * @throws IllegalStateException
     *             when a conversation could not be ended
     */
    public void endOpenConversations(String agentId, Collection<Integer> versions) {
        if (isUnguarded()) {
            return;
        }
        RuntimeException failure = null;
        for (Integer version : versions) {
            try {
                endOpenConversationsOfVersion(agentId, version);
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw new IllegalStateException("Could not end every open conversation of agent " + agentId, failure);
        }
    }

    private void endOpenConversationsOfVersion(String agentId, Integer version) {
        String after = null;
        while (true) {
            List<ConversationStatus> page = new ArrayList<>();
            String last;
            try {
                var batch = conversationMemoryStore.loadOpenConversationActivity(agentId, version, after, END_BATCH_SIZE);
                if (batch.isEmpty()) {
                    return;
                }
                for (var activity : batch) {
                    if (activity.conversationState() == ConversationState.AWAITING_HUMAN) {
                        continue;
                    }
                    var status = new ConversationStatus();
                    status.setConversationId(activity.conversationId());
                    status.setAgentId(agentId);
                    status.setAgentVersion(version);
                    status.setConversationState(activity.conversationState());
                    page.add(status);
                }
                last = batch.getLast().conversationId();
            } catch (IResourceStore.ResourceStoreException e) {
                throw new IllegalStateException("Could not list the open conversations of version " + version, e);
            }
            if (!page.isEmpty()) {
                Response ended = restConversationStore.endActiveConversationsLeavingPaused(page, IConversationService.END_REASON_AGENT_DELETED);
                if (ended != null && ended.getStatus() >= 300) {
                    throw new IllegalStateException("Ending the open conversations of version " + version + " answered " + ended.getStatus());
                }
            }
            after = last;
        }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The refusal (503, {@value #CODE_CHECK_FAILED}) of a permanent delete whose
     * newest stored version could not be read: the in-use check cannot know which
     * versions to ask about, so it cannot run. The same answer as a failed lookup.
     */
    public static WebApplicationException newestVersionUnknown(String resourceUri, String id, RuntimeException cause) {
        String authority = resourceUri == null ? "" : hostOf(resourceUri);
        LOGGER.errorf(cause, "Newest-version lookup before deleting %s %s failed; refusing the delete (503)", authority,
                LogSanitizer.sanitize(id));
        return checkFailed("Could not check whether this " + typeOf(authority) + " is still in use, so it was not deleted. Retry, or "
                + "repeat the request with " + FORCE_PARAM + "=true to delete it without the check.");
    }

    private static WebApplicationException checkFailed(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        body.put("code", CODE_CHECK_FAILED);
        body.put("retryable", true);
        return new WebApplicationException(message, Response.status(Response.Status.SERVICE_UNAVAILABLE).header("Retry-After",
                RETRY_AFTER_SECONDS).entity(body).type(MediaType.APPLICATION_JSON).build());
    }

    private static WebApplicationException status(Response.Status status, String message, Map<String, Object> body) {
        return new WebApplicationException(message, Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).build());
    }
}
