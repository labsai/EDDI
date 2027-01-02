/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.parser.rest;

import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestParserStore}.
 */
class RestParserStoreTest {

    private IParserStore parserStore;
    private RestParserStore restStore;

    @BeforeEach
    void setUp() {
        parserStore = mock(IParserStore.class);
        var descriptorStore = mock(IDocumentDescriptorStore.class);
        restStore = new RestParserStore(parserStore, descriptorStore, mock(ResourceAccessGuard.class));
    }

    @Test
    @DisplayName("readParser delegates to store")
    void readParser() throws Exception {
        var config = new ParserConfiguration();
        when(parserStore.read("p-1", 1)).thenReturn(config);
        assertNotNull(restStore.readParser("p-1", 1));
    }

    @Test
    @DisplayName("createParser returns 201")
    void createParser() throws Exception {
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn("new-id");
        when(resourceId.getVersion()).thenReturn(1);
        when(parserStore.create(any())).thenReturn(resourceId);
        assertEquals(201, restStore.createParser(new ParserConfiguration()).getStatus());
    }

    @Test
    @DisplayName("deleteParser delegates")
    void deleteParser() throws Exception {
        restStore.deleteParser("p-1", 1, false);
        verify(parserStore).delete("p-1", 1);
    }

    @Test
    @DisplayName("duplicateParser reads then creates")
    void duplicateParser() throws Exception {
        var config = new ParserConfiguration();
        when(parserStore.read("p-1", 1)).thenReturn(config);
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn("dup-id");
        when(resourceId.getVersion()).thenReturn(1);
        when(parserStore.create(any())).thenReturn(resourceId);
        assertEquals(201, restStore.duplicateParser("p-1", 1).getStatus());
    }

    @Test
    @DisplayName("getResourceURI returns non-null")
    void getResourceURI() {
        assertNotNull(restStore.getResourceURI());
    }

    @Test
    @DisplayName("getCurrentResourceId delegates")
    void getCurrentResourceId() throws Exception {
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(2);
        when(parserStore.getCurrentResourceId("p-1")).thenReturn(resourceId);
        assertEquals(2, restStore.getCurrentResourceId("p-1").getVersion());
    }
    private static ParserConfiguration parserWithDictionary(String dictionaryId) {
        var config = new ParserConfiguration();
        List<Object> dictionaries = new ArrayList<>();
        dictionaries.add(Map.of("type", "eddi://ai.labs.parser.dictionaries.regular", "config",
                Map.of("uri", "eddi://ai.labs.dictionary/dictionarystore/dictionaries/" + dictionaryId + "?version=1")));
        config.setExtensions(new HashMap<>(Map.of("dictionaries", dictionaries)));
        return config;
    }

