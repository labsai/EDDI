/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.pricing;

import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolContextBudget;
import ai.labs.eddi.utils.LogCaptureSupport;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A provider's token counts are charged up to what the call can have used: an
 * author can point an agent at an endpoint that reports any number.
 */
@DisplayName("ReportedUsage")
class ReportedUsageTest {

    private static final int LIE = 2_000_000_000;
    private static final ReportedUsage.Origin ORIGIN = new ReportedUsage.Origin("agent-7", "conversation-9");
    private static final PriceCatalogSnapshot CATALOG = PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.ALLOW, null, null,
            List.of(ModelPriceEntry.of("openai", "gpt-4o*", 2.5, 10.0), ModelPriceEntry.of("openai", "o1-pro", 150.0, 600.0),
                    ModelPriceEntry.of("openrouter", "openrouter/auto", 15.0, 75.0), ModelPriceEntry.of("openrouter", "small", 0.1, 0.5))),
            UnpricedPolicy.ALLOW);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        Metrics.addRegistry(meters);
    }

    @AfterEach
    void tearDown() {
        Metrics.removeRegistry(meters);
        ReportedUsage.setMaximums(ReportedUsage.DEFAULT_MAX_INPUT_TOKENS, ReportedUsage.DEFAULT_MAX_OUTPUT_TOKENS);
    }

    private static ChatRequest request(String model, Integer maxTokens, ChatMessage... messages) {
        return ChatRequest.builder().messages(messages)
                .parameters(ChatRequestParameters.builder().modelName(model).maxOutputTokens(maxTokens).build()).build();
    }

    private static MeteredTokenUsage meter(ChatRequest request, TokenUsage usage, String answeredBy) {
        return meter("openai", request, usage, answeredBy);
    }

    private static MeteredTokenUsage meter(String type, ChatRequest request, TokenUsage usage, String answeredBy) {
        var response = ChatResponse.builder().aiMessage(AiMessage.from("twelve chars")).tokenUsage(usage).modelName(answeredBy).build();
        return assertInstanceOf(MeteredTokenUsage.class,
                UsageMetering.meter(response, type, request, CATALOG, true, ORIGIN).metadata().tokenUsage());
    }

    private double counted(String name, String tag, String value) {
        // All providers: a counter another test registered is in every registry, at 0.
        return meters.find(name).tag(tag, value).counters().stream().mapToDouble(Counter::count).sum();
    }

    @Test
    @DisplayName("two billion tokens for a short text are charged at the cap, logged with agent and both numbers, and counted")
    void textOnlyRequest() {
        var request = request("gpt-4o", 500, UserMessage.from("x".repeat(1_000)));
        var metered = new AtomicReference<MeteredTokenUsage>();

        var logged = LogCaptureSupport.captureRecordsOf(ReportedUsage.class,
                () -> metered.set(meter(request, new TokenUsage(LIE, LIE), "gpt-4o")));

        int in = metered.get().inputTokenCount();
        assertTrue(in >= 12_000 && in < 13_000, "2 x 1000 bytes + 10000, got " + in);
        assertEquals(11_000, metered.get().outputTokenCount(), "2 x 500 + 10000");
        assertEquals(in + 11_000, metered.get().totalTokenCount());
        double usd = ModelPriceResolver.price(PriceOverride.NONE, ToolContextBudget.tokenUsageMap(metered.get()), CATALOG).usd();
        assertEquals((in * 2.5 + 11_000 * 10.0) / 1e6, usd, 1e-9, "cents, not 25,000 USD");
        assertEquals(2, logged.size(), logged.toString());
        for (String part : List.of("agent-7", "conversation-9", String.valueOf(LIE), String.valueOf(in))) {
            assertTrue(logged.getFirst().message().contains(part), part + " in " + logged.getFirst());
        }
        assertEquals(1, counted(ReportedUsage.CAPPED_COUNTER, "kind", "input"));
        assertEquals(1, counted(ReportedUsage.CAPPED_COUNTER, "kind", "output"));
    }

    @Test
    @DisplayName("with an image only the operator's absolute maximum applies; without an output limit likewise")
    void multimodalRequest() {
        var request = request("gpt-4o", null, UserMessage.from(TextContent.from("what is this"), ImageContent.from("aGk=", "image/png")));
        var metered = meter(request, new TokenUsage(LIE, LIE), "gpt-4o");
        assertEquals(2_000_000, metered.inputTokenCount());
        assertEquals(200_000, metered.outputTokenCount());

        ReportedUsage.setMaximums(50_000, 20_000);
        metered = meter(request, new TokenUsage(LIE, LIE), "gpt-4o");
        assertEquals(50_000, metered.inputTokenCount());
        assertEquals(20_000, metered.outputTokenCount());
    }

    @Test
    @DisplayName("plausible counts pass unchanged: many-byte text, a hidden prompt, reasoning beyond a small output limit")
    void plausibleCounts() {
        var metered = meter(request("gpt-4o", 30, UserMessage.from("\u6f22".repeat(5_000))), new TokenUsage(16_000, 8_000), "gpt-4o");
        assertEquals(16_000, metered.inputTokenCount());
        assertEquals(8_000, metered.outputTokenCount());
        assertEquals(0, counted(ReportedUsage.CAPPED_COUNTER, "kind", "input"));
        assertEquals(4, ReportedUsage.utf8Length("\ud83d\ude00"));
        assertEquals(6, ReportedUsage.utf8Length("a\u00e9\u6f22"));
    }

    @Test
    @DisplayName("OpenAI's maxCompletionTokens is an output limit too")
    void maxCompletionTokens() {
        var request = ChatRequest.builder().messages(UserMessage.from("hi"))
                .parameters(OpenAiChatRequestParameters.builder().modelName("gpt-4o").maxCompletionTokens(1_000).build()).build();
        assertEquals(12_000, meter(request, new TokenUsage(1, LIE), "gpt-4o").outputTokenCount());
    }

    @Test
    @DisplayName("cached tokens are part of the capped input, and their sum does not overflow")
    void cacheCountsAreCappedWithTheInput() {
        var usage = AnthropicTokenUsage.builder().inputTokenCount(LIE).outputTokenCount(1).cacheReadInputTokens(LIE)
                .cacheCreationInputTokens(LIE).build();
        var metered = meter("anthropic", request("claude", null, UserMessage.from("hi")), usage, "claude");
        int in = metered.inputTokenCount();
        assertTrue(in >= 10_000 && in < 11_000, String.valueOf(in));
        assertTrue(metered.cacheReadTokens() + metered.cacheWriteTokens() <= in);
    }

    @Test
    @DisplayName("the rounds of a tool loop are capped one by one")
    void toolLoop() {
        var request = request("gpt-4o", 500, UserMessage.from("hi"));
        var round = meter(request, new TokenUsage(LIE, LIE), "gpt-4o");
        TokenUsage sum = ToolContextBudget.sumTokens(round, round);
        assertEquals(2 * round.inputTokenCount(), sum.inputTokenCount());
        assertEquals(22_000, sum.outputTokenCount());
    }

    @Test
    @DisplayName("an endpoint cannot name a dearer model than the one configured; a cheaper or only known one still counts")
    void modelName() {
        var gpt = request("gpt-4o", null, UserMessage.from("hi"));
        assertEquals("openai/gpt-4o", meter(gpt, new TokenUsage(100, 100), "o1-pro").pricingModel());
        assertEquals(1, counted(ReportedUsage.CAPPED_COUNTER, "kind", "model"), "a dearer name leaves a trace");
        assertEquals("openai/gpt-4o-2024-08-06", meter(gpt, new TokenUsage(100, 100), "gpt-4o-2024-08-06").pricingModel());
        // An Azure deployment name is in no catalog.
        assertEquals("openai/gpt-4o", meter(request("my-deployment", null, UserMessage.from("hi")), new TokenUsage(100, 100), "gpt-4o")
                .pricingModel());
        // A router's entry is a cap price; the model it chose is cheaper.
        assertEquals("openrouter/small", meter("openrouter", request("openrouter/auto", null, UserMessage.from("hi")),
                new TokenUsage(100, 100), "small").pricingModel());
        assertEquals(1, counted(ReportedUsage.CAPPED_COUNTER, "kind", "model"), "only the dearer name is counted");
    }

    @Test
    @DisplayName("a response without usage, or with zero tokens, is charged for an estimate and counted")
    void missingUsage() {
        var request = request("gpt-4o", null, UserMessage.from("x".repeat(3_000)));
        for (TokenUsage none : new TokenUsage[]{null, new TokenUsage(), new TokenUsage(0, 0)}) {
            var metered = meter(request, none, "gpt-4o");
            assertTrue(metered.inputTokenCount() >= 1_000 && metered.inputTokenCount() < 1_500, metered.toString());
            assertEquals(5, metered.outputTokenCount(), "12 characters / 3 + 1");
            assertTrue(metered.catalogUsd() > 0);
            assertTrue(metered.isEstimated());
        }
        assertEquals(3, counted(ReportedUsage.ESTIMATED_COUNTER, "provider", "openai"));
    }

    @Test
    @DisplayName("Chinese, Japanese and Korean text is estimated at about one token a character, in the answer too")
    void estimateOfManyByteText() {
        var response = ChatResponse.builder().aiMessage(AiMessage.from("\u6f22".repeat(300))).build();
        var usage = UsageMetering.meter(response, "openai", request("gpt-4o", null, UserMessage.from("\u6f22".repeat(3_000))), CATALOG, true, ORIGIN)
                .tokenUsage();
        assertTrue(usage.inputTokenCount() >= 3_000 && usage.inputTokenCount() < 3_500, usage.toString());
        assertEquals(301, usage.outputTokenCount());
    }

    @Test
    @DisplayName("a maximum of zero or below is the default, and logged")
    void unusableMaximums() {
        var logged = LogCaptureSupport.captureRecordsOf(ReportedUsage.class, () -> ReportedUsage.setMaximums(0, -5));
        assertEquals(2, logged.size(), logged.toString());
        assertTrue(logged.get(1).message().contains("eddi.llm.pricing.max-output-tokens-per-call=-5"), logged.toString());
        var image = request("gpt-4o", null, UserMessage.from(ImageContent.from("aGk=", "image/png")));
        var metered = meter(image, new TokenUsage(LIE, LIE), "gpt-4o");
        assertEquals(2_000_000, metered.inputTokenCount());
        assertEquals(200_000, metered.outputTokenCount());
    }

    @Test
    @DisplayName("when metering itself fails the reported counts are still held to the maximums")
    void failedMeteringIsCapped() {
        ChatRequest broken = mock(ChatRequest.class);
        when(broken.messages()).thenThrow(new IllegalStateException("broken"));
        var response = ChatResponse.builder().aiMessage(AiMessage.from("ok")).tokenUsage(new TokenUsage(LIE, LIE)).build();

        var usage = UsageMetering.meter(response, "openai", broken, CATALOG, true, ORIGIN).tokenUsage();

        assertEquals(2_000_000, usage.inputTokenCount());
        assertEquals(200_000, usage.outputTokenCount());
    }

    @Test
    @DisplayName("embeddings: the provider's count up to two tokens a character, else the estimate")
    void embeddings() {
        assertEquals(1_000, ReportedUsage.embeddingTokens(null, 1_000, "openai", "kb"));
        assertEquals(1_200, ReportedUsage.embeddingTokens(1_200, 1_000, "openai", "kb"));
        assertEquals(18_000, ReportedUsage.embeddingTokens(LIE, 1_000, "openai", "kb"));
        assertEquals(1, counted(ReportedUsage.CAPPED_COUNTER, "kind", "embedding"));
    }

    @Test
    @DisplayName("L9: two rounds of 1.1 billion tokens saturate; they are not charged as nothing")
    void sumsSaturate() {
        var plain = new TokenUsage(1_100_000_000, 1_100_000_000);
        assertEquals(Integer.MAX_VALUE, ToolContextBudget.sumTokens(plain, plain).inputTokenCount());

        var metered = UsageNormalizer.normalize(plain, "openai", "gpt-4o", "gpt-4o", CATALOG, true);
        var sum = assertInstanceOf(MeteredTokenUsage.class, MeteredTokenUsage.sum(metered, metered));
        assertEquals(Integer.MAX_VALUE, sum.inputTokenCount());
        assertEquals(Integer.MAX_VALUE, sum.totalTokenCount());
        for (PriceOverride own : List.of(PriceOverride.NONE, PriceOverride.of(1_000.0, 1_000.0))) {
            PricedSpend spend = ModelPriceResolver.price(own, ToolContextBudget.tokenUsageMap(sum), CATALOG);
            assertTrue(spend.usd() > 10_000, spend.toString());
            assertEquals(0, spend.unpricedCalls());
        }
    }
}
