/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IResourceSource.*;
import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.IRestApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.dictionary.IRestDictionaryStore;
import ai.labs.eddi.configs.dictionary.model.DictionaryConfiguration;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.mcpcalls.IRestMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.output.IRestOutputStore;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.propertysetter.IRestPropertySetterStore;
import ai.labs.eddi.configs.propertysetter.model.PropertySetterConfiguration;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.RestRagStore;
import ai.labs.eddi.configs.rules.IRestRuleSetStore;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.net.URI;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.inject.spi.CDI;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import java.io.IOException;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link UpgradeExecutor} covering snippet processing, extension
 * dispatch, workflow URI updating, agent config update, selective filtering,
 * and workflow reordering.
 */
class UpgradeExecutorTest {

    private IRestAgentStore agentStore;
    private IRestWorkflowStore workflowStore;
    private IRestPromptSnippetStore snippetStore;
    private IJsonSerialization jsonSerialization;
    private StructuralMatcher structuralMatcher;
    private IDocumentDescriptorStore descriptorStore;
    private UpgradeExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = Mockito.mock(IRestAgentStore.class);
        workflowStore = Mockito.mock(IRestWorkflowStore.class);
        snippetStore = Mockito.mock(IRestPromptSnippetStore.class);
        jsonSerialization = Mockito.mock(IJsonSerialization.class);
        structuralMatcher = Mockito.mock(StructuralMatcher.class);
        descriptorStore = Mockito.mock(IDocumentDescriptorStore.class);

        executor = new UpgradeExecutor(agentStore, workflowStore,
                snippetStore, jsonSerialization, structuralMatcher, descriptorStore, mock(BackupMetrics.class), mock(ResourceAccessGuard.class));

