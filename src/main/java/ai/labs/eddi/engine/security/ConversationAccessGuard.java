/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.StepAgentVersions;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Stack;
import java.util.function.Predicate;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Single source of truth for <em>who may access a (1:1) conversation</em>,
 * shared by the REST layer ({@code RestAgentEngine}) and the MCP layer
 * ({@code McpConversationTools}).
 * <p>
 * It is the non-HITL sibling of
 * {@link ai.labs.eddi.engine.hitl.HitlAccessGuard}: same composition (delegate
 * role/identity decisions to {@link OwnershipValidator}, resolve the owner
 * through the conversation descriptor), but plain owner-or-admin semantics —
 * the {@code eddi-approver} role grants nothing here, because reading or
 * driving a conversation is not deciding a pending approval.
 * <p>
 * Extracting the check keeps "who may read this conversation" from drifting
 * between the surfaces: a role check alone (e.g. {@code eddi-viewer}) is a
 * coarse gate that says nothing about <em>whose</em> conversation is being
 * read.
 *
 * @author ginccc
 */
@ApplicationScoped
public class ConversationAccessGuard {

    private static final Logger LOGGER = Logger.getLogger(ConversationAccessGuard.class);
    private static final String RESOURCE_TYPE = "conversation";

    private final SecurityIdentity identity;
    private final OwnershipValidator ownershipValidator;
    private final IConversationDescriptorStore conversationDescriptorStore;

    /**
     * Field-injected and optional, so the many tests that build this guard with its
     * constructor keep working and simply have no review access.
     */
    @Inject
    Instance<ConversationReviewPolicy> reviewPolicyInstance;

    /**
     * Where the owner is looked up when a descriptor records none — see
     * {@link #ownerOf}. Field-injected and lazy for the same reasons as
     * {@link #reviewPolicyInstance}; without it, an unowned descriptor stays
     * unowned and is admitted to administrators only.
     */
    @Inject
    Instance<IConversationMemoryStore> conversationMemoryStoreInstance;

    /**
     * The workspace guard that answers "may this caller still use the agent this
     * conversation runs on?" before every turn — see
     * {@link #requireConversationTurnAccess}. Field-injected and lazy for the same
     * reasons as {@link #reviewPolicyInstance}; without it no USE re-check runs.
     */
    @Inject
    Instance<ResourceAccessGuard> resourceAccessGuardInstance;

    /**
     * Shares one descriptor read between the checks of a request — see
     * {@link ConversationDescriptorMemo}. Field-injected for the same reason as
     * {@link #reviewPolicyInstance}; without it, every check reads the store.
     */
    @Inject
    Instance<ConversationDescriptorMemo> descriptorMemoInstance;

    @Inject
    public ConversationAccessGuard(SecurityIdentity identity,
            OwnershipValidator ownershipValidator,
            IConversationDescriptorStore conversationDescriptorStore) {
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
        this.conversationDescriptorStore = conversationDescriptorStore;
    }

    /**
     * Asserts that the caller owns the conversation, or holds {@code eddi-admin}.
     * <p>
     * <b>An unowned conversation fails closed.</b> When the descriptor records no
     * owner, the owner the conversation memory recorded is used instead (see
     * {@link #ownerOf}); when neither records one, only an administrator is
     * admitted. This used to admit every named caller — "legacy data without
     * ownership" — and that was exploitable: the generic descriptor API could
     * rewrite a conversation descriptor without its {@code userId}, after which
     * every authenticated token, role-less ones included, could read and continue
     * somebody else's conversation. The legacy case the exemption existed for is a
     * pre-v5.1.6 descriptor, and that conversation's memory records its owner,
     * which is exactly what the fallback reads. A conversation with no owner
     * anywhere is not something EDDI writes (every start resolves an owner), so
     * nothing legitimate is lost by refusing it.
     * <p>
     * The owner is resolved from the live descriptor, and — when that is gone —
     * from its archived copy. A soft delete ({@code DELETE
     * /conversationstore/conversations/{id}} without {@code deletePermanently})
     * archives the descriptor but keeps the memory snapshot, so a missing live
     * descriptor does <em>not</em> mean a missing conversation. This method used to
     * answer {@code null} ("allowed") in that case, which opened every conversation
     * endpoint — raw memory, {@code say} as the owner, SSE, the tool history, the
     * MCP tools and the audit trail — to every authenticated caller as soon as the
     * owner deleted the conversation.
     * <p>
     * When no descriptor exists at all — the conversation was permanently deleted,
     * swept by retention, never existed, or its descriptor was never written — only
     * an admin is let through (so an operator can still reach the leftovers: an
     * orphaned snapshot, the audit trail of a deleted conversation). Everyone else
     * gets a {@link NotFoundException}: there is no owner to compare against, and
     * an unverifiable owner is not an absent one.
     *
     * @return the conversation owner's userId; {@code null} only for an admin
     *         addressing a conversation that records no owner anywhere, or one that
     *         has no descriptor (the caller's actual operation then produces the
     *         404).
     * @throws ForbiddenException
     *             if the caller is neither the owner nor an admin, if the
     *             conversation records no owner and the caller is not an admin, or
     *             if the descriptor cannot be loaded at all (fail-closed: an
     *             unverifiable owner is not an absent owner).
     * @throws NotFoundException
     *             if no descriptor exists at all and the caller is not an admin
     */
    public String requireConversationOwner(String conversationId) {
        return requireOwner(conversationId, true, null, false);
    }

