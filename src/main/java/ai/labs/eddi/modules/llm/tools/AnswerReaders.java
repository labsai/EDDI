/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.SelectorResolver;
import ai.labs.eddi.engine.documents.SelectorResolver.PageRange;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.CallingDiscussion;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.Verdict;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Who reads a discussion's answer where it goes back to: the people of the
 * discussion it was started from, those of its nested groups, and the same of
 * every discussion that one was started from. A library file handed to the
 * discussion reaches them through the answer, so {@code delegate_to_group} and
 * {@code shareWithGroup} ask here as well as for the discussion's own people.
 * <p>
 * Made for one tool call: the discussions are read once, when the first library
 * file asks, and not at all for files a conversation owns.
 */
public final class AnswerReaders {

    private final TeamLibraryEnvironment environment;
    private final String discussionId;
    private DiscussionPeople people;
    private Set<AttachmentSelector> files;

    private AnswerReaders(TeamLibraryEnvironment environment, String discussionId) {
        this.environment = environment;
        this.discussionId = discussionId;
    }

    /**
     * The readers of {@code discussionId}; {@code null} when there is no such
     * discussion. Without an environment, or when it cannot be read, nobody can
     * tell who they are.
     */
    public static AnswerReaders of(TeamLibraryEnvironment environment, String discussionId) {
        return discussionId == null || discussionId.isBlank() ? null : new AnswerReaders(environment, discussionId);
    }

    /**
     * Why a library file must not reach these readers, or {@code null}. A file a
     * conversation owns may always, and so may one their discussion holds already:
     * the whole file, or at least the pages handed on. A chapter named only by its
     * label counts as held only with the whole file.
     *
     * @param source
     *            the conversation the file is handed on from
     */
    public String refusal(IAttachmentStore store, ConversationListing.Entry entry, String source) {
        OwnerRef owner = ownerOf(store, entry.rootRef(), source);
        if (owner != null && owner.scope() == OwnerScope.CONVERSATION) {
            return null;
        }
        read();
        Verdict verdict = people.mayReceiveLibraryFile(() -> owner).verdict();
        return verdict == Verdict.ALLOWED || holds(store, entry) ? null : text(verdict);
    }

    private void read() {
        if (people != null) {
            return;
        }
        CallingDiscussion discussion = environment != null ? environment.callingDiscussion(discussionId).orElse(null) : null;
        if (discussion == null) {
            people = DiscussionPeople.unknown();
            files = Set.of();
            return;
        }
        GroupFacts facts = discussion.facts();
        people = DiscussionPeople.of(facts.humanMemberIds().stream().filter(id -> id == null || !id.equals(facts.starterUserId())).toList(),
                !facts.rosterUnreadable());
        files = discussion.files();
    }

    /** Says where the people are; names nobody. */
    private static String text(Verdict verdict) {
        return switch (verdict) {
            case ALLOWED -> null;
            case PEOPLE_UNKNOWN -> "the answer goes back to the calling discussion, and the people there cannot be determined just now";
            case OWNER_UNKNOWN -> "the owner of this file cannot be determined, and the answer goes back to the calling discussion, which "
                    + "includes or may ask a person";
            case TEAM_FILE -> "this is a team file, and the answer goes back to the calling discussion, where the team membership of the "
                    + "people cannot be verified";
            case NOT_THE_OWNER -> "the answer goes back to the calling discussion, which includes or may ask a person who is not this "
                    + "file's owner";
        };
    }

    private static OwnerRef ownerOf(IAttachmentStore store, String rootRef, String source) {
        try {
            return store.ownerOf(rootRef, source);
        } catch (AttachmentStoreException | RuntimeException e) {
            return null;
        }
    }

    private boolean holds(IAttachmentStore store, ConversationListing.Entry entry) {
        if (!covered(entry)) {
            return false;
        }
        try {
            return store.getMetadata(entry.rootRef(), discussionId) != null;
        } catch (AttachmentStoreException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether the discussion's parts of the file add up to what is asked. Access is
     * granted for the whole file, so one check of it ({@link #holds}) stands for
     * every part.
     */
    private boolean covered(ConversationListing.Entry entry) {
        AttachmentSelector asked = entry.selector();
        if (files.contains(asked) || files.contains(AttachmentSelector.wholeFile(entry.rootRef()))) {
            return true;
        }
        PageRange wanted = pagesOf(asked);
        if (wanted == null) {
            return false;
        }
        List<PageRange> held = files.stream().filter(file -> Objects.equals(file.storageRef(), asked.storageRef())).map(AnswerReaders::pagesOf)
                .filter(Objects::nonNull).sorted(Comparator.comparingInt(PageRange::from)).toList();
        int missing = wanted.from();
        for (PageRange range : held) {
            if (range.from() <= missing) {
                missing = Math.max(missing, range.to() + 1);
            }
        }
        return missing > wanted.to();
    }

    /** {@code null} without pages, or when they are not a range. */
    private static PageRange pagesOf(AttachmentSelector part) {
        try {
            return part.pages() == null ? null : SelectorResolver.parsePages(part.pages());
        } catch (SelectorException e) {
            return null;
        }
    }
}
