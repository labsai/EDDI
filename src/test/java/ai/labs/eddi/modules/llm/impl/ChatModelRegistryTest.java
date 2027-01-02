/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretReference;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import jakarta.inject.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;
import static dev.langchain4j.data.message.AiMessage.aiMessage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link ChatModelRegistry} — both sync and streaming model caching.
 */
class ChatModelRegistryTest {

    private ChatModelRegistry registry;
    /**
     * Registry whose builder returns a UNIQUE instance per build() call — without
     * that, assertNotSame cannot distinguish a cache hit from a rebuild.
     */
    private ChatModelRegistry uniqueRegistry;
    private ChatModel mockSyncModel;
    private StreamingChatModel mockStreamingModel;
    private final AtomicReference<Map<String, String>> lastBuildParams = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> lastBuildStreamingParams = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        lastBuildParams.set(null);
        lastBuildStreamingParams.set(null);
        mockSyncModel = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest chatRequest) {
                return ChatResponse.builder().aiMessage(aiMessage("ok")).build();
            }
        };
        mockStreamingModel = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                // no-op for test
            }
        };

        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        builders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                parseTimeoutLikeARealProvider(parameters);
                lastBuildParams.set(new HashMap<>(parameters));
                return mockSyncModel;
            }

            @Override
            public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                parseTimeoutLikeARealProvider(parameters);
                lastBuildStreamingParams.set(new HashMap<>(parameters));
                return mockStreamingModel;
            }
        });
        builders.put("unsupported", () -> new ApiKeyLanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                return mockSyncModel;
            }
            // Uses default buildStreaming — throws UnsupportedOperationException
        });

        // Create pass-through mocks
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> resolvingVault(inv.getArgument(0)));
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        registry = new ChatModelRegistry(builders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));

        Map<String, Provider<ILanguageModelBuilder>> uniqueBuilders = new HashMap<>();
        uniqueBuilders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                parseTimeoutLikeARealProvider(parameters);
                return new ChatModel() {
                    @Override
                    public ChatResponse doChat(ChatRequest chatRequest) {
                        return ChatResponse.builder().aiMessage(aiMessage("ok")).build();
                    }
                };
            }

            @Override
            public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                parseTimeoutLikeARealProvider(parameters);
                return new StreamingChatModel() {
                    @Override
                    public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                    }
                };
            }
        });
        uniqueRegistry = new ChatModelRegistry(uniqueBuilders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));
    }

    /**
     * Reproduces, verbatim, what every shipped provider builder does with
     * {@code timeout} — an {@code isNullOrEmpty} guard (which does <em>not</em>
     * trim) followed by an unguarded parse:
     *
     * <pre>
     * if (!isNullOrEmpty(parameters.get(KEY_TIMEOUT))) {
     *     builder.timeout(Duration.ofMillis(Long.parseLong(parameters.get(KEY_TIMEOUT))));
     * }
     * </pre>
     *
     * The real builders cannot be used here: constructing one opens a loopback
     * socket, which is unavailable in the unit-test sandbox (see
     * {@code LanguageModelBuildersTest}). Mirroring the expression keeps these
     * tests honest about what an unnormalised value would actually do at build
     * time.
     * <p>
     * The {@code Long.parseLong} is deliberately left unguarded and MUST stay that
     * way: catching {@link NumberFormatException} here would make the helper
     * tolerate values the real builders reject, so a regression in the registry's
     * timeout normalisation would silently slip past the {@code C3} tests below
     * instead of surfacing as the very {@code build()}-time crash those tests guard
     * against. A static-analysis note asking to wrap this parse in a try/catch is a
     * false positive for exactly that reason.
     */
    private static void parseTimeoutLikeARealProvider(Map<String, String> parameters) {
        if (!isNullOrEmpty(parameters.get("timeout"))) {
            Duration.ofMillis(Long.parseLong(parameters.get("timeout")));
        }
    }

    /**
     * A working vault: every {@code ${vault:...}} value resolves to a stand-in
     * secret. ChatModelRegistry refuses to build a model from a reference that
     * survived resolution, so a resolver stub that returns its argument unchanged
     * now models a vault that cannot find the key — not a pass-through.
     */
    private static Map<String, String> resolvingVault(Map<String, String> params) {
        if (params == null) {
            return null;
        }
        var resolved = new HashMap<>(params);
        resolved.replaceAll((key, value) -> value != null && value.contains("${vault:") ? "resolved-secret" : value);
        return resolved;
    }

    /**
     * A registry wired with pass-through secret/global resolvers and
     * caller-supplied builders. Used by tests that need a builder with custom
     * behaviour — e.g. one that triggers an invalidation from inside
     * {@code build()} to race the publish.
     */
    private static ChatModelRegistry passThroughRegistry(Map<String, Provider<ILanguageModelBuilder>> builders) {
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> resolvingVault(inv.getArgument(0)));
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ChatModelRegistry(builders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));
    }

    @Nested
    @DisplayName("Sync model tests")
    class SyncTests {

        @Test
        @DisplayName("getOrCreate creates model for valid type")
        void getOrCreate_validType_createsModel() throws Exception {
            ChatModel model = registry.getOrCreate("openai", Map.of("apiKey", "test"), SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
            assertInstanceOf(ObservableChatModel.class, model);
        }

        @Test
        @DisplayName("getOrCreate caches models by type+params")
        void getOrCreate_sameParams_returnsCached() throws Exception {
            var params = Map.of("apiKey", "test");
            ChatModel first = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            ChatModel second = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertSame(first, second);
        }

        @Test
        @DisplayName("getOrCreate throws for unknown type")
        void getOrCreate_unknownType_throwsException() {
            assertThrows(ChatModelRegistry.UnsupportedLlmTaskException.class,
                    () -> registry.getOrCreate("unknown", Map.of(), SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("getOrCreate filters non-model params from cache key")
        void getOrCreate_filtersSystemMessage() throws Exception {
            var params1 = new HashMap<String, String>();
            params1.put("apiKey", "test");
            params1.put("systemMessage", "be helpful");

            var params2 = new HashMap<String, String>();
            params2.put("apiKey", "test");
            params2.put("systemMessage", "be different");

            ChatModel first = registry.getOrCreate("openai", params1, SecretAccess.outsideAgentGrants("test"));
            ChatModel second = registry.getOrCreate("openai", params2, SecretAccess.outsideAgentGrants("test"));
            assertSame(first, second);
        }
    }

    @Nested
    @DisplayName("Streaming model tests")
    class StreamingTests {

        @Test
        @DisplayName("getOrCreateStreaming creates streaming model for supported type")
        void getOrCreateStreaming_supportedType_createsModel() throws Exception {
            StreamingChatModel model = registry.getOrCreateStreaming("openai", Map.of("apiKey", "test"), SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
            assertInstanceOf(ObservableStreamingChatModel.class, model);
        }

        @Test
        @DisplayName("getOrCreateStreaming caches streaming models")
        void getOrCreateStreaming_sameParams_returnsCached() throws Exception {
            var params = Map.of("apiKey", "test");
            StreamingChatModel first = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            StreamingChatModel second = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertSame(first, second);
        }

        @Test
        @DisplayName("getOrCreateStreaming returns null for unsupported builder")
        void getOrCreateStreaming_unsupportedBuilder_returnsNull() throws Exception {
            StreamingChatModel model = registry.getOrCreateStreaming("unsupported", Map.of(), SecretAccess.outsideAgentGrants("test"));
            assertNull(model);
        }

        @Test
        @DisplayName("getOrCreateStreaming throws for unknown type")
        void getOrCreateStreaming_unknownType_throwsException() {
            assertThrows(ChatModelRegistry.UnsupportedLlmTaskException.class,
                    () -> registry.getOrCreateStreaming("unknown", Map.of(), SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("Streaming and sync caches are independent")
        void getOrCreate_streamingAndSyncAreIndependent() throws Exception {
            var params = Map.of("apiKey", "test");
            ChatModel syncModel = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            StreamingChatModel streamingModel = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertNotNull(syncModel);
            assertNotNull(streamingModel);
            assertNotSame(syncModel, streamingModel);
        }
    }

    @Nested
    @DisplayName("Observability wrapping tests")
    class ObservabilityTests {

        @Test
        @DisplayName("getOrCreate wraps model when timeout param is present")
        void getOrCreate_withTimeout_wrapsWithObservable() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "5000");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
            assertInstanceOf(ObservableChatModel.class, model, "Model should be wrapped with ObservableChatModel when timeout is set");
        }

        @Test
        @DisplayName("getOrCreate wraps model when logRequests param is present")
        void getOrCreate_withLogRequests_wrapsWithObservable() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("logRequests", "true");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertInstanceOf(ObservableChatModel.class, model);
        }

        @Test
        @DisplayName("getOrCreate wraps model when logResponses param is present")
        void getOrCreate_withLogResponses_wrapsWithObservable() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("logResponses", "true");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertInstanceOf(ObservableChatModel.class, model);
        }

        /**
         * Every model is wrapped now, including one with no observability parameters.
         * That used to return the bare model, which is precisely why the default
         * single-model path had no LLM span and no LLM meters: there was no decorator
         * to attach a {@code ChatModelListener} to.
         */
        @Test
        @DisplayName("getOrCreate wraps even with no observability params, so telemetry has a hook")
        void getOrCreate_noObservabilityParams_stillWraps() throws Exception {
            ChatModel model = registry.getOrCreate("openai", Map.of("apiKey", "test"), SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
            assertInstanceOf(ObservableChatModel.class, model,
                    "an unwrapped model has nowhere to hang the telemetry listener");
            assertNotSame(mockSyncModel, model);
        }

        @Test
        @DisplayName("timeout reaches the builder; the logging flags deliberately do not")
        void getOrCreate_observabilityParamsReachBuilder() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "5000");
            params.put("logRequests", "true");
            params.put("logResponses", "true");

            registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            var seen = lastBuildParams.get();
            assertNotNull(seen, "builder should have been invoked");
            assertEquals("5000", seen.get("timeout"), "timeout must reach the provider builder, not be filtered away");
            assertFalse(seen.containsKey("logRequests"),
                    "logRequests must NOT reach the provider builder — it installs langchain4j's untruncated body logger");
            assertFalse(seen.containsKey("logResponses"),
                    "logResponses must NOT reach the provider builder — it installs langchain4j's untruncated body logger");
        }
    }

    /**
     * C4: {@code logRequests}/{@code logResponses} still shape model identity, but
     * they no longer reach the provider builders. langchain4j's
     * {@code LoggingHttpClient} writes whole request and response bodies to the
     * application log at INFO with no truncation, i.e. full prompts, full
     * conversation history and full model output. EDDI's own
     * {@link ObservableChatModel}/{@link ObservableStreamingChatModel} honour both
     * flags and truncate to 200/500 chars, so they remain the single logging path.
     */
    @Nested
    @DisplayName("Logging flags never reach the provider builders (C4)")
    class ProviderLoggingTests {

        @Test
        @DisplayName("logging flags are stripped from the sync builder input but still wrap the model")
        void getOrCreate_loggingFlagsStrippedFromBuilder() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("logRequests", "true");
            params.put("logResponses", "true");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            var seen = lastBuildParams.get();
            assertNotNull(seen);
            assertFalse(seen.containsKey("logRequests"), "logRequests must not be handed to the provider builder");
            assertFalse(seen.containsKey("logResponses"), "logResponses must not be handed to the provider builder");
            assertInstanceOf(ObservableChatModel.class, model, "The flags must still be honoured by EDDI's truncating decorator");
        }

        @Test
        @DisplayName("logRequestsAndResponses is one of them: not handed to either builder, honoured as both flags by EDDI's decorator")
        void combinedFlagBehavesTheSame() throws Exception {
            Map<String, String> params = Map.of("apiKey", "test", "logRequestsAndResponses", "true");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertFalse(lastBuildParams.get().containsKey("logRequestsAndResponses"));
            assertFalse(lastBuildStreamingParams.get().containsKey("logRequestsAndResponses"));
            assertTrue(assertInstanceOf(ObservableChatModel.class, model).logsRequests());
        }

        @Test
        @DisplayName("logging flags are stripped from the streaming builder input but still wrap the model")
        void getOrCreateStreaming_loggingFlagsStrippedFromBuilder() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("logRequests", "true");
            params.put("logResponses", "true");

            StreamingChatModel model = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            var seen = lastBuildStreamingParams.get();
            assertNotNull(seen);
            assertFalse(seen.containsKey("logRequests"), "logRequests must not be handed to the streaming provider builder");
            assertFalse(seen.containsKey("logResponses"), "logResponses must not be handed to the streaming provider builder");
            assertInstanceOf(ObservableStreamingChatModel.class, model, "The flags must still be honoured by EDDI's truncating decorator");
        }

        @Test
        @DisplayName("a ${vars:...} logging flag is honoured as its expanded value, the value the cache key uses (#1179)")
        void loggingFlags_variableReference_wrapperHonoursExpandedValue() throws Exception {
            GlobalVariableResolver vars = mock(GlobalVariableResolver.class);
            when(vars.resolveAll(any())).thenAnswer(inv -> {
                Map<String, String> in = inv.getArgument(0);
                var out = new HashMap<>(in);
                out.replaceAll((k, v) -> "${vars:logging}".equals(v) ? "true" : v);
                return out;
            });
            SecretResolver secrets = mock(SecretResolver.class);
            when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> resolvingVault(inv.getArgument(0)));
            Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
            builders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
                @Override
                public ChatModel build(Map<String, String> parameters) {
                    return mock(ChatModel.class);
                }

                @Override
                public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                    return mock(StreamingChatModel.class);
                }
            });
            var varsRegistry = new ChatModelRegistry(builders, vars, secrets, null, mock(VaultHostAllowlist.class));

            var viaVariable = new HashMap<String, String>();
            viaVariable.put("apiKey", "test");
            viaVariable.put("logRequests", "${vars:logging}");
            viaVariable.put("logResponses", "${vars:logging}");
            var literal = new HashMap<String, String>();
            literal.put("apiKey", "test");
            literal.put("logRequests", "true");
            literal.put("logResponses", "true");

            // Built from the variable first, then shared with the literal configuration.
            var sync = (ObservableChatModel) varsRegistry.getOrCreate("openai", viaVariable, SecretAccess.outsideAgentGrants("test"));
            assertSame(sync, varsRegistry.getOrCreate("openai", literal, SecretAccess.outsideAgentGrants("test")));
            assertTrue(sync.logsRequests(), "the sync wrapper must log requests as the expanded flag says");
            assertTrue(sync.logsResponses(), "the sync wrapper must log responses as the expanded flag says");

            var streaming = (ObservableStreamingChatModel) varsRegistry.getOrCreateStreaming("openai", viaVariable,
                    SecretAccess.outsideAgentGrants("test"));
            assertSame(streaming, varsRegistry.getOrCreateStreaming("openai", literal, SecretAccess.outsideAgentGrants("test")));
            assertTrue(streaming.logsRequests(), "the streaming wrapper must log requests as the expanded flag says");
            assertTrue(streaming.logsResponses(), "the streaming wrapper must log responses as the expanded flag says");
        }

        @Test
        @DisplayName("stripping them from the builder input does not remove them from the cache key")
        void loggingFlags_stillPartOfCacheKey() throws Exception {
            var quiet = new HashMap<String, String>();
            quiet.put("apiKey", "test");
            quiet.put("logRequests", "false");
            quiet.put("logResponses", "false");

            var loud = new HashMap<String, String>();
            loud.put("apiKey", "test");
            loud.put("logRequests", "true");
            loud.put("logResponses", "true");

            assertNotSame(uniqueRegistry.getOrCreate("openai", quiet, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreate("openai", loud, SecretAccess.outsideAgentGrants("test")),
                    "D11's cache-key correctness must survive: the flags still change which model instance a task gets");
            assertNotSame(uniqueRegistry.getOrCreateStreaming("openai", quiet, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreateStreaming("openai", loud, SecretAccess.outsideAgentGrants("test")),
                    "Same on the streaming path");
        }
    }

    /**
     * C3: {@code timeout} now flows into the provider builders, each of which
     * parses it with an unguarded {@code Long.parseLong}. Values that the previous
     * sole consumer ({@link ObservableChatModel#wrapIfNeeded}) tolerated — blank,
     * non-numeric, zero — would abort {@code build()} on every turn of an agent
     * whose stored config carries one. Normalising at the registry boundary keeps
     * those configs working without a migration.
     */
    @Nested
    @DisplayName("Stored timeout values are normalised before they reach a builder (C3)")
    class TimeoutNormalisationTests {

        @Test
        @DisplayName("a blank timeout still builds a model instead of throwing")
        void getOrCreate_blankTimeout_stillBuilds() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", " ");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertInstanceOf(ObservableChatModel.class, model);
            assertFalse(lastBuildParams.get().containsKey("timeout"), "An unusable timeout must be dropped, not forwarded");
        }

        @Test
        @DisplayName("a non-numeric timeout such as \"30s\" still builds a model")
        void getOrCreate_nonNumericTimeout_stillBuilds() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "30s");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertInstanceOf(ObservableChatModel.class, model);
            assertFalse(lastBuildParams.get().containsKey("timeout"));
        }

        @Test
        @DisplayName("a zero timeout (\"unlimited\") still builds a model and adds no bound")
        void getOrCreate_zeroTimeout_stillBuilds() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "0");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertInstanceOf(ObservableChatModel.class, model);
            assertFalse(lastBuildParams.get().containsKey("timeout"));
        }

        @Test
        @DisplayName("a blank timeout still builds a streaming model")
        void getOrCreateStreaming_blankTimeout_stillBuilds() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "");

            StreamingChatModel model = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertInstanceOf(ObservableStreamingChatModel.class, model);
            assertFalse(lastBuildStreamingParams.get().containsKey("timeout"));
        }

        @Test
        @DisplayName("a valid timeout still reaches the builder and still differentiates the cache key")
        void getOrCreate_validTimeout_survivesNormalisation() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "5000");

            ChatModel model = registry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertEquals("5000", lastBuildParams.get().get("timeout"), "A usable timeout must still configure the provider");
            assertInstanceOf(ObservableChatModel.class, model, "and must still be honoured by the decorator");

            var other = new HashMap<String, String>();
            other.put("apiKey", "test");
            other.put("timeout", "9000");
            assertNotSame(uniqueRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreate("openai", other, SecretAccess.outsideAgentGrants("test")),
                    "Normalisation must not collapse two genuinely different timeouts into one cached model");
        }

        @Test
        @DisplayName("whitespace around a valid timeout collapses to a single cached model")
        void getOrCreate_paddedTimeout_isTheSameModel() throws Exception {
            var padded = new HashMap<String, String>();
            padded.put("apiKey", "test");
            padded.put("timeout", " 5000 ");

            var plain = new HashMap<String, String>();
            plain.put("apiKey", "test");
            plain.put("timeout", "5000");

            assertSame(uniqueRegistry.getOrCreate("openai", padded, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreate("openai", plain, SecretAccess.outsideAgentGrants("test")),
                    "' 5000 ' and '5000' are the same timeout and must share one model instance");

            registry.getOrCreate("openai", padded, SecretAccess.outsideAgentGrants("test"));
            assertEquals("5000", lastBuildParams.get().get("timeout"), "The builder must receive the trimmed value it can parse");
        }

        @Test
        @DisplayName("an unusable timeout and no timeout at all are the same cached model")
        void getOrCreate_unusableTimeout_sharesTheTimeoutFreeModel() throws Exception {
            var unusable = new HashMap<String, String>();
            unusable.put("apiKey", "test");
            unusable.put("timeout", "not-a-number");

            var none = new HashMap<String, String>();
            none.put("apiKey", "test");

            assertSame(uniqueRegistry.getOrCreate("openai", unusable, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreate("openai", none, SecretAccess.outsideAgentGrants("test")),
                    "A dropped timeout must produce exactly the timeout-free model, not a second identical one");
        }
    }

    /**
     * C1: the caches are cleared from other threads — {@code invalidateForSecret}
     * on DEK/KEK rotation and the global-variable listener on any variable edit. A
     * {@code containsKey} check followed by a {@code get} could therefore return
     * {@code null}, which callers hand straight to {@code chat(...)}. The lookup
     * must be a single {@code get}.
     */
    @Nested
    @DisplayName("A concurrent cache clear never yields a null model (C1)")
    class ConcurrentInvalidationTests {

        @Test
        @DisplayName("a clear landing between check and act rebuilds instead of returning null (sync)")
        void getOrCreate_clearRacingTheLookup_neverReturnsNull() throws Exception {
            var racingCache = new ClearOnContainsKeyMap<Object, Object>();
            installCache(uniqueRegistry, "modelCache", racingCache);

            var params = Map.of("apiKey", "test");
            assertNotNull(uniqueRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test")), "first call must construct a model");

            ChatModel second = uniqueRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertNotNull(second, "A cache clear racing the lookup must fall through to construction, never hand null to the caller");
            assertEquals(0, racingCache.containsKeyCalls.get(),
                    "The lookup must be a single get(); containsKey() followed by get() is the check-then-act that returns null");
        }

        @Test
        @DisplayName("a clear landing between check and act rebuilds instead of returning null (streaming)")
        void getOrCreateStreaming_clearRacingTheLookup_neverReturnsNull() throws Exception {
            var racingCache = new ClearOnContainsKeyMap<Object, Object>();
            installCache(uniqueRegistry, "streamingModelCache", racingCache);

            var params = Map.of("apiKey", "test");
            assertNotNull(uniqueRegistry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test")),
                    "first call must construct a model");

            StreamingChatModel second = uniqueRegistry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertNotNull(second, "A null here is indistinguishable from 'this provider cannot stream'");
            assertEquals(0, racingCache.containsKeyCalls.get(), "The streaming lookup must be a single get() too");
        }

        private void installCache(ChatModelRegistry target, String fieldName, Map<?, ?> replacement) throws Exception {
            Field field = ChatModelRegistry.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, replacement);
        }
    }

    /**
     * Cache map that makes the invalidation race deterministic: every
     * {@code containsKey} answers truthfully and then clears the map, i.e. exactly
     * the interleaving where {@code invalidateForSecret(null)} or the
     * global-variable listener lands between the check and the following
     * {@code get}. A single-{@code get} lookup never calls {@code containsKey} at
     * all, so the clear never happens.
     */
    private static final class ClearOnContainsKeyMap<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;

        private final transient AtomicInteger containsKeyCalls = new AtomicInteger();

        @Override
        public boolean containsKey(Object key) {
            containsKeyCalls.incrementAndGet();
            boolean present = super.containsKey(key);
            super.clear();
            return present;
        }
    }

    /**
     * D11 regression: {@code timeout}/{@code logRequests}/{@code logResponses}
     * shape the constructed model, so they must be part of the model cache key.
     * While they were stripped from the key, which model a task received depended
     * on which task happened to be constructed first — a task configured with a
     * timeout silently got a timeout-free model built for a different task.
     */
    @Nested
    @DisplayName("Observability params are part of the model identity (D11)")
    class ObservabilityCacheKeyTests {

        @Test
        @DisplayName("two tasks differing only in timeout get different sync models")
        void getOrCreate_differentTimeout_differentInstances() throws Exception {
            var slow = new HashMap<String, String>();
            slow.put("apiKey", "test");
            slow.put("timeout", "60000");

            var fast = new HashMap<String, String>();
            fast.put("apiKey", "test");
            fast.put("timeout", "1000");

            ChatModel slowModel = uniqueRegistry.getOrCreate("openai", slow, SecretAccess.outsideAgentGrants("test"));
            ChatModel fastModel = uniqueRegistry.getOrCreate("openai", fast, SecretAccess.outsideAgentGrants("test"));

            assertNotSame(slowModel, fastModel, "A different timeout must produce a different model instance");
            assertSame(slowModel, uniqueRegistry.getOrCreate("openai", slow, SecretAccess.outsideAgentGrants("test")),
                    "Identical params must still hit the cache");
        }

        @Test
        @DisplayName("a task with a timeout is not served an unwrapped model built without one")
        void getOrCreate_timeoutlessFirst_doesNotPoisonTimeoutTask() throws Exception {
            var noTimeout = new HashMap<String, String>();
            noTimeout.put("apiKey", "test");

            var withTimeout = new HashMap<String, String>();
            withTimeout.put("apiKey", "test");
            withTimeout.put("timeout", "5000");

            // Construction order is the trigger: the timeout-free task is built first.
            ChatModel unwrapped = uniqueRegistry.getOrCreate("openai", noTimeout, SecretAccess.outsideAgentGrants("test"));
            ChatModel wrapped = uniqueRegistry.getOrCreate("openai", withTimeout, SecretAccess.outsideAgentGrants("test"));

            assertNotSame(unwrapped, wrapped, "The timeout task must not be served the cached timeout-free model");
            assertInstanceOf(ObservableChatModel.class, wrapped, "The timeout task must get a model that actually carries the timeout");
        }

        @Test
        @DisplayName("two tasks differing only in logRequests get different sync models")
        void getOrCreate_differentLogRequests_differentInstances() throws Exception {
            var quiet = new HashMap<String, String>();
            quiet.put("apiKey", "test");
            quiet.put("logRequests", "false");

            var loud = new HashMap<String, String>();
            loud.put("apiKey", "test");
            loud.put("logRequests", "true");

            assertNotSame(uniqueRegistry.getOrCreate("openai", quiet, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreate("openai", loud, SecretAccess.outsideAgentGrants("test")),
                    "A different logRequests must produce a different model instance");
        }

        @Test
        @DisplayName("two tasks differing only in logResponses get different sync models")
        void getOrCreate_differentLogResponses_differentInstances() throws Exception {
            var quiet = new HashMap<String, String>();
            quiet.put("apiKey", "test");
            quiet.put("logResponses", "false");

            var loud = new HashMap<String, String>();
            loud.put("apiKey", "test");
            loud.put("logResponses", "true");

            assertNotSame(uniqueRegistry.getOrCreate("openai", quiet, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreate("openai", loud, SecretAccess.outsideAgentGrants("test")),
                    "A different logResponses must produce a different model instance");
        }

        @Test
        @DisplayName("two streaming tasks differing only in timeout get different models")
        void getOrCreateStreaming_differentTimeout_differentInstances() throws Exception {
            var slow = new HashMap<String, String>();
            slow.put("apiKey", "test");
            slow.put("timeout", "60000");

            var fast = new HashMap<String, String>();
            fast.put("apiKey", "test");
            fast.put("timeout", "1000");

            assertNotSame(uniqueRegistry.getOrCreateStreaming("openai", slow, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreateStreaming("openai", fast, SecretAccess.outsideAgentGrants("test")),
                    "A different timeout must produce a different streaming model instance");
        }

        @Test
        @DisplayName("two streaming tasks differing only in logResponses get different models")
        void getOrCreateStreaming_differentLogResponses_differentInstances() throws Exception {
            var quiet = new HashMap<String, String>();
            quiet.put("apiKey", "test");
            quiet.put("logResponses", "false");

            var loud = new HashMap<String, String>();
            loud.put("apiKey", "test");
            loud.put("logResponses", "true");

            assertNotSame(uniqueRegistry.getOrCreateStreaming("openai", quiet, SecretAccess.outsideAgentGrants("test")),
                    uniqueRegistry.getOrCreateStreaming("openai", loud, SecretAccess.outsideAgentGrants("test")),
                    "A different logResponses must produce a different streaming model instance");
        }

        @Test
        @DisplayName("a streaming task with a timeout gets a model that actually carries it")
        void getOrCreateStreaming_timeoutReachesBuilder() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("timeout", "7500");

            StreamingChatModel model = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertNotNull(model);
            var seen = lastBuildStreamingParams.get();
            assertNotNull(seen, "streaming builder should have been invoked");
            assertEquals("7500", seen.get("timeout"),
                    "timeout must reach the streaming builder — it is the provider's streaming request timeout");
        }

        @Test
        @DisplayName("a streaming task with logResponses is wrapped for uniform logging")
        void getOrCreateStreaming_logResponses_wraps() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "test");
            params.put("logResponses", "true");

            StreamingChatModel model = registry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));

            assertInstanceOf(ObservableStreamingChatModel.class, model,
                    "logResponses must be honoured on the streaming path, not silently discarded");
        }

        /** As on the sync path: always wrapped, so telemetry always has a hook. */
        @Test
        @DisplayName("a streaming task without logging flags is wrapped too")
        void getOrCreateStreaming_noLogging_stillWraps() throws Exception {
            StreamingChatModel model = registry.getOrCreateStreaming("openai", Map.of("apiKey", "test"), SecretAccess.outsideAgentGrants("test"));
            assertInstanceOf(ObservableStreamingChatModel.class, model);
            assertNotSame(mockStreamingModel, model);
        }
    }

    /**
     * The parameter map is the cache key and {@code LlmTask} resolves its Qute
     * templates before calling in here, so a task configured with
     * {@code "modelName": "{properties.preferredModel}"} produces a distinct key —
     * and a distinct model plus HTTP client — per conversation-derived value. On
     * the plain {@code ConcurrentHashMap}s this class used to hold, that grew
     * without limit for the lifetime of the process.
     */
    @Nested
    @DisplayName("Caches are bounded (F2)")
    class BoundedCacheTests {

        @Test
        @DisplayName("many distinct templated model names do not grow the cache without limit")
        void manyDistinctModelNames_cacheStaysBounded() throws Exception {
            int distinctValues = ChatModelRegistry.MAX_CACHED_MODELS * 3;
            for (int i = 0; i < distinctValues; i++) {
                var params = new HashMap<String, String>();
                params.put("apiKey", "test");
                // What a resolved "{properties.preferredModel}" looks like by the time it
                // reaches the registry: one distinct value per conversation.
                params.put("modelName", "tuned-model-" + i);
                uniqueRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
                uniqueRegistry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            }

            int[] counts = uniqueRegistry.cachedModelCounts();
            assertTrue(counts[0] <= ChatModelRegistry.MAX_CACHED_MODELS,
                    "sync cache held " + counts[0] + " entries after " + distinctValues
                            + " distinct model names; the bound is " + ChatModelRegistry.MAX_CACHED_MODELS);
            assertTrue(counts[1] <= ChatModelRegistry.MAX_CACHED_MODELS,
                    "streaming cache held " + counts[1] + " entries after " + distinctValues
                            + " distinct model names; the bound is " + ChatModelRegistry.MAX_CACHED_MODELS);
        }

        @Test
        @DisplayName("bounding does not break plain caching of a repeated config")
        void repeatedConfigStillHitsTheCache() throws Exception {
            var params = Map.of("apiKey", "test", "modelName", "gpt-4o");
            ChatModel first = uniqueRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertSame(first, uniqueRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test")),
                    "a bounded cache is still a cache");
        }
    }

    @Nested
    @DisplayName("Secret invalidation tests")
    class InvalidationTests {

        private ChatModelRegistry invalidationRegistry;

        /**
         * Build a registry whose builder produces UNIQUE ChatModel instances per
         * build() call. This is essential — if the builder returns the same instance,
         * assertSame can never distinguish a cache hit from a rebuild.
         */
        @BeforeEach
        void setUpUniqueBuilder() {
            Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
            builders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
                @Override
                public ChatModel build(Map<String, String> parameters) {
                    return new ChatModel() {
                        @Override
                        public ChatResponse doChat(ChatRequest chatRequest) {
                            return ChatResponse.builder().aiMessage(aiMessage("ok")).build();
                        }
                    };
                }

                @Override
                public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                    return new StreamingChatModel() {
                        @Override
                        public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                        }
                    };
                }
            });

            SecretResolver secretResolver = mock(SecretResolver.class);
            when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> resolvingVault(inv.getArgument(0)));
            GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
            when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
            invalidationRegistry = new ChatModelRegistry(builders, globalVariableResolver, secretResolver, null, mock(VaultHostAllowlist.class));
        }

        @Test
        @DisplayName("invalidateForSecret evicts only models using the changed secret")
        void invalidateForSecret_evictsOnlyMatching() throws Exception {
            var targetParams = new HashMap<String, String>();
            targetParams.put("apiKey", "${vault:openai-key}");
            ChatModel targetModel = invalidationRegistry.getOrCreate("openai", targetParams, SecretAccess.outsideAgentGrants("test"));

            var otherParams = new HashMap<String, String>();
            otherParams.put("apiKey", "${vault:anthropic-key}");
            ChatModel otherModel = invalidationRegistry.getOrCreate("openai", otherParams, SecretAccess.outsideAgentGrants("test"));

            // Invalidate only the openai secret
            invalidationRegistry.invalidateForSecret(new SecretReference("default", "openai-key"));

            // Target model should be evicted (new instance on rebuild)
            ChatModel rebuilt = invalidationRegistry.getOrCreate("openai", targetParams, SecretAccess.outsideAgentGrants("test"));
            assertNotSame(targetModel, rebuilt, "Evicted model should be rebuilt as a new instance");

            // Other model should still be the exact same cached instance
            ChatModel cached = invalidationRegistry.getOrCreate("openai", otherParams, SecretAccess.outsideAgentGrants("test"));
            assertSame(otherModel, cached, "Unrelated model should remain cached");
        }

        @Test
        @DisplayName("invalidateForSecret also evicts models whose parameters go through a global variable")
        void invalidateForSecret_evictsVariableIndirection() throws Exception {
            // ${vars:key} may expand to the changed secret; the cache key cannot tell.
            var viaVariable = new HashMap<String, String>();
            viaVariable.put("apiKey", "${vars:openai-key-ref}");
            ChatModel original = invalidationRegistry.getOrCreate("openai", viaVariable, SecretAccess.outsideAgentGrants("test"));

            invalidationRegistry.invalidateForSecret(new SecretReference("default", "openai-key"));

            assertNotSame(original, invalidationRegistry.getOrCreate("openai", viaVariable, SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("invalidateForSecret matches full vault reference form")
        void invalidateForSecret_fullForm_evicts() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "${vault:default/openai-key}");
            ChatModel original = invalidationRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            invalidationRegistry.invalidateForSecret(new SecretReference("default", "openai-key"));

            ChatModel rebuilt = invalidationRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotSame(original, rebuilt, "Full-form vault ref should be matched and evicted");
        }

        @Test
        @DisplayName("invalidateForSecret with non-default tenant does NOT evict default tenant models")
        void invalidateForSecret_nonDefaultTenant_noFalsePositive() throws Exception {
            // Bug regression: ${vault:openai-key} resolves to tenant "default".
            // Rotating acme's "openai-key" must NOT evict default-tenant models.
            var defaultParams = new HashMap<String, String>();
            defaultParams.put("apiKey", "${vault:openai-key}");
            ChatModel defaultModel = invalidationRegistry.getOrCreate("openai", defaultParams, SecretAccess.outsideAgentGrants("test"));

            // Invalidate acme tenant's secret with the same keyName
            invalidationRegistry.invalidateForSecret(new SecretReference("acme", "openai-key"));

            ChatModel stillCached = invalidationRegistry.getOrCreate("openai", defaultParams, SecretAccess.outsideAgentGrants("test"));
            assertSame(defaultModel, stillCached,
                    "Non-default tenant invalidation must not evict default-tenant models");
        }

        @Test
        @DisplayName("invalidateForSecret(null) clears all models")
        void invalidateForSecret_null_clearsAll() throws Exception {
            var params1 = new HashMap<String, String>();
            params1.put("apiKey", "${vault:key1}");
            ChatModel model1 = invalidationRegistry.getOrCreate("openai", params1, SecretAccess.outsideAgentGrants("test"));

            var params2 = new HashMap<String, String>();
            params2.put("apiKey", "${vault:key2}");
            ChatModel model2 = invalidationRegistry.getOrCreate("openai", params2, SecretAccess.outsideAgentGrants("test"));

            invalidationRegistry.invalidateForSecret(null);

            assertNotSame(model1, invalidationRegistry.getOrCreate("openai", params1, SecretAccess.outsideAgentGrants("test")),
                    "All models should be evicted on null (bulk rotation)");
            assertNotSame(model2, invalidationRegistry.getOrCreate("openai", params2, SecretAccess.outsideAgentGrants("test")),
                    "All models should be evicted on null (bulk rotation)");
        }

        @Test
        @DisplayName("invalidateForSecret with no matching models is a no-op")
        void invalidateForSecret_noMatch_leavesAllCached() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "${vault:openai-key}");
            ChatModel original = invalidationRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));

            invalidationRegistry.invalidateForSecret(new SecretReference("default", "unrelated-key"));

            ChatModel stillCached = invalidationRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertSame(original, stillCached, "Non-matching invalidation should leave cache intact");
        }

        @Test
        @DisplayName("invalidateForSecret evicts from both sync and streaming caches")
        void invalidateForSecret_evictsBothCaches() throws Exception {
            var params = new HashMap<String, String>();
            params.put("apiKey", "${vault:openai-key}");

            ChatModel syncOriginal = invalidationRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            StreamingChatModel streamOriginal = invalidationRegistry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(syncOriginal);
            assertNotNull(streamOriginal);

            invalidationRegistry.invalidateForSecret(new SecretReference("default", "openai-key"));

            ChatModel syncRebuilt = invalidationRegistry.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            StreamingChatModel streamRebuilt = invalidationRegistry.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotSame(syncOriginal, syncRebuilt, "Sync model should be evicted and rebuilt");
            assertNotSame(streamOriginal, streamRebuilt, "Streaming model should be evicted and rebuilt");
        }
    }

    /**
     * A defect distinct from the {@code C1} check-then-act race (which was about a
     * concurrent {@code clear()} turning a cache <em>hit</em> into a {@code null}).
     * <p>
     * A secret rotation ({@link ChatModelRegistry#invalidateForSecret}) or a
     * global-variable edit (the invalidation listener) can land <em>while a build
     * is in flight</em> — after {@code getOrCreate}/{@code getOrCreateStreaming}
     * has resolved the (now about-to-be-stale) global and vault values, but before
     * it publishes the finished model. The old code then cached that model
     * unconditionally, so every later turn kept reusing a model built from the
     * pre-rotation secret until some unrelated invalidation happened to evict it —
     * i.e. a rotation could silently fail to take effect.
     * <p>
     * The fix snapshots an invalidation generation before resolving values and
     * refuses to publish the model if the generation moved while it was being
     * built. These tests make the interleaving deterministic by triggering the
     * invalidation from inside the builder — exactly between the generation
     * snapshot and the publish. The racing caller still receives its freshly built
     * instance; what must not happen is that instance being served to the
     * <em>next</em> caller from the cache.
     */
    @Nested
    @DisplayName("A model built while an invalidation lands is not cached as stale (C5)")
    class StaleRebuildDuringInvalidationTests {

        @Test
        @DisplayName("sync: a rotation landing mid-build is discarded, not cached")
        void getOrCreate_invalidationDuringBuild_isNotCached() throws Exception {
            var buildCount = new AtomicInteger();
            var registryRef = new AtomicReference<ChatModelRegistry>();

            Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
            builders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
                @Override
                public ChatModel build(Map<String, String> parameters) {
                    // Only the first build races an invalidation: a secret rotation lands
                    // after the generation was snapshotted but before this model is published.
                    if (buildCount.incrementAndGet() == 1) {
                        registryRef.get().invalidateForSecret(null);
                    }
                    return new ChatModel() {
                        @Override
                        public ChatResponse doChat(ChatRequest chatRequest) {
                            return ChatResponse.builder().aiMessage(aiMessage("ok")).build();
                        }
                    };
                }

                @Override
                public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                    return new StreamingChatModel() {
                        @Override
                        public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                        }
                    };
                }
            });

            ChatModelRegistry reg = passThroughRegistry(builders);
            registryRef.set(reg);
            var params = Map.of("apiKey", "${vault:openai-key}");

            ChatModel racing = reg.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(racing, "the racing caller still receives its freshly built model");

            ChatModel afterRace = reg.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotSame(racing, afterRace,
                    "a model built from values a concurrent rotation made stale must NOT be cached — "
                            + "the next lookup must miss and rebuild");

            ChatModel stable = reg.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertSame(afterRace, stable, "with no further invalidation, the rebuilt model caches normally");

            assertEquals(2, buildCount.get(),
                    "exactly two builds: the discarded stale one, then the cached one — the third call is a cache hit");
        }

        @Test
        @DisplayName("streaming: a rotation landing mid-build is discarded, not cached")
        void getOrCreateStreaming_invalidationDuringBuild_isNotCached() throws Exception {
            var buildCount = new AtomicInteger();
            var registryRef = new AtomicReference<ChatModelRegistry>();

            Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
            builders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
                @Override
                public ChatModel build(Map<String, String> parameters) {
                    return new ChatModel() {
                        @Override
                        public ChatResponse doChat(ChatRequest chatRequest) {
                            return ChatResponse.builder().aiMessage(aiMessage("ok")).build();
                        }
                    };
                }

                @Override
                public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                    // Only the first build races an invalidation, as on the sync path.
                    if (buildCount.incrementAndGet() == 1) {
                        registryRef.get().invalidateForSecret(null);
                    }
                    return new StreamingChatModel() {
                        @Override
                        public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                        }
                    };
                }
            });

            ChatModelRegistry reg = passThroughRegistry(builders);
            registryRef.set(reg);
            var params = Map.of("apiKey", "${vault:openai-key}");

            StreamingChatModel racing = reg.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(racing, "the racing caller still receives its freshly built streaming model");

            StreamingChatModel afterRace = reg.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertNotSame(racing, afterRace,
                    "a streaming model built from values a concurrent rotation made stale must NOT be cached");

            StreamingChatModel stable = reg.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertSame(afterRace, stable, "with no further invalidation, the rebuilt streaming model caches normally");

            assertEquals(2, buildCount.get(),
                    "exactly two builds: the discarded stale one, then the cached one — the third call is a cache hit");
        }
    }

    @Nested
    @DisplayName("Model parameter catalog")
    class ParameterCatalogTests {

        private final AtomicReference<Map<String, String>> built = new AtomicReference<>();
        private final AtomicReference<Map<String, String>> builtStreaming = new AtomicReference<>();

        private ChatModelRegistry capturing() {
            Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
            ILanguageModelBuilder capture = new ApiKeyLanguageModelBuilder() {
                @Override
                public ChatModel build(Map<String, String> parameters) {
                    built.set(new HashMap<>(parameters));
                    return mockSyncModel;
                }

                @Override
                public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                    builtStreaming.set(new HashMap<>(parameters));
                    return mockStreamingModel;
                }
            };
            builders.put("openai", () -> capture);
            builders.put("gemini", () -> capture);
            return passThroughRegistry(builders);
        }

        @Test
        @DisplayName("a parameter the model rejects never reaches the builder, sync or streaming")
        void rejectedIsDropped() throws Exception {
            ChatModelRegistry reg = capturing();
            var params = Map.of("apiKey", "k", "modelName", "o3", "temperature", "0.3", "maxCompletionTokens", "500");

            reg.getOrCreate("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertFalse(built.get().containsKey("temperature"));
            assertEquals("500", built.get().get("maxCompletionTokens"));

            reg.getOrCreateStreaming("openai", params, SecretAccess.outsideAgentGrants("test"));
            assertFalse(builtStreaming.get().containsKey("temperature"));
            assertEquals("o3", builtStreaming.get().get("modelName"));
        }

        @Test
        @DisplayName("a parameter the model accepts is passed on unchanged")
        void acceptedIsKept() throws Exception {
            ChatModelRegistry reg = capturing();
            reg.getOrCreate("openai", Map.of("apiKey", "k", "modelName", "gpt-4o", "temperature", "0.3"), SecretAccess.outsideAgentGrants("test"));
            assertEquals("0.3", built.get().get("temperature"));
        }

        @Test
        @DisplayName("a parameter the model ignores is kept")
        void ignoredIsKept() throws Exception {
            ChatModelRegistry reg = capturing();
            reg.getOrCreate("gemini", Map.of("apiKey", "k", "modelName", "gemini-3.8-flash", "temperature", "0.3"),
                    SecretAccess.outsideAgentGrants("test"));
            assertEquals("0.3", built.get().get("temperature"));
        }

        @Test
        @DisplayName("with drop-rejected=false a rejected parameter is still sent")
        void dropDisabled() throws Exception {
            ChatModelRegistry reg = capturing();
            reg.dropRejectedParameters = false;
            reg.getOrCreate("openai", Map.of("apiKey", "k", "modelName", "o3", "temperature", "0.3"), SecretAccess.outsideAgentGrants("test"));
            assertEquals("0.3", built.get().get("temperature"));
            reg.getOrCreateStreaming("openai", Map.of("apiKey", "k", "modelName", "o3", "temperature", "0.3"),
                    SecretAccess.outsideAgentGrants("test"));
            assertEquals("0.3", builtStreaming.get().get("temperature"));
        }

        @Test
        @DisplayName("the catalog gates on the resolved model, after global variables and secrets")
        void gatesOnResolvedValues() throws Exception {
            ChatModelRegistry reg = capturing();
            reg.getOrCreate("openai", Map.of("apiKey", "${vault:openai-key}", "modelName", "o4-mini", "topP", "0.9"),
                    SecretAccess.outsideAgentGrants("test"));
            assertEquals("resolved-secret", built.get().get("apiKey"));
            assertFalse(built.get().containsKey("topP"));
        }
    }
}
