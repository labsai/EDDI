/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.builder;

import ai.labs.eddi.modules.llm.impl.builder.OpenAILanguageModelBuilder.Api;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The OpenAI builder sends the models that call tools only through the
 * Responses API there, on both the synchronous and the streaming path, and
 * leaves everything else on Chat Completions. The wire assertions run
 * langchain4j's real request mapping against {@link RecordingHttpClient}.
 */
@DisplayName("OpenAI Responses API routing")
class OpenAiResponsesApiRoutingTest {

    private static Map<String, String> params(String... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("params() takes key/value pairs, got " + keyValues.length + " arguments");
        }
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    @Test
    @DisplayName("params rejects an odd number of arguments")
    void paramsRejectsOddArguments() {
        assertThrows(IllegalArgumentException.class, () -> params("a", "b", "c"));
    }

    /**
     * One tool-calling turn: a tool on offer, and a history holding a tool call and
     * its result, the shape every agent with tools sends from its second step on.
     */
    private static ChatRequest toolTurn() {
        ToolExecutionRequest call = ToolExecutionRequest.builder().id("call_1").name("lookup").arguments("{\"q\":\"eddi\"}")
                .build();
        return ChatRequest.builder()
                .messages(List.of(SystemMessage.from("You are terse."), UserMessage.from("look it up"), AiMessage.from(call),
                        ToolExecutionResultMessage.from(call, "EDDI is a middleware.")))
                .toolSpecifications(ToolSpecification.builder().name("lookup").description("Looks a thing up")
                        .parameters(JsonObjectSchema.builder().addStringProperty("q").required("q").build()).build())
                .build();
    }

    private static RecordingHttpClient sendSync(Map<String, String> parameters) {
        RecordingHttpClient http = new RecordingHttpClient();
        ChatModel model = new OpenAILanguageModelBuilder().build(parameters, Map.of(), http);
        assertThrows(RuntimeException.class, () -> model.chat(toolTurn()));
        return http;
    }

