/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AssignmentMode;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupTaskConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberFailurePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberUnavailablePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskAttachmentRef;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskDefinition;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.MemberPrice;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.MemberPriceLookup;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@code documentSplit} task source end to end through the engine (WP 3.2):
 * no LLM plans the tasks, they come in document order, an over-ceiling run is
 * refused before any model call, a HUMAN member outside the file's owner is
 * refused, and a hostile chapter title stays text all the way into the member's
 * prompt.
 */
@DisplayName("TaskForceEngine — documentSplit")
class TaskForceEngineDocumentSplitTest {

    private static final String MODERATOR = "mod";
    private static final String PDF_REF = "ref-pdf";
    private static final String GC_ID = "gc-1";

    private final ITemplatingEngine templates = new TemplatingEngine(Engine.builder().addDefaults().build());
    private MemberTurnExecutor memberTurnExecutor;
    private TaskAttachmentResolver resolver;
    private final Map<String, AgentGroupConfiguration> nested = new HashMap<>();
    private final AtomicReference<SplitConfig> manifestSplit = new AtomicReference<>();

    private TaskForceEngine engine(DocumentSplitSource source) {
        memberTurnExecutor = mock(MemberTurnExecutor.class);
        when(memberTurnExecutor.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var engine = new TaskForceEngine(memberTurnExecutor, templates, mock(IJsonSerialization.class), Executors.newVirtualThreadPerTaskExecutor(),
                new CallerIdentityContext(null, null), new ConcurrentHashMap<>(), 180, 5);
        resolver = mock(TaskAttachmentResolver.class);
        // The resolver turns each ref into the selector it names: the pages, and the
        // unit when one is given — what a real resolution yields for a planner's ref.
        when(resolver.resolve(any(), any(), any(SplitConfig.class))).thenAnswer(inv -> {
            List<TaskAttachmentRef> refs = inv.getArgument(1);
            SplitConfig split = inv.getArgument(2);
            return new TaskAttachmentResolver.Resolution(
                    refs.stream().map(r -> new AttachmentSelector(PDF_REF, r.pages(), r.unit(), r.unit() != null ? split.hash() : null)).toList(),
                    null);
        });
        engine.setTaskAttachmentResolver(resolver);
        engine.setDocumentSplitSource(source);
        return engine;
    }

    private final List<String> nestedReads = new ArrayList<>();

    private DocumentSplitSource source(List<DocumentUnit> chapters, DocumentSplitSource.OwnerLookup owners, MemberPriceLookup prices) {
        StructureAvailability availability = (ref, conversationId, split, wait) -> {
            manifestSplit.set(split);
            assertEquals(PDF_REF, ref);
            assertEquals(GC_ID, conversationId);
            return new DocumentManifest(PDF_REF, "sha", chapters.isEmpty() ? 0 : chapters.getLast().lastPage(), SplitStrategy.OUTLINE, chapters,
                    List.of(), List.of());
        };
        return new DocumentSplitSource(() -> null, DocumentSettings::none, availability, owners, id -> {
            nestedReads.add(id);
            return nested.get(id);
        }, prices, templates);
    }

    private DocumentSplitSource source(List<DocumentUnit> chapters) {
        return source(chapters, (ref, conv) -> new OwnerRef(OwnerScope.CONVERSATION, GC_ID, null), MemberPriceLookup.NONE);
    }

    private static AgentGroupConfiguration group(DocumentSplitConfig split, GroupMember... extra) {
        var config = new AgentGroupConfiguration();
        config.setModeratorAgentId(MODERATOR);
        List<GroupMember> members = new ArrayList<>(List.of(new GroupMember(MODERATOR, "Moderator", 0, null), new GroupMember("a", "A", 1, "analyst"),
                new GroupMember("b", "B", 2, "analyst"), new GroupMember("c", "C", 3, null)));
        members.addAll(List.of(extra));
        config.setMembers(members);
        config.setDocumentSplit(split);
        return config;
    }

    private static DocumentSplitConfig enabled() {
        return new DocumentSplitConfig(true, null, null, null, null, null, null, null, null, null, null);
    }

    private static GroupConversation discussion(Attachment... files) {
        var gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setAttachments(new ArrayList<>(List.of(files)));
        return gc;
    }

    private static Attachment pdf() {
        return new Attachment("application/pdf", "Annual report.pdf", 1_000, PDF_REF);
    }

    private static DiscussionPhase planPhase() {
        return new DiscussionPhase("Task Planning", PhaseType.PLAN, "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1);
    }

    private static DiscussionPhase executePhase() {
        return new DiscussionPhase("Execution", PhaseType.EXECUTE, "ALL", TurnOrder.PARALLEL, ContextScope.TASK_ONLY, false, null, 1, false);
    }

    private static ProtocolConfig protocol(Double ceiling) {
        return new ProtocolConfig(5, MemberFailurePolicy.SKIP, 0, MemberUnavailablePolicy.SKIP, 0, ceiling, null);
    }

    private void plan(TaskForceEngine engine, GroupConversation gc, AgentGroupConfiguration config) throws GroupDiscussionException {
        var protocol = config.getProtocol() != null ? config.getProtocol() : protocol(null);
        engine.executeTaskPhase(gc, config, List.of(config.getMembers().getFirst()), planPhase(), protocol, "Summarize the report", 0, null,
                new AtomicInteger(), 50);
    }

    private void verifyNoMemberTurn() throws GroupDiscussionException {
        verify(memberTurnExecutor, never()).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any());
        verify(memberTurnExecutor, never()).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
    }

    private static List<TaskItem> tasksByPriority(GroupConversation gc) {
        return gc.getTaskList().all().stream().sorted((x, y) -> Integer.compare(x.priority(), y.priority())).toList();
    }

    @Nested
    @DisplayName("the task source")
    class TaskSource {

        @Test
        @DisplayName("a split-only group gets one task per chapter, in unit order, with no LLM planning")
        void oneTaskPerChapter_noLlmPlanning() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(5, 4, 1_000)));
            var gc = discussion(pdf());

