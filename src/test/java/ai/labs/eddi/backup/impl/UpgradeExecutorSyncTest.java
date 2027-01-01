/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IResourceSource.AgentSourceData;
import ai.labs.eddi.backup.IResourceSource.ExtensionSourceData;
import ai.labs.eddi.backup.IResourceSource.SnippetSourceData;
import ai.labs.eddi.backup.IResourceSource.WorkflowSourceData;
import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.output.IOutputStore;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a sync writes when the source moved on structurally — a step or a whole
 * workflow added or removed, an agent setting changed, a resource edited on the
 * target in the meantime. Each case once either refused, wrote something that
 * could not be deployed, or silently overwrote a local change.
 */
@DisplayName("UpgradeExecutor — structural changes and local edits")
class UpgradeExecutorSyncTest {

    private static final String AGENT = "a0a0a0a0a0a0a0a0a0a0a0a0";
    private static final String WF = "b0b0b0b0b0b0b0b0b0b0b0b0";
    private static final String WF2 = "b1b1b1b1b1b1b1b1b1b1b1b1";
    private static final String LLM = "c0c0c0c0c0c0c0c0c0c0c0c0";
    private static final String CREATED_OUT = "e0e0e0e0e0e0e0e0e0e0e0e0";
    private static final String CREATED_WF = "f0f0f0f0f0f0f0f0f0f0f0f0";
    private static final String SRC_WF = "b9b9b9b9b9b9b9b9b9b9b9b9";
    private static final String SRC_WF2 = "b8b8b8b8b8b8b8b8b8b8b8b8";
    private static final String SRC_LLM = "c9c9c9c9c9c9c9c9c9c9c9c9";
    private static final String SRC_OUT = "d9d9d9d9d9d9d9d9d9d9d9d9";
    private static final String SRC_SNIPPET = "a9a9a9a9a9a9a9a9a9a9a9a9";
    private static final String CREATED_SNIPPET = "a1a1a1a1a1a1a1a1a1a1a1a1";
    private static final String VALID_HEALTH = "{\"healthConfig\":{\"outcomes\":{\"order_done\":\"RESOLVED\"}}}";
    private static final String INVALID_HEALTH = "{\"healthConfig\":{\"outcomes\":{\"order_done\":\"NOT_AN_OUTCOME\"}}}";
    private static final String OUTPUT_JSON = "{\"outputSet\":[]}";
    private static final String LLM_JSON = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"systemMessage\":\"new\"}}]}";

