/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.memory.IConversationMemory;

/**
 * Who reads a discussion's answer where it goes back to: the people of the
 * discussion it was started from, and of every discussion that one was started
 * from. A library file handed to the discussion reaches them through the
 * answer, so {@code delegate_to_group} and {@code shareWithGroup} ask here as
 * well as for the discussion's own people.
 *
 * @param discussionId
 *            the discussion the answer goes back to
 * @param people
 *            everybody who reads it besides its starter
 */
public record AnswerReaders(String discussionId, DiscussionPeople people) {

    /**
     * The readers of {@code discussionId}, by the facts the library tools use;
     * {@code null} when there is no such discussion. Without an environment, or
     * when it cannot be read, nobody can tell who they are.
     */
    public static AnswerReaders of(TeamLibraryEnvironment environment, String discussionId, IConversationMemory memory) {
        if (discussionId == null || discussionId.isBlank()) {
            return null;
        }
        GroupFacts facts = environment != null ? environment.audience(discussionId, memory).orElse(null) : null;
        if (facts == null || facts.humanMemberIds() == null) {
            return new AnswerReaders(discussionId, DiscussionPeople.unknown());
        }
        return new AnswerReaders(discussionId,
                DiscussionPeople.of(facts.humanMemberIds().stream().filter(id -> id == null || !id.equals(facts.starterUserId())).toList(),
                        !facts.rosterUnreadable()));
    }

    /**
     * Why a library file must not reach these readers, or {@code null}. A file a
     * conversation owns may always, and so may one their discussion holds already.
     *
     * @param source
     *            the conversation the file is handed on from
     */
    public String refusal(IAttachmentStore store, String rootRef, String source) {
        return holds(store, rootRef) ? null : people.mayReceiveLibraryFile(() -> store.ownerOf(rootRef, source)).verdict().text();
    }

    private boolean holds(IAttachmentStore store, String rootRef) {
        try {
            return store.getMetadata(rootRef, discussionId) != null;
        } catch (AttachmentStoreException | RuntimeException e) {
            return false;
        }
    }
}