    /**
     * The owner check every {@code require*Owner*} variant shares: resolve the
     * descriptor (live, else archived), decide what a missing one means, resolve
     * the owner and require the caller to be that owner or an admin.
     *
     * @param adminMayAddressMissing
     *            whether an admin is admitted (with a {@code null} owner) to a
     *            conversation that has no descriptor at all; otherwise that is a
     *            {@link NotFoundException} for everyone
     * @param legacyOwnerLookup
     *            owner source for a descriptor that records none; may be null
     * @param requireAgentUse
     *            whether the caller must also hold {@code USE} on the
     *            conversation's agent (the turn-running variant)
     */
    private String requireOwner(String conversationId, boolean adminMayAddressMissing, LegacyOwnerLookup legacyOwnerLookup,
                                boolean requireAgentUse) {
        var descriptor = resolveDescriptor(conversationId);
        if (descriptor == null) {
            if (adminMayAddressMissing && ownershipValidator.isAdmin(identity)) {
                // Also true when authorization is disabled — unchanged behaviour there.
                LOGGER.debugf("No conversation descriptor for %s — admitted as admin", sanitize(conversationId));
                return null;
            }
            LOGGER.debugf("No conversation descriptor for %s — denying access", sanitize(conversationId));
            throw new NotFoundException("Conversation not found");
        }
        String owner = ownerOf(descriptor, conversationId, legacyOwnerLookup);
        ownershipValidator.requireOwnerOrAdminStrict(identity, owner, RESOURCE_TYPE);
        if (requireAgentUse) {
            requireUseOfConversationAgent(descriptor, conversationId);
        }
        return owner;
    }

    /**
     * {@link #requireConversationOwner}, plus — under enforced workspaces — the
     * {@code USE} check on the agent the conversation runs on, for every request
     * that runs a turn ({@code say}, its streaming twin, a rerun, MCP
     * {@code talk_to_agent}).
     * <p>
     * {@code USE} used to be checked only when a conversation was started (L4).
     * Revoking a share, or turning an agent private, then stopped nobody who
     * already had a conversation open: they could go on talking to it for as long
     * as the conversation lived. Owner and administrator semantics are unchanged —
     * this adds a check, never an admission — and nothing is cached across
     * requests, so a revocation takes effect at the next turn.
     * <p>
     * The agent is read from the conversation descriptor ({@code agentResource}),
     * else from the conversation memory. When neither names one, a
     * non-administrator under enforcement is refused: an agent that cannot be named
     * cannot be checked.
     *
     * @return the conversation owner, as {@link #requireConversationOwner} returns
     *         it
     */
    public String requireConversationTurnAccess(String conversationId) {
        return requireOwner(conversationId, true, null, true);
    }

    private void requireUseOfConversationAgent(ConversationDescriptor descriptor, String conversationId) {
        ResourceAccessGuard guard = resourceAccessGuardInstance != null && resourceAccessGuardInstance.isResolvable()
                ? resourceAccessGuardInstance.get()
                : null;
        if (guard == null || guard.seesEverything()) {
            return;
        }
        String agentId = agentIdOf(descriptor, conversationId);
        if (agentId == null) {
            LOGGER.warnf("Conversation %s names no agent — refusing the turn, since access to its agent cannot be checked",
                    sanitize(conversationId));
            throw new ForbiddenException("Access denied: unable to verify access to this conversation's agent");
        }
        guard.requireAgentUseAccess(agentId);
    }