    private final ObjectMapper mapper = new ObjectMapper();
    private IRestAgentStore agentStore;
    private IRestWorkflowStore workflowStore;
    private IDocumentDescriptorStore descriptorStore;
    private StructuralMatcher matcher;
    private IOutputStore outputDocuments;
    private IWorkflowStore workflowDocuments;
    private IRestLlmStore llmStore;
    private UpgradeExecutor executor;
    private AgentConfiguration targetAgent;
    private ResourceAccessGuard accessGuard;
    private IRestPromptSnippetStore snippetStore;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IRestAgentStore.class);
        workflowStore = mock(IRestWorkflowStore.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        matcher = mock(StructuralMatcher.class);
        outputDocuments = mock(IOutputStore.class);
        workflowDocuments = mock(IWorkflowStore.class);
        llmStore = mock(IRestLlmStore.class);
        accessGuard = mock(ResourceAccessGuard.class);
        snippetStore = mock(IRestPromptSnippetStore.class);
        lenient().when(accessGuard.stampNewDescriptor(any())).thenAnswer(inv -> inv.getArgument(0));

        executor = new UpgradeExecutor(agentStore, workflowStore, snippetStore,
                new JsonSerialization(mapper), matcher, descriptorStore, mock(BackupMetrics.class), accessGuard);

        targetAgent = new AgentConfiguration();
        targetAgent.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        lenient().when(agentStore.getCurrentResourceId(AGENT)).thenReturn(resourceId(AGENT, 5));
        lenient().when(agentStore.readAgent(AGENT, 5)).thenReturn(targetAgent);
        lenient().when(agentStore.updateAgent(eq(AGENT), eq(5), any(), any())).thenReturn(Response.ok().build());
        lenient().when(descriptorStore.readDescriptor(anyString(), anyInt())).thenAnswer(inv -> new DocumentDescriptor());

        lenient().when(workflowStore.readWorkflow(WF, 2)).thenReturn(workflow(step("llm", uri("llm", LLM, 3))));
        lenient().when(workflowStore.updateWorkflow(eq(WF), eq(2), any())).thenReturn(Response.ok().build());
        lenient().when(outputDocuments.create(any())).thenReturn(resourceId(CREATED_OUT, 1));
        lenient().when(workflowDocuments.create(any())).thenReturn(resourceId(CREATED_WF, 1));
        lenient().when(llmStore.updateLlm(anyString(), anyInt(), any())).thenReturn(Response.ok().build());
    }

    @Test
    @DisplayName("a caller who cannot EDIT the target is refused before anything is read or written")
    void callerWithoutEditOnTheTargetIsRefusedUpFront() throws Exception {
        // Review finding: the guarded agent write is the LAST step, so a caller with
        // only VIEW/USE on the target got snippets, extensions and workflows written
        // first and then a 403 on the agent — a half-applied upgrade, reported as 500.
        when(accessGuard.requireAccess(AGENT, AccessLevel.EDIT, "agent"))
                .thenThrow(new ForbiddenException("Access denied: you do not have edit access to this agent"));
        var source = source(workflowData(SRC_WF, 0, llmAndOutput(), llmAndOutputExtensions()));

        assertThrows(ForbiddenException.class, () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null)));

        verify(matcher, never()).buildPreview(any(), any(), anyBoolean());
        verify(outputDocuments, never()).create(any());
        verify(agentStore, never()).updateAgent(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a step the source added is created and placed in the adopted workflow")
    void addedStepIsCreatedAndPlaced() {
        var source = source(workflowData(SRC_WF, 0, llmAndOutput(), llmAndOutputExtensions()));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.UPDATE, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.SKIP, LLM, 3, -1),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        // Refusing this made "add a step on staging, promote" impossible without
        // hand-editing production.
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(1, result.created());
        var written = ArgumentCaptor.forClass(WorkflowConfiguration.class);
        verify(workflowStore).updateWorkflow(eq(WF), eq(2), written.capture());
        List<String> uris = WorkflowExtensions.scan(written.getValue()).stream()
                .map(ref -> ref.extensionUri().toString()).toList();
        assertEquals(List.of(uri("llm", LLM, 3).toString(), uri("output", CREATED_OUT, 1).toString()), uris,
                "the adopted steps name the target's own resources — never the source's ids");
    }

    @Test
    @DisplayName("a step the source added is not created when its workflow is left out — nothing could place it")
    void addedStepIsNotCreatedWithoutItsWorkflow() throws Exception {
        var source = source(workflowData(SRC_WF, 0, llmAndOutput(), llmAndOutputExtensions()));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.UPDATE, WF, 2, 0),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, Set.of(SRC_OUT), null));

        verify(outputDocuments, never()).create(any());
        assertEquals(1, result.failures().size(), result.failures().toString());
        assertTrue(result.failures().getFirst().reason().contains("left out of the selection"),
                result.failures().getFirst().reason());
    }

    /**
     * The orphan this guards against: two steps added, only one selected. The
     * adoption that would place the selected one cannot happen — the other step
     * would name a resource that does not exist here — so creating the selected one
     * anyway left it in the store with nothing referencing it, and every later sync
     * made another.
     */
    @Test
    @DisplayName("an added step is not created when a sibling added step was left out — the adoption cannot happen")
    void addedStepIsNotCreatedWhenItsSiblingWasLeftOut() throws Exception {
        String secondOut = "d8d8d8d8d8d8d8d8d8d8d8d8";
        var config = workflow(step("llm", uri("llm", SRC_LLM, 1)), step("output", uri("output", SRC_OUT, 1)),
                step("output", uri("output", secondOut, 1)));
        Map<String, ExtensionSourceData> extensions = new LinkedHashMap<>(llmAndOutputExtensions());
        extensions.put("eddi://ai.labs.output#1/config",
                new ExtensionSourceData(secondOut, "Second output", "output", "eddi://ai.labs.output", OUTPUT_JSON));
        var source = source(workflowData(SRC_WF, 0, config, extensions));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.UPDATE, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.SKIP, LLM, 3, -1),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1),
                row(secondOut, "output", DiffAction.CREATE, null, null, -1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, Set.of(SRC_WF, SRC_LLM, SRC_OUT), null));

        verify(outputDocuments, never()).create(any());
        assertTrue(result.failures().stream().anyMatch(failure -> failure.reason().contains("Second output")),
                result.failures().toString());
    }

    /**
     * The same orphan through an authoring policy: two steps added, the second
     * refused (a restricted LLM provider, say). Checked one create at a time, the
     * first was created, the second refused, the adoption then refused for the
     * missing step — and the first stayed behind, unreferenced, on every retry.
     */
    @Test
    @DisplayName("an added step is not created when an authoring policy refuses a sibling added step")
    void addedStepIsNotCreatedWhenAPolicyRefusesItsSibling() throws Exception {
        String secondOut = "d8d8d8d8d8d8d8d8d8d8d8d8";
        var config = workflow(step("llm", uri("llm", SRC_LLM, 1)), step("output", uri("output", SRC_OUT, 1)),
                step("output", uri("output", secondOut, 1)));
        Map<String, ExtensionSourceData> extensions = new LinkedHashMap<>(llmAndOutputExtensions());
        extensions.put("eddi://ai.labs.output#1/config",
                new ExtensionSourceData(secondOut, "Second output", "output", "eddi://ai.labs.output", OUTPUT_JSON));
        var source = source(workflowData(SRC_WF, 0, config, extensions));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.UPDATE, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.SKIP, LLM, 3, -1),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1),
                row(secondOut, "output", DiffAction.CREATE, null, null, -1));
        // The first added resource passes, the second is refused — whichever check
        // asks second, the preflight or the create.
        var policy = mock(LlmProviderAuthorPolicy.class);
        var calls = new AtomicInteger();
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {
                throw new ForbiddenException("restricted provider");
            }
            return null;
        }).when(policy).requireMayAuthor(any(), any(), anyString());
        executor.useLlmProviderAuthorPolicy(policy);

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        verify(outputDocuments, never()).create(any());
        verify(descriptorStore, never()).createDescriptor(anyString(), anyInt(), any(), any());
        verify(workflowStore, never()).updateWorkflow(any(), any(), any());
        assertTrue(result.failures().stream().anyMatch(failure -> failure.reason().contains("restricted provider")),
                result.failures().toString());
    }

    @Test
    @DisplayName("a workflow the source added arrives with its own resources, naming their ids here")
    void addedWorkflowBringsItsResources() throws Exception {
        var outputOnly = workflow(step("output", uri("output", SRC_OUT, 1)));
        Map<String, ExtensionSourceData> extensions = new LinkedHashMap<>();
        extensions.put("eddi://ai.labs.output#0/config",
                new ExtensionSourceData(SRC_OUT, "FAQ output", "output", "eddi://ai.labs.output", OUTPUT_JSON));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()),
                workflowData(SRC_WF2, 1, outputOnly, extensions));
        givenPreview(agentRow(DiffAction.UPDATE, null),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(SRC_WF2, "workflow", DiffAction.CREATE, null, null, 1),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        // It used to store the source's workflow as it was: every step named an id
        // only the source has, nothing was created, and the agent version it wrote
        // could not be deployed — while the sync answered 201.
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        var created = ArgumentCaptor.forClass(WorkflowConfiguration.class);
        verify(workflowDocuments).create(created.capture());
        assertEquals(List.of(uri("output", CREATED_OUT, 1).toString()),
                WorkflowExtensions.scan(created.getValue()).stream().map(ref -> ref.extensionUri().toString()).toList());
        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertEquals(List.of(uri("workflow", WF, 2), uri("workflow", CREATED_WF, 1)), agent.getValue().getWorkflows());
    }

    @Test
    @DisplayName("a workflow the source no longer has comes off the agent")
    void removedWorkflowComesOff() {
        targetAgent.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2), uri("workflow", WF2, 1))));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()));
        givenPreview(agentRow(DiffAction.UPDATE, null),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(WF2, "workflow", DiffAction.REMOVE, WF2, 1, 1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        assertTrue(result.agentUpdated());
        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertEquals(List.of(uri("workflow", WF, 2)), agent.getValue().getWorkflows());
    }

    @Test
    @DisplayName("a sync is a breaking version unless the operator declares it compatible")
    void agentVersionIsBreakingByDefaultAndCompatibleWhenDeclared() {
        targetAgent.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2), uri("workflow", WF2, 1))));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()));
        givenPreview(agentRow(DiffAction.UPDATE, null),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(WF2, "workflow", DiffAction.REMOVE, WF2, 1, 1));

        // The four-argument form every existing caller uses must not change meaning.
        inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));
        verify(agentStore).updateAgent(eq(AGENT), eq(5), any(), eq(false));
        verify(agentStore, never()).updateAgent(eq(AGENT), eq(5), any(), eq(true));
    }

    @Test
    @DisplayName("a sync declared compatible writes the agent version as compatible")
    void declaredCompatibleReachesTheAgentWrite() {
        targetAgent.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2), uri("workflow", WF2, 1))));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()));
        givenPreview(agentRow(DiffAction.UPDATE, null),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(WF2, "workflow", DiffAction.REMOVE, WF2, 1, 1));

        var written = new AgentConfiguration();
        written.setCompatibilityGeneration(7);
        when(agentStore.readAgent(AGENT, 6)).thenReturn(written);

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, true));

        assertTrue(result.agentUpdated());
        // the result says what the declaration did, so a script can verify it
        assertEquals(Boolean.TRUE, result.compatible());
        assertEquals(7, result.compatibilityGeneration());
        verify(agentStore).updateAgent(eq(AGENT), eq(5), any(), eq(true));
        verify(agentStore, never()).updateAgent(eq(AGENT), eq(5), any(), eq(false));
    }

    @Test
    @DisplayName("agent-level settings travel; the target's identity stays")
    void agentSettingsTravelIdentityStays() throws Exception {
        var targetIdentity = new AgentConfiguration.AgentIdentity("did:target", "target-key");
        targetAgent.setIdentity(targetIdentity);
        var adopted = new AgentConfiguration();
        adopted.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        adopted.setDescription("promoted from staging");
        adopted.setIdentity(new AgentConfiguration.AgentIdentity("did:source", "source-key"));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()));
        givenPreview(agentRow(DiffAction.UPDATE, mapper.writeValueAsString(adopted)),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        // Only workflows were ever written, so a changed agent setting showed as an
        // agent UPDATE in the preview and never arrived.
        assertTrue(result.agentUpdated());
        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertEquals("promoted from staging", agent.getValue().getDescription());
        assertEquals("did:target", agent.getValue().getIdentity().getAgentDid());
    }

    /**
     * The adopted settings were rewritten onto the target as the preview read it
     * (v5), the target's own credentials restored into them. When the agent has
     * moved on by the time it is written — a rotated key, say — writing them
     * against the newer version would silently restore the old one.
     */
    @Test
    @DisplayName("adopted settings are not written over an agent that changed after the preview")
    void adoptedSettingsAreRefusedWhenTheAgentMovedOn() throws Exception {
        var adopted = new AgentConfiguration();
        adopted.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        adopted.setDescription("promoted from staging");
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()));
        givenPreview(agentRow(DiffAction.UPDATE, mapper.writeValueAsString(adopted)),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0));
        // The preview compared against v5; by the write the agent is at v6, which
        // reads fine, so only the version check can stop the write.
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(resourceId(AGENT, 6));
        var rotated = new AgentConfiguration();
        rotated.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        rotated.setDescription("rotated here at v6");
        lenient().when(agentStore.readAgent(AGENT, 6)).thenReturn(rotated);
        lenient().when(agentStore.updateAgent(eq(AGENT), eq(6), any(), any())).thenReturn(Response.ok().build());

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        assertFalse(result.agentUpdated());
        verify(agentStore, never()).updateAgent(anyString(), anyInt(), any(), anyBoolean());
        assertTrue(result.failures().stream().anyMatch(f -> "agent".equals(f.resourceType()) && f.reason().contains("v5 → v6")),
                result.failures().toString());
        // A re-run cannot recover: the versions this run wrote stay, the agent keeps
        // its old references, and the next preview sees them as local changes. The
        // reason must say so rather than advise upgrading again.
        String reason = result.failures().stream().filter(f -> "agent".equals(f.resourceType())).findFirst().orElseThrow().reason();
        assertFalse(reason.contains("preview and upgrade again"), reason);
        assertTrue(reason.contains("Upgrading again does not clear this"), reason);
    }

    /**
     * The identity stays the target's, so the source's "sign" could only be
     * honoured with the target's own key. Carried onto a target that cannot sign,
     * the agent save was refused with 400 — and with it every workflow change the
     * run wrote.
     */
    @Test
    @DisplayName("the source's signing flag is turned off, with a warning, when the target cannot sign")
    void signingFlagIsTurnedOffWhereTheTargetCannotSign() throws Exception {
        when(agentStore.signingKeyProblem(AGENT)).thenReturn("signInterAgentMessages needs a signing key, and this agent declares none.");
        UpgradeResult result = syncAgentThatSigns();

        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertFalse(agent.getValue().getSecurity().isSignInterAgentMessages());
        assertEquals("promoted from staging", agent.getValue().getDescription(), "the rest of the settings still travel");
        assertEquals(1, result.warnings().size(), result.warnings().toString());
        assertTrue(result.warnings().get(0).contains("signInterAgentMessages was turned off: signInterAgentMessages needs a signing key"),
                result.warnings().get(0));
        assertFalse(result.hasFailures());
    }

    @Test
    @DisplayName("the source's signing flag travels when the target can sign")
    void signingFlagTravelsWhereTheTargetCanSign() throws Exception {
        when(agentStore.signingKeyProblem(AGENT)).thenReturn(null);
        UpgradeResult result = syncAgentThatSigns();

        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertTrue(agent.getValue().getSecurity().isSignInterAgentMessages());
        assertTrue(result.warnings().isEmpty(), result.warnings().toString());
    }

    @Test
    @DisplayName("a sync that turns a signing target's signing off writes it into the ledger's administrative actions")
    void turningSigningOffIsRecorded() throws Exception {
        var targetSecurity = new AgentConfiguration.SecurityConfig();
        targetSecurity.setSignInterAgentMessages(true);
        targetAgent.setSecurity(targetSecurity);
        when(agentStore.signingKeyProblem(AGENT)).thenReturn("Signing key v1 is Ed25519, weaker than ML-DSA-65.");
        var recorder = mock(AdminActionRecorder.class);
        executor.useSigningAudit(recorder);

        syncAgentThatSigns();

        verify(recorder).record("SIGNING_OFF", "/agentstore/agents/" + AGENT, Map.of(), "UpgradeExecutor#sync", 200,
                IRestAgentStore.resourceURI + AGENT + "?version=6", null);
    }

    private UpgradeResult syncAgentThatSigns() throws Exception {
        var adopted = new AgentConfiguration();
        adopted.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        adopted.setDescription("promoted from staging");
        var security = new AgentConfiguration.SecurityConfig();
        security.setSignInterAgentMessages(true);
        adopted.setSecurity(security);
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), Map.of()));
        givenPreview(agentRow(DiffAction.UPDATE, mapper.writeValueAsString(adopted)),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0));
        return inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));
    }

    @Test
    @DisplayName("a resource edited here since the last sync is left alone unless named explicitly")
    void conflictIsLeftAloneUnlessSelected() {
        Map<String, ExtensionSourceData> extensions = Map.of("eddi://ai.labs.llm#0/config",
                new ExtensionSourceData(SRC_LLM, "LLM", "langchain", "eddi://ai.labs.llm", LLM_JSON));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), extensions));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.CONFLICT, LLM, 3, -1));

        UpgradeResult all = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        verify(llmStore, never()).updateLlm(anyString(), anyInt(), any());
        assertEquals(1, all.failures().size(), all.failures().toString());
        assertTrue(all.failures().getFirst().reason().contains("changed on this instance"),
                all.failures().getFirst().reason());

        UpgradeResult chosen = inCdi(() -> executor.executeUpgrade(source, AGENT, Set.of(SRC_WF, SRC_LLM), null));

        verify(llmStore).updateLlm(eq(LLM), eq(3), any());
        assertTrue(chosen.failures().isEmpty(), chosen.failures().toString());
    }

    @Test
    @DisplayName("agent settings changed here are left alone, while the workflow changes still land")
    void agentSettingsConflictLeavesSettingsButWritesWorkflows() throws Exception {
        targetAgent.setDescription("production hotfix");
        var fromSource = new AgentConfiguration();
        fromSource.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        fromSource.setDescription("from staging");
        Map<String, ExtensionSourceData> extensions = Map.of("eddi://ai.labs.llm#0/config",
                new ExtensionSourceData(SRC_LLM, "LLM", "langchain", "eddi://ai.labs.llm", LLM_JSON));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), extensions));
        givenPreview(new ResourceDiff("src-agent", "agent", "Agent", DiffAction.CONFLICT, AGENT, 5, "targetAgent",
                mapper.writeValueAsString(fromSource), null, -1),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.UPDATE, LLM, 3, -1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertEquals("production hotfix", agent.getValue().getDescription(), "the local settings stay");
        assertEquals(List.of(uri("workflow", WF, 3)), agent.getValue().getWorkflows(), "the workflow update lands");
        assertTrue(result.failures().stream().anyMatch(f -> "agent".equals(f.resourceType())), result.failures().toString());
    }

    @Test
    @DisplayName("a workflow changed here keeps its steps, while its extensions are still updated")
    void workflowConflictKeepsStepsButWritesExtensions() throws Exception {
        var local = workflow(step("llm", uri("llm", LLM, 3)), step("output", uri("output", "d1d1d1d1d1d1d1d1d1d1d1d1", 1)));
        when(workflowStore.readWorkflow(WF, 2)).thenReturn(local);
        Map<String, ExtensionSourceData> extensions = Map.of("eddi://ai.labs.llm#0/config",
                new ExtensionSourceData(SRC_LLM, "LLM", "langchain", "eddi://ai.labs.llm", LLM_JSON));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), extensions));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.CONFLICT, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.UPDATE, LLM, 3, -1));

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        var written = ArgumentCaptor.forClass(WorkflowConfiguration.class);
        verify(workflowStore).updateWorkflow(eq(WF), eq(2), written.capture());
        assertEquals(List.of(uri("llm", LLM, 4).toString(), uri("output", "d1d1d1d1d1d1d1d1d1d1d1d1", 1).toString()),
                WorkflowExtensions.scan(written.getValue()).stream().map(ref -> ref.extensionUri().toString()).toList(),
                "the step added here stays, and the LLM step moves to the version this sync wrote");
        assertTrue(result.failures().stream().anyMatch(f -> "workflow".equals(f.resourceType())), result.failures().toString());
    }

    @Test
    @DisplayName("every version a sync writes is recorded as the baseline for the next")
    void writtenVersionBecomesTheBaseline() throws Exception {
        Map<String, ExtensionSourceData> extensions = Map.of("eddi://ai.labs.llm#0/config",
                new ExtensionSourceData(SRC_LLM, "LLM", "langchain", "eddi://ai.labs.llm", LLM_JSON));
        var source = source(workflowData(SRC_WF, 0, workflow(step("llm", uri("llm", SRC_LLM, 1))), extensions));
        givenPreview(agentRow(DiffAction.SKIP, null),
                row(SRC_WF, "workflow", DiffAction.SKIP, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.UPDATE, LLM, 3, -1));

        inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        var descriptor = ArgumentCaptor.forClass(DocumentDescriptor.class);
        verify(descriptorStore).updateDescriptor(eq(LLM), eq(3), descriptor.capture(), any());
        assertEquals(4, descriptor.getValue().getSyncedVersion());
    }

    /**
     * Agent settings the agent update would refuse. The store checks them only at
     * the agent update, which is the last write of an upgrade, so a refusal used to
     * arrive after the snippet, the extensions and the workflow had landed, wrapped
     * into a generic "Upgrade failed" 500 with none of them rolled back.
     */
    static Stream<Arguments> refusedSettings() {
        return Stream.of(
                Arguments.of("healthConfig.outcomes", INVALID_HEALTH),
                Arguments.of("ratingConfig.ratingWindowHours", "{\"ratingConfig\":{\"ratingWindowHours\":-1}}"),
                Arguments.of("maxContinuations", "{\"maxContinuations\":1000000}"),
                Arguments.of("userMemoryConfig.dream.summarizeTargetEntries",
                        "{\"userMemoryConfig\":{\"dream\":{\"summarizeTargetEntries\":0}}}"),
                Arguments.of("appearance.accentColor", "{\"appearance\":{\"accentColor\":\"red\"}}"),
                Arguments.of("titleGeneration.maxLength", "{\"titleGeneration\":{\"maxLength\":5}}"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedSettings")
    @DisplayName("adopted agent settings the update would refuse are a 400 naming the field, before anything is written")
    void refusedAdoptedSettingsWriteNothing(String field, String settings) throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, settings);
        var source = sourceWithSnippet();

        var thrown = assertThrows(BadRequestException.class,
                () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null)));

        assertEquals(400, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains(field), thrown.getMessage());
        verify(snippetStore, never()).createSnippet(any());
        verify(snippetStore, never()).updateSnippet(anyString(), any(), any());
        verify(outputDocuments, never()).create(any());
        verify(workflowDocuments, never()).create(any());
        verify(llmStore, never()).updateLlm(anyString(), anyInt(), any());
        verify(workflowStore, never()).updateWorkflow(any(), any(), any());
        verify(agentStore, never()).updateAgent(any(), any(), any(), any());
        verify(descriptorStore, never()).updateDescriptor(any(), any(), any(), any());
    }

    @Test
    @DisplayName("checkAdoptedSettings refuses what the upgrade would refuse, writes nothing, and passes settings it would not adopt")
    void checkAdoptedSettingsBeforeAnyWrite() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, INVALID_HEALTH);
        var source = sourceWithSnippet();
        var thrown = assertThrows(BadRequestException.class, () -> inCdi(() -> {
            check(source);
            return null;
        }));
        assertTrue(thrown.getMessage().contains("healthConfig.outcomes"), thrown.getMessage());
        verify(snippetStore, never()).createSnippet(any());
        verify(agentStore, never()).updateAgent(any(), any(), any(), any());

        givenEverySourceResourceWouldBeWritten(DiffAction.CONFLICT, INVALID_HEALTH);
        inCdi(() -> {
            check(source);
            return null;
        });
    }

    @Test
    @DisplayName("a settings conflict that was not selected is not adopted, so its settings are not checked")
    void unadoptedSettingsAreNotChecked() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.CONFLICT, INVALID_HEALTH);
        var source = sourceWithSnippet();

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        // The target keeps its own settings and gets the new workflow, as before.
        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertNull(agent.getValue().getHealthConfig());
        verify(snippetStore).createSnippet(any());
        verify(outputDocuments).create(any());
        verify(workflowStore).updateWorkflow(eq(WF), eq(2), any());
        assertTrue(result.failures().stream().anyMatch(f -> "agent".equals(f.resourceType())), result.failures().toString());
    }

    @Test
    @DisplayName("valid adopted settings pass the early check and are written with everything else")
    void validAdoptedSettingsAreWritten() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE,
                "{\"healthConfig\":{\"outcomes\":{\"order_done\":\"RESOLVED\"}}}");
        var source = sourceWithSnippet();

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null));

        assertTrue(result.agentUpdated(), result.failures().toString());
        var agent = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).updateAgent(eq(AGENT), eq(5), agent.capture(), eq(false));
        assertEquals("RESOLVED", agent.getValue().getHealthConfig().getOutcomes().get("order_done"));
        verify(snippetStore).createSnippet(any());
        assertTrue(result.failures().isEmpty(), "a clean run: " + result.failures());
        verify(descriptorStore).createDescriptor(eq(CREATED_SNIPPET), eq(1), any(), any());
        verify(workflowStore).updateWorkflow(eq(WF), eq(2), any());
    }

    @Test
    @DisplayName("an upgrade checked first proceeds when the target is as the check saw it")
    void checkedUpgradeOfAnUnchangedTargetProceeds() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, check(source)));

        assertTrue(result.agentUpdated(), result.failures().toString());
        verify(snippetStore).createSnippet(any());
        verify(workflowStore).updateWorkflow(eq(WF), eq(2), any());
        verify(agentStore).updateAgent(eq(AGENT), eq(5), any(), eq(false));
    }

    @Test
    @DisplayName("an upgrade refuses with 409 and writes nothing when the target agent moved on after the check")
    void checkedUpgradeOfAChangedTargetIsAConflict() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();
        var checked = inCdi(() -> check(source));
        assertEquals(new UpgradeExecutor.AdoptionCheck(5, true), checked);
        // Another save of the target between the check and the upgrade.
        givenPreviewAgentAt(6, DiffAction.UPDATE, VALID_HEALTH);

        var thrown = assertThrows(WebApplicationException.class,
                () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, checked)));

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("version 5, now 6"), thrown.getMessage());
        verifyNothingWritten();
    }

    @Test
    @DisplayName("an upgrade refuses with 409 when it would no longer decide as the check did about the agent's settings")
    void checkedUpgradeWhoseAdoptionChangedIsAConflict() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();
        var checked = inCdi(() -> check(source));
        // Same version, but the agent row now reads as a local change that is not
        // adopted unless named.
        givenPreviewAgentAt(5, DiffAction.CONFLICT, VALID_HEALTH);

        var thrown = assertThrows(WebApplicationException.class,
                () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, checked)));

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("no longer adopt"), thrown.getMessage());
        verifyNothingWritten();
    }

    @Test
    @DisplayName("an upgrade refuses with 409 and writes nothing when the store moved on after the upgrade's own preview")
    void checkedUpgradeOfATargetSavedAfterItsPreviewIsAConflict() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();
        var checked = inCdi(() -> check(source));
        assertEquals(new UpgradeExecutor.AdoptionCheck(5, true), checked);
        // Both previews compared against v5, so the preview comparison passes; a save
        // landed after the upgrade's preview was built, and only the store knows.
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(resourceId(AGENT, 6));

        var thrown = assertThrows(WebApplicationException.class,
                () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, checked)));

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("version 5, now 6"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("wrote nothing"), thrown.getMessage());
        verifyNothingWritten();
    }

    @Test
    @DisplayName("an upgrade refuses with 409 and writes nothing when the target's current version cannot be established before the first write")
    void checkedUpgradeOfATargetWhoseVersionIsUnknownIsAConflict() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();
        var checked = inCdi(() -> check(source));
        // Neither the store nor the descriptor names a version any more: the agent
        // write would fail on it after everything else had landed.
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(null);

        var thrown = assertThrows(WebApplicationException.class,
                () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, checked)));

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("could not be established"), thrown.getMessage());
        verifyNothingWritten();
    }

    @Test
    @DisplayName("an upgrade refuses with 409 when the store lookup fails before the first write, even if the descriptor still names the checked version")
    void checkedUpgradeDoesNotFallBackToTheDescriptorBeforeTheFirstWrite() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();
        var checked = inCdi(() -> check(source));
        assertEquals(new UpgradeExecutor.AdoptionCheck(5, true), checked);
        // The store cannot be read; the descriptor still names v5, the version both
        // previews saw. A save may have created v6 meanwhile: the descriptor's answer
        // must not let the check pass.
        when(agentStore.getCurrentResourceId(AGENT)).thenThrow(new RuntimeException("agent store unavailable"));
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create(IRestAgentStore.resourceURI + AGENT + "?version=5"));
        when(descriptorStore.readCurrentDescriptor(AGENT)).thenReturn(descriptor);

        var thrown = assertThrows(WebApplicationException.class,
                () -> inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, checked)));

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("could not be established"), thrown.getMessage());
        verifyNothingWritten();
    }

    @Test
    @DisplayName("an upgrade without a precondition does not compare, as before")
    void uncheckedUpgradeIsNotCompared() throws Exception {
        givenEverySourceResourceWouldBeWritten(DiffAction.UPDATE, VALID_HEALTH);
        var source = sourceWithSnippet();
        inCdi(() -> check(source));
        givenPreviewAgentAt(6, DiffAction.UPDATE, VALID_HEALTH);

        UpgradeResult result = inCdi(() -> executor.executeUpgrade(source, AGENT, null, null, false, null));

        // Not refused up front: the run reaches its writes, and the agent write itself
        // is still held to the version its own preview saw (v6, the store is at v5).
        verify(snippetStore).createSnippet(any());
        verify(workflowStore).updateWorkflow(eq(WF), eq(2), any());
        verify(agentStore, never()).updateAgent(any(), any(), any(), any());
        assertTrue(result.failures().stream().anyMatch(f -> "agent".equals(f.resourceType())), result.failures().toString());
    }

    private void verifyNothingWritten() throws Exception {
        verify(snippetStore, never()).createSnippet(any());
        verify(outputDocuments, never()).create(any());
        verify(workflowStore, never()).updateWorkflow(any(), any(), any());
        verify(llmStore, never()).updateLlm(anyString(), anyInt(), any());
        verify(agentStore, never()).updateAgent(any(), any(), any(), any());
        verify(descriptorStore, never()).updateDescriptor(any(), any(), any(), any());
    }

    /**
     * {@link #givenEverySourceResourceWouldBeWritten}, its agent row at
     * {@code version}.
     */
    private void givenPreviewAgentAt(int version, DiffAction agentAction, String settings) throws Exception {
        var adopted = mapper.readValue(settings, AgentConfiguration.class);
        adopted.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        givenPreview(new ResourceDiff("src-agent", "agent", "Agent", agentAction, AGENT, version, "targetAgent",
                mapper.writeValueAsString(adopted), null, -1),
                row(SRC_SNIPPET, "snippet", DiffAction.CREATE, null, null, -1),
                row(SRC_WF, "workflow", DiffAction.UPDATE, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.SKIP, LLM, 3, -1),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1));
    }

    /**
     * A preview in which the run would create a snippet and an output, update the
     * workflow and, when {@code agentAction} is UPDATE, adopt {@code settings}.
     */
    private void givenEverySourceResourceWouldBeWritten(DiffAction agentAction, String settings) throws Exception {
        var adopted = mapper.readValue(settings, AgentConfiguration.class);
        adopted.setWorkflows(new ArrayList<>(List.of(uri("workflow", WF, 2))));
        // The header the run reads to write the snippet's descriptor
        // (createDescriptorFor).
        lenient().when(snippetStore.createSnippet(any())).thenReturn(Response.status(201)
                .header("X-Resource-URI", "eddi://ai.labs.snippet/snippetstore/snippets/" + CREATED_SNIPPET + "?version=1").build());
        givenPreview(agentRow(agentAction, mapper.writeValueAsString(adopted)),
                row(SRC_SNIPPET, "snippet", DiffAction.CREATE, null, null, -1),
                row(SRC_WF, "workflow", DiffAction.UPDATE, WF, 2, 0),
                row(SRC_LLM, "langchain", DiffAction.SKIP, LLM, 3, -1),
                row(SRC_OUT, "output", DiffAction.CREATE, null, null, -1));
    }

    private IResourceSource sourceWithSnippet() {
        var source = source(workflowData(SRC_WF, 0, llmAndOutput(), llmAndOutputExtensions()));
        var snippet = new PromptSnippet();
        snippet.setName("tone");
        snippet.setContent("Be brief.");
        when(source.readSnippets()).thenReturn(List.of(new SnippetSourceData(SRC_SNIPPET, "tone", snippet)));
        return source;
    }

    // ==================== helpers ====================

    private WorkflowConfiguration llmAndOutput() {
        return workflow(step("llm", uri("llm", SRC_LLM, 1)), step("output", uri("output", SRC_OUT, 1)));
    }

    private Map<String, ExtensionSourceData> llmAndOutputExtensions() {
        Map<String, ExtensionSourceData> extensions = new LinkedHashMap<>();
        extensions.put("eddi://ai.labs.llm#0/config",
                new ExtensionSourceData(SRC_LLM, "LLM", "langchain", "eddi://ai.labs.llm", LLM_JSON));
        extensions.put("eddi://ai.labs.output#0/config",
                new ExtensionSourceData(SRC_OUT, "Output", "output", "eddi://ai.labs.output", OUTPUT_JSON));
        return extensions;
    }

    private void givenPreview(ResourceDiff... rows) {
        when(matcher.buildPreview(any(), eq(AGENT), eq(true)))
                .thenReturn(new ImportPreview("src-agent", "Agent", AGENT, "Agent", List.of(rows)));
    }

    private static ResourceDiff agentRow(DiffAction action, String sourceContent) {
        return new ResourceDiff("src-agent", "agent", "Agent", action, AGENT, 5, "targetAgent", sourceContent, null, -1);
    }

    private static ResourceDiff row(String sourceId, String type, DiffAction action, String targetId, Integer targetVersion,
                                    int workflowIndex) {
        return new ResourceDiff(sourceId, type, type, action, targetId, targetVersion, "type", null, null, workflowIndex);
    }

    private static WorkflowSourceData workflowData(String id, int position, WorkflowConfiguration config,
                                                   Map<String, ExtensionSourceData> extensions) {
        return new WorkflowSourceData(id, "Workflow " + position, position, config, extensions);
    }

    private static IResourceSource source(WorkflowSourceData... workflows) {
        var agent = new AgentConfiguration();
        List<URI> uris = new ArrayList<>();
        for (WorkflowSourceData workflow : workflows) {
            uris.add(uri("workflow", workflow.sourceId(), 1));
        }
        agent.setWorkflows(uris);
        var source = mock(IResourceSource.class);
        when(source.readAgent()).thenReturn(new AgentSourceData("src-agent", "Agent", agent));
        when(source.readWorkflows()).thenReturn(List.of(workflows));
        when(source.readSnippets()).thenReturn(List.of());
        return source;
    }

    private static WorkflowConfiguration.WorkflowStep step(String type, URI uri) {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs." + type));
        step.setConfig(new LinkedHashMap<>(Map.of("uri", uri.toString())));
        return step;
    }

    private static WorkflowConfiguration workflow(WorkflowConfiguration.WorkflowStep... steps) {
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(new ArrayList<>(List.of(steps)));
        return workflow;
    }

    private static URI uri(String kind, String id, int version) {
        String path = switch (kind) {
            case "workflow" -> "eddi://ai.labs.workflow/workflowstore/workflows/";
            case "llm" -> "eddi://ai.labs.llm/llmstore/llms/";
            case "output" -> "eddi://ai.labs.output/outputstore/outputsets/";
            default -> throw new IllegalArgumentException(kind);
        };
        return URI.create(path + id + "?version=" + version);
    }

    private static IResourceId resourceId(String id, int version) {
        return new IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private UpgradeExecutor.AdoptionCheck check(IResourceSource source) {
        try {
            return executor.checkAdoptedSettings(source, AGENT, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private <T> T inCdi(Supplier<T> action) {
        MockedStatic<CDI> cdiMock = Mockito.mockStatic(CDI.class);
        try (cdiMock) {
            var cdi = Mockito.mock(CDI.class);
            cdiMock.when(CDI::current).thenReturn(cdi);
            Map<Class<?>, Object> beans = Map.of(
                    IOutputStore.class, outputDocuments,
                    IWorkflowStore.class, workflowDocuments,
                    IRestLlmStore.class, llmStore);
            beans.forEach((type, bean) -> {
                var instance = (Instance) Mockito.mock(Instance.class);
                when(cdi.select((Class) type)).thenReturn(instance);
                when(instance.get()).thenReturn(bean);
            });
            return action.get();
        }
    }
}
