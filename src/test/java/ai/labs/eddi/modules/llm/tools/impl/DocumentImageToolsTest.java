/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.Resolution;
import ai.labs.eddi.engine.attachments.ShareParties;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.attachments.ShareReason;
import ai.labs.eddi.engine.attachments.ShareResult;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import ai.labs.eddi.modules.llm.tools.FileHandOn;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import dev.langchain4j.agent.tool.Tool;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP-2b.3: {@code extractDocumentImages} against a real extractor and an
 * in-memory store with the real stores' access rules. Realistic 24-hex ids.
 */
@DisplayName("DocumentImageTools — extractDocumentImages")
class DocumentImageToolsTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String FOREIGN = "6560a1b2c3d4e5f6a7b8c9d3";

    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", PdfFixtures.outlinedFigures(), CONV)
                .put(FOREIGN, "salary.pdf", "application/pdf", PdfFixtures.outlinedFigures(), STRANGER);
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1, REPORT))));
    }

    /** The defaults, except that the fixture's small chapters are not merged. */
    private static final SplitConfig SPLIT = new SplitConfig(SplitStrategy.AUTO, 10, 12_000, 0, 60);

    private DocumentImageTools tools(int maxPerUnit, int maxPerTurn) {
        var documentTools = new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SPLIT,
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10);
        var images = new EffectiveDocumentsConfig.Images(EffectiveDocumentsConfig.ImageMode.EMBEDDED, EffectiveDocumentsConfig.PageRender.NEVER,
                maxPerUnit, 1568, 48, 110);
        return new DocumentImageTools(memory, store, structure, documentTools, SPLIT, images, null,
                TurnCounter.onStep(memory, DocumentImageTools.KEY_EXTRACTIONS_PREFIX + "t"), maxPerTurn);
    }

    private DocumentImageTools tools() {
        return tools(20, 3);
    }

    private List<Attachment> recorded() {
        IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS);
        return AttachmentContextExtractor.attachmentsFrom(data.getResult()).stream().filter(AttachmentContextExtractor::isRecordedDerived)
                .toList();
    }

    @Test
    @DisplayName("built per turn and never served from the tool result cache")
    void isConversationBound() {
        assertTrue(ToolCacheService.isConversationBound(DocumentImageTools.class));
    }

    @Test
    @DisplayName("a chapter's figures: named, paged, sized and captioned as text, behind the data header, without a reference")
    void extractsAChapter() {
        String out = tools().extractDocumentImages("report.pdf", "u2");

        assertTrue(out.startsWith("Unit u2 of 'report.pdf', pages 3–4.\nExtracted 2 figures, recorded as files of this conversation."),
                out);
        assertTrue(out.contains("You cannot see these images in this turn"), out);
        assertTrue(out.contains(DocumentTools.DATA_HEADER + " (captions)\n- \"report.pdf — image p.3 "), out);
        assertTrue(out.contains(", caption: \"Figure 2.1: Revenue by region\""), out);
        assertTrue(out.contains(", caption: \"Figure 2.2: Costs [draft]\""), out);
        for (String ref : store.derivedRefs(REPORT, Derivation.Kind.IMAGE)) {
            assertFalse(out.contains(ref), "never a storage reference: " + out);
        }
        assertFalse(out.contains(REPORT), out);
    }

    @Test
    @DisplayName("each figure is recorded as a derived selector of its IMAGE file, and is then an entry of the listing")
    void recordsOneSelectorPerFigure() throws Exception {
        tools().extractDocumentImages("report.pdf", "u2");

        List<Attachment> figures = recorded();
        assertEquals(2, figures.size());
        Set<String> imageRefs = Set.copyOf(store.derivedRefs(REPORT, Derivation.Kind.IMAGE));
        for (Attachment figure : figures) {
            assertTrue(imageRefs.contains(figure.getStorageRef()));
            assertEquals("true", figure.getMetadata().get(AttachmentSelector.META_DERIVED));
            assertEquals(REPORT, figure.getMetadata().get(AttachmentSelector.META_ROOT));
            assertTrue(figure.getMimeType().startsWith("image/"), figure.getMimeType());
            assertTrue(figure.getSizeBytes() > 0);
            assertEquals(Derivation.Kind.IMAGE, store.getDerivation(figure.getStorageRef(), CONV).orElseThrow().kind());
        }
        ConversationListing listing = ConversationListing.of(CONV, store, Set.of(), AttachmentContextExtractor.recordedDerived(memory));
        for (Attachment figure : figures) {
            assertTrue(listing.displayNames().contains(figure.getFileName()), listing.displayNames().toString());
        }
    }

    @Test
    @DisplayName("a recorded figure is handed to a delegate by its name: an image file, granted, without the derived mark")
    void handedOnByName() throws Exception {
        String delegate = "64b7f0c2a1d3e4f5a6b7c8dc";
        tools().extractDocumentImages("report.pdf", "u2");
        Attachment figure = recorded().getFirst();
        var service = new AttachmentShareService(store, new SimpleMeterRegistry(), null, structure);
        ConversationListing listing = ConversationListing.of(CONV, store, Set.of(), AttachmentContextExtractor.recordedDerived(memory));

        Resolution names = service.resolveNames(listing, List.of(figure.getFileName()));
        assertTrue(names.refused().isEmpty(), names.refused().toString());
        ShareResult result = service.share(CONV, listing, names.selectors(), delegate, ShareReason.DELEGATION,
                new SharePolicy(5, 10, 3, 0, Set.of(), null, SPLIT), ShareParties.UNKNOWN);

        assertEquals(1, result.shared().size(), result.refused().toString());
        ShareResult.Shared shared = result.shared().getFirst();
        assertEquals(figure.getStorageRef(), shared.selector().storageRef());
        assertTrue(shared.selector().isWholeFile());
        assertTrue(shared.mimeType().startsWith("image/"), shared.mimeType());
        assertFalse(shared.selector().toMetadata().containsKey(AttachmentSelector.META_DERIVED),
                "the delegate receives a file of its turn, not a recorded view it would skip");
        assertTrue(store.load(figure.getStorageRef(), delegate).length > 0, "the delegate can read the figure");
    }

    @Test
    @DisplayName("extracting the same pages again records nothing twice")
    void recordsOnce() {
        tools().extractDocumentImages("report.pdf", "u2");
        tools().extractDocumentImages("report.pdf", "p3-4");

        assertEquals(2, recorded().size());
    }

    @Test
    @DisplayName("images.maxPerUnit figures per call; the rest are counted, not recorded")
    void perCallCap() {
        String out = tools(1, 3).extractDocumentImages("report.pdf", "u2");

        assertEquals(1, recorded().size());
        assertTrue(out.contains("Extracted 1 figure,"), out);
        assertTrue(out.contains("1 more figure could not be included"), out);
    }

    @Test
    @DisplayName("at most max-image-extractions-per-turn calls, counted before the work")
    void perTurnCap() {
        var tools = tools(20, 2);
        tools.extractDocumentImages("report.pdf", "u1");
        tools.extractDocumentImages("report.pdf", "nonsense-not-a-unit");
        tools.extractDocumentImages("report.pdf", "u9");

        String out = tools.extractDocumentImages("report.pdf", "u2");

        assertTrue(out.startsWith("Not extracted: at most 2 image extractions can be made per turn."), out);
        assertTrue(recorded().isEmpty());
    }

    @Test
    @DisplayName("a file of another conversation is not found, and nothing is recorded")
    void foreignFile() {
        String out = tools().extractDocumentImages("salary.pdf", "u2");

        assertTrue(out.startsWith("No file named 'salary.pdf' was found in this conversation."), out);
        assertTrue(store.derivedRefs(FOREIGN, Derivation.Kind.IMAGE).isEmpty());
    }

    @Test
    @DisplayName("a file withheld earlier is not selectable, so none of its figures is")
    void withheldRoot() {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
        memory.startNextStep();

        String out = tools().extractDocumentImages("report.pdf", "u2");

        assertTrue(out.startsWith("No file named 'report.pdf' was found"), out);
        assertTrue(store.derivedRefs(REPORT, Derivation.Kind.IMAGE).isEmpty(), "nothing was extracted");
    }

    @Test
    @DisplayName("pages without figures say so")
    void noFigures() {
        String out = tools().extractDocumentImages("report.pdf", "p1-2");

        assertTrue(out.endsWith("No figures were extracted from these pages."), out);
        assertTrue(recorded().isEmpty());
    }

    @Test
    @DisplayName("listAttachments offers an extracted figure only what works with it: handing it on, never readDocumentUnit")
    void listedFigureIsNotOfferedToReadDocumentUnit() {
        tools().extractDocumentImages("report.pdf", "u2");
        var read = new ReadAttachmentTool(store, new AttachmentTextExtractor(50_000), CONV, () -> new WithheldFiles(Set.of(), false),
                withheld -> ConversationListing.of(CONV, store, withheld, AttachmentContextExtractor.recordedDerived(memory)));

        List<String> withHandOn = read.withFileHandOn(() -> true).listAttachments().lines().filter(l -> l.contains(" — image p.")).toList();
        List<String> without = read.withFileHandOn(() -> false).listAttachments().lines().filter(l -> l.contains(" — image p.")).toList();

        assertEquals(2, withHandOn.size(), withHandOn.toString());
        for (String line : withHandOn) {
            assertFalse(line.contains("readDocumentUnit"), line);
            assertTrue(line.contains("hand it to another agent by this name"), line);
        }
        // Without converseWithAgent taking files, handing on is not offered.
        for (String line : without) {
            assertFalse(line.contains("readDocumentUnit") || line.contains("another agent"), line);
            assertTrue(line.contains("it may be shown to you on a later turn"), line);
        }
    }

    @Test
    @DisplayName("the hand-on flag the dynamic-agent tools record is what the figure hints read, per task")
    void fileHandOnIsReadPerTask() {
        assertFalse(FileHandOn.of(memory, "t").getAsBoolean(), "absent means no");
        FileHandOn.mark(memory, "t", true);
        assertTrue(FileHandOn.of(memory, "t").getAsBoolean());
        assertFalse(FileHandOn.of(memory, "other").getAsBoolean());
        FileHandOn.mark(memory, "t", false);
        assertFalse(FileHandOn.of(memory, "t").getAsBoolean());
    }

    @Test
    @DisplayName("readDocumentUnit on a figure's name says it is an image to hand on, not a unit to name")
    void readDocumentUnitOnAFigure() {
        tools().extractDocumentImages("report.pdf", "u2");
        String figure = recorded().get(0).getFileName();
        var documentTools = new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SPLIT,
                TurnCounter.onStep(memory, DocumentTools.KEY_READS_PREFIX + "t"), 10);

        String without = documentTools.readDocumentUnit(figure, "");
        String out = documentTools.withFileHandOn(() -> true).readDocumentUnit(figure, "");

        assertTrue(out.startsWith("'" + figure + "' is an image, not a document"), out);
        assertTrue(out.contains("Hand it to another agent by this name"), out);
        assertTrue(without.startsWith("'" + figure + "' is an image, not a document"), without);
        assertFalse(without.contains("another agent"), without);
        assertTrue(without.contains("It may be shown to you on a later turn."), without);
    }

    @Test
    @DisplayName("the description tells the model it cannot see the images this turn")
    void description() throws Exception {
        String description = String.join("", DocumentImageTools.class.getMethod("extractDocumentImages", String.class, String.class)
                .getAnnotation(Tool.class).value());

        assertTrue(description.contains("You cannot see the images in this turn"), description);
        assertTrue(description.contains("another agent"), description);
    }
}
