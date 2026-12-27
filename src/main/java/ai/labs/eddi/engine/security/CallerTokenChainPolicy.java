/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.utils.RestUtilities;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.ws.rs.ForbiddenException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.function.Predicate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Decides who may <em>assemble</em> a configuration that releases
 * {@code ${caller:token}}, and refuses the release when an author did not.
 * <p>
 * <b>Why {@link CallerTokenAuthorPolicy} is not enough on its own.</b> It
 * checks the document that holds the reference — an httpcalls, mcpcalls or LLM
 * configuration — when it is saved. But that document only runs inside a
 * workflow, and a workflow inside an agent, and nothing checked who wrote
 * those. An editor could not save {@code Authorization: Bearer ${caller:token}}
 * themselves, but could write a workflow whose httpcalls step points at one an
 * administrator saved, put a second step after it that sends the response
 * somewhere they control, and wrap both in an agent. The first administrator to
 * chat with that agent ran the administrator's call with their own token and
 * handed its answer to the editor. The token belongs to whoever chats, so
 * whoever decides <em>what runs around it</em> has to be vouched for as well.
 * <p>
 * Two checks, because one of them is not enough either:
 * <ul>
 * <li><b>When a workflow or an agent is written</b>
 * ({@link #requireMayAssembleWorkflow}, {@link #requireMayAssembleAgent}),
 * called by {@code WorkflowStore} and {@code AgentStore} on every create and
 * update. That is below every path that writes one — REST create, update,
 * duplicate and re-point, the agent cascade, setup-api, import, sync, the
 * upgrade executor, MCP admin tools — so none of them can be forgotten. A
 * caller without an author role may not write a workflow that references a
 * configuration containing {@code ${caller:token}}, nor an agent one of whose
 * workflows does. There is no exemption for references the stored version
 * already had: a new version is a new assembly, and adding a step next to an
 * administrator's call is exactly the attack.</li>
 * <li><b>When the token is released</b> ({@link #requireAuthorAssembled}), from
 * {@code CallerIdentityResolver}. Each agent and workflow version records
 * whether an author wrote it ({@code callerTokenAuthor}, set by the store from
 * the request's identity and never from the body). The token is released only
 * when both the running agent version and the workflow version whose task is
 * running carry that mark. This is what stops a chain saved before the
 * write-time check existed: it carries no mark, so it releases nothing until an
 * author saves it again — unless {@link #GRANDFATHER_PROPERTY} accepts such
 * versions. Every version an author or anyone else <em>saves</em> since carries
 * {@code true} or {@code false}, so that switch can never vouch for an edit
 * made after the upgrade. {@link CallerTokenChainStartupCheck} names the
 * affected agents at startup.</li>
 * </ul>
 * <b>A write that only re-points references vouches for nothing.</b> The agent
 * cascade ({@code POST /agentstore/agents/{id}/cascade}, MCP
 * {@code apply_agent_changes}) writes a new workflow and agent version in which
 * only version pointers moved, and a signing-key rotation writes an agent
 * version in which only the key did. Whoever runs one has not looked at what
 * the chain runs, so such a version carries the mark of the version it replaces
 * and can never raise it ({@link #workflowMark}, {@link #agentMark}): an
 * author's cascade over an editor's chain stays {@code false}, over a
 * pre-upgrade chain stays unmarked, and over an author's chain stays
 * {@code true}. Vouching for a chain takes a save of the workflow and of the
 * agent themselves.
 * <p>
 * <b>"Last written by"</b> therefore means the writer of the exact version that
 * runs. Versions are immutable and references pin versions, so the mark of a
 * version is fixed when it is written: an editor's later version of the same
 * agent or workflow is a different version, with its own (false) mark, and an
 * author's agent that keeps pinning an older workflow version keeps whatever
 * that version was written with.
 * <p>
 * Inactive when {@code authorization.enabled=false}, like
 * {@link CallerTokenAuthorPolicy}.
 */
@ApplicationScoped
public class CallerTokenChainPolicy {

    private static final Logger LOGGER = Logger.getLogger(CallerTokenChainPolicy.class);

    /**
     * Referenced types that are not configuration of this workflow: a step naming
     * an agent or a group talks to it, and that agent runs its own chain, which is
     * checked when it releases a token itself.
     */
    private static final Set<String> SEPARATE_CHAIN_TYPES = Set.of("ai.labs.agent", "ai.labs.group");

    /**
     * Counts a version saved before 6.8 (one without a mark) as written by an
     * author. See {@link #grandfatherPreUpgradeVersions}.
     */
    public static final String GRANDFATHER_PROPERTY = "eddi.caller-identity.grandfather-pre-upgrade-versions";

    /** What a release decision says, for the cache. */
    private record Verdict(boolean allowed, String reason, Map<String, String> variables) {

        Verdict(boolean allowed, String reason) {
            this(allowed, reason, Map.of());
        }
    }

    private final CallerTokenAuthorPolicy authorPolicy;
    private final Provider<IResourceClientLibrary> resourceClientLibrary;
    private final Provider<IWorkflowStore> workflowStore;
    private final Provider<IAgentStore> agentStore;

    /**
     * Release verdicts per agent version and workflow version. A version is
     * immutable, so are the versions it pins and the mark each carries: a re-save
     * is a new version and so a new key, and {@link #GRANDFATHER_PROPERTY} is read
     * once at startup. The expiry bounds memory, and how long a refusal caused by a
     * configuration that could not be read (which fails closed) is remembered.
     */
    private final Cache<ExecutingChain, Verdict> verdicts = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10)).build();

    /**
     * Verdicts of {@link #requireAuthorAssembledForConnection}, per agent version
     * and workflow version, kept apart from {@link #verdicts}: the two rules read
     * the agent's other workflows differently, and a chain may pass one and not the
     * other. A verdict names no connection; the name is added when it is thrown. An
     * allowing one lists the {@code ${vars:…}} references of the workflows no
     * author saved, each with its workflow: what they stand for can change at any
     * time and is never cached here ({@link #connectionVerdict}).
     */
    private final Cache<ExecutingChain, Verdict> connectionVerdicts = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10)).build();

    /**
     * Whether a version with <em>no</em> mark counts as written by an author.
     * <p>
     * Every version a store writes from 6.8 on carries {@code true} or
     * {@code false}, so "no mark" means exactly "saved before the upgrade" — this
     * can never vouch for a later edit, whenever it is switched on. Off by default,
     * because nothing recorded who saved those versions, and an editor may have.
     */
    private final boolean grandfatherPreUpgradeVersions;

    /**
     * As the injected constructor, with versions saved before the upgrade refused.
     */
    public CallerTokenChainPolicy(CallerTokenAuthorPolicy authorPolicy, Provider<IResourceClientLibrary> resourceClientLibrary,
            Provider<IWorkflowStore> workflowStore, Provider<IAgentStore> agentStore) {
        this(authorPolicy, resourceClientLibrary, workflowStore, agentStore, false);
    }

    @Inject
    public CallerTokenChainPolicy(CallerTokenAuthorPolicy authorPolicy, Provider<IResourceClientLibrary> resourceClientLibrary,
            Provider<IWorkflowStore> workflowStore, Provider<IAgentStore> agentStore,
            @ConfigProperty(name = GRANDFATHER_PROPERTY, defaultValue = "false") boolean grandfatherPreUpgradeVersions) {
        this.authorPolicy = authorPolicy;
        this.resourceClientLibrary = resourceClientLibrary;
        this.workflowStore = workflowStore;
        this.agentStore = agentStore;
        this.grandfatherPreUpgradeVersions = grandfatherPreUpgradeVersions;
    }

    /**
     * Whether the policy applies at all; see
     * {@link CallerTokenAuthorPolicy#isActive()}.
     */
    public boolean isActive() {
        return authorPolicy.isActive();
    }

    /**
     * The mark a version saved now carries: {@code TRUE} when the writer holds an
     * author role, {@code FALSE} otherwise — never absent, so that an absent mark
     * keeps meaning "saved before the upgrade" ({@link #GRANDFATHER_PROPERTY}).
     */
    public Boolean authorMark() {
        return authorPolicy.callerMayAuthor();
    }

    /**
     * Where the write in progress came from, to recognise the agent cascade.
     * Field-injected so the constructors keep their shape; null in a policy built
     * by hand, where no write is a cascade.
     */
    @Inject
    ConfigChangeContext changeContext;

    /**
     * Whether the write in progress is one of the agent cascade's: a new version in
     * which only reference versions moved. The cascade binds
     * {@link ChangeOrigin#CASCADE} around its writes, and its loopback requests
     * carry that origin in the signed change-context header — an origin a client
     * cannot claim, though claiming it could only ever lower a mark.
     */
    private boolean isCascadeWrite() {
        if (changeContext == null) {
            return false;
        }
        try {
            ChangeContext current = changeContext.current();
            return current != null && current.origin() == ChangeOrigin.CASCADE;
        } catch (RuntimeException e) {
            LOGGER.debugf("No change context to tell a cascade write by: %s", sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * The mark of a cascade's version, which replaces {@code previous} without
     * assembling anything: {@code previous}'s when the writer holds an author role
     * — true, false or absent, so a pre-upgrade version stays one for
     * {@link #GRANDFATHER_PROPERTY} to judge — and {@code FALSE} otherwise. It is
     * never higher than {@code previous}'s. A cascade replaces a version, so one
     * without a previous version is not what it says it is and gets {@code FALSE}.
     */
    private Boolean carriedMark(boolean hasPrevious, Boolean previousMark) {
        return hasPrevious && authorPolicy.callerMayAuthor() ? previousMark : Boolean.FALSE;
    }

    /**
     * The mark for a new workflow version replacing {@code previous} ({@code null}
     * for a create): the writer's ({@link #authorMark()}), except that a cascade's
     * version carries {@code previous}'s forward ({@link #carriedMark}), and
     * {@code false} when there is none. A cascade moves a step to another version
     * of its configuration and nothing else, so an author running one over a
     * workflow an editor assembled, or one saved before the upgrade, must not turn
     * it into an author's.
     */
    public Boolean workflowMark(WorkflowConfiguration previous) {
        if (isCascadeWrite()) {
            return carriedMark(previous != null, previous == null ? null : previous.getCallerTokenAuthor());
        }
        return authorMark();
    }

    /**
     * Agent fields that are not part of what the agent runs: the signing identity
     * (changed only by the admin-only signing-key endpoints) and the two fields the
     * store assigns on every write.
     */
    private static final Set<String> NON_ASSEMBLY_AGENT_FIELDS = Set.of("identity", "compatibilityGeneration", "callerTokenAuthor", "savedBy");

    /**
     * The fields the stores assign on every write, which say who wrote a version
     * and not what it runs.
     */
    private static final Set<String> WRITER_FIELDS = Set.of("callerTokenAuthor", "savedBy");

    /**
     * Makes the token a version's writer is recorded as. Field-injected and looked
     * up lazily so the constructors keep their shape; unresolvable in a policy
     * built by hand, where no writer is recorded.
     */
    @Inject
    Instance<GdprPseudonymizer> pseudonymizer;

    /**
     * The token {@code userId} is recorded and compared as: a keyed, one-way token
     * (the deployment's erasure token, {@link GdprPseudonymizer#stableTokenFor}),
     * never the id itself, so that stored versions and exports hold no user id and
     * an erasure has nothing to rewrite. {@code null} when there is no user, or the
     * token cannot be made — nobody is then recorded, and nobody matches.
     */
    String writerToken(String userId) {
        if (userId == null || userId.isBlank() || pseudonymizer == null) {
            return null;
        }
        try {
            if (!pseudonymizer.isResolvable()) {
                return null;
            }
            String token = pseudonymizer.get().stableTokenFor(userId);
            // The token's own hex part: its prefix says "erased", which a writer is not.
            return token == null || token.isBlank() ? null : token.substring(token.lastIndexOf(':') + 1);
        } catch (RuntimeException e) {
            LOGGER.debugf("No writer token could be made (%s); the version records no writer", sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Who is writing now, as a {@linkplain #writerToken token}: {@code null} when
     * nobody is signed in.
     */
    public String saver() {
        return writerToken(authorPolicy.callerUserId());
    }

    /**
     * The writer of a version the agent cascade writes over
     * {@code previousWriter}'s. A cascade moves reference versions and nothing
     * else: whoever runs one has not looked at what the version assembles, so it
     * does not become theirs. It stays the previous writer's when that is the
     * caller (their own change, further down), and has no writer otherwise. Like
     * the mark ({@link #carriedMark}), it is never more than what {@code previous}
     * had.
     */
    private String carriedWriter(String previousWriter) {
        String caller = saver();
        return caller != null && caller.equals(previousWriter) ? caller : null;
    }

    /**
     * Who wrote the workflow version replacing {@code previous} ({@code null} for a
     * create): the caller, except in a cascade ({@link #carriedWriter}).
     */
    public String workflowSaver(WorkflowConfiguration previous) {
        return isCascadeWrite() ? carriedWriter(previous == null ? null : previous.getSavedBy()) : saver();
    }

    /**
     * Who wrote the agent version replacing {@code previous}: the caller, except
     * that a version differing only in its signing identity keeps
     * {@code previous}'s writer, as it keeps its mark ({@link #agentMark}) — a
     * rotated key assembles nothing. A cascade's version keeps its writer only when
     * that is the caller ({@link #carriedWriter}).
     */
    public String agentSaver(AgentConfiguration previous, AgentConfiguration next) {
        if (previous != null && next != null
                && !Objects.equals(authorPolicy.treeWithout(previous.getIdentity(), Set.of()),
                        authorPolicy.treeWithout(next.getIdentity(), Set.of()))) {
            Object before = authorPolicy.treeWithout(previous, NON_ASSEMBLY_AGENT_FIELDS);
            Object after = authorPolicy.treeWithout(next, NON_ASSEMBLY_AGENT_FIELDS);
            if (before != null && before.equals(after)) {
                return previous.getSavedBy();
            }
        }
        return isCascadeWrite() ? carriedWriter(previous == null ? null : previous.getSavedBy()) : saver();
    }

    /**
     * The mark for a new agent version replacing {@code previous}.
     * <p>
     * Normally the writer's ({@link #authorMark()}). The first exception is an
     * engine-owned rewrite: a version that differs from {@code previous}
     * <em>only</em> in its signing identity — a key generated or revoked — carries
     * {@code previous}'s mark, or its absence, forward. Rotating a key assembles
     * nothing, so it must neither vouch for content the administrator did not look
     * at (minting {@code true} over an editor's or a pre-upgrade version) nor
     * withdraw an author's vouching. The second is the agent cascade, which only
     * moves the agent to other versions of its workflows: its version carries
     * {@code previous}'s mark forward too, and {@code false} when the writer is no
     * author ({@link #carriedMark}). A save that changes nothing at all is neither:
     * it is how an author re-marks a version, so it takes the writer's mark.
     */
    public Boolean agentMark(AgentConfiguration previous, AgentConfiguration next) {
        // Compared as JSON, not with equals(): two reads of one stored identity are two
        // objects, and a re-save that keeps it must still count as a re-save.
        if (previous != null && next != null
                && !Objects.equals(authorPolicy.treeWithout(previous.getIdentity(), Set.of()),
                        authorPolicy.treeWithout(next.getIdentity(), Set.of()))) {
            Object before = authorPolicy.treeWithout(previous, NON_ASSEMBLY_AGENT_FIELDS);
            Object after = authorPolicy.treeWithout(next, NON_ASSEMBLY_AGENT_FIELDS);
            if (before != null && before.equals(after)) {
                return previous.getCallerTokenAuthor();
            }
        }
        if (isCascadeWrite()) {
            return carriedMark(previous != null, previous == null ? null : previous.getCallerTokenAuthor());
        }
        return authorMark();
    }

    /**
     * Whether a version carrying {@code mark} counts as written by an author.
     */
    boolean isAuthorWritten(Boolean mark) {
        return Boolean.TRUE.equals(mark) || (mark == null && grandfatherPreUpgradeVersions);
    }

    /**
     * Whether {@code agent} runs a configuration containing {@code ${caller:token}}
     * from a chain that may not release it — the agents the startup warning names.
     * A workflow that cannot be read is skipped.
     */
    public boolean releasesNoCallerToken(AgentConfiguration agent) {
        if (!authorPolicy.isActive() || agent == null || agent.getWorkflows() == null) {
            return false;
        }
        for (URI workflowUri : agent.getWorkflows()) {
            WorkflowConfiguration workflow = readWorkflow(workflowUri);
            if (workflow != null && firstCallerTokenReference(workflow) != null
                    && (!isAuthorWritten(agent.getCallerTokenAuthor()) || !isAuthorWritten(workflow.getCallerTokenAuthor()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuses to store {@code workflow} when it references a configuration that
     * contains {@code ${caller:token}} and the caller holds no author role.
     *
     * @throws jakarta.ws.rs.ForbiddenException
     *             403 naming the configuration and the policy
     */
    public void requireMayAssembleWorkflow(WorkflowConfiguration workflow) {
        if (!authorPolicy.isActive() || authorPolicy.callerMayAuthor()) {
            return;
        }
        URI reached = firstCallerTokenReference(workflow);
        if (reached != null) {
            throw refusal("This workflow runs " + reached + ", which contains ${caller:token}");
        }
    }

    /**
     * Refuses to store {@code agent} when one of its workflows references a
     * configuration that contains {@code ${caller:token}} and the caller holds no
     * author role. A workflow that cannot be read is skipped: the agent store
     * reports a missing workflow itself, and the engine cannot run one either.
     *
     * @throws jakarta.ws.rs.ForbiddenException
     *             403 naming the workflow, the configuration and the policy
     */
    public void requireMayAssembleAgent(AgentConfiguration agent) {
        if (!authorPolicy.isActive() || authorPolicy.callerMayAuthor() || agent == null || agent.getWorkflows() == null) {
            return;
        }
        for (URI workflowUri : agent.getWorkflows()) {
            WorkflowConfiguration workflow = readWorkflow(workflowUri);
            URI reached = workflow == null ? null : firstCallerTokenReference(workflow);
            if (reached != null) {
                throw refusal("This agent runs workflow " + withoutQuery(workflowUri) + ", which runs " + reached
                        + ", which contains ${caller:token}");
            }
        }
    }

    /**
     * Groups, for the group rules below. Field-injected so the constructors keep
     * their shape; null in a policy built by hand, where groups are not judged.
     */
    @Inject
    Provider<IAgentGroupStore> groupStore;

    /**
     * Why a turn has no credentials when they were withheld, for every failure that
     * would otherwise blame the calling system: a {@code ${caller:token}} call, a
     * {@code CALLER_SUPPLIED} connection, an EDDI tool that calls EDDI back (A-d3).
     * Completes a sentence that starts with what needed the credential.
     */
    public static final String WITHHELD_EXPLANATION = "the caller's credentials (bearer token and connection credentials) are withheld "
            + "from this turn: it runs in a group, or for an agent called by another agent, that no author ("
            + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + ") assembled. An author re-saves that group or calling agent; a group "
            + "also needs every agent it seats, in each deployed version, saved by an author, and a discussion that was already "
            + "running keeps the group version it started with.";

    /**
     * Deployed agents, to judge a group seat by every version that can take its
     * turn and not only by the stored current one. Field-injected like
     * {@link #groupStore}; null in a policy built by hand, where only the current
     * version is judged.
     */
    @Inject
    Provider<IAgentFactory> agentFactory;

    /** How deep nested groups are followed when a group is saved. */
    private static final int MAX_GROUP_NESTING = 8;

    /**
     * Refuses to store {@code group} when one of the agents it seats (a member, its
     * moderator, an enabled facilitator) runs a configuration containing
     * {@code ${caller:token}}, or a member is a group with such a seat, and the
     * caller holds no author role.
     * <p>
     * A group decides where its members' answers go: the moderator and every later
     * speaker read the transcript. So an editor's group around an administrator's
     * caller-token agent sends what that agent fetched with the next
     * administrator's token wherever the editor's other members forward it. The
     * release-time half of this rule is {@link #discussionReleasesCallerTokens}.
     *
     * @throws jakarta.ws.rs.ForbiddenException
     *             403 naming the member and the policy
     */
    public void requireMayAssembleGroup(AgentGroupConfiguration group) {
        if (!authorPolicy.isActive() || authorPolicy.callerMayAuthor() || group == null) {
            return;
        }
        String reached = firstCallerTokenMember(group, new HashSet<>(), 0);
        if (reached != null) {
            throw refusal("This group's member " + reached + " runs a configuration containing ${caller:token}");
        }
    }

    /**
     * The agents {@code group} seats: its moderator, its facilitator when one is
     * enabled, and its {@code AGENT} members. A facilitator that is switched off is
     * never consulted ({@code FacilitatorEngine.checkpoint} returns at once), so it
     * holds no seat. One list for the save-time and the release-time rule, so the
     * two cannot disagree about who sits in a group.
     */
    static List<String> seatedAgentIds(AgentGroupConfiguration group) {
        List<String> agentIds = new ArrayList<>();
        if (group.getModeratorAgentId() != null && !group.getModeratorAgentId().isBlank()) {
            agentIds.add(group.getModeratorAgentId());
        }
        AgentGroupConfiguration.FacilitatorConfig facilitator = group.getFacilitator();
        if (facilitator != null && facilitator.enabled() && facilitator.agentId() != null && !facilitator.agentId().isBlank()) {
            agentIds.add(facilitator.agentId());
        }
        agentIds.addAll(memberIds(group, AgentGroupConfiguration.MemberType.AGENT));
        return agentIds;
    }

    /** The ids of {@code group}'s members of one type, in order. */
    private static List<String> memberIds(AgentGroupConfiguration group, AgentGroupConfiguration.MemberType type) {
        List<String> ids = new ArrayList<>();
        for (AgentGroupConfiguration.GroupMember member : group.getMembers() == null
                ? List.<AgentGroupConfiguration.GroupMember>of()
                : group.getMembers()) {
            if (member != null && member.agentId() != null && member.memberType() == type) {
                ids.add(member.agentId());
            }
        }
        return ids;
    }

    private String firstCallerTokenMember(AgentGroupConfiguration group, Set<String> visitedGroups, int depth) {
        for (String agentId : seatedAgentIds(group)) {
            AgentConfiguration agent = readCurrentAgent(agentId);
            if (agent != null && runsCallerToken(agent)) {
                return "agent " + agentId;
            }
        }
        if (groupStore == null || depth >= MAX_GROUP_NESTING) {
            return null;
        }
        for (String groupId : memberIds(group, AgentGroupConfiguration.MemberType.GROUP)) {
            if (!visitedGroups.add(groupId)) {
                continue;
            }
            AgentGroupConfiguration nested = readCurrentGroup(groupId);
            String reached = nested == null ? null : firstCallerTokenMember(nested, visitedGroups, depth + 1);
            if (reached != null) {
                return "group " + groupId + " (through its " + reached + ")";
            }
        }
        return null;
    }

    /**
     * Whether a turn of group {@code groupId} that runs <em>outside</em> a
     * discussion leg may carry the chatting user's credentials: a follow-up, or a
     * decision on a member's pause while no leg runs. Such a turn executes no group
     * configuration of its own, and the next leg loads the current version, so the
     * group is judged by its current version and that version's seats. {@code true}
     * when the policy is inactive and when there is no group store (a policy built
     * by hand). A group that cannot be found, and a store failure, answer
     * {@code false}.
     * <p>
     * A turn <em>inside</em> a running leg is judged by
     * {@link #discussionReleasesCallerTokens} instead: a leg keeps executing the
     * configuration it loaded when it started, whatever was saved since.
     */
    public boolean groupReleasesCallerTokens(String groupId) {
        return groupReleasesCallerTokens(groupId, List.of());
    }

    /**
     * {@link #groupReleasesCallerTokens(String)}, and strict about who else sits in
     * the discussion: a group names its members by id, not by version, so an
     * author's group would otherwise vouch for whatever an editor's member agent
     * becomes after the group was saved — and that member reads every transcript.
     * So the group's current version, every agent it seats
     * ({@link #seatedAgentIds}), every nested group with its own seats, and the
     * agents that joined this discussion at runtime ({@code runtimeAgentIds}) must
     * all be author-written: a group by its current version, an agent by its
     * current version and by every deployed version, since the one that speaks is a
     * deployed one (see {@link #collectAgentBlockers}).
     */
    public boolean groupReleasesCallerTokens(String groupId, Collection<String> runtimeAgentIds) {
        return releases(groupId, null, false, runtimeAgentIds);
    }

    /**
     * Whether a member turn of a running discussion leg may carry the chatting
     * user's credentials.
     * <p>
     * A leg executes the group configuration it loaded when it started
     * ({@code governing}): its phases, its input templates and its seats, whatever
     * version was saved since. So <em>that</em> configuration must be
     * author-written, with every agent it seats — judging only the current version
     * let an author's later save vouch for a discussion still running a version no
     * author wrote. The current version and its seats are judged as well
     * ({@link #groupReleasesCallerTokens(String, Collection)}): it is what the
     * discussion's later legs and follow-ups run, and a group that was deleted
     * while its discussion runs must release nothing.
     * <p>
     * {@code false} when {@code governing} is {@code null}: which configuration the
     * turn executes cannot be established, so nothing vouches for it.
     *
     * @param governing
     *            the configuration the leg executes, as the group store returned it
     *            (its {@code callerTokenAuthor} is the store's, never a client's)
     */
    public boolean discussionReleasesCallerTokens(String groupId, AgentGroupConfiguration governing, Collection<String> runtimeAgentIds) {
        return releases(groupId, governing, true, runtimeAgentIds);
    }

    private boolean releases(String groupId, AgentGroupConfiguration governing, boolean inDiscussion, Collection<String> runtimeAgentIds) {
        if (!authorPolicy.isActive() || groupStore == null) {
            return true;
        }
        if (groupId == null || groupId.isBlank() || (inDiscussion && governing == null)) {
            return false;
        }
        try {
            return withholdingBlockers(groupId, governing, runtimeAgentIds, true).isEmpty();
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read group %s to decide whether its members carry the caller's credentials: %s", sanitize(groupId),
                    sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * What keeps group {@code groupId} from releasing the chatting user's
     * credentials to its member turns, judged by its current version: the group
     * itself, a nested group, or an agent it seats — named with the version that
     * blocks, so an operator can tell a deployed older version of a seat from its
     * current one. Empty when the group releases them (and when the policy is
     * inactive). For the startup warning ({@link CallerTokenChainStartupCheck});
     * the release decision itself stops at the first blocker.
     */
    public List<String> groupWithholdingBlockers(String groupId) {
        if (!authorPolicy.isActive() || groupStore == null || groupId == null || groupId.isBlank()) {
            return List.of();
        }
        try {
            return withholdingBlockers(groupId, null, List.of(), false);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read group %s to say what withholds the caller's credentials from its members: %s", sanitize(groupId),
                    sanitize(e.getMessage()));
            return List.of("it could not be checked");
        }
    }

    /**
     * @param governing
     *            the configuration a running leg executes, judged in addition to
     *            the current version; {@code null} outside a leg
     * @param firstOnly
     *            stop at the first blocker (a release decision needs no more)
     */
    private List<String> withholdingBlockers(String groupId, AgentGroupConfiguration governing, Collection<String> runtimeAgentIds,
                                             boolean firstOnly) {
        List<String> blockers = new ArrayList<>();
        AgentGroupConfiguration current = readCurrentGroup(groupId);
        if (current == null) {
            blockers.add("group " + groupId + " cannot be found");
            return blockers;
        }
        // Shared by both walks: a nested group or an agent that was judged for the
        // current version is not read again for the governing one.
        Set<String> visitedGroups = new HashSet<>(Set.of(groupId));
        Set<String> judgedAgents = new HashSet<>();
        collectGroupBlockers("group " + groupId + " (current version)", current, visitedGroups, judgedAgents, 0, blockers, firstOnly);
        if (governing != null && !(firstOnly && !blockers.isEmpty())) {
            collectGroupBlockers("group " + groupId + " (the version this discussion runs)", governing, visitedGroups, judgedAgents, 0,
                    blockers, firstOnly);
        }
        for (String agentId : runtimeAgentIds == null ? List.<String>of() : runtimeAgentIds) {
            if (firstOnly && !blockers.isEmpty()) {
                break;
            }
            collectAgentBlockers(agentId, judgedAgents, blockers, firstOnly);
        }
        return blockers;
    }

    private void collectGroupBlockers(String label, AgentGroupConfiguration group, Set<String> visitedGroups, Set<String> judgedAgents,
                                      int depth, List<String> blockers, boolean firstOnly) {
        if (!isAuthorWritten(group.getCallerTokenAuthor())) {
            blockers.add(label + " " + savedHow(group.getCallerTokenAuthor()));
            if (firstOnly) {
                return;
            }
        }
        for (String nestedId : memberIds(group, AgentGroupConfiguration.MemberType.GROUP)) {
            if (depth >= MAX_GROUP_NESTING) {
                blockers.add(label + " nests groups more than " + MAX_GROUP_NESTING + " deep");
                return;
            }
            if (!visitedGroups.add(nestedId)) {
                continue;
            }
            AgentGroupConfiguration nested = readCurrentGroup(nestedId);
            if (nested == null) {
                blockers.add("nested group " + nestedId + " cannot be found");
            } else {
                collectGroupBlockers("nested group " + nestedId + " (current version)", nested, visitedGroups, judgedAgents, depth + 1,
                        blockers, firstOnly);
            }
            if (firstOnly && !blockers.isEmpty()) {
                return;
            }
        }
        for (String agentId : seatedAgentIds(group)) {
            collectAgentBlockers(agentId, judgedAgents, blockers, firstOnly);
            if (firstOnly && !blockers.isEmpty()) {
                return;
            }
        }
    }

    /**
     * Adds what keeps {@code agentId} from counting as author-written: its current
     * version, and every deployed version of it.
     * <p>
     * The member that speaks is a deployed version (the latest READY one for a new
     * member conversation, the conversation's own for one that continues), and an
     * editor can deploy their older version again after an administrator saved a
     * clean one. Judging the stored current version alone let that older version
     * read a transcript the administrator's token had produced (A-d2). Every
     * environment counts, and a deployed version that cannot be read is not
     * author-written. An agent with neither a current nor a deployed version cannot
     * take a turn. An agent already in {@code judgedAgents} is not judged again.
     */
    private void collectAgentBlockers(String agentId, Set<String> judgedAgents, List<String> blockers, boolean firstOnly) {
        if (agentId == null || agentId.isBlank() || !judgedAgents.add(agentId)) {
            return;
        }
        AgentConfiguration agent = readCurrentAgent(agentId);
        if (agent != null && !isAuthorWritten(agent.getCallerTokenAuthor())) {
            blockers.add("agent " + agentId + " (current version) " + savedHow(agent.getCallerTokenAuthor()));
            if (firstOnly) {
                return;
            }
        }
        for (Integer version : new TreeSet<>(deployedVersions(agentId))) {
            AgentConfiguration deployed = readAgentVersion(agentId, version);
            if (deployed == null) {
                blockers.add("agent " + agentId + " version " + version + " (deployed) cannot be read");
            } else if (!isAuthorWritten(deployed.getCallerTokenAuthor())) {
                blockers.add("agent " + agentId + " version " + version + " (deployed) " + savedHow(deployed.getCallerTokenAuthor()));
            }
            if (firstOnly && !blockers.isEmpty()) {
                return;
            }
        }
    }

    /** How a version that is not author-written was saved, for a blocker. */
    private static String savedHow(Boolean mark) {
        return mark == null ? "was saved before the upgrade" : "was saved without an author role";
    }

    /**
     * Every version of {@code agentId} deployed in any environment, whatever its
     * status.
     */
    private Set<Integer> deployedVersions(String agentId) {
        Set<Integer> versions = new HashSet<>();
        if (agentFactory == null) {
            return versions;
        }
        for (Deployment.Environment environment : Deployment.Environment.values()) {
            List<IAgent> deployed;
            try {
                deployed = agentFactory.get().getAllDeployedAgents(environment);
            } catch (ServiceException e) {
                throw new IllegalStateException("Could not list the deployed versions of agent " + agentId, e);
            }
            for (IAgent agent : deployed == null ? List.<IAgent>of() : deployed) {
                if (agent != null && agentId.equals(agent.getAgentId()) && agent.getAgentVersion() != null) {
                    versions.add(agent.getAgentVersion());
                }
            }
        }
        return versions;
    }

    private AgentConfiguration readAgentVersion(String agentId, int version) {
        try {
            return agentStore.get().read(agentId, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Could not read agent " + agentId + " version " + version + " to check it for ${caller:token}", e);
        }
    }

    /**
     * The identity a conversation turn starting <em>now, on this thread</em> should
     * carry. Without credentials when it is started from inside another agent's
     * pipeline (an agent calling an agent) and that pipeline's chain was not
     * assembled by an author, judged both as for {@code ${caller:token}} and as for
     * a connection: the calling agent decides where the called agent's answer goes,
     * exactly as a group does. "Without credentials" also marks the identity
     * ({@link CallerIdentity#credentialsWithheld()}), which the connection resolver
     * reads before it uses a per-user account in the inner turn.
     */
    public CallerIdentity forNestedTurn(CallerIdentity identity) {
        // An identity that carries no credential is judged too: the mark it gets is
        // what stops the inner turn from using the person's linked accounts, which
        // are looked up by who they are, not by anything this identity holds.
        return identity != null && outerChainWithholds() ? identity.withoutCredentials() : identity;
    }

    /**
     * Whether a turn starting <em>now, on this thread</em> is started from inside
     * an agent's pipeline that no author assembled; {@link #forNestedTurn} says
     * what is judged. Asked apart from the identity, because a turn without a
     * caller has none to carry the mark.
     */
    public boolean outerChainWithholds() {
        ExecutingChain outer = authorPolicy.isActive() ? CallerIdentityContext.currentExecutingChain() : null;
        if (outer == null) {
            return false;
        }
        try {
            // Both rules: the inner turn may use the caller's token and the person's
            // linked accounts, so the calling chain has to be one that may use either.
            return !(outer.isComplete() && verdicts.get(outer, this::decide).allowed()
                    && connectionVerdict(outer).allowed());
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Whether a turn or discussion starting now, on this thread, runs without the
     * person's credentials and linked accounts, whether or not it has a caller:
     * they are withheld on this thread, or {@link #outerChainWithholds()}.
     *
     * @param policy
     *            {@code null} in services built by hand, which judge no chain
     */
    public static boolean withholdsHere(CallerTokenChainPolicy policy) {
        return CallerIdentityContext.isCredentialsWithheld() || policy != null && policy.outerChainWithholds();
    }

    /**
     * Step key: the step's turn ran with credentials withheld. Stored with the
     * step, so that a later part of the same work (a resume, a continuation) runs
     * withheld too. Absent on every other step.
     */
    public static final String STEP_CREDENTIALS_WITHHELD = "turn:credentialsWithheld";

    /**
     * Marks the memory's current step when its turn runs withheld. The mark stays
     * with the step: a rerun reuses it and runs withheld too, an undo takes it
     * along, and a redo brings it back.
     */
    public static void recordWithheld(IConversationMemory memory, boolean withheld) {
        IWritableConversationStep step = memory == null ? null : memory.getCurrentStep();
        if (step == null || !withheld) {
            return;
        }
        var mark = new Data<Object>(STEP_CREDENTIALS_WITHHELD, true);
        mark.setPublic(false);
        step.storeData(mark);
    }

    /** Whether {@link #recordWithheld} marked the memory's current step. */
    public static boolean ranWithheld(IConversationMemory memory) {
        return memory != null && ranWithheld(memory.getCurrentStep());
    }

    /** Whether {@link #recordWithheld} marked {@code step}. */
    public static boolean ranWithheld(IConversationStep step) {
        IData<Object> mark = step == null ? null : step.getData(STEP_CREDENTIALS_WITHHELD);
        return mark != null && Boolean.TRUE.equals(mark.getResult());
    }

    /**
     * Whether one of {@code agent}'s workflows references a caller-token
     * configuration.
     */
    private boolean runsCallerToken(AgentConfiguration agent) {
        if (agent.getWorkflows() == null) {
            return false;
        }
        for (URI workflowUri : agent.getWorkflows()) {
            WorkflowConfiguration workflow = readWorkflow(workflowUri);
            if (workflow != null && firstCallerTokenReference(workflow) != null) {
                return true;
            }
        }
        return false;
    }

    private AgentConfiguration readCurrentAgent(String agentId) {
        try {
            IResourceStore.IResourceId current = agentStore.get().getCurrentResourceId(agentId);
            return current == null ? null : agentStore.get().read(agentId, current.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Could not read agent " + agentId + " to check it for ${caller:token}", e);
        }
    }

    private AgentGroupConfiguration readCurrentGroup(String groupId) {
        try {
            IResourceStore.IResourceId current = groupStore.get().getCurrentResourceId(groupId);
            return current == null ? null : groupStore.get().read(groupId, current.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Could not read group " + groupId + " to check it for ${caller:token}", e);
        }
    }

    /**
     * Refuses to replace {@code existing} — a stored workflow or agent — when the
     * caller could not write it back.
     * <p>
     * The counterpart of {@link CallerTokenAuthorPolicy#requireMayRestore} for a
     * chain: a merge import snapshots what it replaces and restores it through the
     * same stores if a later step fails, and for a caller without an author role
     * that restore would be refused here, leaving the import half applied. Refusing
     * before the first write keeps the rollback possible. Anything else passes.
     *
     * @throws jakarta.ws.rs.ForbiddenException
     *             403 naming the configuration and the policy
     */
    public void requireMayRestore(Object existing, String what) {
        if (!authorPolicy.isActive() || authorPolicy.callerMayAuthor()) {
            return;
        }
        try {
            if (existing instanceof WorkflowConfiguration workflow) {
                requireMayAssembleWorkflow(workflow);
            } else if (existing instanceof AgentConfiguration agent) {
                requireMayAssembleAgent(agent);
            }
        } catch (ForbiddenException refused) {
            throw CallerTokenAuthorPolicy.forbidden("The existing " + what + " runs a configuration containing ${caller:token}. "
                    + "Replacing it is undoable only by someone who may write it back, which takes " + roles() + " ("
                    + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + "). Ask an administrator to run this import, or import it "
                    + "as a new agent.");
        }
    }

    /**
     * Refuses to release the caller's token unless an author wrote both the agent
     * version and the workflow version running on this thread.
     *
     * @param chain
     *            the chain bound to this thread; {@code null} when none is, which
     *            is refused
     * @throws CallerIdentityResolver.CallerIdentityException
     *             naming which part of the chain was not written by an author
     */
    public void requireAuthorAssembled(ExecutingChain chain) {
        if (!authorPolicy.isActive()) {
            return;
        }
        if (chain == null || !chain.isComplete()) {
            throw new CallerIdentityResolver.CallerIdentityException(
                    "Caller token not released (" + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + "): it is sent only from an agent and workflow "
                            + "assembled by " + roles() + ", and this call runs outside any known agent or workflow.");
        }
        Verdict verdict = verdicts.get(chain, this::decide);
        if (!verdict.allowed()) {
            throw new CallerIdentityResolver.CallerIdentityException(verdict.reason());
        }
    }

    /**
     * A person's own account was not handed to this chain. The message is the one
     * sentence a chat user may see: what happened and who can change it, with no
     * property name in it. {@link #detail()} is for the log and for an
     * administrator.
     */
    public static class PersonalAccountRefusedException extends RuntimeException {

        private final String detail;

        public PersonalAccountRefusedException(String message, String detail) {
            super(message);
            this.detail = detail;
        }

        /** Which part of the chain no author saved, and what to do about it. */
        public String detail() {
            return detail;
        }
    }

    /**
     * Refuses to spend a person's own account — a {@code PER_USER} connection,
     * which holds each user's own grant, or a {@code CALLER_SUPPLIED} one, which
     * carries what the calling system sent for them — unless an author wrote both
     * the agent version and the workflow version running on this thread: the rule
     * {@link #requireAuthorAssembled} applies to {@code ${caller:token}}, for the
     * same reason. Whoever decides what runs around the call decides where its
     * answer goes, and the person chatting is never asked.
     * <p>
     * One difference: among the agent's <em>other</em> workflows, an unmarked one
     * counts when the configurations it runs name any connection at all, written
     * out or through a global variable, since an LLM step's tools are discovered
     * across every workflow of the agent.
     *
     * @param chain
     *            the chain bound to this thread; {@code null} when none is, which
     *            is refused
     * @param connectionName
     *            for the message
     * @throws PersonalAccountRefusedException
     *             when the chain was not assembled by an author, or cannot be
     *             checked
     */
    public void requireAuthorAssembledForConnection(ExecutingChain chain, String connectionName) {
        requireAuthorAssembledForConnection(chain, connectionName, null);
    }

    /**
     * {@link #requireAuthorAssembledForConnection(ExecutingChain, String)} that
     * also lets a person use their own account in what they wrote themselves: when
     * the chain is not an author's, the call still goes through if
     * {@code accountOwner} wrote this agent version and every one of its workflow
     * versions that no author wrote. Nobody else's configuration is then involved
     * in where that person's account is used, so building and trying out an agent
     * needs no approval; anybody else's account in it does.
     *
     * @param accountOwner
     *            the verified user id whose account would be used, or {@code null}
     *            when it is not verified or not one person's
     */
    public void requireAuthorAssembledForConnection(ExecutingChain chain, String connectionName, String accountOwner) {
        if (!authorPolicy.isActive()) {
            return;
        }
        if (chain == null || !chain.isComplete()) {
            throw personalAccountRefused(connectionName, "this call runs outside any known agent and workflow");
        }
        Verdict verdict;
        try {
            verdict = connectionVerdict(chain);
        } catch (CallerIdentityResolver.CallerIdentityException e) {
            // Nothing says an approval is missing, so none is asked for.
            throw new PersonalAccountRefusedException("Connection '" + connectionName + "' was not used: it could not be checked just now "
                    + "whether this assistant may act with people's own accounts. Please try again in a moment.",
                    "the agent and workflow running this call could not be checked; the warning logged with it says what could not be read");
        }
        if (!verdict.allowed()) {
            if (accountOwner != null && !accountOwner.isBlank() && writtenEntirelyBy(chain, accountOwner)) {
                return;
            }
            throw personalAccountRefused(connectionName, verdict.reason());
        }
    }

    private record OwnUse(ExecutingChain chain, String userId) {
    }

    /**
     * Verdicts of {@link #writtenEntirelyBy}, per chain and person; versions are
     * immutable, so only the size is bounded.
     */
    private final Cache<OwnUse, Boolean> ownUseVerdicts = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(10))
            .build();

    /**
     * Whether {@code userId} wrote everything in this agent version that no author
     * wrote: the agent version itself and each of its workflow versions, the one
     * running and the others alike (an LLM step's tools come from all of them). A
     * part that cannot be read answers no.
     */
    private boolean writtenEntirelyBy(ExecutingChain chain, String accountOwner) {
        String userId = writerToken(accountOwner);
        if (userId == null) {
            return false;
        }
        try {
            return ownUseVerdicts.get(new OwnUse(chain, userId), key -> {
                try {
                    AgentConfiguration agent = agentStore.get().read(chain.agentId(), chain.agentVersion());
                    if (agent == null || !(isAuthorWritten(agent.getCallerTokenAuthor()) || userId.equals(agent.getSavedBy()))) {
                        return false;
                    }
                    WorkflowConfiguration running = workflowStore.get().read(chain.workflowId(), chain.workflowVersion());
                    if (running == null || !(isAuthorWritten(running.getCallerTokenAuthor()) || userId.equals(running.getSavedBy()))) {
                        return false;
                    }
                    for (URI workflowUri : agent.getWorkflows() == null ? List.<URI>of() : agent.getWorkflows()) {
                        WorkflowConfiguration workflow = readWorkflow(workflowUri);
                        if (workflow == null || !(isAuthorWritten(workflow.getCallerTokenAuthor()) || userId.equals(workflow.getSavedBy()))) {
                            return false;
                        }
                    }
                    return true;
                } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
                    throw new IllegalStateException(e);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the chain %s to decide whether its writer may use their own account: %s", chain,
                    sanitize(e.getMessage()));
            return false;
        }
    }

    private PersonalAccountRefusedException personalAccountRefused(String connectionName, String why) {
        return new PersonalAccountRefusedException(
                "Connection '" + connectionName + "' was not used: this assistant has not been approved to act with people's own "
                        + "accounts yet. An administrator can approve it.",
                why + ". A per-user account is used only from an agent and workflow saved by " + roles() + " ("
                        + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + "). An administrator who has checked what the agent runs "
                        + "approves the version (POST /agentstore/agents/{agentId}/personal-accounts/approval?version=…), "
                        + "then redeploys the approved version.");
    }

    /**
     * What stands between one agent version and the use of people's own accounts,
     * in words: the agent version itself when no author saved it, and each of its
     * workflows no author saved. Empty when nothing does, when the agent does not
     * exist, and when the policy is inactive.
     * <p>
     * For a preview before deployment, the startup listing and the approval call.
     * Unlike the runtime check it knows no executing workflow, so it names every
     * workflow no author saved: a per-user account is refused while such a workflow
     * runs, whichever workflow configured the call.
     *
     * @throws IllegalStateException
     *             when the agent or one of its workflows cannot be read
     */
    public List<String> personalAccountBlockers(String agentId, int agentVersion) {
        if (!authorPolicy.isActive()) {
            return List.of();
        }
        AgentConfiguration agent = readAgentVersion(agentId, agentVersion);
        if (agent == null) {
            return List.of();
        }
        List<String> blockers = new ArrayList<>();
        if (!isAuthorWritten(agent.getCallerTokenAuthor())) {
            blockers.add("agent " + agentId + " version " + agentVersion + " " + savedHow(agent.getCallerTokenAuthor()));
        }
        for (URI workflowUri : agent.getWorkflows() == null ? List.<URI>of() : agent.getWorkflows()) {
            WorkflowConfiguration workflow = readWorkflow(workflowUri);
            if (workflow != null && !isAuthorWritten(workflow.getCallerTokenAuthor())) {
                blockers.add("workflow " + withoutQuery(workflowUri) + " (version " + RestUtilities.extractResourceId(workflowUri).getVersion()
                        + ") " + savedHow(workflow.getCallerTokenAuthor()));
            }
        }
        return blockers;
    }

    /**
     * The workflows of one agent version that no author saved, whatever they run —
     * what an approval re-saves, so that every workflow a personal account could be
     * used from carries an author's mark.
     */
    public List<URI> workflowsNotSavedByAnAuthor(AgentConfiguration agent) {
        List<URI> unmarked = new ArrayList<>();
        for (URI workflowUri : agent == null || agent.getWorkflows() == null ? List.<URI>of() : agent.getWorkflows()) {
            WorkflowConfiguration workflow = readWorkflow(workflowUri);
            if (workflow != null && !isAuthorWritten(workflow.getCallerTokenAuthor())) {
                unmarked.add(workflowUri);
            }
        }
        return unmarked;
    }

    /**
     * Whether {@code newer} is {@code pinned} saved again by an author: the same
     * document apart from the mark, with an author's mark. What an approval that
     * was interrupted leaves behind, and what a repeated one takes instead of
     * saving the workflow a second time.
     */
    public boolean isAuthorSavedCopyOf(WorkflowConfiguration newer, WorkflowConfiguration pinned) {
        if (newer == null || pinned == null || !isAuthorWritten(newer.getCallerTokenAuthor())) {
            return false;
        }
        Object saved = authorPolicy.treeWithout(newer, WRITER_FIELDS);
        return saved != null && saved.equals(authorPolicy.treeWithout(pinned, WRITER_FIELDS));
    }

    /**
     * Whether one of this agent version's workflows runs a configuration that
     * contains {@code ${caller:token}}. The mark that lets an agent act with
     * people's own accounts is the one that releases that token, so whoever
     * approves the one is told about the other. Inactive policy or missing agent:
     * {@code false}.
     *
     * @throws IllegalStateException
     *             when the agent or one of its workflows cannot be read
     */
    public boolean forwardsCallerToken(String agentId, int agentVersion) {
        if (!authorPolicy.isActive()) {
            return false;
        }
        AgentConfiguration agent = readAgentVersion(agentId, agentVersion);
        return agent != null && runsCallerToken(agent);
    }

    /** Whether {@code agent}'s own mark counts as an author's. */
    public boolean isSavedByAnAuthor(AgentConfiguration agent) {
        return agent != null && isAuthorWritten(agent.getCallerTokenAuthor());
    }

    /**
     * Expands global variables. Field-injected like {@link #groupStore}; null in a
     * policy built by hand, where only references written out count.
     */
    @Inject
    Provider<GlobalVariableResolver> globalVariables;

    /**
     * The verdict for a personal account in {@code chain}: the cached one, and for
     * a chain it allows, whether a workflow no author saved names a connection
     * through a global variable, by the variables' values now.
     *
     * @throws CallerIdentityResolver.CallerIdentityException
     *             when the chain or a variable could not be read
     */
    private Verdict connectionVerdict(ExecutingChain chain) {
        Verdict verdict = connectionVerdicts.get(chain, this::decideForConnection);
        if (!verdict.allowed() || globalVariables == null) {
            return verdict;
        }
        for (Map.Entry<String, String> variable : verdict.variables().entrySet()) {
            boolean namesConnection;
            try {
                namesConnection = globalVariables.get().namesConnection(variable.getKey());
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not expand %s to decide whether a per-user account may be used: %s", sanitize(variable.getKey()),
                        sanitize(e.getMessage()));
                throw new CallerIdentityResolver.CallerIdentityException("a global variable could not be checked");
            }
            if (namesConnection) {
                return new Verdict(false, variable.getValue() + ", and names a connection through " + variable.getKey());
            }
        }
        return verdict;
    }

    private Verdict decideForConnection(ExecutingChain chain) {
        try {
            AgentConfiguration agent = agentStore.get().read(chain.agentId(), chain.agentVersion());
            if (agent == null || !isAuthorWritten(agent.getCallerTokenAuthor())) {
                return refusedForConnection(chain, "agent " + chain.agentId() + " version " + chain.agentVersion() + " "
                        + savedHow(agent == null ? null : agent.getCallerTokenAuthor()));
            }
            WorkflowConfiguration workflow = workflowStore.get().read(chain.workflowId(), chain.workflowVersion());
            if (workflow == null || !isAuthorWritten(workflow.getCallerTokenAuthor())) {
                return refusedForConnection(chain, "workflow " + chain.workflowId() + " version " + chain.workflowVersion() + " "
                        + savedHow(workflow == null ? null : workflow.getCallerTokenAuthor()));
            }
            // And every OTHER workflow of this agent version that names a connection: an
            // LLM step's tools are discovered across all the agent's workflows, so the
            // account can be used while workflow B runs for a call configured in A.
            // Read only for an unmarked workflow, so an author's chain costs nothing.
            Map<String, String> variables = new LinkedHashMap<>();
            for (URI workflowUri : agent.getWorkflows() == null ? List.<URI>of() : agent.getWorkflows()) {
                WorkflowConfiguration sibling = readWorkflow(workflowUri);
                if (sibling == null || isAuthorWritten(sibling.getCallerTokenAuthor())) {
                    continue;
                }
                String what = "workflow " + withoutQuery(workflowUri) + " (version " + RestUtilities.extractResourceId(workflowUri).getVersion()
                        + ") " + savedHow(sibling.getCallerTokenAuthor());
                if (firstConnectionReference(sibling, reference -> variables.putIfAbsent(reference, what)) != null) {
                    return refusedForConnection(chain, what);
                }
            }
            return new Verdict(true, null, Map.copyOf(variables));
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException | RuntimeException e) {
            // Not cached as a refusal, as in decide(): thrown through the cache.
            LOGGER.warnf("Could not read the chain %s to decide whether a per-user account may be used: %s", chain, sanitize(e.getMessage()));
            throw new CallerIdentityResolver.CallerIdentityException("the chain could not be checked");
        }
    }

    /** Logged once per verdict, so an operator sees which agent to look at. */
    private Verdict refusedForConnection(ExecutingChain chain, String what) {
        LOGGER.warnf("[PERSONAL-ACCOUNT] A per-user account (a PER_USER or CALLER_SUPPLIED connection) was not used by agent %s "
                + "version %s: %s. Such an account is used only from an agent and workflow saved by %s (%s). An administrator who "
                + "has checked what the agent runs approves the version: POST /agentstore/agents/%s/personal-accounts/approval"
                + "?version=%s, then redeploys the approved version (docs/connections.md#who-may-build-agents-that-use-them).",
                sanitize(chain.agentId()), chain.agentVersion(), sanitize(what), roles(), CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY,
                sanitize(chain.agentId()), chain.agentVersion());
        return new Verdict(false, what);
    }

    /**
     * The first resource {@code workflow} names whose stored document contains a
     * {@code ${connection:…}} reference, or {@code null}; read exactly as
     * {@link #firstCallerTokenReference} reads for the token. {@code variables} is
     * given the {@code ${vars:…}} references of the documents before it: each may
     * stand for a connection too.
     *
     * @throws UnreadableReferenceException
     *             when a document could not be read
     */
    private URI firstConnectionReference(WorkflowConfiguration workflow, Consumer<String> variables) {
        return firstReference(workflow, document -> {
            authorPolicy.variableReferences(document).forEach(variables);
            return authorPolicy.containsConnectionReference(document);
        }, "a connection reference");
    }

    private Verdict decide(ExecutingChain chain) {
        try {
            AgentConfiguration agent = agentStore.get().read(chain.agentId(), chain.agentVersion());
            if (agent == null || !isAuthorWritten(agent.getCallerTokenAuthor())) {
                return new Verdict(false, notAssembledByAuthor("agent " + chain.agentId() + " version " + chain.agentVersion(),
                        agent == null ? null : agent.getCallerTokenAuthor()));
            }
            WorkflowConfiguration workflow = workflowStore.get().read(chain.workflowId(), chain.workflowVersion());
            if (workflow == null || !isAuthorWritten(workflow.getCallerTokenAuthor())) {
                return new Verdict(false, notAssembledByAuthor("workflow " + chain.workflowId() + " version " + chain.workflowVersion(),
                        workflow == null ? null : workflow.getCallerTokenAuthor()));
            }
            // And every OTHER workflow of this agent version that runs a caller-token
            // configuration. An LLM step's tools are discovered across all the agent's
            // workflows, so the token can be released while workflow B runs for a call
            // configured in workflow A — and A's own steps (another call that forwards
            // what the tool returned) run with it. Checked only for an unmarked workflow,
            // so an author's chain costs no configuration reads.
            for (URI workflowUri : agent.getWorkflows() == null ? List.<URI>of() : agent.getWorkflows()) {
                WorkflowConfiguration sibling = readWorkflow(workflowUri);
                // One that cannot be read is no verdict: it throws, and is not cached.
                if (sibling != null && !isAuthorWritten(sibling.getCallerTokenAuthor())
                        && firstReference(sibling, authorPolicy::containsCallerToken, CALLER_TOKEN) != null) {
                    return new Verdict(false, notAssembledByAuthor("workflow " + withoutQuery(workflowUri) + " (version "
                            + RestUtilities.extractResourceId(workflowUri).getVersion() + ")", sibling.getCallerTokenAuthor()));
                }
            }
            return new Verdict(true, null);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException | RuntimeException e) {
            // Not cached as a refusal: a store hiccup must not refuse this chain for
            // the ten minutes a verdict is kept. Thrown through the cache, which then
            // stores nothing.
            LOGGER.warnf("Could not read the chain %s to decide a ${caller:token} release: %s", chain, sanitize(e.getMessage()));
            throw new CallerIdentityResolver.CallerIdentityException("Caller token not released: the agent and workflow "
                    + "running this call could not be checked.");
        }
    }

    /**
     * The refusal a client sees. Written for the way it reaches them: the property
     * names come first, because a client-facing error may be cut short, and the
     * reference is named in words rather than as {@code $}{@code {caller:token}},
     * which the output sanitizer replaces with a placeholder.
     */
    private String notAssembledByAuthor(String what, Boolean mark) {
        String why = mark == null ? "was saved before the upgrade that records who saves a version" : "was saved without an author role";
        String optOut = mark == null ? " For versions saved before the upgrade only: " + GRANDFATHER_PROPERTY + "=true accepts them." : "";
        return "Caller token not released (" + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + "): " + what + " " + why + ". The "
                + "chatting user's token is sent only from an agent and workflow saved by " + roles() + ", because whoever decides "
                + "what runs around the call decides where its answer goes. An administrator should first check what this agent "
                + "and its workflows run — every call, and where each one sends its data — and only then save the workflow and "
                + "the agent themselves again (a cascade keeps the old mark) and redeploy (or, for the Platform Operator, upgrade "
                + "it in the Manager)." + optOut;
    }

    /**
     * The first resource {@code workflow} names whose stored document contains
     * {@code ${caller:token}}, or {@code null}.
     * <p>
     * One level deep on purpose: the documents that release a token (httpcalls,
     * mcpcalls, LLM) are named by a step directly, and an LLM step's tools come
     * from the agent's workflows rather than from references inside the LLM
     * document. A reference that cannot be read is skipped, because the engine
     * cannot run it either; one whose read fails for any other reason counts as a
     * hit, so a store error cannot wave a workflow through.
     */
    URI firstCallerTokenReference(WorkflowConfiguration workflow) {
        try {
            return firstReference(workflow, authorPolicy::containsCallerToken, CALLER_TOKEN);
        } catch (UnreadableReferenceException e) {
            return e.reference;
        }
    }

    private static final String CALLER_TOKEN = "${caller:token}";

    /** A document a workflow names could not be read, so nothing is known of it. */
    private static final class UnreadableReferenceException extends RuntimeException {

        private final transient URI reference;

        private UnreadableReferenceException(URI reference) {
            super("could not read " + reference);
            this.reference = reference;
        }
    }

    private URI firstReference(WorkflowConfiguration workflow, Predicate<Object> contains, String lookedFor) {
        if (workflow == null) {
            return null;
        }
        for (Map.Entry<String, URI> reference : RestWorkflowStore.referencedResources(workflow).entrySet()) {
            URI uri = reference.getValue();
            String type = uri.getHost().toLowerCase(Locale.ROOT);
            if (SEPARATE_CHAIN_TYPES.contains(type)) {
                continue;
            }
            Object document;
            try {
                document = resourceClientLibrary.get().getResource(normalized(uri, type), Object.class);
            } catch (Exception e) {
                if (isNotFound(e)) {
                    continue;
                }
                LOGGER.warnf("Could not read %s to check it for %s: %s", withoutQuery(uri), lookedFor, sanitize(e.getMessage()));
                throw new UnreadableReferenceException(withoutQuery(uri));
            }
            if (document != null && contains.test(document)) {
                return withoutQuery(uri);
            }
        }
        return null;
    }

    private WorkflowConfiguration readWorkflow(URI workflowUri) {
        IResourceStore.IResourceId id = workflowUri == null ? null : RestUtilities.extractResourceId(workflowUri);
        if (id == null || id.getId() == null || id.getVersion() == null) {
            return null;
        }
        try {
            return workflowStore.get().read(id.getId(), id.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Could not read workflow " + withoutQuery(workflowUri) + " to check it for ${caller:token}", e);
        }
    }

    /**
     * The same reference with its host lower-cased: the library routes by exact
     * host, and the check must read whatever a differently spelled host names.
     */
    private static URI normalized(URI uri, String lowerCaseHost) {
        if (lowerCaseHost.equals(uri.getHost())) {
            return uri;
        }
        String text = uri.toString();
        int at = text.indexOf(uri.getHost());
        return URI.create(text.substring(0, at) + lowerCaseHost + text.substring(at + uri.getHost().length()));
    }

    private static boolean isNotFound(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof IResourceStore.ResourceNotFoundException) {
                return true;
            }
        }
        return false;
    }

    private static URI withoutQuery(URI uri) {
        String text = uri.toString();
        int query = text.indexOf('?');
        return URI.create(query >= 0 ? text.substring(0, query) : text);
    }

    private String roles() {
        List<String> roles = authorPolicy.authorRoles();
        return roles.isEmpty() ? "an author role" : String.join(" or ", roles);
    }

    private ForbiddenException refusal(String what) {
        return CallerTokenAuthorPolicy.forbidden(what + ". Only " + roles() + " may assemble a workflow or agent that runs such a "
                + "configuration (" + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + "), because the token of whoever chats goes "
                + "out with it, and whoever decides what runs around the call decides where its answer goes. Ask an administrator "
                + "to save it, or use a configuration without ${caller:token}.");
    }
}
