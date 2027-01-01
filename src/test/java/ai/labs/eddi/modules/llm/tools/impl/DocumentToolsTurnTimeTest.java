/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.RenderFixtures;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * A document tool runs inside a turn, so every read it asks for is told what
 * the turn has left.
 */
@DisplayName("Document tools hand the turn's time to every read")
class DocumentToolsTurnTimeTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c9d0";

    private InMemoryAttachmentStore store;
    private ConversationMemory memory;
    private DocumentStructureService structure;
    private DocumentTools documentTools;

    @BeforeEach
    void setUp() {
        store = new InMemoryAttachmentStore().put(REPORT, "report.pdf", "application/pdf", RenderFixtures.ruledTable(), CONV);
        memory = new ConversationMemory(CONV, "agent-a", 1, "user-1");
        memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() + 300_000);
        memory.getCurrentStep().storeData(
                new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", "report.pdf", 1, REPORT))));
        structure = spy(new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none()));
        documentTools = new DocumentTools(memory, store, structure, new AttachmentTextExtractor(50_000), SplitConfig.defaults(),
                TurnCounter.local(), 10);
    }

    /** The reads the tool itself asked for, by their last argument. */
    private void assertToldTheTurnsTime() {
        List<Invocation> reads = Mockito.mockingDetails(structure).getInvocations().stream()
                .filter(i -> List.of("manifest", "resolve", "blocks").contains(i.getMethod().getName()))
                .toList();
        List<Invocation> timed = reads.stream().filter(i -> Arrays.asList(i.getMethod().getParameterTypes()).contains(ReadTime.class)).toList();
        assertFalse(timed.isEmpty(), "read nothing");
        for (Invocation read : timed) {
            var time = (ReadTime) read.getArguments()[read.getArguments().length - 1];
            assertTrue(time.turnEnds() != null && time.rendersUntil() != null, "not told: " + read);
        }
    }

    @Test
    @DisplayName("describeDocument")
    void describe() {
        documentTools.describeDocument("report.pdf");
        assertToldTheTurnsTime();
    }

    @Test
    @DisplayName("readDocumentUnit")
    void readUnit() {
        documentTools.readDocumentUnit("report.pdf", "p1");
        assertToldTheTurnsTime();
    }

    @Test
    @DisplayName("searchDocument")
    void search() {
        documentTools.searchDocument("report.pdf", "R3C1", null);
        assertToldTheTurnsTime();
    }

    @Test
    @DisplayName("extractDocumentImages")
    void images() {
        var images = new EffectiveDocumentsConfig.Images(EffectiveDocumentsConfig.ImageMode.EMBEDDED,
                EffectiveDocumentsConfig.PageRender.NEVER, 5, 1568, 48, 110);
        new DocumentImageTools(memory, store, structure, documentTools, SplitConfig.defaults(), images, null, TurnCounter.local(), 3)
                .extractDocumentImages("report.pdf", "p1");
        assertToldTheTurnsTime();
    }

    @Test
    @DisplayName("exportTable")
    void table() {
        var tables = new EffectiveDocumentsConfig.Tables(EffectiveDocumentsConfig.TableImage.NEVER, EffectiveDocumentsConfig.TableFormat.CSV,
                60);
        new DocumentTableTools(memory, structure, documentTools, SplitConfig.defaults(), tables, TurnCounter.local(), 3)
                .exportTable("report.pdf", "t1.1", null);
        assertToldTheTurnsTime();
    }

    @Test
    @DisplayName("a part whose read ran out of the turn's time does not start another read to count the pages")
    void noRecoveryAfterTheTurnsTime() throws Exception {
        memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() - 1_000);
        doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "reading it took too long")).when(structure).resolve(any(),
                any(), any(), any(), any(), any(), any(ReadTime.class));
        var extractor = spy(new AttachmentTextExtractor(50_000));
        var tools = new DocumentTools(memory, store, structure, extractor, SplitConfig.defaults(), TurnCounter.local(), 10);

        String result = tools.readDocumentUnit("report.pdf", "p1");

        verify(extractor, never()).extractPdfInfo(any());
        assertTrue(result.contains("reading it took too long"), result);
    }

    @Test
    @DisplayName("a unit's text is not read from the file once the turn's time is used, and else the read ends with the turn")
    void unitTextEndsWithTheTurn() throws Exception {
        var extractor = spy(new AttachmentTextExtractor(50_000));
        var tools = new DocumentTools(memory, store, structure, extractor, SplitConfig.defaults(), TurnCounter.local(), 10);
        String read = tools.readDocumentUnit("report.pdf", "p1");
        assertFalse(read.startsWith("Could not"), read);
        verify(extractor).extractPdfTextInReadingOrder(any(), anyInt(), anyInt(), anyInt(), any(Instant.class));

        memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() - 1_000);
        String late = tools.readDocumentUnit("report.pdf", "p1");
        assertTrue(late.contains("there is no time left to read it"), late);
    }

    @Test
    @DisplayName("with time left the pages are counted by a read that ends with the turn")
    void recoveryEndsWithTheTurn() throws Exception {
        doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "it has no structure to read")).doCallRealMethod()
                .when(structure).resolve(any(), any(), any(), any(), any(), any(), any(ReadTime.class));
        var extractor = spy(new AttachmentTextExtractor(50_000));
        var tools = new DocumentTools(memory, store, structure, extractor, SplitConfig.defaults(), TurnCounter.local(), 10);

        String result = tools.readDocumentUnit("report.pdf", "p1");

        verify(extractor).extractPdfInfo(any(), any(Instant.class));
        assertFalse(result.startsWith("Could not"), result);
    }
}
