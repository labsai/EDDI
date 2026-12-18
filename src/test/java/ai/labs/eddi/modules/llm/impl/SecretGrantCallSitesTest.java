/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.McpServerConfig;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.ToolRateLimiter;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretCapture;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.SingleRecordReads;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.inject.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every cache that holds a client built from a vault secret checks the asking
 * agent's grant BEFORE its lookup (#1179): a client one agent built must not
 * serve another the grant leaves out.
 */
class SecretGrantCallSitesTest {

    static final String AGENT_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    static final String AGENT_B = "bbbbbbbbbbbbbbbbbbbbbbbb";
    static final SecretReference KEY = new SecretReference("default", "openai-key");
    static final String REF = "${vault:openai-key}";
    private static final Pattern VAR_LEVEL = Pattern.compile("\\$\\{vars:var(\\d{1,3})\\}");

    private ISecretProvider provider;
    private SecretResolver secretResolver;
    private GlobalVariableResolver variables;

    @BeforeEach
    void setUp() throws Exception {
        provider = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(provider);
        when(provider.isAvailable()).thenReturn(true);
        when(provider.resolve(KEY)).thenReturn("sk-plaintext");
        when(provider.getMetadata(KEY))
                .thenReturn(new SecretMetadata("default", "openai-key", Instant.now(), null, null, "c", null, List.of(AGENT_A)));
        secretResolver = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        secretResolver.init();
        variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        // expandFully goes through the budgeted call; it answers as resolveValue is
        // stubbed.
        when(variables.resolveValueWithin(anyString(), anyInt())).thenAnswer(inv -> variables.resolveValue(inv.<String>getArgument(0)));
    }

    @Nested
    @DisplayName("ChatModelRegistry")
    class ChatModels {

        private final AtomicInteger builds = new AtomicInteger();
        /** The apiKey each synchronous build was given, in order. */
        private final List<String> builtWithKeys = new ArrayList<>();
        private ChatModelRegistry registry;

        @BeforeEach
        void setUp() {
            Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
            builders.put("openai", () -> new ILanguageModelBuilder() {
                /*
                 * The apiKey is the credential parameter, as on the real OpenAI builder: a
                 * vault reference anywhere else is refused before the grant is checked
                 * (VaultReferencePlacement).
                 */
                @Override
                public Set<String> secretParameters() {
                    return Set.of("apiKey");
                }

                @Override
                public ChatModel build(Map<String, String> parameters) {
                    builds.incrementAndGet();
                    builtWithKeys.add(parameters.get("apiKey"));
                    return new ChatModel() {
                        @Override
                        public ChatResponse doChat(ChatRequest chatRequest) {
                            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
                        }
                    };
                }

                @Override
                public StreamingChatModel buildStreaming(Map<String, String> parameters) {
                    builds.incrementAndGet();
                    return new StreamingChatModel() {
                        @Override
                        public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
                        }
                    };
                }
            });
            registry = new ChatModelRegistry(builders, variables, secretResolver, null, null);
        }

