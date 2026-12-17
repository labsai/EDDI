/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskAttachmentRef;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TaskAttachmentResolver} over the real {@link DocumentStructureService}
 * and extractor, with an in-memory store that keeps the real stores' ownership
 * rules. Ids are 24-hex.
 */
class TaskAttachmentResolverTest {

    private static final String GC = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String TXT = "6560a1b2c3d4e5f6a7b8c9d2";
    private static final String FOREIGN_PDF = "6560a1b2c3d4e5f6a7b8c9d4";

    /** Three flat outline chapters: 3, 4 and 5 pages. */
    private static final byte[] CHAPTERS = PdfFixtures.chapters(3, 4, 5);

    private DocumentStructureService service;
    private GroupConversation gc;
    private int maxPerTurn;

    @BeforeEach
    void setUp() {
        var store = new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf", CHAPTERS, GC)
                .put(TXT, "notes.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8), GC)
                .put(FOREIGN_PDF, "other.pdf", "application/pdf", CHAPTERS, STRANGER);
        service = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        gc = new GroupConversation();
        gc.setId(GC);
        var url = new Attachment();
        url.setMimeType("application/pdf");
        url.setUrl("https://example.com/hosted.pdf");
        gc.setAttachments(new ArrayList<>(List.of(new Attachment("application/pdf", "report.pdf", CHAPTERS.length, PDF),
                new Attachment("text/plain", "notes.txt", 5, TXT), url,
                new Attachment("application/pdf", "other.pdf", CHAPTERS.length, FOREIGN_PDF))));
        maxPerTurn = 5;
    }

    private TaskAttachmentResolver resolver() {
        return new TaskAttachmentResolver(() -> service, () -> maxPerTurn);
    }

    private DocumentUnit unit(String id) {
        DocumentManifest manifest = service.manifest(PDF, GC, service.deploymentSplit());
        return manifest.units().stream().filter(u -> u.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void aUnit_becomesItsPages_underTheGroupsSplit_withTheLabelsKept() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, "u2", null)));

