/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DescriptorRetirement")
class DescriptorRetirementTest {

    @Test
    void theCurrentDescriptorIsFlaggedAndRecordedAsAPermanentDelete() throws Exception {
        IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(3);
        when(descriptors.getCurrentResourceId("agent-1")).thenReturn(current);
        DocumentDescriptor descriptor = new DocumentDescriptor();
        when(descriptors.readDescriptorWithHistory("agent-1", 3)).thenReturn(descriptor);

        DescriptorRetirement.retirePermanentlyDeleted(descriptors, "agent-1");

        assertTrue(descriptor.isDeleted());
        verify(descriptors).setDescriptor("agent-1", 3, descriptor, ChangeKind.DELETE_PERMANENT);
    }

    @Test
    void aMissingDescriptorIsLoggedNotThrown() throws Exception {
        IDocumentDescriptorStore descriptors = mock(IDocumentDescriptorStore.class);
        when(descriptors.getCurrentResourceId("gone")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertDoesNotThrow(() -> DescriptorRetirement.retirePermanentlyDeleted(descriptors, "gone"));
        assertDoesNotThrow(() -> DescriptorRetirement.retirePermanentlyDeleted(null, "x"));
        verify(descriptors, never()).setDescriptor(any(), any(), any(), any());
    }
}
