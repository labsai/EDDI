/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.apicalls.rest.RestApiCallsStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.rest.RestAgentGroupStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.llm.rest.RestLlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.mcpcalls.rest.RestMcpCallsStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.parser.rest.RestParserStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.RestRagStore;
import ai.labs.eddi.configs.rest.StoredCredentials;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.client.configuration.ResourceClientLibrary;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.VaultGrantService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.net.URI;
import java.security.Principal;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M2 of the 2027-01 review: alice's LLM configuration stores a literal key and
 * is published (or shared with bob at VIEW). Bob may read it, redacted; he must
 * not get the key into a copy, a workflow, an agent or a deployment of his own.
 * <p>
 * The access guard and the REST stores are real, so that a door which stops
 * asking fails here; only the document stores are mocks.
 */
class StoredCredentialGuardTest {

    private static final String KEY = "sk-literal-A-0123456789abcdef";
    private static final String LLM = "aaaaaaaaaaaaaaaaaaaaaaa1";
    private static final String VAULT_LLM = "aaaaaaaaaaaaaaaaaaaaaaa2";
    private static final String WORKFLOW = "aaaaaaaaaaaaaaaaaaaaaaa3";
    private static final String AGENT = "aaaaaaaaaaaaaaaaaaaaaaa4";
    private static final String API_CALLS = "aaaaaaaaaaaaaaaaaaaaaaa5";
    private static final String MCP_CALLS = "aaaaaaaaaaaaaaaaaaaaaaa6";
    private static final String RAG = "aaaaaaaaaaaaaaaaaaaaaaa7";
    private static final String PARSER = "aaaaaaaaaaaaaaaaaaaaaaa8";
    private static final String BOBS_WORKFLOW = "bbbbbbbbbbbbbbbbbbbbbbb1";
    private static final String BOBS_AGENT = "bbbbbbbbbbbbbbbbbbbbbbb2";
    private static final String CREATED = "ccccccccccccccccccccccc1";

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private final IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
    private final IAgentStore agents = mock(IAgentStore.class);
    private final IWorkflowStore workflows = mock(IWorkflowStore.class);
    private final ILlmStore llms = mock(ILlmStore.class);
    private final IApiCallsStore apiCalls = mock(IApiCallsStore.class);
    private final IMcpCallsStore mcpCalls = mock(IMcpCallsStore.class);
    private final IRagStore rags = mock(IRagStore.class);
    private final IParserStore parsers = mock(IParserStore.class);

    @BeforeEach
    void setUp() throws Exception {
        stored(llms, LLM, llm(KEY));
        stored(llms, VAULT_LLM, llm("${vault:partner}"));
        stored(workflows, WORKFLOW, workflow(llmUri(LLM)));
        stored(agents, AGENT, agent(WORKFLOW));
        stored(workflows, BOBS_WORKFLOW, workflow());
        stored(agents, BOBS_AGENT, agent(BOBS_WORKFLOW));
        for (String id : List.of(LLM, VAULT_LLM, WORKFLOW, AGENT, API_CALLS, MCP_CALLS, RAG, PARSER)) {
            owned(id, "alice", ResourceVisibility.published);
        }
        owned(BOBS_WORKFLOW, "bob", ResourceVisibility.space);
        owned(BOBS_AGENT, "bob", ResourceVisibility.space);
        var created = resourceId(CREATED, 1);
        for (IResourceStore<?> store : List.of(agents, workflows, llms)) {
            when(store.create(any())).thenReturn(created);
            when(store.update(anyString(), anyInt(), any())).thenReturn(2);
        }
    }

