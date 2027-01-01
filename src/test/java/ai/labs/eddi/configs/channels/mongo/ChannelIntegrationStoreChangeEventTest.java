/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.mongo;

import ai.labs.eddi.configs.channels.ChannelIntegrationsChanged;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import jakarta.enterprise.event.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every channel integration write announces itself, so the router stops serving
 * the old integration at once (rt681 channels L2).
 */
class ChannelIntegrationStoreChangeEventTest {

    private static final String ID = "6b264e3a11112222333344ab";

    private IResourceStorage<ChannelIntegrationConfiguration> storage;
    private Event<ChannelIntegrationsChanged> changed;
    private ChannelIntegrationStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.create(anyString(), any(), any(), any(String[].class))).thenAnswer(i -> storage);
        changed = mock(Event.class);
        store = new ChannelIntegrationStore(factory, mock(IDocumentBuilder.class), changed);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createAnnouncesTheNewIntegration() throws Exception {
        IResourceStorage.IResource<ChannelIntegrationConfiguration> resource = mock(IResourceStorage.IResource.class);
        when(resource.getId()).thenReturn(ID);
        when(storage.newResource(any(ChannelIntegrationConfiguration.class))).thenReturn(resource);

        store.create(new ChannelIntegrationConfiguration());

        verify(changed).fire(new ChannelIntegrationsChanged(ID));
    }

    @Test
    void permanentDeleteAnnouncesTheIntegration() {
        store.deleteAllPermanently(ID);

        verify(changed).fire(new ChannelIntegrationsChanged(ID));
    }

    @Test
    void aFailedUpdateAnnouncesNothing() {
        // No current version: the update is refused before anything is written.
        assertThrows(Exception.class, () -> store.update(ID, 1, new ChannelIntegrationConfiguration()));

        verify(changed, never()).fire(any());
    }

    @Test
    void aFailingObserverDoesNotFailTheCommittedWrite() {
        doThrow(new IllegalStateException("observer")).when(changed).fire(any());

        assertDoesNotThrow(() -> store.deleteAllPermanently(ID));
    }
}
