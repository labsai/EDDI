/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link IAttachmentStore#loadUpTo} honours the caller's limit on every path.
 */
class IAttachmentStoreLoadUpToTest {

    @Test
    void aBlobAboveTheCallersLimitIsNeverLoadedEvenWhenTheStoreGuardAllowsIt() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.getMetadata("ref", "conv")).thenReturn(new Attachment("ref", "a.pdf", "application/pdf", 15_000_000L, "conv"));

        assertThrows(AttachmentTooLargeForMemoryException.class, () -> IAttachmentStore.loadUpTo(store, "ref", "conv", 10_000_000L));
        verify(store, never()).load("ref", "conv");
    }

    @Test
    void aBlobWithinTheCallersLimitIsLoaded() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.getMetadata("ref", "conv")).thenReturn(new Attachment("ref", "a.pdf", "application/pdf", 3L, "conv"));
        when(store.load("ref", "conv")).thenReturn(new byte[]{1, 2, 3});

        assertArrayEquals(new byte[]{1, 2, 3}, IAttachmentStore.loadUpTo(store, "ref", "conv", 10L));
    }

    @Test
    void loadedBytesAboveTheLimitAreRefusedWhenTheMetadataHadNoSize() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        when(store.load("ref", "conv")).thenReturn(new byte[]{1, 2, 3});

        assertThrows(AttachmentTooLargeForMemoryException.class, () -> IAttachmentStore.loadUpTo(store, "ref", "conv", 2L));
    }

    @Test
    void aBlobTooLargeForOneArrayIsRefusedNotReturnedTruncated() throws Exception {
        IAttachmentStore store = mock(IAttachmentStore.class);
        long threeGiB = 3L * 1024 * 1024 * 1024;
        when(store.getMetadata("ref", "conv")).thenReturn(null);
        when(store.load("ref", "conv")).thenThrow(new AttachmentTooLargeForMemoryException(threeGiB, 1L));

        assertThrows(AttachmentTooLargeForMemoryException.class,
                () -> IAttachmentStore.loadUpTo(store, "ref", "conv", 4L * 1024 * 1024 * 1024));
        verify(store, never()).open("ref", "conv");
    }
}
