/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberFailurePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberUnavailablePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskAttachmentRef;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterView;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.MemberPriceLookup;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP 3.3 through the engine: the chapter results are merged in document order
 * whatever order the members finished in, a failed chapter is retried once on
 * another member and then named in place (or ends the run under {@code FAIL}),
 * {@code maxCostPerUnit} stops a runaway chapter, {@code CONCATENATE} answers
 * with no model call, and a second identical run takes no member turn for the
 * chapters it finds in the {@code SUMMARY} cache.
 */
@DisplayName("TaskForceEngine — ordered merge, unit failure policy, maxCostPerUnit, SUMMARY cache")
class TaskForceEngineOrderedMergeTest {

    private static final String MODERATOR = "mod";
    private static final String PDF_REF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String GC_ID = "gc-1";
    private static final String MODEL = "openai/gpt-4o";

    private final ITemplatingEngine templates = new TemplatingEngine(Engine.builder().addDefaults().build());
    private MemberTurnExecutor memberTurnExecutor;

    private TaskForceEngine engine(List<DocumentUnit> chapters, ChapterSummaryCache cache) {
        memberTurnExecutor = mock(MemberTurnExecutor.class);
        when(memberTurnExecutor.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var engine = new TaskForceEngine(memberTurnExecutor, templates, mock(IJsonSerialization.class), Executors.newVirtualThreadPerTaskExecutor(),
                new CallerIdentityContext(null, null), new ConcurrentHashMap<>(), 180, 5);
        var resolver = mock(TaskAttachmentResolver.class);
        when(resolver.resolve(any(), any(), any(SplitConfig.class))).thenAnswer(inv -> {
            List<TaskAttachmentRef> refs = inv.getArgument(1);
            SplitConfig split = inv.getArgument(2);
            return new TaskAttachmentResolver.Resolution(
                    refs.stream().map(r -> new AttachmentSelector(PDF_REF, r.pages(), r.unit(), r.unit() != null ? split.hash() : null)).toList(),
                    null);
        });
        engine.setTaskAttachmentResolver(resolver);
        StructureAvailability availability = (ref, conversationId, split, wait) -> new DocumentManifest(PDF_REF, "sha",
                chapters.getLast().lastPage(), SplitStrategy.OUTLINE, chapters, List.of(), List.of());
        engine.setDocumentSplitSource(new DocumentSplitSource(() -> null, DocumentSettings::none, availability,
                (ref, conv) -> new OwnerRef(OwnerScope.CONVERSATION, conv, null), null, MemberPriceLookup.NONE, templates));
        engine.setSummaryCache(cache);
        return engine;
    }

    private static AgentGroupConfiguration group(DocumentSplitConfig split) {
        var config = new AgentGroupConfiguration();
        config.setModeratorAgentId(MODERATOR);
        config.setMembers(new ArrayList<>(List.of(new GroupMember(MODERATOR, "Moderator", 0, null), new GroupMember("a", "A", 1, null),
                new GroupMember("b", "B", 2, null), new GroupMember("c", "C", 3, null))));
        config.setDocumentSplit(split);
        return config;
    }

    private static DocumentSplitConfig split(String merge, Double maxCostPerUnit, String onUnitFailure, Boolean retry) {
        return new DocumentSplitConfig(true, null, null, null, null, null, null,
                merge != null ? new DocumentSplitConfig.Merge(merge, null) : null, maxCostPerUnit, onUnitFailure, retry);
    }

    private static GroupConversation discussion(String id) {
        var gc = new GroupConversation();
        gc.setId(id);
        gc.setAttachments(new ArrayList<>(List.of(new Attachment("application/pdf", "Annual report.pdf", 1_000, PDF_REF))));
        return gc;
    }

    private static DiscussionPhase planPhase() {
        return new DiscussionPhase("Task Planning", PhaseType.PLAN, "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1);
    }

    private static DiscussionPhase executePhase() {
        return new DiscussionPhase("Execution", PhaseType.EXECUTE, "ALL", TurnOrder.PARALLEL, ContextScope.TASK_ONLY, false, null, 1, false);
    }

    private static DiscussionPhase synthesisPhase(String template) {
        return new DiscussionPhase("Final Synthesis", PhaseType.SYNTHESIS, "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, template,
                1);
    }

    private static ProtocolConfig protocol(MemberFailurePolicy onFailure) {
        return new ProtocolConfig(5, onFailure, 0, MemberUnavailablePolicy.SKIP, 0, null, null);
    }

    /** PLAN, then EXECUTE, with member turns answered by {@code answer}. */
    private void run(TaskForceEngine engine, GroupConversation gc, AgentGroupConfiguration config, MemberFailurePolicy onFailure,
                     TurnAnswer answer)
            throws Exception {
        run(engine, gc, config, onFailure, answer, "Summarize the report");
    }

    /** As above, for the given discussion question. */
    private void run(TaskForceEngine engine, GroupConversation gc, AgentGroupConfiguration config, MemberFailurePolicy onFailure,
                     TurnAnswer answer, String question)
            throws Exception {
        when(memberTurnExecutor.executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> answer.answer(inv.getArgument(0), inv.getArgument(1), inv.getArgument(8)));
        engine.executeTaskPhase(gc, config, List.of(config.getMembers().getFirst()), planPhase(), protocol(onFailure), question, 0,
                null, new AtomicInteger(), 50);
        engine.executeTaskPhase(gc, config, List.of(), executePhase(), protocol(onFailure), question, 1, null, new AtomicInteger(),
                50);
    }

    @FunctionalInterface
    interface TurnAnswer {
        TranscriptEntry answer(GroupMember member, GroupConversation gc, List<AttachmentSelector> parts) throws Exception;
    }

    private static TranscriptEntry result(GroupMember member, String text) {
        return new TranscriptEntry(member.agentId(), member.displayName(), text, 1, "Execution", TranscriptEntryType.TASK_RESULT, Instant.now(),
                null, null);
    }

    private static TranscriptEntry skipped(GroupMember member) {
        return new TranscriptEntry(member.agentId(), member.displayName(), null, 1, "Execution", TranscriptEntryType.SKIPPED, Instant.now(),
                MemberTurnExecutor.REASON_NOT_DEPLOYED, null);
    }

    private static String summaryOf(List<AttachmentSelector> parts) {
        return "Summary of pages " + parts.getFirst().pages();
    }

    private static final TurnAnswer SUMMARIZE = (member, gc, parts) -> result(member, summaryOf(parts));

    private static List<String> resultOrder(GroupConversation gc) {
        return gc.getTranscript().stream().filter(e -> e.type() == TranscriptEntryType.TASK_RESULT && e.content() != null
                && e.content().startsWith("Summary of pages")).map(TranscriptEntry::content).toList();
    }

    private static TaskItem taskOf(GroupConversation gc, String label) {
        return gc.getTaskList().latestChapterTasks().stream().filter(v -> v.chapter().label().equals(label)).findFirst().orElseThrow().task();
    }

    @Nested
    @DisplayName("ordered merge")
    class OrderedMerge {

        @Test
        @DisplayName("members finishing in shuffled order still merge in document order, each headed by title and pages")
        void shuffledCompletion_mergesInDocumentOrder() throws Exception {
            var chapters = DocumentSplitPlannerTest.chapters(6, 4, 1_000);
            var engine = engine(chapters, null);
            var gc = discussion(GC_ID);
            var config = group(split(null, null, null, null));

            // The first chapter is held until the last one has returned, so the
            // completion order is forced, not left to timing. The first and the last
            // chapter go to different takers (round-robin over more than one), so the
            // hold cannot block the chapter it waits for.
            var lastDone = new CountDownLatch(1);
            List<String> completed = Collections.synchronizedList(new ArrayList<>());
            run(engine, gc, config, MemberFailurePolicy.SKIP, (member, g, parts) -> {
                String pages = parts.getFirst().pages();
                if (pages.equals("1-4")) {
                    assertTrue(lastDone.await(30, TimeUnit.SECONDS), "the last chapter never finished");
                }
                completed.add(summaryOf(parts));
                if (pages.equals("21-24")) {
                    lastDone.countDown();
                }
                return result(member, summaryOf(parts));
            });

            List<String> documentOrder = List.of("Summary of pages 1-4", "Summary of pages 5-8", "Summary of pages 9-12", "Summary of pages 13-16",
                    "Summary of pages 17-20", "Summary of pages 21-24");
            assertEquals(documentOrder.size(), completed.size());
            assertTrue(completed.indexOf(documentOrder.getFirst()) > completed.indexOf(documentOrder.getLast()),
                    "the first chapter must finish after the last for this test to mean anything: " + completed);

            String prompt = ChapterResults.synthesisInput("default prompt", synthesisPhase(null), "Summarize the report", gc, config, null,
                    MODERATOR);
            int last = -1;
            for (int i = 0; i < documentOrder.size(); i++) {
                String heading = "[u" + (i + 1) + " 'Chapter " + (i + 1) + "', p." + (i * 4 + 1) + "–" + (i * 4 + 4) + "]";
                int at = prompt.indexOf(heading + "\n```\n" + documentOrder.get(i) + "\n```");
                assertTrue(at > last, "chapter " + (i + 1) + " out of order or missing:\n" + prompt);
                last = at;
            }
            assertFalse(prompt.contains("default prompt"), "the ordered merge replaces the default synthesis prompt");
        }

        @Test
        @DisplayName("an author's own synthesis template is kept, followed by the ordered results")
        void authorTemplate_keptAndFollowed() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(2, 4, 1_000), null);
            var gc = discussion(GC_ID);
            var config = group(split(null, null, null, null));
            run(engine, gc, config, MemberFailurePolicy.SKIP, SUMMARIZE);

            String input = ChapterResults.synthesisInput("AUTHOR TEXT", synthesisPhase("AUTHOR {question}"), "q", gc, config, null, MODERATOR);

            assertTrue(input.startsWith("AUTHOR TEXT"), input);
            assertTrue(input.indexOf("[u1 'Chapter 1', p.1–4]") < input.indexOf("[u2 'Chapter 2', p.5–8]"), input);
        }

        @Test
        @DisplayName("a synthesis phase whose context scope is NONE gets no chapter results appended")
        void contextScopeNone_withholdsChapterResults() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(2, 4, 1_000), null);
            var gc = discussion(GC_ID);
            var config = group(split(null, null, null, null));
            run(engine, gc, config, MemberFailurePolicy.SKIP, SUMMARIZE);
            var none = new DiscussionPhase("Final Synthesis", PhaseType.SYNTHESIS, "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.NONE, false,
                    "AUTHOR {question}", 1);

