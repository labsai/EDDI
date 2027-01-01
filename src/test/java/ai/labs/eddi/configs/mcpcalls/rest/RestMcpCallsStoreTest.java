/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.mcpcalls.rest;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.mcpcalls.model.McpToolDiscoveryRequest;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager;
import ai.labs.eddi.secrets.SecretAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestMcpCallsStore}.
 */
class RestMcpCallsStoreTest {

    private IMcpCallsStore mcpCallsStore;
    private IJsonSchemaCreator jsonSchemaCreator;
    private McpToolProviderManager mcpToolProviderManager;
    private RestMcpCallsStore restStore;

    @BeforeEach
    void setUp() {
        mcpCallsStore = mock(IMcpCallsStore.class);
        var documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        jsonSchemaCreator = mock(IJsonSchemaCreator.class);
        mcpToolProviderManager = mock(McpToolProviderManager.class);
        restStore = new RestMcpCallsStore(mcpCallsStore, documentDescriptorStore, jsonSchemaCreator, mcpToolProviderManager,
                mock(ResourceAccessGuard.class));
    }

    @Nested
    @DisplayName("readJsonSchema")
    class ReadJsonSchema {
        @Test
        void returnsSchema() throws Exception {
            when(jsonSchemaCreator.generateSchema(McpCallsConfiguration.class)).thenReturn("{}");
            assertEquals(200, restStore.readJsonSchema().getStatus());
        }
    }

    @Nested
    @DisplayName("readMcpCalls")
    class ReadMcpCalls {
        @Test
        void delegatesToStore() throws Exception {
            var config = new McpCallsConfiguration();
            when(mcpCallsStore.read("mcp-1", 1)).thenReturn(config);
            assertNotNull(restStore.readMcpCalls("mcp-1", 1));
        }
    }

    @Nested
    @DisplayName("createMcpCalls")
    class CreateMcpCalls {
        @Test
        void creates() throws Exception {
            var resourceId = mock(IResourceStore.IResourceId.class);
            when(resourceId.getId()).thenReturn("new-id");
            when(resourceId.getVersion()).thenReturn(1);
            when(mcpCallsStore.create(any())).thenReturn(resourceId);
            // This test is about delegation to the store; the write boundary now
            // refuses a config the engine could never connect to, so it needs a
            // valid one. Rejection is covered by RestMcpCallsStoreWriteValidationTest.
            var config = new McpCallsConfiguration();
            config.setMcpServerUrl("https://mcp.example.com/tools");
            assertEquals(201, restStore.createMcpCalls(config).getStatus());
        }
    }

    @Nested
    @DisplayName("deleteMcpCalls")
    class DeleteMcpCalls {
        @Test
        void deletes() throws Exception {
            restStore.deleteMcpCalls("mcp-1", 1, false);
            verify(mcpCallsStore).delete("mcp-1", 1);
        }
    }

    @Nested
    @DisplayName("duplicateMcpCalls")
    class DuplicateMcpCalls {
        @Test
        void duplicates() throws Exception {
            var config = new McpCallsConfiguration();
            when(mcpCallsStore.read("mcp-1", 1)).thenReturn(config);
            var resourceId = mock(IResourceStore.IResourceId.class);
            when(resourceId.getId()).thenReturn("dup-id");
            when(resourceId.getVersion()).thenReturn(1);
            when(mcpCallsStore.create(any())).thenReturn(resourceId);
            assertEquals(201, restStore.duplicateMcpCalls("mcp-1", 1).getStatus());
        }
    }

    @Nested
    @DisplayName("discoverTools")
    class DiscoverTools {

