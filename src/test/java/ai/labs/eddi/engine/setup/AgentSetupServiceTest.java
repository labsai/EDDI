/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.setup;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.llm.IRestLlmStore;

import ai.labs.eddi.configs.mcpcalls.IRestMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.output.IRestOutputStore;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.patch.PatchInstruction;
import ai.labs.eddi.configs.parser.IRestParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.rules.IRestRuleSetStore;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.secrets.ISecretProvider;
import jakarta.ws.rs.core.Response;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link AgentSetupService} — pure logic, config builders, and static
 * utilities. Does NOT test the full setupAgent/createApiAgent flow (those
 * require REST stores).
 */
@DisplayName("AgentSetupService")
class AgentSetupServiceTest {

    private AgentSetupService service;

    @BeforeEach
    void setUp() {
        service = new AgentSetupService(
                mock(IRestInterfaceFactory.class),
                mock(IRestAgentAdministration.class),
                mock(ISecretProvider.class),
                "http://localhost:11434");
    }

    // ==================== Static Utility Methods ====================

    @Nested
    @DisplayName("extractIdFromLocation")
    class ExtractIdTests {

        @Test
        @DisplayName("extracts ID from standard location path")
        void standardPath() {
            assertEquals("abc123", AgentSetupService.extractIdFromLocation(
                    "/configstore/parsers/abc123?version=1"));
        }

        @Test
        @DisplayName("extracts ID without query params")
        void noQueryParams() {
            assertEquals("def456", AgentSetupService.extractIdFromLocation(
                    "/configstore/agents/def456"));
        }

        @Test
        @DisplayName("returns null for null input")
        void nullInput() {
            assertNull(AgentSetupService.extractIdFromLocation(null));
        }

        @Test
        @DisplayName("returns null for blank input")
        void blankInput() {
            assertNull(AgentSetupService.extractIdFromLocation("   "));
        }

        @Test
        @DisplayName("handles trailing slash")
        void trailingSlash() {
            // path ends at last slash with nothing after
            assertNull(AgentSetupService.extractIdFromLocation("/path/"));
        }
    }

    @Nested
    @DisplayName("extractVersionFromLocation")
    class ExtractVersionTests {

        @Test
        @DisplayName("extracts version from query string")
        void standardVersion() {
            assertEquals(3, AgentSetupService.extractVersionFromLocation(
                    "/parsers/abc?version=3"));
        }

        @Test
        @DisplayName("defaults to 1 when no version param")
        void noVersion() {
            assertEquals(1, AgentSetupService.extractVersionFromLocation(
                    "/parsers/abc"));
        }

        @Test
        @DisplayName("defaults to 1 for null location")
        void nullLocation() {
            assertEquals(1, AgentSetupService.extractVersionFromLocation(null));
        }

        @Test
        @DisplayName("handles version with additional params")
        void multipleParams() {
            assertEquals(5, AgentSetupService.extractVersionFromLocation(
                    "/parsers/abc?version=5&other=foo"));
        }

        @Test
        @DisplayName("defaults to 1 for malformed version")
        void malformedVersion() {
            assertEquals(1, AgentSetupService.extractVersionFromLocation(
                    "/parsers/abc?version=notanumber"));
        }
    }

    @Nested
    @DisplayName("isLocalLlmProvider")
    class LocalLlmProviderTests {

        @ParameterizedTest
        @ValueSource(strings = {"ollama", "jlama", "bedrock", "oracle-genai", "openai-compatible",
                "OLLAMA", "Jlama", "BEDROCK", "Oracle-GenAI", "OpenAI-Compatible"})
        @DisplayName("returns true for local/keyless providers")
        void localProviders(String provider) {
            assertTrue(AgentSetupService.isLocalLlmProvider(provider));
        }

        @ParameterizedTest
        @ValueSource(strings = {"openai", "anthropic", "gemini", "mistral", "azure-openai"})
        @DisplayName("returns false for cloud providers requiring API key")
        void cloudProviders(String provider) {
            assertFalse(AgentSetupService.isLocalLlmProvider(provider));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @DisplayName("returns false for null/empty")
        void nullEmpty(String provider) {
            assertFalse(AgentSetupService.isLocalLlmProvider(provider));
        }
    }

    @Nested
    @DisplayName("no builder-level responseFormat is injected")
    class ResponseFormatTests {

        /**
         * A builder-level {@code responseFormat} is baked into the CACHED model
         * instance and then travels into every request that model serves, including
         * tool-calling and streaming ones — the shape that produced the Gemini 400.
         * API-level JSON is now decided per request from {@code convertToObject}, so no
         * provider gets this parameter injected any more.
         */
        @ParameterizedTest
        @ValueSource(strings = {"openai", "mistral", "azure-openai", "anthropic", "gemini", "ollama", "bedrock"})
        @DisplayName("no provider gets responseFormat baked into the model parameters")
        void neverInjected(String modelType) {
            String json = AgentSetupService.buildPromptResponseJson(true, true);
            LlmConfiguration config = service.createLlmConfig(
                    modelType, "some-model", "key", "prompt", false, null, null, json, true, true, null);
            var params = config.tasks().getFirst().getParameters();
            assertNull(params.get("responseFormat"), modelType + " must not carry a builder-level responseFormat");
            assertEquals("true", params.get("convertToObject"), modelType + " must still request structured output");
        }
    }

    @Nested
    @DisplayName("environment resolution")
    class ParseEnvironmentTests {

        @Test
        @DisplayName("returns production for null input")
        void nullInput() {
            assertEquals(Deployment.Environment.production,
                    service.resolveParams(null, null, null, null).env());
        }

        @Test
        @DisplayName("returns production for blank input")
        void blankInput() {
            assertEquals(Deployment.Environment.production,
                    service.resolveParams(null, null, null, "").env());
        }

        @Test
        @DisplayName("parses 'production' correctly")
        void production() {
            assertEquals(Deployment.Environment.production,
                    service.resolveParams(null, null, null, "production").env());
        }

        @Test
        @DisplayName("parses 'test' correctly")
        void testEnv() {
            assertEquals(Deployment.Environment.test,
                    service.resolveParams(null, null, null, "test").env());
        }

        @Test
        @DisplayName("legacy v5 environment names still resolve to production")
        void legacyNames() {
            assertEquals(Deployment.Environment.production,
                    service.resolveParams(null, null, null, "unrestricted").env());
            assertEquals(Deployment.Environment.production,
                    service.resolveParams(null, null, null, "restricted").env());
        }

        /**
         * An unknown environment must never silently resolve to production — the agent
         * would be created AND deployed to the live environment. The parse fails
         * instead, so no resource is ever created.
         */
        @ParameterizedTest
        @ValueSource(strings = {"invalid_env", "staging", "stage", "prod", "dev"})
        @DisplayName("unknown environment is rejected, never resolved to production")
        void invalidEnvironment(String environment) {
            var exception = assertThrows(IllegalArgumentException.class,
                    () -> service.resolveParams(null, null, null, environment));

            assertTrue(exception.getMessage().contains(environment), exception.getMessage());
            assertTrue(exception.getMessage().contains("production, test"), exception.getMessage());
        }

        @Test
        @DisplayName("unknown environment surfaces as an AgentSetupException (400), not a 500")
        void invalidEnvironmentIsValidationError() {
            var exception = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.resolveParamsValidated(null, null, null, "staging"));

            assertEquals("Unknown environment 'staging'. Valid values: production, test", exception.getMessage());
        }
    }

    @Nested
    @DisplayName("resolveParams")
    class ResolveParamsTests {

        @Test
        @DisplayName("defaults provider to 'anthropic' when null")
        void defaultProvider() {
            var params = service.resolveParams(null, null, null, null);
            assertEquals("anthropic", params.providerType());
        }