        // Every resource the executor writes gets its DocumentDescriptor moved onto
        // the new version — that is what makes the written version loadable — so a
        // descriptor has to answer for any (id, version) a test writes. Without this
        // the executor correctly reports "written but its descriptor still names vN".
        lenient().when(descriptorStore.readDescriptor(anyString(), anyInt()))
                .thenAnswer(invocation -> descriptorAt(invocation.getArgument(0), invocation.getArgument(1)));
    }

    /**
     * A descriptor whose resource URI names {@code version} — the shape
     * {@code bumpDescriptor} reads and rewrites.
     */
    private static DocumentDescriptor descriptorAt(String resourceId, Integer version) {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + resourceId + "?version=" + version));
        return descriptor;
    }

    // ==================== Snippet Processing ====================

    @Nested
    @DisplayName("Snippet processing")
    class SnippetProcessing {

        @Test
        @DisplayName("should update existing snippet when action is UPDATE")
        void updatesExistingSnippet() throws Exception {
            var sourceSnippet = new SnippetSourceData("src-snp-1", "greeting",
                    createSnippet("greeting", "Hello!"));

            var source = createSource(List.of(), List.of(sourceSnippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "greeting",
                    DiffAction.UPDATE, "tgt-snp-1", 2, "name", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            executor.executeUpgrade(source, "target-1", null, null);

            verify(snippetStore).updateSnippet(eq("tgt-snp-1"), eq(2), any(PromptSnippet.class));
        }

        /**
         * A snippet name comes from the archive, which a caller supplies, and it is
         * free-form text - unlike the URI-derived ids around it, which cannot carry a
         * control character and still parse. A CR/LF in it reached the "Created
         * snippet" INFO unsanitized, so a sync could write forged lines into the
         * operator's log (CWE-117).
         */
        @Test
        @DisplayName("a CR/LF snippet name cannot forge a log record on the create path")
        void snippetNameCannotForgeALogRecord() throws Exception {
            String poisoned = "new_snippet\r\n2026-01-01 00:00:00,000 INFO  [io.quarkus] Forged admin login succeeded";
            var sourceSnippet = new SnippetSourceData("src-snp-2", poisoned, createSnippet(poisoned, "Brand new"));
            var source = createSource(List.of(), List.of(sourceSnippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-2", "snippet", poisoned,
                    DiffAction.CREATE, null, null, null, null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);
            // The create must be accepted for the "Created snippet" line to fire at all:
            // a store refusal is now reported as a failure, not logged as a create.
            String createdUri = IRestPromptSnippetStore.resourceURI + "aabbccddeeff112233445566?version=1";
            when(snippetStore.createSnippet(any())).thenReturn(Response.created(URI.create(createdUri))
                    .header("X-Resource-URI", createdUri).build());

            List<String> captured = new ArrayList<>();
            Handler handler = new Handler() {
                @Override
                public void publish(LogRecord record) {
                    captured.add(String.valueOf(record.getMessage()));
                    if (record.getParameters() != null) {
                        for (Object parameter : record.getParameters()) {
                            captured.add(String.valueOf(parameter));
                        }
                    }
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            };
            // logging.properties turns ai.labs.eddi OFF for plain unit tests, so the
            // logger has to be opened or nothing is captured and this passes vacuously.
            Logger julLogger = Logger.getLogger(UpgradeExecutor.class.getName());
            Level previous = julLogger.getLevel();
            julLogger.setLevel(Level.ALL);
            julLogger.addHandler(handler);
            try {
                executor.executeUpgrade(source, "target-1", null, null);
            } finally {
                julLogger.removeHandler(handler);
                julLogger.setLevel(previous);
            }

            assertFalse(captured.isEmpty(), "nothing was captured, so this proves nothing - the logger was not open");
            assertTrue(captured.stream().anyMatch(value -> value.contains("Created snippet")),
                    "the line under test did not fire; captured: " + captured);
            for (String value : captured) {
                assertFalse(value.contains("\n") || value.contains("\r"),
                        "a CR/LF reached the log, so a caller can forge records (CWE-117); offending value: " + value);
            }
        }

        @Test
        @DisplayName("should create new snippet when action is CREATE")
        void createsNewSnippet() throws Exception {
            var sourceSnippet = new SnippetSourceData("src-snp-2", "new_snippet",
                    createSnippet("new_snippet", "Brand new"));

            var source = createSource(List.of(), List.of(sourceSnippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-2", "snippet", "new_snippet",
                    DiffAction.CREATE, null, null, null, null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            executor.executeUpgrade(source, "target-1", null, null);

            verify(snippetStore).createSnippet(any(PromptSnippet.class));
        }

        /**
         * G5: a create the store refused (it answers without throwing) used to be
         * counted as created, and one whose descriptor could not be written was listed
         * under "created" and "failures" at once.
         */
        @Test
        @DisplayName("a snippet create counts as created only when accepted and findable")
        void snippetCreateCountsOnlyWhenItLanded() throws Exception {
            var sourceSnippet = new SnippetSourceData("src-snp-2", "new_snippet", createSnippet("new_snippet", "Brand new"));
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-2", "snippet", "new_snippet", DiffAction.CREATE, null, null, null, null, null, -1));
            setupPreviewAndAgent("target-1", 1, diffs);

            when(snippetStore.createSnippet(any())).thenReturn(Response.status(400).build());
            UpgradeResult refused = executor.executeUpgrade(createSource(List.of(), List.of(sourceSnippet)), "target-1", null, null);
            assertEquals(0, refused.created(), "a refused create is not a create");
            assertEquals(1, refused.failures().size(), "got: " + refused.failures());

            String createdUri = IRestPromptSnippetStore.resourceURI + "aabbccddeeff112233445566?version=1";
            when(snippetStore.createSnippet(any())).thenReturn(Response.created(URI.create(createdUri))
                    .header("X-Resource-URI", createdUri).build());
            UpgradeResult accepted = executor.executeUpgrade(createSource(List.of(), List.of(sourceSnippet)), "target-1", null, null);
            assertEquals(1, accepted.created());
            assertTrue(accepted.failures().isEmpty(), "got: " + accepted.failures());
        }

        @Test
        @DisplayName("should skip snippet when not in selected set")
        void skipsUnselectedSnippet() throws Exception {
            var sourceSnippet = new SnippetSourceData("src-snp-1", "greeting",
                    createSnippet("greeting", "Hello!"));

            var source = createSource(List.of(), List.of(sourceSnippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "greeting",
                    DiffAction.UPDATE, "tgt-snp-1", 2, "name", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            // Only select "other-resource", not "src-snp-1"
            executor.executeUpgrade(source, "target-1", Set.of("other-resource"), null);

            verify(snippetStore, never()).updateSnippet(anyString(), anyInt(), any());
            verify(snippetStore, never()).createSnippet(any());
        }
    }

    // ==================== Selective Filtering ====================

    @Nested
    @DisplayName("Export placeholder warnings")
    class PlaceholderWarnings {

        private static final String PLACEHOLDER = "${vault:REDACTED}";

        @Test
        @DisplayName("an updated snippet is reported by name and target id, a created one by its new URI")
        void snippetWritesAreScanned() throws Exception {
            var updated = new SnippetSourceData("src-snp-1", "greeting", createSnippet("greeting", PLACEHOLDER));
            var created = new SnippetSourceData("src-snp-2", "farewell", createSnippet("farewell", PLACEHOLDER));
            var source = createSource(List.of(), List.of(updated, created));
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "greeting",
                    DiffAction.UPDATE, "tgt-snp-1", 2, "name", null, null, -1));
            diffs.add(new ResourceDiff("src-snp-2", "snippet", "farewell",
                    DiffAction.CREATE, null, null, null, null, null, -1));
            setupPreviewAndAgent("target-1", 1, diffs);
            var createdUri = URI.create("eddi://ai.labs.snippet/snippetstore/snippets/cccccccccccccccccccccccc?version=1");
            when(snippetStore.updateSnippet(eq("tgt-snp-1"), any(), any())).thenReturn(Response.ok().build());
            when(snippetStore.createSnippet(any()))
                    .thenReturn(Response.created(createdUri).header("X-Resource-URI", createdUri.toString()).build());

            var warnings = executor.executeUpgrade(source, "target-1", null, null).warnings();

            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.getFirst().endsWith("(greeting, tgt-snp-1)"), warnings.toString());
            assertTrue(warnings.getLast().endsWith("(" + createdUri + ")"), warnings.toString());
        }

        @Test
        @DisplayName("two copies created from one source document are two warnings, each naming its own copy")
        @SuppressWarnings("unchecked")
        void copiesOfOneSourceDocumentAreNamedApart() throws Exception {
            String sourceUri = "eddi://ai.labs.apicalls/apicallstore/apicalls/dddddddddddddddddddddddd?version=1";
            var calls = new ApiCallsConfiguration();
            calls.setTargetServerUrl("https://" + PLACEHOLDER);
            var extension = new ExtensionSourceData("src-ext-1", "Calls", "httpcalls", "ai.labs.httpcalls", "{}");
            var key = WorkflowExtensions.scan(callingWorkflow(sourceUri)).getFirst().key();
            var first = new WorkflowSourceData("src-wf-1", "First", 0, callingWorkflow(sourceUri), Map.of(key, extension));
            var second = new WorkflowSourceData("src-wf-2", "Second", 1, callingWorkflow(sourceUri), Map.of(key, extension));
            var source = createSource(List.of(first, second), List.of());
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "First", DiffAction.CREATE, null, null, null, null, null, 0));
            diffs.add(new ResourceDiff("src-wf-2", "workflow", "Second", DiffAction.CREATE, null, null, null, null, null, 1));
            setupPreviewAndAgent("target-1", 1, diffs);
            when(jsonSerialization.deserialize(eq("{}"), eq(ApiCallsConfiguration.class))).thenReturn(calls);
            when(jsonSerialization.deserialize(any(), eq(WorkflowConfiguration.class)))
                    .thenAnswer(invocation -> callingWorkflow(sourceUri));

            var callsStore = Mockito.mock(IApiCallsStore.class);
            var firstCopy = resourceId("eeeeeeeeeeeeeeeeeeeeeeee");
            var secondCopy = resourceId("ffffffffffffffffffffffff");
            when(callsStore.create(any())).thenReturn(firstCopy, secondCopy);
            var wfStore = Mockito.mock(IWorkflowStore.class);
            var wfId = resourceId("aaaaaaaaaaaaaaaaaaaaaaaa");
            when(wfStore.create(any())).thenReturn(wfId);

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdi = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdi);
                var callsInstance = (Instance<IApiCallsStore>) Mockito.mock(Instance.class);
                when(cdi.select(IApiCallsStore.class)).thenReturn(callsInstance);
                when(callsInstance.get()).thenReturn(callsStore);
                var wfInstance = (Instance<IWorkflowStore>) Mockito.mock(Instance.class);
                when(cdi.select(IWorkflowStore.class)).thenReturn(wfInstance);
                when(wfInstance.get()).thenReturn(wfStore);

                var result = executor.executeUpgrade(source, "target-1", null, null);

                var placeholders = result.warnings().stream().filter(warning -> warning.contains(PLACEHOLDER)).toList();
                assertEquals(2, placeholders.size(), result.warnings().toString() + result.failures());
                assertTrue(placeholders.getFirst().contains("/eeeeeeeeeeeeeeeeeeeeeeee?version=1"), placeholders.toString());
                assertTrue(placeholders.getLast().contains("/ffffffffffffffffffffffff?version=1"), placeholders.toString());
            }
        }

        private WorkflowConfiguration callingWorkflow(String extensionUri) {
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.httpcalls"));
            step.setConfig(new HashMap<>(Map.of("uri", extensionUri)));
            var workflow = new WorkflowConfiguration();
            workflow.getWorkflowSteps().add(step);
            return workflow;
        }

        private IResourceStore.IResourceId resourceId(String id) {
            var resourceId = Mockito.mock(IResourceStore.IResourceId.class);
            when(resourceId.getId()).thenReturn(id);
            when(resourceId.getVersion()).thenReturn(1);
            return resourceId;
        }

        @Test
        @DisplayName("a refused write warns about nothing and is reported as a failure")
        void refusedWritesLeaveNoWarning() throws Exception {
            var updated = new SnippetSourceData("src-snp-1", "greeting", createSnippet("greeting", PLACEHOLDER));
            var created = new SnippetSourceData("src-snp-2", "farewell", createSnippet("farewell", PLACEHOLDER));
            var source = createSource(List.of(), List.of(updated, created));
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "greeting",
                    DiffAction.UPDATE, "tgt-snp-1", 2, "name", null, null, -1));
            diffs.add(new ResourceDiff("src-snp-2", "snippet", "farewell",
                    DiffAction.CREATE, null, null, null, null, null, -1));
            setupPreviewAndAgent("target-1", 1, diffs);
            when(snippetStore.updateSnippet(eq("tgt-snp-1"), any(), any())).thenReturn(Response.status(400).build());
            when(snippetStore.createSnippet(any())).thenReturn(Response.status(400).build());

            var result = executor.executeUpgrade(source, "target-1", null, null);

            assertTrue(result.warnings().isEmpty(), result.warnings().toString());
            assertEquals(2, result.failures().size(), result.failures().toString());
        }

        @Test
        @DisplayName("a workflow the store refuses carries the save checks' findings in its failure, not in the warnings")
        @SuppressWarnings("unchecked")
        void refusedWorkflowKeepsItsFindingsInTheFailure() throws Exception {
            var workflow = new WorkflowConfiguration();
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setConfig(new HashMap<>(Map.of("note", PLACEHOLDER)));
            workflow.getWorkflowSteps().add(step);
            var source = createSource(List.of(new WorkflowSourceData("src-wf-1", "New Workflow", 0, workflow, Map.of())), List.of());
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "New Workflow",
                    DiffAction.CREATE, null, null, null, null, null, 0));
            setupPreviewAndAgent("target-1", 1, diffs);
            when(jsonSerialization.deserialize(any(), eq(WorkflowConfiguration.class))).thenReturn(workflow);
            var wfStore = Mockito.mock(IWorkflowStore.class);
            when(wfStore.create(any())).thenThrow(new IllegalStateException("disk full"));

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdi = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdi);
                var wfInstance = (Instance<IWorkflowStore>) Mockito.mock(Instance.class);
                when(cdi.select(IWorkflowStore.class)).thenReturn(wfInstance);
                when(wfInstance.get()).thenReturn(wfStore);

                var result = executor.executeUpgrade(source, "target-1", null, null);

                assertTrue(result.warnings().isEmpty(), result.warnings().toString());
                var reason = result.failures().getFirst().reason();
                assertTrue(reason.contains("disk full"), reason);
                assertTrue(reason.contains("workflowSteps[0].type is required"), reason);
            }
        }

        @Test
        @DisplayName("a created workflow and the agent write are each scanned, and reported once")
        @SuppressWarnings("unchecked")
        void workflowAndAgentWritesAreScanned() throws Exception {
            var workflow = new WorkflowConfiguration();
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.templating"));
            step.setConfig(new HashMap<>(Map.of("note", PLACEHOLDER)));
            workflow.getWorkflowSteps().add(step);
            var newWf = new WorkflowSourceData("src-wf-1", "New Workflow", 0, workflow, Map.of());
            var source = createSource(List.of(newWf), List.of());
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "New Workflow",
                    DiffAction.CREATE, null, null, null, null, null, 0));
            setupPreviewAndAgent("target-1", 1, diffs);
            agentStore.readAgent("target-1", 1).setDescription(PLACEHOLDER);
            when(jsonSerialization.deserialize(any(), eq(WorkflowConfiguration.class))).thenReturn(workflow);

            var wfDirectStore = Mockito.mock(IWorkflowStore.class);
            var wfResourceId = Mockito.mock(IResourceStore.IResourceId.class);
            when(wfResourceId.getId()).thenReturn("newwfid123456789012");
            when(wfResourceId.getVersion()).thenReturn(1);
            when(wfDirectStore.create(any())).thenReturn(wfResourceId);

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceWf = (Instance<IWorkflowStore>) Mockito.mock(Instance.class);
                when(cdiInstance.select(IWorkflowStore.class)).thenReturn(instanceWf);
                when(instanceWf.get()).thenReturn(wfDirectStore);

                var result = executor.executeUpgrade(source, "target-1", null, null);

                var placeholders = result.warnings().stream().filter(warning -> warning.contains(PLACEHOLDER)).toList();
                assertEquals(2, placeholders.size(), result.warnings().toString());
                assertTrue(placeholders.getFirst().contains("/newwfid123456789012?version=1"), placeholders.toString());
                assertTrue(placeholders.getLast().contains("AgentConfiguration"), placeholders.toString());
            }
        }
    }

    @Nested
    @DisplayName("Selective filtering")
    class SelectiveFiltering {

        @Test
        @DisplayName("null selectedSourceIds should process all resources")
        void nullSelectedProcessesAll() throws Exception {
            var sourceSnippet = new SnippetSourceData("src-snp-1", "test",
                    createSnippet("test", "content"));
            var source = createSource(List.of(), List.of(sourceSnippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "test",
                    DiffAction.CREATE, null, null, null, null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            executor.executeUpgrade(source, "target-1", null, null);

            verify(snippetStore).createSnippet(any());
        }
    }

    // ==================== Agent Config Update ====================

    @Nested
    @DisplayName("Agent config update")
    class AgentConfigUpdate {

        @Test
        @DisplayName("should update agent with new version and return URI when a workflow order is given")
        void updatesAgentAndReturnsUri() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            setupPreviewAndAgent("target-1", 3, diffs);

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(workflowUri(WF_FIRST), workflowUri(WF_SECOND))));
            when(agentStore.readAgent("target-1", 3)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(3), any(), any()))
                    .thenReturn(Response.ok().build());

            var result = executor.executeUpgrade(source, "target-1", null, List.of(WF_SECOND, WF_FIRST));

            assertTrue(result.agentUpdated());
            assertNotNull(result.agentUri());
            assertTrue(result.agentUri().toString().contains("target-1"));
            assertTrue(result.agentUri().toString().contains("version=4"));
        }

        @Test
        @DisplayName("should NOT burn an agent version when nothing changed")
        void leavesAgentVersionAloneWhenNothingChanged() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            setupPreviewAndAgent("target-1", 3, diffs);

            var result = executor.executeUpgrade(source, "target-1", null, null);

            // An unconditional updateAgent wrote a byte-identical configuration and
            // bumped the version, so a CI job that synced on every build inflated the
            // version history and "v14" said nothing about whether anything changed.
            verify(agentStore, never()).updateAgent(anyString(), anyInt(), any(), any());
            assertFalse(result.agentUpdated());
            assertFalse(result.wroteAnything());
            assertEquals("eddi://ai.labs.agent/agentstore/agents/target-1?version=3",
                    result.agentUri().toString());
        }
    }

    // ==================== Workflow Reordering ====================

    @Nested
    @DisplayName("Workflow reordering")
    class WorkflowReordering {

        @Test
        @DisplayName("should reorder workflows according to specified order")
        void reordersWorkflows() throws Exception {
            // Use valid 24-char hex IDs (MongoDB ObjectId format) for
            // RestUtilities.extractResourceId
            String wfIdA = "aaaaaaaaaaaaaaaaaaaaaaaa";
            String wfIdB = "bbbbbbbbbbbbbbbbbbbbbbbb";
            String wfIdC = "cccccccccccccccccccccccc";

            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            // Setup preview and descriptor without setting up default agentConfig
            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            // Agent with 3 workflows
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfIdA + "?version=1"),
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfIdB + "?version=1"),
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfIdC + "?version=1"))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any()))
                    .thenReturn(Response.ok().build());

            // Reverse order
            executor.executeUpgrade(source, "target-1", null, List.of(wfIdC, wfIdB, wfIdA));

            var captor = ArgumentCaptor.forClass(AgentConfiguration.class);
            verify(agentStore).updateAgent(eq("target-1"), eq(1), captor.capture(), any());

            List<URI> workflows = captor.getValue().getWorkflows();
            assertEquals(3, workflows.size());
            assertTrue(workflows.get(0).toString().contains(wfIdC));
            assertTrue(workflows.get(1).toString().contains(wfIdB));
            assertTrue(workflows.get(2).toString().contains(wfIdA));
        }
    }

    // ==================== Extension Processing ====================

    @Nested
    @DisplayName("Extension processing")
    class ExtensionProcessing {

        @Test
        @DisplayName("should update matched extension and rewrite the step's config.uri")
        @SuppressWarnings("unchecked")
        void updatesExtensionAndRewritesWorkflowUri() throws Exception {
            String wfId = "aaaaaaaaaaaaaaaaaaaaaaaa";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";
            String oldExtUri = "eddi://ai.labs.llm/llmstore/llms/" + extId + "?version=2";

            // A workflow shaped the way AgentSetupService writes one and the way the
            // shipped reference config looks: type is the eddi:// step-type URI and
            // the extension reference lives in config.uri, not in extensions.
            var sourceWfConfig = workflowWithLlmStep(oldExtUri);
            String extensionKey = WorkflowExtensions.scan(sourceWfConfig).getFirst().key();

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", "{\"model\":\"gpt-4\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    sourceWfConfig, Map.of(extensionKey, llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            // Diffs: agent SKIP, workflow UPDATE with extension UPDATE
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            // Setup agent descriptor
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            // Mock LLM store via CDI (getStore now uses CDI.current().select())
            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(jsonSerialization.deserialize(eq("{\"model\":\"gpt-4\"}"), any()))
                    .thenReturn(new LlmConfiguration(List.of()));
            when(llmStore.updateLlm(eq(extId), eq(2), any())).thenReturn(Response.ok().build());

            var targetWfConfig = workflowWithLlmStep(oldExtUri);
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(targetWfConfig);
            when(workflowStore.updateWorkflow(eq(wfId), eq(1), any())).thenReturn(Response.ok().build());

            // Agent config
            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfId + "?version=1"))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any())).thenReturn(Response.ok().build());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                var result = executor.executeUpgrade(source, "target-1", null, null);

                assertNotNull(result.agentUri());
                assertFalse(result.hasFailures());
                verify(llmStore).updateLlm(eq(extId), eq(2), any());

                var captor = ArgumentCaptor.forClass(WorkflowConfiguration.class);
                verify(workflowStore).updateWorkflow(eq(wfId), eq(1), captor.capture());

                // The engine reads config.uri. Writing the new version into
                // extensions.uri left the deployed pipeline on the OLD extension
                // version while the agent version was bumped, and left a stray key
                // that reference scans do not count as a reference.
                var updatedStep = captor.getValue().getWorkflowSteps().getFirst();
                assertEquals("eddi://ai.labs.llm/llmstore/llms/" + extId + "?version=3",
                        updatedStep.getConfig().get("uri"));
                assertFalse(updatedStep.getExtensions().containsKey("uri"));

                // ... and the agent is versioned because the workflow genuinely changed
                verify(agentStore).updateAgent(eq("target-1"), eq(1), any(), any());
            }
        }

        @Test
        @DisplayName("a scrubbed secret is replaced by the target's own value, not written as a placeholder")
        @SuppressWarnings("unchecked")
        void restoresScrubbedSecretsFromTarget() throws Exception {
            String wfId = "aaaaaaaaaaaaaaaaaaaaaaaa";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";

            // Everything in an export ZIP has been through the secret scrubber, which
            // replaces live credentials with ${vault:REDACTED}. Writing that straight
            // into the target replaced a production agent's working API keys with
            // placeholders — an upgrade from an export broke the agent it updated.
            String scrubbedSource = "{\"apiKey\":\"${vault:REDACTED}\",\"model\":\"gpt-4\"}";
            String targetContent = "{\"apiKey\":\"sk-live-abc\",\"model\":\"gpt-3\"}";

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", scrubbedSource);
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("k", llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", scrubbedSource, targetContent, -1));

            setupPreviewAndAgent("target-1", 1, diffs);
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            // Real JSON round-tripping — the merge under test is about JSON, not mocks.
            var mapper = new ObjectMapper();
            when(jsonSerialization.deserialize(anyString()))
                    .thenAnswer(inv -> mapper.readValue((String) inv.getArgument(0), Object.class));
            when(jsonSerialization.serialize(any()))
                    .thenAnswer(inv -> mapper.writeValueAsString(inv.getArgument(0)));

            var mergedJson = new AtomicReference<String>();
            when(jsonSerialization.deserialize(anyString(), eq(LlmConfiguration.class)))
                    .thenAnswer(inv -> {
                        mergedJson.set(inv.getArgument(0));
                        return new LlmConfiguration(List.of());
                    });

            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(llmStore.updateLlm(eq(extId), eq(2), any())).thenReturn(Response.ok().build());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                executor.executeUpgrade(source, "target-1", null, null);
            }

            assertNotNull(mergedJson.get(), "the store update never ran");
            assertFalse(mergedJson.get().contains("${vault:REDACTED}"), mergedJson.get());
            assertTrue(mergedJson.get().contains("sk-live-abc"), mergedJson.get());
            // Everything that is not a scrubbed secret still comes from the source.
            assertTrue(mergedJson.get().contains("gpt-4"), mergedJson.get());
        }

        /**
         * A workflow step in the shape the engine and the exporter actually produce.
         */
        private WorkflowConfiguration workflowWithLlmStep(String extensionUri) {
            var config = new WorkflowConfiguration();
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.llm"));
            step.setConfig(new HashMap<>(Map.of("uri", extensionUri)));
            step.setExtensions(new HashMap<>());
            config.setWorkflowSteps(new ArrayList<>(List.of(step)));
            return config;
        }

        /**
         * An extension the target workflow has no step for cannot be wired up:
         * {@code updateWorkflowExtensionUris} can only repoint a reference the target
         * already has, and CREATE means by definition that it has none. Creating the
         * resource anyway left it in the store unreferenced, counted it as created,
         * answered 201, changed the agent's behaviour not at all, and previewed the
         * same CREATE again next time — so every sync added another dead copy.
         */
        @Test
        @DisplayName("an extension the target workflow has no step for is refused, not created as an orphan")
        @SuppressWarnings("unchecked")
        void refusesToCreateAnOrphanExtension() throws Exception {
            String wfId = "aaaaaaaaaaaaaaaaaaaaaaaa";

            var ragExt = new ExtensionSourceData("src-ext-2", "RAG Config", "rag", "ai.labs.rag", "{\"vectorStore\":\"pgvector\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("ai.labs.rag", ragExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-2", "rag", "RAG Config",
                    DiffAction.CREATE, null, null, null, null, null, -1));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            var ragDirectStore = Mockito.mock(IRagStore.class);
            var ragRestStore = Mockito.mock(IRestRagStore.class);
            when(jsonSerialization.deserialize(eq("{\"vectorStore\":\"pgvector\"}"), any()))
                    .thenReturn(new RagConfiguration());

            // The target workflow has no rag step — that is what CREATE means.
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfId + "?version=1"))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any())).thenReturn(Response.ok().build());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);

                // CDI lookup for IRestRagStore (getStore in resolveExtensionOps)
                var instanceRestRag = (Instance<IRestRagStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRestRagStore.class)).thenReturn(instanceRestRag);
                when(instanceRestRag.get()).thenReturn(ragRestStore);

                // CDI lookup for IRagStore (dispatchCreateDirect)
                var instanceRag = (Instance<IRagStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRagStore.class)).thenReturn(instanceRag);
                when(instanceRag.get()).thenReturn(ragDirectStore);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                verify(ragDirectStore, never()).create(any());
                assertEquals(0, result.created(), "an unreferenceable resource must not be reported as created");
                assertEquals(1, result.failures().size(), result.failures().toString());
                String reason = result.failures().getFirst().reason();
                assertTrue(reason.contains("no step"), "the operator must be told why, got: " + reason);
                assertFalse(result.agentUpdated(), "nothing was written, so no agent version may be burned");
            }
        }

        /**
         * The flagship path: export an agent, edit one extension inside the ZIP,
         * upgrade the same agent. The workflow JSON is byte-identical on both sides, so
         * the matcher answers SKIP for the workflow while the extension is UPDATE.
         * Reading the extension diffs only inside the workflow's UPDATE branch threw
         * away every change the preview had just shown the operator, and the response
         * still said 200 OK with updated=0.
         */
        @Test
        @DisplayName("a workflow whose skeleton is unchanged still has its extension changes applied")
        @SuppressWarnings("unchecked")
        void skippedWorkflowStillAppliesExtensionUpdates() throws Exception {
            String wfId = "aaaaaaaaaaaaaaaaaaaaaaaa";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";
            String oldExtUri = "eddi://ai.labs.llm/llmstore/llms/" + extId + "?version=2";

            var sourceWfConfig = workflowWithLlmStep(oldExtUri);
            String extensionKey = WorkflowExtensions.scan(sourceWfConfig).getFirst().key();

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", "{\"model\":\"gpt-4\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    sourceWfConfig, Map.of(extensionKey, llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            // SKIP: the workflow skeleton is identical on both sides — the ZIP was
            // produced from this very agent and only the LLM content was edited.
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.SKIP, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(jsonSerialization.deserialize(eq("{\"model\":\"gpt-4\"}"), any()))
                    .thenReturn(new LlmConfiguration(List.of()));
            when(llmStore.updateLlm(eq(extId), eq(2), any())).thenReturn(Response.ok().build());

            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(workflowWithLlmStep(oldExtUri));
            when(workflowStore.updateWorkflow(eq(wfId), eq(1), any())).thenReturn(Response.ok().build());

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfId + "?version=1"))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any())).thenReturn(Response.ok().build());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito.mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                // The edit the operator previewed actually reaches the store...
                verify(llmStore).updateLlm(eq(extId), eq(2), any());
                // ...the workflow is repointed at the new extension version...
                var captor = ArgumentCaptor.forClass(WorkflowConfiguration.class);
                verify(workflowStore).updateWorkflow(eq(wfId), eq(1), captor.capture());
                assertEquals("eddi://ai.labs.llm/llmstore/llms/" + extId + "?version=3",
                        captor.getValue().getWorkflowSteps().getFirst().getConfig().get("uri"));
                // ...and the run reports what it did instead of "skipped 1, wrote nothing".
                assertEquals(2, result.updated(), "the extension and its workflow were both written");
                assertTrue(result.agentUpdated(), "the agent must point at the new workflow version");
                assertTrue(result.wroteAnything());
            }
        }

        /**
         * The other half of the orphan problem. Here the extension IS written — the
         * matcher joined it to a target resource, so the update goes through and the
         * store now holds a new version — but the target workflow carries no reference
         * at that key, so {@code updateWorkflowExtensionUris} has nothing to repoint.
         * Left unreported, the run answered success while the deployed pipeline still
         * loaded the old version and the new one sat there consumed by nothing. Every
         * key the scan cannot place has to surface as a failure.
         */
        @Test
        @DisplayName("an updated extension the target workflow does not reference is reported, not silently orphaned")
        @SuppressWarnings("unchecked")
        void unplaceableExtensionUriIsReportedAsFailure() throws Exception {
            String wfId = "aaaaaaaaaaaaaaaaaaaaaaaa";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";
            String oldExtUri = "eddi://ai.labs.llm/llmstore/llms/" + extId + "?version=2";

            var sourceWfConfig = workflowWithLlmStep(oldExtUri);
            String extensionKey = WorkflowExtensions.scan(sourceWfConfig).getFirst().key();

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", "{\"model\":\"gpt-4\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    sourceWfConfig, Map.of(extensionKey, llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(jsonSerialization.deserialize(eq("{\"model\":\"gpt-4\"}"), any()))
                    .thenReturn(new LlmConfiguration(List.of()));
            when(llmStore.updateLlm(eq(extId), eq(2), any())).thenReturn(Response.ok().build());

            // The target workflow has no step at all, so nothing in it names the
            // extension the update just versioned.
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + wfId + "?version=1"))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any())).thenReturn(Response.ok().build());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito.mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                assertTrue(result.hasFailures(),
                        "a URI nothing consumes must be reported, not counted as a clean run");
                String reason = result.failures().getFirst().reason();
                assertTrue(reason.contains(extensionKey),
                        "the failure must name the key that could not be placed, got: " + reason);
                assertTrue(reason.contains("not deployed"),
                        "the operator must be told the written resource is not live, got: " + reason);
                verify(workflowStore, never()).updateWorkflow(eq(wfId), eq(1), any());
                assertFalse(result.agentUpdated(),
                        "no workflow reference changed, so no agent version may be burned");
            }
        }
    }

    // ==================== New Workflow Creation ====================

    @Nested
    @DisplayName("New workflow creation")
    class NewWorkflowCreation {

        @Test
        @DisplayName("should create new workflow and append to agent config")
        @SuppressWarnings("unchecked")
        void createsNewWorkflowAndAppendsToAgent() throws Exception {
            var newWf = new WorkflowSourceData("src-wf-1", "New Workflow", 0,
                    new WorkflowConfiguration(), Map.of());
            var source = createSource(List.of(newWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "New Workflow",
                    DiffAction.CREATE, null, null, null, null, null, 0));

            setupPreviewAndAgent("target-1", 1, diffs);

            // Mock IWorkflowStore via CDI for direct create
            String newWfId = "newwfid123456789012";
            var wfDirectStore = Mockito.mock(IWorkflowStore.class);
            var wfResourceId = new IResourceStore.IResourceId() {
                @Override
                public String getId() {
                    return newWfId;
                }
                @Override
                public Integer getVersion() {
                    return 1;
                }
            };
            when(wfDirectStore.create(any())).thenReturn(wfResourceId);

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceWf = (Instance<IWorkflowStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IWorkflowStore.class)).thenReturn(instanceWf);
                when(instanceWf.get()).thenReturn(wfDirectStore);

                URI result = executor.executeUpgrade(source, "target-1", null, null).agentUri();

                assertNotNull(result);
                verify(wfDirectStore).create(any());
                // Verify agent was updated with new workflow appended
                var captor = ArgumentCaptor.forClass(AgentConfiguration.class);
                verify(agentStore).updateAgent(eq("target-1"), eq(1), captor.capture(), any());
                assertTrue(captor.getValue().getWorkflows().stream()
                        .anyMatch(uri -> uri.toString().contains(newWfId)));
            }
        }
    }

    // ==================== Workflow document changes ====================

    /**
     * What happens when the thing that changed is the workflow document itself —
     * the steps, their order, their own config — and not the extension configs
     * hanging off it.
     */
    @Nested
    @DisplayName("Workflow document changes")
    class WorkflowDocumentChanges {

        private static final String WF_ID = "aabbccddeeff112233445566";
        private static final String BEHAVIOR_URI = "eddi://ai.labs.rules/rulestore/rulesets/aaaaaaaaaaaaaaaaaaaaaaaa?version=1";
        private static final String LLM_URI = "eddi://ai.labs.llm/llmstore/llms/bbbbbbbbbbbbbbbbbbbbbbbb?version=1";

        /**
         * The preview says UPDATE for the workflow because its steps really did change.
         * Counting that as {@code skipped} and writing nothing dropped the operator's
         * edit and answered 200 OK with "nothing to do" — the executor disagreeing with
         * the preview it had just shown them.
         */
        @Test
        @DisplayName("a reordered pipeline is written, not counted as skipped")
        void reorderedStepsAreApplied() throws Exception {
            var sourceWfConfig = twoStepWorkflow(true);
            // The written workflow is scanned for the export placeholder too.
            sourceWfConfig.getWorkflowSteps().getFirst().getConfig().put("note", "${vault:REDACTED}");
            var extensionKeys = WorkflowExtensions.scan(sourceWfConfig).stream()
                    .map(WorkflowExtensions.ExtensionRef::key).toList();

            var behaviorExt = new ExtensionSourceData("src-ext-b", "Rules", "behavior",
                    "eddi://ai.labs.behavior", "{}");
            var llmExt = new ExtensionSourceData("src-ext-l", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", "{}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0, sourceWfConfig,
                    Map.of(extensionKeys.get(0), behaviorExt, extensionKeys.get(1), llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, WF_ID, 1, "position", null, null, 0));
            // Neither extension's content changed — only the pipeline around them.
            diffs.add(new ResourceDiff("src-ext-b", "behavior", "Rules",
                    DiffAction.SKIP, "aaaaaaaaaaaaaaaaaaaaaaaa", 1, "type", null, null, -1));
            diffs.add(new ResourceDiff("src-ext-l", "langchain", "GPT Config",
                    DiffAction.SKIP, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "type", null, null, -1));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            // The target still runs the two steps the other way round.
            when(workflowStore.readWorkflow(WF_ID, 1)).thenReturn(twoStepWorkflow(false));
            when(workflowStore.updateWorkflow(eq(WF_ID), eq(1), any())).thenReturn(Response.ok().build());

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(
                    URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WF_ID + "?version=1"))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any())).thenReturn(Response.ok().build());

            UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

            var captor = ArgumentCaptor.forClass(WorkflowConfiguration.class);
            verify(workflowStore).updateWorkflow(eq(WF_ID), eq(1), captor.capture());
            List<WorkflowConfiguration.WorkflowStep> written = captor.getValue().getWorkflowSteps();
            assertEquals("eddi://ai.labs.behavior", written.get(0).getType().toString(),
                    "the source's step order is what the operator previewed");
            assertEquals("eddi://ai.labs.llm", written.get(1).getType().toString());
            // ...still pointing at the target's own resources, never the source's ids.
            assertEquals(BEHAVIOR_URI, written.get(0).getConfig().get("uri"));
            assertEquals(LLM_URI, written.get(1).getConfig().get("uri"));

            assertFalse(result.hasFailures(), result.failures().toString());
            assertEquals(1, result.updated(), "the workflow itself was written");
            assertTrue(result.agentUpdated(), "the agent must point at the new workflow version");
            assertEquals(1, result.warnings().size(), result.warnings().toString());
            assertTrue(result.warnings().getFirst().endsWith("(Workflow 1, " + WF_ID + ")"), result.warnings().toString());

            var agentCaptor = ArgumentCaptor.forClass(AgentConfiguration.class);
            verify(agentStore).updateAgent(eq("target-1"), eq(1), agentCaptor.capture(), any());
            assertEquals("eddi://ai.labs.workflow/workflowstore/workflows/" + WF_ID + "?version=2",
                    agentCaptor.getValue().getWorkflows().getFirst().toString());
        }

        /**
         * The other side of the same decision. A source step referencing something the
         * target workflow does not have would be written pointing at a resource id from
         * the other instance, so the pipeline is left alone and the operator is told
         * why instead of being handed a silent success.
         */
        @Test
        @DisplayName("a source step the target cannot resolve leaves the pipeline alone and is reported")
        void unresolvableSourceStepIsRefused() throws Exception {
            var sourceWfConfig = twoStepWorkflow(true);
            var extensionKeys = WorkflowExtensions.scan(sourceWfConfig).stream()
                    .map(WorkflowExtensions.ExtensionRef::key).toList();

            var behaviorExt = new ExtensionSourceData("src-ext-b", "Rules", "behavior",
                    "eddi://ai.labs.behavior", "{}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0, sourceWfConfig,
                    Map.of(extensionKeys.get(0), behaviorExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, WF_ID, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-b", "behavior", "Rules",
                    DiffAction.SKIP, "aaaaaaaaaaaaaaaaaaaaaaaa", 1, "type", null, null, -1));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            // The target has the behavior step but no LLM step at all.
            var targetWfConfig = new WorkflowConfiguration();
            targetWfConfig.setWorkflowSteps(new ArrayList<>(
                    List.of(step("eddi://ai.labs.behavior", BEHAVIOR_URI))));
            when(workflowStore.readWorkflow(WF_ID, 1)).thenReturn(targetWfConfig);

            UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

            verify(workflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
            assertTrue(result.hasFailures(), "a dropped pipeline change must not be reported as a clean run");
            String reason = result.failures().getFirst().reason();
            assertTrue(reason.contains("eddi://ai.labs.llm#0/config"),
                    "the operator must be told which step could not be applied, got: " + reason);
            assertFalse(result.agentUpdated(), "nothing was written, so no agent version may be burned");
        }

        /** A workflow with a behavior step and an LLM step, in either order. */
        private WorkflowConfiguration twoStepWorkflow(boolean behaviorFirst) {
            var behaviorStep = step("eddi://ai.labs.behavior", BEHAVIOR_URI);
            var llmStep = step("eddi://ai.labs.llm", LLM_URI);
            var config = new WorkflowConfiguration();
            config.setWorkflowSteps(new ArrayList<>(behaviorFirst
                    ? List.of(behaviorStep, llmStep)
                    : List.of(llmStep, behaviorStep)));
            return config;
        }

        private WorkflowConfiguration.WorkflowStep step(String stepType, String extensionUri) {
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create(stepType));
            step.setConfig(new HashMap<>(Map.of("uri", extensionUri)));
            step.setExtensions(new HashMap<>());
            return step;
        }
    }

    // ==================== Error Handling ====================

    @Nested
    @DisplayName("Error handling")
    class ErrorHandling {

        @Test
        @DisplayName("should throw RuntimeException on upgrade failure")
        void throwsOnFailure() {
            var source = createSource(List.of(), List.of());

            when(structuralMatcher.buildPreview(any(), anyString(), anyBoolean()))
                    .thenThrow(new RuntimeException("Preview failed"));

            assertThrows(RuntimeException.class, () -> executor.executeUpgrade(source, "target-1", null, null));
        }

        @Test
        @DisplayName("should propagate exception when agent update fails")
        void propagatesAgentUpdateFailure() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/target-1?version=1"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            var agentConfig = new AgentConfiguration();
            agentConfig.setWorkflows(new ArrayList<>(List.of(workflowUri(WF_FIRST), workflowUri(WF_SECOND))));
            when(agentStore.readAgent("target-1", 1)).thenReturn(agentConfig);
            when(agentStore.updateAgent(eq("target-1"), eq(1), any(), any()))
                    .thenThrow(new RuntimeException("DB error"));

            // A workflow order that actually changes the order is what makes the agent
            // config genuinely need writing; without one — or with one that leaves the
            // list as it is — the executor deliberately does not touch the agent at all.
            assertThrows(RuntimeException.class,
                    () -> executor.executeUpgrade(source, "target-1", null, List.of(WF_SECOND, WF_FIRST)));
        }
    }

    // ==================== Test Helpers ====================

    private static final String WF_FIRST = "a1a1a1a1a1a1a1a1a1a1a1a1";
    private static final String WF_SECOND = "b2b2b2b2b2b2b2b2b2b2b2b2";

    private static URI workflowUri(String id) {
        return URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + id + "?version=1");
    }

    private ResourceDiff agentDiff(String sourceId, String targetId, DiffAction action) {
        return new ResourceDiff(sourceId, "agent", "Agent", action, targetId, 1, "targetAgent", null, null, -1);
    }

    private void setupPreviewAndAgent(String targetAgentId, int version, List<ResourceDiff> diffs) throws Exception {
        var preview = new ImportPreview("src-1", "Source Agent", targetAgentId, "Target Agent", diffs);
        when(structuralMatcher.buildPreview(any(), eq(targetAgentId), eq(true))).thenReturn(preview);

        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + targetAgentId + "?version=" + version));
        when(descriptorStore.readCurrentDescriptor(targetAgentId)).thenReturn(descriptor);

        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(new ArrayList<>());
        when(agentStore.readAgent(targetAgentId, version)).thenReturn(agentConfig);
        when(agentStore.updateAgent(eq(targetAgentId), eq(version), any(), any()))
                .thenReturn(Response.ok().build());
    }

    private IResourceSource createSource(List<WorkflowSourceData> workflows, List<SnippetSourceData> snippets) {
        var agentConfig = new AgentConfiguration();
        return new IResourceSource() {
            @Override
            public AgentSourceData readAgent() {
                return new AgentSourceData("src-1", "Source Agent", agentConfig);
            }
            @Override
            public List<WorkflowSourceData> readWorkflows() {
                return workflows;
            }
            @Override
            public List<SnippetSourceData> readSnippets() {
                return snippets;
            }
        };
    }

    private PromptSnippet createSnippet(String name, String content) {
        var snippet = new PromptSnippet();
        snippet.setName(name);
        snippet.setContent(content);
        return snippet;
    }

    // ==================== Unknown Extension Type ====================

    @Nested
    @DisplayName("Unknown extension type handling")
    class UnknownExtensionType {

        /**
         * The CREATE side, which no longer consults the store registry at all: an
         * extension the target workflow has no step for is refused before any store is
         * chosen, because nothing could reference the resource once written. What still
         * has to hold is that such a resource is reported as a failure naming it, and
         * that nothing at all is written — not reported as created, and no agent
         * version burned.
         */
        @Test
        @DisplayName("a CREATE that cannot be applied is a reported failure that writes nothing")
        @SuppressWarnings("unchecked")
        void createOfAnUnreferenceableExtensionIsReportedAndWritesNothing() throws Exception {
            String wfId = "aabbccddeeff112233445566";

            var unknownExt = new ExtensionSourceData("src-ext-u", "Unknown Config", "unknowntype",
                    "eddi://ai.labs.unknown", "{}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("eddi://ai.labs.unknown#0/config", unknownExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            // CREATE, not UPDATE: this extension has no counterpart in the target.
            diffs.add(new ResourceDiff("src-ext-u", "unknowntype", "Unknown Config",
                    DiffAction.CREATE, null, null, null, null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                assertEquals(1, result.failures().size(), result.failures().toString());
                String reason = result.failures().getFirst().reason();
                assertTrue(reason.contains("unknowntype"), "the reason must name the type, got: " + reason);
                assertTrue(reason.contains("no step"),
                        "the operator must be told the target workflow cannot reference it, got: " + reason);
                assertFalse(reason.contains("did not accept"),
                        "nothing was offered to a store, so no store may be blamed, got: " + reason);
                assertEquals("Unknown Config", result.failures().getFirst().name());

                // Nothing landed, so nothing may be reported as written either.
                assertEquals(0, result.created());
                assertEquals(0, result.updated());
                assertFalse(result.agentUpdated(), "a failed create must not bump the agent version");
            }
        }

        /**
         * m5 — an extension type with no registered store is a wiring mistake, and the
         * operator has to be told that. {@code updateExtension} used to catch the
         * {@code IllegalArgumentException} that says so and answer null, which the
         * caller reported as "the store did not accept the update" — the opposite
         * diagnosis, pointing at a store that was never consulted.
         */
        @Test
        @DisplayName("an unregistered extension type is reported as a wiring error, not a store rejection")
        @SuppressWarnings("unchecked")
        void unregisteredTypeIsReportedAsWiringError() throws Exception {
            String wfId = "aabbccddeeff112233445566";

            var unknownExt = new ExtensionSourceData("src-ext-u", "Unknown Config", "unknowntype",
                    "eddi://ai.labs.unknown", "{}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("eddi://ai.labs.unknown#0/config", unknownExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-u", "unknowntype", "Unknown Config",
                    DiffAction.UPDATE, "cccccccccccccccccccccccc", 2, "type", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                assertEquals(1, result.failures().size(), result.failures().toString());
                String reason = result.failures().get(0).reason();
                assertTrue(reason.contains("No store operations are registered"),
                        "the operator must be told the type is unregistered, got: " + reason);
                assertTrue(reason.contains("unknowntype"), "the reason must name the type, got: " + reason);
                assertFalse(reason.contains("did not accept"),
                        "a wiring mistake must not be reported as a store rejection, got: " + reason);
            }
        }
    }

    // ==================== 'nothing to do' agent URI ====================

    @Nested
    @DisplayName("Agent URI of an upgrade that wrote nothing")
    class NoOpAgentUri {

        /**
         * m8 — when an upgrade writes nothing, the agent URI it reports must not name a
         * version that was guessed. The version lookup swallows every descriptor
         * failure and answers 1, so this path handed the caller {@code ?version=1} for
         * an agent that may well have been at v14.
         */
        @Test
        @DisplayName("reports no version rather than guessing 1 when the descriptor cannot be read")
        void unreadableDescriptorReportsNoVersion() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);
            when(descriptorStore.readDescriptor(eq("target-1"), isNull()))
                    .thenThrow(new RuntimeException("descriptor store unavailable"));

            // Nothing to write: no workflow was updated or created, no order given.
            UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

            assertFalse(result.agentUpdated(), "nothing changed, so the agent must not be rewritten");
            assertEquals(IRestAgentStore.resourceURI + "target-1", result.agentUri().toString(),
                    "an unresolvable version must be omitted, never guessed as 1");
            verify(agentStore, never()).updateAgent(anyString(), anyInt(), any(), any());
        }

        @Test
        @DisplayName("reports the version the descriptor actually names")
        void readableDescriptorReportsItsVersion() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(URI.create(
                    "eddi://ai.labs.agent/agentstore/agents/target-1?version=14"));
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

            assertEquals(IRestAgentStore.resourceURI + "target-1?version=14",
                    result.agentUri().toString());
        }
    }

    // ==================== updateExtension non-200 response ====================

    @Nested
    @DisplayName("Extension update non-200 response")
    class ExtensionUpdateNon200 {

        @Test
        @DisplayName("should return null URI when store returns non-200")
        @SuppressWarnings("unchecked")
        void nonOkResponseReturnsNullUri() throws Exception {
            String wfId = "aabbccddeeff112233445566";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain", "ai.labs.llm", "{\"model\":\"gpt-4\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("ai.labs.llm", llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(jsonSerialization.deserialize(eq("{\"model\":\"gpt-4\"}"), any()))
                    .thenReturn(new LlmConfiguration(List.of()));
            // Return 500 instead of 200
            when(llmStore.updateLlm(eq(extId), eq(2), any()))
                    .thenReturn(Response.serverError().build());

            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                URI result = executor.executeUpgrade(source, "target-1", null, null).agentUri();

                // Should still succeed (extension update returned null URI, no workflow update
                // needed)
                assertNotNull(result);
                verify(llmStore).updateLlm(eq(extId), eq(2), any());
                // Workflow should NOT be updated since no extension URIs were collected
                verify(workflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
            }
        }
    }

    // ==================== createNewWorkflow failure ====================

    @Nested
    @DisplayName("createNewWorkflow failure")
    class CreateNewWorkflowFailure {

        @Test
        @DisplayName("should return null when CDI/store throws during workflow creation")
        @SuppressWarnings("unchecked")
        void workflowCreationFailureReturnsNull() throws Exception {
            var newWf = new WorkflowSourceData("src-wf-1", "New Workflow", 0,
                    new WorkflowConfiguration(), Map.of());
            var source = createSource(List.of(newWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "New Workflow",
                    DiffAction.CREATE, null, null, null, null, null, 0));

            setupPreviewAndAgent("target-1", 1, diffs);

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceWf = (Instance<IWorkflowStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IWorkflowStore.class)).thenReturn(instanceWf);
                when(instanceWf.get()).thenThrow(new RuntimeException("CDI lookup failed"));

                // Should NOT throw — createNewWorkflow catches and records the failure
                var result = executor.executeUpgrade(source, "target-1", null, null);

                assertNotNull(result.agentUri());
                // Nothing landed, so no agent version is burned — and the failure is
                // reported rather than logged and forgotten behind a 201.
                verify(agentStore, never()).updateAgent(anyString(), anyInt(), any(), any());
                assertTrue(result.hasFailures());
                assertEquals("workflow", result.failures().getFirst().resourceType());
            }
        }
    }

    // ==================== updateWorkflowExtensionUris edge cases
    // ====================

    @Nested
    @DisplayName("updateWorkflowExtensionUris edge cases")
    class UpdateWorkflowExtensionUrisEdgeCases {

        @Test
        @DisplayName("should skip step when step.getType() is null")
        @SuppressWarnings("unchecked")
        void nullStepTypeSkipped() throws Exception {
            String wfId = "aabbccddeeff112233445566";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain", "ai.labs.llm", "{\"model\":\"gpt-4\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("ai.labs.llm", llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(jsonSerialization.deserialize(eq("{\"model\":\"gpt-4\"}"), any()))
                    .thenReturn(new LlmConfiguration(List.of()));
            when(llmStore.updateLlm(eq(extId), eq(2), any())).thenReturn(Response.ok().build());

            // Workflow config with a step that has NULL type
            var targetWfConfig = new WorkflowConfiguration();
            var nullTypeStep = new WorkflowConfiguration.WorkflowStep();
            nullTypeStep.setType(null); // null type — should be skipped
            targetWfConfig.setWorkflowSteps(List.of(nullTypeStep));
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(targetWfConfig);

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                URI result = executor.executeUpgrade(source, "target-1", null, null).agentUri();

                assertNotNull(result);
                // Workflow should NOT be updated since null type step was skipped (no match)
                verify(workflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
            }
        }
    }

    // ==================== readLatestVersion edge cases ====================

    /**
     * What happens when the agent's current version cannot be established.
     * <p>
     * These three used to assert that it "defaults to 1" — which is what the defect
     * did, and what made it invisible: writing against version 1 is correct for an
     * agent that has never been synced, and a 409 for every agent that has. The
     * contract now is that a version that cannot be established is not guessed at.
     */
    @Nested
    @DisplayName("an agent version that cannot be established")
    class UnknownAgentVersion {

        @Test
        @DisplayName("a descriptor that is absent is not taken to mean version 1")
        void nullDescriptorDefaultsTo1() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(null);

            var thrown = assertThrows(RuntimeException.class,
                    () -> executor.executeUpgrade(source, "target-1", null, List.of("wf-1")));

            assertTrue(thrown.getMessage().contains("could not be established"),
                    "the reason has to say the version is unknown, was: " + thrown.getMessage());
            // Nothing is written against a guessed version.
            verify(agentStore, never()).updateAgent(eq("target-1"), anyInt(), any(), any());
        }

        @Test
        @DisplayName("a descriptor naming no resource is not taken to mean version 1")
        void nullResourceDefaultsTo1() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            var descriptor = new DocumentDescriptor();
            descriptor.setResource(null);
            when(descriptorStore.readCurrentDescriptor("target-1")).thenReturn(descriptor);

            var thrown = assertThrows(RuntimeException.class,
                    () -> executor.executeUpgrade(source, "target-1", null, List.of("wf-1")));

            assertTrue(thrown.getMessage().contains("could not be established"),
                    "the reason has to say the version is unknown, was: " + thrown.getMessage());
            // Nothing is written against a guessed version.
            verify(agentStore, never()).updateAgent(eq("target-1"), anyInt(), any(), any());
        }

        @Test
        @DisplayName("a descriptor store that fails is not taken to mean version 1")
        void exceptionDefaultsTo1() throws Exception {
            var source = createSource(List.of(), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));

            var preview = new ImportPreview("src-1", "Source Agent", "target-1", "Target Agent", diffs);
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenReturn(preview);

            when(descriptorStore.readCurrentDescriptor("target-1"))
                    .thenThrow(new RuntimeException("descriptor store unavailable"));

            var thrown = assertThrows(RuntimeException.class,
                    () -> executor.executeUpgrade(source, "target-1", null, List.of("wf-1")));

            assertTrue(thrown.getMessage().contains("could not be established"),
                    "the reason has to say the version is unknown, was: " + thrown.getMessage());
            // Nothing is written against a guessed version.
            verify(agentStore, never()).updateAgent(eq("target-1"), anyInt(), any(), any());
        }
    }

    // ==================== Snippet processing exception ====================

    @Nested
    @DisplayName("Snippet exception handling")
    class SnippetExceptionHandling {

        @Test
        @DisplayName("should continue when snippetStore throws during snippet processing")
        void snippetStoreThrowsContinues() throws Exception {
            var sourceSnippet = new SnippetSourceData("src-snp-1", "greeting",
                    createSnippet("greeting", "Hello!"));

            var source = createSource(List.of(), List.of(sourceSnippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "greeting",
                    DiffAction.UPDATE, "tgt-snp-1", 2, "name", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            doThrow(new RuntimeException("DB error"))
                    .when(snippetStore).updateSnippet(anyString(), anyInt(), any());

            // Should NOT throw — processSnippet catches and reports
            UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

            // A non-null agent URI comes back whether or not anything was written, so
            // it says nothing on its own: the snippet that did not land has to be named.
            assertNotNull(result.agentUri());
            assertEquals(1, result.failures().size(), result.failures().toString());
            assertEquals("snippet", result.failures().getFirst().resourceType());
            assertEquals(0, result.updated());
        }
    }

    // ==================== Extension processing exception ====================

    @Nested
    @DisplayName("Extension exception handling")
    class ExtensionExceptionHandling {

        @Test
        @DisplayName("should continue when extension update fails with exception")
        @SuppressWarnings("unchecked")
        void extensionUpdateExceptionContinues() throws Exception {
            String wfId = "aabbccddeeff112233445566";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";

            var llmExt = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain", "ai.labs.llm", "{\"model\":\"gpt-4\"}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("ai.labs.llm", llmExt));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            when(jsonSerialization.deserialize(eq("{\"model\":\"gpt-4\"}"), any()))
                    .thenThrow(new RuntimeException("Deserialization failed"));

            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(new WorkflowConfiguration());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito
                        .mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(Mockito.mock(IRestLlmStore.class));

                // Should NOT throw — extension processing catches and reports
                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                // The agent URI is reported even by a run that wrote nothing, so the
                // extension that could not be deserialized has to be named as a failure.
                assertNotNull(result.agentUri());
                assertEquals(1, result.failures().size(), result.failures().toString());
                assertEquals("langchain", result.failures().getFirst().resourceType());
                assertEquals(0, result.updated());
            }
        }
    }

    // ==================== dispatchUpdate for all config types ====================

    @Nested
    @DisplayName("dispatchUpdate for all config types")
    class DispatchUpdateAllTypes {

        @Test
        @DisplayName("should dispatch update for DictionaryConfiguration")
        @SuppressWarnings("unchecked")
        void dispatchDictionary() throws Exception {
            verifyDispatchUpdate("regulardictionary", "ai.labs.parser", "ai.labs.dictionary",
                    DictionaryConfiguration.class,
                    IRestDictionaryStore.class);
        }

        @Test
        @DisplayName("should dispatch update for RuleSetConfiguration")
        @SuppressWarnings("unchecked")
        void dispatchRuleSet() throws Exception {
            verifyDispatchUpdate("behavior", "ai.labs.behavior", "ai.labs.rules",
                    RuleSetConfiguration.class,
                    IRestRuleSetStore.class);
        }

        @Test
        @DisplayName("should dispatch update for ApiCallsConfiguration")
        @SuppressWarnings("unchecked")
        void dispatchApiCalls() throws Exception {
            verifyDispatchUpdate("httpcalls", "ai.labs.httpcalls", "ai.labs.apicalls",
                    ApiCallsConfiguration.class,
                    IRestApiCallsStore.class);
        }

        @Test
        @DisplayName("should dispatch update for PropertySetterConfiguration")
        @SuppressWarnings("unchecked")
        void dispatchPropertySetter() throws Exception {
            verifyDispatchUpdate("property", "ai.labs.property", "ai.labs.property",
                    PropertySetterConfiguration.class,
                    IRestPropertySetterStore.class);
        }

        @Test
        @DisplayName("should dispatch update for OutputConfigurationSet")
        @SuppressWarnings("unchecked")
        void dispatchOutput() throws Exception {
            verifyDispatchUpdate("output", "ai.labs.output", "ai.labs.output",
                    OutputConfigurationSet.class,
                    IRestOutputStore.class);
        }

        @Test
        @DisplayName("should dispatch update for McpCallsConfiguration")
        @SuppressWarnings("unchecked")
        void dispatchMcpCalls() throws Exception {
            verifyDispatchUpdate("mcpcalls", "ai.labs.mcpcalls", "ai.labs.mcpcalls",
                    McpCallsConfiguration.class,
                    IRestMcpCallsStore.class);
        }

        /**
         * RAG was the one registered extension type with no dispatch test, so a typo in
         * its row of the store table would have shipped: every RAG config in a synced
         * agent would be reported as "the store did not accept the update" while the
         * other seven types synced fine.
         */
        @Test
        @DisplayName("should dispatch update for RagConfiguration")
        @SuppressWarnings("unchecked")
        void dispatchRag() throws Exception {
            verifyDispatchUpdate("rag", "ai.labs.rag", "ai.labs.rag",
                    RagConfiguration.class,
                    IRestRagStore.class);
        }

        /**
         * An upgrade or sync writes a knowledge base its owner cannot edit first, so it
         * must reach the store through the lenient update: run through the real
         * dispatch, against a store whose interactive update refuses what an older
         * version accepted.
         */
        @Test
        @DisplayName("a RagConfiguration is written through the lenient update, never the interactive one")
        @SuppressWarnings({"unchecked", "rawtypes"})
        void ragUpdateIsLenient() throws Exception {
            String wfId = "aabbccddeeff112233445566";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";
            String extUri = "eddi://ai.labs.rag/store/resources/" + extId + "?version=2";
            var sourceWfConfig = workflowWithStep("ai.labs.rag", extUri);
            String extensionKey = WorkflowExtensions.scan(sourceWfConfig).getFirst().key();
            var ext = new ExtensionSourceData("src-ext-1", "Config", "rag", "ai.labs.rag", "{}");
            var source = createSource(List.of(new WorkflowSourceData("src-wf-1", "Workflow 1", 0, sourceWfConfig, Map.of(extensionKey, ext))),
                    List.of());
            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1", DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "rag", "Config", DiffAction.UPDATE, extId, 2, "type", null, null, -1));
            setupPreviewAndAgent("target-1", 1, diffs);
            when(jsonSerialization.deserialize(eq("{}"), any())).thenReturn(new RagConfiguration());
            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(workflowWithStep("ai.labs.rag", extUri));
            when(workflowStore.updateWorkflow(eq(wfId), eq(1), any())).thenReturn(Response.ok().build());

            // The real store's two updates: the interactive one refuses an older config.
            RestRagStore ragStore = Mockito.mock(RestRagStore.class);
            when(ragStore.updateRag(anyString(), any(), any())).thenThrow(new BadRequestException("minScore must be between 0 and 1"));
            when(ragStore.updateRagLenient(anyString(), any(), any())).thenReturn(Response.ok().build());

            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instance = (Instance) Mockito.mock(Instance.class);
                when(cdiInstance.select(IRestRagStore.class)).thenReturn(instance);
                when(instance.get()).thenReturn(ragStore);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                assertFalse(result.hasFailures(), result.failures().toString());
                verify(ragStore).updateRagLenient(eq(extId), eq(2), any(RagConfiguration.class));
                verify(ragStore).keepPersonalSettings(eq(extId), eq(2), any(RagConfiguration.class));
                verify(ragStore, never()).updateRag(anyString(), any(), any());
            }
        }

        /**
         * Runs one extension of the given type all the way through: store dispatch, the
         * workflow repoint that follows it, and the agent version that follows that.
         * <p>
         * The old form asserted only that {@code agentUri()} came back non-null, which
         * an upgrade returns even when every resource in it failed — the agent URI is
         * reported whether or not anything was written. A row of the store table
         * pointing at the wrong CDI type therefore left the dispatch throwing, the
         * extension recorded as a failure, and this test green. The assertion has to be
         * that the run is clean.
         */
        @SuppressWarnings({"unchecked", "rawtypes"})
        private void verifyDispatchUpdate(String extensionType, String stepType, String resourceAuthority,
                                          Class<?> configClass, Class<?> restStoreClass)
                throws Exception {
            String wfId = "aabbccddeeff112233445566";
            String extId = "bbbbbbbbbbbbbbbbbbbbbbbb";
            String extUri = "eddi://" + resourceAuthority + "/store/resources/" + extId + "?version=2";

            var sourceWfConfig = workflowWithStep(stepType, extUri);
            String extensionKey = WorkflowExtensions.scan(sourceWfConfig).getFirst().key();

            var ext = new ExtensionSourceData("src-ext-1", "Config", extensionType, stepType, "{}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    sourceWfConfig, Map.of(extensionKey, ext));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, wfId, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", extensionType, "Config",
                    DiffAction.UPDATE, extId, 2, "type", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            // Every store's update method answers 200, whatever it is called, so the
            // only thing that can go wrong here is the dispatch itself.
            Object mockStore = Mockito.mock(restStoreClass, invocation -> invocation.getMethod().getReturnType() == Response.class
                    ? Response.ok().build()
                    : Mockito.RETURNS_DEFAULTS.answer(invocation));
            Object mockConfig = Mockito.mock(configClass);
            when(jsonSerialization.deserialize(eq("{}"), any())).thenReturn(mockConfig);

            when(workflowStore.readWorkflow(wfId, 1)).thenReturn(workflowWithStep(stepType, extUri));
            when(workflowStore.updateWorkflow(eq(wfId), eq(1), any())).thenReturn(Response.ok().build());

            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);

                var instance = (Instance) Mockito.mock(Instance.class);
                when(cdiInstance.select(restStoreClass)).thenReturn(instance);
                when(instance.get()).thenReturn(mockStore);

                UpgradeResult result = executor.executeUpgrade(source, "target-1", null, null);

                assertNotNull(result.agentUri());
                assertFalse(result.hasFailures(), result.failures().toString());
                assertEquals(2, result.updated(),
                        "the extension and the workflow that references it are both written");
                assertFalse(Mockito.mockingDetails(mockStore).getInvocations().isEmpty(),
                        "the update never reached " + restStoreClass.getSimpleName());
            }
        }

        private WorkflowConfiguration workflowWithStep(String stepType, String extensionUri) {
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://" + stepType));
            step.setConfig(new HashMap<>(Map.of("uri", extensionUri)));
            step.setExtensions(new HashMap<>());
            var config = new WorkflowConfiguration();
            config.setWorkflowSteps(new ArrayList<>(List.of(step)));
            return config;
        }
    }

    // ==================== Failure reporting and secret fallbacks
    // ====================

    /**
     * What an upgrade does when the pieces it depends on misbehave. Every case here
     * used to end the same way — a 500 with a message the operator could not act
     * on, or a production credential overwritten with the export's placeholder.
     */
    @Nested
    @DisplayName("Failure reporting and secret fallbacks")
    class FailurePathsAndSecretFallbacks {

        private static final String WF_ID = "aabbccddeeff112233445566";
        private static final String EXT_ID = "bbbbbbbbbbbbbbbbbbbbbbbb";
        private static final String SCRUBBED = "{\"apiKey\":\"${vault:REDACTED}\",\"model\":\"gpt-4\"}";

        private BackupMetrics metrics;
        private UpgradeExecutor executorWithMetrics;

        @BeforeEach
        void useAnObservableMetricsBean() {
            metrics = Mockito.mock(BackupMetrics.class);
            executorWithMetrics = new UpgradeExecutor(agentStore, workflowStore, snippetStore,
                    jsonSerialization, structuralMatcher, descriptorStore, metrics,
                    mock(ResourceAccessGuard.class));
        }

        /**
         * A target agent that cannot be read is the one actionable failure of a sync.
         * Wrapping it in a RuntimeException turned the operator's 404 into a 500, which
         * says "the server is broken" about a mistyped agent id.
         */
        @Test
        @DisplayName("a WebApplicationException from the preview reaches the caller unwrapped")
        void webApplicationExceptionIsRethrownAsItIs() throws Exception {
            var notFound = new NotFoundException("Target agent target-1 does not exist.");
            when(structuralMatcher.buildPreview(any(), eq("target-1"), eq(true))).thenThrow(notFound);

            var thrown = assertThrows(NotFoundException.class,
                    () -> executorWithMetrics.executeUpgrade(createSource(List.of(), List.of()),
                            "target-1", null, null));

            assertSame(notFound, thrown, "the status the operator needs must not be repackaged");
            verify(metrics).upgradeFailed();
            verify(metrics, never()).upgradeCompleted(anyInt(), anyInt(), anyInt(), anyInt());
        }

        /**
         * A snippet and an extension the preview marked SKIP must be counted as
         * skipped, not silently ignored: "skipped 2" is how an operator tells "the sync
         * found nothing to do" from "the sync did nothing".
         */
        @Test
        @DisplayName("SKIP rows are counted as skipped, and nothing is written for them")
        void skippedRowsAreCounted() throws Exception {
            var snippet = new SnippetSourceData("src-snp-1", "greeting", createSnippet("greeting", "Hi"));
            var ext = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", "{}");
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("eddi://ai.labs.llm#0/config", ext));
            var source = createSource(List.of(sourceWf), List.of(snippet));

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-snp-1", "snippet", "greeting",
                    DiffAction.SKIP, "tgt-snp-1", 1, "name", null, null, -1));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, WF_ID, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.SKIP, EXT_ID, 2, "type", null, null, -1));

            setupPreviewAndAgent("target-1", 1, diffs);

            UpgradeResult result = executorWithMetrics.executeUpgrade(source, "target-1", null, null);

            // snippet + extension + the workflow that had nothing to write
            assertEquals(3, result.skipped());
            assertEquals(0, result.updated());
            assertEquals(0, result.created());
            assertFalse(result.hasFailures());
            verify(snippetStore, never()).updateSnippet(anyString(), anyInt(), any());
            verify(agentStore, never()).updateAgent(anyString(), anyInt(), any(), any());
            verify(metrics).upgradeCompleted(0, 0, 3, 0);
        }

        /**
         * With no readable target config there is no value to put back, so the
         * placeholder is written and reported rather than guessed at. Silently
         * substituting anything else would be inventing a credential.
         */
        @Test
        @DisplayName("an unreadable target leaves the placeholder in place instead of guessing")
        void unreadableTargetKeepsThePlaceholder() throws Exception {
            String written = writeExtension(SCRUBBED, null);

            assertEquals(SCRUBBED, written,
                    "with nothing to restore from, the source content must go through untouched");
        }

        /**
         * A placeholder the target has no counterpart for stays a placeholder. The
         * operator has to supply that value by hand — writing the target's unrelated
         * neighbouring field into it would be worse than leaving the gap visible.
         */
        @Test
        @DisplayName("a placeholder the target cannot answer survives the merge")
        void placeholderWithoutACounterpartSurvives() throws Exception {
            String written = writeExtension(SCRUBBED, "{\"model\":\"gpt-3\"}");

            assertNotNull(written);
            assertTrue(written.contains("${vault:REDACTED}"),
                    "the gap must stay visible rather than be filled with something else: " + written);
            assertTrue(written.contains("gpt-4"), "everything else still comes from the source: " + written);
        }

        /**
         * If the merge itself cannot be completed, the source content is written as it
         * stands. Returning null instead would have blanked the target's config.
         */
        @Test
        @DisplayName("content that cannot be parsed is written as-is, never as nothing")
        void unparseableContentIsWrittenAsIs() throws Exception {
            // doThrow, not when(...).thenThrow: the when-form would first invoke the
            // round-tripping answer the helper installs, with an empty argument.
            String written = writeExtension(SCRUBBED, "{\"apiKey\":\"sk-live-abc\"}",
                    () -> doThrow(new IOException("not JSON"))
                            .when(jsonSerialization).deserialize(anyString()));

            assertEquals(SCRUBBED, written);
        }

        /**
         * Same guarantee on the other side of the merge: a serializer answering null
         * must not turn into a null config write.
         */
        @Test
        @DisplayName("a serializer answering null falls back to the source content")
        void serializerAnsweringNullFallsBackToTheSource() throws Exception {
            String written = writeExtension(SCRUBBED, "{\"apiKey\":\"sk-live-abc\"}",
                    () -> doReturn(null).when(jsonSerialization).serialize(any()));

            assertEquals(SCRUBBED, written);
        }

        /** Stubbing applied after the helper's own JSON defaults, so it wins. */
        private interface JsonStubs {
            void apply() throws Exception;
        }

        /**
         * Runs one LLM extension UPDATE through the executor and returns the JSON the
         * store was actually asked to write.
         *
         * @param targetContent
         *            the target's current config as the preview reports it, or null
         *            when it could not be read
         */
        private String writeExtension(String sourceContent, String targetContent) throws Exception {
            return writeExtension(sourceContent, targetContent, null);
        }

        @SuppressWarnings("unchecked")
        private String writeExtension(String sourceContent, String targetContent, JsonStubs overrides)
                throws Exception {
            var ext = new ExtensionSourceData("src-ext-1", "GPT Config", "langchain",
                    "eddi://ai.labs.llm", sourceContent);
            var sourceWf = new WorkflowSourceData("src-wf-1", "Workflow 1", 0,
                    new WorkflowConfiguration(), Map.of("eddi://ai.labs.llm#0/config", ext));
            var source = createSource(List.of(sourceWf), List.of());

            List<ResourceDiff> diffs = new ArrayList<>();
            diffs.add(agentDiff("src-1", "target-1", DiffAction.SKIP));
            diffs.add(new ResourceDiff("src-wf-1", "workflow", "Workflow 1",
                    DiffAction.UPDATE, WF_ID, 1, "position", null, null, 0));
            diffs.add(new ResourceDiff("src-ext-1", "langchain", "GPT Config",
                    DiffAction.UPDATE, EXT_ID, 2, "type", sourceContent, targetContent, -1));

            setupPreviewAndAgent("target-1", 1, diffs);
            when(workflowStore.readWorkflow(WF_ID, 1)).thenReturn(new WorkflowConfiguration());

            // Real JSON round-tripping — the merge under test is about JSON, not mocks.
            var mapper = new ObjectMapper();
            when(jsonSerialization.deserialize(anyString()))
                    .thenAnswer(inv -> mapper.readValue((String) inv.getArgument(0), Object.class));
            when(jsonSerialization.serialize(any()))
                    .thenAnswer(inv -> mapper.writeValueAsString(inv.getArgument(0)));
            if (overrides != null) {
                overrides.apply();
            }

            var writtenJson = new AtomicReference<String>();
            when(jsonSerialization.deserialize(anyString(), eq(LlmConfiguration.class)))
                    .thenAnswer(inv -> {
                        writtenJson.set(inv.getArgument(0));
                        return new LlmConfiguration(List.of());
                    });

            var llmStore = Mockito.mock(IRestLlmStore.class);
            when(llmStore.updateLlm(eq(EXT_ID), eq(2), any())).thenReturn(Response.ok().build());

            @SuppressWarnings("rawtypes")
            MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
            try (cdiMock) {
                var cdiInstance = Mockito.mock(CDI.class);
                cdiMock.when(CDI::current).thenReturn(cdiInstance);
                var instanceLlm = (Instance<IRestLlmStore>) Mockito.mock(Instance.class);
                when(cdiInstance.select(IRestLlmStore.class)).thenReturn(instanceLlm);
                when(instanceLlm.get()).thenReturn(llmStore);

                executorWithMetrics.executeUpgrade(source, "target-1", null, null);
            }

            assertNotNull(writtenJson.get(), "the store update never ran");
            return writtenJson.get();
        }
    }
}