            plan(engine, gc, group(enabled()));

            verifyNoMemberTurn();
            List<TaskItem> tasks = tasksByPriority(gc);
            assertEquals(5, tasks.size());
            for (int i = 0; i < 5; i++) {
                TaskItem task = tasks.get(i);
                assertEquals("u" + (i + 1) + " — Chapter " + (i + 1), task.subject());
                assertEquals(i, task.priority());
                // Round-robin over the members that are not the moderator.
                assertEquals(List.of("a", "b", "c").get(i % 3), task.assignedAgentId());
                assertEquals(1, task.attachments().size());
                assertEquals((i * 4 + 1) + "-" + (i * 4 + 4), task.attachments().getFirst().pages());
                assertEquals("u" + (i + 1), task.attachments().getFirst().unit());
                assertEquals("Summarize 'Chapter " + (i + 1) + "' (pages " + (i * 4 + 1) + "-" + (i * 4 + 4)
                        + ") of Annual report.pdf in at most 200 words.", task.description());
            }
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.type() == TranscriptEntryType.PLAN && e.content() != null
                    && e.content().startsWith("Document split: 5 chapter tasks")));
        }

        @Test
        @DisplayName("the default config works for a 3-member group: 40 chapters become 18 tasks covering every page once")
        void defaultConfig_threeMembers_fortyChapters() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(40, 3, 1_000)));
            var gc = discussion(pdf());

            plan(engine, gc, group(enabled()));

            List<TaskItem> tasks = tasksByPriority(gc);
            assertEquals(18, tasks.size());
            int next = 1;
            for (TaskItem task : tasks) {
                String[] pages = task.attachments().getFirst().pages().split("-");
                assertEquals(next, Integer.parseInt(pages[0]), "every page exactly once, in order");
                next = Integer.parseInt(pages[1]) + 1;
            }
            assertEquals(121, next);
            Map<String, Integer> perMember = new HashMap<>();
            tasks.forEach(t -> perMember.merge(t.assignedAgentId(), 1, Integer::sum));
            assertEquals(Map.of("a", 6, "b", 6, "c", 6), perMember);
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().contains("merged 40 chapters into 18 tasks")));
        }

        @Test
        @DisplayName("the group's split reaches the manifest and the resolver (maxUnits 40, not the deployment's 60)")
        void groupSplit_reachesManifestAndResolver() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10)));
            var gc = discussion(pdf());

            plan(engine, gc, group(enabled()));

            SplitConfig expected = new SplitConfig(SplitStrategy.AUTO, 10, 12_000, 500, 40);
            assertEquals(expected, manifestSplit.get());
            verify(resolver, atLeastOnce()).resolve(any(), any(), eq(expected));
            verify(resolver, never()).resolve(any(), any());
        }

        @Test
        @DisplayName("a disabled block without a split keeps the deployment's split for configured tasks")
        void disabledBlockWithoutSplit_keepsTheDeploymentSplit() throws Exception {
            var engine = engine(source(List.of()));
            var config = group(new DocumentSplitConfig(false, null, null, null, null, null, null, null, null, null, null));
            config.setTasks(List.of(new TaskDefinition("Chapter", "read", "ALL", List.of(), 0, null, List.of(new TaskAttachmentRef(0, "u1", null)),
                    null)));
            when(resolver.resolve(any(), any())).thenReturn(new TaskAttachmentResolver.Resolution(List.of(), null));

            engine.materializeConfiguredTasks(discussion(pdf()), config, 0, planPhase());

            verify(resolver).resolve(any(), any());
            verify(resolver, never()).resolve(any(), any(), any(SplitConfig.class));
        }

        @Test
        @DisplayName("configured tasks come first, the chapter tasks after them")
        void configuredTasks_thenChapters() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10)));
            var config = group(enabled());
            config.setTasks(List.of(new TaskDefinition("Intro", "say hello")));
            var gc = discussion(pdf());

            plan(engine, gc, config);

            assertEquals(List.of("Intro", "u1 — Chapter 1", "u2 — Chapter 2"), gc.getTaskList().all().stream().map(TaskItem::subject).toList());
        }

        @Test
        @DisplayName("ROLE:<name> hands chapters to that role's members only")
        void roleAssignment() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(4, 1, 10)));
            var gc = discussion(pdf());

            plan(engine, gc, group(new DocumentSplitConfig(true, null, null, "ROLE:analyst", null, null, null, null, null, null, null)));

            assertEquals(List.of("a", "b", "a", "b"), tasksByPriority(gc).stream().map(TaskItem::assignedAgentId).toList());
        }

        @Test
        @DisplayName("a group whose task default is BID still gets its chapters assigned")
        void bidDefault_chaptersStillAssigned() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10)));
            var config = group(enabled());
            config.setTaskListConfig(new GroupTaskConfig(false, 0, 0, AssignmentMode.BID));
            var gc = discussion(pdf());

            plan(engine, gc, config);

            assertTrue(gc.getTaskList().all().stream().allMatch(t -> t.assignedAgentId() != null), gc.getTaskList().all().toString());
        }

        @Test
        @DisplayName("an EXECUTE phase without a PLAN files the chapters too")
        void executeWithoutPlan_filesTheChapters() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10)));
            var gc = discussion(pdf());
            var config = group(enabled());

            engine.executeTaskPhase(gc, config, List.of(), executePhase(), protocol(null), "q", 0, null, new AtomicInteger(50), 50);

            assertEquals(2, gc.getTaskList().all().size());
        }

        @Test
        @DisplayName("zero or several stored PDFs: a note, and the split contributes nothing")
        void notExactlyOnePdf_noteAndNoTasks() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10)));
            var none = discussion(new Attachment("image/png", "x.png", 10, "ref-png"));
            var two = discussion(pdf(), new Attachment("application/pdf", "b.pdf", 10, "ref-b"));
            var urlOnly = new Attachment();
            urlOnly.setMimeType("application/pdf");
            urlOnly.setUrl("https://example.org/a.pdf");
            var hosted = discussion(urlOnly);

            assertTrue(engine.taskDefinitions(none, group(enabled()), null, 0, planPhase()).isEmpty());
            assertTrue(engine.taskDefinitions(two, group(enabled()), null, 0, planPhase()).isEmpty());
            assertTrue(engine.taskDefinitions(hosted, group(enabled()), null, 0, planPhase()).isEmpty());
            assertTrue(none.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().contains("there is none")));
            assertTrue(two.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().contains("there are 2")));
        }

        @Test
        @DisplayName("an unreadable document: a note, no tasks, no refusal")
        void unreadableDocument_note() throws Exception {
            StructureAvailability failing = (ref, conv, split, wait) -> {
                throw new SelectorException(SelectorException.Reason.UNREADABLE, "the PDF is encrypted");
            };
            var source = new DocumentSplitSource(() -> null, DocumentSettings::none, failing, null, null, null, templates);
            var engine = engine(source);
            var gc = discussion(pdf());

            assertTrue(engine.taskDefinitions(gc, group(enabled()), null, 0, planPhase()).isEmpty());
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().contains("the PDF is encrypted")));
        }

        @Test
        @DisplayName("a disabled or absent block files nothing and reads no manifest")
        void disabled_readsNothing() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10)));
            var gc = discussion(pdf());

            assertTrue(engine.taskDefinitions(gc, group(null), null, 0, planPhase()).isEmpty());
            assertTrue(engine.taskDefinitions(gc,
                    group(new DocumentSplitConfig(false, null, null, null, null, null, null, null, null, null, null)), null, 0, planPhase())
                    .isEmpty());
            assertNull(manifestSplit.get());
            assertTrue(gc.getTranscript().isEmpty());
        }

        @Test
        @DisplayName("enabled without a source wired: a note that it did not run")
        void noSource_note() throws Exception {
            var engine = engine(null);
            var gc = discussion(pdf());

            assertTrue(engine.taskDefinitions(gc, group(enabled()), null, 0, planPhase()).isEmpty());
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().contains("no document service")));
        }
    }

    @Nested
    @DisplayName("the pre-flight estimate")
    class Estimate {

        private final MemberPriceLookup expensive = id -> Optional.of(new MemberPrice(PriceOverride.of(10.0, 30.0), null));

        @Test
        @DisplayName("over protocol.maxCostPerDiscussion → refused before any model call, with both numbers, and no task filed")
        void overCeiling_refusedWithBothNumbers() throws Exception {
            var config = group(enabled());
            config.setProtocol(protocol(0.05));
            var engine = engine(source(DocumentSplitPlannerTest.chapters(5, 4, 10_000), null, expensive));
            var gc = discussion(pdf());

            var e = assertThrows(GroupDiscussionException.class, () -> plan(engine, gc, config));

            assertTrue(e.getMessage().contains("before any model call"), e.getMessage());
            assertTrue(e.getMessage().contains("$0.05"), "the ceiling: " + e.getMessage());
            assertTrue(e.getMessage().matches(".*estimated at \\$\\d+\\.\\d{2}.*"), "the estimate: " + e.getMessage());
            verifyNoMemberTurn();
            assertTrue(gc.getTaskList() == null || gc.getTaskList().isEmpty(), "no task is filed");
        }

        @Test
        @DisplayName("what was already spent counts against the ceiling")
        void alreadySpent_counts() {
            var config = group(enabled());
            config.setProtocol(protocol(1.0));
            var engine = engine(source(DocumentSplitPlannerTest.chapters(1, 1, 1_000), null, expensive));
            var gc = discussion(pdf());
            gc.setTotalCost(0.99);

            var e = assertThrows(GroupDiscussionException.class, () -> engine.taskDefinitions(gc, config, config.getProtocol(), 0, planPhase()));
            assertTrue(e.getMessage().contains("already spent"), e.getMessage());
            // Typed, so REST/MCP answer it as a refusal (409 with the id), not a 500 (rt681
            // library F4).
            var refused = assertInstanceOf(IGroupConversationService.DiscussionRefusedException.class, e);
            assertEquals(gc.getId(), refused.getGroupConversationId());
        }

        @Test
        @DisplayName("the ceiling is the protocol the discussion runs under (a nested leg's tighter one), not only the stored config's")
        void effectiveProtocolCeiling_isUsed() {
            var config = group(enabled());
            var engine = engine(source(DocumentSplitPlannerTest.chapters(5, 4, 10_000), null, expensive));
            var gc = discussion(pdf());

            var e = assertThrows(GroupDiscussionException.class, () -> engine.taskDefinitions(gc, config, protocol(0.05), 0, planPhase()));

            assertTrue(e.getMessage().contains("$0.05"), e.getMessage());
        }

        @Test
        @DisplayName("a refusal is written to the transcript as an ERROR entry")
        void refusal_isInTheTranscript() {
            var config = group(enabled());
            config.setProtocol(protocol(0.05));
            var engine = engine(source(DocumentSplitPlannerTest.chapters(5, 4, 10_000), null, expensive));
            var gc = discussion(pdf());

            assertThrows(GroupDiscussionException.class, () -> plan(engine, gc, config));

            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.type() == TranscriptEntryType.ERROR && e.errorReason() != null
                    && e.errorReason().startsWith("Document split refused before any model call")), gc.getTranscript().toString());
        }

        @Test
        @DisplayName("within the ceiling: the run proceeds and the note names the estimate")
        void withinCeiling_proceeds() throws Exception {
            var config = group(enabled());
            config.setProtocol(protocol(100.0));
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 1_000), null, expensive));
            var gc = discussion(pdf());

            plan(engine, gc, config);

            assertEquals(2, gc.getTaskList().all().size());
            assertTrue(
                    gc.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().startsWith("Estimated cost of the chapter turns: $")
                            && e.content().contains("$100.00")));
        }

        @Test
        @DisplayName("unpriced members: estimate unknown, the run proceeds and says so")
        void unpriced_proceedsAndSaysSo() throws Exception {
            var config = group(enabled());
            config.setProtocol(protocol(0.0001));
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 1_000)));
            var gc = discussion(pdf());

            plan(engine, gc, config);

            assertEquals(2, gc.getTaskList().all().size());
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().contains("unknown for")
                    && e.content().contains("The run proceeds")));
        }
    }

    @Nested
    @DisplayName("HUMAN members and the file's owner")
    class HumanMembers {

        private void run(OwnerRef owner, GroupMember human) throws GroupDiscussionException {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10), (ref, conv) -> owner, MemberPriceLookup.NONE));
            plan(engine, discussion(pdf()), group(enabled(), human));
        }

        private static GroupMember human(String userId) {
            return new GroupMember(userId, "Person " + userId, 9, null, MemberType.HUMAN);
        }

        @Test
        @DisplayName("a personal-library file with a HUMAN member who is not its owner → refused, zero member turns")
        void userFile_humanOutsider_refused() throws Exception {
            var e = assertThrows(GroupDiscussionException.class, () -> run(new OwnerRef(OwnerScope.USER, "space-1", "alice"), human("bob")));
            assertTrue(e.getMessage().contains("not its owner"), e.getMessage());
            verifyNoMemberTurn();
        }

        @Test
        @DisplayName("a personal-library file whose HUMAN member is its owner → runs")
        void userFile_ownerAsHuman_runs() throws Exception {
            run(new OwnerRef(OwnerScope.USER, "space-1", "alice"), human("alice"));
        }

        @Test
        @DisplayName("a conversation-owned file: the rule is a no-op")
        void conversationFile_noOp() throws Exception {
            run(new OwnerRef(OwnerScope.CONVERSATION, GC_ID, null), human("bob"));
        }

        @Test
        @DisplayName("a team-library file with any HUMAN member → refused until membership can be verified")
        void teamFile_failsClosed() {
            var e = assertThrows(GroupDiscussionException.class, () -> run(new OwnerRef(OwnerScope.TEAM, "team-1", null), human("alice")));
            assertTrue(e.getMessage().contains("team library"), e.getMessage());
        }

        @Test
        @DisplayName("an owner that cannot be determined → refused when there are HUMAN members")
        void unknownOwner_failsClosed() {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10), (ref, conv) -> {
                throw new AttachmentStoreException("down");
            }, MemberPriceLookup.NONE));
            assertThrows(GroupDiscussionException.class, () -> plan(engine, discussion(pdf()), group(enabled(), human("alice"))));
        }

        private static GroupMember subGroup(String id) {
            return new GroupMember(id, "Sub", 8, null, MemberType.GROUP);
        }

        private static AgentGroupConfiguration groupOf(GroupMember... members) {
            var config = new AgentGroupConfiguration();
            config.setMembers(List.of(members));
            return config;
        }

        @Test
        @DisplayName("a HUMAN member of a nested group, at any depth, counts as one of the group")
        void nestedHuman_counts() throws Exception {
            nested.put("sub-1", groupOf(subGroup("sub-2")));
            nested.put("sub-2", groupOf(human("bob")));

            var e = assertThrows(GroupDiscussionException.class, () -> run(new OwnerRef(OwnerScope.USER, "space-1", "alice"), subGroup("sub-1")));
            // The reader of the refusal may not know who is in a nested group.
            assertTrue(e.getMessage().contains("a person the discussion includes or may ask is not its owner"), e.getMessage());
            assertFalse(e.getMessage().contains("bob"), e.getMessage());
            run(new OwnerRef(OwnerScope.USER, "space-1", "bob"), subGroup("sub-1"));
            run(new OwnerRef(OwnerScope.CONVERSATION, GC_ID, null), subGroup("sub-1"));
        }

        @Test
        @DisplayName("a nested group that cannot be read: a library file is refused, the discussion's own file is not")
        void unreadableNestedGroup_failsClosed() throws Exception {
            var e = assertThrows(GroupDiscussionException.class, () -> run(new OwnerRef(OwnerScope.USER, "space-1", "alice"), subGroup("gone")));
            assertTrue(e.getMessage().contains("nested group could not be read"), e.getMessage());
            nestedReads.clear();
            run(new OwnerRef(OwnerScope.CONVERSATION, GC_ID, null), subGroup("gone"));
            assertEquals(List.of(), nestedReads, "nobody asks for the nested group of a file without the rule");
        }

        @Test
        @DisplayName("nesting deeper than the cap refuses a library file, and a cycle does not")
        void depthAndCycle() throws Exception {
            for (int i = 1; i <= 12; i++) {
                nested.put("g" + i, groupOf(subGroup("g" + (i + 1))));
            }
            assertThrows(GroupDiscussionException.class, () -> run(new OwnerRef(OwnerScope.USER, "space-1", "alice"), subGroup("g1")));

            nested.put("g2", groupOf(subGroup("g1")));
            run(new OwnerRef(OwnerScope.USER, "space-1", "alice"), subGroup("g1"));
        }

        @Test
        @DisplayName("who the facilitator may escalate to, and who decides a tie, count as people of the discussion")
        void peopleWhoMayBeAsked_count() throws Exception {
            for (boolean tie : new boolean[]{false, true}) {
                for (String person : List.of("boss", "alice")) {
                    var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10),
                            (ref, conv) -> new OwnerRef(OwnerScope.USER, "space-1", "alice"), MemberPriceLookup.NONE));
                    var config = tie ? PeopleFixtures.tieDecidedBy(group(enabled()), person) : PeopleFixtures.escalatingTo(group(enabled()), person);
                    if ("alice".equals(person)) {
                        plan(engine, discussion(pdf()), config);
                    } else {
                        var e = assertThrows(GroupDiscussionException.class, () -> plan(engine, discussion(pdf()), config));
                        assertTrue(e.getMessage().contains("may ask is not its owner"), e.getMessage());
                        assertFalse(e.getMessage().contains("boss"), e.getMessage());
                    }
                }
            }
        }

        @Test
        @DisplayName("a person the discussion recorded still counts after they were taken out of the group; the refusal names no id")
        void recordedHuman_counts() {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10), (ref, conv) -> new OwnerRef(OwnerScope.USER, "space-1", "alice"),
                    MemberPriceLookup.NONE));
            var gc = discussion(pdf());
            gc.startHumanMemberRecord();
            gc.recordHumanMember("bob");

            var e = assertThrows(GroupDiscussionException.class, () -> plan(engine, gc, group(enabled())));
            assertTrue(e.getMessage().contains("a person the discussion includes or may ask is not its owner"), e.getMessage());
            assertFalse(e.getMessage().contains("bob"), e.getMessage());
        }

        @Test
        @DisplayName("without people an owner that cannot be read does not matter")
        void noPeople_ownerUnreadable_runs() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(2, 1, 10), (ref, conv) -> {
                throw new AttachmentStoreException("down");
            }, MemberPriceLookup.NONE));
            plan(engine, discussion(pdf()), group(enabled()));
        }
    }

    @Nested
    @DisplayName("template safety (I11)")
    class TemplateSafety {

        @Test
        @DisplayName("a chapter title holding {#eval} / {inject:…} renders literally, in the description and in the member's prompt")
        void hostileTitle_rendersLiterally() throws Exception {
            String hostile = "{#eval 7*6}{inject:vault}{config:quarkus.http.port}";
            var chapters = List.of(new DocumentUnit("u1", hostile, 1, null, 1, 2, 100, 0, 0, 0));
            var engine = engine(source(chapters));
            var gc = discussion(pdf());

            plan(engine, gc, group(enabled()));

            TaskItem task = gc.getTaskList().all().getFirst();
            assertTrue(task.subject().contains(hostile), task.subject());
            assertTrue(task.description().contains("'" + hostile + "'"), task.description());
            assertFalse(task.description().contains("42"), task.description());

            String prompt = engine.buildTaskExecutionInput(task, "Summarize the report", executePhase(), gc);
            assertTrue(prompt.contains(hostile), prompt);
            assertFalse(prompt.contains("42"), prompt);
        }

        @Test
        @DisplayName("a title naming a placeholder the engine would resolve stays that text: it is a value, never spliced into the source")
        void titleNamingAPlaceholder_isNotEvaluated() throws Exception {
            // An allowed expression, so a spliced title would render without error
            // (and the plain-text fallback would not mask it).
            var chapters = List.of(new DocumentUnit("u1", "About {document.name} and {unit.pages}", 1, null, 1, 2, 100, 0, 0, 0));
            var engine = engine(source(chapters));
            var gc = discussion(pdf());

            plan(engine, gc, group(enabled()));

            String description = gc.getTaskList().all().getFirst().description();
            assertTrue(description.contains("'About {document.name} and {unit.pages}'"), description);
        }

        @Test
        @DisplayName("a file name holding template syntax is a value too")
        void hostileFileName_isAValue() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(1, 1, 10)));
            var file = new Attachment("application/pdf", "{#eval 7*6}.pdf", 10, PDF_REF);
            var gc = discussion(file);

            plan(engine, gc, group(enabled()));

            assertTrue(gc.getTaskList().all().getFirst().description().contains("{#eval 7*6}.pdf"));
        }
    }

    @Nested
    @DisplayName("maxParallelUnits bounds the wave")
    class ParallelUnits {

        @Test
        @DisplayName("keeps the members holding the earliest chapters, in order")
        void keepsTheEarliest() {
            Map<String, List<TaskItem>> wave = new LinkedHashMap<>();
            wave.put("c", List.of(new TaskItem("t3", "x", 2)));
            wave.put("a", List.of(new TaskItem("t1", "x", 0)));
            wave.put("b", List.of(new TaskItem("t2", "x", 1)));

            var kept = TaskForceEngine.boundParallelMembers(wave, 2);

            assertEquals(List.of("a", "b"), new ArrayList<>(kept.keySet()));
            assertSame(wave, TaskForceEngine.boundParallelMembers(wave, 0));
            assertSame(wave, TaskForceEngine.boundParallelMembers(wave, 3));
        }

        @Test
        @DisplayName("the cap applies only while the split is enabled")
        void capOnlyWhileEnabled() {
            assertEquals(0, TaskForceEngine.parallelUnitCap(group(null)));
            assertEquals(4, TaskForceEngine.parallelUnitCap(group(enabled())));
            assertEquals(2, TaskForceEngine.parallelUnitCap(
                    group(new DocumentSplitConfig(true, null, null, null, null, 2, null, null, null, null, null))));
        }

        @Test
        @DisplayName("an EXECUTE wave runs at most maxParallelUnits members at once")
        void executeWave_runsAtMostTheCap() throws Exception {
            var engine = engine(source(DocumentSplitPlannerTest.chapters(3, 1, 10)));
            var config = group(new DocumentSplitConfig(true, null, null, null, null, 1, null, null, null, null, null));
            var gc = discussion(pdf());
            plan(engine, gc, config);
            var running = new AtomicInteger();
            var maxRunning = new AtomicInteger();
            when(memberTurnExecutor.executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any())).thenAnswer(inv -> {
                int now = running.incrementAndGet();
                maxRunning.accumulateAndGet(now, Math::max);
                Thread.sleep(50);
                running.decrementAndGet();
                GroupMember member = inv.getArgument(0);
                return new TranscriptEntry(member.agentId(), member.displayName(), "done", 1, "Execution", TranscriptEntryType.TASK_RESULT,
                        Instant.now(), null, null);
            });

            engine.executeTaskPhase(gc, config, List.of(), executePhase(), protocol(null), "q", 1, null, new AtomicInteger(), 50);

            assertEquals(1, maxRunning.get(), "maxParallelUnits 1: one member at a time");
            assertTrue(gc.getTaskList().all().stream().allMatch(t -> t.status() == TaskStatus.COMPLETED),
                    gc.getTaskList().all().toString());
        }
    }
}