        @Test
        @DisplayName("defaults model to 'claude-sonnet-4-6' when null")
        void defaultModel() {
            var params = service.resolveParams(null, null, null, null);
            assertEquals("claude-sonnet-4-6", params.modelId());
        }

        @Test
        @DisplayName("defaults deploy to true when null")
        void defaultDeploy() {
            var params = service.resolveParams(null, null, null, null);
            assertTrue(params.shouldDeploy());
        }

        @Test
        @DisplayName("respects explicit deploy=false")
        void deployFalse() {
            var params = service.resolveParams("openai", "gpt-4", false, null);
            assertFalse(params.shouldDeploy());
        }

        @Test
        @DisplayName("normalizes provider to lowercase")
        void providerNormalized() {
            var params = service.resolveParams("OpenAI", "gpt-4", null, null);
            assertEquals("openai", params.providerType());
        }
    }

    // ==================== Config Builders ====================

    @Nested
    @DisplayName("Config Builders")
    class ConfigBuilderTests {

        @Test
        @DisplayName("createParserConfig returns valid parser configuration")
        void parserConfig() {
            ParserConfiguration config = service.createParserConfig();
            assertNotNull(config);
            assertNotNull(config.getExtensions());
            assertTrue(config.getExtensions().containsKey("dictionaries"));
            assertTrue(config.getExtensions().containsKey("corrections"));
            assertEquals(Boolean.TRUE, config.getConfig().get("passThrough"), "the wizard's catch-all rule needs no tokenising");
        }

        @Test
        @DisplayName("createBehaviorConfig creates catch-all rule with send_message action")
        void behaviorConfig() {
            RuleSetConfiguration config = service.createBehaviorConfig();
            assertNotNull(config);
            assertNotEquals(Boolean.TRUE, config.getExpressionsAsActions(), "setup must not force expressionsAsActions");
            assertFalse(config.getBehaviorGroups().isEmpty());
            var firstRule = config.getBehaviorGroups().getFirst().getRules().getFirst();
            assertEquals("Send Message to LLM", firstRule.getName());
            assertTrue(firstRule.getActions().contains("send_message"));
        }

        @Test
        @DisplayName("createMcpCallsConfig sets URL and defaults")
        void mcpCallsConfig() {
            McpCallsConfiguration config = service.createMcpCallsConfig("http://mcp.local:7070");
            assertEquals("http://mcp.local:7070", config.getMcpServerUrl());
            assertEquals("http", config.getTransport());
            assertEquals(30000L, config.getTimeoutMs());
        }

        @Test
        @DisplayName("createOutputConfig creates CONVERSATION_START output set")
        void outputConfig() {
            OutputConfigurationSet config = service.createOutputConfig("Hello, I'm your assistant!");
            assertNotNull(config);
            assertFalse(config.getOutputSet().isEmpty());
            assertEquals("CONVERSATION_START", config.getOutputSet().getFirst().getAction());
        }

        @Test
        @DisplayName("createWorkflowConfig builds correct step order")
        void workflowConfig() {
            WorkflowConfiguration config = service.createWorkflowConfig(
                    "/parsers/p1", "/rules/r1",
                    List.of("/httpcalls/h1", "/httpcalls/h2"),
                    List.of("/mcpcalls/m1"),
                    "/llm/l1", "/output/o1");
            var steps = config.getWorkflowSteps();
            // Parser + behavior + 2 httpcalls + 1 mcpcall + langchain + output = 7
            assertEquals(7, steps.size());
            assertTrue(steps.get(0).getType().toString().contains("parser"));
            assertTrue(steps.get(1).getType().toString().contains("behavior"));
            assertTrue(steps.get(2).getType().toString().contains("httpcalls"));
            assertTrue(steps.get(3).getType().toString().contains("httpcalls"));
            assertTrue(steps.get(4).getType().toString().contains("mcpcalls"));
            assertTrue(steps.get(5).getType().toString().contains("llm"));
            assertTrue(steps.get(6).getType().toString().contains("output"));
        }

        @Test
        @DisplayName("createWorkflowConfig omits optional steps when null")
        void workflowConfigMinimal() {
            WorkflowConfiguration config = service.createWorkflowConfig(
                    "/parsers/p1", "/rules/r1",
                    null, null, "/llm/l1", null);
            // Parser + behavior + langchain = 3
            assertEquals(3, config.getWorkflowSteps().size());
        }
    }

    // ==================== buildPromptResponseJson ====================

    @Nested
    @DisplayName("buildPromptResponseJson")
    class PromptResponseJsonTests {

        @Test
        @DisplayName("returns null when both features disabled")
        void bothDisabled() {
            assertNull(AgentSetupService.buildPromptResponseJson(false, false));
        }

        @Test
        @DisplayName("includes quickReplies schema when enabled")
        void quickRepliesEnabled() {
            String json = AgentSetupService.buildPromptResponseJson(true, false);
            assertNotNull(json);
            assertTrue(json.contains("quickReplies"));
            assertTrue(json.contains("htmlResponseText"));
            assertFalse(json.contains("sentiment"));
        }

        @Test
        @DisplayName("includes sentiment schema when enabled")
        void sentimentEnabled() {
            String json = AgentSetupService.buildPromptResponseJson(false, true);
            assertNotNull(json);
            assertTrue(json.contains("sentiment"));
            assertTrue(json.contains("urgency"));
            assertTrue(json.contains("htmlResponseText"));
            assertFalse(json.contains("quickReplies"));
        }

        @Test
        @DisplayName("includes both schemas when both enabled")
        void bothEnabled() {
            String json = AgentSetupService.buildPromptResponseJson(true, true);
            assertNotNull(json);
            assertTrue(json.contains("quickReplies"));
            assertTrue(json.contains("sentiment"));
        }
    }

    // ==================== createLlmConfig ====================

    @Nested
    @DisplayName("createLlmConfig")
    class LlmConfigTests {

        @Test
        @DisplayName("creates config with basic parameters")
        void basicConfig() {
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4", "sk-key", "You are helpful", false, null, null, null, false, false, null);
            assertNotNull(config);
            assertFalse(config.tasks().isEmpty());
            var task = config.tasks().getFirst();
            assertEquals("openai", task.getType());
            assertEquals(List.of("send_message"), task.getActions());
            assertTrue(task.getParameters().get("systemMessage").contains("You are helpful"));
        }

        @ParameterizedTest(name = "quickReplies={0}, sentiment={1}")
        @CsvSource({"true,false", "false,true", "true,true"})
        @DisplayName("a JSON-answering agent gets fallback settings the output template can render")
        void jsonAgentGetsFallbackSettings(boolean quickReplies, boolean sentiment) {
            var task = service.createLlmConfig("anthropic", "claude-sonnet-4-6", "key", "prompt", false, null, null,
                    AgentSetupService.buildPromptResponseJson(quickReplies, sentiment), quickReplies, sentiment, null).tasks().getFirst();

            var validation = task.getResponseValidation();
            assertNotNull(validation);
            assertTrue(validation.isEnabled());
            assertEquals("retry", validation.getOnEmpty());
            assertEquals("retry", validation.getOnTruncation());
            assertEquals("fallback", validation.getOnContentFilter());
            assertEquals("retry", validation.getOnInvalidJson());
            assertEquals(1, validation.getMaxRetries());
            assertEquals("fallback", validation.getFallbackAction());
            assertFalse(validation.getFallbackMessage().isBlank());
            // A failed model call must still end the turn in ERROR: schedules, long jobs
            // and A2A peers read that state to retry or to report the failure.
            assertNull(task.getOnError());

            // The fallback is stored as {"<fallbackField>": "..."}; a field the output
            // template does not read would show the user an empty answer.
            assertEquals("{" + task.getResponseObjectName() + "." + validation.getFallbackField() + "}",
                    task.getPostResponse().getOutputBuildInstructions().getFirst().getOutputValue());
        }

