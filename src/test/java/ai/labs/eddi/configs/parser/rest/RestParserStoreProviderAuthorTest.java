/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.parser.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A parser's {@code semanticFallback} names an embedding provider, so the
 * parser store asks who may author a restricted one, as the RAG store does.
 */
class RestParserStoreProviderAuthorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private IParserStore parserStore;
    private SecurityIdentity caller;
    private RestParserStore rest;

    @BeforeEach
    void setUp() throws Exception {
        parserStore = mock(IParserStore.class);
        var id = mock(IResourceStore.IResourceId.class);
        when(id.getId()).thenReturn("p-1");
        when(id.getVersion()).thenReturn(1);
        when(parserStore.getCurrentResourceId("p-1")).thenReturn(id);
        when(parserStore.create(any())).thenReturn(id);
        when(parserStore.update(anyString(), any(), any())).thenReturn(2);
        rest = new RestParserStore(parserStore, mock(IDocumentDescriptorStore.class), mock(ResourceAccessGuard.class));
        caller = mock(SecurityIdentity.class);
        when(caller.hasRole("eddi-editor")).thenReturn(true);
        var serialization = mock(IJsonSerialization.class);
        when(serialization.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        rest.llmProviderAuthorPolicy = new LlmProviderAuthorPolicy(caller, serialization, true, List.of("bedrock"), List.of("bedrock", "vertex"),
                false, Optional.empty());
    }

    private ParserConfiguration parser(String provider, String region, String example) throws Exception {
        return mapper.readValue("{\"extensions\":{},\"config\":{\"semanticFallback\":{\"embeddingProvider\":\"" + provider
                + "\",\"embeddingParameters\":{\"region\":\"" + region + "\"},\"examples\":[{\"text\":\"" + example
                + "\",\"expressions\":\"intent(cancel_order)\"}]}}}", ParserConfiguration.class);
    }

    @Test
    @DisplayName("an editor may not create a parser whose semanticFallback runs on Bedrock; another provider is fine")
    void createRefused() throws Exception {
        var bedrock = parser("bedrock", "us-east-1", "cancel my order");

        var refused = assertThrows(ForbiddenException.class, () -> rest.createParser(bedrock));

        assertTrue(refused.getMessage().contains("'bedrock'"), refused.getMessage());
        assertEquals(403, refused.getResponse().getStatus());
        verify(parserStore, never()).create(any());
        assertEquals(201, rest.createParser(parser("openai", "x", "cancel my order")).getStatus());
    }

    @Test
    @DisplayName("an administrator may create, change and duplicate it")
    void administratorMay() throws Exception {
        when(caller.hasRole("eddi-admin")).thenReturn(true);
        when(parserStore.read("p-1", 1)).thenReturn(parser("bedrock", "us-east-1", "a"));

        assertEquals(201, rest.createParser(parser("bedrock", "us-east-1", "a")).getStatus());
        assertEquals(200, rest.updateParser("p-1", 1, parser("bedrock", "eu-west-1", "a")).getStatus());
        assertEquals(201, rest.duplicateParser("p-1", 1).getStatus());
    }

    @Test
    @DisplayName("an editor may edit the rest of an administrator's parser, not its region, and not add the setting")
    void carryOver() throws Exception {
        when(parserStore.read("p-1", 1)).thenReturn(parser("bedrock", "us-east-1", "a"));
        var otherRegion = parser("bedrock", "eu-west-1", "a");

        assertEquals(200, rest.updateParser("p-1", 1, parser("bedrock", "us-east-1", "another example")).getStatus());
        assertEquals(200, rest.updateParser("p-1", 0, parser("bedrock", "us-east-1", "version 0 is the current one")).getStatus());
        assertThrows(ForbiddenException.class, () -> rest.updateParser("p-1", 1, otherRegion));

        when(parserStore.read("p-1", 1)).thenReturn(parser("openai", "x", "a"));
        var bedrock = parser("bedrock", "us-east-1", "a");
        assertThrows(ForbiddenException.class, () -> rest.updateParser("p-1", 1, bedrock));
    }

    @Test
    @DisplayName("a copy is a new document of whoever makes it: an editor's duplicate is refused")
    void duplicateRefused() throws Exception {
        when(parserStore.read("p-1", 1)).thenReturn(parser("bedrock", "us-east-1", "a"));

        assertThrows(ForbiddenException.class, () -> rest.duplicateParser("p-1", 1));
        verify(parserStore, never()).create(any());
    }
}