    /**
     * The id of the agent the conversation runs on: from the descriptor's
     * {@code agentResource}, else from the conversation memory, else {@code null}.
     */
    private String agentIdOf(ConversationDescriptor descriptor, String conversationId) {
        URI agentResource = descriptor.getAgentResource();
        if (agentResource != null) {
            try {
                IResourceId resourceId = RestUtilities.extractResourceId(agentResource);
                if (resourceId != null && resourceId.getId() != null && !resourceId.getId().isBlank()) {
                    return resourceId.getId();
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("Could not read the agent id of conversation %s from its descriptor: %s", sanitize(conversationId),
                        sanitize(e.getMessage()));
            }
        }
        if (conversationMemoryStoreInstance == null || !conversationMemoryStoreInstance.isResolvable()) {
            return null;
        }
        try {
            var summary = conversationMemoryStoreInstance.get().loadListingSummaries(List.of(conversationId)).get(conversationId);
            return summary == null || summary.agentId() == null || summary.agentId().isBlank() ? null : summary.agentId();
        } catch (Exception e) {
            LOGGER.debugf("Could not read the agent id of conversation %s from its memory: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * The conversation's owner: the descriptor's {@code userId}, else — for a
     * descriptor that records none — the owner recorded in the conversation memory.
     * <p>
     * The memory snapshot is written by the engine on every turn and is not
     * reachable through any generic API, so it is the authoritative record when the
     * descriptor has lost (or, before v5.1.6, never had) the owner. The listing
     * ({@code RestConversationStore.conversationAdmits}) has always used the same
     * fallback; every guard now does too, so what a caller can list and what they
     * can open cannot disagree.
     *
     * @param legacyOwnerLookup
     *            an explicit fallback source, or {@code null} for the conversation
     *            memory
     * @return the owner, or {@code null} when neither source records one — or when
     *         the lookup failed, which never widens access: an unowned conversation
     *         is admitted to administrators only
     */
    private String ownerOf(ConversationDescriptor descriptor, String conversationId, LegacyOwnerLookup legacyOwnerLookup) {
        String owner = descriptor.getUserId();
        if (owner != null && !owner.isBlank()) {
            return owner;
        }
        LegacyOwnerLookup lookup = legacyOwnerLookup != null ? legacyOwnerLookup : memoryOwnerLookup();
        return lookup == null ? null : lookUpLegacyOwner(conversationId, lookup);
    }

    private LegacyOwnerLookup memoryOwnerLookup() {
        if (conversationMemoryStoreInstance == null || !conversationMemoryStoreInstance.isResolvable()) {
            return null;
        }
        return id -> {
            var summary = conversationMemoryStoreInstance.get().loadListingSummaries(List.of(id)).get(id);
            return summary == null ? null : summary.userId();
        };
    }

    /**
     * As {@link #requireConversationOwner}, but a conversation that has no
     * descriptor at all is a {@link NotFoundException} for every caller, admins
     * included.
     * <p>
     * {@code requireConversationOwner} returns null for two different situations:
     * an admin addressing a conversation without a descriptor, or an admin
     * addressing a conversation that exists but records no owner anywhere (which
     * nobody else is admitted to). A caller that merely invokes the guard for its
     * side effect therefore cannot tell "no such conversation" from "allowed", and
     * proceeds in both cases. That is harmless where the underlying store 404s on
     * its own, but not for attachments: blobs can outlive the conversation that
     * owned them, so a deleted conversation's id would still reach the store with
     * no ownership established.
     * <p>
     * Use this wherever "the conversation is gone" must stop the request.
     *
     * @return the owner id; {@code null} only for an administrator addressing a
     *         conversation that records no owner anywhere
     */
    public String requireExistingConversationOwner(String conversationId) {
        return requireOwner(conversationId, false, null, false);
    }

    /**
     * The live descriptor, else its archived (soft-deleted) copy, else
     * {@code null}. Every guard variant resolves the owner through this one method
     * so they cannot disagree about whether a conversation still has one.
     *
     * @throws ForbiddenException
     *             when the store fails — fail closed
     */
    private ConversationDescriptor resolveDescriptor(String conversationId) {
        try {
            return ConversationDescriptorMemo.resolve(conversationDescriptorStore, descriptorMemoInstance, conversationId).descriptor();
        } catch (ResourceStoreException e) {
            LOGGER.warnf("Could not load conversation descriptor for ownership check: %s", sanitize(conversationId));
            throw new ForbiddenException("Access denied: unable to verify conversation ownership");
        }
    }

    /**
     * The check for irreversible, state-changing operations (conversation deletion,
     * soft or permanent). Now the same decision as
     * {@link #requireConversationOwner}, which fails closed on an unowned
     * conversation as well; kept as its own entry point so the delete paths say
     * what they need, and so a future relaxation of the read path cannot reach
     * them.
     * <p>
     * The owner is resolved exactly as in {@link #requireConversationOwner} (live
     * descriptor, else the archived copy a soft delete leaves), and a conversation
     * with no descriptor anywhere is admitted to an admin only; everyone else gets
     * a {@link NotFoundException}. So a soft-deleted conversation cannot be
     * permanently deleted by anyone but its owner or an admin.
     *
     * @return the conversation owner's userId, or {@code null} for an admin acting
     *         on an unowned conversation or one with no descriptor (the caller's
     *         actual operation then produces the 404)
     * @throws ForbiddenException
     *             if the caller is neither the owner nor an admin, the conversation
     *             is unowned and the caller is not an admin, or the descriptor
     *             cannot be loaded (fail-closed)
     * @throws NotFoundException
     *             if no descriptor exists at all and the caller is not an admin
     */
    public String requireConversationOwnerStrict(String conversationId) {
        return requireConversationOwnerStrict(conversationId, null);
    }

    /**
     * Where the owner of a pre-v5.1.6 conversation is recorded when its descriptor
     * has none: the memory snapshot's {@code userId}. The listing path
     * ({@code RestConversationStore.conversationAdmits}) already falls back to it,
     * so the strict check must as well — otherwise the recorded owner of a legacy
     * conversation could see it listed but never delete it.
     */
    @FunctionalInterface
    public interface LegacyOwnerLookup {
        /** The owner recorded outside the descriptor, or null when there is none. */
        String ownerOf(String conversationId) throws Exception;
    }

    /**
     * As {@link #requireConversationOwnerStrict(String)}, but when the resolved
     * descriptor (live or archived) records no owner, the owner is looked up
     * through {@code legacyOwnerLookup} before the strict decision. The looked-up
     * owner is then checked exactly like a descriptor owner — the owner or an admin
     * passes, anyone else is refused. When the lookup establishes no owner either
     * (none recorded, or the lookup failed), the conversation stays unowned and
     * only an admin may act on it: a lookup failure never widens access.
     *
     * @param legacyOwnerLookup
     *            fallback owner source for a descriptor without a userId; may be
     *            null, which falls back to the conversation memory (see
     *            {@link #ownerOf})
     */
    public String requireConversationOwnerStrict(String conversationId, LegacyOwnerLookup legacyOwnerLookup) {
        return requireOwner(conversationId, true, legacyOwnerLookup, false);
    }

    /**
     * As {@link #requireConversationOwnerStrict(String)}, for the permanent delete
     * only: a delete that stopped after the descriptor leaves the snapshot, and the
     * user the snapshot names may repeat it. Everyone else, and a snapshot without
     * a user id, gets the {@link NotFoundException} of a conversation that does not
     * exist.
     *
     * @throws ForbiddenException
     *             also when the snapshot could not be read
     */
    public String requireConversationOwnerForPermanentDelete(String conversationId) {
        try {
            return requireConversationOwnerStrict(conversationId);
        } catch (NotFoundException noDescriptor) {
            LegacyOwnerLookup snapshot = memoryOwnerLookup();
            if (snapshot == null) {
                throw noDescriptor;
            }
            String owner;
            try {
                owner = snapshot.ownerOf(conversationId);
            } catch (Exception e) {
                LOGGER.warnf("Could not load the owner of conversation %s from its memory: %s", sanitize(conversationId), sanitize(e.getMessage()));
                throw new ForbiddenException("Access denied: unable to verify conversation ownership");
            }
            if (!ownershipValidator.isOwner(identity, owner)) {
                throw noDescriptor;
            }
            return owner;
        }
    }

    private static String lookUpLegacyOwner(String conversationId, LegacyOwnerLookup legacyOwnerLookup) {
        try {
            return legacyOwnerLookup.ownerOf(conversationId);
        } catch (Exception e) {
            // Fail closed: an owner we could not read is treated as no owner, which the
            // strict check admits to an admin only.
            LOGGER.warnf("Could not resolve the legacy owner of conversation %s: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * As {@link #requireConversationOwner}, but also admits somebody who maintains
     * the conversation's agent, when at least one of its turns ran on a version
     * that opted in to conversation review — see {@link ConversationReviewPolicy}.
     * <p>
     * For <b>reading</b> only. Continuing, deleting or otherwise acting on a
     * conversation stays with its owner, so every write path keeps calling
     * {@link #requireConversationOwner}. Each review read is logged naming the
     * reader, because it is one person reading another's conversation.
     */
    public String requireConversationReader(String conversationId) {
        return requireConversationRead(conversationId).ownerId();
    }

    /**
     * Who may read a conversation, and on what grounds.
     *
     * @param ownerId
     *            the conversation's owner
     * @param review
     *            {@code true} when the caller was admitted as a reviewing
     *            maintainer rather than as the owner or an administrator — the
     *            caller then sees the dialogue of the reviewable turns only
     *            ({@link #retainReviewableSteps}) and nothing of the person's
     *            stored properties
     */
    public record ConversationRead(String ownerId, boolean review) {
    }

    /**
     * As {@link #requireConversationReader}, also saying whether the caller got in
     * as a reviewer, so a read surface can show a reviewer less than the owner.
     */
    public ConversationRead requireConversationRead(String conversationId) {
        try {
            return new ConversationRead(requireConversationOwner(conversationId), false);
        } catch (ForbiddenException denied) {
            ConversationReviewPolicy policy = reviewPolicy();
            if (policy == null) {
                throw denied;
            }
            try {
                var descriptor = conversationDescriptorStore.readDescriptor(conversationId, 0);
                if (descriptor != null && canReviewConversation(conversationId, descriptor)) {
                    LOGGER.infof("[REVIEW] '%s' read conversation %s of agent %s (conversation review is enabled for it)",
                            sanitize(identity.getPrincipal() == null ? null : identity.getPrincipal().getName()), sanitize(conversationId),
                            sanitize(reviewedAgentId(descriptor, conversationId)));
                    return new ConversationRead(ownerOf(descriptor, conversationId, null), true);
                }
            } catch (ResourceNotFoundException | ResourceStoreException e) {
                LOGGER.debugf("Could not check review access to %s: %s", sanitize(conversationId), e.getMessage());
            }
            throw denied;
        }
    }

    /**
     * The agent a review read is checked against: the descriptor's, else — for a
     * legacy descriptor an earlier 6.x rewrote without it — the one the
     * conversation memory records, as the listing resolves it
     * ({@code RestConversationStore.conversationAdmits}), so a conversation the
     * listing showed a reviewer can also be opened. {@code null} when neither names
     * an agent. Its version is deliberately not used: it is the one the
     * conversation runs on now.
     */
    private String reviewedAgentId(ConversationDescriptor descriptor, String conversationId) {
        if (descriptor.getAgentResource() != null) {
            IResourceId resourceId = RestUtilities.extractResourceId(descriptor.getAgentResource());
            return resourceId == null ? null : resourceId.getId();
        }
        if (conversationMemoryStoreInstance == null || !conversationMemoryStoreInstance.isResolvable()) {
            return null;
        }
        try {
            var summary = conversationMemoryStoreInstance.get().loadListingSummaries(List.of(conversationId)).get(conversationId);
            return summary == null || summary.agentId() == null || summary.agentId().isBlank() ? null : summary.agentId();
        } catch (Exception e) {
            LOGGER.debugf("Could not read the agent of conversation %s from its memory: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * How much of a conversation a reviewer may read.
     *
     * @param stepIndexes
     *            the positions of the steps they may, from 0, ascending
     * @param total
     *            how many steps it has
     */
    public record ReviewScope(List<Integer> stepIndexes, int total) {

        public ReviewScope {
            stepIndexes = List.copyOf(stepIndexes);
        }

        /** Whether nothing of the conversation has to be withheld. */
        public boolean complete() {
            return withheld() == 0;
        }

        /** How many steps are withheld. */
        public int withheld() {
            return total - stepIndexes.size();
        }
    }

    /**
     * What the caller may review of these conversations with one agent — the
     * listing counterpart of {@link #requireConversationReader}. Decided on the
     * version each step records, never on the one the conversation runs on now.
     *
     * @return an entry per conversation with at least one reviewable step; empty
     *         for a caller who does not maintain the agent, and when the steps
     *         cannot be read
     */
    public Map<String, ReviewScope> reviewScopes(String agentId, Collection<String> conversationIds) {
        ConversationReviewPolicy policy = reviewPolicy();
        if (policy == null || agentId == null || conversationIds.isEmpty() || conversationMemoryStoreInstance == null
                || !conversationMemoryStoreInstance.isResolvable() || !mayReviewAgent(agentId)) {
            return Map.of();
        }
        Map<String, List<Set<Integer>>> stepVersions;
        try {
            stepVersions = conversationMemoryStoreInstance.get().loadStepAgentVersions(conversationIds);
        } catch (ResourceStoreException | RuntimeException e) {
            LOGGER.warnf("Could not read which versions the conversations of agent %s ran on; none is open to review: %s", sanitize(agentId),
                    sanitize(e.getMessage()));
            return Map.of();
        }
        // One test for all of them, so each version is asked for once.
        Predicate<Set<Integer>> reviewable = policy.reviewableTurns(agentId);
        Map<String, ReviewScope> scopes = new HashMap<>();
        stepVersions.forEach((conversationId, steps) -> {
            ReviewScope scope = scopeOf(steps, reviewable);
            if (!scope.stepIndexes().isEmpty()) {
                scopes.put(conversationId, scope);
            }
        });
        return scopes;
    }

    private static ReviewScope scopeOf(List<Set<Integer>> steps, Predicate<Set<Integer>> reviewable) {
        List<Integer> indexes = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) {
            if (reviewable.test(steps.get(index))) {
                indexes.add(index);
            }
        }
        return new ReviewScope(indexes, steps.size());
    }

    /**
     * Whether the caller may review at least one step of this conversation.
     */
    public boolean canReviewConversation(String conversationId, ConversationDescriptor descriptor) {
        return reviewScope(conversationId, descriptor).isPresent();
    }

    /**
     * What the caller may review of this conversation; empty when nothing.
     */
    public Optional<ReviewScope> reviewScope(String conversationId, ConversationDescriptor descriptor) {
        String agentId = reviewedAgentId(descriptor, conversationId);
        return Optional.ofNullable(reviewScopes(agentId, List.of(conversationId)).get(conversationId));
    }

    /**
     * Cuts a freshly loaded conversation down to what a reviewer may read: the
     * steps that ran on versions with review enabled, and their outputs. What the
     * conversation holds about other steps goes too — the undone ones, and a
     * pending approval when the last step is withheld. Outputs are matched to steps
     * by position, so a document whose lists differ in length gives no outputs at
     * all.
     * <p>
     * Changes {@code snapshot}; never store it afterwards.
     *
     * @return where the kept steps stood, and how many there were
     * @throws ForbiddenException
     *             when no step may be read
     */
    public ReviewScope retainReviewableSteps(ConversationMemorySnapshot snapshot) {
        String agentId = snapshot.getAgentId();
        List<ConversationStepSnapshot> steps = snapshot.getConversationSteps();
        List<ConversationOutput> outputs = snapshot.getConversationOutputs();
        boolean paired = steps.size() == outputs.size();
        List<ConversationStepSnapshot> keptSteps = new ArrayList<>();
        List<ConversationOutput> keptOutputs = new ArrayList<>();
        ReviewScope scope = maintainsAgent(agentId)
                ? scopeOf(StepAgentVersions.ofSteps(steps), reviewPolicy().reviewableTurns(agentId))
                : new ReviewScope(List.of(), steps.size());
        if (scope.stepIndexes().isEmpty()) {
            throw new ForbiddenException("Access denied: no turn of this conversation is open to review");
        }
        for (int index : scope.stepIndexes()) {
            keptSteps.add(steps.get(index));
            if (paired) {
                keptOutputs.add(outputs.get(index));
            }
        }
        snapshot.setConversationSteps(keptSteps);
        snapshot.setConversationOutputs(keptOutputs);
        snapshot.setRedoCache(new Stack<>());
        if (scope.stepIndexes().getLast() != scope.total() - 1) {
            snapshot.setHitlPausedAt(null);
            snapshot.setHitlPauseType(null);
            snapshot.setHitlPendingToolCalls(null);
        }
        return scope;
    }

    /**
     * Whether the caller can have anything to review with this agent: they maintain
     * it, and one of its versions may have review enabled. Reads no conversation,
     * so a listing asks it before it looks at other people's.
     */
    public boolean mayReviewAgent(String agentId) {
        return maintainsAgent(agentId) && reviewPolicy().mayHaveReviewableTurns(agentId);
    }

    /**
     * Whether the caller maintains this agent — the precondition for reviewing any
     * of its conversations, before the per-version opt-in is looked at. A caller
     * for whom this is {@code false} can review none of the agent's conversations.
     */
    public boolean maintainsAgent(String agentId) {
        ConversationReviewPolicy policy = reviewPolicy();
        return policy != null && agentId != null && policy.maintains(agentId);
    }

    private ConversationReviewPolicy reviewPolicy() {
        return reviewPolicyInstance != null && reviewPolicyInstance.isResolvable() ? reviewPolicyInstance.get() : null;
    }

    /**
     * Non-throwing counterpart of {@link #requireConversationOwner} for filtering
     * listings, where a denied entry must be omitted rather than raise. It admits
     * exactly what {@code requireConversationOwner} admits — admin or owner; a
     * conversation that records no owner is admin-only, as there — so a caller
     * never lists a conversation they could not read, nor reads one they could not
     * list.
     *
     * @param conversationOwnerId
     *            the conversation's owner — the descriptor's, or for a descriptor
     *            without one the owner its memory recorded (may be null)
     */
    public boolean canAccessConversation(String conversationOwnerId) {
        if (ownershipValidator.isAdmin(identity)) {
            // Also true when authorization is disabled — every caller sees everything.
            return true;
        }
        if (conversationOwnerId == null || conversationOwnerId.isBlank()) {
            // No owner anywhere: fail closed, as requireConversationOwner does.
            return false;
        }
        return ownershipValidator.isOwner(identity, conversationOwnerId);
    }

    /**
     * Whether the caller sees every conversation regardless of owner — an admin, or
     * anyone at all when authorization is disabled. Lets a listing skip owner
     * filtering (and the over-fetching it needs) entirely.
     */
    public boolean seesAllConversations() {
        return ownershipValidator.isAdmin(identity);
    }

    /**
     * Whether authorization is enforced at all. When it is not, every caller is
     * effectively an administrator and no owner scoping applies.
     */
    public boolean authorizationEnabled() {
        return ownershipValidator.isAuthEnabled();
    }

    /**
     * The calling principal's name, to attribute an action on a conversation in the
     * audit trail (G4) — e.g. the {@code hitl.approval} cancellation written when a
     * delete or bulk end terminates a pending approval. Falls back to
     * {@code fallbackActor} when there is no named caller: anonymous, a nameless
     * token, or no request context at all.
     */
    public String callerActor(String fallbackActor) {
        try {
            var principal = identity == null || identity.isAnonymous() ? null : identity.getPrincipal();
            String name = principal == null ? null : principal.getName();
            return name == null || name.isBlank() ? fallbackActor : name;
        } catch (ContextNotActiveException e) {
            return fallbackActor;
        }
    }

    /**
     * The owner a listing of the caller's own conversations matches: the caller's
     * principal name, which a conversation they start records as its owner.
     * {@code null} without a named caller and with authorization disabled, where a
     * conversation records the userId the client passed (or a generated anonymous
     * one) rather than the principal, so there is no owner to match.
     */
    public String ownConversationsOwner() {
        return ownershipValidator.isAuthEnabled() ? callerActor(null) : null;
    }

    /**
     * Resolves the owner to stamp on a <em>new</em> conversation: the caller's own
     * identity, unless an admin explicitly starts one on another user's behalf.
     * <p>
     * Without this, a conversation started with a {@code null} userId is persisted
     * under a generated {@code anonymous-*} id that matches no principal — it would
     * belong to nobody and {@link #requireConversationOwner} could never admit its
     * own creator.
     *
     * @throws ForbiddenException
     *             if a non-admin caller tries to start a conversation as another
     *             user
     */
    public String resolveOwnerUserId(String requestedUserId) {
        return ownershipValidator.validateAndResolveUserId(identity, requestedUserId);
    }
}
