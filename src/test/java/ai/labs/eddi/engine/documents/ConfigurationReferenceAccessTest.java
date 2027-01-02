/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import java.util.Set;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration.WorkflowStep;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.IAgentStore;
import java.util.HashMap;
import java.net.URI;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An LLM task may only name a summary model or document index its author could
 * read, and not reach a restricted provider through one.
 */
class ConfigurationReferenceAccessTest {

    private static final String PRIVATE = "222222222222222222222222";
    private static final String SHARED = "111111111111111111111111";
    private static final String MISSING = "999999999999999999999999";

    private final ObjectMapper mapper = new ObjectMapper();
    private ResourceAccessGuard guard;
    private ILlmStore llmStore;
    private IRagStore ragStore;
    private SecurityIdentity caller;
    private ConfigurationReferenceAccess access;

    /** What a task names, and how it is written. */
    enum Field {
        SUMMARY("{\"large\":{\"summary\":{\"llm\":\"%s\"}}}", "documents.large.summary.llm"), INDEX("{\"index\":{\"rag\":\"%s\"}}",
                "documents.index.rag");

        private final String json;
        private final String path;

        Field(String json, String path) {
            this.json = json;
            this.path = path;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        guard = mock(ResourceAccessGuard.class);
        when(guard.hasAccess(SHARED, AccessLevel.VIEW)).thenReturn(true);
        // The legacy fallback admits VIEW on an id nothing is known about.
        when(guard.hasAccess(MISSING, AccessLevel.VIEW)).thenReturn(true);
        llmStore = mock(ILlmStore.class);
        ragStore = mock(IRagStore.class);
        for (String id : List.of(PRIVATE, SHARED)) {
            exists(id, "openai");
        }
        when(llmStore.getCurrentResourceId(MISSING)).thenThrow(new IResourceStore.ResourceNotFoundException("no"));
        when(ragStore.getCurrentResourceId(MISSING)).thenThrow(new IResourceStore.ResourceNotFoundException("no"));
        caller = mock(SecurityIdentity.class);
        when(caller.hasRole("eddi-editor")).thenReturn(true);
        var serialization = mock(IJsonSerialization.class);
        when(serialization.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        var policy = new LlmProviderAuthorPolicy(caller, serialization, true, List.of("bedrock"), List.of("bedrock"), false, Optional.empty());
        access = new ConfigurationReferenceAccess(guard, policy, () -> llmStore, () -> ragStore);
    }

    private void exists(String id, String provider) throws Exception {
        var resource = mock(IResourceStore.IResourceId.class);
        when(resource.getId()).thenReturn(id);
        when(resource.getVersion()).thenReturn(1);
        when(llmStore.getCurrentResourceId(id)).thenReturn(resource);
        when(ragStore.getCurrentResourceId(id)).thenReturn(resource);
        var task = new LlmConfiguration.Task();
        task.setType(provider);
        task.setParameters(Map.of("modelId", "m"));
        when(llmStore.read(id, 1)).thenReturn(new LlmConfiguration(List.of(task)));
        var rag = new RagConfiguration();
        rag.setEmbeddingProvider(provider);
        when(ragStore.read(id, 1)).thenReturn(rag);
    }

    private LlmConfiguration naming(Field field, String id) throws Exception {
        return mapper.readValue("{\"tasks\":[" + task("t1", field, id) + "]}", LlmConfiguration.class);
    }

    private static String task(String taskId, Field field, String id) {
        return "{\"id\":\"" + taskId + "\",\"actions\":[\"help\"],\"type\":\"openai\",\"documents\":" + field.json.formatted(id) + "}";
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("a configuration the caller may not view is refused, in the words a missing one is; a shared one is fine")
    void viewIsRequired(Field field) throws Exception {
        var foreign = naming(field, PRIVATE);
        var missing = naming(field, MISSING);

        var refused = assertThrows(ForbiddenException.class, () -> access.requireMayReference(foreign, null, false));
        var unknown = assertThrows(ForbiddenException.class, () -> access.requireMayReference(missing, null, false));

        assertTrue(refused.getMessage().contains(field.path), refused.getMessage());
        assertEquals(unknown.getMessage(), refused.getMessage(), "the answer must not tell whether the id exists");
        assertEquals(unknown.getResponse().getEntity(), refused.getResponse().getEntity());
        assertDoesNotThrow(() -> access.requireMayReference(naming(field, SHARED), null, false));
        // A copy or an import is a new document too.
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(foreign, null, true));
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("a reference the stored version had stays, in any version, but another one does not come with it")
    void storedReferenceCarriesOver(Field field) throws Exception {
        var stored = naming(field, PRIVATE);

        assertDoesNotThrow(() -> access.requireMayReference(naming(field, PRIVATE), stored, false));
        var other = naming(field, PRIVATE);
        var shared = naming(field, SHARED);
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(other, shared, false));
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("an editor may not reach a restricted provider by naming a configuration that runs on one, even one they may view")
    void restrictedProviderBehindAReference(Field field) throws Exception {
        exists(SHARED, "bedrock");
        var naming = naming(field, SHARED);

        var refused = assertThrows(ForbiddenException.class, () -> access.requireMayReference(naming, null, false));
        assertTrue(refused.getMessage().contains("restricted provider"), refused.getMessage());

        // An administrator's choice carries over on its task, and only there.
        assertDoesNotThrow(() -> access.requireMayReference(naming, naming, false));
        var second = mapper.readValue("{\"tasks\":[" + task("t1", field, SHARED) + "," + task("t2", field, SHARED) + "]}", LlmConfiguration.class);
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(second, naming, false));
        var sameIdTwice = mapper.readValue("{\"tasks\":[" + task("t1", field, SHARED) + "," + task("t1", field, SHARED) + "]}",
                LlmConfiguration.class);
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(sameIdTwice, naming, false));

        when(caller.hasRole("eddi-admin")).thenReturn(true);
        assertDoesNotThrow(() -> access.requireMayReference(naming, null, false));
    }

