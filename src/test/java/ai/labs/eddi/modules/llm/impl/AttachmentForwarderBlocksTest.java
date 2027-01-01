/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import java.time.Instant;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.PagesTooLargeException;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService.Support;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.MongoGridFSException;
import com.mongodb.MongoTimeoutException;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AttachmentForwarder} with ordered blocks, end to end over the real
 * structure service, extractor and an in-memory store, against
 * {@link PdfFixtures#outlinedFigures()}: the literal content sequence for each
 * model kind, {@code AUTO_EXPAND}, and that a task without a documents block
 * keeps today's forms.
 */
class AttachmentForwarderBlocksTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final long MB = 1024L * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String WITH_IMAGES = "{\"structure\":\"ON_DEMAND\",\"images\":{\"mode\":\"EMBEDDED\"}}";

    private InMemoryAttachmentStore store;
    private DocumentStructureService structure;
    private ConversationMemory memory;
    private byte[] pdf;

    @BeforeEach
    void setUp() {
        pdf = PdfFixtures.outlinedFigures();
        store = new InMemoryAttachmentStore().put(REF, "report.pdf", "application/pdf", pdf, CONV);
        structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        memory = new ConversationMemory(CONV, AGENT, 1, "user-1");
    }

    private AttachmentForwarder forwarder(int maxChars, long perFile, long aggregate) {
        return new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), new AttachmentTextExtractor(maxChars),
                mock(OutboundHttp.class), new SimpleMeterRegistry(), perFile, aggregate).withDocuments(structure, DocumentSettings.none());
    }

    private AttachmentForwarder forwarder() {
        return forwarder(50_000, 10 * MB, 20 * MB);
    }

    private static EffectiveDocumentsConfig config(String json) {
        try {
            return EffectiveDocumentsConfig.resolve(JSON.readValue(json, DocumentsConfig.class), DocumentSettings.none());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Forwards with explicit capabilities: what the model reads and sees. */
    private List<Content> send(AttachmentForwarder forwarder, boolean documents, boolean vision, EffectiveDocumentsConfig config) {
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("question")));
        forwarder.forward(messages, memory, "anthropic", "claude-sonnet-4", vision ? Support.ON : Support.OFF,
                documents ? Support.ON : Support.OFF, Support.AUTO, true, config);
        List<Content> contents = ((UserMessage) messages.getLast()).contents();
        return contents.subList(1, contents.size());
    }

    private static Attachment pages(String pages) {
        Attachment att = new Attachment("application/pdf", "report.pdf", 0, REF);
        att.getMetadata().putAll(new AttachmentSelector(REF, pages, null, null).toMetadata());
        return att;
    }

    private static Attachment whole() {
        return new Attachment("application/pdf", "report.pdf", 0, REF);
    }

    private void attach(Attachment... attachments) {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(attachments)));
    }

    private static List<String> types(List<Content> contents) {
        return contents.stream()
                .map(c -> c instanceof TextContent ? "T" : c instanceof ImageContent ? "I" : c instanceof PdfFileContent ? "PDF" : "?")
                .toList();
    }

    /** A text content without the data fence's own two lines. */
    private static String unfenced(Content content) {
        return assertInstanceOf(TextContent.class, content).text().lines()
                .filter(line -> !line.startsWith("[retrieved context ") && !line.startsWith("[end of retrieved context "))
                .collect(Collectors.joining("\n"));
    }

    private List<String> stepList(String key) {
        IData<List<?>> data = memory.getCurrentStep().getLatestData(key);
        return data == null || data.getResult() == null ? List.of() : data.getResult().stream().map(String::valueOf).toList();
    }

    private static final PagesTooLargeException HEAVY = mock(PagesTooLargeException.class,
            invocation -> "getMessage".equals(invocation.getMethod().getName())
                    ? "this page needs more memory to read than is allowed (128 MB)"
                    : null);

    @Nested
    @DisplayName("a stored file the store does not hand out")
    class NotHandedOut {

        private static final String EXPAND = "{\"structure\":\"AUTO_EXPAND\",\"split\":{\"minUnitTokens\":0}}";
        private static final String LOST = "Stored attachment 'report.pdf' could not be loaded: the stored file is damaged: its bytes, or a part "
                + "of them, are missing or unreadable.";
        private static final String AWAY = "Stored attachment 'report.pdf' could not be loaded: the file cannot be read at the moment; try again "
                + "later.";
        private static final String MISSING = "Stored attachment 'report.pdf' could not be loaded: it does not exist or is not part of this "
                + "conversation.";

        @BeforeEach
        void setUp() {
            store = spy(store);
            structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        }

        private void saysOnEveryPath(Throwable failure, String expected) throws Exception {
            doThrow(failure).when(store).load(any(), any());
            for (Attachment sent : List.of(pages("3-4"), whole())) {
                attach(sent);
                assertEquals(expected, unfenced(send(forwarder(), true, true, null).getFirst()));
                assertEquals(expected, unfenced(send(forwarder(), true, true, config(EXPAND)).getFirst()));
                assertTrue(stepList(MemoryKeys.ATTACHMENT_ERRORS.key()).contains(expected), "recorded too");
            }
            attach(pages("3-4"));
            assertEquals(expected, unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst()));
        }

        @Test
        @DisplayName("lost bytes are named, as the driver or as the store reports them")
        void lost() throws Exception {
            saysOnEveryPath(new MongoGridFSException("Could not find file chunk for 65a1"), LOST);
            saysOnEveryPath(new IAttachmentStore.AttachmentDamagedException("Attachment 65a1 has no bytes"), LOST);
        }

        @Test
        @DisplayName("a store that is away is not a missing file")
        void away() throws Exception {
            saysOnEveryPath(new MongoTimeoutException("db:27017"), AWAY);
            saysOnEveryPath(new IAttachmentStore.AttachmentStoreException("Failed", new SQLException("db:5432")), AWAY);
        }

        @Test
        @DisplayName("not found and another conversation's file are not told apart")
        void refused() throws Exception {
            saysOnEveryPath(new IAttachmentStore.AttachmentNotFoundException("Attachment not found: 65a1"), MISSING);
            saysOnEveryPath(new IAttachmentStore.AttachmentAccessDeniedException("requested from 'c-2'"), MISSING);
        }

        @Test
        @DisplayName("a part of a file too large to load: the size, or why the background job failed")
        void tooLarge() throws Exception {
            doThrow(new IAttachmentStore.AttachmentTooLargeForMemoryException(28, 20)).when(store).load(any(), any());
            attach(pages("3-4"));
            assertEquals("Stored attachment 'report.pdf' could not be loaded: it is too large to be loaded whole: 28 bytes, limit 20.",
                    unfenced(send(forwarder(), true, true, null).getFirst()));
            var processing = mock(DocumentProcessing.class);
            when(processing.ended(REF)).thenReturn("failed: its bytes are missing");
            assertEquals("Stored attachment 'report.pdf' could not be loaded: reading it in the background failed: its bytes are missing.",
                    unfenced(send(forwarder().withProcessing(processing), true, true, null).getFirst()));
        }

        @Test
        @DisplayName("the stored text of a file too large to load cannot be read: that is the reason, not the size")
        void storedTextLost() throws Exception {
            structure = spy(structure);
            doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "lost", new MongoGridFSException("chunk"))).when(structure)
                    .blocks(any(), any(), any(), any(), any(), any(), any(), any());
            doThrow(new IAttachmentStore.AttachmentTooLargeForMemoryException(28, 20)).when(store).load(any(), any());
            attach(pages("3-4"));
            assertEquals(LOST, unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst()));
        }

        @Test
        @DisplayName("a figure whose bytes are lost costs only itself")
        void lostFigure() throws Exception {
            attach(pages("3-4"));
            send(forwarder(), false, true, config(WITH_IMAGES));
            doAnswer(call -> {
                if (!REF.equals(call.getArgument(0)) && "image/png".equals(store.getMetadata(call.getArgument(0), CONV).mimeType())) {
                    throw new MongoGridFSException("chunk");
                }
                return call.callRealMethod();
            }).when(store).load(any(), any());
            List<Content> sent = send(forwarder(), false, true, config(WITH_IMAGES));
            assertEquals(List.of("T"), types(sent));
            assertTrue(unfenced(sent.getFirst()).contains("Text on page 4"), unfenced(sent.getFirst()));
            assertTrue(unfenced(sent.getFirst()).contains("could not be loaded"), unfenced(sent.getFirst()));
        }
    }

    @Nested
    @DisplayName("a part, as blocks")
    class Part {

        @Test
        @DisplayName("vision, no document support: text, figure, text, figure, text")
        void visionWithoutDocuments() {
            attach(pages("3-4"));

            List<Content> sent = send(forwarder(), false, true, config(WITH_IMAGES));

            assertEquals(List.of("T", "I", "T", "I", "T"), types(sent));
            assertEquals("[Attachment report.pdf (application/pdf) — pages 3–4 as text and figures in reading order; the model has no "
                    + "native document support]\nText on page 3\n[Figure p.3: Figure 2.1: Revenue by region]", unfenced(sent.get(0)));
            assertEquals("Figure 2.1: Revenue by region\nAfter figure 2.1\nText on page 4\n[Figure p.4: Figure 2.2: Costs (draft)]",
                    unfenced(sent.get(2)));
            assertEquals("Figure 2.2: Costs [draft]\nAfter figure 2.2", unfenced(sent.get(4)));
            assertEquals(2, store.derivedRefs(REF, Derivation.Kind.IMAGE).size(), "each figure stored once; the logo is left out");
            assertTrue(stepList(MemoryKeys.ATTACHMENT_EXTRACTS.key()).getFirst().contains("After figure 2.1"),
                    "the text is kept for later turns");
        }

        @Test
        @DisplayName("pageRender without vision renders nothing; with vision each page is rendered, stored and sent")
        void renderingNeedsVision() {
            attach(pages("3-4"));
            String rendering = "{\"structure\":\"ON_DEMAND\",\"images\":{\"pageRender\":\"ALWAYS\",\"renderDpi\":36}}";

            List<Content> blind = send(forwarder(), false, false, config(rendering));

            assertEquals(List.of("T"), types(blind));
            assertTrue(store.derivedRefs(REF, Derivation.Kind.IMAGE).isEmpty(), "a model without vision gets no renderings, none are made");

            List<Content> seeing = send(forwarder(), false, true, config(rendering));

            assertEquals(2, types(seeing).stream().filter("I"::equals).count(), types(seeing).toString());
            assertEquals(2, store.derivedRefs(REF, Derivation.Kind.IMAGE).size());
        }

        @Test
        @DisplayName("no vision: one text, figures named by caption")
        void noVision() {
            attach(pages("3-4"));

            List<Content> sent = send(forwarder(), false, false, config(WITH_IMAGES));

            assertEquals(List.of("T"), types(sent));
            assertEquals("[Attachment report.pdf (application/pdf) — pages 3–4 as text and figures in reading order; the model has no "
                    + "native document support]\nText on page 3\n[Figure p.3: Figure 2.1: Revenue by region]\nFigure 2.1: Revenue by region\n"
                    + "After figure 2.1\nText on page 4\n[Figure p.4: Figure 2.2: Costs (draft)]\nFigure 2.2: Costs [draft]\nAfter figure 2.2",
                    unfenced(sent.get(0)));
        }

        @Test
        @DisplayName("a part that cannot be read with its figures and has no text: the true reason, not only that it has no text")
        void unreadablePart() throws Exception {
            structure = spy(structure);
            doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "This PDF expands to more than 128 MB while it is read."))
                    .when(structure).blocks(any(), any(), any(), any(), any(), any(), any(), any());
            attach(pages("6-6"));
            String sent = unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst());
            assertEquals("[Attachment: report.pdf — p.6 — not forwarded: those pages have no extractable text, and with their figures they "
                    + "could not be read: This PDF expands to more than 128 MB while it is read. No other part of the file was sent instead.]", sent);

            doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, HEAVY.getMessage(), HEAVY))
                    .when(structure).blocks(any(), any(), any(), any(), any(), any(), any(), any());
            attach(pages("6-6"));
            String tooLarge = "[Attachment: report.pdf — p.6 — not forwarded: this page needs more memory to read than is allowed (128 MB). "
                    + "No other part of the file was sent instead.]";
            assertEquals(tooLarge, unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst()));
            var refusing = spy(new AttachmentTextExtractor(50_000));
            doThrow(new AttachmentTextExtractor.AttachmentExtractionException("save a copy without embedded attachments")).when(refusing)
                    .extractPdfText(any(), anyInt(), anyInt(), anyInt());
            var forwarder = new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), refusing, mock(OutboundHttp.class),
                    new SimpleMeterRegistry(), 10 * MB, 20 * MB).withDocuments(structure, DocumentSettings.none());
            assertEquals(tooLarge, unfenced(send(forwarder, false, true, config(WITH_IMAGES)).getFirst()));

            attach(pages("5-5"));
            assertTrue(unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst()).contains("Text on page 5"), "its text is sent");
        }

        @Test
        @DisplayName("a part whose read ran out of the turn's time is not read a second time for its text")
        void noTextReadAfterTheTurnsTime() {
            structure = spy(structure);
            doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "reading it took too long")).when(structure).blocks(any(),
                    any(), any(), any(), any(), any(), any(), any());
            attach(pages("5-5"));
            memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() - 1_000);

            assertEquals("[Attachment: report.pdf — p.5 — not forwarded: reading it took too long. No other part of the file was sent instead.]",
                    unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst()));
        }

        @Test
        @DisplayName("with time left the second read for a part's text ends with the turn")
        void theTextReadEndsWithTheTurn() throws Exception {
            structure = spy(structure);
            doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "reading it took too long")).when(structure).blocks(any(),
                    any(), any(), any(), any(), any(), any(), any());
            attach(pages("5-5"));
            long end = System.currentTimeMillis() + 300_000;
            memory.setTurnAbandonedAtEpochMs(end);
            var extractor = spy(new AttachmentTextExtractor(50_000));
            var forwarder = new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), extractor, mock(OutboundHttp.class),
                    new SimpleMeterRegistry(), 10 * MB, 20 * MB).withDocuments(structure, DocumentSettings.none());

            assertTrue(unfenced(send(forwarder, false, true, config(WITH_IMAGES)).getFirst()).contains("Text on page 5"));

            var until = ArgumentCaptor.forClass(Instant.class);
            verify(extractor).extractPdfText(any(), eq(5), eq(5), anyInt(), until.capture());
            assertTrue(Math.abs(until.getValue().toEpochMilli() - end) < 5_000, until.getValue().toString());
        }

        @Test
        @DisplayName("an unforeseen failure is not quoted to the model")
        void unforeseenFailure() {
            structure = spy(structure);
            doThrow(new IllegalStateException("secret-host")).when(structure).blocks(any(), any(), any(), any(), any(), any(), any(), any());
            attach(pages("6-6"));
            String sent = unfenced(send(forwarder(), false, true, config(WITH_IMAGES)).getFirst());
            assertTrue(sent.contains("those pages have no extractable text. No other part"), sent);
            assertFalse(sent.contains("secret-host"), sent);
        }

        @Test
        @DisplayName("no vision, a scanned page: named as one, not as a figure")
        void scannedPage() {
            attach(pages("5-6"));

            List<Content> sent = send(forwarder(), false, false, config(WITH_IMAGES));

            assertEquals("[Attachment report.pdf (application/pdf) — pages 5–6 as text and figures in reading order; the model has no "
                    + "native document support]\nText on page 5\n[Page 6 is a scanned image with no text layer]", unfenced(sent.get(0)));
        }

        @Test
        @DisplayName("unitForm BLOCKS on a document-capable model: blocks, not a slice")
        void unitFormBlocks() {
            Attachment unit = pages("3-4");
            unit.getMetadata().put(AttachmentSelector.META_UNIT, "u2");
            attach(unit);

            List<Content> sent = send(forwarder(), true, true,
                    config("{\"structure\":\"ON_DEMAND\",\"unitForm\":\"BLOCKS\",\"images\":{\"mode\":\"EMBEDDED\"}}"));

            assertEquals(List.of("T", "I", "T", "I", "T"), types(sent));
            assertTrue(unfenced(sent.get(0)).startsWith("[Attachment report.pdf — u2 (application/pdf) — pages 3–4 as text and figures in "
                    + "reading order; this agent asks for parts as text and figures]\nText on page 3"), unfenced(sent.get(0)));
            assertTrue(store.derivedRefs(REF, Derivation.Kind.PDF_SLICE).isEmpty(), "no slice is built");
        }

        @Test
        @DisplayName("a document-capable model without unitForm BLOCKS still gets the slice")
        void sliceStaysFirst() {
            attach(pages("3-4"));

            List<Content> sent = send(forwarder(), true, true, config(WITH_IMAGES));

            assertEquals(List.of("T", "PDF"), types(sent));
        }

        @Test
        @DisplayName("a document-capable model whose slice is too large gets blocks when the task takes images")
        void sliceTooLargeBecomesBlocks() {
            attach(pages("3-4"));

            List<Content> sent = send(forwarder(50_000, 2_000, 20 * MB), true, true, config(WITH_IMAGES));

            String first = unfenced(sent.get(0));
            assertTrue(first.startsWith("[Attachment report.pdf (application/pdf) — pages 3–4 as text and figures in reading order; the PDF "
                    + "of those pages is larger than the 2000 bytes one file may take in this request]"), first);
            assertTrue(stepList(MemoryKeys.ATTACHMENT_ERRORS.key()).stream().anyMatch(e -> e.contains("was sent as text and figures")));
        }

        @Test
        @DisplayName("without a documents block a text model gets the range's text, as before")
        void noBlockKeepsRangeText() {
            attach(pages("3-4"));

            List<Content> sent = send(forwarder(), false, true, null);

            assertEquals(List.of("T"), types(sent));
            assertTrue(unfenced(sent.get(0)).startsWith("[Attachment report.pdf — p.3–4 (application/pdf) — text of pages 3–4 only"),
                    unfenced(sent.get(0)));
            assertTrue(store.derivedRefs(REF, Derivation.Kind.IMAGE).isEmpty());
        }

        @Test
        @DisplayName("every read of one pass is given the same end of the turn's time, half of it for renderings, not a new share each")
        void oneTimeForAllReads() {
            memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() + 100_000);
            structure = spy(structure);
            attach(pages("1-1"), pages("2-2"), pages("3-3"));
            send(forwarder(), false, true, config(WITH_IMAGES));

            var time = ArgumentCaptor.forClass(ReadTime.class);
            verify(structure, times(3)).blocks(any(), any(), any(), any(), any(), any(), any(), time.capture());
            assertEquals(1, Set.copyOf(time.getAllValues()).size(), time.getAllValues().toString());
            long half = time.getValue().forRenders().toMillis();
            assertTrue(half > 30_000 && half <= 50_000, half + " ms");
        }

        @Test
        @DisplayName("the per-request aggregate is shared: a second part gets what the first left")
        void aggregateAcrossParts() {
            attach(pages("3-3"), pages("4-4"));
            // A first pass stores the figures; the second has room for one, not two.
            send(forwarder(), false, true, config(WITH_IMAGES));
            long figure = store.derivedRefs(REF, Derivation.Kind.IMAGE).stream().mapToLong(ref -> load(ref).length).max().orElseThrow();
            memory.startNextStep();
            attach(pages("3-3"), pages("4-4"));

            List<Content> sent = send(forwarder(50_000, 10 * MB, figure + figure / 2), false, true, config(WITH_IMAGES));

            assertEquals(1, types(sent).stream().filter("I"::equals).count(), types(sent).toString());
            assertTrue(sent.stream().filter(TextContent.class::isInstance).map(c -> ((TextContent) c).text())
                    .anyMatch(t -> t.contains("not shown: the attachment budget of this request was used up")));
        }

        @Test
        @DisplayName("a part of a file withheld earlier is neither read nor assembled")
        void withheld() {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(whole())));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
            memory.startNextStep();
            attach(pages("3-4"));

            List<Content> sent = send(forwarder(), false, true, config(WITH_IMAGES));

            assertTrue(sent.isEmpty(), types(sent).toString());
            assertTrue(store.derivedRefs(REF, Derivation.Kind.IMAGE).isEmpty(), "nothing was extracted");
        }
    }

    @Nested
    @DisplayName("AUTO_EXPAND")
    class Expand {

        /**
         * Units are never merged: the fixture's chapters are far below the default
         * minimum.
         */
        private static final String EXPAND = "{\"structure\":\"AUTO_EXPAND\",\"split\":{\"minUnitTokens\":0}}";

        @Test
        @DisplayName("a whole file that fits: every unit, in order, under its own header")
        void wholeDocument() {
            attach(whole());

            List<Content> sent = send(forwarder(), false, false, config(EXPAND));

            assertEquals(List.of("T"), types(sent));
            String text = unfenced(sent.get(0));
            assertTrue(text.startsWith("[Attachment report.pdf — u1 (application/pdf) — pages 1–2 as text and figures in reading order; "
                    + "the model has no native document support]\nText on page 1\nText on page 2\n"
                    + "[Attachment report.pdf — u2 (application/pdf) — pages 3–4"), text);
            assertTrue(text.contains("[Attachment report.pdf — u3 (application/pdf) — pages 5–6"), text);
            assertFalse(text.contains("Not included"), text);
            assertTrue(stepList(MemoryKeys.ATTACHMENT_ERRORS.key()).contains(
                    "Attachment 'report.pdf' was sent as all of its units as text and figures: the model has no native document support."));
        }

        @Test
        @DisplayName("too long for one message: the first units, then a note naming the rest and readDocumentUnit")
        void overflowNote() {
            attach(whole());

            List<Content> sent = send(forwarder(200, 10 * MB, 20 * MB), false, false, config(EXPAND));

            assertEquals(List.of("T"), types(sent));
            String text = unfenced(sent.get(0));
            assertTrue(text.startsWith("[Attachment report.pdf — u1 (application/pdf) — pages 1–2"), text);
            assertTrue(text.endsWith("[Only the first part of report.pdf is included above: it is too long for one message. Not included: "
                    + "u2 (p.3–4), u3 (p.5–6). Read one with readDocumentUnit(\"report.pdf\", \"u2\").]"), text);
        }

        @Test
        @DisplayName("a document-capable model gets a file that fits as the PDF, as before")
        void fitsNatively() {
            attach(whole());

            List<Content> sent = send(forwarder(), true, true, config(EXPAND));

            assertEquals(List.of("PDF"), types(sent));
        }

        @Test
        @DisplayName("a document-capable model, a file over the per-file limit: expanded rather than refused")
        void tooLargeForNative() {
            attach(whole());

            List<Content> sent = send(forwarder(50_000, pdf.length - 1, 20 * MB), true, true,
                    config("{\"structure\":\"AUTO_EXPAND\",\"split\":{\"minUnitTokens\":0},\"images\":{\"mode\":\"EMBEDDED\"}}"));

            assertTrue(types(sent).contains("I"), types(sent).toString());
            assertTrue(unfenced(sent.get(0)).startsWith("[Attachment report.pdf — u1 (application/pdf) — pages 1–2 as text and figures in "
                    + "reading order; the file is larger than the " + (pdf.length - 1) + " bytes one file may take in this request]"));
        }

        @Test
        @DisplayName("a file withheld earlier is not expanded")
        void withheldWholeFile() {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(whole())));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "llm", Boolean.TRUE));
            memory.startNextStep();
            attach(whole());

            List<Content> sent = send(forwarder(), false, true, config(EXPAND));

            assertTrue(sent.isEmpty(), types(sent).toString());
            assertTrue(stepList(MemoryKeys.ATTACHMENT_ERRORS.key()).stream().anyMatch(e -> e.contains("withheld")));
        }

        @Test
        @DisplayName("a whole file whose read ran out of the turn's time is not read again for its text; with time left it is, until the turn ends")
        void flatTextAfterAFailedRead() throws Exception {
            structure = spy(structure);
            doThrow(new SelectorException(SelectorException.Reason.UNREADABLE, "reading it took too long")).when(structure).blocks(any(),
                    any(), any(), any(), any(), any(), any(), any());
            attach(whole());
            var extractor = spy(new AttachmentTextExtractor(50_000));
            var forwarder = new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), extractor, mock(OutboundHttp.class),
                    new SimpleMeterRegistry(), 10 * MB, 20 * MB).withDocuments(structure, DocumentSettings.none());

            memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() - 1_000);
            String sent = unfenced(send(forwarder, false, false, config(EXPAND)).getFirst());
            assertTrue(sent.contains("not forwarded: this turn has no time left to read it."), sent);

            long end = System.currentTimeMillis() + 300_000;
            memory.setTurnAbandonedAtEpochMs(end);
            assertTrue(unfenced(send(forwarder, false, false, config(EXPAND)).getFirst()).contains("Text on page 5"));
            var until = ArgumentCaptor.forClass(Instant.class);
            verify(extractor).extractPdfText(any(), anyInt(), until.capture());
            assertTrue(Math.abs(until.getValue().toEpochMilli() - end) < 5_000, until.getValue().toString());
        }

        @Test
        @DisplayName("without AUTO_EXPAND a whole file for a text model is its flat text, as before")
        void flatTextStays() {
            attach(whole());

            List<Content> sent = send(forwarder(), false, false, config("{\"structure\":\"ON_DEMAND\"}"));

            assertTrue(((TextContent) sent.get(0)).text().startsWith("[Attachment report.pdf (application/pdf) — PDF text-extracted"));
        }
    }

    @Nested
    @DisplayName("an image a tool recorded on an earlier turn")
    class Reinline {

        @Test
        @DisplayName("is re-inlined for a vision model on a later turn without files, from the stored map form")
        void reinlined() throws Exception {
            attach(pages("3-3"));
            send(forwarder(), false, true, config(WITH_IMAGES));
            String imageRef = store.derivedRefs(REF, Derivation.Kind.IMAGE).getFirst();
            // What extractDocumentImages records, as the conversation store gives it back.
            Map<String, Object> recorded = new LinkedHashMap<>();
            recorded.put("mimeType", store.getMetadata(imageRef, CONV).mimeType());
            recorded.put("fileName", "report.pdf — image p.3 i-3-2");
            recorded.put("sizeBytes", store.getMetadata(imageRef, CONV).sizeBytes());
            recorded.put("storageRef", imageRef);
            recorded.put("metadata", Map.of(AttachmentSelector.META_DERIVED, "true", AttachmentSelector.META_ROOT, REF));
            memory.startNextStep();
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(recorded)));
            memory.startNextStep();

            List<Content> sent = send(forwarder(), false, true, config(WITH_IMAGES));

            assertTrue(sent.stream().anyMatch(ImageContent.class::isInstance), types(sent).toString());
        }

        @Test
        @DisplayName("a model without vision is not pointed at recorded figures by the earlier-files note")
        void notNotedWithoutVision() throws Exception {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(whole())));
            memory.startNextStep();
            Attachment figure = new Attachment("image/png", "report.pdf — image p.3 i-3-2", 100, REF + "x");
            figure.getMetadata().put(AttachmentSelector.META_DERIVED, "true");
            figure.getMetadata().put(AttachmentSelector.META_ROOT, REF);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(figure)));
            memory.startNextStep();

            List<Content> sent = send(forwarder(), false, false, config(WITH_IMAGES));

            String note = ((TextContent) sent.getFirst()).text();
            assertTrue(note.contains("report.pdf (application/pdf)"), note);
            assertFalse(note.contains("image p.3"), note);
        }
    }

    private byte[] load(String ref) {
        try {
            return store.load(ref, CONV);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
