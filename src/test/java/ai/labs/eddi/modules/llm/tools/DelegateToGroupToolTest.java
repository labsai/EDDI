/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDepthExceededException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.attachments.ShareResult;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentBinder;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * WP-7.5: the guards of {@code delegateToGroup}, in order, and what it hands to
 * the discussion start.
 */
@DisplayName("DelegateToGroupTool")
class DelegateToGroupToolTest {

    private static final String SOURCE = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GROUP = "0123456789abcdef01234567";
    private static final String OTHER_GROUP = "fedcba9876543210fedcba98";
    private static final String OWN_GROUP = "111111111111111111111111";
    private static final String GC_ID = "cccccccccccccccccccccccc";
    private static final String REPORT = "0123456789abcdef0123abcd";
    private static final String USER = "user-1";

    /** Records every start; answers with a finished discussion. */
    private static final class FakeLauncher implements GroupDiscussionLauncher {
        final List<String> groups = new ArrayList<>();
        final List<Integer> depths = new ArrayList<>();
        final List<String> sources = new ArrayList<>();
        final List<String> users = new ArrayList<>();
        List<Attachment> attachments;
        final List<int[]> shareHops = new ArrayList<>();
        int maxDepth = 3;
        Callable<GroupConversation> behaviour;
        GroupConversationState state = GroupConversationState.COMPLETED;
        boolean fireStart = true;

        @Override
        public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                   GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                   String sourceConversationId, int shareDepth, int shareDepthMax) {
            shareHops.add(new int[]{shareDepth, shareDepthMax});
            return prepare(groupId, question, userId, depth, listener, attachments, sourceConversationId);
        }