    @Test
    @DisplayName("a caller who sees everything may name anything that exists; a missing summary model is a 400, on an import a warning")
    void seesEverything() throws Exception {
        when(guard.seesEverything()).thenReturn(true);
        var missing = naming(Field.SUMMARY, MISSING);

        assertDoesNotThrow(() -> access.requireMayReference(naming(Field.SUMMARY, PRIVATE), null, false));
        assertThrows(IllegalArgumentException.class, () -> access.requireMayReference(missing, null, false));
        assertDoesNotThrow(() -> access.requireMayReference(missing, null, true));
    }

    @Test
    @DisplayName("at run time the agent's owner is asked, and an answer that could not be had is a no")
    void runTime() {
        when(guard.checkOwnerLevel("agent-1", SHARED, AccessLevel.VIEW)).thenReturn(UseCheck.ALLOWED);
        when(guard.checkOwnerLevel("agent-1", PRIVATE, AccessLevel.VIEW)).thenReturn(UseCheck.DENIED);
        when(guard.checkOwnerLevel("agent-1", MISSING, AccessLevel.VIEW)).thenReturn(UseCheck.UNKNOWN);

        assertTrue(access.agentMayUse("agent-1", SHARED));
        assertFalse(access.agentMayUse("agent-1", PRIVATE));
        assertFalse(access.agentMayUse("agent-1", MISSING));
    }

