/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import static org.mockito.Mockito.withSettings;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.exceptions.WorkflowConfigurationException;
import ai.labs.eddi.engine.memory.*;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.Task;
import ai.labs.eddi.modules.llm.tools.impl.*;
import ai.labs.eddi.modules.output.model.types.TextOutputItem;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.utils.LogCaptureSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Method;
import java.net.URI;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link LlmTask}. Covers getId, getType, execute early-return
 * paths, configure scenarios, getExtensionDescriptor, and private helper
 * methods via reflection.
 */
class LlmTaskTest {

    // === Constructor dependencies ===
    @Mock
    private IResourceClientLibrary resourceClientLibrary;
    @Mock
    private IDataFactory dataFactory;
    @Mock
    private IMemoryItemConverter memoryItemConverter;
    @Mock
    private ITemplatingEngine templatingEngine;
    @Mock
    private IJsonSerialization jsonSerialization;
    @Mock
    private PrePostUtils prePostUtils;
    @Mock
    private ChatModelRegistry chatModelRegistry;
    @Mock
    private IApiCallExecutor apiCallExecutor;
    @Mock
    private IAgentStore restAgentStore;
    @Mock
    private IWorkflowStore restWorkflowStore;
    @Mock
    private RagContextProvider ragContextProvider;
    @Mock
    private TokenCounterFactory tokenCounterFactory;
    @Mock
    private ConversationSummarizer conversationSummarizer;
    @Mock
    private PromptSnippetService promptSnippetService;
    @Mock
    private GlobalVariableResolver globalVariableResolver;
    @Mock
    private CounterweightService counterweightService;
    @Mock
    private IdentityMaskingService identityMaskingService;

    // === Memory mocks ===
    @Mock
    private IConversationMemory memory;
    @Mock
    private IWritableConversationStep currentStep;

