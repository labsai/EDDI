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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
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
    void theStoresOwnSizeAboveTheReadCapIsAnsweredTheSameWay() throws Exception {
        // The listing said 1000 bytes; the store measures more than the tool reads.
        when(store.listAccessible(CONV)).thenReturn(List.of(new Attachment(REF, "big.pdf", "application/pdf", 1000, CONV)));
        when(store.load(REF, CONV)).thenThrow(new AttachmentTooLargeForMemoryException(ReadAttachmentTool.MAX_READ_BYTES + 1, 500));

        String answer = tool().readAttachment("big.pdf", 0);

        assertTrue(answer.contains("too large to be read in this conversation"), answer);
        verify(store, never()).open(eq(REF), any());
    }

    @Test
    void aTextFileAboveTheGuardIsStillReadThroughTheStream() throws Exception {
        // Only a PDF is carded: any other file keeps the streamed read up to the
        // tool's own cap.
        when(store.listAccessible(CONV)).thenReturn(List.of(new Attachment(REF, "notes.txt", "text/plain", GUARD + 1, CONV)));
        when(store.load(REF, CONV)).thenThrow(new AttachmentTooLargeForMemoryException(GUARD + 1, GUARD));
        when(store.open(REF, CONV)).thenReturn(new ByteArrayInputStream("hello world".getBytes(StandardCharsets.UTF_8)));

        String answer = tool().withLargeDocuments(GUARD, true).readAttachment("notes.txt", 0);

        assertTrue(answer.contains("hello world"), answer);
    }

    @Test
    void aFileUnderTheGuardButAboveTheReadCapIsAnsweredWithTheCardUnread() throws Exception {
        // An operator guard above the tool's 32 MB read cap: the file passes the guard,
        // and the read cap answers with the card before a byte is loaded.
        long size = ReadAttachmentTool.MAX_READ_BYTES + 1;
        Attachment big = new Attachment(REF, "big.pdf", "application/pdf", size, CONV);
        when(store.listAccessible(CONV)).thenReturn(List.of(big));
        when(store.getMetadata(REF, CONV)).thenReturn(big);

        String answer = tool().withLargeDocuments(2 * size, true).readAttachment("big.pdf", 0);

        assertTrue(answer.startsWith("[Document card: big.pdf"), answer);
        verify(store, never()).load(eq(REF), any());
        verify(store, never()).open(eq(REF), any());
    }
}
