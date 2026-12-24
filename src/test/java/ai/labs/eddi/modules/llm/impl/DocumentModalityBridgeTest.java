/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.ModelPriceCatalogs;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.Bridge;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendLimits;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.InMemoryDocumentSpendStore;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.pricing.SpendOwner;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.pricing.SystemSpendMeter;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.BlobLoader;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.Bridged;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.LoadedImage;
import ai.labs.eddi.modules.llm.impl.DocumentContentAssembler.MediaBridge;
import ai.labs.eddi.modules.llm.impl.DocumentModalityBridge.ModelAnswer;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleProviders;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import jakarta.inject.Provider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DocumentModalityBridge}: the cache, the turn budget, the owner's spend
 * gate and charge, and where the text is stored.
 */
@DisplayName("DocumentModalityBridge")
class DocumentModalityBridgeTest {

    private static final String OWNER_CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String GRANTEE_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String AGENT = "64b7f0c2a1d3e4f5a6b7c8e0";
    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";
    private static final String OWNER_USER = "5f9a1c2b3d4e5f6a7b8c9d0e";
    private static final String GRANTEE_USER = "5f9a1c2b3d4e5f6a7b8c9d0f";
    private static final long TODAY = LocalDate.of(2026, 12, 17).toEpochDay();
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
    private static final byte[] CLIP = {(byte) 0xFF, (byte) 0xFB, 1, 2, 3};

    /** $1 per million tokens each way: a figure is estimated at $0.002. */
    private static final Bridge.Model VISION = new Bridge.Model("openai", Map.of("modelName", "gpt-4o-mini"), 1.0, 1.0, 300, null);
    private static final Bridge.Model WHISPER = new Bridge.Model("openai", Map.of("modelName", "whisper-1"), null, null, 0, 0.006);

