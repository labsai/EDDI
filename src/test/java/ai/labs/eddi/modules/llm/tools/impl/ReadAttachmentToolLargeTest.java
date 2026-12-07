/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentTooLargeForMemoryException;
import ai.labs.eddi.engine.documents.DocumentSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-4.4a: {@code readAttachment} answers a file too large to load with its
 * card and never loads it.
 */
class ReadAttachmentToolLargeTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final long GUARD = DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;

    private IAttachmentStore store;

    @BeforeEach
    void setUp() {
        store = mock(IAttachmentStore.class);
        when(store.listAccessible(CONV)).thenReturn(List.of(new Attachment(REF, "big.pdf", "application/pdf", GUARD + 1, CONV)));
    }

    private ReadAttachmentTool tool() {
        return new ReadAttachmentTool(store, new AttachmentTextExtractor(10_000), CONV, null);
    }

    @Test
    void withoutDocumentToolsTheFixedNote() throws Exception {
        String answer = tool().readAttachment("big.pdf", 0);

        assertTrue(answer.contains("too large to be read in this conversation"), answer);
        assertFalse(answer.contains("describeDocument"), answer);
        verify(store, never()).load(eq(REF), any());
    }

    @Test
    void withDocumentToolsTheCardNamingThem() throws Exception {
        String answer = tool().withLargeDocuments(GUARD, true).readAttachment("big.pdf", 3);

        assertTrue(answer.startsWith("[Document card: big.pdf"), answer);
        assertTrue(answer.contains("describeDocument(\"big.pdf\")"), answer);
        verify(store, never()).load(eq(REF), any());
    }

    @Test
    void theStoresOwnGuardIsAnsweredTheSameWay() throws Exception {
        when(store.listAccessible(CONV)).thenReturn(List.of(new Attachment(REF, "big.pdf", "application/pdf", 1000, CONV)));
        when(store.load(REF, CONV)).thenThrow(new AttachmentTooLargeForMemoryException(1000, 500));

        String answer = tool().readAttachment("big.pdf", 0);

        assertTrue(answer.contains("too large to be read in this conversation"), answer);
    }
}