        @Test
        @DisplayName("a plain-text agent gets none: validation would buffer its streamed answer")
        void plainTextAgentKeepsStreaming() {
            var task = service.createLlmConfig("anthropic", "claude-sonnet-4-6", "key", "prompt", false, null, null, null, false, false, null)
                    .tasks().getFirst();

            assertNull(task.getResponseValidation());
            assertNull(task.getOnError());
        }

        /**
         * The wizard used to hardcode {@code logRequests="true"} and
         * {@code logResponses="true"}, which makes {@code ObservableChatModel} write
         * every prompt, the whole conversation history and the model's output to the
         * application log — for every agent it has ever created, with no opt-out.
         * Content logging is a debugging choice, so it is configuration
         * ({@code eddi.setup.llm.log-conversation-content}) that defaults to off.
         */
        @Test
        @DisplayName("does not log prompt or completion content by default")
        void loggingOfConversationContentIsOffByDefault() {
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4o", "sk-key", "prompt", false, null, null, null, false, false, null);
            var params = config.tasks().getFirst().getParameters();

            assertEquals("false", params.get("logRequests"),
                    "a wizard-created agent must not log prompt content by default");
            assertEquals("false", params.get("logResponses"),
                    "a wizard-created agent must not log completion content by default");
        }

        @Test
        @DisplayName("emits the noisy variant when the operator opts in")
        void loggingOfConversationContentIsConfigurable() {
            service.logConversationContent = true;

            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4o", "sk-key", "prompt", false, null, null, null, false, false, null);
            var params = config.tasks().getFirst().getParameters();

            assertEquals("true", params.get("logRequests"));
            assertEquals("true", params.get("logResponses"));
        }

        @Test
        @DisplayName("sets model name for openai provider")
        void openaiModel() {
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4o", "sk-key", "prompt", false, null, null, null, false, false, null);
            assertEquals("gpt-4o", config.tasks().getFirst().getParameters().get("modelName"));
        }

        @Test
        @DisplayName("sets model ID for ollama with correct baseUrl")
        void ollamaConfig() {
            LlmConfiguration config = service.createLlmConfig(
                    "ollama", "llama3", null, "prompt", false, null, null, null, false, false, null);
            var params = config.tasks().getFirst().getParameters();
            assertEquals("llama3", params.get("model"));
            assertEquals("http://localhost:11434", params.get("baseUrl"));
        }

        @Test
        @DisplayName("ollama uses custom baseUrl when provided")
        void ollamaCustomBaseUrl() {
            LlmConfiguration config = service.createLlmConfig(
                    "ollama", "llama3", null, "prompt", false, null, "http://my-ollama:11434", null, false, false, null);
            assertEquals("http://my-ollama:11434", config.tasks().getFirst().getParameters().get("baseUrl"));
        }

        @Test
        @DisplayName("enables built-in tools when requested")
        void toolsEnabled() {
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4", "key", "prompt", true, "calculator,websearch", null, null, false, false, null);
            var task = config.tasks().getFirst();
            assertTrue(task.getEnableBuiltInTools());
            assertEquals(List.of("calculator", "websearch"), task.getBuiltInToolsWhitelist());
        }

        @Test
        @DisplayName("sets tool URIs when provided")
        void toolUris() {
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4", "key", "prompt", false, null, null, null, false, false,
                    List.of("/httpcalls/h1", "/httpcalls/h2"));
            var task = config.tasks().getFirst();
            assertEquals(2, task.getTools().size());
        }

        @Test
        @DisplayName("adds postResponse when promptResponseJson is provided")
        void promptResponseJson() {
            String json = AgentSetupService.buildPromptResponseJson(true, false);
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4", "key", "prompt", false, null, null, json, true, false, null);
            var task = config.tasks().getFirst();
            assertNotNull(task.getPostResponse());
            assertEquals("aiOutput", task.getResponseObjectName());
        }