        @Override
        public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                   GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                   String sourceConversationId) {
            groups.add(groupId);
            depths.add(depth);
            sources.add(sourceConversationId);
            users.add(userId);
            this.attachments = attachments;
            if (behaviour != null) {
                return () -> {
                    if (fireStart) {
                        listener.onGroupStart(new GroupConversationEventSink.GroupStartEvent(GC_ID, groupId, question, "ROUND_TABLE", 1,
                                List.of()));
                    }
                    return behaviour.call();
                };
            }
            return () -> {
                listener.onGroupStart(new GroupConversationEventSink.GroupStartEvent(GC_ID, groupId, question, "ROUND_TABLE", 1,
                        List.of()));
                var gc = new GroupConversation();
                gc.setId(GC_ID);
                gc.setState(state);
                gc.setSynthesizedAnswer("SYNTHESIS-TEXT");
                List<AttachmentSelector> selectors = new ArrayList<>();
                for (Attachment a : attachments) {
                    selectors.add(AttachmentSelector.fromAttachment(a));
                }
                gc.setAttachmentSelectors(selectors);
                return gc;
            };
        }

        @Override
        public int maxDepth() {
            return maxDepth;
        }
    }

    private FakeLauncher launcher;
    private DynamicAgentConfig config;

    @BeforeEach
    void setUp() {
        launcher = new FakeLauncher();
        config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowedGroupTargets(List.of(GROUP));
    }

    private DelegateToGroupTool tool(BiPredicate<String, String> useCheck, int depth, AttachmentShareBinding binding) {
        return new DelegateToGroupTool(launcher, USER, SOURCE, config, depth, OWN_GROUP, useCheck, TurnCounter.local(), binding, 5_000);
    }

    private DelegateToGroupTool tool() {
        return tool((id, user) -> true, 0, null);
    }

    @Test
    @DisplayName("an allowed group: started one level deeper, as the bound user, from the bound conversation; the answer returned")
    void allowedGroupStartsAndAnswers() {
        String result = tool((id, user) -> true, 1, null).delegateToGroup(GROUP, "summarize");

        assertEquals(List.of(GROUP), launcher.groups);
        assertEquals(List.of(2), launcher.depths);
        assertEquals(List.of(SOURCE), launcher.sources);
        assertEquals(List.of(USER), launcher.users);
        assertTrue(result.contains("SYNTHESIS-TEXT"), result);
        assertTrue(result.contains(GC_ID), result);
    }

    @Test
    @DisplayName("an empty or absent allow-list refuses every group")
    void emptyAllowListRefuses() {
        for (List<String> targets : Arrays.<List<String>>asList(null, List.of(), List.of(" "))) {
            config.setAllowedGroupTargets(targets);
            String result = tool().delegateToGroup(GROUP, "summarize");
            assertTrue(result.startsWith("⚠️ Delegating to a group is not enabled"), result);
        }
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("a group outside the allow-list is refused and nothing starts")
    void groupOutsideAllowListRefused() {
        String result = tool().delegateToGroup(OTHER_GROUP, "summarize");

        assertTrue(result.contains("is not an allowed delegation target"), result);
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("dynamic agents off: refused")
    void disabledPolicyRefuses() {
        config.setEnabled(false);

        assertTrue(tool().delegateToGroup(GROUP, "x").startsWith("⚠️ Delegating to a group is not enabled"));
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("the user may not use the group: refused before anything starts; the check is asked about this group and this user")
    void useCheckRefuses() {
        List<String> asked = new ArrayList<>();
        String result = tool((id, user) -> {
            asked.add(id + "|" + user);
            return false;
        }, 0, null).delegateToGroup(GROUP, "summarize");

        assertTrue(result.contains("is not available to this user"), result);
        assertEquals(List.of(GROUP + "|" + USER), asked);
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("the group this discussion belongs to cannot be started from inside itself")
    void ownGroupRefused() {
        config.setAllowedGroupTargets(List.of(OWN_GROUP));

        assertTrue(tool().delegateToGroup(OWN_GROUP, "x").contains("cannot be started from inside itself"));
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("one level more than eddi.groups.max-depth: refused")
    void depthRefused() {
        launcher.maxDepth = 2;

        assertTrue(tool((id, user) -> true, 2, null).delegateToGroup(GROUP, "x").contains("Maximum group depth (2)"));
        assertTrue(launcher.groups.isEmpty());
        assertTrue(tool((id, user) -> true, 1, null).delegateToGroup(GROUP, "x").contains("SYNTHESIS-TEXT"));
    }

    @Test
    @DisplayName("maxDelegationsPerTask bounds the starts of one task in one turn")
    void perTaskCapRefuses() {
        config.setMaxDelegationsPerTask(1);
        var t = tool();

        assertTrue(t.delegateToGroup(GROUP, "x").contains("SYNTHESIS-TEXT"));
        assertTrue(t.delegateToGroup(GROUP, "x").contains("Maximum delegations for this task (1)"));
        assertEquals(1, launcher.groups.size());
    }

    @Test
    @DisplayName("a paused or failed discussion is reported as a status, never as the answer")
    void pausedAndFailedAreStatuses() {
        launcher.state = GroupConversationState.AWAITING_APPROVAL;
        String paused = tool().delegateToGroup(GROUP, "x");
        assertTrue(paused.startsWith("PAUSED"), paused);
        assertFalse(paused.contains("SYNTHESIS-TEXT"), paused);

        launcher.state = GroupConversationState.FAILED;
        String failed = tool().delegateToGroup(GROUP, "x");
        assertTrue(failed.contains("ended without an answer (status: FAILED)"), failed);
        assertFalse(failed.contains("SYNTHESIS-TEXT"), failed);
    }

    @Test
    @DisplayName("a discussion that outlasts the wait: its id and status, and it keeps running")
    void timeoutReturnsIdAndStatus() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        launcher.behaviour = () -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            finished.countDown();
            return new GroupConversation();
        };
        var t = new DelegateToGroupTool(launcher, USER, SOURCE, config, 0, OWN_GROUP, null, TurnCounter.local(), null, 200);
        try {
            String result = t.delegateToGroup(GROUP, "x");
            assertTrue(result.contains("groupConversationId: " + GC_ID), result);
            assertTrue(result.contains("status: IN_PROGRESS"), result);
        } finally {
            release.countDown();
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS), "the worker keeps running and completes after the wait gave up");
        assertFalse(interrupted.get(), "the worker was not interrupted by the timeout");
    }

    @Test
    @DisplayName("a discussion that fails after it started: its id and FAILED status, and no claim that files were not handed on")
    void failureAfterStartKeepsId() {
        launcher.behaviour = () -> {
            throw new IllegalStateException("phase loop failed");
        };
        String result = tool().delegateToGroup(GROUP, "x");

        assertTrue(result.contains("groupConversationId: " + GC_ID), result);
        assertTrue(result.contains("status: FAILED"), result);
        assertFalse(result.contains("No file was handed on"), result);
    }

    @Test
    @DisplayName("a refusal raised by the start (depth) becomes refusal text")
    void startRefusalBecomesText() {
        launcher.fireStart = false; // a refusal is raised before the start event
        launcher.behaviour = () -> {
            throw new GroupDepthExceededException("Maximum group discussion depth (3) exceeded");
        };

        assertTrue(tool().delegateToGroup(GROUP, "x").contains("Maximum group depth reached"));
    }

    @Test
    @DisplayName("an instruction over the shared question limit is refused and nothing starts")
    void overlongInstructionRefused() {
        String result = tool().delegateToGroup(GROUP, "x".repeat(50_001));

        assertTrue(result.startsWith("⚠️ The instruction is too long"), result);
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("blank group or instruction is refused")
    void blankArguments() {
        assertTrue(tool().delegateToGroup(" ", "x").contains("Group ID is required"));
        assertTrue(tool().delegateToGroup(GROUP, " ").contains("Instruction is required"));
        assertTrue(launcher.groups.isEmpty());
    }

    // --- Files ---

    private ConversationMemory memoryWithReport() {
        var memory = new ConversationMemory(SOURCE, "agent-a", 1, USER);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, REPORT))));
        return memory;
    }

    private static SharePolicy policy(int maxFiles, int maxDepth, int currentDepth) {
        return new SharePolicy(maxFiles, 10, maxDepth, currentDepth, Set.of(), null);
    }

    /**
     * A launcher whose start runs the real {@link GroupAttachmentBinder} with
     * {@code trustedSource} as the source, as {@code discussNested} does.
     */
    private static GroupDiscussionLauncher binderLauncher(InMemoryAttachmentStore store, String trustedSource) {
        var binder = new GroupAttachmentBinder(store, "default", new AttachmentShareService(store, null, null));
        return new GroupDiscussionLauncher() {
            @Override
            public Callable<GroupConversation> prepare(String groupId, String question, String userId, int depth,
                                                       GroupDiscussionEventListener listener, List<Attachment> attachments,
                                                       String sourceConversationId) {
                return () -> {
                    var gc = new GroupConversation();
                    gc.setId(GC_ID);
                    binder.materializeAttachments(gc, attachments, trustedSource);
                    gc.setState(GroupConversationState.COMPLETED);
                    gc.setSynthesizedAnswer("SYNTHESIS-TEXT");
                    return gc;
                };
            }

            @Override
            public int maxDepth() {
                return 3;
            }
        };
    }

    @Test
    @DisplayName("through the real binder: the vetted file is granted to the discussion, held by it, and recorded as delivered")
    void realBinderTakesTheVettedFile() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE);
        var memory = memoryWithReport();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 3, 0));
        var t = new DelegateToGroupTool(binderLauncher(store, SOURCE), USER, SOURCE, config, 0, OWN_GROUP, null, TurnCounter.local(), binding,
                5_000);

        String result = t.delegate(GROUP, "x", List.of("report.pdf"));

        assertTrue(store.isGranted(REPORT, GC_ID));
        assertTrue(result.contains("📎 Handed to the group: report.pdf"), result);
        assertFalse(result.contains("Not delivered"), result);
        assertEquals(1, memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED).getResult().size());
    }

    @Test
    @DisplayName("through the real binder: a reference the start's source cannot read is dropped, and the model is told it did not arrive")
    void realBinderDropIsReported() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE);
        var memory = memoryWithReport();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 3, 0));
        var t = new DelegateToGroupTool(binderLauncher(store, "dddddddddddddddddddddddd"), USER, SOURCE, config, 0, OWN_GROUP, null,
                TurnCounter.local(), binding, 5_000);

        String result = t.delegate(GROUP, "x", List.of("report.pdf"));

        assertFalse(store.isGranted(REPORT, GC_ID));
        assertTrue(result.contains("Not delivered to the group: report.pdf"), result);
        assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED));
    }

    @Test
    @DisplayName("allowDelegation off: refused")
    void delegationOffRefuses() {
        config.setAllowDelegation(false);

        assertTrue(tool().delegateToGroup(GROUP, "x").startsWith("⚠️ Delegating to a group is not enabled"));
        assertTrue(launcher.groups.isEmpty());
    }

    @Test
    @DisplayName("handed-on files keep their hop state: the start gets the consumed depth plus one and the ceiling they arrived with")
    void fileHopStateTravelsWithTheDiscussion() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE);
        var binding = new AttachmentShareBinding(memoryWithReport(), new AttachmentShareService(store, null, null), store, policy(5, 3, 1));

        tool((id, user) -> true, 0, binding).delegate(GROUP, "x", List.of("report.pdf"));

        assertEquals(1, launcher.shareHops.size());
        assertEquals(2, launcher.shareHops.get(0)[0]);
        assertEquals(3, launcher.shareHops.get(0)[1]);
    }

    @Test
    @DisplayName("no file handed on: the start carries no hop state")
    void noFilesNoHopState() {
        tool().delegateToGroup(GROUP, "x");

        assertEquals(-1, launcher.shareHops.get(0)[0]);
        assertEquals(-1, launcher.shareHops.get(0)[1]);
    }

    @Test
    @DisplayName("a named file: handed to the start as the stored reference the listing holds, with the bound source; recorded once delivered")
    void namedFileHandedOn() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE);
        var memory = memoryWithReport();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 3, 0));

        String result = tool((id, user) -> true, 0, binding).delegate(GROUP, "x", List.of("report.pdf"));

        assertEquals(1, launcher.attachments.size());
        assertEquals(REPORT, launcher.attachments.get(0).getStorageRef());
        assertEquals(List.of(SOURCE), launcher.sources);
        assertTrue(result.contains("📎 Handed to the group: report.pdf"), result);
        var recorded = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED);
        assertEquals(1, recorded.getResult().size());
    }

    @Test
    @DisplayName("one refused file hands on none: the survivors must not shift into the earlier slot")
    void partlyRefusedHandsOnNothing() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE);
        var binding = new AttachmentShareBinding(memoryWithReport(), new AttachmentShareService(store, null, null), store, policy(5, 3, 0));

        String result = tool((id, user) -> true, 0, binding).delegate(GROUP, "x", List.of("missing.pdf", "report.pdf"));

        assertTrue(launcher.attachments.isEmpty(), launcher.attachments.toString());
        assertTrue(result.contains("No file was handed on"), result);
    }

    @Test
    @DisplayName("a ref, or a name not in this conversation's listing, is not found and nothing is handed on")
    void refOrForeignNameNotHandedOn() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE).put(
                "9999999999999999aaaaaaaa", "secret.pdf", "application/pdf", 10, "dddddddddddddddddddddddd");
        var memory = memoryWithReport();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 3, 0));

        String result = tool((id, user) -> true, 0, binding).delegate(GROUP, "x", List.of(REPORT, "secret.pdf"));

        assertTrue(launcher.attachments.isEmpty(), launcher.attachments.toString());
        assertTrue(result.contains("Not handed on"), result);
        assertTrue(result.contains("not found"), result);
    }

    @Test
    @DisplayName("while the store cannot say what a refused reference is a view of, no file is handed on; once it can, only its root is withheld")
    void unresolvedWithheldFilesAreNotHandedOn() throws Exception {
        String slice = "0123456789abcdef0123abce";
        String notes = "0123456789abcdef0123abcf";
        var store = spy(new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE)
                .put(notes, "notes.txt", "text/plain", 10, SOURCE)
                .putDerived(slice, "slice.pdf", "application/pdf", REPORT, Derivation.Kind.TEXT_PART));
        var memory = new ConversationMemory(SOURCE, "agent-a", 1, USER);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "slice.pdf", 1, slice))));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "t", true));
        memory.startNextStep();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 3, 0));
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(slice), any());

        for (String name : List.of("report.pdf", "notes.txt")) {
            ShareResult vetted = binding.vetForGroup(List.of(name), DiscussionPeople.unknown());
            assertTrue(vetted.shared().isEmpty());
            assertEquals(AttachmentShareBinding.WITHHELD_UNKNOWN, vetted.refused().getFirst().reason());
        }
        String result = tool((id, user) -> true, 0, binding).delegate(GROUP, "x", List.of("report.pdf"));
        assertTrue(launcher.attachments.isEmpty(), launcher.attachments.toString());
        assertTrue(result.contains(AttachmentShareBinding.WITHHELD_UNKNOWN), result);

        doReturn(REPORT).when(store).rootOf(eq(slice), any());
        assertEquals("not found", binding.vetForGroup(List.of("report.pdf"), DiscussionPeople.unknown()).refused().getFirst().reason());
        assertEquals(1, binding.vetForGroup(List.of("notes.txt"), DiscussionPeople.unknown()).shared().size());
    }

    @Test
    @DisplayName("files at the share depth limit are refused, the discussion still starts")
    void depthLimitRefusesFiles() {
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE);
        var memory = memoryWithReport();
        var binding = new AttachmentShareBinding(memory, new AttachmentShareService(store, null, null), store, policy(5, 1, 1));

        String result = tool((id, user) -> true, 0, binding).delegate(GROUP, "x", List.of("report.pdf"));

        assertTrue(launcher.attachments.isEmpty());
        assertTrue(result.contains("files cannot be passed on any further"), result);
        assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED));
    }

    @Test
    @DisplayName("no binding: files are refused as unavailable")
    void noBindingRefusesFiles() {
        String result = tool().delegate(GROUP, "x", List.of("report.pdf"));

        assertTrue(result.contains("Files not handed on: file sharing is not available"), result);
        assertTrue(launcher.attachments.isEmpty());
    }

    private String delegateOwnedBy(OwnerRef owner, DiscussionPeople people) {
        launcher.attachments = null;
        var store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", 1_000, SOURCE).owner(REPORT, owner);
        var binding = new AttachmentShareBinding(memoryWithReport(), new AttachmentShareService(store, null, null), store, policy(5, 3, 0));
        return tool((id, user) -> true, 0, binding).withPeople(id -> {
            assertEquals(GROUP, id);
            return people;
        }).delegate(GROUP, "x", List.of("report.pdf"));
    }

    private static DiscussionPeople groupWith(String principalId) {
        return DiscussionPeople.among(List.of(new GroupMember(principalId, "Pat", 1, null, MemberType.HUMAN)));
    }

    @Test
    @DisplayName("a library file is not handed to a group with a HUMAN member who is not its owner, and the model is told why")
    void libraryFileWithOutsiderRefused() {
        String result = delegateOwnedBy(new OwnerRef(OwnerScope.USER, "space-1", USER), groupWith("user-9"));

        assertTrue(launcher.attachments.isEmpty(), launcher.attachments.toString());
        assertTrue(result.contains("report.pdf (the discussion includes a person who is not this file's owner)"), result);
        assertFalse(result.contains("user-9"), result);
    }

    @Test
    @DisplayName("a team file is refused with any HUMAN member; so is a file whose owner is unknown, or a group nobody can read")
    void teamFileUnknownOwnerAndUnknownGroupRefused() {
        assertTrue(delegateOwnedBy(new OwnerRef(OwnerScope.TEAM, "team-1", USER), groupWith(USER)).contains("this is a team file"));
        assertTrue(launcher.attachments.isEmpty());
        assertTrue(delegateOwnedBy(new OwnerRef(null, null, null), groupWith(USER)).contains("the owner of this file cannot be determined"));
        assertTrue(launcher.attachments.isEmpty());
        assertTrue(delegateOwnedBy(new OwnerRef(OwnerScope.USER, "space-1", USER), DiscussionPeople.unknown())
                .contains("the people in this group cannot be determined"));
        assertTrue(launcher.attachments.isEmpty());
    }

    @Test
    @DisplayName("handed on: a library file whose owner is the only person, one for a group without people, and a conversation's own file")
    void allowedLibraryAndConversationFiles() {
        delegateOwnedBy(new OwnerRef(OwnerScope.USER, "space-1", USER), groupWith(USER));
        assertEquals(1, launcher.attachments.size());
        delegateOwnedBy(new OwnerRef(OwnerScope.TEAM, "team-1", USER), DiscussionPeople.among(List.of()));
        assertEquals(1, launcher.attachments.size());
        delegateOwnedBy(new OwnerRef(OwnerScope.CONVERSATION, SOURCE, USER), groupWith("user-9"));
        assertEquals(1, launcher.attachments.size());
    }
}