    // --- fixtures ---

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn(id);
        when(resourceId.getVersion()).thenReturn(version);
        return resourceId;
    }

    private static <T> void stored(IResourceStore<T> store, String id, T document) throws Exception {
        var current = resourceId(id, 1);
        when(store.getCurrentResourceId(id)).thenReturn(current);
        when(store.read(id, 1)).thenReturn(document);
    }

    private DocumentDescriptor owned(String id, String owner, ResourceVisibility visibility) throws Exception {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.x/xstore/x/" + id + "?version=1"));
        descriptor.setName("name of " + id);
        descriptor.setOwnerId(owner);
        descriptor.setSpaceId(Subjects.personalSpace(owner));
        descriptor.setVisibility(visibility.wireName());
        DescriptorAccess.rebuildIndex(descriptor);
        when(descriptors.readCurrentDescriptor(id)).thenReturn(descriptor);
        when(descriptors.readDescriptor(id, 1)).thenReturn(descriptor);
        return descriptor;
    }

    private void share(String id, String user, AccessLevel level) throws Exception {
        owned(id, "alice", ResourceVisibility.privateAccess)
                .setGrants(List.of(new ResourceGrant(Subjects.user(user), level.name(), "alice", new Date(0))));
    }

    private static <T> T parse(String json, Class<T> type) throws Exception {
        return MAPPER.readValue(json, type);
    }

    private static LlmConfiguration llm(String apiKey) throws Exception {
        return parse("""
                {"tasks":[{"id":"t","type":"openai","parameters":{"apiKey":"%s","systemMessage":"confidential prompt"}}]}""".formatted(apiKey),
                LlmConfiguration.class);
    }

    private static LlmConfiguration llmNaming(String summaryLlm, String indexRag) throws Exception {
        return parse("""
                {"tasks":[{"type":"openai","parameters":{"apiKey":"${vault:mine}"},
                "documents":{"large":{"summary":{"llm":%s}},"index":{"rag":%s}}}]}""".formatted(quoted(summaryLlm), quoted(indexRag)),
                LlmConfiguration.class);
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static String llmUri(String id) {
        return "eddi://ai.labs.llm/llmstore/llms/" + id + "?version=1";
    }

    private static WorkflowConfiguration workflow(String... uris) throws Exception {
        var steps = new StringBuilder();
        for (String uri : uris) {
            steps.append(steps.isEmpty() ? "" : ",").append("{\"type\":\"eddi://ai.labs.step\",\"config\":{\"uri\":\"").append(uri).append("\"}}");
        }
        return parse("{\"workflowSteps\":[" + steps + "]}", WorkflowConfiguration.class);
    }

    private static AgentConfiguration agent(String workflowId) throws Exception {
        return parse("{\"workflows\":[\"eddi://ai.labs.workflow/workflowstore/workflows/" + workflowId + "?version=1\"]}", AgentConfiguration.class);
    }

    private ResourceAccessGuard accessAs(String principal, boolean admin, boolean enforcing) {
        SecurityIdentity identity = mock(SecurityIdentity.class);
        Principal name = mock(Principal.class);
        when(name.getName()).thenReturn(principal);
        when(identity.getPrincipal()).thenReturn(name);
        when(identity.hasRole("eddi-admin")).thenReturn(admin);
        when(identity.hasRole("eddi-editor")).thenReturn(true);
        var settings = new WorkspaceSettings(enforcing, true, "groups", WorkspaceSettings.LEGACY_SHARED, Optional.empty());
        return new ResourceAccessGuard(identity, new OwnershipValidator(true), new SpaceContext(identity, settings), settings, descriptors);
    }

    private ResourceAccessGuard as(String principal) {
        return accessAs(principal, false, true);
    }

    private StoredCredentialGuard guard(ResourceAccessGuard access) {
        return new StoredCredentialGuard(access, descriptors, agents, workflows, llms, apiCalls, mcpCalls, rags, parsers);
    }

    /** What the container injects; the stores sit in other packages. */
    private static <T> T injected(T store, StoredCredentialGuard guard) throws Exception {
        Field field = store.getClass().getDeclaredField("storedCredentialGuard");
        field.setAccessible(true);
        field.set(store, guard);
        return store;
    }

    private RestLlmStore llmStore(ResourceAccessGuard access) throws Exception {
        return injected(new RestLlmStore(llms, descriptors, mock(IJsonSchemaCreator.class), access), guard(access));
    }

    private RestWorkflowStore workflowStore(ResourceAccessGuard access) throws Exception {
        var library = mock(ResourceClientLibrary.class);
        when(library.duplicateResource(any())).thenAnswer(call -> llmStore(access).duplicateLlm(LLM, 1));
        return injected(new RestWorkflowStore(workflows, library, descriptors, mock(IJsonSchemaCreator.class), access), guard(access));
    }

    private RestAgentStore agentStore(ResourceAccessGuard access) throws Exception {
        return injected(new RestAgentStore(agents, workflowStore(access), descriptors, mock(IJsonSchemaCreator.class), mock(IScheduleStore.class),
                mock(CapabilityRegistryService.class), mock(IDeploymentStore.class), access, mock(AgentSigningService.class),
                mock(IAgentFactory.class), "default", mock(AgentCascadeService.class), mock(VaultGrantService.class)), guard(access));
    }

    private String storedCopy(IResourceStore<?> store) throws Exception {
        ArgumentCaptor<Object> created = ArgumentCaptor.captor();
        @SuppressWarnings("unchecked")
        var any = (IResourceStore<Object>) store;
        verify(any).create(created.capture());
        return MAPPER.writeValueAsString(created.getValue());
    }

    private static void assertSaysWhatToDo(ForbiddenException refused) {
        assertTrue(refused.getMessage().contains(LLM), refused.getMessage());
        assertTrue(refused.getMessage().contains("secrets vault"), refused.getMessage());
        assertTrue(refused.getMessage().contains("duplicate the configuration"), refused.getMessage());
        assertFalse(refused.getMessage().contains(KEY), refused.getMessage());
    }

    // --- the doors ---

    @Nested
    @DisplayName("duplicate")
    class Duplicating {

        private void assertReadableButCopiedWithoutTheKey() throws Exception {
            String read = MAPPER.writeValueAsString(llmStore(as("bob")).readLlm(LLM, 1));
            assertTrue(read.contains("confidential prompt"), read);
            assertFalse(read.contains(KEY), read);

            Response copied = llmStore(as("bob")).duplicateLlm(LLM, 1);

            assertEquals(201, copied.getStatus());
            assertEquals(StoredCredentials.CREDENTIALS_DROPPED, copied.getHeaderString(StoredCredentials.WARNINGS_HEADER));
            String copy = storedCopy(llms);
            assertFalse(copy.contains(KEY), copy);
            assertTrue(copy.contains("confidential prompt"), copy);
        }

        @Test
        @DisplayName("of a published configuration by another space's editor comes without the key")
        void published() throws Exception {
            assertReadableButCopiedWithoutTheKey();
        }

        @Test
        @DisplayName("with an explicit VIEW share comes without the key")
        void viewShare() throws Exception {
            share(LLM, "bob", AccessLevel.VIEW);
            assertReadableButCopiedWithoutTheKey();
        }

        @Test
        @DisplayName("with EDIT, by the owner, by an administrator and without workspaces keeps it")
        void whoKeepsIt() throws Exception {
            share(LLM, "carol", AccessLevel.EDIT);
            for (ResourceAccessGuard access : List.of(as("carol"), as("alice"), accessAs("root", true, true), accessAs("bob", false, false))) {
                clearInvocations(llms);
                Response copied = llmStore(access).duplicateLlm(LLM, 1);

                assertNull(copied.getHeaderString(StoredCredentials.WARNINGS_HEADER));
                assertTrue(storedCopy(llms).contains(KEY));
            }
        }

        @Test
        @DisplayName("deep, of the published agent, passes the notice up and copies no key")
        void deepCopy() throws Exception {
            Response copied = agentStore(as("bob")).duplicateAgent(AGENT, 1, true);

            assertEquals(201, copied.getStatus());
            assertEquals(StoredCredentials.CREDENTIALS_DROPPED, copied.getHeaderString(StoredCredentials.WARNINGS_HEADER));
            assertTrue(copied.getEntity().toString().contains("without it"), String.valueOf(copied.getEntity()));
            assertFalse(storedCopy(llms).contains(KEY));
            assertFalse(storedCopy(workflows).contains(LLM), "the copied workflow names the copied configuration");
        }

        @Test
        @DisplayName("of an httpcalls, MCP or RAG configuration and of a group stores no literal below EDIT, and the key with it")
        void everyOtherStore() throws Exception {
            String group = "aaaaaaaaaaaaaaaaaaaaaaa9";
            owned(group, "alice", ResourceVisibility.published);
            var groups = mock(IAgentGroupStore.class);
            var created = resourceId(CREATED, 1);
            for (IResourceStore<?> store : List.of(apiCalls, mcpCalls, rags, groups)) {
                when(store.create(any())).thenReturn(created);
            }
            for (boolean owner : new boolean[]{false, true}) {
                clearInvocations(apiCalls, mcpCalls, rags, groups);
                // fresh documents: a duplicate may edit the instance it was handed
                stored(apiCalls, API_CALLS, parse("""
                        {"httpCalls":[{"request":{"path":"/x","headers":{"Authorization":"Bearer %s"}}}]}""".formatted(KEY),
                        ApiCallsConfiguration.class));
                stored(mcpCalls, MCP_CALLS, parse("{\"apiKey\":\"" + KEY + "\"}", McpCallsConfiguration.class));
                stored(rags, RAG, parse("{\"name\":\"kb\",\"embeddingParameters\":{\"apiKey\":\"" + KEY + "\"}}", RagConfiguration.class));
                stored(groups, group, parse("{\"lessonConfig\":{\"consolidation\":{\"parameters\":{\"apiKey\":\"" + KEY + "\"}}}}",
                        AgentGroupConfiguration.class));
                var access = as(owner ? "alice" : "bob");
                var schemas = mock(IJsonSchemaCreator.class);

                List<Response> copied = List.of(
                        new RestApiCallsStore(apiCalls, descriptors, schemas, access).duplicateApiCalls(API_CALLS, 1),
                        new RestMcpCallsStore(mcpCalls, descriptors, schemas, mock(McpToolProviderManager.class), access).duplicateMcpCalls(MCP_CALLS,
                                1),
                        new RestRagStore(rags, descriptors, schemas, access, mock(RagSourceIngestionService.class), mock(EmbeddingStoreFactory.class))
                                .duplicateRag(RAG, 1),
                        new RestAgentGroupStore(groups, descriptors, schemas, mock(IGroupWorkspaceStore.class), mock(IScheduleStore.class), access)
                                .duplicateGroup(group, 1));

                for (Response response : copied) {
                    assertEquals(201, response.getStatus());
                    assertEquals(owner ? null : StoredCredentials.CREDENTIALS_DROPPED, response.getHeaderString(StoredCredentials.WARNINGS_HEADER));
                }
                for (IResourceStore<?> store : List.of(apiCalls, mcpCalls, rags, groups)) {
                    String copy = storedCopy(store);
                    assertEquals(owner, copy.contains(KEY), copy);
                }
            }
        }

        @Test
        @DisplayName("of a parser, and of a workflow or agent holding the key itself, comes without it below EDIT")
        void parserAndInlineCredentials() throws Exception {
            var created = resourceId(CREATED, 1);
            when(parsers.create(any())).thenReturn(created);
            stored(parsers, PARSER, parse("""
                    {"config":{"semanticFallback":{"embeddingParameters":{"apiKey":"%s"}}}}""".formatted(KEY), ParserConfiguration.class));
            stored(workflows, WORKFLOW, parse("""
                    {"workflowSteps":[{"type":"eddi://ai.labs.parser","config":
                    {"semanticFallback":{"embeddingParameters":{"apiKey":"%s"}}}}]}""".formatted(KEY), WorkflowConfiguration.class));
            stored(agents, AGENT, parse("""
                    {"userMemoryConfig":{"dream":{"parameters":{"apiKey":"%s"}}}}""".formatted(KEY), AgentConfiguration.class));
            var bob = as("bob");

            List<Response> copied = List.of(new RestParserStore(parsers, descriptors, bob).duplicateParser(PARSER, 1),
                    workflowStore(bob).duplicateWorkflow(WORKFLOW, 1, false), agentStore(bob).duplicateAgent(AGENT, 1, false));

            for (Response response : copied) {
                assertEquals(201, response.getStatus());
                assertEquals(StoredCredentials.CREDENTIALS_DROPPED, response.getHeaderString(StoredCredentials.WARNINGS_HEADER));
            }
            for (IResourceStore<?> store : List.of(parsers, workflows, agents)) {
                String copy = storedCopy(store);
                assertTrue(copy.contains("apiKey"), copy);
                assertFalse(copy.contains(KEY), copy);
            }
        }

        @Test
        @DisplayName("shallow would name the original's configuration, so it is refused")
        void shallowCopy() {
            assertSaysWhatToDo(assertThrows(ForbiddenException.class, () -> workflowStore(as("bob")).duplicateWorkflow(WORKFLOW, 1, false)));
            var refused = assertThrows(ForbiddenException.class, () -> agentStore(as("bob")).duplicateAgent(AGENT, 1, false));
            assertSaysWhatToDo(refused);
            assertTrue(refused.getMessage().contains("deepCopy=true"), refused.getMessage());
        }
    }

    @Nested
    @DisplayName("reference")
    class Referencing {

        @Test
        @DisplayName("a new workflow step naming the configuration is refused, with what to do, and nothing is stored")
        void newReference() throws Exception {
            assertSaysWhatToDo(assertThrows(ForbiddenException.class,
                    () -> workflowStore(as("bob")).createWorkflow(workflow(llmUri(LLM)))));
            assertSaysWhatToDo(assertThrows(ForbiddenException.class,
                    () -> workflowStore(as("bob")).updateWorkflow(BOBS_WORKFLOW, 1, workflow(llmUri(LLM)))));
            share(LLM, "bob", AccessLevel.VIEW);
            assertSaysWhatToDo(assertThrows(ForbiddenException.class,
                    () -> workflowStore(as("bob")).createWorkflow(workflow(llmUri(LLM)))));

            verify(workflows, never()).create(any());
            verify(workflows, never()).update(anyString(), any(), any());
        }

        @Test
        @DisplayName("a key kept in the vault may be named: the secret's grant decides who uses it")
        void vaultReference() throws Exception {
            assertEquals(201, workflowStore(as("bob")).createWorkflow(workflow(llmUri(VAULT_LLM))).getStatus());
        }

        @Test
        @DisplayName("a second version of an already listed configuration is looked at too")
        void everyVersionIsLookedAt() throws Exception {
            when(llms.read(LLM, 2)).thenReturn(llm("${vault:partner}"));
            var clean = llmUri(LLM).replace("version=1", "version=2");

            assertThrows(ForbiddenException.class, () -> workflowStore(as("bob")).createWorkflow(workflow(clean, llmUri(LLM))));
            assertEquals(201, workflowStore(as("bob")).createWorkflow(workflow(clean)).getStatus());
        }

        @Test
        @DisplayName("with EDIT, as owner, as administrator or without workspaces nothing changes")
        void whoMay() throws Exception {
            share(LLM, "carol", AccessLevel.EDIT);
            for (ResourceAccessGuard access : List.of(as("carol"), as("alice"), accessAs("root", true, true), accessAs("bob", false, false))) {
                assertEquals(201, workflowStore(access).createWorkflow(workflow(llmUri(LLM))).getStatus());
            }
        }

        @Test
        @DisplayName("a reference the stored version already had is carried over")
        void carriedOver() throws Exception {
            when(workflows.read(BOBS_WORKFLOW, 1)).thenReturn(workflow(llmUri(LLM)));

            assertEquals(200, workflowStore(as("bob")).updateWorkflow(BOBS_WORKFLOW, 1, workflow(llmUri(LLM), llmUri(VAULT_LLM))).getStatus());
        }

        @Test
        @DisplayName("an agent naming somebody else's workflow is judged by what the workflow reaches")
        void agentToForeignWorkflow() throws Exception {
            var bob = agentStore(as("bob"));
            assertSaysWhatToDo(assertThrows(ForbiddenException.class, () -> bob.createAgent(agent(WORKFLOW))));
            assertSaysWhatToDo(assertThrows(ForbiddenException.class, () -> bob.updateAgent(BOBS_AGENT, 1, agent(WORKFLOW), false)));

            when(workflows.read(WORKFLOW, 1)).thenReturn(workflow(llmUri(VAULT_LLM)));
            assertEquals(201, bob.createAgent(agent(WORKFLOW)).getStatus());
        }

        @Test
        @DisplayName("an agent keeps a workflow it already names after the share on it was withdrawn, and gains none")
        void agentKeepsItsWorkflow() throws Exception {
            when(agents.read(BOBS_AGENT, 1)).thenReturn(agent(WORKFLOW));
            owned(WORKFLOW, "alice", ResourceVisibility.privateAccess);
            var bob = agentStore(as("bob"));

            assertEquals(200, bob.updateAgent(BOBS_AGENT, 1, agent(WORKFLOW), false).getStatus());
            assertThrows(ForbiddenException.class, () -> bob.createAgent(agent(WORKFLOW)));
        }

        @Test
        @DisplayName("every step type that stores a credential is covered")
        void everyStepType() throws Exception {
            stored(apiCalls, API_CALLS, parse("""
                    {"httpCalls":[{"request":{"path":"/x","headers":{"Authorization":"Bearer %s"}}}]}""".formatted(KEY),
                    ApiCallsConfiguration.class));
            stored(mcpCalls, MCP_CALLS, parse("{\"apiKey\":\"" + KEY + "\"}", McpCallsConfiguration.class));
            stored(rags, RAG, parse("{\"storeParameters\":{\"password\":\"" + KEY + "\"}}", RagConfiguration.class));
            stored(parsers, PARSER, parse("""
                    {"config":{"semanticFallback":{"embeddingParameters":{"apiKey":"%s"}}}}""".formatted(KEY), ParserConfiguration.class));
            for (String uri : List.of("eddi://ai.labs.httpcalls/httpcallsstore/httpcalls/" + API_CALLS,
                    "eddi://ai.labs.apicalls/apicallstore/apicalls/"
                            + API_CALLS,
                    "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/" + MCP_CALLS, "eddi://ai.labs.rag/ragstore/rags/" + RAG,
                    "eddi://ai.labs.parser/parserstore/parsers/" + PARSER)) {
                var document = workflow(uri + "?version=1");
                assertThrows(ForbiddenException.class, () -> guard(as("bob")).requireMayReference(document, null), uri);
                assertDoesNotThrow(() -> guard(as("alice")).requireMayReference(document, null), uri);
            }
        }

        @Test
        @DisplayName("an LLM task's summary model and document index, and a group's approved action")
        void namedOutsideAWorkflow() throws Exception {
            stored(rags, RAG, parse("{\"embeddingParameters\":{\"apiKey\":\"" + KEY + "\"}}", RagConfiguration.class));
            stored(apiCalls, API_CALLS, parse("""
                    {"httpCalls":[{"request":{"path":"/x","headers":{"X-Api-Key":"%s"}}}]}""".formatted(KEY), ApiCallsConfiguration.class));
            var bob = guard(as("bob"));

            assertSaysWhatToDo(assertThrows(ForbiddenException.class, () -> llmStore(as("bob")).createLlm(llmNaming(LLM, null))));
            assertThrows(ForbiddenException.class, () -> bob.requireMayReference(llmNaming(null, RAG), null));
            assertDoesNotThrow(() -> bob.requireMayReference(llmNaming(LLM, RAG), llmNaming(LLM, RAG)));

            var group = parse("""
                    {"phases":[{"name":"p","type":"EXECUTE","onApproved":{"action":{"call":"c",
                    "uri":"eddi://ai.labs.apicalls/apicallstore/apicalls/%s?version=1"}}}]}""".formatted(API_CALLS), AgentGroupConfiguration.class);
            assertThrows(ForbiddenException.class, () -> bob.requireMayReference(group, null));
            assertDoesNotThrow(() -> bob.requireMayReference(group, group));
        }

        @Test
        @DisplayName("a group keeps only the very version it names: no deploy asks again")
        void groupCannotMoveToAnOlderVersion() throws Exception {
            // alice moved the key into the vault in version 2; version 1 still holds it
            stored(apiCalls, API_CALLS, apiCalls(KEY));
            when(apiCalls.read(API_CALLS, 2)).thenReturn(apiCalls("${vault:partner}"));
            var groups = mock(IAgentGroupStore.class);
            var created = resourceId(CREATED, 1);
            when(groups.create(any())).thenReturn(created);
            when(groups.update(anyString(), anyInt(), any())).thenReturn(2);
            when(groups.getCurrentResourceId(CREATED)).thenReturn(created);
            owned(CREATED, "bob", ResourceVisibility.space);
            var bob = as("bob");
            var store = injected(new RestAgentGroupStore(groups, descriptors, mock(IJsonSchemaCreator.class), mock(IGroupWorkspaceStore.class),
                    mock(IScheduleStore.class), bob), guard(bob));

            assertThrows(ForbiddenException.class, () -> store.createGroup(groupCalling(1)));
            assertEquals(201, store.createGroup(groupCalling(2)).getStatus());

            when(groups.read(CREATED, 1)).thenReturn(groupCalling(2));
            assertThrows(ForbiddenException.class, () -> store.updateGroup(CREATED, 1, groupCalling(1)));
            verify(groups, never()).update(anyString(), any(), any());
            assertEquals(200, store.updateGroup(CREATED, 1, groupCalling(2)).getStatus());

            when(groups.read(CREATED, 1)).thenReturn(groupCalling(1));
            assertEquals(200, store.updateGroup(CREATED, 1, groupCalling(1)).getStatus(), "stored before the rule: may be saved again");
            assertThrows(ForbiddenException.class, () -> store.duplicateGroup(CREATED, 1), "a copy is a new reference");
        }

        private ApiCallsConfiguration apiCalls(String token) throws Exception {
            return parse("""
                    {"httpCalls":[{"request":{"path":"/x","headers":{"Authorization":"Bearer %s"}}}]}""".formatted(token),
                    ApiCallsConfiguration.class);
        }

        private AgentGroupConfiguration groupCalling(int version) throws Exception {
            return parse("""
                    {"phases":[{"name":"p","type":"EXECUTE","onApproved":{"action":{"call":"c",
                    "uri":"eddi://ai.labs.apicalls/apicallstore/apicalls/%s?version=%d"}}}]}""".formatted(API_CALLS, version),
                    AgentGroupConfiguration.class);
        }

        @Test
        @DisplayName("what a summary model's configuration names itself is not run, and not judged")
        void summaryModelIsNotFollowed() throws Exception {
            stored(llms, VAULT_LLM, llmNaming(LLM, null));

            assertDoesNotThrow(() -> guard(as("bob")).requireMayReference(llmNaming(VAULT_LLM, null), null));
            assertThrows(ForbiddenException.class, () -> guard(as("bob")).requireMayReference(workflow(llmUri(VAULT_LLM)), null),
                    "as a workflow's own model it is");
        }

        @Test
        @DisplayName("a configuration that cannot be read refuses; one that does not exist does not")
        void unreadable() throws Exception {
            when(llms.read(LLM, 1)).thenThrow(new IResourceStore.ResourceStoreException("down"));
            assertThrows(ForbiddenException.class, () -> guard(as("bob")).requireMayReference(workflow(llmUri(LLM)), null));

            reset(llms);
            when(llms.read(LLM, 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            assertDoesNotThrow(() -> guard(as("bob")).requireMayReference(workflow(llmUri(LLM)), null));
        }
    }

    @Nested
    @DisplayName("deploy")
    class Deploying {

        private SpaceReferenceGuard deployer(ResourceAccessGuard access) {
            var checker = mock(VaultGrantChecker.class);
            when(checker.referencedTenants(anyString(), any())).thenReturn(Set.of());
            when(checker.referencedConnections(anyString(), any())).thenReturn(Set.of());
            var deployer = new SpaceReferenceGuard(checker, access);
            deployer.storedCredentialGuard = guard(access);
            return deployer;
        }

        @BeforeEach
        void bobsAgentReachesTheKey() throws Exception {
            // stored before the rule existed
            when(workflows.read(BOBS_WORKFLOW, 1)).thenReturn(workflow(llmUri(LLM)));
        }

        @Test
        @DisplayName("is refused for a deployer who may not edit the configuration")
        void refused() {
            assertSaysWhatToDo(assertThrows(ForbiddenException.class, () -> deployer(as("bob")).requireMayDeploy(BOBS_AGENT, 1)));
        }

        @Test
        @DisplayName("does not name a configuration the deployer may not even view")
        void namesOnlyWhatIsVisible() throws Exception {
            owned(LLM, "alice", ResourceVisibility.privateAccess);

            var refused = assertThrows(ForbiddenException.class, () -> deployer(as("bob")).requireMayDeploy(BOBS_AGENT, 1));
            assertFalse(refused.getMessage().contains(LLM), refused.getMessage());
        }

        @Test
        @DisplayName("is open to somebody with EDIT on it, an administrator, and everyone without workspaces")
        void allowed() throws Exception {
            assertDoesNotThrow(() -> deployer(accessAs("root", true, true)).requireMayDeploy(BOBS_AGENT, 1));
            assertDoesNotThrow(() -> deployer(accessAs("bob", false, false)).requireMayDeploy(BOBS_AGENT, 1));
            share(LLM, "bob", AccessLevel.EDIT);
            assertDoesNotThrow(() -> deployer(as("bob")).requireMayDeploy(BOBS_AGENT, 1));
        }

        @Test
        @DisplayName("is allowed once the owner moved the key into the vault")
        void afterTheKeyMoved() throws Exception {
            when(llms.read(eq(LLM), any())).thenReturn(llm("${vault:partner}"));
            assertDoesNotThrow(() -> deployer(as("bob")).requireMayDeploy(BOBS_AGENT, 1));
        }
    }
}
