/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.AgentChain;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Obstacle;
import ai.labs.eddi.configs.rag.approvals.ApprovalOverview.AgentApproval;
import ai.labs.eddi.configs.rag.approvals.ApprovalOverview.State;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.ReferringVersions;
import ai.labs.eddi.engine.model.DeploymentPreflight;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.utils.RestUtilities;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Which agents may answer from a knowledge base with audience {@code OWNER}.
 *
 * <p>
 * Such a knowledge base answers its owner only. But the agent decides what
 * happens to the text: which model reads it, which tools are offered next to
 * it. Whoever may edit the agent, or a workflow it runs, decides that. So its
 * owner looks at an agent once and approves it, and is asked again only when
 * the agent does something else: an approval holds for every version of the
 * agent whose {@linkplain AgentChainReader content} is the approved one.
 *
 * <p>
 * Nothing approves by itself, and only the owner can. What cannot be read is
 * not approved.
 */
@ApplicationScoped
public class KnowledgeBaseApprovals {

    /** Code of the notice a deployment, a save and a preflight carry. */
    public static final String NEEDS_APPROVAL = "KNOWLEDGE_BASE_NEEDS_APPROVAL";

    /** Counter of the checks made while answering, by {@code result}. */
    static final String CHECKS = "eddi.rag.approval.checks";

    /** Agents listed for one knowledge base. */
    static final int MAX_LISTED = 50;
    /** Versions of a knowledge base and of its workflows followed to the agents. */
    private static final int MAX_FOLLOWED = 1_000;
    /**
     * Agents read at the same time, each up to {@link ReadBudget#MAX_LOADED}
     * characters.
     */
    static final int MAX_READS = 4;
    /** Of them for one person, so that the others get their turn. */
    static final int MAX_READS_PER_USER = 2;
    private static final Duration WAIT_FOR_A_READ = Duration.ofSeconds(2);
    public static final Duration KEPT_UNREADABLE = Duration.ofSeconds(30);
    private static final String WORKFLOW_URI = "eddi://ai.labs.workflow/workflowstore/workflows/";

    private static final Logger LOGGER = Logger.getLogger(KnowledgeBaseApprovals.class);

    private final IKnowledgeBaseApprovalStore store;
    private final AgentChainReader chains;
    private final CurrentNamedValues namedValues;
    private final IRagStore ragStore;
    private final KnowledgeBaseOwnerGuard ownerGuard;
    private final IDocumentDescriptorStore descriptorStore;
    private final Provider<IWorkflowStore> workflowStore;
    private final Provider<IAgentStore> agentStore;
    private final Provider<IDeploymentStore> deploymentStore;
    private final ResourceAccessGuard accessGuard;
    private final SpaceReferenceGuard spaces;
    private final MeterRegistry meterRegistry;

    private final Semaphore reads = new Semaphore(MAX_READS, true);
    private final LoadingCache<String, Semaphore> readsOfUsers = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterAccess(Duration.ofMinutes(10)).build(user -> new Semaphore(MAX_READS_PER_USER, true));

    /** Says that a read did not start. */
    private static final class BusyException extends ChainUnreadableException {
        private static final long serialVersionUID = 1L;

        private BusyException() {
            super("other agents are being read at the moment", new IResourceStore.ResourceStoreException("too many reads at a time"));
        }
    }

    private record AgentVersion(String agentId, int version) {
    }