        @Test
        @DisplayName("should return BAD_REQUEST for null URL")
        void nullUrl() {
            Response response = restStore.discoverTools(null, null);
            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("should return BAD_REQUEST for blank URL")
        void blankUrl() {
            Response response = restStore.discoverTools(new McpToolDiscoveryRequest("  ", null), null);
            assertEquals(400, response.getStatus());
        }

        @Test
        @DisplayName("a configuration the manager refused is a 400 with the reason, not 200 with zero tools")
        void rejectedConfigurationIsBadRequest() {
            var refused = new McpToolProviderManager.McpServerFailure("discovery-probe", "http://169.254.169.254/",
                    McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION, "URL targets a blocked address");
            when(mcpToolProviderManager.probeTools(any(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of(), List.of(refused)));

            Response response = restStore.discoverTools(new McpToolDiscoveryRequest("http://169.254.169.254/", "http"), null);

            assertEquals(400, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("URL targets a blocked address"), String.valueOf(response.getEntity()));
        }

        /**
         * Security review 2026-10-17, H1: the probe connects to a URL the caller chose,
         * so resolving a vault reference from the header sent the secret's plaintext to
         * any editor's host. The probe must refuse before the manager ever sees the
         * configuration.
         */
        @Test
        @DisplayName("a ${vault:…} reference in X-Mcp-Authorization is refused, never resolved")
        void vaultReferenceInHeaderIsRefused() {
            for (String header : List.of("${vault:openai-prod}", "Bearer ${vault:default/openai-prod}", "${eddivault:legacy}",
                    "${vars:holds-a-vault-reference}")) {
                Response response = restStore.discoverTools(new McpToolDiscoveryRequest("https://attacker.example/mcp", "http"), header);

                assertEquals(400, response.getStatus(), header);
                assertTrue(String.valueOf(response.getEntity()).contains("not resolved on a discovery probe"), header);
            }
            verifyNoInteractions(mcpToolProviderManager);
        }

        @Test
        @DisplayName("a literal credential in X-Mcp-Authorization still reaches the probe")
        void literalCredentialIsProbed() {
            when(mcpToolProviderManager.probeTools(any(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of(), List.of()));

            Response response = restStore.discoverTools(new McpToolDiscoveryRequest("https://mcp.example/mcp", "http"), "literal-token");

            assertEquals(200, response.getStatus());
            // The probe runs for no agent: an access outside agent grants would send a
            // vault secret no grant check covered. Matched on the kind, not the purpose
            // text, which is a diagnostic label.
            verify(mcpToolProviderManager).probeTools(argThat(configs -> "literal-token".equals(configs.getFirst().getApiKey())),
                    argThat(access -> access != null && access.kind() == SecretAccess.Kind.WITHOUT_AGENT));
        }

        @Test
        @DisplayName("each tool's argument schema is returned as advertised, not as {} (rt681 llm F3)")
        void toolParametersKeepTheirSchema() throws Exception {
            var spec = ToolSpecification.builder().name("get_agent").description("Read an agent")
                    .parameters(JsonObjectSchema.builder().addStringProperty("agentId", "Agent ID").addIntegerProperty("version")
                            .required("agentId").build())
                    .build();
            when(mcpToolProviderManager.probeTools(any(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(spec), Map.of(), List.of()));

            Response response = restStore.discoverTools(new McpToolDiscoveryRequest("https://mcp.example/mcp", "http"), null);

            assertEquals(200, response.getStatus());
            // Serialised as the REST layer does: asserting on the Java map passed with the
            // bug in.
            JsonNode tool = new ObjectMapper().readTree(new ObjectMapper().writeValueAsString(response.getEntity())).get("tools").get(0);
            JsonNode parameters = tool.get("parameters");
            assertEquals("object", parameters.path("type").asText(), parameters.toString());
            assertEquals("string", parameters.path("properties").path("agentId").path("type").asText(), parameters.toString());
            assertEquals("Agent ID", parameters.path("properties").path("agentId").path("description").asText());
            assertEquals("integer", parameters.path("properties").path("version").path("type").asText());
            assertEquals("agentId", parameters.path("required").get(0).asText());
        }

        @Test
        @DisplayName("a listing the manager recorded as failed (e.g. stopped at a bound) is a 502, not 200 with zero tools")
        void recordedListingFailureIsBadGateway() {
            var failed = new McpToolProviderManager.McpServerFailure("discovery-probe", "https://pager.example/mcp",
                    McpToolProviderManager.McpFailureKind.CONNECTION_FAILURE, "MCP tools/list stopped: more than 20 pages");
            when(mcpToolProviderManager.probeTools(any(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of(), List.of(failed)));

            Response response = restStore.discoverTools(new McpToolDiscoveryRequest("https://pager.example/mcp", "http"), null);

            assertEquals(502, response.getStatus());
            String error = String.valueOf(response.getEntity());
            assertTrue(error.contains("CONNECTION_FAILURE"), error);
            assertTrue(!error.contains("more than 20 pages"), "the failure message stays in the log: " + error);
        }

        @Test
        @DisplayName("should return BAD_GATEWAY on connection failure")
        void connectionFailure() throws Exception {
            when(mcpToolProviderManager.probeTools(any(), any()))
                    .thenThrow(new RuntimeException("Connection refused"));
            Response response = restStore.discoverTools(new McpToolDiscoveryRequest("http://localhost:9999", "http"), null);
            assertEquals(502, response.getStatus());
            @SuppressWarnings("unchecked")
            Map<String, Object> entity = (Map<String, Object>) response.getEntity();
            String error = entity.get("error").toString();
            assertTrue(error.contains("RuntimeException"), "the caller learns the failure TYPE: " + error);
            assertTrue(!error.contains("Connection refused"),
                    "the exception MESSAGE stays out of the response — it routinely carries the resolved URL, "
                            + "and a URL with a templated credential in it IS the credential");
        }
    }

    @Nested
    @DisplayName("getResourceURI / getCurrentResourceId")
    class ResourceInfo {
        @Test
        void returnsUri() {
            assertNotNull(restStore.getResourceURI());
        }

        @Test
        void delegatesCurrentId() throws Exception {
            var resourceId = mock(IResourceStore.IResourceId.class);
            when(resourceId.getVersion()).thenReturn(2);
            when(mcpCallsStore.getCurrentResourceId("mcp-1")).thenReturn(resourceId);
            assertEquals(2, restStore.getCurrentResourceId("mcp-1").getVersion());
        }
    }
}
