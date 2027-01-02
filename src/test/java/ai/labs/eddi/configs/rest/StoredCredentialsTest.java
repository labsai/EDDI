/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rest;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Which configurations hold a literal credential, and that a copy for somebody
 * below EDIT has none: one case per configuration type a credential can be
 * stored in.
 */
class StoredCredentialsTest {

    private static final String ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String KEY = "sk-literal-A-0123456789abcdef";
    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    static Stream<Arguments> documents() {
        return Stream.of(
                Arguments.of("llm parameters", LlmConfiguration.class, """
                        {"tasks":[{"id":"t","type":"openai","parameters":{"apiKey":"%s","systemMessage":"kept text"}}]}"""),
                Arguments.of("httpcalls header", ApiCallsConfiguration.class, """
                        {"targetServerUrl":"https://api.example","httpCalls":[{"name":"kept text","request":{"path":"/x",
                        "headers":{"Authorization":"Bearer %s"}}}]}"""),
                Arguments.of("httpcalls query in the path", ApiCallsConfiguration.class, """
                        {"targetServerUrl":"https://api.example","httpCalls":[{"request":{"path":"/kept text?api_key=%s&q=1"}}]}"""),
                Arguments.of("httpcalls query parameter", ApiCallsConfiguration.class, """
                        {"httpCalls":[{"name":"kept text","request":{"path":"/x","queryParams":{"api_key":"%s"}}}]}"""),
                Arguments.of("httpcalls body", ApiCallsConfiguration.class, """
                        {"httpCalls":[{"name":"kept text","request":{"path":"/x","body":"{\\"password\\":\\"%s\\"}"}}]}"""),
                Arguments.of("httpcalls body with a bearer value", ApiCallsConfiguration.class, """
                        {"httpCalls":[{"name":"kept text","request":{"path":"/x","body":"send Bearer %s"}}]}"""),
                Arguments.of("mcpcalls", McpCallsConfiguration.class, """
                        {"name":"kept text","mcpServerUrl":"https://mcp.example","apiKey":"%s"}"""),
                Arguments.of("rag embedding", RagConfiguration.class, """
                        {"name":"kept text","embeddingProvider":"openai","embeddingParameters":{"apiKey":"%s"}}"""),
                Arguments.of("rag store", RagConfiguration.class, """
                        {"name":"kept text","storeType":"pgvector","storeParameters":{"password":"%s"}}"""),
                Arguments.of("channel", ChannelIntegrationConfiguration.class, """
                        {"name":"kept text","channelType":"slack","platformConfig":{"botToken":"%s"}}"""),
                Arguments.of("agent dream model", AgentConfiguration.class, """
                        {"description":"kept text","userMemoryConfig":{"dream":{"parameters":{"apiKey":"%s"}}}}"""),
                Arguments.of("group consolidation model", AgentGroupConfiguration.class, """
                        {"name":"kept text","lessonConfig":{"consolidation":{"parameters":{"apiKey":"%s"}}}}"""),
                Arguments.of("parser fallback", ParserConfiguration.class, """
                        {"config":{"note":"kept text","semanticFallback":{"embeddingParameters":{"apiKey":"%s"}}}}"""),
                Arguments.of("workflow step", WorkflowConfiguration.class, """
                        {"workflowSteps":[{"type":"eddi://ai.labs.parser","config":{"note":"kept text",
                        "semanticFallback":{"embeddingParameters":{"apiKey":"%s"}}}}]}"""));
    }