    /**
     * What agent versions consist of. A version cannot change; a document written
     * directly to the database can, which is noticed when an entry expires. One
     * that names something without a version is told apart in its digest and never
     * approved. Approvals, and what prompt snippets and global variables hold, are
     * not kept here: they are read each time.
     */
    private final Cache<AgentVersion, AgentContent> known = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(10))
            .build();

    /**
     * Agent versions that cannot be read, for a moment, so that asking again and
     * again costs nothing. It can only refuse. Never asked when the owner approves,
     * and a failure that can pass by itself is not kept.
     */
    private final Cache<AgentVersion, ChainUnreadableException> unreadable = Caffeine.newBuilder().maximumSize(1_000)
            .expireAfterWrite(KEPT_UNREADABLE)
            .build();

    /** Whether an agent version searches a personal knowledge base. */
    private final Cache<AgentVersion, Boolean> searching = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofMinutes(1))
            .build();

    @Inject
    public KnowledgeBaseApprovals(IKnowledgeBaseApprovalStore store, AgentChainReader chains, CurrentNamedValues namedValues, IRagStore ragStore,
            KnowledgeBaseOwnerGuard ownerGuard,
            IDocumentDescriptorStore descriptorStore, Provider<IWorkflowStore> workflowStore, Provider<IAgentStore> agentStore,
            Provider<IDeploymentStore> deploymentStore, ResourceAccessGuard accessGuard, SpaceReferenceGuard spaces,
            MeterRegistry meterRegistry) {
        this.store = store;
        this.chains = chains;
        this.namedValues = namedValues;
        this.ragStore = ragStore;
        this.ownerGuard = ownerGuard;
        this.descriptorStore = descriptorStore;
        this.workflowStore = workflowStore;
        this.agentStore = agentStore;
        this.deploymentStore = deploymentStore;
        this.accessGuard = accessGuard;
        this.spaces = spaces;
        this.meterRegistry = meterRegistry;
    }

    /**
     * Whether {@code ownerUserId} approved what this agent version does for their
     * knowledge base.
     *
     * @param templateData
     *            the {@code snippets} and {@code vars} this turn has rendered its
     *            prompts and settings with. They have to be approved, and so have
     *            the current ones, which whatever is resolved later in the turn
     *            reads. Null when nothing was rendered
     * @throws RuntimeException
     *             when that cannot be told; the caller must not search then
     */
    public boolean isApproved(String ragId, String ownerUserId, String agentId, Integer agentVersion, Map<String, Object> templateData) {
        return !approvedBy(ragId, ownerUserId, agentId, agentVersion, templateData).isEmpty();
    }

    /**
     * {@link #isApproved}, with the digests of the approvals it goes by: of the
     * current values and, when they differ, of the rendered ones. Empty when not
     * approved.
     */
    public List<String> approvedBy(String ragId, String ownerUserId, String agentId, Integer agentVersion, Map<String, Object> templateData) {
        if (ragId == null || ownerUserId == null || ownerUserId.isBlank() || agentId == null || agentVersion == null) {
            return List.of();
        }
        String result = "unreadable";
        try {
            AgentContent content = contentOf(agentId, agentVersion, ownerUserId, true);
            String current = content.with(namedValues.forAgent(agentId)).digest().total();
            String rendered = templateData == null || content.names().isEmpty()
                    ? current
                    : content.with(namedValues.rendered(agentId, templateData)).digest().total();
            boolean approved = store.isApproved(ragId, ownerUserId, agentId, current)
                    && (rendered.equals(current) || store.isApproved(ragId, ownerUserId, agentId, rendered));
            result = approved ? "approved" : "not_approved";
            return approved ? Stream.of(current, rendered).distinct().toList() : List.of();
        } finally {
            meterRegistry.counter(CHECKS, "result", result).increment();
        }
    }

    /**
     * Whether the approvals a search went by ({@link #approvedBy}) are all stored
     * still. Not so when one was taken back or replaced since.
     */
    public boolean isStillApproved(String ragId, String ownerUserId, String agentId, Collection<String> digests) {
        return !digests.isEmpty() && digests.stream().allMatch(digest -> store.isApproved(ragId, ownerUserId, agentId, digest));
    }

    /**
     * The personal knowledge bases of an agent version that their owners have not
     * approved it for, by name. Empty for every agent version without one. Asked
     * for a turn of an earlier release, which searched without an approval: that an
     * agent was never approved does not say that nothing was found for it.
     *
     * @param userId
     *            who is asking, or null
     * @throws RuntimeException
     *             when that cannot be told, for whatever reason
     */
    public List<String> notApprovedFor(String agentId, Integer agentVersion, String userId, Map<String, Object> templateData) {
        if (agentId == null || agentVersion == null) {
            throw new IllegalStateException("the agent version is not known");
        }
        AgentVersion agent = new AgentVersion(agentId, agentVersion);
        if (known.getIfPresent(agent) == null && !readWhetherItSearches(agent, userId)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String ragId : contentOf(agentId, agentVersion, userId, true).personalKnowledgeBases()) {
            RagConfiguration knowledgeBase;
            try {
                knowledgeBase = ragStore.readNewestIncludingDeleted(ragId);
            } catch (IResourceStore.ResourceStoreException e) {
                throw new IllegalStateException("knowledge base " + ragId + " could not be read", e);
            }
            if (knowledgeBase == null || !isApproved(ragId, knowledgeBase.getOwner(), agentId, agentVersion, templateData)) {
                names.add(knowledgeBase == null || knowledgeBase.getName() == null ? ragId : knowledgeBase.getName());
            }
        }
        return names;
    }

    private boolean usesNoPersonalKnowledgeBase(AgentVersion agent, String userId) {
        AgentContent read = known.getIfPresent(agent);
        return read == null ? !searchesPersonalKnowledgeBase(agent, userId) : read.personalKnowledgeBases().isEmpty();
    }

    /**
     * The first of these references to variables that an approval of this agent
     * version does not cover. Asked for references that a conversation supplied, so
     * most agents never cause a read. Empty for every agent version without a
     * personal knowledge base. It goes by the version and not by what this turn
     * looked up: what an earlier turn found is still in the conversation.
     *
     * @param userId
     *            who is asking, or null
     * @throws ChainUnreadableException
     *             when that cannot be told; the caller must not resolve them then
     */
    public Optional<String> variableNotNamed(String agentId, Integer agentVersion, String userId, Collection<String> references) {
        if (agentId == null || agentVersion == null) {
            // Never approved, so nothing was found for it either.
            return Optional.empty();
        }
        if (usesNoPersonalKnowledgeBase(new AgentVersion(agentId, agentVersion), userId)) {
            return Optional.empty();
        }
        AgentContent content = contentOf(agentId, agentVersion, userId, true);
        List<String> left = references.stream().filter(reference -> !content.names().containsAll(NamedValueReferences.inValue(reference))).toList();
        if (left.isEmpty()) {
            return Optional.empty();
        }
        // With those that the values of the named ones name in turn.
        Set<NamedValue> covered = content.with(namedValues.forAgent(agentId)).digest().values().keySet();
        return left.stream().filter(reference -> !covered.containsAll(NamedValueReferences.inValue(reference))).findFirst();
    }

    private boolean searchesPersonalKnowledgeBase(AgentVersion agent, String userId) {
        try {
            return readWhetherItSearches(agent, userId);
        } catch (ChainUnreadableException e) {
            // An agent that is written in a way nobody can approve goes on as before. Any
            // version counts: an approval of one holds for others with the same content.
            if (!isByItsForm(e) || store.hasApproval(agent.agentId())) {
                throw e;
            }
            return false;
        }
    }

    private boolean readWhetherItSearches(AgentVersion agent, String userId) {
        Boolean before = searching.getIfPresent(agent);
        if (before != null) {
            return before;
        }
        ChainUnreadableException failed = unreadable.getIfPresent(agent);
        if (failed != null) {
            throw failed;
        }
        try {
            boolean searches = reading(userId, true, () -> chains.searchesPersonalKnowledgeBase(agent.agentId(), agent.version()));
            searching.put(agent, searches);
            return searches;
        } catch (ChainUnreadableException e) {
            if (isLasting(e)) {
                unreadable.put(agent, e);
            }
            throw e;
        }
    }

    /** Whether it is how the agent is written that cannot be read. */
    private static boolean isByItsForm(ChainUnreadableException e) {
        return e.getCause() == null || e.getCause() instanceof IllegalArgumentException;
    }

    /**
     * Runs a read when it is its turn.
     *
     * @param user
     *            whom it is for, or null
     * @param anyway
     *            whether it goes on after waiting in vain: a question that is being
     *            answered does not fail because others read
     * @throws BusyException
     *             else
     */
    private <T> T reading(String user, boolean anyway, Supplier<T> read) {
        Semaphore own = user == null ? new Semaphore(1) : readsOfUsers.get(user);
        long until = System.nanoTime() + WAIT_FOR_A_READ.toNanos();
        boolean first = false;
        boolean admitted = false;
        try {
            first = own.tryAcquire(WAIT_FOR_A_READ.toNanos(), TimeUnit.NANOSECONDS);
            admitted = first && reads.tryAcquire(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (first && !admitted) {
            own.release();
        }
        if (!admitted && !anyway) {
            throw new BusyException();
        }
        try {
            return read.get();
        } finally {
            if (admitted) {
                reads.release();
                own.release();
            }
        }
    }

    private String caller() {
        return ownerGuard.verifiedCaller().orElse(null);
    }

    private AgentContent contentOf(String agentId, int version, String user, boolean anyway) {
        AgentVersion agent = new AgentVersion(agentId, version);
        AgentContent content = known.getIfPresent(agent);
        if (content != null) {
            return content;
        }
        ChainUnreadableException before = unreadable.getIfPresent(agent);
        if (before != null) {
            throw before;
        }
        try {
            // Looked up again when it is its turn: another one may have read it meanwhile.
            return reading(user, anyway, () -> known.get(agent, key -> chains.read(key.agentId(), key.version())));
        } catch (ChainUnreadableException e) {
            if (isLasting(e)) {
                unreadable.put(agent, e);
            }
            throw e;
        }
    }

    /** Whether the same read gives the same answer until somebody repairs it. */
    private static boolean isLasting(ChainUnreadableException e) {
        return isByItsForm(e) || isMissing(e);
    }

    private AgentChain chainOf(String agentId, int version) {
        return contentOf(agentId, version, caller(), false).with(namedValues.forAgent(agentId));
    }

    /**
     * What to say when the agent uses variables of a workspace the caller does not
     * belong to, the rule that applies when it is deployed; null when it does not.
     * Nothing that depends on their values is told then.
     */
    private String closedToCaller(AgentChain chain, boolean approvedBefore) {
        Set<String> tenants = chain.digest().values().keySet().stream().map(NamedValue::tenant).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<String> closed = tenants.isEmpty() ? List.of() : spaces.spacesClosedToCaller(tenants);
        if (closed.isEmpty()) {
            return null;
        }
        return "It uses variables of " + (closed.size() == 1 ? "a space" : "spaces") + " you are not a member of (" + String.join(", ", closed)
                + "), so what it does cannot be shown to you and you cannot approve it. Ask to be added to "
                + (closed.size() == 1 ? "that space" : "them") + ", or ask whoever maintains the agent to use other variables."
                + (approvedBefore ? " An approval you gave before can still count. Take it back if you do not want that." : "");
    }

    /**
     * Records the caller's approval.
     *
     * @param seen
     *            {@link AgentApproval#seen()} of what the caller looked at, or null
     * @throws ClientErrorException
     *             409 when the agent does something else since
     * @throws jakarta.ws.rs.ForbiddenException
     *             unless the caller is the owner
     * @throws BadRequestException
     *             when this version cannot be approved as it is
     */
    public AgentApproval approve(String ragId, String agentId, Integer agentVersion, String seen) {
        RagConfiguration knowledgeBase = personal(ragId, false);
        ownerGuard.requireMayApprove(knowledgeBase);
        if (agentVersion == null || agentVersion < 1) {
            throw new BadRequestException("Name the version of the agent to approve: agentVersion=1, for example.");
        }
        accessGuard.requireAccess(agentId, AccessLevel.VIEW, "agent");
        AgentContent content;
        AgentChain chain;
        try {
            // Read now: what is approved is what is there, not what was a moment ago.
            content = reading(caller(), false, () -> chains.read(agentId, agentVersion));
            chain = content.with(namedValues.forAgent(agentId));
        } catch (ChainUnreadableException e) {
            throw refusal(agentId, agentVersion, e);
        }
        if (!chain.personalKnowledgeBases().contains(ragId)) {
            throw new BadRequestException("Version " + agentVersion + " of this agent does not use this knowledge base, so there is nothing to "
                    + "approve. Check the agent and its version.");
        }
        String closed = closedToCaller(chain, false);
        if (closed != null) {
            throw new BadRequestException(closed);
        }
        if (chain.obstacle() != null) {
            throw new BadRequestException(problemOf(chain.obstacle()));
        }
        if (seen != null && !seen.isBlank() && !seen.equals(chain.digest().total())) {
            throw new ClientErrorException("Something this agent uses changed since you looked at it, a prompt snippet or a global variable for "
                    + "example, so nothing was approved. Look at the agent again, then approve it.", Response.Status.CONFLICT);
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String owner = knowledgeBase.getOwner();
        store.approve(new KnowledgeBaseApproval(ragId, owner, agentId, agentVersion, chain.digest().total(),
                chain.digest().encodedParts(), now));
        requireStillTheirs(ragId, owner, agentId, agentVersion);
        known.put(new AgentVersion(agentId, agentVersion), content);
        unreadable.invalidate(new AgentVersion(agentId, agentVersion));
        return new AgentApproval(agentId, nameOf(agentId), agentVersion, false, false, State.APPROVED, agentVersion, now, List.of(), List.of(),
                chain.destinations(), null, chain.digest().total());
    }

    /**
     * After an approval was stored: an erasure of its owner, or a delete, may have
     * removed the approvals of this knowledge base just before. Both change the
     * knowledge base first and remove its approvals after that, so an approval that
     * is stored too late for them is noticed here.
     */
    private void requireStillTheirs(String ragId, String owner, String agentId, int agentVersion) {
        RuntimeException refused;
        try {
            if (Objects.equals(personal(ragId, false).getOwner(), owner)) {
                return;
            }
            refused = new NotFoundException("This knowledge base no longer belongs to you, so nothing was approved.");
        } catch (NotFoundException | BadRequestException e) {
            refused = e;
        } catch (RuntimeException e) {
            refused = new ServiceUnavailableException("It could not be checked whether the knowledge base is still there, so nothing was "
                    + "approved. Try again in a moment.");
        }
        try {
            // This version only: another one with the same content was approved before.
            store.revoke(ragId, owner, agentId, agentVersion, null);
        } catch (RuntimeException e) {
            LOGGER.errorf("The approval of agent %s v%d for knowledge base %s could not be removed again: %s", sanitize(agentId), agentVersion,
                    sanitize(ragId), sanitize(e.getMessage()));
            throw new ServiceUnavailableException("The knowledge base changed, or could not be read, while the agent was approved, and the "
                    + "approval could not be removed again. Look at the approvals of the knowledge base in a moment, if it is still there, and "
                    + "take this one back if you do not want it.");
        }
        throw refused;
    }

    /**
     * Takes an approval back; it no longer counts from the next question on. For
     * the owner and for an administrator.
     *
     * @param agentVersion
     *            the version that may no longer answer: every approval that covers
     *            it goes, whatever the snippets and variables it names held at the
     *            time. Null takes back every approval of the agent
     */
    public void revoke(String ragId, String agentId, Integer agentVersion) {
        RagConfiguration knowledgeBase = personal(ragId, true);
        if (!accessGuard.isAdmin()) {
            ownerGuard.requireOwner(knowledgeBase);
        }
        String owner = knowledgeBase.getOwner();
        if (owner == null) {
            return;
        }
        if (agentVersion == null) {
            store.revokeAgent(ragId, owner, agentId);
            return;
        }
        Set<String> contents = new HashSet<>();
        AgentContent remembered = known.getIfPresent(new AgentVersion(agentId, agentVersion));
        if (remembered != null) {
            contents.add(remembered.content());
        }
        try {
            contents.add(reading(caller(), false, () -> chains.read(agentId, agentVersion)).content());
        } catch (ChainUnreadableException e) {
            // Which of the approvals cover this version cannot be told, so none stays.
            LOGGER.infof("Every approval of agent %s for knowledge base %s is taken back: %s", sanitize(agentId), sanitize(ragId),
                    sanitize(e.getMessage()));
            store.revokeAgent(ragId, owner, agentId);
            return;
        }
        List<KnowledgeBaseApproval> given = store.findByAgent(ragId, owner, agentId, MAX_FOLLOWED);
        if (given.size() >= MAX_FOLLOWED) {
            store.revokeAgent(ragId, owner, agentId);
            return;
        }
        for (KnowledgeBaseApproval approval : given) {
            // By content: with other values it would cover this version again once a
            // snippet
            // or a variable is changed back.
            if (approval.agentVersion() == agentVersion || contents.contains(AgentChainDigest.contentOf(approval))) {
                store.revoke(ragId, owner, agentId, approval.agentVersion(), approval.digest());
            }
        }
    }

    /** For a knowledge base that is deleted for good. */
    public void forgetKnowledgeBase(String ragId) {
        store.deleteByKnowledgeBase(ragId);
    }

    /**
     * The current and the deployed agent versions that use a knowledge base, and
     * the agents approved for it that no longer do. For its owner, and for an
     * administrator, who may take an approval back and has to see it for that.
     *
     * @param agentId
     *            with {@code agentVersion}, a version to list in any case, or null.
     *            One that the caller may not open, that does not exist or that does
     *            not use the knowledge base changes nothing in the answer
     */
    public ApprovalOverview overview(String ragId, String agentId, Integer agentVersion) throws IResourceStore.ResourceStoreException {
        RagConfiguration knowledgeBase = personal(ragId, true);
        if (!accessGuard.isAdmin()) {
            ownerGuard.requireOwner(knowledgeBase);
        }
        String owner = knowledgeBase.getOwner();
        List<KnowledgeBaseApproval> approvals = owner == null ? List.of() : store.findByKnowledgeBase(ragId, owner, MAX_FOLLOWED);
        Set<AgentVersion> deployed = deployedVersions();
        Users users = usersOf(ragId, deployed);
        Map<AgentVersion, Boolean> versions = agentId == null || agentVersion == null
                ? users.versions()
                : askedFirst(ragId, new AgentVersion(agentId, agentVersion), users.versions());

        List<AgentApproval> listed = new ArrayList<>();
        Set<String> hidden = new HashSet<>();
        Set<String> using = new HashSet<>();
        boolean more = users.more();
        for (Map.Entry<AgentVersion, Boolean> user : versions.entrySet()) {
            AgentVersion agent = user.getKey();
            using.add(agent.agentId());
            boolean mayOpen = accessGuard.hasAccess(agent.agentId(), AccessLevel.VIEW);
            // One that is approved stays visible: the approval is theirs to take back.
            if (!mayOpen && approvals.stream().noneMatch(approval -> approval.agentId().equals(agent.agentId()))) {
                hidden.add(agent.agentId());
            } else if (listed.size() >= MAX_LISTED) {
                more = true;
            } else {
                AgentApproval described = describe(ragId, agent, user.getValue(), deployed.contains(agent), approvals);
                listed.add(mayOpen ? described : described.withoutDetails());
            }
        }
        Set<String> gone = new HashSet<>();
        for (KnowledgeBaseApproval approval : approvals) {
            if (using.contains(approval.agentId()) || !gone.add(approval.agentId())) {
                continue;
            }
            if (listed.size() >= MAX_LISTED) {
                more = true;
                break;
            }
            boolean mayName = accessGuard.hasAccess(approval.agentId(), AccessLevel.VIEW);
            listed.add(new AgentApproval(approval.agentId(), mayName ? nameOf(approval.agentId()) : null, approval.agentVersion(), false, false,
                    State.UNUSED, approval.agentVersion(), approval.approvedAt(), List.of(), List.of(), List.of(), null, null));
        }
        listed.sort(Comparator.comparing((AgentApproval entry) -> switch (entry.state()) {
            case CHANGED -> 0;
            case WAITING -> 1;
            case APPROVED -> 2;
            case UNUSED -> 3;
        }).thenComparing(entry -> !entry.current()).thenComparing(entry -> entry.name() == null ? entry.agentId() : entry.name()));
        return new ApprovalOverview(listed, hidden.size(), more, ownerGuard.isOwner(knowledgeBase));
    }

    /** First, so that it is not among those cut off. */
    private Map<AgentVersion, Boolean> askedFirst(String ragId, AgentVersion asked, Map<AgentVersion, Boolean> users)
            throws IResourceStore.ResourceStoreException {
        if (asked.version() < 1 || !accessGuard.hasAccess(asked.agentId(), AccessLevel.VIEW)) {
            return users;
        }
        try {
            if (!chainOf(asked.agentId(), asked.version()).personalKnowledgeBases().contains(ragId)) {
                return users;
            }
        } catch (ChainUnreadableException e) {
            if (mayPass(e)) {
                throw new ServiceUnavailableException("The agent could not be read just now. Try again in a moment.");
            }
            if (isMissing(e) && e.getMessage().contains(asked.agentId())) {
                return users;
            }
            // Listed with what is wrong with it.
        }
        Map<AgentVersion, Boolean> ordered = new LinkedHashMap<>();
        ordered.put(asked, users.containsKey(asked) ? users.get(asked) : isNewest(asked));
        users.forEach(ordered::putIfAbsent);
        return ordered;
    }

    private boolean isNewest(AgentVersion agent) throws IResourceStore.ResourceStoreException {
        try {
            IResourceStore.IResourceId newest = agentStore.get().getCurrentResourceId(agent.agentId());
            return newest != null && newest.getVersion() != null && newest.getVersion() == agent.version();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    private AgentApproval describe(String ragId, AgentVersion agent, boolean current, boolean deployed, List<KnowledgeBaseApproval> approvals) {
        List<KnowledgeBaseApproval> own = approvals.stream().filter(approval -> approval.agentId().equals(agent.agentId())).toList();
        KnowledgeBaseApproval last = own.isEmpty() ? null : own.getFirst();
        String name = nameOf(agent.agentId());
        AgentChain chain;
        try {
            chain = chainOf(agent.agentId(), agent.version());
        } catch (BusyException e) {
            // Not one agent after the other, each after a wait.
            throw new ServiceUnavailableException("Many agents are being read at the moment. Try again in a moment.");
        } catch (ChainUnreadableException e) {
            LOGGER.debugf("Agent %s v%d cannot be judged for knowledge base %s: %s", sanitize(agent.agentId()), agent.version(), sanitize(ragId),
                    sanitize(e.getMessage()));
            return new AgentApproval(agent.agentId(), name, agent.version(), current, deployed, last == null ? State.WAITING : State.CHANGED,
                    last == null ? null : last.agentVersion(), last == null ? null : last.approvedAt(), List.of(), List.of(), List.of(),
                    unreadable(e), null);
        }
        String closed = closedToCaller(chain, last != null);
        if (closed != null) {
            return new AgentApproval(agent.agentId(), name, agent.version(), current, deployed, last == null ? State.WAITING : State.CHANGED,
                    last == null ? null : last.agentVersion(), last == null ? null : last.approvedAt(), List.of(), List.of(), List.of(),
                    closed, null);
        }
        String digest = chain.digest().total();
        KnowledgeBaseApproval covering = own.stream().filter(approval -> digest.equals(approval.digest())).findFirst().orElse(null);
        if (covering != null) {
            return new AgentApproval(agent.agentId(), name, agent.version(), current, deployed, State.APPROVED, covering.agentVersion(),
                    covering.approvedAt(), List.of(), List.of(), chain.destinations(), null, digest);
        }
        // Not among the newest, and there are more of them.
        if (approvals.size() >= MAX_FOLLOWED && store.isApproved(ragId, approvals.getFirst().ownerUserId(), agent.agentId(), digest)) {
            return new AgentApproval(agent.agentId(), name, agent.version(), current, deployed, State.APPROVED, null, null, List.of(), List.of(),
                    chain.destinations(), null, digest);
        }
        return new AgentApproval(agent.agentId(), name, agent.version(), current, deployed, last == null ? State.WAITING : State.CHANGED,
                last == null ? null : last.agentVersion(), last == null ? null : last.approvedAt(),
                last == null ? List.of() : chain.digest().changesSince(last),
                last == null ? List.of() : chain.digest().changedValuesSince(last), chain.destinations(),
                chain.obstacle() == null ? null : problemOf(chain.obstacle()), digest);
    }

    /**
     * What whoever saves or deploys this agent version should know: the personal
     * knowledge bases it names and is not approved for. Never fails; what cannot be
     * told here is not searched in the conversation, which says so.
     */
    public List<DeploymentPreflight.Notice> notices(String agentId, Integer version) {
        if (agentId == null || version == null) {
            return List.of();
        }
        List<DeploymentPreflight.Notice> notices = new ArrayList<>();
        try {
            if (known.getIfPresent(new AgentVersion(agentId, version)) == null
                    && !reading(caller(), false, () -> chains.searchesPersonalKnowledgeBase(agentId, version))) {
                return List.of();
            }
            AgentChain chain = chainOf(agentId, version);
            String closed = closedToCaller(chain, false);
            for (String ragId : chain.personalKnowledgeBases()) {
                RagConfiguration knowledgeBase = ragStore.readNewestIncludingDeleted(ragId);
                if (knowledgeBase == null || knowledgeBase.getOwner() == null
                        || closed == null && store.isApproved(ragId, knowledgeBase.getOwner(), agentId, chain.digest().total())) {
                    continue;
                }
                notices.add(closed == null
                        ? noticeFor(ragId, knowledgeBase, agentId, version, chain.obstacle() == null ? null : problemOf(chain.obstacle()))
                        : closedNoticeFor(ragId, knowledgeBase, version, closed));
            }
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.debugf("Could not tell which personal knowledge bases agent %s v%s uses: %s", sanitize(agentId), version,
                    sanitize(e.getMessage()));
        }
        return notices;
    }

    private DeploymentPreflight.Notice noticeFor(String ragId, RagConfiguration knowledgeBase, String agentId, int version, String problem) {
        boolean mine = ownerGuard.isOwner(knowledgeBase);
        String name = nameFor(ragId, knowledgeBase, mine);
        String message;
        if (mine) {
            message = "Your personal knowledge base '" + name + "' is not searched by version " + version + " of this agent until you approve it, "
                    + "because the agent decides which model and which tools receive what is found. "
                    + (problem == null ? "Look at what the agent does, then approve it here or in the knowledge base." : problem);
        } else {
            message = "This agent uses the personal knowledge base '" + name + "', which belongs to somebody else. It is searched only when its "
                    + "owner chats, and only after its owner has approved version " + version + " of this agent. "
                    + (problem == null
                            ? "Ask its owner to approve it: in the Manager under the knowledge base, or with " + requestFor(ragId, agentId, version)
                                    + "."
                            : problem)
                    + " Everything else in the agent works.";
        }
        return new DeploymentPreflight.Notice(NEEDS_APPROVAL, false, message,
                new DeploymentPreflight.PersonalKnowledgeBase(ragId, name, mine, problem == null));
    }

    /**
     * When it cannot be told the caller whether there is an approval: nothing here
     * says that there is one, or that there is none.
     */
    private DeploymentPreflight.Notice closedNoticeFor(String ragId, RagConfiguration knowledgeBase, int version, String closed) {
        boolean mine = ownerGuard.isOwner(knowledgeBase);
        String name = nameFor(ragId, knowledgeBase, mine);
        String message = mine
                ? "Your personal knowledge base '" + name + "' is searched by version " + version + " of this agent only with your approval, and "
                        + "whether that still counts cannot be shown to you. " + closed
                : "This agent uses the personal knowledge base '" + name + "', which belongs to somebody else. It is searched only when its owner "
                        + "chats, and only with its owner's approval of version " + version + " of this agent. Whether there is one cannot be shown "
                        + "to you, because the agent uses variables of a space you are not a member of. Everything else in the agent works.";
        return new DeploymentPreflight.Notice(NEEDS_APPROVAL, false, message,
                new DeploymentPreflight.PersonalKnowledgeBase(ragId, name, mine, false));
    }

    private String nameFor(String ragId, RagConfiguration knowledgeBase, boolean mine) {
        return (mine || accessGuard.hasAccess(ragId, AccessLevel.VIEW)) && knowledgeBase.getName() != null ? knowledgeBase.getName() : ragId;
    }

    /** The request that approves a version, for a message. */
    public static String requestFor(String ragId, String agentId, Integer version) {
        return "PUT /ragstore/rags/" + ragId + "/approvals/" + agentId + "?agentVersion=" + version;
    }

    /** What keeps a version from being approved, and what to do about it. */
    private String problemOf(Obstacle obstacle) {
        String where = describe(obstacle.where());
        return switch (obstacle.why()) {
            case UNNAMED_VALUE -> "This agent version has the expression " + obstacle.setting() + " in " + where + ", which can read prompt "
                    + "snippets and global variables without naming them, so nobody can tell from the text what it uses. Name what it should read, as "
                    + "in {context.name}, {snippets.tone} or {vars.model}; in a loop, use the loop's own name instead of 'this'. If it is meant as "
                    + "plain text, write \\{ instead of {. A path is names between single dots, as in context.city; a result needs a name "
                    + "other than 'vars' and 'snippets'; and a reference such as ${vars:model} is written in one piece. Then approve the new version.";
            case MISSING_VALUE -> "This agent version names " + obstacle.setting() + " in " + where + ", which does not exist or which it may not "
                    + "use, so where the text goes cannot be told. Create it or correct the name, then approve the agent.";
            case FILLED_IN -> "This agent version fills in '" + obstacle.setting() + "' in " + where + " during the conversation, so where the "
                    + "text goes can change from one question to the next. Write the value out, then approve the new version.";
            case NEWEST_VERSION -> "This agent version names " + obstacle.setting() + " without a version in " + where
                    + ", so it follows changes others make there. Write it with its version, as in " + obstacle.setting()
                    + "?version=1, then approve the new version.";
        };
    }

    private String describe(AgentChainReader.Part part) {
        String kind = switch (part.type()) {
            case "ai.labs.agent" -> "the agent";
            case "ai.labs.workflow" -> "the workflow";
            case "ai.labs.llm" -> "the language-model configuration";
            case "ai.labs.httpcalls" -> "the API calls";
            case "ai.labs.mcpcalls" -> "the MCP calls";
            case "ai.labs.rules" -> "the behavior rules";
            case "ai.labs.output" -> "the outputs";
            case "ai.labs.property" -> "the properties";
            case "ai.labs.dictionary" -> "the dictionary";
            default -> "the configuration";
        };
        String name = accessGuard.hasAccess(part.id(), AccessLevel.VIEW) ? nameOf(part.id()) : null;
        return kind + " '" + (name == null ? part.id() : name) + "'";
    }

    private static String unreadable(ChainUnreadableException e) {
        return "Part of this agent version cannot be read, so nobody can say what it does with your documents: " + e.getMessage()
                + ". Repair that, then approve the new version.";
    }

    private static RuntimeException refusal(String agentId, int version, ChainUnreadableException e) {
        if (isMissing(e) && e.getMessage().contains(agentId)) {
            return new NotFoundException("This agent has no version " + version + ".");
        }
        return mayPass(e)
                ? new ServiceUnavailableException("The agent could not be read just now, so nothing was approved. Try again in a moment.")
                : new BadRequestException(unreadable(e));
    }

    private static boolean isMissing(ChainUnreadableException e) {
        return isCausedBy(e, IResourceStore.ResourceNotFoundException.class);
    }

    /** Whether the same read can succeed a moment later. */
    private static boolean mayPass(ChainUnreadableException e) {
        return !isMissing(e) && isCausedBy(e, IResourceStore.ResourceStoreException.class);
    }

    private static boolean isCausedBy(Throwable e, Class<? extends Exception> type) {
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A knowledge base with audience {@code OWNER}, as it is now.
     *
     * @param deletedToo
     *            its approvals can be seen and taken back while a deleted one can
     *            still be restored
     */
    private RagConfiguration personal(String ragId, boolean deletedToo) {
        RagConfiguration knowledgeBase;
        try {
            knowledgeBase = deletedToo
                    ? ragStore.readNewestIncludingDeleted(ragId)
                    : ragStore.read(ragId, ragStore.getCurrentResourceId(ragId).getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            knowledgeBase = null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new ServiceUnavailableException("The knowledge base could not be read just now. Try again in a moment.");
        }
        if (knowledgeBase == null) {
            throw new NotFoundException("There is no such knowledge base.");
        }
        if (!KnowledgeBaseAudience.isOwnerOnly(knowledgeBase)) {
            throw new BadRequestException("This knowledge base answers every user of its agents, so no agent needs an approval. Only one with "
                    + "audience '" + KnowledgeBaseAudience.OWNER + "' does.");
        }
        return knowledgeBase;
    }

    private String nameOf(String id) {
        try {
            DocumentDescriptor descriptor = descriptorStore.readCurrentDescriptor(id);
            return descriptor == null || descriptor.getName() == null || descriptor.getName().isBlank() ? null : descriptor.getName();
        } catch (Exception e) {
            return null;
        }
    }

    // --- Who uses it ---

    /** Agent versions, each with whether it is the agent's newest. */
    private record Users(Map<AgentVersion, Boolean> versions, boolean more) {
    }

    private Set<AgentVersion> deployedVersions() throws IResourceStore.ResourceStoreException {
        Set<AgentVersion> deployed = new HashSet<>();
        for (DeploymentInfo info : deploymentStore.get().readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)) {
            if (info.getAgentId() != null && info.getAgentVersion() != null) {
                deployed.add(new AgentVersion(info.getAgentId(), info.getAgentVersion()));
            }
        }
        return deployed;
    }

    private Users usersOf(String ragId, Set<AgentVersion> deployed) throws IResourceStore.ResourceStoreException {
        Set<String> workflows = new LinkedHashSet<>();
        // By the parser the engine uses, so a step without a version is found too.
        for (DocumentDescriptor descriptor : workflowStore.get().getWorkflowDescriptorsWithRagStep(ragId)) {
            IResourceStore.IResourceId id = descriptor.getResource() == null ? null : RestUtilities.extractResourceId(descriptor.getResource());
            if (id != null && id.getId() != null) {
                workflows.add(WORKFLOW_URI + id.getId() + IRestVersionInfo.versionQueryParam + id.getVersion());
            }
        }
        List<String> versions = new ArrayList<>();
        int newest = newestVersionOf(ragId);
        for (int version = newest; version >= 1 && versions.size() < MAX_FOLLOWED; version--) {
            versions.add(IRestRagStore.resourceURI + ragId + IRestVersionInfo.versionQueryParam + version);
        }
        boolean more = newest > MAX_FOLLOWED;
        ReferringVersions naming = workflowStore.get().findWorkflowVersionsReferencing(versions);
        List<IResourceStore.IResourceId> found = new ArrayList<>(naming.live());
        naming.historical().stream().sorted(Comparator.comparing(IResourceStore.IResourceId::getVersion).reversed()).forEach(found::add);
        for (IResourceStore.IResourceId workflow : found) {
            if (workflows.size() >= MAX_FOLLOWED) {
                more = true;
                break;
            }
            workflows.add(WORKFLOW_URI + workflow.getId() + IRestVersionInfo.versionQueryParam + workflow.getVersion());
        }
        Map<AgentVersion, Boolean> users = new LinkedHashMap<>();
        if (!workflows.isEmpty()) {
            ReferringVersions agents = agentStore.get().findAgentVersionsListing(workflows);
            agents.live().forEach(agent -> users.put(new AgentVersion(agent.getId(), agent.getVersion()), true));
            for (IResourceStore.IResourceId agent : agents.historical()) {
                AgentVersion version = new AgentVersion(agent.getId(), agent.getVersion());
                if (deployed.contains(version)) {
                    users.putIfAbsent(version, false);
                }
            }
        }
        return new Users(users, more);
    }

    private int newestVersionOf(String ragId) {
        try {
            return ragStore.getCurrentResourceId(ragId).getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return 0;
        }
    }
}