    private LlmTask llmTask;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        llmTask = new LlmTask(
                resourceClientLibrary, dataFactory, memoryItemConverter,
                templatingEngine, jsonSerialization, prePostUtils, chatModelRegistry,
                apiCallExecutor, restAgentStore, restWorkflowStore,
                ragContextProvider, tokenCounterFactory,
                conversationSummarizer,
                promptSnippetService,
                globalVariableResolver,
                counterweightService,
                identityMaskingService,
                mock(AgentOrchestrator.class), new ConversationHistoryBuilder(),
                new SimpleMeterRegistry(), new CallerIdentityContext(null, null));
    }

    // ====================================================================
    // 1. getId()
    // ====================================================================

    @Test
    void getId_returnsCorrectTaskId() {
        TaskId id = llmTask.getId();
        assertEquals(new TaskId("ai.labs.llm"), id);
    }

    // ====================================================================
    // 2. getType()
    // ====================================================================

    @Test
    void getType_returnsLangchain() {
        assertEquals("langchain", llmTask.getType());
    }

    // ====================================================================
    // 3. execute — null latestData (actions) → returns early
    // ====================================================================

    @Test
    void execute_nullLatestData_returnsEarlyNoException() throws Exception {
        doReturn(currentStep).when(memory).getCurrentStep();
        doReturn(null).when(currentStep).getLatestData(MemoryKeys.ACTIONS);

        LlmConfiguration config = new LlmConfiguration(List.of());

        // Should return without error
        assertDoesNotThrow(() -> llmTask.execute(memory, config));

        // memoryItemConverter should never be called because we returned early
        verify(memoryItemConverter, never()).convert(any());
    }

    // ====================================================================
    // 4. execute — null actions result → returns early
    // ====================================================================

    @SuppressWarnings("unchecked")
    @Test
    void execute_nullActionsResult_returnsEarly() throws Exception {
        doReturn(currentStep).when(memory).getCurrentStep();

        IData<List<String>> actionsData = mock(IData.class);
        doReturn(actionsData).when(currentStep).getLatestData(MemoryKeys.ACTIONS);
        doReturn(null).when(actionsData).getResult();

        // memoryItemConverter.convert will be called before the null-check on actions
        // result
        doReturn(new HashMap<>()).when(memoryItemConverter).convert(any());
        doReturn(Map.of()).when(promptSnippetService).getForAgent(any());
        doReturn(Map.of()).when(globalVariableResolver).getTemplateData();

        LlmConfiguration config = new LlmConfiguration(List.of());

        assertDoesNotThrow(() -> llmTask.execute(memory, config));

        // No task should have been processed — verify no data stored
        verify(currentStep, never()).storeData(any());
    }

    // ====================================================================
    // 5. execute — actions don't match any task → no task output stored
    // ====================================================================

    @SuppressWarnings("unchecked")
    @Test
    void execute_actionsDoNotMatchAnyTask_noOutputStored() throws Exception {
        doReturn(currentStep).when(memory).getCurrentStep();

        IData<List<String>> actionsData = mock(IData.class);
        doReturn(actionsData).when(currentStep).getLatestData(MemoryKeys.ACTIONS);
        doReturn(List.of("someAction")).when(actionsData).getResult();

        doReturn(new HashMap<>()).when(memoryItemConverter).convert(any());
        doReturn(Map.of()).when(promptSnippetService).getForAgent(any());
        doReturn(Map.of()).when(globalVariableResolver).getTemplateData();

        // Task that only matches "otherAction"
        Task task = new Task();
        task.setActions(List.of("otherAction"));
        task.setId("test");
        task.setType("openai");
        task.setParameters(Map.of("systemMessage", "hello"));

        LlmConfiguration config = new LlmConfiguration(List.of(task));

        assertDoesNotThrow(() -> llmTask.execute(memory, config));

        // No storeData should be called because no task matched
        verify(currentStep, never()).storeData(any());
    }

    // ====================================================================
    // 6. execute — actions match via wildcard "*" → task executed
    // (tests up to the point of model invocation, which would need
    // a full ChatModel mock chain)
    // ====================================================================

    @SuppressWarnings("unchecked")
    @Test
    void execute_wildcardMatchTriggersTask() throws Exception {
        doReturn(currentStep).when(memory).getCurrentStep();

        IData<List<String>> actionsData = mock(IData.class);
        doReturn(actionsData).when(currentStep).getLatestData(MemoryKeys.ACTIONS);
        doReturn(List.of("anyAction")).when(actionsData).getResult();

        Map<String, Object> templateData = new HashMap<>();
        doReturn(templateData).when(memoryItemConverter).convert(any());
        doReturn(Map.of()).when(promptSnippetService).getForAgent(any());
        doReturn(Map.of()).when(globalVariableResolver).getTemplateData();

        // Return input string unchanged for template processing
        doReturn("hello").when(templatingEngine).processTemplate(anyString(), any());

        // Identity masking + counterweight pass-through
        doReturn("hello").when(identityMaskingService).apply(anyString(), any());
        doReturn("hello").when(counterweightService).apply(anyString(), any(), any(), any());

        // Global variable resolver for task type
        doReturn("openai").when(globalVariableResolver).resolveValue(anyString());

        // Task with wildcard match
        Task task = new Task();
        task.setActions(List.of("*"));
        task.setId("test");
        task.setType("openai");
        task.setParameters(Map.of("systemMessage", "hello"));

        LlmConfiguration config = new LlmConfiguration(List.of(task));

        // chatModelRegistry.getOrCreate will be called — let it throw to stop execution
        // at a known point without needing to mock the entire LLM call chain
        doThrow(new ChatModelRegistry.UnsupportedLlmTaskException("test-stop"))
                .when(chatModelRegistry).getOrCreate(anyString(), any(), any());

        LifecycleException ex = assertThrows(LifecycleException.class,
                () -> llmTask.execute(memory, config));

        // Verify the exception was thrown from chatModelRegistry, confirming
        // the task was matched and execution proceeded past action matching
        assertTrue(ex.getMessage().contains("test-stop"));
    }

    /**
     * H8 through {@code execute}: the guard sits in runTemplateEngineOnParams,
     * which both the normal path and the HITL-resume rebuild use, so dropping the
     * call there fails this test (review nit #11).
     */
    @SuppressWarnings("unchecked")
    @Test
    void execute_vaultReferenceTypedIntoABuilderParameter_failsBeforeTheModelIsBuilt() throws Exception {
        doReturn(currentStep).when(memory).getCurrentStep();
        IData<List<String>> actionsData = mock(IData.class);
        doReturn(actionsData).when(currentStep).getLatestData(MemoryKeys.ACTIONS);
        doReturn(List.of("anyAction")).when(actionsData).getResult();
        doReturn(new HashMap<String, Object>()).when(memoryItemConverter).convert(any());
        doReturn(Map.of()).when(promptSnippetService).getAll();
        doReturn(Map.of()).when(globalVariableResolver).getTemplateData();
        doReturn("hello").when(templatingEngine).processTemplate(anyString(), any());
        // What {context.model} renders to when the user sends a vault reference.
        doReturn("${vault:another-agents-key}").when(templatingEngine).processTemplate(eq("{context.model}"), any());
        doReturn("openai").when(globalVariableResolver).resolveValue(anyString());

        Task task = new Task();
        task.setActions(List.of("*"));
        task.setId("test");
        task.setType("openai");
        task.setParameters(Map.of("systemMessage", "hello", "modelName", "{context.model}"));

        LifecycleException ex = assertThrows(LifecycleException.class, () -> llmTask.execute(memory, new LlmConfiguration(List.of(task))));

        assertTrue(ex.getMessage().contains("LLM parameter 'modelName' contains the reference ${vault:another-agents-key}"), ex.getMessage());
        verify(chatModelRegistry, never()).getOrCreate(anyString(), any(), any());
    }

    // ====================================================================
    // 7. configure — null/empty URI throws WorkflowConfigurationException
    // ====================================================================

    @Test
    void configure_nullUri_throwsWorkflowConfigurationException() {
        Map<String, Object> configuration = new HashMap<>();
        // no "uri" key at all

        WorkflowConfigurationException ex = assertThrows(
                WorkflowConfigurationException.class,
                () -> llmTask.configure(configuration, Map.of()));

        assertTrue(ex.getMessage().contains("No resource URI has been defined"));
    }

    @Test
    void configure_emptyUri_throwsWorkflowConfigurationException() {
        Map<String, Object> configuration = new HashMap<>();
        configuration.put("uri", "");

        WorkflowConfigurationException ex = assertThrows(
                WorkflowConfigurationException.class,
                () -> llmTask.configure(configuration, Map.of()));

        assertTrue(ex.getMessage().contains("No resource URI has been defined"));
    }

    // ====================================================================
    // 8. configure — valid URI with ServiceException → wraps
    // ====================================================================

    @Test
    void configure_validUriWithServiceException_wrapsInWorkflowConfigurationException() throws Exception {
        Map<String, Object> configuration = new HashMap<>();
        configuration.put("uri", "eddi://ai.labs.llm/llmstore/llms/abc123?version=1");

        doThrow(new ServiceException("resource not found"))
                .when(resourceClientLibrary).getResource(any(URI.class), eq(LlmConfiguration.class));

        WorkflowConfigurationException ex = assertThrows(
                WorkflowConfigurationException.class,
                () -> llmTask.configure(configuration, Map.of()));

        assertTrue(ex.getMessage().contains("resource not found"));
        assertNotNull(ex.getCause());
        assertInstanceOf(ServiceException.class, ex.getCause());
    }

    // ====================================================================
    // 9. configure — valid URI → loads and returns LlmConfiguration
    // ====================================================================

    @Test
    void configure_validUri_loadsAndReturnsConfig() throws Exception {
        Task task = new Task();
        task.setActions(List.of("help"));
        task.setType("openai");
        task.setParameters(Map.of("systemMessage", "You are helpful"));

        LlmConfiguration expectedConfig = new LlmConfiguration(List.of(task));

        Map<String, Object> configuration = new HashMap<>();
        configuration.put("uri", "eddi://ai.labs.llm/llmstore/llms/abc123?version=1");

        doReturn(expectedConfig)
                .when(resourceClientLibrary).getResource(any(URI.class), eq(LlmConfiguration.class));

        Object result = llmTask.configure(configuration, Map.of());

        assertSame(expectedConfig, result);
        verify(resourceClientLibrary).getResource(any(URI.class), eq(LlmConfiguration.class));
    }

    // ====================================================================
    // 10. getExtensionDescriptor — displayName and configs
    // ====================================================================

    @Test
    void getExtensionDescriptor_returnsCorrectDisplayNameAndConfigs() {
        ExtensionDescriptor descriptor = llmTask.getExtensionDescriptor();

        assertNotNull(descriptor);
        assertEquals("Lang Chain", descriptor.getDisplayName());
        assertNotNull(descriptor.getConfigs());
        assertTrue(descriptor.getConfigs().containsKey("uri"));

        ExtensionDescriptor.ConfigValue uriConfig = descriptor.getConfigs().get("uri");
        assertNotNull(uriConfig);
        assertEquals("Resource URI", uriConfig.getDisplayName());
        assertEquals(ExtensionDescriptor.FieldType.URI, uriConfig.getFieldType());
    }

    // ====================================================================
    // 11. resolveModelName via reflection
    // ====================================================================

    @Test
    void resolveModelName_modelNameWins() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("resolveModelName", Map.class);
        method.setAccessible(true);

        Map<String, String> params = new HashMap<>();
        params.put("modelName", "gpt-4");
        params.put("model", "gpt-3.5");
        params.put("modelId", "some-id");
        params.put("deploymentName", "some-deploy");

        String result = (String) method.invoke(null, params);
        assertEquals("gpt-4", result);
    }

    @Test
    void resolveModelName_modelFallback() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("resolveModelName", Map.class);
        method.setAccessible(true);

        Map<String, String> params = new HashMap<>();
        params.put("model", "gpt-3.5");
        params.put("modelId", "some-id");
        params.put("deploymentName", "some-deploy");

        String result = (String) method.invoke(null, params);
        assertEquals("gpt-3.5", result);
    }

    @Test
    void resolveModelName_modelIdFallback() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("resolveModelName", Map.class);
        method.setAccessible(true);

        Map<String, String> params = new HashMap<>();
        params.put("modelId", "anthropic-id");
        params.put("deploymentName", "some-deploy");

        String result = (String) method.invoke(null, params);
        assertEquals("anthropic-id", result);
    }

    @Test
    void resolveModelName_deploymentNameFallback() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("resolveModelName", Map.class);
        method.setAccessible(true);

        Map<String, String> params = new HashMap<>();
        params.put("deploymentName", "azure-deploy");

        String result = (String) method.invoke(null, params);
        assertEquals("azure-deploy", result);
    }

    @Test
    void resolveModelName_allNull_returnsNull() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("resolveModelName", Map.class);
        method.setAccessible(true);

        Map<String, String> params = new HashMap<>();

        String result = (String) method.invoke(null, params);
        assertNull(result);
    }

    // ====================================================================
    // 12. extractUserInput via reflection
    // ====================================================================

    @SuppressWarnings("unchecked")
    @Test
    void extractUserInput_nullData_returnsNull() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("extractUserInput", IConversationMemory.class);
        method.setAccessible(true);

        doReturn(currentStep).when(memory).getCurrentStep();
        doReturn(null).when(currentStep).getLatestData("input");

        String result = (String) method.invoke(llmTask, memory);
        assertNull(result);
    }

    @SuppressWarnings("unchecked")
    @Test
    void extractUserInput_validData_returnsString() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("extractUserInput", IConversationMemory.class);
        method.setAccessible(true);

        doReturn(currentStep).when(memory).getCurrentStep();

        IData<String> inputData = mock(IData.class);
        doReturn(inputData).when(currentStep).getLatestData("input");
        doReturn("Hello world").when(inputData).getResult();

        String result = (String) method.invoke(llmTask, memory);
        assertEquals("Hello world", result);
    }

    @SuppressWarnings("unchecked")
    @Test
    void extractUserInput_dataWithNullResult_returnsNull() throws Exception {
        Method method = LlmTask.class.getDeclaredMethod("extractUserInput", IConversationMemory.class);
        method.setAccessible(true);

        doReturn(currentStep).when(memory).getCurrentStep();

        IData<String> inputData = mock(IData.class);
        doReturn(inputData).when(currentStep).getLatestData("input");
        doReturn(null).when(inputData).getResult();

        String result = (String) method.invoke(llmTask, memory);
        assertNull(result);
    }

    @org.junit.jupiter.api.Nested
    @org.junit.jupiter.api.DisplayName("Blank Output Guard")
    class BlankOutputGuard {

        /**
         * Exercises {@link LlmTask#producesRenderableOutput(String)} — the guard that
         * decides whether an LLM response becomes a message bubble. Previously these
         * tests re-typed the guard expression inline, so they asserted
         * {@code String.isBlank()} and would have passed even with the production guard
         * deleted.
         */

        @Test
        @org.junit.jupiter.api.DisplayName("Non-blank text passes the guard")
        void nonBlankText_passesGuard() {
            assertTrue(LlmTask.producesRenderableOutput("Valid output"),
                    "Non-blank text should pass the output guard");

            // Verify TextOutputItem can be created with valid text
            var outputItem = new TextOutputItem("Valid output", 0);
            assertEquals("Valid output", outputItem.getText());
        }

        @Test
        @org.junit.jupiter.api.DisplayName("Null text is blocked by the guard")
        void nullText_blockedByGuard() {
            assertFalse(LlmTask.producesRenderableOutput(null),
                    "Null text should be blocked by the output guard");
        }

        @Test
        @org.junit.jupiter.api.DisplayName("Blank text is blocked by the guard")
        void blankText_blockedByGuard() {
            assertFalse(LlmTask.producesRenderableOutput("   \n  \t  "),
                    "Blank/whitespace text should be blocked by the output guard");
        }

        @Test
        @org.junit.jupiter.api.DisplayName("Empty string is blocked by the guard")
        void emptyString_blockedByGuard() {
            assertFalse(LlmTask.producesRenderableOutput(""),
                    "Empty string should be blocked by the output guard");
        }

        @Test
        @org.junit.jupiter.api.DisplayName("Text with content and whitespace passes the guard")
        void textWithWhitespace_passesGuard() {
            assertTrue(LlmTask.producesRenderableOutput("  Hello world  \n"),
                    "Text with content (even with surrounding whitespace) should pass");
        }
    }

    // ==================== logSizeLimit parsing ====================

    @Test
    void logSizeLimit_validValuesAreUsed() {
        IConversationMemory memory = mock(IConversationMemory.class);
        assertEquals(5, LlmTask.resolveLogSizeLimit("5", 10, memory));
        assertEquals(-1, LlmTask.resolveLogSizeLimit("-1", 10, memory), "-1 stays unlimited");
        assertEquals(0, LlmTask.resolveLogSizeLimit("0", 10, memory), "0 stays no history");
    }

    @Test
    void logSizeLimit_surroundingWhitespaceIsTrimmed() {
        assertEquals(7, LlmTask.resolveLogSizeLimit("  7 \n", 10, mock(IConversationMemory.class)));
    }

    @Test
    void logSizeLimit_absentOrBlankFallsBack() {
        IConversationMemory memory = mock(IConversationMemory.class);
        assertEquals(10, LlmTask.resolveLogSizeLimit(null, 10, memory));
        assertEquals(10, LlmTask.resolveLogSizeLimit("", 10, memory));
        assertEquals(-1, LlmTask.resolveLogSizeLimit("   ", -1, memory));
    }

    @Test
    void logSizeLimit_nonNumericFallsBackInsteadOfThrowing() {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getAgentId()).thenReturn("agent-1");
        when(memory.getConversationId()).thenReturn("conv-1");
        assertEquals(10, LlmTask.resolveLogSizeLimit("ten", 10, memory));
        assertEquals(-1, LlmTask.resolveLogSizeLimit("3.5", -1, memory));
        assertEquals(10, LlmTask.resolveLogSizeLimit("99999999999", 10, memory), "out of int range");
    }

    /**
     * The value is the rendered template, so it can carry conversation data
     * (CWE-532): the WARN names the problem and the length, never the value.
     */
    @Test
    void logSizeLimit_warningNamesTheProblemButNotTheValue() {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getAgentId()).thenReturn("agent-1");
        when(memory.getConversationId()).thenReturn("conv-1");

        var records = LogCaptureSupport.captureRecordsOf(LlmTask.class, () -> {
            assertEquals(10, LlmTask.resolveLogSizeLimit("secret-user-text", 10, memory));
            assertEquals(10, LlmTask.resolveLogSizeLimit("-7", 10, memory));
        });

        var warnings = records.stream().filter(LogCaptureSupport.CapturedRecord::isWarning).map(LogCaptureSupport.CapturedRecord::message).toList();
        assertEquals(2, warnings.size(), "one WARN per invalid value: " + records);
        assertTrue(warnings.get(0).contains("not an integer, 16 characters"), warnings.get(0));
        assertTrue(warnings.get(0).contains("agent-1") && warnings.get(0).contains("conv-1"), warnings.get(0));
        assertFalse(warnings.get(0).contains("secret-user-text"), "the rendered value must not be logged: " + warnings.get(0));
        assertTrue(warnings.get(1).contains("below -1, 2 characters"), warnings.get(1));
        assertFalse(warnings.get(1).contains("-7"), warnings.get(1));
    }

    @Test
    void logSizeLimit_negativeBelowMinusOneFallsBack() {
        IConversationMemory memory = mock(IConversationMemory.class);
        assertEquals(10, LlmTask.resolveLogSizeLimit("-2", 10, memory));
        assertEquals(-1, LlmTask.resolveLogSizeLimit("-50", -1, memory));
    }

    /**
     * With no {@code conversationHistoryLimit} on the task, an absent parameter
     * stays unlimited, as before; an invalid one must not: it gets the default
     * limit, so a broken template never widens the history the model is sent.
     */
    @Test
    void logSizeLimit_invalidWithoutTaskLimitUsesTheDefaultNotUnlimited() {
        IConversationMemory memory = mock(IConversationMemory.class);
        assertEquals(-1, LlmTask.resolveLogSizeLimit(null, null, memory), "absent stays unlimited");
        assertEquals(-1, LlmTask.resolveLogSizeLimit("", null, memory), "empty stays unlimited");
        int defaultLimit = LlmConfiguration.Task.DEFAULT_CONVERSATION_HISTORY_LIMIT;
        // Whitespace only failed the turn at the merge base (Integer.parseInt): it is
        // an invalid value, so it gets the default too, not unlimited.
        assertEquals(defaultLimit, LlmTask.resolveLogSizeLimit("  ", null, memory), "whitespace only is invalid");
        assertEquals(defaultLimit, LlmTask.resolveLogSizeLimit(" \t ", null, memory), "whitespace only is invalid");
        assertEquals(10, defaultLimit);
        assertEquals(defaultLimit, LlmTask.resolveLogSizeLimit("ten", null, memory));
        assertEquals(defaultLimit, LlmTask.resolveLogSizeLimit("-2", null, memory));

        var records = LogCaptureSupport.captureRecordsOf(LlmTask.class, () -> LlmTask.resolveLogSizeLimit("ten", null, memory));
        assertTrue(records.stream().anyMatch(r -> r.isWarning() && r.message().endsWith("using " + defaultLimit)), records.toString());
    }

    @SuppressWarnings("unchecked")
    @Test
    void execute_restrictedModelTemplatedFromEditorVariable_isNotBuilt() throws Exception {
        doReturn(currentStep).when(memory).getCurrentStep();
        IData<List<String>> actionsData = mock(IData.class);
        doReturn(actionsData).when(currentStep).getLatestData(MemoryKeys.ACTIONS);
        doReturn(List.of("anyAction")).when(actionsData).getResult();
        doReturn(new HashMap<String, Object>()).when(memoryItemConverter).convert(any());
        doReturn(Map.of()).when(promptSnippetService).getAll();
        doReturn(Map.of()).when(globalVariableResolver).getTemplateData();
        doReturn("hello").when(templatingEngine).processTemplate(anyString(), any());
        doReturn("steered-model").when(templatingEngine).processTemplate(eq("{vars.m}"), any());
        doReturn("bedrock").when(globalVariableResolver).resolveValue(anyString());
        var registry = mock(ChatModelRegistry.class, withSettings().useConstructor(new HashMap<>(), globalVariableResolver,
                mock(SecretResolver.class), null, mock(VaultHostAllowlist.class)).defaultAnswer(CALLS_REAL_METHODS));
        var task = new Task();
        task.setActions(List.of("*"));
        task.setId("test");
        task.setType("bedrock");
        task.setParameters(Map.of("systemMessage", "hello", "modelId", "{vars.m}"));
        var withRegistry = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine, jsonSerialization,
                prePostUtils, registry, apiCallExecutor, restAgentStore, restWorkflowStore, ragContextProvider, tokenCounterFactory,
                conversationSummarizer, promptSnippetService, globalVariableResolver, counterweightService, identityMaskingService,
                mock(AgentOrchestrator.class), new ConversationHistoryBuilder(), new SimpleMeterRegistry(),
                new CallerIdentityContext(null, null));

        LifecycleException refusal = assertThrows(LifecycleException.class,
                () -> withRegistry.execute(memory, new LlmConfiguration(List.of(task))));

        assertTrue(refusal.getMessage().contains("modelId"), refusal.getMessage());
        verify(registry, never()).getOrCreate(anyString(), any(), any());
    }
}
