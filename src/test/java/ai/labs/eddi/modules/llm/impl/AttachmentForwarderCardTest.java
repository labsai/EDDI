/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AttachmentForwarder} and documents too large to send (WP-4.4a): such a
 * document reaches the model as a card, and the file is never loaded or opened
 * for it; an agent that configured nothing keeps today's path for an ordinary
 * PDF.
 */
class AttachmentForwarderCardTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final String USER = "user-1";
    private static final long MB = 1024L * 1024;
    /** The built-in eddi.attachments.max-size-bytes. */
    private static final long GUARD = DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
    /** Reads PDFs natively. */
    private static final String DOC_PROVIDER = "anthropic";
    private static final String DOC_MODEL = "claude-sonnet-4";

    @TempDir
    Path workDir;

    private IAttachmentStore store;
    private DocumentJobService jobs;
    private ConversationMemory memory;
    private ConversationEventSink sink;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IAttachmentStore.class);
        jobs = mock(DocumentJobService.class);
        memory = new ConversationMemory(CONV, AGENT, 1, USER);
        sink = mock(ConversationEventSink.class);
        memory.setEventSink(sink);
        when(store.rootOf(REF, CONV)).thenReturn(REF);
        when(store.ownerOf(REF, CONV)).thenReturn(new OwnerRef(OwnerScope.CONVERSATION, CONV, USER));
        when(store.findDerived(anyString(), any(), anyString(), anyString())).thenReturn(Optional.empty());
        when(store.listDerived(anyString(), any(), anyString())).thenReturn(List.of());
        when(jobs.statusOfRootWithout(eq(REF), any())).thenReturn(List.of());
    }

    private AttachmentForwarder forwarder() {
        var forwarder = new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), new AttachmentTextExtractor(50_000),
                mock(OutboundHttp.class), null, workDir, new SimpleMeterRegistry(), 10 * MB, 20 * MB);
        // A real structure service over the mocked store: a card that reached for
        // the file through it would show up as a load below.
        return forwarder.withDocuments(new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none()),
                DocumentSettings.none()).withProcessing(new DocumentProcessing(() -> jobs, () -> store, () -> 50));
    }

    private static EffectiveDocumentsConfig documents(String structure, Boolean processOnUpload, String onReady) {
        DocumentsConfig config = new DocumentsConfig();
        config.setStructure(structure);
        DocumentsConfig.Large large = new DocumentsConfig.Large();
        large.setProcessOnUpload(processOnUpload);
        large.setOnReady(onReady);
        config.setLarge(large);
        return EffectiveDocumentsConfig.resolve(config, DocumentSettings.none());
    }

    private void forward(List<ChatMessage> messages, EffectiveDocumentsConfig documents, boolean record) {
        forwarder().forward(messages, memory, DOC_PROVIDER, DOC_MODEL, ModelCapabilityService.Support.AUTO,
                ModelCapabilityService.Support.AUTO, ModelCapabilityService.Support.AUTO, record, documents);
    }

    private void assertFileNeverRead() throws Exception {
        verify(store, never()).load(eq(REF), any());
        verify(store, never()).open(eq(REF), any());
        verify(store, never()).openRange(eq(REF), any(), anyLong(), anyLong());
        verify(store, never()).materialize(eq(REF), any(), any());
    }

    @Nested
    class AboveTheMemoryGuard {

        @Test
        void anAgentWithoutDocumentToolsGetsTheFixedNoteAndTheFileIsNeverRead() throws Exception {
            attach(pdf(GUARD + 1));
            List<ChatMessage> messages = question();

            forward(messages, null, true);

            String card = assertInstanceOf(TextContent.class, contents(messages).get(1)).text();
            assertTrue(card.contains("too large to be read in this conversation"), card);
            assertFalse(card.contains("describeDocument"), card);
            assertFalse(card.contains("readDocumentUnit"), card);
            assertFalse(card.contains("readAttachment"), card);
            assertFileNeverRead();
            verify(store, never()).pageCount(any(), any());
            verify(jobs, never()).request(any());
        }

        @Test
        void anAgentWithDocumentToolsGetsTheCardNamingThem() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(1200);
            attach(pdf(300 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", null, null), true);

            String card = assertInstanceOf(TextContent.class, contents(messages).get(1)).text();
            assertTrue(card.contains("1200 pages"), card);
            assertTrue(card.contains("describeDocument(\"report.pdf\")"), card);
            assertTrue(card.contains("not started"), card);
            assertFileNeverRead();
        }
    }

    @Nested
    class OptedInAndOverTheThreshold {

        @Test
        void aDocumentOverThePageThresholdIsACardEvenThoughItFits() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(81);
            attach(pdf(3 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", null, null), true);

            assertEquals(2, contents(messages).size());
            assertTrue(assertInstanceOf(TextContent.class, contents(messages).get(1)).text().startsWith("[Document card: report.pdf"));
            assertFileNeverRead();
        }

        @Test
        void autoExpandDoesNotExpandADocumentOverTheThreshold() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(500);
            attach(pdf(3 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("AUTO_EXPAND", null, null), true);

            assertTrue(assertInstanceOf(TextContent.class, contents(messages).get(1)).text().startsWith("[Document card:"));
            assertFileNeverRead();
        }

        @Test
        void withoutAPageCountTheSizeAloneDecides() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(null);
            attach(pdf(11 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", null, null), true);

            assertTrue(assertInstanceOf(TextContent.class, contents(messages).get(1)).text().startsWith("[Document card:"));
            assertFileNeverRead();
        }

        @Test
        void processOnUploadRequestsTheJobAndRecordsItsState() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(200);
            when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.QUEUED, 0), null, null));
            attach(pdf(3 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", true, null), true);

            verify(jobs).request(any());
            assertTrue(assertInstanceOf(TextContent.class, contents(messages).get(1)).text().contains("Processing: queued"));
            Map<?, ?> row = (Map<?, ?>) processingRows().get(0);
            assertEquals(REF, row.get("storageRef"));
            assertEquals("queued", row.get("state"));
            verify(sink).onAttachmentProgress("report.pdf", "queued", 0, 200);
            assertFileNeverRead();
        }

        @Test
        void withoutProcessOnUploadNothingIsRequested() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(200);
            attach(pdf(3 * MB));

            forward(question(), documents("ON_DEMAND", null, null), true);

            verify(jobs, never()).request(any());
        }

        @Test
        void aCascadePassBuildsTheCardButRecordsNothing() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(200);
            attach(pdf(3 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", true, null), false);

            assertTrue(assertInstanceOf(TextContent.class, contents(messages).get(1)).text().startsWith("[Document card:"));
            verify(jobs, never()).request(any());
            verify(sink, never()).onAttachmentProgress(any(), any(), anyInt(), anyInt());
            assertNull(memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_PROCESSING.key()));
        }
    }

    @Nested
    class TodaysPath {

        /** The regression the card rule must not cause (review B4). */
        @Test
        void anAgentThatConfiguredNothingSendsAn81Page3MbPdfNatively() throws Exception {
            byte[] bytes = PdfFixtures.plain(81);
            when(store.load(REF, CONV)).thenReturn(bytes);
            attach(pdf(3 * MB));
            List<ChatMessage> messages = question();

            forward(messages, null, true);

            List<Content> contents = contents(messages);
            assertEquals(2, contents.size(), contents.toString());
            assertInstanceOf(PdfFileContent.class, contents.get(1));
            verify(store, never()).pageCount(any(), any());
            verify(jobs, never()).statusOfRootWithout(any(), any());
        }

        @Test
        void anOptedInAgentSendsADocumentUnderTheThresholdAsBefore() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(8);
            when(store.load(REF, CONV)).thenReturn(PdfFixtures.plain(8));
            attach(pdf(MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", null, null), true);

            assertInstanceOf(PdfFileContent.class, contents(messages).get(1));
        }
    }

    @Nested
    class OnReady {

        private void earlierTurnWasRunning() {
            Map<String, Object> row = DocumentProcessing.row(REF, "report.pdf",
                    new DocumentProcessing.Status(DocumentProcessing.Phase.RUNNING, 50, 200, List.of(), "running"));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS_PROCESSING.key(), List.of(row)));
            memory.startNextStep();
        }

        @Test
        void theNextTurnCarriesOneLineOnceTheJobIsReady() {
            earlierTurnWasRunning();
            when(jobs.statusOfRootWithout(eq(REF), any())).thenReturn(List.of(job(State.READY, 200)));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", null, null), true);

            List<String> lines = contents(messages).stream().filter(TextContent.class::isInstance).map(c -> ((TextContent) c).text())
                    .filter(t -> t.contains("has been read in the background")).toList();
            assertEquals(1, lines.size(), contents(messages).toString());
            assertEquals("ready", ((Map<?, ?>) processingRows().get(0)).get("state"));

            // The turn after: the newest row says ready, so nothing is asked or said.
            memory.startNextStep();
            List<ChatMessage> next = question();
            forward(next, documents("ON_DEMAND", null, null), true);
            assertEquals(1, contents(next).size(), contents(next).toString());
            verify(jobs, times(1)).statusOfRootWithout(eq(REF), any());
        }

        @Test
        void onReadyNoneRecordsTheStateButSaysNothing() {
            earlierTurnWasRunning();
            when(jobs.statusOfRootWithout(eq(REF), any())).thenReturn(List.of(job(State.READY, 200)));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", null, "NONE"), true);

            assertEquals(1, contents(messages).size(), contents(messages).toString());
            assertEquals("ready", ((Map<?, ?>) processingRows().get(0)).get("state"));
        }

        @Test
        void aConversationWithoutPendingRowsNeverAsksTheJobStore() {
            forward(question(), documents("ON_DEMAND", null, null), true);

            verify(jobs, never()).statusOfRootWithout(any(), any());
        }
    }

    @Nested
    class Withheld {

        @Test
        void aFileAGuardrailWithheldGetsNoCardNoOutlineAndNoJob() throws Exception {
            when(store.pageCount(REF, CONV)).thenReturn(1200);
            attach(pdf(300 * MB));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
            memory.startNextStep();
            attach(pdf(300 * MB));
            List<ChatMessage> messages = question();

            forward(messages, documents("ON_DEMAND", true, null), true);

            assertEquals(1, contents(messages).size(), "only the question");
            verify(jobs, never()).request(any());
            verify(sink, never()).onAttachmentProgress(any(), any(), anyInt(), anyInt());
            IData<List<?>> errors = memory.getCurrentStep().getLatestData(MemoryKeys.ATTACHMENT_ERRORS.key());
            assertTrue(errors != null && errors.getResult().stream().anyMatch(e -> String.valueOf(e).contains("withheld")),
                    String.valueOf(errors));
            assertFileNeverRead();
        }
    }

    // --- helpers ---

    private static DocumentJob job(State state, int pagesDone) {
        Instant now = Instant.parse("2026-12-07T10:00:00Z");
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, CONV, REF, DocumentProcessing.STAGES, "h", state,
                new ActingAs(USER, List.of(), null), USER, null, null, 0, 0, 0, new Progress(pagesDone / 50, List.of(), pagesDone, 200, 0.0),
                null, now, now);
    }

    private static Attachment pdf(long sizeBytes) {
        return new Attachment("application/pdf", "report.pdf", sizeBytes, REF);
    }

    private void attach(Attachment... attachments) {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(attachments)));
    }

    private List<?> processingRows() {
        IData<List<?>> data = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_PROCESSING.key());
        return data == null ? List.of() : data.getResult();
    }

    private static List<ChatMessage> question() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(UserMessage.from("Summarize this"));
        return messages;
    }

    private static List<Content> contents(List<ChatMessage> messages) {
        return ((UserMessage) messages.get(messages.size() - 1)).contents();
    }
}
