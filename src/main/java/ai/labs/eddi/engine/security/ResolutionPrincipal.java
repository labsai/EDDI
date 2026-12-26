/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import java.util.Set;

/**
 * Whose authority a per-user credential is resolved under for the turn
 * currently executing — and how much that identity is actually worth.
 * <p>
 * A bare user id does not say who asserted it.
 * {@code authorization.enabled=true} was being read as proof that the
 * conversation's user id had been verified, and it is not: the
 * OpenAI-compatible {@code /v1} adapter, in api-key mode with
 * {@code eddi.openai-compat.trust-user-headers=true} (the shipped default),
 * believes a caller-supplied {@code X-OpenWebUI-User-Id} verbatim once the
 * shared key matches. A holder of that one key can therefore open a
 * conversation as any user, and anything that trusts the conversation's user id
 * will hand them that user's live SaaS tokens. Carrying the provenance next to
 * the id is what lets {@code ConnectionResolver} tell those two populations
 * apart at the moment it releases a credential.
 * <p>
 * Distinct from {@link CallerIdentity}, which describes whoever is driving the
 * current HTTP request. The two differ on a HITL resume — the request belongs
 * to the approver, the conversation to the user who asked — which is exactly
 * the case a credential decision must not read from the thread's request
 * identity.
 *
 * @param userId
 *            the conversation's user id, or {@code null} when the turn has none
 * @param provenance
 *            how that id came to be; {@code null} counts as not verified
 * @param origin
 *            the channel that taints the conversation this turn belongs to
 *            ({@link TurnOrigin#EMAIL}), or {@code null}. It rides on the
 *            principal because the principal is what every dispatch already
 *            carries: bound per turn from stored memory, propagated to worker
 *            threads, inherited by the conversations a turn starts. Unlike
 *            {@link #provenance()} a child inherits it whatever its user id is:
 *            the taint only narrows what a turn may do, so losing it is the
 *            failure, never keeping it.
 * @param toolCeiling
 *            the only tool names the turn may call ({@link TurnToolCeiling}),
 *            set by an email sender role; {@code null} for no ceiling.
 *            Inherited like {@code origin}, for the same reason.
 * @param sharedDiscussion
 *            whether the turn recorded, when it started, that it answers into a
 *            group discussion somebody other than this user reads
 *            ({@code DiscussionAudience}). Set for the work of the turn's tasks
 *            by the lifecycle; it rides on the principal for the reason
 *            {@code origin} does. It only narrows: such a turn is not handed
 *            the user's own linked accounts.
 * @param discussionId
 *            the group discussion the turn answers into, or {@code null}. Set
 *            with {@code sharedDiscussion}, so the roster can be read again at
 *            the moment a credential would be released: a person can join while
 *            the turn runs.
 */
public record ResolutionPrincipal(String userId, Provenance provenance, String origin, Set<String> toolCeiling, boolean sharedDiscussion,
        String discussionId) {

    /** A principal of a turn only its user reads. */
    public ResolutionPrincipal(String userId, Provenance provenance, String origin, Set<String> toolCeiling) {
        this(userId, provenance, origin, toolCeiling, false, null);
    }

    /** A principal without an origin taint. */
    public ResolutionPrincipal(String userId, Provenance provenance) {
        this(userId, provenance, null, null);
    }

    /** A principal without a tool ceiling. */
    public ResolutionPrincipal(String userId, Provenance provenance, String origin) {
        this(userId, provenance, origin, null);
    }

    public ResolutionPrincipal {
        toolCeiling = toolCeiling == null ? null : Set.copyOf(toolCeiling);
        discussionId = discussionId == null || discussionId.isBlank() ? null : discussionId;
    }

    /**
     * This principal for a turn that answers into the discussion
     * {@code discussionId}; see {@link #sharedDiscussion()} and
     * {@link #discussionId()}. Never clears what is already recorded.
     */
    public ResolutionPrincipal inDiscussion(String discussionId, boolean sharedAtStart) {
        return new ResolutionPrincipal(userId, provenance, origin, toolCeiling, sharedDiscussion || sharedAtStart,
                discussionId != null && !discussionId.isBlank() ? discussionId : this.discussionId);
    }

    /**
     * This principal for a turn other people read; see {@link #sharedDiscussion()}.
     */
    public ResolutionPrincipal inSharedDiscussion() {
        return inDiscussion(null, true);
    }

    /**
     * Whether a mail started the conversation this turn belongs to, or one that
     * started it ({@link TurnOrigin}).
     */
    public boolean isEmailOrigin() {
        return TurnOrigin.EMAIL.equals(origin);
    }

    /**
     * How much an identity is worth for a credential decision.
     * <p>
     * Two values, because the only question that matters is whether something
     * authenticated this user id. A finer taxonomy — which surface, which proxy —
     * belongs in the connection's own configuration, where an operator can say that
     * they trust it, rather than in a value the engine derives.
     */
    public enum Provenance {

        /**
         * An authenticated identity produced this user id: it matched the principal of
         * the request that created the conversation.
         */
        VERIFIED,

        /**
         * Nobody authenticated this user id. It was self-asserted by the caller, taken
         * from a trusted-proxy header, generated for an anonymous session, or the
         * conversation predates provenance being recorded at all.
         */
        SELF_ASSERTED
    }

    /**
     * Whether this principal may be handed a {@code PER_USER} credential without an
     * explicit per-connection opt-in.
     */
    public boolean isVerified() {
        return provenance == Provenance.VERIFIED && hasUserId();
    }

    /** Whether there is a user id to resolve a grant under at all. */
    public boolean hasUserId() {
        return userId != null && !userId.isBlank();
    }
}
