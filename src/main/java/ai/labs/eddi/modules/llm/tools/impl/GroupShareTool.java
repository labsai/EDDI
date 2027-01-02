/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.Resolution;
import ai.labs.eddi.engine.attachments.ShareParties;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.attachments.ShareReason;
import ai.labs.eddi.engine.attachments.ShareResult;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.Verdict;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentBinder;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.AttachmentListings;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.tools.AnswerReaders;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * {@code shareWithGroup} (WP 3.4): a member hands files of its own conversation
 * to the group discussion it is taking part in, so every member can work on
 * them.
 * <p>
 * <strong>Names in, capabilities never (I1).</strong> The model names files of
 * its own conversation's {@link ConversationListing}. The source is the
 * conversation the tool is bound to; the target is the group conversation of
 * this member turn, taken from {@link LiveDiscussionRegistry} for this member
 * conversation — never an argument. The share runs through
 * {@link AttachmentShareService#share} ({@link ShareReason#GROUP_SHARE}) under
 * the member agent's own sharing limits.
 * <p>
 * <strong>People.</strong> A file is refused when the discussion includes or
 * may ask a person who is not the file's owner: for a conversation or
 * personal-library file, one whose principal id is not the owner's user id; a
 * team-library file is refused whenever there is a person, until team
 * membership can be verified; and a file whose owner cannot be determined is
 * refused too (fail closed). Checked before anything is granted, by the rule in
 * {@link DiscussionPeople}.
 * <p>
 * <strong>Cap.</strong> At most {@code maxShared} files per discussion, counted
 * on the group conversation, checked and recorded under its monitor. A file
 * already in the discussion is not shared again.
 * <p>
 * Constructed per turn by {@code GroupShareToolsProvider} — not a CDI bean.
 *
 * @since 6.7.0
 */
@Vetoed
public class GroupShareTool {

    private static final Logger LOGGER = Logger.getLogger(GroupShareTool.class);

    static final String NOT_RUNNING = "The discussion is not running any more, so nothing was shared.";
    static final String EARLIER_UNKNOWN = "The files this discussion already holds could not be read just now, "
            + "so nothing was shared. Try again.";
    static final String WITHHELD_UNKNOWN = "Which files of this conversation are withheld could not be determined just now, "
            + "so nothing was shared. Try again.";
    static final String NO_NAMES = "Name at least one file of this conversation, as listAttachments shows it.";
    static final String REFUSED_OUTSIDER = Verdict.NOT_THE_OWNER.text();
    static final String REFUSED_TEAM = Verdict.TEAM_FILE.text();
    static final String REFUSED_UNKNOWN_OWNER = Verdict.OWNER_UNKNOWN.text();
    static final String REFUSED_ALREADY = "already shared with this discussion";
    static final String REFUSED_VIEW = "a view extracted from a file cannot be shared with the group; share the file itself";

    private final IConversationMemory memory;
    private final AttachmentShareService service;
    private final IAttachmentStore store;
    private final SharePolicy policy;
    private final LiveDiscussionRegistry registry;
    private final String groupConversationId;
    private final DiscussionPeople people;
    private final int maxShared;
    private Supplier<AnswerReaders> answerReaders = () -> null;

    /**
     * @param memory
     *            the member conversation's memory — the source of every share
     * @param service
     *            the share rule
     * @param store
     *            the attachment store the listing and owners are read from
     * @param policy
     *            the member agent's effective sharing limits
     * @param registry
     *            where the running discussion is looked up at call time
     * @param groupConversationId
     *            the discussion of this member turn (membership checked by the
     *            provider, and again at call time)
     * @param people
     *            whom the group's discussions reach, for the rule about people
     * @param maxShared
     *            the effective {@code attachmentConfig.maxSharedPerDiscussion}
     */
    public GroupShareTool(IConversationMemory memory, AttachmentShareService service, IAttachmentStore store, SharePolicy policy,
            LiveDiscussionRegistry registry, String groupConversationId, DiscussionPeople people, int maxShared) {
        this.memory = Objects.requireNonNull(memory, "memory");
        this.service = Objects.requireNonNull(service, "service");
        this.store = store;
        this.policy = Objects.requireNonNull(policy, "policy");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.groupConversationId = groupConversationId;
        this.people = Objects.requireNonNull(people, "people");
        this.maxShared = maxShared;
    }

    /**
     * Who reads this discussion's answer in the one it was started from, asked once
     * per call; {@code null} from it means it was started from none.
     */
    public GroupShareTool withAnswerReaders(Supplier<AnswerReaders> answerReaders) {
        this.answerReaders = answerReaders;
        return this;
    }

    @Tool("Share files of this conversation with the whole group discussion, so every member can read them. "
            + "Each other member receives them on its next turn. Files the group already has are not shared again.")
    public String shareWithGroup(
                                 @P("Files from this conversation to share, each by its exact name as listAttachments shows it (not its ref). "
                                         + "When two files share a name, the reply numbers them with their type and size; pass that number "
                                         + "instead.") List<String> attachments) {
        List<String> names = attachments == null ? List.of() : attachments.stream().filter(n -> n != null && !n.isBlank()).toList();
        if (names.isEmpty()) {
            return NO_NAMES;
        }
        String source = memory.getConversationId();
        GroupConversation gc = registry.getForMember(groupConversationId, source).orElse(null);
        if (gc == null) {
            return NOT_RUNNING;
        }
        if (!GroupAttachmentBinder.restoreEarlierFiles(gc, store)) {
            return EARLIER_UNKNOWN;
        }
        var withheld = AttachmentContextExtractor.withheldFiles(memory, store);
        if (withheld.unresolved()) {
            // The root of a refused view is unknown, so no file is known to be clear of
            // it: nothing goes to the group.
            return WITHHELD_UNKNOWN;
        }
        ConversationListing listing = AttachmentListings.current(memory, store, withheld.refs());
        Resolution resolution = service.resolveNames(listing, names);
        List<ShareResult.Refused> refused = new ArrayList<>(resolution.refused());

        // Once for the call; it reads the calling discussion only for a library file.
        AnswerReaders readers = answerReaders.get();
        List<ConversationListing.Entry> allowed = new ArrayList<>();
        for (ConversationListing.Entry entry : resolution.resolved()) {
            // A view (an extracted image or text stored as its own blob) is not a
            // discussion file a member can be sent; a part of a root is.
            String refusal = isView(entry) ? REFUSED_VIEW : humanRefusal(entry, source, gc, readers);
            if (refusal != null) {
                refused.add(new ShareResult.Refused(entry.displayName(), refusal));
            } else if (GroupAttachmentBinder.isDiscussionFile(gc, entry.selector())) {
                refused.add(new ShareResult.Refused(entry.displayName(), REFUSED_ALREADY));
            } else {
                allowed.add(entry);
            }
        }

        List<ShareResult.Shared> shared = new ArrayList<>();
        if (!allowed.isEmpty()) {
            // Check-then-act on the cap under the discussion's monitor: PARALLEL phases
            // run members at once, and the live instance is the object they share.
            synchronized (gc) {
                int remaining = Math.max(0, maxShared - GroupAttachmentBinder.memberShareCount(gc));
                List<AttachmentSelector> selectors = new ArrayList<>();
                for (ConversationListing.Entry entry : allowed) {
                    // Rechecked here: a parallel member may have shared this file since the
                    // check above, and sharing it again would spend a share and a turn slot.
                    if (GroupAttachmentBinder.isDiscussionFile(gc, entry.selector())) {
                        refused.add(new ShareResult.Refused(entry.displayName(), REFUSED_ALREADY));
                    } else if (selectors.size() < remaining) {
                        selectors.add(entry.selector());
                    } else {
                        refused.add(new ShareResult.Refused(entry.displayName(),
                                "this discussion already holds " + maxShared + " shared files, the most it may"));
                    }
                }
                ShareParties parties = new ShareParties(memory.getUserId(), memory.getAgentId(), memory.getAgentVersion(), null, null);
                ShareResult result = service.share(source, listing, selectors, gc.getId(), ShareReason.GROUP_SHARE, policy, parties);
                refused.addAll(result.refused());
                for (ShareResult.Shared s : result.shared()) {
                    // A unit resolves to pages only in the share: the same pages may already
                    // be the discussion's.
                    if (GroupAttachmentBinder.isDiscussionFile(gc, s.selector())) {
                        refused.add(new ShareResult.Refused(s.fileName(), REFUSED_ALREADY));
                        continue;
                    }
                    GroupAttachmentBinder.addMemberShare(gc, s.selector(), s.fileName(), s.mimeType(), s.sizeBytes(), source,
                            GroupAttachmentBinder.sharedFileDepth(gc), policy.maxDepth());
                    shared.add(s);
                }
            }
        }
        ShareResult outcome = new ShareResult(shared, refused);
        recordShared(outcome.toStepRecords(null, ShareReason.GROUP_SHARE));
        if (!shared.isEmpty()) {
            LOGGER.infof("Member conversation '%s' shared %d file(s) with group conversation '%s'", sanitize(source), shared.size(),
                    sanitize(gc.getId()));
        }
        return reply(outcome);
    }

    private static boolean isView(ConversationListing.Entry entry) {
        return entry.derived() && !entry.selector().storageRef().equals(entry.rootRef());
    }

    /**
     * Why a file may not go to this discussion's people, or {@code null}. Without
     * people there is nobody it could reach outside its owner. A library file must
     * also be for those who read the discussion's answer elsewhere.
     */
    private String humanRefusal(ConversationListing.Entry entry, String source, GroupConversation gc, AnswerReaders readers) {
        String refusal = people.with(gc).mayReceive(() -> store != null ? store.ownerOf(entry.rootRef(), source) : null).verdict().text();
        return refusal != null || readers == null || store == null ? refusal : readers.refusal(store, entry, source);
    }

    private static String reply(ShareResult outcome) {
        StringBuilder sb = new StringBuilder();
        if (!outcome.shared().isEmpty()) {
            sb.append("Shared with the group: ").append(String.join(", ", outcome.shared().stream().map(ShareResult.Shared::fileName).toList()))
                    .append(". The other members receive them on their next turn that is not a task with its own file parts.\n");
        }
        if (!outcome.refused().isEmpty()) {
            sb.append("Not shared:\n");
            for (ShareResult.Refused r : outcome.refused()) {
                sb.append("- ").append(r.requestedName()).append(": ").append(r.reason()).append('\n');
            }
        }
        return sb.isEmpty() ? "Nothing was shared." : sb.toString().stripTrailing();
    }

    /** Appends to {@code attachments:shared} on the current step. */
    private void recordShared(List<Map<String, String>> rows) {
        IWritableConversationStep step = memory.getCurrentStep();
        if (rows.isEmpty() || step == null) {
            return;
        }
        List<Object> all = new ArrayList<>();
        IData<List<Map<String, String>>> existing = step.getData(MemoryKeys.ATTACHMENTS_SHARED);
        if (existing != null && existing.getResult() != null) {
            all.addAll(existing.getResult());
        }
        all.addAll(rows);
        step.storeData(new Data<>(MemoryKeys.ATTACHMENTS_SHARED.key(), all));
    }
}