    private InMemoryAttachmentStore store;
    private InMemoryDocumentSpendStore spend;
    private DocumentSpendGate gate;
    private final AtomicInteger describeCalls = new AtomicInteger();
    private final AtomicInteger transcribeCalls = new AtomicInteger();
    private final AtomicReference<String> answer = new AtomicReference<>("A bar chart of revenue by region.");
    private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
    private final AtomicReference<Bridge.Model> described = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        store = new InMemoryAttachmentStore().put(ROOT, "report.pdf", "application/pdf", new byte[]{'%', 'P', 'D', 'F'}, OWNER_CONV);
        spend = new InMemoryDocumentSpendStore();
        TenantQuotaService quota = mock(TenantQuotaService.class);
        when(quota.getDefaultTenantId()).thenReturn("default");
        when(quota.recordCostOnce(anyString(), anyString(), any(), anyDouble())).thenReturn(CostPosting.RECORDED);
        when(quota.checkCostBudget(anyString(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        gate = spy(new DocumentSpendGate(quota, spend, DocumentSpendLimits::defaults,
                Clock.fixed(Instant.parse("2026-12-17T08:00:00Z"), ZoneOffset.UTC)));
        SystemSpendMeter.install(new SystemSpendMeter(quota, new SpendSinks(List.of()), gate));
    }

    @AfterEach
    void tearDown() {
        SystemSpendMeter.install(null);
    }

    private DocumentModalityBridge bridge(DocumentSpendGate spendGate) {
        return bridge(spendGate, Map.of());
    }

    /** A bridge whose global variables are {@code vars}: name → value. */
    private DocumentModalityBridge bridge(DocumentSpendGate spendGate, Map<String, String> vars) {
        return new DocumentModalityBridge(store, spendGate, DocumentSettings.none(), new SimpleMeterRegistry(),
                (model, image, mime, access) -> () -> {
                    describeCalls.incrementAndGet();
                    described.set(model);
                    if (failure.get() != null) {
                        throw failure.get();
                    }
                    return new ModelAnswer(answer.get(), Map.of("inputTokens", 1_000, "outputTokens", 100));
                }, (model, audio, mime, access) -> () -> {
                    transcribeCalls.incrementAndGet();
                    if (failure.get() != null) {
                        throw failure.get();
                    }
                    return "Welcome to the annual meeting.";
                }, (type, params) -> {
                    var out = new HashMap<>(params);
                    out.replaceAll((k, v) -> v.startsWith("${vars:") ? vars.getOrDefault(v.substring(7, v.length() - 1), v) : v);
                    return out;
                });
    }

    private static Bridge.Model variableVision() {
        return new Bridge.Model("openai", Map.of("modelName", "${vars:vision}"), null, null, 300, null);
    }

    private static void publishPrices(UnpricedPolicy policy) {
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.of(new ModelPriceCatalog(1, policy, null, null,
                List.of(ModelPriceEntry.of("openai", "priced-vision", 2.0, 8.0))), UnpricedPolicy.ALLOW));
    }

    private static ConversationMemory memory(String conversationId, String userId) {
        return new ConversationMemory(conversationId, AGENT, 1, userId);
    }

    private static ImageBlock figure(String id) {
        return new ImageBlock(3, 100f, 1, id, 200, 100, "Revenue by region", ImageBlock.Origin.EMBEDDED);
    }

    private static final BlobLoader LOADER = id -> id.startsWith("a-") ? new LoadedImage(CLIP, null) : new LoadedImage(PNG, "image/png");

    private MediaBridge part(DocumentModalityBridge bridge, ConversationMemory memory, Bridge config, boolean mayCall) {
        var session = bridge.open(memory, config, mayCall);
        assertNotNull(session);
        return session.forPart(ROOT, memory.getConversationId());
    }

    @Test
    @DisplayName("bridge null, or a block naming no model: no session, so no model can be called")
    void offOpensNothing() {
        var bridge = bridge(gate);
        assertNull(bridge.open(memory(OWNER_CONV, OWNER_USER), null, true));
        assertNull(bridge.open(memory(OWNER_CONV, OWNER_USER), new Bridge(null, null, 0.25), true));
    }

    @Test
    @DisplayName("a description is charged to the owner's bucket, stored as DESCRIPTION, and a cache hit later is free")
    void chargedThenCached() {
        var bridge = bridge(gate);
        Bridged first = part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"), LOADER);

        assertEquals("A bar chart of revenue by region.", first.text());
        assertEquals(1, describeCalls.get());
        // 1,000 in + 100 out at $1/M each
        assertEquals(0.0011, spend.spent(SubjectKind.USER, OWNER_USER, TODAY), 1e-12);
        assertEquals(1, store.derivedRefs(ROOT, Derivation.Kind.DESCRIPTION).size());

        // A later turn (a new memory, so a fresh turn budget) and a new pass
        Bridged again = part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"), LOADER);

        assertEquals(first.text(), again.text());
        assertEquals(1, describeCalls.get(), "a cache hit calls no model");
        verify(gate, times(1)).admit(any(SpendOwner.class), anyDouble(), any());
        assertEquals(0.0011, spend.spent(SubjectKind.USER, OWNER_USER, TODAY), 1e-12, "and charges nothing");
    }

    @Test
    @DisplayName("a refused admission means the model is never called and nothing is charged")
    void refusedAdmission() {
        DocumentSpendGate refusing = mock(DocumentSpendGate.class);
        when(refusing.admit(any(SpendOwner.class), anyDouble(), any())).thenReturn(new DocumentSpendGate.Admission(false,
                DocumentSpendGate.Refusal.USER_DAILY_CEILING, 1.0, 1.0, 0.002, "Document work was not started: today's ceiling."));

        Bridged result = part(bridge(refusing), memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"),
                LOADER);

        assertNull(result.text());
        assertEquals("the daily document spend ceiling of the file's owner was reached", result.refusal(),
                "a fixed phrase: the gate's message, with the owner's spend in it, never reaches the prompt");
        assertEquals(0, describeCalls.get());
        verify(refusing).admit(any(SpendOwner.class), anyDouble(), any());
        assertTrue(store.derivedRefs(ROOT, Derivation.Kind.DESCRIPTION).isEmpty());
    }

    @Test
    @DisplayName("the per-turn cost cap stops the bridge mid-way, for every later figure of the turn")
    void turnCapStopsMidway() {
        var bridge = bridge(gate);
        var memory = memory(OWNER_CONV, OWNER_USER);
        // estimate $0.002, actual $0.0011: one call fits under $0.003, a second does
        // not
        MediaBridge part = part(bridge, memory, new Bridge(VISION, null, 0.003), true);

        assertNotNull(part.describe(figure("i-1"), LOADER).text());
        Bridged second = part.describe(figure("i-2"), LOADER);
        Bridged third = part.describe(figure("i-3"), LOADER);

        assertNull(second.text());
        assertTrue(second.refusal().contains("cost limit of $0.0030 per turn"), second.refusal());
        assertNull(third.text());
        assertEquals(1, describeCalls.get());

        // A second pass of the same turn reads the same budget from the step
        Bridged laterPass = part(bridge, memory, new Bridge(VISION, null, 0.003), true).describe(figure("i-4"), LOADER);
        assertNull(laterPass.text());
        assertEquals(1, describeCalls.get());
    }

    @Test
    @DisplayName("a pass that may not call uses cached texts only")
    void cacheOnlyPass() {
        Bridged result = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), false).describe(figure("i-1"),
                LOADER);
        assertNull(result.text());
        assertEquals(0, describeCalls.get());
        verify(gate, never()).admit(any(SpendOwner.class), anyDouble(), any());
    }

    @Test
    @DisplayName("a grantee's reading is charged to, and stored for, the root's owner")
    void ownerPays() throws Exception {
        store.owner(ROOT, new OwnerRef(OwnerScope.CONVERSATION, OWNER_CONV, OWNER_USER));
        store.grantAccess(ROOT, GRANTEE_CONV);

        Bridged result = part(bridge(gate), memory(GRANTEE_CONV, GRANTEE_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"),
                LOADER);

        assertNotNull(result.text());
        assertEquals(0.0011, spend.spent(SubjectKind.USER, OWNER_USER, TODAY), 1e-12);
        assertEquals(0.0, spend.spent(SubjectKind.USER, GRANTEE_USER, TODAY), 1e-12);
        String ref = store.derivedRefs(ROOT, Derivation.Kind.DESCRIPTION).getFirst();
        assertEquals(OWNER_CONV, store.getMetadata(ref, OWNER_CONV).conversationId(), "the DESCRIPTION blob is the root owner's");
    }

    @Test
    @DisplayName("a grantee's reading of a file whose owner names no user is refused while a daily ceiling is set")
    void ownerWithoutUserUnderACeiling() throws Exception {
        store.grantAccess(ROOT, GRANTEE_CONV); // owned by OWNER_CONV, no user recorded
        var ceiling = new DocumentSpendLimits(OptionalDouble.of(1.0), OptionalDouble.empty(), 35);
        var capped = new DocumentSpendGate(null, spend, () -> ceiling, Clock.fixed(Instant.parse("2026-12-17T08:00:00Z"), ZoneOffset.UTC));

        Bridged result = part(bridge(capped), memory(GRANTEE_CONV, GRANTEE_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"),
                LOADER);

        assertNull(result.text());
        assertEquals("a daily document spend ceiling is set and the file has no owner to count it against", result.refusal());
        assertEquals(0, describeCalls.get());
        assertEquals(0.0, spend.spent(SubjectKind.USER, GRANTEE_USER, TODAY), 1e-12, "never the grantee's bucket");
    }

    @Test
    @DisplayName("a failed modality stays stopped for the rest of the turn, also in a rebuilt prompt's pass")
    void stopOutlivesThePass() {
        failure.set(new IllegalStateException("boom"));
        var memory = memory(OWNER_CONV, OWNER_USER);
        part(bridge(gate), memory, new Bridge(VISION, null, 0.25), true).describe(figure("i-1"), LOADER);
        failure.set(null);

        Bridged rebuilt = part(bridge(gate), memory, new Bridge(VISION, null, 0.25), true).describe(figure("i-2"), LOADER);

        assertNull(rebuilt.text());
        assertEquals(1, describeCalls.get());
        // The next turn (a new step) tries again
        assertNotNull(part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-2"), LOADER)
                .text());
    }

    @Test
    @DisplayName("one pass puts at most its text budget of descriptions into the prompt")
    void textBudgetPerPass() {
        answer.set("x".repeat(DocumentModalityBridge.MAX_BRIDGED_CHARS_PER_PASS / 2));
        MediaBridge part = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true);

        assertNotNull(part.describe(figure("i-1"), LOADER).text());
        assertNotNull(part.describe(figure("i-2"), LOADER).text());
        Bridged third = part.describe(figure("i-3"), LOADER);

        assertEquals("the bridge's text budget of this request was used up", third.refusal());
        assertEquals(2, describeCalls.get(), "no call is made for a text that could not be used");
    }

    @Test
    @DisplayName("two figures described alike are two cached texts, each found under its own key")
    void identicalTextsStayApart() {
        var bridge = bridge(gate);
        var memory = memory(OWNER_CONV, OWNER_USER);
        answer.set("A logo.");
        MediaBridge part = part(bridge, memory, new Bridge(VISION, null, 0.25), true);
        part.describe(figure("i-1"), LOADER);
        part.describe(figure("i-2"), LOADER);
        assertEquals(2, describeCalls.get());
        assertEquals(2, store.derivedRefs(ROOT, Derivation.Kind.DESCRIPTION).size());

        MediaBridge next = part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true);
        assertEquals("A logo.", next.describe(figure("i-1"), LOADER).text());
        assertEquals("A logo.", next.describe(figure("i-2"), LOADER).text());
        assertEquals(2, describeCalls.get(), "both were cache hits");
    }

    @Test
    @DisplayName("another model is another cache entry")
    void modelIsPartOfTheKey() {
        var bridge = bridge(gate);
        part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"), LOADER);
        var other = new Bridge.Model("openai", Map.of("modelName", "gpt-4o"), 1.0, 1.0, 300, null);
        part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(other, null, 0.25), true).describe(figure("i-1"), LOADER);
        assertEquals(2, describeCalls.get());
    }

    @Test
    @DisplayName("a failed call stops that modality for the rest of the request")
    void failureStopsTheModality() {
        failure.set(new IllegalStateException("provider said: sk-secret is invalid"));
        MediaBridge part = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true);

        Bridged first = part.describe(figure("i-1"), LOADER);
        Bridged second = part.describe(figure("i-2"), LOADER);

        assertEquals("the bridge model failed", first.refusal(), "the provider's text never reaches the model");
        assertNull(second.text());
        assertEquals(1, describeCalls.get());
    }

    @Test
    @DisplayName("a transcript is charged per minute of audio")
    void transcriptPerMinute() {
        AudioBlock audio = new AudioBlock(2, 50f, 1, "a-1", "audio/mpeg", CLIP.length, 30.0, "ceo.mp3");

        Bridged result = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(null, WHISPER, 0.25), true).transcribe(audio, LOADER);

        assertEquals("Welcome to the annual meeting.", result.text());
        assertEquals(1, transcribeCalls.get());
        // 30 s at $0.006/min
        assertEquals(0.003, spend.spent(SubjectKind.USER, OWNER_USER, TODAY), 1e-12);
        assertEquals(1, store.derivedRefs(ROOT, Derivation.Kind.DESCRIPTION).size());
    }

    @Test
    @DisplayName("the call budget bounds an unpriced model, whose estimate is $0")
    void unpricedIsBoundedByCalls() {
        var unpriced = new Bridge.Model("openai", Map.of("modelName", "some-unlisted-model"), null, null, 300, null);
        MediaBridge part = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(unpriced, null, 0.25), true);
        for (int i = 0; i < DocumentModalityBridge.MAX_CALLS_PER_TURN + 3; i++) {
            part.describe(figure("i-" + i), LOADER);
        }
        assertEquals(DocumentModalityBridge.MAX_CALLS_PER_TURN, describeCalls.get());
    }

    @Test
    @DisplayName("strict pricing refuses a transcription without pricePerMinute even when the catalog prices the model's tokens")
    void catalogTokenPriceDoesNotPriceATranscription() {
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.REFUSE, null, null,
                List.of(ModelPriceEntry.of("openai", "whisper-1", 2.0, 8.0))), UnpricedPolicy.ALLOW));
        try {
            var noPrice = new Bridge.Model("openai", Map.of("modelName", "whisper-1"), null, null, 0, null);
            var audio = new AudioBlock(2, 50f, 1, "a-1", "audio/mpeg", CLIP.length, 30.0, "ceo.mp3");

            Bridged result = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(null, noPrice, 0.25), true).transcribe(audio, LOADER);

            assertNull(result.text());
            assertEquals(0, transcribeCalls.get());
        } finally {
            ModelPriceCatalogs.publish(null);
        }
    }

    @Test
    @DisplayName("a model named by a variable is charged at the catalog price of the model it names, with or without strict pricing")
    void variableNamedModelIsChargedAtTheCatalogPrice() {
        for (UnpricedPolicy policy : List.of(UnpricedPolicy.ALLOW, UnpricedPolicy.REFUSE)) {
            publishPrices(policy);
            try {
                double before = spend.spent(SubjectKind.USER, OWNER_USER, TODAY);
                Bridged result = part(bridge(gate, Map.of("vision", "priced-vision")), memory(OWNER_CONV, OWNER_USER),
                        new Bridge(variableVision(), null, 0.25), true).describe(figure("i-" + policy), LOADER);

                assertNotNull(result.text(), result.refusal());
                // 1,000 in at $2/M + 100 out at $8/M
                assertEquals(0.0028, spend.spent(SubjectKind.USER, OWNER_USER, TODAY) - before, 1e-12, policy.name());
            } finally {
                ModelPriceCatalogs.publish(null);
            }
        }
    }

    @Test
    @DisplayName("strict pricing refuses a variable that names an unpriced model, and an unknown variable is never called")
    void variableNamedUnpricedOrUnresolved() {
        publishPrices(UnpricedPolicy.REFUSE);
        try {
            var config = new Bridge(variableVision(), null, 0.25);
            Bridged unpriced = part(bridge(gate, Map.of("vision", "unlisted")), memory(OWNER_CONV, OWNER_USER), config, true)
                    .describe(figure("i-1"), LOADER);
            Bridged unresolved = part(bridge(gate), memory(OWNER_CONV, OWNER_USER), config, true).describe(figure("i-1"), LOADER);

            assertEquals("the bridge model has no price, and this deployment refuses unpriced calls", unpriced.refusal());
            assertEquals("the bridge model's variable could not be resolved", unresolved.refusal());
            assertEquals(0, describeCalls.get());
        } finally {
            ModelPriceCatalogs.publish(null);
        }
    }

    @Test
    @DisplayName("the cache follows the variable's value: a changed model or endpoint misses, the same name written out hits")
    void cacheFollowsTheVariable() {
        var model = new Bridge.Model("openai", Map.of("modelName", "${vars:vision}", "baseUrl", "${vars:url}"), 1.0, 1.0, 300, null);
        var config = new Bridge(model, null, 0.25);
        var first = Map.of("vision", "model-a", "url", "https://a.example/v1");
        part(bridge(gate, first), memory(OWNER_CONV, OWNER_USER), config, true).describe(figure("i-1"), LOADER);

        var written = new Bridge.Model("openai", Map.of("modelName", "model-a", "baseUrl", "https://a.example/v1"), 1.0, 1.0, 300, null);
        part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(written, null, 0.25), true).describe(figure("i-1"), LOADER);
        assertEquals(1, describeCalls.get(), "the same model, however it is written");

        part(bridge(gate, Map.of("vision", "model-b", "url", "https://a.example/v1")), memory(OWNER_CONV, OWNER_USER), config, true)
                .describe(figure("i-1"), LOADER);
        assertEquals(2, describeCalls.get(), "another model");
        part(bridge(gate, Map.of("vision", "model-a", "url", "https://b.example/v1")), memory(OWNER_CONV, OWNER_USER), config, true)
                .describe(figure("i-1"), LOADER);
        assertEquals(3, describeCalls.get(), "another endpoint");
    }

    @Test
    @DisplayName("a transcription named by a variable is priced per minute, and a changed variable transcribes again")
    void variableNamedTranscription() {
        publishPrices(UnpricedPolicy.REFUSE);
        try {
            var model = new Bridge.Model("openai", Map.of("modelName", "${vars:speech}"), null, null, 0, 0.006);
            var config = new Bridge(null, model, 0.25);
            var audio = new AudioBlock(2, 50f, 1, "a-1", "audio/mpeg", CLIP.length, 30.0, "ceo.mp3");

            Bridged result = part(bridge(gate, Map.of("speech", "whisper-1")), memory(OWNER_CONV, OWNER_USER), config, true)
                    .transcribe(audio, LOADER);
            part(bridge(gate, Map.of("speech", "whisper-2")), memory(OWNER_CONV, OWNER_USER), config, true).transcribe(audio, LOADER);

            assertNotNull(result.text(), result.refusal());
            assertEquals(2, transcribeCalls.get());
            // 2 x 30 s at $0.006/min
            assertEquals(0.006, spend.spent(SubjectKind.USER, OWNER_USER, TODAY), 1e-12);
        } finally {
            ModelPriceCatalogs.publish(null);
        }
    }

    @Test
    @DisplayName("a request that may have been billed is charged at the estimate, once; a refused or unconnected one is not")
    void failedCallsAreChargedWhenTheyMayHaveBeenBilled() {
        var config = new Bridge(VISION, null, 0.25);
        record Case(RuntimeException error, boolean billed) {
        }
        var cases = List.of(new Case(new IllegalStateException("broken answer"), true),
                new Case(new RuntimeException(new SocketTimeoutException("read")), true), new Case(new HttpException(500, "oops"), true),
                new Case(new HttpException(401, "no"), false), new Case(new HttpException(429, "slow down"), false),
                new Case(new RuntimeException(new ConnectException("refused")), false));
        for (Case c : cases) {
            double before = spend.spent(SubjectKind.USER, OWNER_USER, TODAY);
            failure.set(c.error());
            var memory = memory(OWNER_CONV, OWNER_USER);
            MediaBridge part = part(bridge(gate), memory, config, true);
            part.describe(figure("i-1"), LOADER);
            part.describe(figure("i-2"), LOADER);
            // (tokens per image + 100 in, 300 out) at $1/M each
            double estimate = (DocumentSettings.DEFAULT_ESTIMATE_TOKENS_PER_IMAGE + 400) / 1_000_000.0;
            assertEquals(c.billed() ? estimate : 0.0, spend.spent(SubjectKind.USER, OWNER_USER, TODAY) - before, 1e-12, c.error().toString());
        }
    }

    @Test
    @DisplayName("a cancelled turn still settles the request that went out, and keeps the interrupt")
    void cancelledTurnIsCharged() throws Exception {
        var sending = new CountDownLatch(1);
        var bridge = new DocumentModalityBridge(store, gate, DocumentSettings.none(), new SimpleMeterRegistry(),
                (model, image, mime, access) -> () -> {
                    sending.countDown();
                    new CountDownLatch(1).await();
                    return null;
                }, (model, audio, mime, access) -> () -> null);
        MediaBridge part = part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true);
        var interrupted = new AtomicReference<Boolean>();
        var turn = new Thread(() -> {
            part.describe(figure("i-1"), LOADER);
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        turn.start();
        assertTrue(sending.await(10, TimeUnit.SECONDS));
        turn.interrupt();
        turn.join(10_000);

        assertEquals(Boolean.TRUE, interrupted.get());
        assertTrue(spend.spent(SubjectKind.USER, OWNER_USER, TODAY) > 0);
    }

    @Test
    @DisplayName("a failure while preparing the request is charged nothing")
    void preparationFailureIsFree() {
        var bridge = new DocumentModalityBridge(store, gate, DocumentSettings.none(), new SimpleMeterRegistry(),
                (model, image, mime, access) -> {
                    throw new IllegalStateException("secret not granted");
                }, (model, audio, mime, access) -> () -> null);

        part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.25), true).describe(figure("i-1"), LOADER);

        assertEquals(0.0, spend.spent(SubjectKind.USER, OWNER_USER, TODAY), 1e-12);
    }

    @Test
    @DisplayName("the model that is called is the expanded one that was priced, with its credential still a reference")
    void callGetsTheExpandedModel() {
        var model = new Bridge.Model("openai", Map.of("modelName", "${vars:vision}", "apiKey", "${vault:k}"), 1.0, 1.0, 300, null);

        part(bridge(gate, Map.of("vision", "model-a")), memory(OWNER_CONV, OWNER_USER), new Bridge(model, null, 0.25), true)
                .describe(figure("i-1"), LOADER);

        assertEquals(Map.of("modelName", "model-a", "apiKey", "${vault:k}"), described.get().parameters());
    }

    @Test
    @DisplayName("only the scheme and host of an endpoint are case-insensitive")
    void endpointPathKeepsItsCase() {
        assertEquals("https://x.example/Models/Vision?key=Ab", DocumentModalityBridge.endpoint(at("HTTPS://X.Example/Models/Vision?key=Ab")));
        assertEquals("https://x.example/v1", DocumentModalityBridge.endpoint(at("https://X.example/v1/")));
        assertTrue(!DocumentModalityBridge.key(true, "img1", at("https://x.example/A"))
                .equals(DocumentModalityBridge.key(true, "img1", at("https://x.example/a"))));
    }

    @Test
    @DisplayName("the region and every parameter naming an endpoint are part of the cache key")
    void everyEndpointParameterIsPartOfTheKey() {
        var base = Map.of("modelName", "m", "baseUrl", "https://x.example");
        for (String other : List.of("region", "apiEndpoint")) {
            var params = new HashMap<>(other.equals("region") ? Map.of("modelName", "m") : base);
            params.put(other, "eu");
            var eu = new Bridge.Model("openai", params, 1.0, 1.0, 300, null);
            var moved = new HashMap<>(params);
            moved.put(other, "us");
            var us = new Bridge.Model("openai", moved, 1.0, 1.0, 300, null);
            assertTrue(!DocumentModalityBridge.key(true, "img1", eu).equals(DocumentModalityBridge.key(true, "img1", us)), other);
        }
    }

    @Test
    @DisplayName("a named OpenAI-compatible provider is priced by modelName or its default, which is what its builder sends")
    void compatibleProviderModelName() {
        var preset = OpenAiCompatibleProviders.all().getFirst();
        var unnamed = new Bridge.Model(preset.id(), Map.of("model", "ignored-by-the-builder"), null, null, 300, null);
        var named = new Bridge.Model(preset.id(), Map.of("modelName", "chosen"), null, null, 300, null);

        assertEquals(preset.defaultModel(), DocumentModalityBridge.modelName(unnamed));
        assertEquals("chosen", DocumentModalityBridge.modelName(named));
    }

    private static Bridge.Model at(String baseUrl) {
        return new Bridge.Model("openai", Map.of("modelName", "m", "baseUrl", baseUrl), 1.0, 1.0, 300, null);
    }

    @Test
    @DisplayName("a bridge description model is built without request or response logging")
    void descriptionModelDoesNotLog() throws Exception {
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        var model = new Bridge.Model("openai",
                Map.of("modelName", "m", "logRequests", "true", "logResponses", "true", "logRequestsAndResponses", "true"), 1.0, 1.0, 300, null);

        DocumentModalityBridge.describeWith(registry, model, PNG, "image/png", null);

        verify(registry).getOrCreate("openai", Map.of("modelName", "m"), null);
    }

    @Test
    @DisplayName("transcription refuses a host-restricted key over plain http before the key is resolved")
    void restrictedKeyIsNotSentInTheClear() throws Exception {
        SecretResolver secrets = mock(SecretResolver.class);
        ISecretProvider provider = mock(ISecretProvider.class);
        SecretMetadata metadata = mock(SecretMetadata.class);
        when(metadata.allowedHosts()).thenReturn(List.of("speech.example"));
        when(provider.getMetadata(any())).thenReturn(metadata);
        Map<String, Provider<ILanguageModelBuilder>> builders = Map.of("openai", () -> new ApiKeyLanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                return mock(ChatModel.class);
            }
        });
        GlobalVariableResolver vars = mock(GlobalVariableResolver.class);
        when(vars.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        var registry = new ChatModelRegistry(builders, vars, secrets, null, new VaultHostAllowlist(provider));
        var model = new Bridge.Model("openai",
                Map.of("modelName", "whisper-1", "baseUrl", "http://speech.example/v1", "apiKey", "${vault:speech-key}"), null, null, 0, 0.006);

        var refused = assertThrows(VaultHostAllowlist.HostRefusedException.class,
                () -> DocumentModalityBridge.transcribeWith(registry, OutboundTargetPolicy.permissive(), model, new byte[]{1}, "audio/mpeg",
                        SecretAccess.agent(AGENT)));

        assertTrue(refused.getMessage().contains("unencrypted"), refused.getMessage());
        verify(secrets, never()).resolveSecrets(any(), any());
    }

    @Test
    @DisplayName("the cache key follows the endpoint: another endpoint is another model, equivalent spellings share one")
    void keyFollowsTheEndpoint() {
        Bridge.Model a = new Bridge.Model("openai", Map.of("modelName", "gpt-4o-mini", "baseUrl", "https://x.example/v1/"), 1.0, 1.0, 300, null);
        Bridge.Model aSpelled = new Bridge.Model("openai", Map.of("modelName", "gpt-4o-mini", "baseUrl", " HTTPS://X.example/v1 "), 1.0, 1.0, 300,
                null);
        Bridge.Model b = new Bridge.Model("openai", Map.of("modelName", "gpt-4o-mini", "baseUrl", "https://y.example/v1"), 1.0, 1.0, 300, null);
        assertEquals(DocumentModalityBridge.key(true, "img1", a), DocumentModalityBridge.key(true, "img1", aSpelled));
        assertTrue(!DocumentModalityBridge.key(true, "img1", a).equals(DocumentModalityBridge.key(true, "img1", b)));
        assertTrue(!DocumentModalityBridge.key(true, "img1", a).equals(DocumentModalityBridge.key(true, "img1", VISION)));
    }

    @Test
    @DisplayName("with the built-in prompts the cache key is the one earlier releases wrote")
    void builtInPromptsKeepTheKey() {
        assertEquals("description:image:img1:f106609503ae348d", DocumentModalityBridge.key(true, "img1", VISION));
        assertEquals(DocumentModalityBridge.key(true, "img1", VISION), DocumentModalityBridge.key(true, "img1",
                prompted(DocumentModalityBridge.DESCRIBE_INSTRUCTIONS, DocumentModalityBridge.DESCRIBE_REQUEST)));
        assertEquals("description:audio:a1:4f0eceeef228f0f9",
                DocumentModalityBridge.key(false, "a1", new Bridge.Model("openai", Map.of(), null, null, 0, null)));
    }

    @Test
    @DisplayName("a configured prompt is sent, and a figure described under another prompt is described again")
    void configuredPrompts() throws Exception {
        var bridge = bridge(gate);
        for (Bridge.Model model : List.of(VISION, prompted("In German.", null), prompted("In German.", "Now."), prompted("In German.", "Now."))) {
            part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(model, null, 0.25), true).describe(figure("i-1"), LOADER);
        }
        assertEquals(3, describeCalls.get(), "the fourth found the third's text");
        assertEquals("In German.", described.get().instructions());

        ChatModel chat = mock(ChatModel.class);
        when(chat.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(any(), any(), any())).thenReturn(chat);
        DocumentModalityBridge.describeWith(registry, prompted("In German.", "Now."), PNG, "image/png", null).call();

        ArgumentCaptor<ChatRequest> sent = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chat).chat(sent.capture());
        assertEquals(SystemMessage.from("In German."), sent.getValue().messages().get(0));
        assertEquals(TextContent.from("Now."), ((UserMessage) sent.getValue().messages().get(1)).contents().get(0));
    }

    @Test
    @DisplayName("a longer configured prompt raises the estimate the turn budget is checked against")
    void longPromptsAreEstimated() {
        // 200,000 characters: about 50,000 tokens, $0.05 at $1 per million.
        var longPrompt = new Bridge(prompted("x".repeat(200_000), null), null, 0.04);

        assertNotNull(part(bridge(gate), memory(OWNER_CONV, OWNER_USER), new Bridge(VISION, null, 0.04), true).describe(figure("i-1"), LOADER)
                .text());
        assertNotNull(part(bridge(gate), memory(OWNER_CONV, OWNER_USER), longPrompt, true).describe(figure("i-2"), LOADER).refusal());
        assertEquals(1, describeCalls.get());
    }

    private static Bridge.Model prompted(String instructions, String request) {
        return new Bridge.Model(VISION.type(), VISION.parameters(), 1.0, 1.0, 300, null, instructions, request);
    }

    @Test
    @DisplayName("the deployment's transcription model is used where the agent names none, and has its own cached text")
    void deploymentTranscriptionModel() {
        var unnamed = new Bridge.Model("openai", Map.of(), null, null, 0, 0.006);
        var used = new AtomicReference<Bridge.Model>();
        var model = new AtomicReference<>("whisper-1");
        DocumentSettings settings = mock(DocumentSettings.class);
        when(settings.bridgeAudioDefaultModel()).thenAnswer(inv -> model.get());
        var bridge = new DocumentModalityBridge(store, gate, settings, new SimpleMeterRegistry(), (m, image, mime, access) -> () -> null,
                (m, audio, mime, access) -> () -> {
                    used.set(m);
                    return "Transcript " + transcribeCalls.incrementAndGet();
                });
        AudioBlock clip = new AudioBlock(2, 50f, 1, "a-1", "audio/mpeg", CLIP.length, 30.0, "ceo.mp3");

        assertEquals("Transcript 1", transcript(bridge, unnamed, clip));
        assertEquals(Map.of(), used.get().parameters(), "the built-in default stays unnamed, so its key is unchanged");

        model.set("gpt-4o-transcribe");
        assertEquals("Transcript 2", transcript(bridge, unnamed, clip));
        assertEquals("gpt-4o-transcribe", used.get().parameters().get("modelName"));

        assertEquals("Transcript 3", transcript(bridge, WHISPER, clip));
        assertEquals("whisper-1", used.get().parameters().get("modelName"), "a named model wins");
    }

    private String transcript(DocumentModalityBridge bridge, Bridge.Model model, AudioBlock clip) {
        return part(bridge, memory(OWNER_CONV, OWNER_USER), new Bridge(null, model, 1.0), true).transcribe(clip, LOADER).text();
    }

    @Test
    @DisplayName("audio transcription refuses a metadata address before any client is built")
    void transcriptionEndpointIsChecked() throws Exception {
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        Bridge.Model model = new Bridge.Model("openai", Map.of("modelName", "whisper-1", "baseUrl", "http://169.254.169.254/latest/"), null, null, 0,
                0.006);
        when(registry.resolveForSideModel(eq("openai"), any(), any())).thenReturn(Map.of("baseUrl", "http://169.254.169.254/latest/", "apiKey", "k"));

        assertThrows(IllegalArgumentException.class,
                () -> DocumentModalityBridge.transcribeWith(registry, OutboundTargetPolicy.permissive(), model, new byte[]{1}, "audio/mpeg", null));
    }
}