    private static String written(Field field, LlmConfiguration configuration) {
        var documents = configuration.tasks().getFirst().getDocuments();
        return field == Field.SUMMARY ? documents.getLarge().getSummary().getLlm() : documents.getIndex().getRag();
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("an import leaves out what it cannot have here, in the same words for missing and not viewable, and for an administrator too")
    void importDropsUnusableReferences(Field field) throws Exception {
        var foreign = naming(field, PRIVATE);
        var missing = naming(field, MISSING);
        var shared = naming(field, SHARED);

        List<String> notViewable = access.dropUnusable(foreign, null);
        List<String> notHere = access.dropUnusable(missing, null);

        assertNull(written(field, foreign));
        assertNull(written(field, missing));
        assertEquals(1, notHere.size());
        assertEquals(field == Field.INDEX, notHere.getFirst().contains("the deployment's default index, if one is set"), notHere.getFirst());
        assertEquals(notHere.getFirst().replace(MISSING, PRIVATE), notViewable.getFirst(), "the finding must not tell whether the id exists");
        assertEquals(List.of(), access.dropUnusable(shared, null));
        assertEquals(SHARED, written(field, shared));
        assertDoesNotThrow(() -> access.requireMayReference(foreign, null, true));

        when(guard.seesEverything()).thenReturn(true);
        assertEquals(notHere, access.dropUnusable(naming(field, MISSING), null));
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("a merge keeps the reference set here where the incoming one means nothing here, and the save then passes")
    void mergeKeepsTheStoredReference(Field field) throws Exception {
        var stored = naming(field, PRIVATE);
        var incoming = naming(field, MISSING);

        assertEquals(1, access.dropUnusable(incoming, stored).size());

        assertEquals(PRIVATE, written(field, incoming));
        assertDoesNotThrow(() -> access.requireMayReference(incoming, stored, true));
    }

    @Test
    @DisplayName("whoever saves or deploys the agent is told what will not work, with the code the clients know")
    void noticesForTheAgent() throws Exception {
        when(guard.settings()).thenReturn(new WorkspaceSettings(true, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty()));
        when(guard.isRecorded("agent-1")).thenReturn(true);
        when(guard.checkOwnerLevel("agent-1", SHARED, AccessLevel.VIEW)).thenReturn(UseCheck.ALLOWED);
        when(guard.checkOwnerLevel("agent-1", MISSING, AccessLevel.VIEW)).thenReturn(UseCheck.ALLOWED);
        when(guard.checkOwnerLevel("agent-1", PRIVATE, AccessLevel.VIEW)).thenReturn(UseCheck.DENIED);
        String own = "333333333333333333333333";
        var agentStore = mock(IAgentStore.class);
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/444444444444444444444444?version=1")));
        when(agentStore.read("agent-1", 1)).thenReturn(agent);
        when(agentStore.read("agent-2", 1)).thenReturn(agent);
        var step = new WorkflowStep();
        step.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.llm/llmstore/llms/" + own + "?version=2")));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        var workflowStore = mock(IWorkflowStore.class);
        when(workflowStore.read("444444444444444444444444", 1)).thenReturn(workflow);
        var notices = new ConfigurationReferenceNotices(access, agentStore, workflowStore, llmStore);

        when(llmStore.read(own, 2)).thenReturn(naming(Field.SUMMARY, SHARED));
        assertEquals(List.of(), notices.notices("agent-1", 1));
        for (Field field : Field.values()) {
            for (String id : List.of(PRIVATE, MISSING)) {
                when(llmStore.read(own, 2)).thenReturn(naming(field, id));
                var said = notices.notices("agent-1", 1);
                assertEquals(1, said.size());
                assertEquals(ConfigurationReferenceNotices.NOT_USABLE, said.getFirst().code());
                assertFalse(said.getFirst().blocking());
                assertTrue(said.getFirst().message().contains(field.path), said.getFirst().message());
            }
        }
        // Just created: who owns it is not recorded yet, and the deploy will say it.
        assertEquals(List.of(), notices.notices("agent-2", 1));
        when(agentStore.read("agent-1", 1)).thenThrow(new IllegalStateException("store down"));
        assertEquals(List.of(), notices.notices("agent-1", 1), "a notice never fails a save or a deploy");
    }

    @Test
    @DisplayName("with the user directory off, a team's configuration may be named; the notice judges each agent by the space it lives in")
    void teamAccessWithoutADirectory() throws Exception {
        var settings = new WorkspaceSettings(true, true, "groups", WorkspaceSettings.LEGACY_ADMIN_ONLY, Optional.empty());
        var descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.readCurrentDescriptor(SHARED)).thenReturn(descriptor("carol", "team:support"));
        when(descriptors.readCurrentDescriptor("team-agent")).thenReturn(descriptor("alice", "team:support"));
        when(descriptors.readCurrentDescriptor("own-agent")).thenReturn(descriptor("alice", "user:alice"));
        var spaces = mock(SpaceContext.class);
        when(spaces.currentPrincipal()).thenReturn("alice");
        when(spaces.current())
                .thenReturn(new CallerSpaces(Set.of("alice"), Set.of("user:alice", "team:support"), Set.of("user:alice", "team:support")));
        var alice = new ResourceAccessGuard(caller, new OwnershipValidator(true), spaces, settings, descriptors);
        var real = new ConfigurationReferenceAccess(alice, null, () -> llmStore, () -> ragStore);

        for (Field field : Field.values()) {
            var naming = naming(field, SHARED);
            assertDoesNotThrow(() -> real.requireMayReference(naming, null, false));
            assertEquals(List.of(), real.dropUnusable(naming, null));
            assertEquals(SHARED, written(field, naming));

            assertEquals(List.of(), real.unusableBy("team-agent", naming));
            assertEquals(1, real.unusableBy("own-agent", naming).size());
            assertTrue(real.agentMayUse("team-agent", SHARED));
            assertFalse(real.agentMayUse("own-agent", SHARED));
        }
    }

    private static DocumentDescriptor descriptor(String owner, String space) {
        var descriptor = new DocumentDescriptor();
        descriptor.setOwnerId(owner);
        descriptor.setSpaceId(space);
        descriptor.setVisibility(ResourceVisibility.space.wireName());
        return descriptor;
    }
}