        @ParameterizedTest
        @CsvSource({"bedrock, modelId", "azure-openai, deploymentName", "jlama, modelName"})
        @DisplayName("uses correct parameter key per provider")
        void providerSpecificParamKeys(String provider, String expectedKey) {
            LlmConfiguration config = service.createLlmConfig(
                    provider, "test-model", "key", "prompt", false, null, null, null, false, false, null);
            assertTrue(config.tasks().getFirst().getParameters().containsKey(expectedKey));
        }
    }

    // ==================== buildPostResponse ====================

    @Nested
    @DisplayName("buildPostResponse")
    class PostResponseTests {

        @Test
        @DisplayName("always includes output building instruction")
        void alwaysHasOutput() {
            var response = service.buildPostResponse(false, false);
            assertNotNull(response.getOutputBuildInstructions());
            assertFalse(response.getOutputBuildInstructions().isEmpty());
        }

        @Test
        @DisplayName("includes quickReply instructions when enabled")
        void quickRepliesEnabled() {
            var response = service.buildPostResponse(true, false);
            assertNotNull(response.getQrBuildInstructions());
            assertFalse(response.getQrBuildInstructions().isEmpty());
        }

        @Test
        @DisplayName("no quickReply instructions when disabled")
        void quickRepliesDisabled() {
            var response = service.buildPostResponse(false, false);
            assertNull(response.getQrBuildInstructions());
        }
    }

    // ==================== Validation ====================

    @Nested
    @DisplayName("setupAgent validation")
    class ValidationTests {

        @Test
        @DisplayName("throws when agent name is null")
        void nullAgentName() {
            var request = new SetupAgentRequest(null, "prompt", "openai", "gpt-4",
                    "key", null, null, null, null, null, null, null, null, null, null, null);
            assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.setupAgent(request));
        }

        @Test
        @DisplayName("throws when system prompt is blank")
        void blankPrompt() {
            var request = new SetupAgentRequest("Test Agent", "", "openai", "gpt-4",
                    "key", null, null, null, null, null, null, null, null, null, null, null);
            assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.setupAgent(request));
        }

        @Test
        @DisplayName("throws when cloud provider has no API key")
        void cloudProviderNoApiKey() {
            var request = new SetupAgentRequest("Test Agent", "prompt", "openai", "gpt-4",
                    null, null, null, null, null, null, null, null, null, null, null, null);
            assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.setupAgent(request));
        }

        @Test
        @DisplayName("does not throw for local provider without API key")
        void localProviderNoApiKey() {
            // ollama doesn't need an API key, but will fail at REST store call
            // — the validation itself should pass
            var request = new SetupAgentRequest("Test Agent", "prompt", "ollama", "llama3",
                    null, null, null, null, null, null, null, null, null, null, null, null);
            // Will throw AgentSetupException at the REST call level, not validation
            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.setupAgent(request));
            // Should NOT be "API key is required"
            assertFalse(ex.getMessage().contains("API key is required"));
        }

        @Test
        @DisplayName("an unusable approval pattern is refused BEFORE any resource is created")
        void invalidHitlConfigRefusedBeforeAnyResourceIsCreated() throws Exception {
            // Mirrors createApiAgent's own guard, added in the same place for the same
            // reason: without this, a bad pattern would surface only after the parser,
            // behaviour, LLM and workflow had all been created, leaving every one
            // orphaned. Asserted by proving no store was even asked for.
            var restInterfaceFactory = mock(IRestInterfaceFactory.class);
            var guardedService = new AgentSetupService(restInterfaceFactory,
                    mock(IRestAgentAdministration.class), mock(ISecretProvider.class), "http://localhost:11434");

            var hitl = new AgentConfiguration.HitlConfig();
            var toolApprovals = new ToolApprovalsConfig();
            toolApprovals.setRequireApproval(List.of("mcp:/agentstore/agents"));
            hitl.setToolApprovals(toolApprovals);

            var request = new SetupAgentRequest("Test Agent", "prompt", "openai", "gpt-4",
                    "key", null, null, null, null, null, null, null, null, null, hitl, null);

            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> guardedService.setupAgent(request));
            assertTrue(ex.getMessage().startsWith("Invalid hitlConfig:"), ex.getMessage());
            org.mockito.Mockito.verify(restInterfaceFactory, org.mockito.Mockito.never()).get(any());
        }

        @Test
        @DisplayName("a valid hitlConfig passes the up-front check and reaches resource creation")
        void validHitlConfigPassesTheUpFrontCheck() throws Exception {
            // Mutation guard for the test above: the guard must reject only what is
            // actually invalid.
            var restInterfaceFactory = mock(IRestInterfaceFactory.class);
            var guardedService = new AgentSetupService(restInterfaceFactory,
                    mock(IRestAgentAdministration.class), mock(ISecretProvider.class), "http://localhost:11434");

            var hitl = new AgentConfiguration.HitlConfig();
            var toolApprovals = new ToolApprovalsConfig();
            toolApprovals.setRequireApproval(List.of("http.post:*", "http.put:*", "http.delete:*"));
            toolApprovals.setExempt(List.of("http.get:*"));
            hitl.setToolApprovals(toolApprovals);

            var request = new SetupAgentRequest("Test Agent", "prompt", "openai", "gpt-4",
                    "key", null, null, null, null, null, null, null, null, null, hitl, null);

            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> guardedService.setupAgent(request));
            assertFalse(ex.getMessage().startsWith("Invalid hitlConfig:"),
                    "a valid gate must not be refused by the up-front check; got: " + ex.getMessage());
        }
    }

    // ==================== hitlConfig actually reaches the created agent
    // ====================

    /**
     * The up-front validation tests above prove a bad gate is refused before any
     * resource exists. Neither they, nor any other test in this file, prove the
     * other half: that a GOOD gate actually ends up on the
     * {@code AgentConfiguration} passed to {@code IRestAgentStore.createAgent} —
     * the one line (`agentConfig.setHitlConfig(request.hitlConfig())`) that is the
     * entire point of this field existing. Mocks every REST store on the minimal
     * path (no MCP servers, no intro message) so step 7 is actually reached.
     */
    @Nested
    @DisplayName("hitlConfig reaches the created agent")
    class HitlConfigWiringTests {

        private Response located(String location) {
            var response = mock(Response.class);
            when(response.getHeaderString("Location")).thenReturn(location);
            return response;
        }

        private IRestInterfaceFactory wireMinimalHappyPath(
                                                           org.mockito.ArgumentCaptor<AgentConfiguration> agentCaptor)
                throws Exception {
            var factory = mock(IRestInterfaceFactory.class);

            // Each Response built as its own statement, never as a nested
            // when(...)-inside-when(...) argument expression: Mockito's stubbing
            // is recorded through a single ongoing-stub slot, and a nested
            // when()/thenReturn() pair started before the outer one completes
            // leaves BOTH unfinished (UnfinishedStubbingException) — not a
            // compile error, only a test-time one, so this is worth spelling out.
            var parserResponse = located("/parserstore/parsers/000000000000000000000001?version=1");
            var parserStore = mock(IRestParserStore.class);
            when(parserStore.createParser(any())).thenReturn(parserResponse);
            when(factory.get(IRestParserStore.class)).thenReturn(parserStore);

            var ruleSetResponse = located("/rulestore/rulesets/000000000000000000000002?version=1");
            var ruleSetStore = mock(IRestRuleSetStore.class);
            when(ruleSetStore.createRuleSet(any())).thenReturn(ruleSetResponse);
            when(factory.get(IRestRuleSetStore.class)).thenReturn(ruleSetStore);

            var llmResponse = located("/llmstore/llms/000000000000000000000003?version=1");
            var llmStore = mock(IRestLlmStore.class);
            when(llmStore.createLlm(any())).thenReturn(llmResponse);
            when(factory.get(IRestLlmStore.class)).thenReturn(llmStore);

            var workflowResponse = located("/workflowstore/workflows/000000000000000000000004?version=1");
            var workflowStore = mock(IRestWorkflowStore.class);
            when(workflowStore.createWorkflow(any())).thenReturn(workflowResponse);
            when(factory.get(IRestWorkflowStore.class)).thenReturn(workflowStore);

            var agentResponse = located("/agentstore/agents/000000000000000000000005?version=1");
            var agentStore = mock(IRestAgentStore.class);
            when(agentStore.createAgent(agentCaptor.capture())).thenReturn(agentResponse);
            when(factory.get(IRestAgentStore.class)).thenReturn(agentStore);

            // patchDescriptor fires after every creation; an unstubbed mock returning
            // null for it is fine, but factory.get(...) still has to resolve the class.
            when(factory.get(IRestDocumentDescriptorStore.class))
                    .thenReturn(mock(IRestDocumentDescriptorStore.class));

            return factory;
        }

        @Test
        @DisplayName("a configured hitlConfig is set on the AgentConfiguration handed to createAgent")
        void hitlConfigReachesTheCreatedAgentConfiguration() throws Exception {
            var agentCaptor = org.mockito.ArgumentCaptor.forClass(AgentConfiguration.class);
            var factory = wireMinimalHappyPath(agentCaptor);
            var wiredService = new AgentSetupService(factory, mock(IRestAgentAdministration.class), mock(ISecretProvider.class),
                    "http://localhost:11434");

            var hitl = new AgentConfiguration.HitlConfig();
            var toolApprovals = new ToolApprovalsConfig();
            toolApprovals.setRequireApproval(List.of("http.post:*", "http.put:*", "http.delete:*"));
            toolApprovals.setExempt(List.of("http.get:*"));
            hitl.setToolApprovals(toolApprovals);

            // deploy=false: this test is about the AgentConfiguration handed to
            // createAgent, not about deployment, which would need an
            // IRestAgentAdministration mock too.
            var request = new SetupAgentRequest("Billing Agent", "You are helpful.", "anthropic", "claude-sonnet-4-6",
                    "sk-test", null, null, null, null, null, null, null, false, null, hitl, null);

            wiredService.setupAgent(request);

            assertSame(hitl, agentCaptor.getValue().getHitlConfig(),
                    "the exact hitlConfig from the request must reach the created agent, not a copy or null");
        }

        @Test
        @DisplayName("an absent hitlConfig leaves the created agent ungated — the pre-existing default")
        void absentHitlConfigLeavesTheAgentUngated() throws Exception {
            // The mirror of the test above: this field is opt-in. A caller that
            // supplies none must not have one silently invented for them — that
            // would be a correctness bug in the other direction.
            var agentCaptor = org.mockito.ArgumentCaptor.forClass(AgentConfiguration.class);
            var factory = wireMinimalHappyPath(agentCaptor);
            var wiredService = new AgentSetupService(factory, mock(IRestAgentAdministration.class), mock(ISecretProvider.class),
                    "http://localhost:11434");

            var request = new SetupAgentRequest("Billing Agent", "You are helpful.", "anthropic", "claude-sonnet-4-6",
                    "sk-test", null, null, null, null, null, null, null, false, null, null, null);

            wiredService.setupAgent(request);

            assertNull(agentCaptor.getValue().getHitlConfig());
        }
    }

    // ==================== setupAgent records and describes what it creates
    // ====================

    /**
     * Every document setupAgent creates has to be recorded for rollback and named
     * after the agent, on the full path: parser, behaviour, LLM, an MCP calls
     * config, an output set, the workflow and the agent. Each used to be written
     * out by hand at its own call site, so a step added later could miss either
     * half without any test noticing.
     */
    @Nested
    @DisplayName("setupAgent records and describes every created resource")
    class SetupAgentWritesTests {

        private static final String AGENT_NAME = "Billing Agent";
        private static final String PARSER_ID = "000000000000000000000001";
        private static final String RULES_ID = "000000000000000000000002";
        private static final String LLM_ID = "000000000000000000000003";
        private static final String MCP_ID = "000000000000000000000004";
        private static final String OUTPUT_ID = "000000000000000000000005";
        private static final String WORKFLOW_ID = "000000000000000000000006";
        private static final String AGENT_ID = "000000000000000000000007";

        private IRestParserStore parserStore;
        private IRestRuleSetStore ruleSetStore;
        private IRestLlmStore llmStore;
        private IRestMcpCallsStore mcpCallsStore;
        private IRestOutputStore outputStore;
        private IRestWorkflowStore workflowStore;
        private IRestAgentStore agentStore;
        private IRestDocumentDescriptorStore descriptorStore;
        private IRestAgentAdministration wiredAdmin;
        private AgentSetupService wiredService;

        private Response located(String location) {
            var response = mock(Response.class);
            when(response.getHeaderString("Location")).thenReturn(location);
            return response;
        }

        @BeforeEach
        void wireStores() throws Exception {
            var factory = mock(IRestInterfaceFactory.class);
            parserStore = mock(IRestParserStore.class);
            ruleSetStore = mock(IRestRuleSetStore.class);
            llmStore = mock(IRestLlmStore.class);
            mcpCallsStore = mock(IRestMcpCallsStore.class);
            outputStore = mock(IRestOutputStore.class);
            workflowStore = mock(IRestWorkflowStore.class);
            agentStore = mock(IRestAgentStore.class);
            descriptorStore = mock(IRestDocumentDescriptorStore.class);
            when(factory.get(IRestParserStore.class)).thenReturn(parserStore);
            when(factory.get(IRestRuleSetStore.class)).thenReturn(ruleSetStore);
            when(factory.get(IRestLlmStore.class)).thenReturn(llmStore);
            when(factory.get(IRestMcpCallsStore.class)).thenReturn(mcpCallsStore);
            when(factory.get(IRestOutputStore.class)).thenReturn(outputStore);
            when(factory.get(IRestWorkflowStore.class)).thenReturn(workflowStore);
            when(factory.get(IRestAgentStore.class)).thenReturn(agentStore);
            when(factory.get(IRestDocumentDescriptorStore.class)).thenReturn(descriptorStore);

            // One Response per statement: a when(...) nested in another's argument
            // leaves both stubbings unfinished (see HitlConfigWiringTests).
            var parser = located("eddi://ai.labs.parser/parserstore/parsers/" + PARSER_ID + "?version=1");
            when(parserStore.createParser(any())).thenReturn(parser);
            var rules = located("eddi://ai.labs.rules/rulestore/rulesets/" + RULES_ID + "?version=1");
            when(ruleSetStore.createRuleSet(any())).thenReturn(rules);
            var llm = located("eddi://ai.labs.llm/llmstore/llms/" + LLM_ID + "?version=1");
            when(llmStore.createLlm(any())).thenReturn(llm);
            var mcpCalls = located("eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/" + MCP_ID + "?version=1");
            when(mcpCallsStore.createMcpCalls(any())).thenReturn(mcpCalls);
            var output = located("eddi://ai.labs.output/outputstore/outputsets/" + OUTPUT_ID + "?version=1");
            when(outputStore.createOutputSet(any())).thenReturn(output);
            var workflow = located("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1");
            when(workflowStore.createWorkflow(any())).thenReturn(workflow);
            var agent = located("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID + "?version=1");
            when(agentStore.createAgent(any())).thenReturn(agent);

            wiredAdmin = mock(IRestAgentAdministration.class);
            wiredService = new AgentSetupService(factory, wiredAdmin, mock(ISecretProvider.class), "http://localhost:11434");
        }

        /** Full path: an intro message adds the output set, one URL an MCP config. */
        private SetupAgentRequest fullRequest() {
            return new SetupAgentRequest(AGENT_NAME, "You are helpful.", "ollama", "llama3", null, null, "Hello!", null, null, null, null,
                    "https://mcp.example.com/mcp", false, null, null, null);
        }

        @Test
        @DisplayName("each created document gets the agent's name on its descriptor, once")
        void everyCreatedResourceIsDescribed() throws Exception {
            wiredService.setupAgent(fullRequest());

            var ids = ArgumentCaptor.forClass(String.class);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<PatchInstruction<DocumentDescriptor>> patches = ArgumentCaptor.forClass(PatchInstruction.class);
            verify(descriptorStore, times(7)).patchDescriptor(ids.capture(), eq(1), patches.capture());
            assertEquals(List.of(PARSER_ID, RULES_ID, LLM_ID, MCP_ID, OUTPUT_ID, WORKFLOW_ID, AGENT_ID), ids.getAllValues());
            for (var patch : patches.getAllValues()) {
                assertEquals(PatchInstruction.PatchOperation.SET, patch.getOperation());
                assertEquals(AGENT_NAME, patch.getDocument().getName());
            }
        }

        @Test
        @DisplayName("each created document is reported in the result under its location key")
        void everyCreatedResourceIsRecorded() throws Exception {
            var resources = wiredService.setupAgent(fullRequest()).resources();

            assertEquals("eddi://ai.labs.parser/parserstore/parsers/" + PARSER_ID + "?version=1", resources.get("parserLocation"));
            assertEquals("eddi://ai.labs.rules/rulestore/rulesets/" + RULES_ID + "?version=1", resources.get("behaviorLocation"));
            assertEquals("eddi://ai.labs.llm/llmstore/llms/" + LLM_ID + "?version=1", resources.get("langchainLocation"));
            assertEquals("eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/" + MCP_ID + "?version=1", resources.get("mcpCallsLocation_1"));
            assertEquals("eddi://ai.labs.output/outputstore/outputsets/" + OUTPUT_ID + "?version=1", resources.get("outputLocation"));
            assertEquals("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1", resources.get("packageLocation"));
            assertEquals("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID + "?version=1", resources.get("agentLocation"));
        }

        @Test
        @DisplayName("a failure at the workflow step deletes everything created before it, newest first")
        void workflowFailureRollsBackInReverseCreationOrder() {
            when(workflowStore.createWorkflow(any())).thenThrow(new RuntimeException("workflow store down"));

            assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest()));

            InOrder rollback = inOrder(outputStore, mcpCallsStore, llmStore, ruleSetStore, parserStore);
            rollback.verify(outputStore).deleteOutputSet(OUTPUT_ID, 1, true);
            rollback.verify(mcpCallsStore).deleteMcpCalls(MCP_ID, 1, true);
            rollback.verify(llmStore).deleteLlm(LLM_ID, 1, true);
            rollback.verify(ruleSetStore).deleteRuleSet(RULES_ID, 1, true);
            rollback.verify(parserStore).deleteParser(PARSER_ID, 1, true);
            verify(agentStore, never()).createAgent(any());
        }

        /**
         * create_sub_agent's provenance. The create endpoint drops a dynamicOrigin from
         * every body (this POST travels the REST loopback like any client's), so the
         * marker is recorded in-process on the version just created.
         */
        @Nested
        @DisplayName("dynamicOrigin")
        class DynamicOriginStamp {

            private final AgentConfiguration.DynamicOrigin origin = new AgentConfiguration.DynamicOrigin("parent", "conv-1", "gc-1",
                    "user-1");
            private IAgentStore inProcessStore;
            private IDocumentDescriptorStore inProcessDescriptors;

            @BeforeEach
            void inProcessStore() throws Exception {
                inProcessStore = mock(IAgentStore.class);
                wiredService.agentStore = inProcessStore;
                when(inProcessStore.stampDynamicOrigin(AGENT_ID, 1, origin)).thenReturn(2);
                inProcessDescriptors = mock(IDocumentDescriptorStore.class);
                wiredService.documentDescriptorStore = inProcessDescriptors;
                var descriptor = new DocumentDescriptor();
                descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID + "?version=1"));
                when(inProcessDescriptors.readDescriptor(AGENT_ID, 1)).thenReturn(descriptor);
            }

            private SetupAgentRequest deployingRequest() {
                return new SetupAgentRequest(AGENT_NAME, "You are helpful.", "ollama", "llama3", null, null, "Hello!", null, null, null, null,
                        "https://mcp.example.com/mcp", true, null, null, null);
            }

            /**
             * The stamp writes version 2. A PUT that read version 1 is then refused, but
             * only if everything after the stamp works on version 2: the deploy, the
             * rollback receipt and the descriptor the listings and version 0 read.
             */
            @Test
            @DisplayName("the marked version is the one deployed, recorded for rollback and described")
            void markedVersionIsDeployedRecordedAndDescribed() throws Exception {
                SetupResult result = wiredService.setupAgent(deployingRequest(), origin);

                verify(wiredAdmin).deployAgent(any(), eq(AGENT_ID), eq(2), anyBoolean(), anyBoolean());
                verify(wiredAdmin, never()).deployAgent(any(), eq(AGENT_ID), eq(1), anyBoolean(), anyBoolean());
                assertEquals("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID + "?version=2", result.resources().get("agentLocation"));
                var moved = ArgumentCaptor.forClass(DocumentDescriptor.class);
                verify(inProcessDescriptors).updateDescriptor(eq(AGENT_ID), eq(1), moved.capture(), any());
                assertEquals(URI.create("eddi://ai.labs.agent/agentstore/agents/" + AGENT_ID + "?version=2"), moved.getValue().getResource());
                assertNotNull(moved.getValue().getLastModifiedOn());
            }

            @Test
            @DisplayName("a failure after the stamp rolls back the marked version, not the replaced one")
            void failureAfterStampDeletesMarkedVersion() throws Exception {
                when(inProcessDescriptors.updateDescriptor(eq(AGENT_ID), eq(1), any(), any()))
                        .thenThrow(new IResourceStore.ResourceStoreException("down"));

                assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest(), origin));

                verify(agentStore).deleteAgent(AGENT_ID, 2, true, false);
                verify(agentStore, never()).deleteAgent(AGENT_ID, 1, true, false);
                verify(parserStore).deleteParser(PARSER_ID, 1, true);
            }

            @Test
            @DisplayName("without an in-process descriptor store the setup fails and rolls back")
            void missingDescriptorStoreFails() {
                wiredService.documentDescriptorStore = null;

                assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest(), origin));

                verify(agentStore).deleteAgent(AGENT_ID, 1, true, false);
            }

            /**
             * A delete that committed but answered with an error leaves no agent to
             * protect, so the dependencies and the vaulted secret are removed after all.
             */
            @Test
            @DisplayName("an agent delete that failed but left no agent carries the rollback on")
            void goneAgentLetsRollbackContinue() throws Exception {
                doThrow(new IResourceStore.ResourceModifiedException("replaced")).when(inProcessStore).stampDynamicOrigin(AGENT_ID, 1,
                        origin);
                when(agentStore.deleteAgent(AGENT_ID, 1, true, false)).thenThrow(new RuntimeException("response lost"));
                when(inProcessStore.getNewestVersionIncludingDeleted(AGENT_ID))
                        .thenThrow(new IResourceStore.ResourceNotFoundException("no version left"));

                assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest(), origin));

                verify(workflowStore).deleteWorkflow(WORKFLOW_ID, 1, true, false);
                verify(parserStore).deleteParser(PARSER_ID, 1, true);
            }

            @Test
            @DisplayName("is stamped in-process on the created version, and not sent in the create body")
            void stampedInProcessNotSent() throws Exception {
                wiredService.setupAgent(fullRequest(), origin);

                var sent = ArgumentCaptor.forClass(AgentConfiguration.class);
                verify(agentStore).createAgent(sent.capture());
                assertNull(sent.getValue().getDynamicOrigin());
                verify(inProcessStore).stampDynamicOrigin(AGENT_ID, 1, origin);
            }

            @Test
            @DisplayName("an agent a person set up gets no marker")
            void noOriginNoStamp() throws Exception {
                wiredService.setupAgent(fullRequest());

                verify(inProcessStore, never()).stampDynamicOrigin(anyString(), anyInt(), any());
            }

            @Test
            @DisplayName("a failed stamp rolls the agent back rather than leaving an unmarked sub-agent")
            void failedStampRollsBack() throws Exception {
                doThrow(new IResourceStore.ResourceModifiedException("replaced")).when(inProcessStore).stampDynamicOrigin(AGENT_ID, 1,
                        origin);

                assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest(), origin));

                verify(agentStore).deleteAgent(AGENT_ID, 1, true, false);
                verify(parserStore).deleteParser(PARSER_ID, 1, true);
            }

            @Test
            @DisplayName("a refused agent delete keeps the documents and the secret the surviving agent may reference")
            void refusedAgentDeleteKeepsDependencies() throws Exception {
                doThrow(new IResourceStore.ResourceModifiedException("replaced")).when(inProcessStore).stampDynamicOrigin(AGENT_ID, 1,
                        origin);
                when(agentStore.deleteAgent(AGENT_ID, 1, true, false)).thenThrow(new RuntimeException("stale: agent is at version 2"));
                when(inProcessStore.getNewestVersionIncludingDeleted(AGENT_ID)).thenReturn(2);

                assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest(), origin));

                verify(agentStore).deleteAgent(AGENT_ID, 1, true, false);
                verify(workflowStore, never()).deleteWorkflow(anyString(), anyInt(), anyBoolean(), anyBoolean());
                verify(parserStore, never()).deleteParser(anyString(), anyInt(), anyBoolean());
                verify(ruleSetStore, never()).deleteRuleSet(anyString(), anyInt(), anyBoolean());
                verify(llmStore, never()).deleteLlm(anyString(), anyInt(), anyBoolean());
                verify(mcpCallsStore, never()).deleteMcpCalls(anyString(), anyInt(), anyBoolean());
                verify(outputStore, never()).deleteOutputSet(anyString(), anyInt(), anyBoolean());
            }

            @Test
            @DisplayName("without an in-process store the setup fails and rolls back instead of skipping the marker")
            void missingInProcessStoreFails() {
                wiredService.agentStore = null;

                assertThrows(AgentSetupService.AgentSetupException.class, () -> wiredService.setupAgent(fullRequest(), origin));

                verify(agentStore).deleteAgent(AGENT_ID, 1, true, false);
            }
        }
    }

    // ==================== createApiAgent validation ====================

    @Nested
    @DisplayName("createApiAgent validation")
    class CreateApiAgentValidationTests {

        @Test
        @DisplayName("throws when agentName is null")
        void nullAgentName() {
            var request = new CreateApiAgentRequest(
                    null, "prompt", "openapi: 3.0", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, null, null, null, null, null);
            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.createApiAgent(request));
            assertTrue(ex.getMessage().contains("Agent name is required"));
        }

        @Test
        @DisplayName("throws when systemPrompt is blank")
        void blankSystemPrompt() {
            var request = new CreateApiAgentRequest(
                    "My Agent", "   ", "openapi: 3.0", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, null, null, null, null, null);
            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.createApiAgent(request));
            assertTrue(ex.getMessage().contains("System prompt is required"));
        }

        @Test
        @DisplayName("throws when openApiSpec is blank")
        void blankOpenApiSpec() {
            var request = new CreateApiAgentRequest(
                    "My Agent", "You are helpful", "", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, null, null, null, null, null);
            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.createApiAgent(request));
            assertTrue(ex.getMessage().contains("OpenAPI spec is required"));
        }

        @Test
        @DisplayName("throws when cloud provider has no API key")
        void cloudProviderNoApiKey() {
            var request = new CreateApiAgentRequest(
                    "My Agent", "You are helpful", "openapi: 3.0", "openai", "gpt-4",
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null);
            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> service.createApiAgent(request));
            assertTrue(ex.getMessage().contains("API key is required"));
        }

        /**
         * Runs BEFORE the OpenAPI parse and any resource creation — the invalid spec
         * text here would itself throw later, so reaching the iterations message proves
         * the up-front ordering. Both bounds, because each fails differently in
         * production: 0 is a loop that never runs (an agent that can never call a
         * tool), an absurd value is a cost and latency hazard per turn.
         */
        @Test
        @DisplayName("maxToolIterations outside 1..MAX is refused before any resource is created")
        void maxToolIterationsOutOfRangeRefusedUpFront() {
            for (int bad : new int[]{0, -1, AgentSetupService.MAX_TOOL_ITERATIONS + 1}) {
                var request = new CreateApiAgentRequest(
                        "My Agent", "You are helpful", "not-even-openapi", "openai", "gpt-4",
                        "sk-key", null, null, null, null, null, null, null, null, null, null, bad, null, null);
                var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                        () -> service.createApiAgent(request), "value " + bad + " must be rejected");
                assertTrue(ex.getMessage().contains("maxToolIterations"),
                        "the message must name the offending field, got: " + ex.getMessage());
                assertTrue(ex.getMessage().contains(String.valueOf(AgentSetupService.MAX_TOOL_ITERATIONS)),
                        "the message must state the actual bound, got: " + ex.getMessage());
            }
        }

        /**
         * Both bounds must be ACCEPTED, not just the outside rejected: a {@code >} →
         * {@code >=} regression would refuse exactly
         * {@link AgentSetupService#MAX_TOOL_ITERATIONS} — the value the Manager
         * provisions the operator with — while every rejection test stays green. The
         * invalid spec text guarantees a later failure whose message must NOT be about
         * the iterations bound.
         */
        @Test
        @DisplayName("maxToolIterations at 1 and at MAX passes validation")
        void maxToolIterationsBoundariesAccepted() {
            for (int ok : new int[]{1, AgentSetupService.MAX_TOOL_ITERATIONS}) {
                var request = new CreateApiAgentRequest(
                        "My Agent", "You are helpful", "not-even-openapi", "openai", "gpt-4",
                        "sk-key", null, null, null, null, null, null, null, null, null, null, ok, null, null);
                var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                        () -> service.createApiAgent(request), "value " + ok + " must reach the spec parse");
                assertFalse(ex.getMessage().contains("maxToolIterations"),
                        "boundary value " + ok + " must pass validation; failed with: " + ex.getMessage());
            }
        }

        @Test
        @DisplayName("an unusable approval pattern is refused BEFORE any resource is created")
        void invalidHitlConfigRefusedBeforeAnyResourceIsCreated() throws Exception {
            // AgentStore.create validates hitlConfig too — but that runs at step 7, so
            // without the up-front check a bad pattern would surface only after the
            // apicalls, parser, behaviour, LLM and workflow had been created, leaving
            // all five orphaned. Asserted by proving no store was even asked for.
            var restInterfaceFactory = mock(IRestInterfaceFactory.class);
            var guardedService = new AgentSetupService(restInterfaceFactory,
                    mock(IRestAgentAdministration.class), mock(ISecretProvider.class), "http://localhost:11434");

            var hitl = new AgentConfiguration.HitlConfig();
            var toolApprovals = new ToolApprovalsConfig();
            // 'mcp' tools carry no endpoint, so this pattern can never match — it would
            // save as a gate that gates nothing.
            toolApprovals.setRequireApproval(List.of("mcp:/agentstore/agents"));
            hitl.setToolApprovals(toolApprovals);

            var request = new CreateApiAgentRequest(
                    "My Agent", "You are helpful", "openapi: 3.0", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, hitl, null, null, null, null);

            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> guardedService.createApiAgent(request));
            assertTrue(ex.getMessage().startsWith("Invalid hitlConfig:"), ex.getMessage());
            org.mockito.Mockito.verify(restInterfaceFactory, org.mockito.Mockito.never()).get(any());
        }

        @Test
        @DisplayName("an invalid MCP server URL is refused BEFORE any resource is created")
        void invalidMcpUrlRefusedBeforeAnyResourceIsCreated() throws Exception {
            // McpCallsConfiguration.validate() rejects a non-http(s) URL at save time, so
            // without the up-front sweep the SECOND bad URL would abort with the first
            // one's resource already persisted — plus, on this path, the apicalls,
            // parser, behaviour and LLM resources.
            var restInterfaceFactory = mock(IRestInterfaceFactory.class);
            var guardedService = new AgentSetupService(restInterfaceFactory,
                    mock(IRestAgentAdministration.class), mock(ISecretProvider.class), "http://localhost:11434");

            var request = new CreateApiAgentRequest(
                    "My Agent", "You are helpful", "openapi: 3.0", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, null,
                    "https://good.example.com/mcp,ftp://bad.example.com/mcp", null, null, null);

            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> guardedService.createApiAgent(request));
            assertTrue(ex.getMessage().startsWith("Invalid mcpServerUrls entry"), ex.getMessage());
            assertTrue(ex.getMessage().contains("ftp://bad.example.com/mcp"), ex.getMessage());
            org.mockito.Mockito.verify(restInterfaceFactory, org.mockito.Mockito.never()).get(any());
        }

        @Test
        @DisplayName("valid MCP server URLs pass the up-front check")
        void validMcpUrlsPassTheUpFrontCheck() throws Exception {
            var restInterfaceFactory = mock(IRestInterfaceFactory.class);
            var guardedService = new AgentSetupService(restInterfaceFactory,
                    mock(IRestAgentAdministration.class), mock(ISecretProvider.class), "http://localhost:11434");

            var request = new CreateApiAgentRequest(
                    "My Agent", "You are helpful", "openapi: 3.0", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, null,
                    "https://a.example.com/mcp, https://b.example.com/mcp", null, null, null);

            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> guardedService.createApiAgent(request));
            assertFalse(ex.getMessage().startsWith("Invalid mcpServerUrls entry"),
                    "valid URLs must not be refused; got: " + ex.getMessage());
        }

        @Test
        @DisplayName("a valid hitlConfig passes the up-front check and reaches resource creation")
        void validHitlConfigPassesTheUpFrontCheck() throws Exception {
            // Mutation guard for the test above: the guard must reject only what is
            // actually invalid. A valid gate proceeds past validation into the REST
            // calls (which fail here for want of a store — a different failure).
            var restInterfaceFactory = mock(IRestInterfaceFactory.class);
            var guardedService = new AgentSetupService(restInterfaceFactory,
                    mock(IRestAgentAdministration.class), mock(ISecretProvider.class), "http://localhost:11434");

            var hitl = new AgentConfiguration.HitlConfig();
            var toolApprovals = new ToolApprovalsConfig();
            toolApprovals.setRequireApproval(List.of("http.post:*", "http.put:*", "http.delete:*"));
            toolApprovals.setExempt(List.of("http.get:*"));
            hitl.setToolApprovals(toolApprovals);

            var request = new CreateApiAgentRequest(
                    "My Agent", "You are helpful", "openapi: 3.0", "openai", "gpt-4",
                    "sk-key", null, null, null, null, null, null, null, null, hitl, null, null, null, null);

            var ex = assertThrows(AgentSetupService.AgentSetupException.class,
                    () -> guardedService.createApiAgent(request));
            assertFalse(ex.getMessage().startsWith("Invalid hitlConfig:"),
                    "a valid gate must not be refused by the up-front check; got: " + ex.getMessage());
        }
    }

    // ==================== deployAndWait ====================

    @Nested
    @DisplayName("deployAndWait")
    class DeployAndWaitTests {

        IRestAgentAdministration agentAdmin;
        AgentSetupService deployService;

        @BeforeEach
        void setUp() {
            agentAdmin = mock(IRestAgentAdministration.class);
            deployService = new AgentSetupService(
                    mock(IRestInterfaceFactory.class), agentAdmin,
                    mock(ISecretProvider.class), "http://localhost:11434");
        }

        @Test
        @DisplayName("HTTP 200 with READY status → deployed=true")
        void http200Ready() {
            Response response = mock(Response.class);
            when(response.getStatus()).thenReturn(200);
            when(response.getEntity()).thenReturn(Map.of("status", "READY"));
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenReturn(response);

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);
            assertEquals(true, result.get("deployed"));
            assertEquals("READY", result.get("deploymentStatus"));
        }

        @Test
        @DisplayName("HTTP 200 with non-READY status → deployed=false, has deployWarning")
        void http200NotReady() {
            Response response = mock(Response.class);
            when(response.getStatus()).thenReturn(200);
            when(response.getEntity()).thenReturn(Map.of("status", "ERROR"));
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenReturn(response);

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);
            assertEquals(false, result.get("deployed"));
            assertNotNull(result.get("deployWarning"));
        }

        @Test
        @DisplayName("HTTP 200 parse error → deployed=false")
        void http200ParseError() {
            Response response = mock(Response.class);
            when(response.getStatus()).thenReturn(200);
            when(response.getEntity()).thenThrow(new ClassCastException("bad entity"));
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenReturn(response);

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);
            assertEquals(false, result.get("deployed"));
            assertEquals("UNKNOWN", result.get("deploymentStatus"));
            assertNotNull(result.get("deployWarning"));
        }

        @Test
        @DisplayName("HTTP 202 → deployed=false, IN_PROGRESS")
        void http202() {
            Response response = mock(Response.class);
            when(response.getStatus()).thenReturn(202);
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenReturn(response);

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);
            assertEquals(false, result.get("deployed"));
            assertEquals("IN_PROGRESS", result.get("deploymentStatus"));
        }

        @Test
        @DisplayName("other HTTP status → deployed=false, deployError")
        void otherHttpStatus() {
            Response response = mock(Response.class);
            when(response.getStatus()).thenReturn(500);
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenReturn(response);

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);
            assertEquals(false, result.get("deployed"));
            assertNotNull(result.get("deployError"));
            assertTrue(result.get("deployError").toString().contains("500"));
        }

        @Test
        @DisplayName("exception during deploy → deployed=false, deployError")
        void deployException() {
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenThrow(new RuntimeException("connection refused"));

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);
            assertEquals(false, result.get("deployed"));
            assertEquals("Deployment failed. Check server logs for details.", result.get("deployError"),
                    "an unrecognised failure must not leak its own message into the setup result");
        }

        /**
         * {@code agentAdmin} is the CDI bean here, not an HTTP proxy, so no exception
         * mapper runs and the quota reason would otherwise be replaced by "check the
         * logs" — leaving an agent designer, or a model creating a sub-agent, with
         * nothing to act on.
         */
        @Test
        @DisplayName("an over-quota refusal surfaces its actionable reason verbatim")
        void deployQuotaExceeded_surfacesTheReason() {
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenThrow(new QuotaExceededException("Agent limit reached (5); undeploy an agent first"));

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);

            assertEquals(false, result.get("deployed"));
            assertEquals("Agent limit reached (5); undeploy an agent first", result.get("deployError"));
        }

        /**
         * The {@code QuotaRefusal} marker regression: the accounting-outage refusal is
         * a <em>sibling</em> of {@code QuotaExceededException} (it had to extend
         * {@code RejectedExecutionException}), so a {@code catch} naming only the
         * latter dropped a quota-store outage into the generic branch.
         */
        @Test
        @DisplayName("a quota-store outage surfaces its reason too, not the generic message")
        void deployQuotaAccountingUnavailable_surfacesTheReason() {
            when(agentAdmin.deployAgent(any(), anyString(), anyInt(), anyBoolean(), anyBoolean()))
                    .thenThrow(new QuotaAccountingUnavailableException(
                            "Quota accounting unavailable — denying request for safety"));

            var result = deployService.deployAndWait(Deployment.Environment.test, "agent1", 1);

            assertEquals(false, result.get("deployed"));
            assertEquals("Quota accounting unavailable — denying request for safety", result.get("deployError"));
        }
    }

    // ==================== createWorkflowConfig (null parser) ====================

    @Nested
    @DisplayName("createWorkflowConfig with null parser")
    class WorkflowConfigNullParserTests {

        @Test
        @DisplayName("null parserLocation omits parser step")
        void nullParserOmitsStep() {
            WorkflowConfiguration config = service.createWorkflowConfig(
                    null, "/rules/r1", null, null, "/llm/l1", null);
            var steps = config.getWorkflowSteps();
            // behavior + langchain = 2 (no parser)
            assertEquals(2, steps.size());
            assertTrue(steps.get(0).getType().toString().contains("behavior"));
            assertTrue(steps.get(1).getType().toString().contains("llm"));
        }
    }

    // ==================== createLlmConfig additional providers
    // ====================

    @Nested
    @DisplayName("createLlmConfig — additional providers")
    class LlmConfigAdditionalProviderTests {

        @Test
        @DisplayName("jlama with null apiKey → no authToken param")
        void jlamaNullApiKey() {
            LlmConfiguration config = service.createLlmConfig(
                    "jlama", "my-model", null, "prompt", false, null, null, null, false, false, null);
            var params = config.tasks().getFirst().getParameters();
            assertEquals("my-model", params.get("modelName"));
            assertFalse(params.containsKey("authToken"));
        }

        @Test
        @DisplayName("azure-openai with baseUrl → has endpoint")
        void azureOpenaiEndpoint() {
            LlmConfiguration config = service.createLlmConfig(
                    "azure-openai", "gpt-4", "key", "prompt", false, null,
                    "https://my-azure.openai.azure.com", null, false, false, null);
            var params = config.tasks().getFirst().getParameters();
            assertEquals("https://my-azure.openai.azure.com", params.get("endpoint"));
        }

        @Test
        @DisplayName("azure-openai with promptResponseJson → convertToObject, no builder responseFormat")
        void azureOpenaiResponseFormat() {
            String json = AgentSetupService.buildPromptResponseJson(true, false);
            LlmConfiguration config = service.createLlmConfig(
                    "azure-openai", "gpt-4", "key", "prompt", false, null, null,
                    json, true, false, null);
            var params = config.tasks().getFirst().getParameters();
            assertNull(params.get("responseFormat"));
            assertEquals("true", params.get("convertToObject"));
        }

        @Test
        @DisplayName("oracle-genai → has modelName, no apiKey")
        void oracleGenai() {
            LlmConfiguration config = service.createLlmConfig(
                    "oracle-genai", "cohere.command-r", null, "prompt", false, null, null, null, false, false, null);
            var params = config.tasks().getFirst().getParameters();
            assertEquals("cohere.command-r", params.get("modelName"));
            assertFalse(params.containsKey("apiKey"));
        }

        @Test
        @DisplayName("default provider with baseUrl → has baseUrl")
        void defaultProviderBaseUrl() {
            LlmConfiguration config = service.createLlmConfig(
                    "some-custom-provider", "my-model", "key", "prompt", false, null,
                    "https://custom-host.example.com", null, false, false, null);
            var params = config.tasks().getFirst().getParameters();
            assertEquals("https://custom-host.example.com", params.get("baseUrl"));
        }

        @Test
        @DisplayName("conversationHistoryLimit is always 10")
        void conversationHistoryLimit() {
            LlmConfiguration config = service.createLlmConfig(
                    "openai", "gpt-4", "key", "prompt", false, null, null, null, false, false, null);
            assertEquals(10, config.tasks().getFirst().getConversationHistoryLimit());
        }
    }
}
