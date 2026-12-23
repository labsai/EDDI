/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.MediaSourceSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("the media acknowledgements on save")
class RestRagStoreMediaAcknowledgementTest {

    private RestRagStore store;
    private ResourceAccessGuard guard;

    @BeforeEach
    void setUp() {
        guard = mock(ResourceAccessGuard.class);
        when(guard.currentPrincipal()).thenReturn("alice");
        store = new RestRagStore(mock(IRagStore.class), mock(IDocumentDescriptorStore.class),
                mock(IJsonSchemaCreator.class), guard, mock(RagSourceIngestionService.class),
                mock(EmbeddingStoreFactory.class));
    }

    private static RagConfiguration withMedia(boolean acknowledged, String forgedBy) {
        var media = new MediaSourceSettings();
        media.setEnabled(true);
        media.setAcknowledgeProviderProcessing(acknowledged);
        media.setAcknowledgedBy(forgedBy);
        media.setAcknowledgedAt(forgedBy == null ? null : "2001-01-01T00:00:00Z");
        var settings = new IngestionSource.IngestionSettings();
        settings.setMedia(media);
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("files");
        source.setType(IngestionSource.TYPE_UPLOAD);
        source.setSettings(settings);
        var config = new RagConfiguration();
        config.setName("kb");
        config.setSources(List.of(source));
        return config;
    }

    private static MediaSourceSettings mediaOf(RagConfiguration config) {
        return config.getSources().getFirst().getSettings().getMedia();
    }

    @Test
    @DisplayName("who acknowledged and when is stamped by the server, not taken from the request")
    void stampedByTheServer() {
        RagConfiguration config = withMedia(true, "mallory");

        store.acknowledgeMedia(config, null);

        assertEquals("alice", mediaOf(config).getAcknowledgedBy());
        assertNotNull(mediaOf(config).getAcknowledgedAt());
        assertEquals(false, mediaOf(config).getAcknowledgedAt().startsWith("2001"));
    }

    @Test
    @DisplayName("a later save by someone else keeps the original acknowledgement")
    void keptAcrossSaves() {
        RagConfiguration first = withMedia(true, null);
        store.acknowledgeMedia(first, null);
        String at = mediaOf(first).getAcknowledgedAt();

        when(guard.currentPrincipal()).thenReturn("bob");
        RagConfiguration second = withMedia(true, "bob");
        store.acknowledgeMedia(second, first);

        assertEquals("alice", mediaOf(second).getAcknowledgedBy());
        assertEquals(at, mediaOf(second).getAcknowledgedAt());
    }

    @Test
    @DisplayName("withdrawing the acknowledgement clears the record")
    void withdrawn() {
        RagConfiguration config = withMedia(false, "alice");
        store.acknowledgeMedia(config, null);
        assertNull(mediaOf(config).getAcknowledgedBy());
    }

    @Test
    @DisplayName("with require-paid-tier-ack on, media without the paid-tier acknowledgement is refused")
    void paidTierRequired() {
        store.requirePaidTierAck = true;
        RagConfiguration config = withMedia(true, null);

        var error = assertThrows(IllegalArgumentException.class, () -> store.acknowledgeMedia(config, null));
        assertEquals(true, error.getMessage().contains("acknowledgePaidTier"), error.getMessage());

        mediaOf(config).setAcknowledgePaidTier(true);
        store.acknowledgeMedia(config, null);
        assertEquals("alice", mediaOf(config).getAcknowledgedBy());
    }
}
