/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore;

/**
 * Bridge between the conversation engine and user-scoped storage. Provides the
 * {@link IUserMemoryStore} and optional
 * {@link AgentConfiguration.UserMemoryConfig} for advanced features.
 */
public interface IPropertiesHandler {

    /**
     * User memory store instance. Non-null when provided by ConversationService.
     */
    IUserMemoryStore getUserMemoryStore();

    /**
     * Writes the memories an earlier turn still owes, refusing those of a user
     * erased since. {@code null} (a handler built without one) writes them through
     * {@link #getUserMemoryStore()} alone.
     */
    default OwedMemoryWriter getOwedMemoryWriter() {
        return null;
    }

    /**
     * User memory config from agent configuration — recall settings, default
     * visibility, guardrails. {@code null} when the agent declares no
     * {@code userMemoryConfig} and does not enable the memory tools.
     */
    default AgentConfiguration.UserMemoryConfig getUserMemoryConfig() {
        return null;
    }

    /**
     * Whether the LLM memory tools are enabled ({@code enableMemoryTools}).
     * Defaults to "a config is present" — the meaning the config alone used to
     * carry.
     */
    default boolean isMemoryToolsEnabled() {
        return getUserMemoryConfig() != null;
    }

    /**
     * Verifies a {@code groupId} found only on an earlier step before the
     * {@code longTerm} boundary scopes group-visible properties to it — see
     * {@link ConversationGroups#resolveGroupIds(IConversationMemory, ConversationGroups.MembershipCheck)}.
     * {@code null} (the default) trusts only the current step's {@code groupId}.
     */
    default ConversationGroups.MembershipCheck getGroupMembershipCheck() {
        return null;
    }

    /**
     * Whether somebody other than its starter reads the discussion
     * {@code discussionId} ({@code DiscussionAudience}): a HUMAN member who is not
     * the starter, or a roster nobody can read. A turn that answers into such a
     * discussion loads and stores none of its user's own memories, only those
     * shared with the group. {@code null} or blank is no discussion: {@code false}.
     * The default cannot read a roster, so any discussion counts as shared.
     */
    default boolean isSharedDiscussion(String discussionId) {
        return discussionId != null && !discussionId.isBlank();
    }

    /** The userId this handler is scoped to. */
    String getUserId();

    /**
     * Whether this conversation's user may have a document library
     * ({@code LibraryIdentity}: verified, or self-asserted only where the operator
     * allows it), so that {@code Conversation.init} may recall the library's memory
     * cards. Decided where the conversation starts, from the principal that starts
     * it: the memory carries no provenance yet while {@code init} runs.
     * {@code false} by default: no cards.
     */
    default boolean isLibraryUser() {
        return false;
    }

    /**
     * Attachment blob store, used at conversation init to resolve server-side
     * metadata for {@code storageRef}-only attachment references. {@code null} when
     * no store is configured.
     */
    default IAttachmentStore getAttachmentStore() {
        return null;
    }

    /**
     * Per-turn cap on the number of attachments forwarded to the LLM. Defaults to
     * {@link ai.labs.eddi.engine.memory.AttachmentContextExtractor#DEFAULT_MAX_ATTACHMENTS_PER_TURN}.
     */
    default int getMaxAttachmentsPerTurn() {
        return AttachmentContextExtractor.DEFAULT_MAX_ATTACHMENTS_PER_TURN;
    }

    /**
     * Resolves the part of a stored file an incoming {@code attachment_N} names
     * ({@code pages}, {@code unit}, {@code split}) when a turn arrives.
     * {@code null} (the default) refuses every part with an
     * {@code attachments:errors} note; it never sends the whole file instead.
     */
    default AttachmentContextExtractor.PartResolver getAttachmentPartResolver() {
        return null;
    }

    /**
     * {@link #getAttachmentPartResolver()} for the turn of {@code memory}, whose
     * remaining time it may use.
     */
    default AttachmentContextExtractor.PartResolver getAttachmentPartResolver(IConversationMemory memory) {
        return getAttachmentPartResolver();
    }

    /**
     * Counts an outcome of a turn's long-term memory writes
     * ({@code eddi_turn_long_term_writes_total{outcome}}), e.g. a make-up write
     * skipped because a newer value is stored. Does nothing by default.
     */
    default void countLongTermWrite(String outcome) {
        // no-op by default
    }
}