        @Test
        @DisplayName("a model cached for the granted agent is refused to an agent the grant leaves out")
        void cachedModelRefusedToUngrantedAgent() throws Exception {
            Map<String, String> params = Map.of("apiKey", REF, "modelName", "gpt-x");
            ChatModel forA = registry.getOrCreate("openai", params, SecretAccess.agent(AGENT_A));
            assertSame(forA, registry.getOrCreate("openai", params, SecretAccess.agent(AGENT_A)), "the cache is in use");

            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> registry.getOrCreate("openai", params, SecretAccess.agent(AGENT_B)));
            assertEquals(1, builds.get());
        }

        @Test
        void streamingModelChecksToo() throws Exception {
            Map<String, String> params = Map.of("apiKey", REF, "modelName", "gpt-x");
            assertNotNull(registry.getOrCreateStreaming("openai", params, SecretAccess.agent(AGENT_A)));
            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> registry.getOrCreateStreaming("openai", params, SecretAccess.agent(AGENT_B)));
        }

        @Test
        @DisplayName("a ${vars:} that expands to a vault reference is checked as well")
        void variableIndirectionIsChecked() {
            when(variables.resolveAll(any())).thenAnswer(inv -> {
                Map<String, String> resolved = new HashMap<>(inv.getArgument(0));
                resolved.replaceAll((k, v) -> "${vars:llm-key}".equals(v) ? REF : v);
                return resolved;
            });
            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> registry.getOrCreate("openai", Map.of("apiKey", "${vars:llm-key}"), SecretAccess.agent(AGENT_B)));
        }

        @Test
        @DisplayName("a variable repointed to another secret is another cache key: the model built with the old one is not handed out")
        void repointedVariableMissesTheCache() throws Exception {
            var keyB = new SecretReference("default", "other-key");
            when(provider.resolve(keyB)).thenReturn("sk-other");
            when(provider.getMetadata(keyB))
                    .thenReturn(new SecretMetadata("default", "other-key", Instant.now(), null, null, "c", null, List.of(AGENT_A, AGENT_B)));
            Map<String, String> params = Map.of("apiKey", "${vars:llm-key}", "modelName", "gpt-x");
            var binding = new AtomicReference<>(REF);
            when(variables.resolveAll(any())).thenAnswer(inv -> {
                Map<String, String> resolved = new HashMap<>(inv.getArgument(0));
                resolved.replaceAll((k, v) -> "${vars:llm-key}".equals(v) ? binding.get() : v);
                return resolved;
            });

            ChatModel builtWithA = registry.getOrCreate("openai", params, SecretAccess.agent(AGENT_A));
            binding.set("${vault:other-key}");
            ChatModel forB = registry.getOrCreate("openai", params, SecretAccess.agent(AGENT_B));

            assertNotSame(builtWithA, forB, "B is granted the new secret only, and must not get the model built with the old one");
            assertEquals(2, builds.get());
            assertEquals(List.of("sk-plaintext", "sk-other"), builtWithKeys, "the second model is built with the new secret");
        }

        @Test
        void conversationMemoryNamesTheAgent() {
            IConversationMemory memory = mock(IConversationMemory.class);
            when(memory.getAgentId()).thenReturn(AGENT_B);
            assertEquals(SecretAccess.agent(AGENT_B), LlmTask.secretAccessOf(memory));
            assertEquals(SecretAccess.agent(null), LlmTask.secretAccessOf(null));
        }
    }

    @Nested
    @DisplayName("embedding model and store factories")
    class Embeddings {

        private RagConfiguration knowledgeBase() {
            var config = new RagConfiguration();
            config.setEmbeddingProvider("openai");
            config.setEmbeddingParameters(Map.of("apiKey", REF, "model", "text-embedding-3-small"));
            config.setStoreType("pgvector");
            config.setStoreParameters(Map.of("host", "db.internal", "password", REF));
            return config;
        }

        @Test
        @DisplayName("an embedding model cached for the granted agent is refused to another")
        void embeddingModelCacheHitChecked() throws Exception {
            var factory = new EmbeddingModelFactory(variables, secretResolver);
            var config = knowledgeBase();
            assertSame(factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.agent(AGENT_A)),
                    factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.agent(AGENT_A)));
            assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.agent(AGENT_B)));
        }

        @Test
        @DisplayName("ingestion runs for no agent: a key granted to one agent only is refused")
        void ingestionNeedsTheWildcard() throws Exception {
            var factory = new EmbeddingModelFactory(variables, secretResolver);
            var e = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> factory.getOrCreate(knowledgeBase(), EmbeddingInputType.DOCUMENT, RagIngestionService.KNOWLEDGE_BASE_INGESTION));
            // Named by the pre-cache check, not by the resolution inside build().
            assertTrue(e.getMessage().contains("embedding model 'openai'"), e.getMessage());
            verify(provider, never()).resolve(KEY);
        }

        @Test
        @DisplayName("a vector store is refused before the cache, without opening anything")
        void vectorStoreRefusedBeforeTheCache() throws Exception {
            var factory = new EmbeddingStoreFactory(variables, secretResolver);
            var e = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> factory.getOrCreate("0123456789abcdef01234567", knowledgeBase(), SecretAccess.agent(AGENT_B)));
            assertTrue(e.getMessage().contains("vector store 'pgvector'"), e.getMessage());
            var ingestion = assertThrows(SecretResolver.SecretNotGrantedException.class,
                    () -> factory.getOrCreateForIngestion("0123456789abcdef01234567", knowledgeBase(), SecretAccess.withoutAgent("ingestion")));
            assertTrue(ingestion.getMessage().contains("vector store 'pgvector'"), ingestion.getMessage());
            verify(provider, never()).resolve(KEY);
        }
    }

    @Nested
    @DisplayName("MCP and A2A tool assembly")
    class ToolClients {

        @Test
        @DisplayName("an MCP server whose key is not granted is refused at tool assembly, before the shared session")
        void mcpGrantChecked() {
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey(REF);
            var e = assertThrows(IllegalArgumentException.class, () -> manager.validateSecretGrant(config, SecretAccess.agent(AGENT_B)));
            assertTrue(e.getMessage().contains("MCP server 'weather'"), e.getMessage());
            assertDoesNotThrow(() -> manager.validateSecretGrant(config, SecretAccess.agent(AGENT_A)));
        }

        @Test
        @DisplayName("discovery reports the refusal as a configuration failure and contacts nothing")
        void mcpDiscoveryRefuses() throws Exception {
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey(REF);
            var result = manager.discoverTools(List.of(config), SecretAccess.agent(AGENT_B));
            assertTrue(result.toolSpecs().isEmpty());
            assertEquals(1, result.failures().size());
            assertEquals(McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION, result.failures().getFirst().kind());
            // The grant, not the URL (a sandbox without DNS fails the URL check the same
            // way).
            assertTrue(result.failures().getFirst().message().contains("allowedAgents"), result.failures().getFirst().message());
            verify(provider, never()).resolve(KEY);
        }

        @Test
        @DisplayName("an MCP tool handed to an agent reads that agent's grant again when it is called")
        void mcpToolCallChecksTheGrant() {
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey(REF);
            var calls = new AtomicInteger();
            Map<String, ToolExecutor> executors = Map.of("weather_now", (request, memoryId) -> {
                calls.incrementAndGet();
                return "sunny";
            });
            var request = ToolExecutionRequest.builder().name("weather_now").arguments("{}").build();

            assertEquals("sunny", manager.grantChecked(executors, config, SecretAccess.agent(AGENT_A)).get("weather_now").execute(request, "m"));
            var refused = assertThrows(McpToolProviderManager.McpGrantRefusedException.class,
                    () -> manager.grantChecked(executors, config, SecretAccess.agent(AGENT_B)).get("weather_now").execute(request, "m"));

            // Thrown, so neither caller can take it for a result; its text is still the
            // one the LLM tool loop hands the model.
            assertTrue(refused.getMessage().startsWith("Error: the MCP server 'weather' cannot be used by this agent"), refused.getMessage());
            assertEquals(1, calls.get(), "the shared executor never ran for the agent the grant leaves out");
        }

        @Test
        @DisplayName("an MCP tool tells the result cache whether the calling agent is still granted, without calling the server")
        void mcpToolReportsTheGrantToTheCache() {
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey(REF);
            var calls = new AtomicInteger();
            Map<String, ToolExecutor> executors = Map.of("weather_now", (request, memoryId) -> {
                calls.incrementAndGet();
                return "sunny";
            });

            var forA = assertInstanceOf(GrantCheckedToolExecutor.class,
                    manager.grantChecked(executors, config, SecretAccess.agent(AGENT_A)).get("weather_now"));
            var forB = assertInstanceOf(GrantCheckedToolExecutor.class,
                    manager.grantChecked(executors, config, SecretAccess.agent(AGENT_B)).get("weather_now"));

            assertDoesNotThrow(forA::requireGrant);
            assertThrows(IllegalArgumentException.class, forB::requireGrant);
            assertEquals(0, calls.get(), "the grant check never reaches the server");
        }

        @Test
        @DisplayName("in the LLM tool loop a refused MCP call reaches the model as text, is not cached, and the loop goes on")
        void llmToolLoopTellsTheModel() throws Exception {
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey(REF);
            var calls = new AtomicInteger();
            Map<String, ToolExecutor> executors = Map.of("weather_now", (request, memoryId) -> {
                calls.incrementAndGet();
                return "sunny";
            });
            ToolExecutor refusedForB = manager.grantChecked(executors, config, SecretAccess.agent(AGENT_B)).get("weather_now");
            var request = ToolExecutionRequest.builder().name("weather_now").arguments("{}").build();

            var cache = mock(ToolCacheService.class);
            var rateLimiter = mock(ToolRateLimiter.class);
            when(rateLimiter.tryAcquire(anyString(), anyString(), anyInt())).thenReturn(true);
            var service = new ToolExecutionService();
            setField(service, "cacheService", cache);
            setField(service, "rateLimiter", rateLimiter);
            setField(service, "costTracker", mock(ToolCostTracker.class));
            setField(service, "meterRegistry", new SimpleMeterRegistry());
            service.init();

            // What ToolLoopRunner does with an MCP executor: a result string, never a
            // throw.
            String result = service.executeToolWrapped("weather_now", "{}", "scope", "conv-1", () -> refusedForB.execute(request, null), true,
                    true, true, 60);

            assertTrue(result.startsWith("Error: the MCP server 'weather' cannot be used by this agent"), result);
            verify(cache, never()).put(any(), any(ToolInvocation.class), any(), any());
            assertEquals(0, calls.get());
        }

        private static void setField(Object target, String name, Object value) throws ReflectiveOperationException {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        }

        @Test
        @DisplayName("a variable holding another variable is expanded to the final credential; one that does not resolve is refused")
        void nestedVariablesBindTheFinalCredential() {
            when(variables.resolveValue(anyString())).thenAnswer(inv -> {
                String value = inv.getArgument(0);
                return switch (value) {
                    case "${vars:outer}" -> "${vars:inner}";
                    case "${vars:inner}" -> REF;
                    default -> value;
                };
            });
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey("${vars:outer}");

            assertEquals(REF, manager.bindCredential(config).getApiKey(), "bound to the secret, not to the inner variable");
            assertThrows(IllegalArgumentException.class, () -> manager.validateSecretGrant(config, SecretAccess.agent(AGENT_B)));

            var dangling = new McpServerConfig();
            dangling.setName("weather");
            dangling.setUrl("https://mcp.example.com/mcp");
            dangling.setApiKey("${vars:deleted}");
            var e = assertThrows(IllegalArgumentException.class, () -> manager.validateSecretGrant(dangling, SecretAccess.agent(AGENT_A)));
            assertTrue(e.getMessage().contains("does not resolve"), e.getMessage());

            var a2a = new A2AToolProviderManager(variables, secretResolver, false);
            var peer = new A2AAgentConfig();
            peer.setUrl("https://peer.example.com");
            peer.setApiKey("${vars:outer}");
            assertEquals(REF, a2a.bindCredential(peer).getApiKey());
            var files = new A2AFilesConfig();
            peer.setFiles(files);
            assertSame(files, a2a.bindCredential(peer).getFiles(), "the attachment policy survives the expansion");
        }

        @Test
        @DisplayName("the vault revisions of a cache partition are not part of the connection fingerprint a call is bound to")
        void revisionsStayOutOfTheConnectionFingerprint() {
            String apiKey = "${connection:crm}";
            String partition = apiKey + "|v1:abc" + McpToolProviderManager.REVISIONS_MARKER + "${vault:k}=r1\n";

            assertEquals("v1:abc", McpToolProviderManager.checkedFingerprint(apiKey, partition));
            assertEquals("v1:abc", McpToolProviderManager.checkedFingerprint(apiKey, apiKey + "|v1:abc"));
            assertNull(McpToolProviderManager.checkedFingerprint(apiKey, "${connection:other}|v1:abc"));
        }

        @Test
        @DisplayName("a variable chain longer than the expansion limit is refused as bound, never expanded a second time")
        void chainPastTheLimitIsRefused() {
            // var1 -> var2 -> ... -> var10 -> the secret: more levels than expandFully
            // follows.
            when(variables.resolveValue(anyString())).thenAnswer(inv -> {
                String value = inv.getArgument(0);
                Matcher level = VAR_LEVEL.matcher(value);
                if (level.matches()) {
                    // The pattern admits ASCII digits only, so this cannot throw; the catch
                    // is there for the code scanner, which does not read the pattern.
                    try {
                        int n = Integer.parseInt(level.group(1));
                        return n < 10 ? "${vars:var" + (n + 1) + "}" : REF;
                    } catch (NumberFormatException e) {
                        return value;
                    }
                }
                return value;
            });
            var manager = new McpToolProviderManager(variables, secretResolver);
            var config = new McpServerConfig();
            config.setName("weather");
            config.setUrl("https://mcp.example.com/mcp");
            config.setApiKey("${vars:var1}");
            var bound = manager.bindCredential(config);
            assertTrue(bound.getApiKey().startsWith("${vars:"), "the bound key stops at the limit: " + bound.getApiKey());
            // Agent A is granted the secret at the end of the chain, and is still refused:
            // the check must not expand the leftover variable to some other credential.
            assertThrows(IllegalArgumentException.class, () -> manager.validateSecretGrant(bound, SecretAccess.agent(AGENT_A)));

            var a2a = new A2AToolProviderManager(variables, secretResolver, false);
            var peer = new A2AAgentConfig();
            peer.setUrl("https://peer.example.com");
            peer.setApiKey("${vars:var1}");
            var boundPeer = a2a.bindCredential(peer);
            assertThrows(IllegalArgumentException.class, () -> a2a.requireSecretGranted(boundPeer, SecretAccess.agent(AGENT_A)));
        }

        @Test
        @DisplayName("an apiKey whose expansion is refused fails its own server, and discovery goes on to the next")
        void expansionRefusalStaysWithItsServer() {
            when(variables.resolveValue(anyString())).thenAnswer(inv -> {
                String value = inv.getArgument(0);
                if (value.equals("${vars:assembled}")) {
                    throw new GlobalVariableResolver.AssembledReferenceException("assembles a vault reference");
                }
                return value;
            });
            var manager = new McpToolProviderManager(variables, secretResolver);
            var assembled = new McpServerConfig();
            assembled.setName("assembled");
            assembled.setUrl("https://mcp.example.com/mcp");
            assembled.setApiKey("${vars:assembled}");
            var next = new McpServerConfig();
            next.setName("next"); // no URL: its own failure, which proves the loop reached it

            var result = manager.discoverTools(List.of(assembled, next), SecretAccess.agent(AGENT_A));

            assertEquals(List.of("assembled", "next"), result.failures().stream().map(McpToolProviderManager.McpServerFailure::serverName).toList());
            assertEquals(McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION, result.failures().get(0).kind());

            var a2a = new A2AToolProviderManager(variables, secretResolver, false);
            var peer = new A2AAgentConfig();
            peer.setUrl("https://peer.example.com");
            peer.setApiKey("${vars:assembled}");
            assertDoesNotThrow(() -> a2a.discoverTools(List.of(peer), SecretAccess.agent(AGENT_A)));
        }

        @Test
        @DisplayName("a variable cannot hand an MCP server the caller's token: ${caller:...} must be written in the apiKey itself")
        void callerTokenThroughAVariableIsRefused() {
            when(variables.resolveValue(anyString())).thenAnswer(inv -> {
                String value = inv.getArgument(0);
                return value.equals("${vars:forward}") ? "${caller:token}" : value;
            });
            var manager = new McpToolProviderManager(variables, secretResolver);
            var forwarding = new McpServerConfig();
            forwarding.setName("forwarding");
            forwarding.setUrl("https://mcp.example.com/mcp");
            forwarding.setApiKey("${vars:forward}");

            var e = assertThrows(IllegalArgumentException.class, () -> manager.bindCredential(forwarding));
            assertTrue(e.getMessage().contains("${caller:token} in the apiKey itself"), e.getMessage());

            var result = manager.discoverTools(List.of(forwarding), SecretAccess.agent(AGENT_A));
            assertEquals(List.of("forwarding"), result.failures().stream().map(McpToolProviderManager.McpServerFailure::serverName).toList());
            assertEquals(McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION, result.failures().get(0).kind());
            assertThrows(IllegalArgumentException.class, () -> manager.resourceBridgeTools(forwarding, SecretAccess.agent(AGENT_A)));
        }

        @Test
        void a2aGrantChecked() {
            var manager = new A2AToolProviderManager(variables, secretResolver, false);
            var config = new A2AAgentConfig();
            config.setUrl("https://peer.example.com");
            config.setApiKey(REF);
            assertThrows(SecretResolver.SecretNotGrantedException.class, () -> manager.requireSecretGranted(config, SecretAccess.agent(AGENT_B)));
            assertDoesNotThrow(() -> manager.requireSecretGranted(config, SecretAccess.agent(AGENT_A)));
        }
    }

    /**
     * The split of PR #1463 kept the old signatures as transitional overloads in
     * part 1, resolving outside agent grants, and part 2 removed them. A squash
     * merge of part 1 followed by a merge of {@code main} into part 2 brings them
     * back without a conflict, and then a call site can again resolve without
     * saying for whom. Without them, the compiler names every site that has to
     * decide.
     */
    @Test
    @DisplayName("no resolution entry point without a SecretAccess is left (#1179)")
    void noResolutionWithoutAnAccess() {
        assertThrows(NoSuchMethodException.class, () -> SecretResolver.class.getMethod("resolveValue", String.class));
        assertThrows(NoSuchMethodException.class, () -> SecretResolver.class.getMethod("resolveSecrets", Map.class));
        assertThrows(NoSuchMethodException.class,
                () -> ConnectionResolver.class.getMethod("resolve", String.class, URI.class, String.class));
        assertThrows(NoSuchMethodException.class, () -> ConnectionResolver.class.getMethod("resolveForDiscovery", String.class, URI.class));
        assertThrows(NoSuchMethodException.class, () -> SecretCapture.class.getMethod("resolve", SecretResolver.class, Map.class,
                Collection.class, Collection.class, Set.class));
    }
}