    private static ResourceAccessGuard guardWithEdit(boolean edit) {
        var guard = mock(ResourceAccessGuard.class);
        when(guard.hasAccess(ID, AccessLevel.EDIT)).thenReturn(edit);
        return guard;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("below EDIT the copy has no literal, no marker, and everything else; the original is untouched")
    <T> void copyBelowEdit(String name, Class<T> type, String json) throws Exception {
        T stored = MAPPER.readValue(json.formatted(KEY), type);
        String before = MAPPER.writeValueAsString(stored);
        assertTrue(before.contains(KEY), "the fixture must survive parsing: " + before);
        assertTrue(StoredCredentials.holdsLiteral(stored));

        var copy = StoredCredentials.copyFor(guardWithEdit(false), ID, stored, type);

        String written = MAPPER.writeValueAsString(copy.document());
        assertTrue(copy.credentialsDropped());
        assertFalse(written.contains(KEY), written);
        assertFalse(written.contains(ConfigSecretRedactor.MARKER_PREFIX), written);
        assertTrue(written.contains("kept text"), written);
        assertFalse(StoredCredentials.holdsLiteral(copy.document()), written);
        assertEquals(before, MAPPER.writeValueAsString(stored));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("with EDIT the document is copied as stored")
    <T> void copyWithEdit(String name, Class<T> type, String json) throws Exception {
        T stored = MAPPER.readValue(json.formatted(KEY), type);

        var copy = StoredCredentials.copyFor(guardWithEdit(true), ID, stored, type);

        assertSame(stored, copy.document());
        assertFalse(copy.credentialsDropped());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    @DisplayName("a reference is no literal: the copy keeps it")
    <T> void referencesStay(String name, Class<T> type, String json) throws Exception {
        for (String reference : new String[]{"${vault:partner}", "${connection:partner}", "${vars:partner}", "${caller:token}"}) {
            T stored = MAPPER.readValue(json.formatted(reference), type);

            assertFalse(StoredCredentials.holdsLiteral(stored), reference);
            assertSame(stored, StoredCredentials.copyFor(guardWithEdit(false), ID, stored, type).document(), reference);
        }
    }

    @Test
    @DisplayName("a stored redaction marker is reported, not silently emptied")
    void storedMarkerRefused() throws Exception {
        var stored = MAPPER.readValue("""
                {"tasks":[{"type":"openai","parameters":{"apiKey":"<redacted: credential>"}}]}""", LlmConfiguration.class);

        assertThrows(BadRequestException.class,
                () -> StoredCredentials.copyFor(guardWithEdit(false), ID, stored, LlmConfiguration.class));
    }

    @Test
    @DisplayName("a JSON body keeps what is not the credential; a text that had to go is named in the notice")
    void whatHappensToABody() throws Exception {
        var json = MAPPER.readValue("""
                {"httpCalls":[{"request":{"path":"/x","body":"{\\"password\\":\\"hunter2\\",\\"note\\":\\"kept\\"}"}}]}""",
                ApiCallsConfiguration.class);
        var prefixed = MAPPER.readValue("""
                {"httpCalls":[{"request":{"path":"/x","body":"send Bearer abcdefghijklmnop0123456789"}}]}""", ApiCallsConfiguration.class);

        var jsonCopy = StoredCredentials.copyFor(guardWithEdit(false), ID, json, ApiCallsConfiguration.class);
        var prefixedCopy = StoredCredentials.copyFor(guardWithEdit(false), ID, prefixed, ApiCallsConfiguration.class);

        String body = jsonCopy.document().getHttpCalls().getFirst().getRequest().getBody();
        assertFalse(body.contains("hunter2"), body);
        assertTrue(body.contains("kept"), body);
        assertFalse(jsonCopy.notices().getFirst().contains("request.body"), jsonCopy.notices().toString());
        String left = prefixedCopy.document().getHttpCalls().getFirst().getRequest().getBody();
        assertFalse(left.contains("abcdefghijklmnop"), left);
        assertEquals(left.isEmpty(), prefixedCopy.notices().getFirst().contains("httpCalls[0].request.body"), prefixedCopy.notices().toString());
    }

    @Test
    @DisplayName("the notice joins codes and warnings already on the response and is added once")
    void notice() {
        var dropped = List.of(StoredCredentials.DROPPED_MESSAGE);
        Response response = Response.status(201).header(StoredCredentials.WARNINGS_HEADER, "OTHER").entity(Map.of("warnings", List.of("other")))
                .build();

        Response noted = StoredCredentials.withDroppedNotice(StoredCredentials.withDroppedNotice(response, dropped), dropped);

        assertEquals("OTHER," + StoredCredentials.CREDENTIALS_DROPPED, noted.getHeaderString(StoredCredentials.WARNINGS_HEADER));
        assertEquals(Map.of("warnings", List.of("other", StoredCredentials.DROPPED_MESSAGE)), noted.getEntity());
        assertEquals(dropped, StoredCredentials.noticesOf(noted));
        assertEquals(List.of(), StoredCredentials.noticesOf(response));
        assertSame(response, StoredCredentials.withDroppedNotice(response, List.of()));
    }

    @Test
    @DisplayName("a body that is the created URI becomes an object; another text keeps its body")
    void noticeBesideAUri() {
        var dropped = List.of(StoredCredentials.DROPPED_MESSAGE);
        var uri = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + ID + "?version=1");

        Response created = StoredCredentials.withDroppedNotice(Response.created(uri).entity(uri.toString()).build(), dropped);
        Response text = StoredCredentials.withDroppedNotice(Response.created(uri).entity("done").build(), dropped);

        assertEquals(Map.of("resourceUri", uri.toString(), "warnings", dropped), created.getEntity());
        assertEquals("done", text.getEntity());
        assertEquals(dropped, StoredCredentials.noticesOf(text), "the header still says it");
    }
}