    private static RecordingHttpClient sendStreaming(Map<String, String> parameters) throws Exception {
        RecordingHttpClient http = new RecordingHttpClient();
        StreamingChatModel model = new OpenAILanguageModelBuilder().buildStreaming(parameters, Map.of(), http);
        CompletableFuture<Void> done = new CompletableFuture<>();
        model.chat(toolTurn(), new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {
            }

            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                done.complete(null);
            }

            @Override
            public void onError(Throwable error) {
                done.complete(null);
            }
        });
        done.get(10, TimeUnit.SECONDS);
        return http;
    }

    private static List<String> inputTypes(JsonNode body) {
        List<String> types = new ArrayList<>();
        for (JsonNode item : body.path("input")) {
            types.add(item.path("type").asText(item.has("role") ? "message" : ""));
        }
        return types;
    }

    @Nested
    @DisplayName("which API a model gets")
    class Resolution {

        @ParameterizedTest(name = "{0} goes to the Responses API")
        @ValueSource(strings = {"gpt-6-astra", "gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-luna", "o1-pro", "o3-pro",
                "gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6-sol", "gpt-6-astra-2026-05-01", "GPT-6.1-Sol", " gpt-6-astra "})
        void responsesOnlyToolModels(String model) {
            assertEquals(Api.RESPONSES, OpenAILanguageModelBuilder.resolveApi(null, model, null));
            assertEquals(Api.RESPONSES, OpenAILanguageModelBuilder.resolveApi("auto", model, "https://api.openai.com/v1"));
        }

        @ParameterizedTest(name = "{0} stays on Chat Completions")
        @ValueSource(strings = {"gpt-6", "gpt-6.1", "gpt-6.2", "gpt-6.2-sol-mini", "gpt-5.5", "gpt-4o", "o3", "o3-pro-max",
                "gpt-6-astra-mini", "my-gpt-6-astra"})
        void everythingElseStays(String model) {
            assertEquals(Api.CHAT_COMPLETIONS, OpenAILanguageModelBuilder.resolveApi(null, model, null));
        }

        @ParameterizedTest(name = "auto on {0} stays on Chat Completions")
        @ValueSource(strings = {"https://openrouter.ai/api/v1", "https://llm.example.com/v1", "http://localhost:8000/v1",
                "https://api.openai.com.evil.example/v1", "not a url"})
        void autoRoutesOnlyOnOpenAisOwnEndpoint(String baseUrl) {
            assertEquals(Api.CHAT_COMPLETIONS, OpenAILanguageModelBuilder.resolveApi("auto", "gpt-6-astra", baseUrl));
        }

        @ParameterizedTest(name = "api={0} on {1}")
        @CsvSource({"chat-completions,gpt-6-astra,CHAT_COMPLETIONS", "CHAT-COMPLETIONS,gpt-6.1-sol,CHAT_COMPLETIONS",
                "chat-completions,gpt-6.2-sol,CHAT_COMPLETIONS", "responses,gpt-4o,RESPONSES", "' responses ',gpt-4o,RESPONSES",
                "bogus,gpt-6-astra,RESPONSES", "bogus,gpt-4o,CHAT_COMPLETIONS", "'',gpt-6-astra,RESPONSES"})
        void explicitChoiceWins(String api, String model, Api expected) {
            assertEquals(expected, OpenAILanguageModelBuilder.resolveApi(api, model, null));
        }

        @Test
        @DisplayName("an explicit responses works on any endpoint")
        void explicitResponsesOnACompatibleEndpoint() {
            assertEquals(Api.RESPONSES, OpenAILanguageModelBuilder.resolveApi("responses", "grok-4.7", "https://api.x.ai/v1"));
        }

        @Test
        @DisplayName("without a model name auto stays on Chat Completions")
        void noModelName() {
            assertEquals(Api.CHAT_COMPLETIONS, OpenAILanguageModelBuilder.resolveApi(null, null, null));
        }

        @Test
        @DisplayName("api is a recognised parameter")
        void recognised() {
            assertTrue(new OpenAILanguageModelBuilder().recognisedParameters().contains(OpenAILanguageModelBuilder.KEY_API));
        }
    }

    @Nested
    @DisplayName("the client that is built")
    class Clients {

        @Test
        void responsesModelGetsTheResponsesClients() {
            var builder = new OpenAILanguageModelBuilder();
            Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-6-astra");
            assertInstanceOf(OpenAiResponsesChatModel.class, builder.build(p, Map.of(), new RecordingHttpClient()));
            assertInstanceOf(OpenAiResponsesStreamingChatModel.class, builder.buildStreaming(p, Map.of(), new RecordingHttpClient()));
        }

        @Test
        void otherModelsKeepTheChatCompletionsClients() {
            var builder = new OpenAILanguageModelBuilder();
            Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-5.5");
            assertInstanceOf(OpenAiChatModel.class, builder.build(p, Map.of(), new RecordingHttpClient()));
            assertInstanceOf(OpenAiStreamingChatModel.class, builder.buildStreaming(p, Map.of(), new RecordingHttpClient()));
        }

        @Test
        void overrideKeepsAResponsesModelOnChatCompletions() {
            var builder = new OpenAILanguageModelBuilder();
            Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-6-astra", "api", "chat-completions");
            assertInstanceOf(OpenAiChatModel.class, builder.build(p, Map.of(), new RecordingHttpClient()));
            assertInstanceOf(OpenAiStreamingChatModel.class, builder.buildStreaming(p, Map.of(), new RecordingHttpClient()));
        }
    }

    @Nested
    @DisplayName("what reaches the wire")
    class Wire {

        private Map<String, String> responsesParams() {
            return params("apiKey", "sk-test", "modelName", "gpt-6-astra", "timeout", "12345", "maxTokens", "900",
                    "maxCompletionTokens", "1000", "reasoningEffort", "high", "verbosity", "low", "serviceTier", "flex",
                    "parallelToolCalls", "false", "store", "true", "safetyIdentifier", "s-1", "promptCacheKey", "cache-1",
                    "promptCacheRetention", "24h", "organizationId", "org-1", "projectId", "proj-1", "customHeaders",
                    "{\"X-Trace\":\"abc\"}", "frequencyPenalty", "0.1", "seed", "42", "stopSequences", "[\"END\"]",
                    "logitBias", "{\"50256\":-100}", "user", "u-1", "metadata", "{\"team\":\"eddi\"}", "customParameters",
                    "{\"foo\":1}");
        }

        private void assertResponsesToolRequest(RecordingHttpClient http) {
            assertEquals("https://api.openai.com/v1/responses", http.request().url());
            JsonNode body = http.body();
            assertEquals("gpt-6-astra", body.path("model").asText());

            // tools in the Responses shape: flat, not nested under "function"
            JsonNode tool = body.path("tools").path(0);
            assertEquals("function", tool.path("type").asText());
            assertEquals("lookup", tool.path("name").asText());
            assertFalse(tool.has("function"), "Chat Completions tool shape sent to the Responses API: " + tool);

            // the history's tool call and its result as Responses input items
            List<String> types = inputTypes(body);
            assertTrue(types.contains("function_call"), "no function_call item in " + body.path("input"));
            assertTrue(types.contains("function_call_output"), "no function_call_output item in " + body.path("input"));
            assertFalse(body.has("messages"), "Chat Completions messages sent to the Responses API");
        }

        private void assertMappedSettings(RecordingHttpClient http) {
            JsonNode body = http.body();
            assertEquals(1000, body.path("max_output_tokens").asInt(), "maxCompletionTokens wins over maxTokens");
            assertEquals("high", body.path("reasoning").path("effort").asText());
            assertEquals("low", body.path("text").path("verbosity").asText());
            assertEquals("flex", body.path("service_tier").asText());
            assertFalse(body.path("parallel_tool_calls").asBoolean(true));
            assertTrue(body.path("store").asBoolean(false));
            assertEquals("reasoning.encrypted_content", body.path("include").path(0).asText(),
                    "stored responses still replay reasoning by hand: " + body);
            assertEquals("s-1", body.path("safety_identifier").asText());
            assertEquals("cache-1", body.path("prompt_cache_key").asText());
            assertEquals("24h", body.path("prompt_cache_retention").asText());
            for (String absent : List.of("frequency_penalty", "seed", "stop", "logit_bias", "user", "metadata", "foo",
                    "max_completion_tokens", "max_tokens")) {
                assertFalse(body.has(absent), absent + " has no Responses field but was sent: " + body);
            }

            assertEquals("Bearer sk-test", http.header("Authorization"));
            assertEquals("org-1", http.header("OpenAI-Organization"));
            assertEquals("proj-1", http.header("OpenAI-Project"));
            assertEquals("abc", http.header("X-Trace"));
            assertEquals(Duration.ofMillis(12345), http.readTimeout());
            assertEquals(Duration.ofMillis(12345), http.connectTimeout());
        }

        @Test
        @DisplayName("a synchronous tool turn for gpt-6-astra goes to /responses")
        void synchronousToolTurn() {
            RecordingHttpClient http = sendSync(responsesParams());
            assertResponsesToolRequest(http);
            assertMappedSettings(http);
            assertFalse(http.body().path("stream").asBoolean(false));
        }

        @Test
        @DisplayName("a streaming tool turn for gpt-6-astra goes to /responses")
        void streamingToolTurn() throws Exception {
            RecordingHttpClient http = sendStreaming(responsesParams());
            assertResponsesToolRequest(http);
            assertMappedSettings(http);
            assertTrue(http.body().path("stream").asBoolean(false));
        }

        @Test
        @DisplayName("an unstored reasoning model asks for encrypted reasoning, sync and streaming")
        void encryptedReasoningWhenNotStored() throws Exception {
            Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-6.1-sol");
            for (RecordingHttpClient http : List.of(sendSync(p), sendStreaming(p))) {
                JsonNode include = http.body().path("include");
                assertEquals(1, include.size(), "include: " + include);
                assertEquals("reasoning.encrypted_content", include.path(0).asText());
            }
        }

        @Test
        @DisplayName("an unset store goes out as false, sync and streaming, so the Responses default never stores")
        void storeDefaultsToFalseOnTheWire() throws Exception {
            Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-6.1-sol");
            for (RecordingHttpClient http : List.of(sendSync(p), sendStreaming(p))) {
                assertTrue(http.body().has("store"), "store missing: " + http.body());
                assertFalse(http.body().path("store").asBoolean(true), "store: " + http.body());
            }
        }

        @Test
        @DisplayName("a non-reasoning model on the Responses API asks for no reasoning")
        void noEncryptedReasoningForOtherModels() {
            RecordingHttpClient http = sendSync(params("apiKey", "sk-test", "modelName", "gpt-4o", "api", "responses"));
            assertFalse(http.body().has("include"), "include sent for gpt-4o: " + http.body());
        }

        @ParameterizedTest(name = "include for {0}")
        @CsvSource(value = {"gpt-6-astra,true", "o3-pro,true", "gpt-5.5,true", "gpt-4o,false", "grok-4.7,false", ",false"})
        void includeRule(String model, boolean expected) {
            assertEquals(expected ? List.of("reasoning.encrypted_content") : null,
                    OpenAILanguageModelBuilder.reasoningInclude(model));
        }

        @Test
        @DisplayName("maxTokens becomes max_output_tokens without maxCompletionTokens")
        void maxTokensFallback() {
            RecordingHttpClient http = sendSync(params("apiKey", "sk-test", "modelName", "gpt-6.1-sol", "maxTokens", "900"));
            assertEquals(900, http.body().path("max_output_tokens").asInt());
        }

        @Test
        @DisplayName("json response format and returnThinking map to their Responses fields")
        void jsonAndThinking() {
            RecordingHttpClient http = sendSync(
                    params("apiKey", "sk-test", "modelName", "gpt-6.1-sol", "responseFormat", "json", "returnThinking", "true"));
            JsonNode body = http.body();
            assertEquals("json_object", body.path("text").path("format").path("type").asText());
            assertEquals("auto", body.path("reasoning").path("summary").asText());
        }

        @Test
        @DisplayName("without a timeout the Chat Completions client defaults apply")
        void defaultTimeouts() {
            RecordingHttpClient http = sendSync(params("apiKey", "sk-test", "modelName", "gpt-6.1-sol"));
            assertEquals(Duration.ofSeconds(15), http.connectTimeout());
            assertEquals(Duration.ofSeconds(60), http.readTimeout());
        }

        @Test
        @DisplayName("a configured baseUrl is used for the Responses endpoint")
        void customBaseUrl() {
            RecordingHttpClient http = sendSync(params("apiKey", "sk-test", "modelName", "gpt-4o", "api", "responses", "baseUrl",
                    "https://llm.example.com/v1"));
            assertEquals("https://llm.example.com/v1/responses", http.request().url());
        }

        @Test
        @DisplayName("a trailing slash on the baseUrl does not double the slash before /responses")
        void trailingSlashBaseUrl() throws Exception {
            for (String base : List.of("https://llm.example.com/v1/", "https://llm.example.com/v1//")) {
                Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-4o", "api", "responses", "baseUrl", base);
                assertEquals("https://llm.example.com/v1/responses", sendSync(p).request().url());
                assertEquals("https://llm.example.com/v1/responses", sendStreaming(p).request().url());
            }
        }

        @Test
        @DisplayName("a model left on Chat Completions still goes to /chat/completions")
        void chatCompletionsUnchanged() throws Exception {
            Map<String, String> p = params("apiKey", "sk-test", "modelName", "gpt-5.5");
            RecordingHttpClient sync = sendSync(p);
            assertEquals("https://api.openai.com/v1/chat/completions", sync.request().url());
            assertEquals("function", sync.body().path("tools").path(0).path("type").asText());
            assertEquals("lookup", sync.body().path("tools").path(0).path("function").path("name").asText());
            assertEquals("https://api.openai.com/v1/chat/completions", sendStreaming(p).request().url());
        }
    }

    @Nested
    @DisplayName("settings the Responses API cannot take")
    class Unsupported {

        @Test
        void listsWhatIsSetAndHasNoField() {
            Map<String, String> p = params("frequencyPenalty", "0.1", "seed", "42", "customParameters", "{\"x\":1}",
                    "sendThinking", "false", "temperature", "0.3");
            assertEquals(List.of("frequencyPenalty", "seed", "customParameters"),
                    OpenAILanguageModelBuilder.responsesUnsupported(p, Map.of()));
        }

        @Test
        void sendThinkingCountsOnlyWhenOn() {
            assertEquals(List.of("sendThinking"),
                    OpenAILanguageModelBuilder.responsesUnsupported(params("sendThinking", "true"), Map.of()));
        }

        @Test
        void providerBodyParametersCount() {
            assertEquals(List.of("customParameters"),
                    OpenAILanguageModelBuilder.responsesUnsupported(params(), Map.of("reasoning", Map.of("effort", "low"))));
        }

        @Test
        void nothingSetNothingListed() {
            assertTrue(OpenAILanguageModelBuilder.responsesUnsupported(params("temperature", "0.2"), null).isEmpty());
        }
    }
}
