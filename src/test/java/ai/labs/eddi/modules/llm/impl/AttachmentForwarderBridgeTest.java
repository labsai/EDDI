/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.documents.ReadTime;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendLimits;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.InMemoryDocumentSpendStore;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.pricing.SystemSpendMeter;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.Attached;
import ai.labs.eddi.modules.ingestion.extract.EmbeddedFileFixtures.File;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService.Support;
import ai.labs.eddi.modules.llm.impl.DocumentModalityBridge.ModelAnswer;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * {@link AttachmentForwarder} with {@code documents.bridge}, end to end over
 * the real structure service, extractor and an in-memory store: a model that
 * hears no audio reads the transcript of a part's embedded audio file, and a
 * task without a bridge calls no bridge model.
 */
@DisplayName("AttachmentForwarder — the modality bridge")
class AttachmentForwarderBridgeTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String AGENT = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final String USER = "5f9a1c2b3d4e5f6a7b8c9d0e";
    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final long MB = 1024L * 1024;
    private static final long TODAY = LocalDate.of(2026, 12, 17).toEpochDay();

    private InMemoryAttachmentStore store;
    private InMemoryDocumentSpendStore spend;
    private DocumentSpendGate gate;
    private ConversationMemory memory;
    private final AtomicInteger transcribeCalls = new AtomicInteger();
    private final AtomicInteger describeCalls = new AtomicInteger();
    private EffectiveDocumentsConfig.Images requestedImages;
    private Duration requestedRenderTime;

    @BeforeEach
    void setUp() {
        byte[] song = EmbeddedFileFixtures.mp3(5);
        byte[] pdf = EmbeddedFileFixtures.pdf(2, List.of(new Attached(2, 300, File.of("song.mp3", song))), List.of());
        store = new InMemoryAttachmentStore().put(REF, "talk.pdf", "application/pdf", pdf, CONV);
        memory = new ConversationMemory(CONV, AGENT, 1, USER);
        Attachment att = new Attachment("application/pdf", "talk.pdf", 0, REF);
        att.getMetadata().putAll(new AttachmentSelector(REF, "2-2", null, null).toMetadata());
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(att)));

        spend = new InMemoryDocumentSpendStore();
        TenantQuotaService quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("default");
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.RECORDED);
        when(quota.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        gate = new DocumentSpendGate(quota, spend, DocumentSpendLimits::defaults, Clock.fixed(Instant.parse("2026-12-17T08:00:00Z"), ZoneOffset.UTC));
        SystemSpendMeter.install(new SystemSpendMeter(quota, new SpendSinks(List.of()), gate));
    }

    @AfterEach
    void tearDown() {
        SystemSpendMeter.install(null);
    }

    private String send(String documents) throws Exception {
        var structure = spy(new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none()));
        doAnswer(invocation -> {
            requestedImages = invocation.getArgument(3);
            requestedRenderTime = invocation.<ReadTime>getArgument(7).forRenders();
            return invocation.callRealMethod();
        }).when(structure).blocks(any(), any(), any(), any(), any(), any(), any(), any());
        var forwarder = new AttachmentForwarder(store, new ModelCapabilityService(k -> Optional.empty()), new AttachmentTextExtractor(50_000),
                mock(OutboundHttp.class), new SimpleMeterRegistry(), 10 * MB, 20 * MB).withDocuments(structure, DocumentSettings.none());
        forwarder.modalityBridge = new DocumentModalityBridge(store, gate, DocumentSettings.none(), new SimpleMeterRegistry(),
                (model, image, mime, access) -> () -> {
                    describeCalls.incrementAndGet();
                    return new ModelAnswer("a figure", null);
                }, (model, audio, mime, access) -> () -> {
                    transcribeCalls.incrementAndGet();
                    assertEquals("audio/mpeg", mime);
                    return "Thank you all for coming.";
                });
        var config = EffectiveDocumentsConfig.resolve(new ObjectMapper().readValue(documents, DocumentsConfig.class), DocumentSettings.none());
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("question")));
        forwarder.forward(messages, memory, "gemini", "gemini-2.5-pro", Support.OFF, Support.OFF, Support.OFF, true, config);
        List<Content> contents = ((UserMessage) messages.getLast()).contents();
        StringBuilder all = new StringBuilder();
        for (Content c : contents.subList(1, contents.size())) {
            all.append(((TextContent) c).text()).append('\n');
        }
        return all.toString();
    }

    @Test
    @DisplayName("a model that hears no audio reads the transcript, charged to the file's owner and cached on the root")
    void transcriptForADeafModel() throws Exception {
        String all = send("""
                {"audio":{"extract":true},
                 "bridge":{"audio":{"type":"openai","parameters":{"modelName":"whisper-1","apiKey":"${vault:openai-api-key}"},
                                    "pricePerMinute":0.006}}}
                """);

        assertTrue(all.contains("[Audio 'song.mp3', 0:05 — transcript by a transcription model follows]\nThank you all for coming.\n"
                + "[end of the transcript of 'song.mp3']"), all);
        assertEquals(1, transcribeCalls.get());
        assertEquals(0.0005, spend.spent(SubjectKind.USER, USER, TODAY), 1e-9, "5 s at $0.006/min, the uploader's bucket");
        assertEquals(1, store.derivedRefs(REF, Derivation.Kind.DESCRIPTION).size());
    }

    @Test
    @DisplayName("bridge null: the placeholder of today, and no bridge model is called")
    void noBridgeNoCalls() throws Exception {
        String all = send("{\"audio\":{\"extract\":true}}");

        assertTrue(all.contains("[Audio 'song.mp3', 0:05, not transcribed]"), all);
        assertEquals(0, transcribeCalls.get());
        assertEquals(0, describeCalls.get());
        assertTrue(store.derivedRefs(REF, Derivation.Kind.DESCRIPTION).isEmpty());
    }

    @Test
    @DisplayName("a model without vision gets page renderings only when an image bridge is there to describe them")
    void imageBridgeKeepsPageRenderings() throws Exception {
        String images = "\"images\":{\"mode\":\"EMBEDDED\",\"pageRender\":\"ALWAYS\"}";

        send("{" + images + "}");
        assertEquals(EffectiveDocumentsConfig.PageRender.NEVER, requestedImages.pageRender());

        send("{" + images + ",\"bridge\":{\"images\":{\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o-mini\"}}}}");
        assertEquals(EffectiveDocumentsConfig.PageRender.ALWAYS, requestedImages.pageRender());
    }

    @Test
    @DisplayName("a turn with almost no time left still sends the document: the audio's place says why, and rendering gets the turn's share")
    void aTurnWithoutTimeStillSendsTheText() throws Exception {
        String documents = """
                {"images":{"mode":"EMBEDDED","pageRender":"ALWAYS"},"audio":{"extract":true},
                 "bridge":{"audio":{"type":"openai","parameters":{"modelName":"whisper-1"},"pricePerMinute":0.006}}}
                """;
        memory.setTurnAbandonedAtEpochMs(System.currentTimeMillis() + 4_000);
        String all = send(documents);

        assertTrue(all.contains("not transcribed: " + DocumentModalityBridge.TURN_TIME_USED), all);
        assertEquals(0, transcribeCalls.get());
        assertTrue(requestedRenderTime.toMillis() <= 2_000, requestedRenderTime.toString());

        memory.setTurnAbandonedAtEpochMs(0);
        send(documents);
        assertNull(requestedRenderTime, "nothing says how long the turn has: the operator's limit");
    }

    @Test
    @DisplayName("an empty bridge block is off too")
    void emptyBridgeIsOff() throws Exception {
        String all = send("{\"audio\":{\"extract\":true},\"bridge\":{}}");

        assertTrue(all.contains("not transcribed]"), all);
        assertEquals(0, transcribeCalls.get());
    }
}