    @Test
    @DisplayName("a parser naming another space's private dictionary is refused on create, update and duplicate")
    void foreignDictionaryReferenceIsRefused() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("denied")).when(guard).requireAccess(eq("ffeeddccbbaa998877665544"), eq(AccessLevel.VIEW), anyString());
        var sut = new RestParserStore(parserStore, mock(IDocumentDescriptorStore.class), guard);
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(parserStore.getCurrentResourceId("p-1")).thenReturn(current);
        when(parserStore.read("p-1", 1)).thenReturn(new ParserConfiguration());

        assertThrows(ForbiddenException.class, () -> sut.createParser(parserWithDictionary("ffeeddccbbaa998877665544")));
        assertThrows(ForbiddenException.class, () -> sut.updateParser("p-1", 1, parserWithDictionary("ffeeddccbbaa998877665544")));
        when(parserStore.read("p-1", 1)).thenReturn(parserWithDictionary("ffeeddccbbaa998877665544"));
        assertThrows(ForbiddenException.class, () -> sut.duplicateParser("p-1", 1));
        verify(parserStore, never()).create(any());
        verify(parserStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("an update may keep a dictionary reference the stored version already had")
    void keptReferenceNeedsNothingNew() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("denied")).when(guard).requireAccess(eq("ffeeddccbbaa998877665544"), eq(AccessLevel.VIEW), anyString());
        var sut = new RestParserStore(parserStore, mock(IDocumentDescriptorStore.class), guard);
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(parserStore.getCurrentResourceId("p-1")).thenReturn(current);
        when(parserStore.read("p-1", 1)).thenReturn(parserWithDictionary("ffeeddccbbaa998877665544"));
        when(parserStore.update(eq("p-1"), eq(1), any())).thenReturn(2);

        sut.updateParser("p-1", 1, parserWithDictionary("ffeeddccbbaa998877665544"));

        verify(guard, never()).requireAccess(eq("ffeeddccbbaa998877665544"), any(), anyString());
    }

    @Test
    @DisplayName("a parser whose config.uri names another space's private parser is refused: the standalone parse loads it")
    void foreignParserInConfigUriIsRefused() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        doThrow(new ForbiddenException("denied")).when(guard).requireAccess(eq("ffeeddccbbaa998877665544"), eq(AccessLevel.VIEW), anyString());
        var sut = new RestParserStore(parserStore, mock(IDocumentDescriptorStore.class), guard);
        var config = new ParserConfiguration();
        config.setConfig(new HashMap<>(Map.of("uri", "eddi://ai.labs.parser/parserstore/parsers/ffeeddccbbaa998877665544?version=1")));

        assertThrows(ForbiddenException.class, () -> sut.createParser(config));
        verify(parserStore, never()).create(any());
    }

    // ─── Plaintext credentials ───

    private static final String LITERAL = "sk-fixturefixturefixturefixture";

    private static ParserConfiguration parserWithEmbeddingKey(String apiKey) {
        var config = new ParserConfiguration();
        config.setConfig(new HashMap<>(Map.of("semanticFallback", new HashMap<>(Map.of("embeddingProvider", "openai", "minScore", 0.8,
                "embeddingParameters", new HashMap<>(Map.of("apiKey", apiKey, "model", "text-embedding-3-small")))))));
        return config;
    }

    @SuppressWarnings("unchecked")
    private static Object embeddingKeyOf(ParserConfiguration config) {
        var fallback = (Map<String, Object>) config.getConfig().get("semanticFallback");
        return ((Map<String, Object>) fallback.get("embeddingParameters")).get("apiKey");
    }

    private RestParserStore storeFor(boolean admin) {
        var guard = mock(ResourceAccessGuard.class);
        when(guard.isAdmin()).thenReturn(admin);
        return new RestParserStore(parserStore, mock(IDocumentDescriptorStore.class), guard);
    }

    @Test
    @DisplayName("a caller who is not an administrator reads a literal credential as the marker; the stored document is untouched")
    void editorReadIsRedacted() throws Exception {
        var stored = parserWithEmbeddingKey(LITERAL);
        when(parserStore.read("p-1", 1)).thenReturn(stored);

        assertEquals(ConfigSecretRedactor.REDACTED, embeddingKeyOf(storeFor(false).readParser("p-1", 1)));
        assertEquals(LITERAL, embeddingKeyOf(stored));
        assertEquals(LITERAL, embeddingKeyOf(storeFor(true).readParser("p-1", 1)), "an administrator reads it as stored");
    }

    @Test
    @DisplayName("a vault reference stays readable for everyone")
    void referenceIsNotRedacted() throws Exception {
        when(parserStore.read("p-1", 1)).thenReturn(parserWithEmbeddingKey("${vault:embeddings}"));

        assertEquals("${vault:embeddings}", embeddingKeyOf(storeFor(false).readParser("p-1", 1)));
    }

    @Test
    @DisplayName("a document carrying the marker is refused on create, update and duplicate")
    void markerIsNeverStored() throws Exception {
        var redacted = parserWithEmbeddingKey(ConfigSecretRedactor.REDACTED);
        when(parserStore.read("p-1", 1)).thenReturn(redacted);
        for (boolean admin : new boolean[]{false, true}) {
            var sut = storeFor(admin);
            assertThrows(BadRequestException.class, () -> sut.createParser(redacted));
            assertThrows(BadRequestException.class, () -> sut.updateParser("p-1", 1, redacted));
            assertThrows(BadRequestException.class, () -> sut.duplicateParser("p-1", 1));
        }
        verify(parserStore, never()).create(any());
        verify(parserStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a duplicate made by an editor who may edit the original keeps the real credential")
    void duplicateKeepsTheCredential() throws Exception {
        when(parserStore.read("p-1", 1)).thenReturn(parserWithEmbeddingKey(LITERAL));
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn("dup-id");
        when(resourceId.getVersion()).thenReturn(1);
        when(parserStore.create(any())).thenReturn(resourceId);

        var guard = mock(ResourceAccessGuard.class);
        when(guard.hasAccess("p-1", AccessLevel.EDIT)).thenReturn(true);
        new RestParserStore(parserStore, mock(IDocumentDescriptorStore.class), guard).duplicateParser("p-1", 1);

        verify(parserStore).create(argThat(copy -> LITERAL.equals(embeddingKeyOf(copy))));
    }
}