        assertFalse(resolution.failed(), resolution.failure());
        AttachmentSelector selector = resolution.selectors().getFirst();
        DocumentUnit u2 = unit("u2");
        assertEquals(u2.firstPage() + "-" + u2.lastPage(), selector.pages());
        assertEquals("4-7", selector.pages(), "chapter 2 of a 3/4/5-page outline");
        assertEquals("u2", selector.unit());
        assertEquals(service.deploymentSplit().hash(), selector.split());
        assertEquals(PDF, selector.storageRef());
    }

    @Test
    void pagesAlone_areKept_withoutAUnitLabel() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, null, "2-5")));

        assertFalse(resolution.failed(), resolution.failure());
        assertEquals(new AttachmentSelector(PDF, "2-5", null, null), resolution.selectors().getFirst());
    }

    @Test
    void aUnitAndTheSamePages_resolveToTheUnit() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, "u2", "4-7")));

        assertFalse(resolution.failed(), resolution.failure());
        assertEquals("u2", resolution.selectors().getFirst().unit());
        assertEquals("4-7", resolution.selectors().getFirst().pages());
    }

    @Test
    void aUnitAndOtherPages_failTheTask_namingBoth() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, "u2", "1-3")));

        assertTrue(resolution.failed());
        assertTrue(resolution.failure().contains("u2") && resolution.failure().contains("4-7") && resolution.failure().contains("1-3"),
                resolution.failure());
        assertTrue(resolution.selectors().isEmpty());
    }

    @Test
    void noPart_isTheWholeFile() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(1, null, null)));

        assertFalse(resolution.failed(), resolution.failure());
        assertTrue(resolution.selectors().getFirst().isWholeFile());
        assertEquals(TXT, resolution.selectors().getFirst().storageRef());
    }

    @Test
    void anIndexPastTheLastAttachment_failsTheTask_namingBothNumbers() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(7, "u1", null)));

        assertTrue(resolution.failed());
        assertTrue(resolution.failure().contains("attachment 7") && resolution.failure().contains("4 attachments"), resolution.failure());
    }

    @Test
    void aNegativeOrMissingIndex_failsTheTask() {
        assertTrue(resolver().resolve(gc, List.of(new TaskAttachmentRef(-1, null, null))).failed());
        assertTrue(resolver().resolve(gc, List.of(new TaskAttachmentRef(null, "u1", null))).failed());
        var withNull = new ArrayList<TaskAttachmentRef>();
        withNull.add(null);
        assertTrue(resolver().resolve(gc, withNull).failed());
    }

    @Test
    void aUrlAttachment_cannotBeSentInParts() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(2, "u1", null)));

        assertTrue(resolution.failed());
        assertTrue(resolution.failure().contains("not a stored file"), resolution.failure());
    }

    @Test
    void aPartOfAFileThatIsNotAPdf_failsTheTask() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(1, null, "1-1")));

        assertTrue(resolution.failed());
        assertTrue(resolution.failure().contains("PDF"), resolution.failure());
    }

    @Test
    void anUnknownUnit_orPagesOutsideTheFile_failTheTask() {
        var unknown = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, "u9", null)));
        var outside = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, null, "10-40")));

        assertTrue(unknown.failed());
        assertTrue(unknown.failure().contains("u9"), unknown.failure());
        assertTrue(outside.failed());
        assertTrue(outside.failure().contains("12 pages"), outside.failure());
    }

    @Test
    void aFileTheDiscussionCannotRead_isNotFound_neverResolved() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(3, "u1", null)));

        assertTrue(resolution.failed());
        assertTrue(resolution.failure().contains("not found"), resolution.failure());
        assertFalse(resolution.failure().contains(FOREIGN_PDF), "a refusal names no storage reference");
    }

    @Test
    void moreFilePartsThanAMemberTurnTakes_failTheTask_namingBothNumbers() {
        maxPerTurn = 2;
        var refs = List.of(new TaskAttachmentRef(0, "u1", null), new TaskAttachmentRef(0, "u2", null), new TaskAttachmentRef(0, "u3", null));

        var resolution = resolver().resolve(gc, refs);

        assertTrue(resolution.failed());
        assertTrue(resolution.failure().contains("3 file parts") && resolution.failure().contains("at most 2"), resolution.failure());
    }

    @Test
    void severalParts_keepTheirOrder() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, "u3", null), new TaskAttachmentRef(0, "u1", null)));

        assertFalse(resolution.failed(), resolution.failure());
        assertEquals(List.of("8-12", "1-3"), resolution.selectors().stream().map(AttachmentSelector::pages).toList());
    }

    @Test
    void oneFailingPart_failsTheWholeTask_withNoSelectors() {
        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, "u1", null), new TaskAttachmentRef(9, null, null)));

        assertTrue(resolution.failed());
        assertTrue(resolution.selectors().isEmpty(), "never part of what was asked");
    }

    @Test
    void noDocumentService_failsATaskWithParts() {
        var resolution = new TaskAttachmentResolver(() -> null, () -> 5).resolve(gc, List.of(new TaskAttachmentRef(0, "u1", null)));

        assertTrue(resolution.failed());
        assertTrue(TaskAttachmentResolver.unavailable(List.of(new TaskAttachmentRef(0, null, null))).failed());
    }

    @Test
    void noRefs_resolveToNothing_andNeverFail() {
        assertFalse(resolver().resolve(gc, List.of()).failed());
        assertFalse(resolver().resolve(gc, null).failed());
        assertNull(TaskAttachmentResolver.unavailable(List.of()).failure());
    }

    private void passedDownAs(String pages) {
        var part = new Attachment("application/pdf", "report.pdf", CHAPTERS.length, PDF);
        part.setMetadata(new AttachmentSelector(PDF, pages, null, null).toMetadata());
        gc.setAttachments(new ArrayList<>(List.of(part)));
    }

    @Test
    void aPartPassedDown_isKeptWhenTheChildNamesNoPart_notWidenedToTheWholeFile() {
        passedDownAs("4-7");

        var resolution = resolver().resolve(gc, List.of(new TaskAttachmentRef(0, null, null)));

        assertFalse(resolution.failed(), resolution.failure());
        assertEquals("4-7", resolution.selectors().getFirst().pages());
    }

    @Test
    void aPartPassedDown_canBeNarrowed_butNotWidened() {
        passedDownAs("4-7");

        assertEquals("5-6", resolver().resolve(gc, List.of(new TaskAttachmentRef(0, null, "5-6"))).selectors().getFirst().pages());
        assertTrue(resolver().resolve(gc, List.of(new TaskAttachmentRef(0, null, "1-3"))).failed());
        assertTrue(resolver().resolve(gc, List.of(new TaskAttachmentRef(0, null, "4-9"))).failed());
    }
}
