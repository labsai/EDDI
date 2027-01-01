/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.rest.RestApiCallsStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.llm.rest.RestLlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.mcpcalls.rest.RestMcpCallsStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The three stores whose documents can name a connection hand what they saved
 * to {@link PersonalAccountAgents#withSaveNotice}, on create, update and
 * duplicate, and answer with what it returns.
 */
@DisplayName("saving a configuration asks for the personal-account notice")
class PersonalAccountSaveNoticeWiringTest {

    private static final String ID = "0000000000000000000000d1";
    private static final String CODE = PersonalAccountAgents.SAVED_NEEDS_APPROVAL;

    private static final ObjectMapper LENIENT = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private PersonalAccountAgents notices;
    private IResourceStore.IResourceId current;

    @BeforeEach
    void setUp() {
        notices = mock(PersonalAccountAgents.class);
        when(notices.withSaveNotice(any(), any()))
                .thenAnswer(i -> Response.fromResponse(i.<Response>getArgument(0)).header("X-Eddi-Warnings", CODE).build());
        current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(ID);
        when(current.getVersion()).thenReturn(1);
    }

    private void wire(Object store) throws Exception {
        Field field = store.getClass().getDeclaredField("personalAccountAgents");
        field.setAccessible(true);
        field.set(store, notices);
    }

    private static void assertWarned(Response response) {
        assertEquals(CODE, response.getHeaderString("X-Eddi-Warnings"));
    }

    @Test
    @DisplayName("API calls")
    void apiCalls() throws Exception {
        IApiCallsStore store = mock(IApiCallsStore.class);
        var config = LENIENT.readValue("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"mail","request":{"method":"get","path":"/mail",
                "headers":{"Authorization":"${connection:personal-mail}"}}}]}
                """, ApiCallsConfiguration.class);
        when(store.getCurrentResourceId(ID)).thenReturn(current);
        when(store.read(ID, 1)).thenReturn(config);
        when(store.create(any())).thenReturn(current);
        when(store.update(anyString(), anyInt(), any())).thenReturn(2);
        var rest = new RestApiCallsStore(store, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class));
        wire(rest);

        assertWarned(rest.createApiCalls(config));
        assertWarned(rest.updateApiCalls(ID, 1, config));
        assertWarned(rest.duplicateApiCalls(ID, 1));
    }

    @Test
    @DisplayName("MCP calls")
    void mcpCalls() throws Exception {
        IMcpCallsStore store = mock(IMcpCallsStore.class);
        var config = new McpCallsConfiguration();
        config.setName("mail");
        config.setMcpServerUrl("https://mcp.example.com/mcp");
        config.setTransport("http");
        config.setApiKey("${connection:personal-mail}");
        when(store.getCurrentResourceId(ID)).thenReturn(current);
        when(store.read(ID, 1)).thenReturn(config);
        when(store.create(any())).thenReturn(current);
        when(store.update(anyString(), anyInt(), any())).thenReturn(2);
        var rest = new RestMcpCallsStore(store, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(McpToolProviderManager.class), mock(ResourceAccessGuard.class));
        wire(rest);

        assertWarned(rest.createMcpCalls(config));
        assertWarned(rest.updateMcpCalls(ID, 1, config));
        assertWarned(rest.duplicateMcpCalls(ID, 1));
    }

    @Test
    @DisplayName("language-model tasks")
    void llm() throws Exception {
        ILlmStore store = mock(ILlmStore.class);
        var config = LENIENT.readValue("""
                {"tasks":[{"actions":["help"],"type":"openai","parameters":{"apiKey":"${vault:key}","modelName":"m"},
                "a2aAgents":[{"url":"https://peer.example.com","apiKey":"${connection:personal-mail}"}]}]}
                """, LlmConfiguration.class);
        when(store.getCurrentResourceId(ID)).thenReturn(current);
        when(store.read(ID, 1)).thenReturn(config);
        when(store.create(any())).thenReturn(current);
        when(store.update(anyString(), anyInt(), any())).thenReturn(2);
        var rest = new RestLlmStore(store, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class), mock(ResourceAccessGuard.class));
        wire(rest);

        assertWarned(rest.createLlm(config));
        assertWarned(rest.updateLlm(ID, 1, config));
        assertWarned(rest.duplicateLlm(ID, 1));
    }
}
