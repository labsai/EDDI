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
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The split's refs through the real structure service and the real
 * {@link TaskAttachmentResolver}: what the planner writes resolves without a
 * failure — a chapter id together with its pages agree under the group's split,
 * a one-page chapter included, and a merged task resolves by pages.
 */
@DisplayName("documentSplit — planner refs through the real resolver")
class DocumentSplitPipelineTest {

    private static final String GC = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";

    /** Three flat outline chapters: 1, 3 and 2 pages. */
    private static final byte[] CHAPTERS = PdfFixtures.chapters(1, 3, 2);

    /**
     * No minimum: the fixture's tiny chapters stay chapters instead of merging
     * forward.
     */
    private static final DocumentSplitConfig.Split KEEP_SMALL = new DocumentSplitConfig.Split(null, null, null, 0, null);

    private List<TaskItem> run(DocumentSplitConfig split, List<GroupMember> members) throws Exception {
        var store = new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", CHAPTERS, GC);
        var service = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        var templates = new TemplatingEngine(Engine.builder().addDefaults().build());
        var engine = new TaskForceEngine(mock(MemberTurnExecutor.class), templates, mock(IJsonSerialization.class),
                Executors.newVirtualThreadPerTaskExecutor(), new CallerIdentityContext(null, null), new ConcurrentHashMap<>(), 180, 5);
        engine.setTaskAttachmentResolver(new TaskAttachmentResolver(() -> service, () -> 5));
        engine.setDocumentSplitSource(new DocumentSplitSource(() -> service, DocumentSettings::none, StructureAvailability.inline(() -> service),
                null, null, null, templates));

        var config = new AgentGroupConfiguration();
        config.setMembers(members);
        config.setDocumentSplit(split);
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachments(new ArrayList<>(List.of(new Attachment("application/pdf", "report.pdf", CHAPTERS.length, PDF))));
        var phase = new DiscussionPhase("Task Planning", PhaseType.PLAN, "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1);

        engine.materializeTasks(gc, config, engine.taskDefinitions(gc, config, null, 0, phase), 0, phase);
        return gc.getTaskList().all().stream().sorted(Comparator.comparingInt(TaskItem::priority)).toList();
    }

    @Test
    @DisplayName("one task per chapter: unit and pages agree, a one-page chapter included")
    void unitAndPagesAgree() throws Exception {
        var split = new DocumentSplitConfig(true, KEEP_SMALL, null, null, null, null, null, null, null, null, null);

        List<TaskItem> tasks = run(split, List.of(new GroupMember("a", "A", 1, null), new GroupMember("b", "B", 2, null)));

        assertEquals(3, tasks.size());
        assertEquals(List.of("1-1", "2-4", "5-6"), tasks.stream().map(t -> t.attachments().getFirst().pages()).toList());
        assertEquals(List.of("u1", "u2", "u3"), tasks.stream().map(t -> t.attachments().getFirst().unit()).toList());
        for (TaskItem task : tasks) {
            assertEquals(TaskStatus.ASSIGNED, task.status(), String.valueOf(task.verificationNote()));
            assertEquals(PDF, task.attachments().getFirst().storageRef());
        }
    }

    @Test
    @DisplayName("a merged task resolves by its pages, with no unit")
    void mergedTaskResolvesByPages() throws Exception {
        var split = new DocumentSplitConfig(true, KEEP_SMALL, null, null, 2, null, null, null, null, null, null);

        List<TaskItem> tasks = run(split, List.of(new GroupMember("a", "A", 1, null)));

        assertEquals(2, tasks.size());
        tasks.forEach(t -> assertEquals(TaskStatus.ASSIGNED, t.status(), String.valueOf(t.verificationNote())));
        TaskItem merged = tasks.stream().filter(t -> t.attachments().getFirst().unit() == null).findFirst().orElseThrow();
        assertNull(merged.attachments().getFirst().unit());
        assertEquals(6, tasks.stream().mapToInt(t -> {
            String[] p = t.attachments().getFirst().pages().split("-");
            return Integer.parseInt(p[1]) - Integer.parseInt(p[0]) + 1;
        }).sum(), "every page once");
    }

    @Test
    @DisplayName("a file handed down with a page range is not split: no chapter outside it is read or named")
    void handedDownPartIsNotSplit() throws Exception {
        var store = new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", CHAPTERS, GC);
        var service = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        var source = new DocumentSplitSource(() -> service, DocumentSettings::none, StructureAvailability.inline(() -> service), null, null, null,
                new TemplatingEngine(Engine.builder().addDefaults().build()));
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        config.setDocumentSplit(new DocumentSplitConfig(true, KEEP_SMALL, null, null, null, null, null, null, null, null, null));
        var part = new Attachment("application/pdf", "report.pdf", CHAPTERS.length, PDF);
        part.getMetadata().put(AttachmentSelector.META_PAGES, "1-1");
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachments(new ArrayList<>(List.of(part)));

        DocumentSplitSource.Outcome outcome = source.plan(gc, config);

        assertFalse(outcome.ran());
        assertEquals(0, outcome.tasks().size());
        assertTrue(outcome.notes().getFirst().contains("handed down"), outcome.notes().toString());
    }
}