            assertEquals("AUTHOR TEXT", ChapterResults.synthesisInput("AUTHOR TEXT", none, "q", gc, config, null, MODERATOR));
        }

        @Test
        @DisplayName("a discussion whose split filed no chapters synthesizes as before")
        void noChapters_promptUnchanged() {
            var gc = discussion(GC_ID);
            assertEquals("p", ChapterResults.synthesisInput("p", synthesisPhase(null), "q", gc, group(split(null, null, null, null)), null,
                    MODERATOR));
        }

        @Test
        @DisplayName("CONCATENATE: the answer is the results in document order, with no model call")
        void concatenate_noModelCall() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(3, 4, 1_000), null);
            var gc = discussion(GC_ID);
            var config = group(split("CONCATENATE", null, null, false));
            run(engine, gc, config, MemberFailurePolicy.SKIP, (member, g, parts) -> parts.getFirst().pages().equals("5-8")
                    ? skipped(member)
                    : result(member, summaryOf(parts)));

            assertTrue(engine.concatenatesChapters(gc, config));
            TranscriptEntry answer = engine.concatenateChapters(gc, config, synthesisPhase(null), 2, null);

            assertEquals(TranscriptEntryType.SYNTHESIS, answer.type());
            assertTrue(answer.answered());
            assertEquals("[u1 'Chapter 1', p.1–4]\nSummary of pages 1-4\n\n"
                    + "[u2 'Chapter 2', p.5–8: not summarized — Agent not deployed]\n\n"
                    + "[u3 'Chapter 3', p.9–12]\nSummary of pages 9-12", answer.content());
            verify(memberTurnExecutor, never()).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any());
            verify(memberTurnExecutor, never()).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            assertFalse(engine.concatenatesChapters(gc, group(split(null, null, null, null))), "MODERATOR_SYNTHESIS is the default");
        }
    }

    @Nested
    @DisplayName("unit failure policy")
    class UnitFailure {

        private final List<DocumentUnit> chapters = DocumentSplitPlannerTest.chapters(3, 4, 1_000);

        /** Member "a" (chapter 1 under round robin) produces nothing. */
        private final TurnAnswer aFails = (member, gc, parts) -> member.agentId().equals("a") ? skipped(member) : result(member, summaryOf(parts));

        @Test
        @DisplayName("a failed chapter is retried once on another member, which is not counted as a rework")
        void retriedOnAnotherMember() throws Exception {
            var engine = engine(chapters, null);
            var gc = discussion(GC_ID);
            run(engine, gc, group(split(null, null, null, null)), MemberFailurePolicy.SKIP, aFails);

            TaskItem first = taskOf(gc, "u1");
            assertEquals(TaskStatus.COMPLETED, first.status());
            assertEquals("b", first.assignedAgentId(), "the next taker after the member that failed");
            assertEquals("Summary of pages 1-4", first.result());
            assertEquals(0, gc.getTaskList().reworkCount(first.id()), "a retry is no rework");
            assertTrue(gc.getTaskList().chapterOf(first.id()).retried());
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.content() != null && e.content().startsWith("Chapter u1 is retried on B")));
        }

        @Test
        @DisplayName("a chapter that fails again after its retry is a named gap (NOTE_GAP) and the run goes on")
        void failsTwice_namedGap() throws Exception {
            var engine = engine(chapters, null);
            var gc = discussion(GC_ID);
            var config = group(split(null, null, null, null));
            run(engine, gc, config, MemberFailurePolicy.ABORT, (member, g, parts) -> parts.getFirst().pages().equals("1-4")
                    ? skipped(member)
                    : result(member, summaryOf(parts)));

            assertEquals(TaskStatus.FAILED, taskOf(gc, "u1").status());
            assertEquals(TaskStatus.COMPLETED, taskOf(gc, "u3").status(), "NOTE_GAP: onAgentFailure=ABORT does not stop the chapters");
            String prompt = ChapterResults.synthesisInput("p", synthesisPhase(null), "q", gc, config, null, MODERATOR);
            assertTrue(prompt.contains("[u1 'Chapter 1', p.1–4: not summarized — Agent not deployed]"), prompt);
            assertTrue(prompt.contains("1 not summarized"), prompt);
        }

        @Test
        @DisplayName("retryOnOtherMember false: the first failure is the gap")
        void noRetry_gapAtOnce() throws Exception {
            var engine = engine(chapters, null);
            var gc = discussion(GC_ID);
            run(engine, gc, group(split(null, null, null, false)), MemberFailurePolicy.SKIP, aFails);

            TaskItem first = taskOf(gc, "u1");
            assertEquals(TaskStatus.FAILED, first.status());
            assertEquals("a", first.assignedAgentId());
            assertEquals("Agent not deployed", gc.getTaskList().chapterOf(first.id()).gapReason());
        }

        @Test
        @DisplayName("onUnitFailure FAIL: a chapter that fails for good ends the run, whatever onAgentFailure says")
        void fail_aborts() throws Exception {
            var engine = engine(chapters, null);
            var gc = discussion(GC_ID);
            var ex = assertThrows(GroupDiscussionException.class,
                    () -> run(engine, gc, group(split(null, null, "FAIL", false)), MemberFailurePolicy.SKIP, aFails));
            assertTrue(ex.getMessage().contains("chapter u1 (pages 1-4) was not summarized"), ex.getMessage());
            assertTrue(ex.getMessage().contains("onUnitFailure is FAIL"), ex.getMessage());
        }

        @Test
        @DisplayName("a turn that throws is a unit failure with the engine's own reason, never the exception text")
        void thrownTurn_engineReason() throws Exception {
            var engine = engine(chapters, null);
            var gc = discussion(GC_ID);
            var config = group(split(null, null, null, false));
            run(engine, gc, config, MemberFailurePolicy.SKIP, (member, g, parts) -> {
                if (member.agentId().equals("a")) {
                    throw new GroupDiscussionException("provider said: secret-ish detail");
                }
                return result(member, summaryOf(parts));
            });

            String prompt = ChapterResults.synthesisInput("p", synthesisPhase(null), "q", gc, config, null, MODERATOR);
            assertTrue(prompt.contains("not summarized — " + TaskForceEngine.GAP_TURN_FAILED), prompt);
            assertFalse(prompt.contains("secret-ish"), prompt);
        }
    }

    @Nested
    @DisplayName("maxCostPerUnit")
    class MaxCostPerUnit {

        @Test
        @DisplayName("a chapter whose turn spends the bound gets no retry; the transcript says so and the merge names the bound")
        void overBound_noRetry() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(3, 4, 1_000), null);
            var gc = discussion(GC_ID);
            var config = group(split(null, 0.40, null, true));
            run(engine, gc, config, MemberFailurePolicy.SKIP, (member, g, parts) -> {
                if (member.agentId().equals("a")) {
                    g.getMemberCosts().merge("a", 0.55, Double::sum); // a runaway turn that answered nothing
                    return skipped(member);
                }
                return result(member, summaryOf(parts));
            });

            TaskItem first = taskOf(gc, "u1");
            assertEquals(TaskStatus.FAILED, first.status());
            assertEquals("a", first.assignedAgentId(), "no retry once the bound is reached");
            var chapter = gc.getTaskList().chapterOf(first.id());
            assertTrue(chapter.capped());
            assertEquals(0.55, chapter.spentUsd(), 1e-9);
            assertTrue(gc.getTranscript().stream().anyMatch(e -> e.content() != null
                    && e.content().startsWith("Chapter u1 reached documentSplit.maxCostPerUnit")));
            assertTrue(chapter.gapReason().contains("maxCostPerUnit"), chapter.gapReason());
        }

        @Test
        @DisplayName("a result paid above the bound is kept, but VERIFY may not send it back for rework")
        void overBoundResult_keptButNoRework() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(3, 4, 1_000), null);
            var gc = discussion(GC_ID);
            var config = group(split(null, 0.40, null, true));
            run(engine, gc, config, MemberFailurePolicy.SKIP, (member, g, parts) -> {
                g.getMemberCosts().merge(member.agentId(), 0.50, Double::sum);
                return result(member, summaryOf(parts));
            });

            TaskItem first = taskOf(gc, "u1");
            assertEquals(TaskStatus.COMPLETED, first.status());
            assertTrue(gc.getTaskList().chapterOf(first.id()).capped());
        }

        @Test
        @DisplayName("costs are added as decimals: 0.35 and 0.05 reach a bound of 0.40")
        void decimalAccumulation_reachesTheBound() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(1, 4, 1_000), null);
            var gc = discussion(GC_ID);
            run(engine, gc, group(split(null, 0.40, null, true)), MemberFailurePolicy.SKIP, (member, g, parts) -> {
                if (member.agentId().equals("a")) {
                    g.getMemberCosts().merge("a", 0.35, Double::sum);
                    return skipped(member);
                }
                g.getMemberCosts().merge(member.agentId(), 0.05, Double::sum);
                return result(member, summaryOf(parts));
            });

            var chapter = gc.getTaskList().chapterOf(taskOf(gc, "u1").id());
            assertTrue(chapter.capped(), "spent " + chapter.spentUsd());
        }

        @Test
        @DisplayName("a plan that files no chapters retires the earlier batch")
        void planWithoutChapters_retiresEarlierBatch() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(2, 4, 1_000), null);
            var gc = discussion(GC_ID);
            run(engine, gc, group(split(null, null, null, null)), MemberFailurePolicy.SKIP, SUMMARIZE);
            assertEquals(2, gc.getTaskList().latestChapterTasks().size());

            TaskForceEngine.markChapters(gc, List.of(), Map.of(), null, Map.of());

            assertTrue(gc.getTaskList().latestChapterTasks().isEmpty(), "earlier chapter results must not feed the new round's merge");
        }

        @Test
        @DisplayName("under the bound nothing is noted")
        void underBound_quiet() throws Exception {
            var engine = engine(DocumentSplitPlannerTest.chapters(2, 4, 1_000), null);
            var gc = discussion(GC_ID);
            run(engine, gc, group(split(null, 0.40, null, true)), MemberFailurePolicy.SKIP, (member, g, parts) -> {
                g.getMemberCosts().merge(member.agentId(), 0.10, Double::sum);
                return result(member, summaryOf(parts));
            });
            assertTrue(gc.getTaskList().latestChapterTasks().stream().noneMatch(v -> v.chapter().capped()));
        }
    }

    @Nested
    @DisplayName("SUMMARY cache")
    class SummaryCache {

        private final InMemoryAttachmentStore store = new InMemoryAttachmentStore();

        private ChapterSummaryCache cache(Function<String, Optional<ChapterSummaryCache.Producer>> producers) {
            return new ChapterSummaryCache(() -> store, producers::apply);
        }

        private ChapterSummaryCache cache() {
            return cache(id -> Optional.of(new ChapterSummaryCache.Producer(3, MODEL)));
        }

        SummaryCache() {
            store.put(PDF_REF, "Annual report.pdf", "application/pdf", "%PDF-1.7 bytes".getBytes(StandardCharsets.UTF_8), GC_ID);
        }

        @Test
        @DisplayName("a second identical run performs zero member turns for the cached chapters, and still answers")
        void secondRun_zeroMemberTurns() throws Exception {
            var chapters = DocumentSplitPlannerTest.chapters(4, 4, 1_000);
            var config = group(split(null, null, null, null));

            var first = engine(chapters, cache());
            var gc1 = discussion(GC_ID);
            run(first, gc1, config, MemberFailurePolicy.SKIP, SUMMARIZE);
            verify(memberTurnExecutor, times(4)).executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            assertEquals(4, store.derivedRefs(PDF_REF, Derivation.Kind.SUMMARY).size());

            store.grantAccess(PDF_REF, "gc-2");
            var second = engine(chapters, cache());
            var gc2 = discussion("gc-2");
            run(second, gc2, config, MemberFailurePolicy.SKIP, (member, g, parts) -> {
                throw new AssertionError("no member turn may run for a cached chapter");
            });

            verify(memberTurnExecutor, never()).executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            verify(memberTurnExecutor, never()).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            for (ChapterView view : gc2.getTaskList().latestChapterTasks()) {
                assertEquals(TaskStatus.COMPLETED, view.task().status());
                assertEquals("Summary of pages " + view.chapter().pages(), view.task().result());
            }
            // The cached results are the members' own entries, so the round has an answer.
            assertEquals(4, gc2.getTranscript().stream().filter(e -> e.type() == TranscriptEntryType.TASK_RESULT && e.answered()
                    && !e.speakerAgentId().equals("system")).count());
            assertEquals(4, gc2.getTranscript().stream().filter(e -> e.content() != null && e.content().contains("summary cache")).count());
        }

        @Test
        @DisplayName("a different model is a miss: the member runs")
        void differentModel_miss() throws Exception {
            var chapters = DocumentSplitPlannerTest.chapters(2, 4, 1_000);
            var config = group(split(null, null, null, null));
            run(engine(chapters, cache()), discussion(GC_ID), config, MemberFailurePolicy.SKIP, SUMMARIZE);

            store.grantAccess(PDF_REF, "gc-2");
            var second = engine(chapters, cache(id -> Optional.of(new ChapterSummaryCache.Producer(3, "anthropic/claude"))));
            run(second, discussion("gc-2"), config, MemberFailurePolicy.SKIP, SUMMARIZE);
            verify(memberTurnExecutor, times(2)).executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("another discussion question on the same document is a miss: the members run again")
        void differentQuestion_miss() throws Exception {
            var chapters = DocumentSplitPlannerTest.chapters(2, 4, 1_000);
            var config = group(split(null, null, null, null));
            run(engine(chapters, cache()), discussion(GC_ID), config, MemberFailurePolicy.SKIP, SUMMARIZE, "What are the risks?");
            assertEquals(2, store.derivedRefs(PDF_REF, Derivation.Kind.SUMMARY).size());

            store.grantAccess(PDF_REF, "gc-2");
            var second = engine(chapters, cache());
            run(second, discussion("gc-2"), config, MemberFailurePolicy.SKIP, (member, g, parts) -> result(member, summaryOf(parts) + " (revenue)"),
                    "What is the revenue?");

            verify(memberTurnExecutor, times(2)).executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            assertEquals(4, store.derivedRefs(PDF_REF, Derivation.Kind.SUMMARY).size());
        }

        @Test
        @DisplayName("an unknown producer is neither looked up nor stored")
        void unknownProducer_noCache() throws Exception {
            var chapters = DocumentSplitPlannerTest.chapters(2, 4, 1_000);
            run(engine(chapters, cache(id -> Optional.empty())), discussion(GC_ID), group(split(null, null, null, null)),
                    MemberFailurePolicy.SKIP, SUMMARIZE);
            assertTrue(store.derivedRefs(PDF_REF, Derivation.Kind.SUMMARY).isEmpty());
        }

        @Test
        @DisplayName("a rework never takes the cached (rejected) result")
        void rework_bypassesTheCache() throws Exception {
            var chapters = DocumentSplitPlannerTest.chapters(1, 4, 1_000);
            var config = group(split(null, null, null, null));
            var engine = engine(chapters, cache());
            var gc = discussion(GC_ID);
            run(engine, gc, config, MemberFailurePolicy.SKIP, SUMMARIZE);

            TaskItem task = taskOf(gc, "u1");
            gc.getTaskList().verifyTask(task.id(), false, "Too short");
            gc.getTaskList().reworkTask(task.id(), "Too short");
            assertFalse(TaskForceEngine.mayUseCachedResult(gc.getTaskList(), gc.getTaskList().findById(task.id())));

            doAnswer(inv -> result(inv.getArgument(0), "A longer summary")).when(memberTurnExecutor)
                    .executeTaskTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
            engine.executeTaskPhase(gc, config, List.of(), executePhase(), protocol(MemberFailurePolicy.SKIP), "q", 1, null, new AtomicInteger(),
                    50);

            assertEquals("A longer summary", gc.getTaskList().findById(task.id()).result());
        }
    }
}
