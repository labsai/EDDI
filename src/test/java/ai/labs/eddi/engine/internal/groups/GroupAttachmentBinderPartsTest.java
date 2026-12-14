/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A part of a group's file reaches each member as that part — pages, unit and
 * split — and survives the member's context parsing.
 */
class GroupAttachmentBinderPartsTest {

    private static final String GC = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String MEMBER = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String REF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String SPLIT = "0123456789abcdef";
    private static final String PARENT = "64b7f0c2a1d3e4f5a6b7c8db";
    private static final String OWN_REF = "6560a1b2c3d4e5f6a7b8c9d1";

    @Test
    @SuppressWarnings("unchecked")
    void aPart_isInjectedWithItsPages_andParsedBackAsTheSamePart() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        Attachment part = new Attachment("application/pdf", "report.pdf", 10, REF);
        part.getMetadata().putAll(new AttachmentSelector(REF, "12-19", "u3", SPLIT).toMetadata());
        gc.setAttachments(List.of(part));
        Map<String, Context> context = new LinkedHashMap<>();

        binder.grantAndInjectAttachments(gc, MEMBER, context);

        verify(store).grantAccess(REF, MEMBER);
        Map<String, Object> value = (Map<String, Object>) context.get("attachment_0").getValue();
        assertEquals("12-19", value.get("pages"));
        assertEquals("u3", value.get("unit"));
        assertEquals(SPLIT, value.get("split"));
        Attachment atMember = AttachmentContextExtractor.extractAttachments(context).get(0);
        assertEquals(new AttachmentSelector(REF, "12-19", "u3", SPLIT), AttachmentSelector.fromAttachment(atMember));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aWholeFile_carriesNoPartFields() {
        var binder = new GroupAttachmentBinder(mock(IAttachmentStore.class), "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachments(List.of(new Attachment("application/pdf", "report.pdf", 10, REF)));
        Map<String, Context> context = new LinkedHashMap<>();

        binder.grantAndInjectAttachments(gc, MEMBER, context);

        Map<String, Object> value = (Map<String, Object>) context.get("attachment_0").getValue();
        assertFalse(value.containsKey("pages") || value.containsKey("unit") || value.containsKey("split"));
    }

    /**
     * A part passed by reference survives a HITL resume as that part: the stored
     * document carries the selectors, the reloaded discussion rebuilds the file
     * from them, and a member whose first turn comes after the resume is sent the
     * same pages, never the whole file and never nothing. The round trip uses the
     * mapper both storage backends persist through.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aPartPassedByReference_survivesAResumeThroughTheStoredDocument() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.getMetadata(REF, PARENT)).thenReturn(new IAttachmentStore.Attachment(REF, "report.pdf", "application/pdf", 10, PARENT));
        when(store.getMetadata(REF, GC)).thenReturn(new IAttachmentStore.Attachment(REF, "report.pdf", "application/pdf", 10, PARENT));
        var binder = new GroupAttachmentBinder(store, "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        Attachment part = new Attachment("application/pdf", "report.pdf", 10, REF);
        part.getMetadata().putAll(new AttachmentSelector(REF, "12-19", "u3", SPLIT).toMetadata());
        binder.materializeAttachments(gc, List.of(part), PARENT);

        ObjectMapper mapper = new PersistenceMapperProducer().persistenceMapper();
        GroupConversation resumed = mapper.readValue(mapper.writeValueAsString(gc), GroupConversation.class);
        assertNull(resumed.getAttachments());
        binder.rehydrateAttachmentsFromStore(resumed);

        verify(store, never()).listByConversation(anyString());
        assertEquals(1, resumed.getAttachments().size());
        Map<String, Context> context = new LinkedHashMap<>();
        binder.grantAndInjectAttachments(resumed, MEMBER, context);
        verify(store).grantAccess(REF, MEMBER);
        Map<String, Object> value = (Map<String, Object>) context.get("attachment_0").getValue();
        assertEquals(REF, value.get("storageRef"));
        assertEquals("12-19", value.get("pages"));
        assertEquals("u3", value.get("unit"));
        assertEquals(SPLIT, value.get("split"));
    }

    @Test
    void ownUploadsAndPassedFiles_areRebuiltInOrder_andAWholeFileStaysWhole() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.getMetadata(OWN_REF, GC)).thenReturn(new IAttachmentStore.Attachment(OWN_REF, "notes.txt", "text/plain", 3, GC));
        when(store.getMetadata(REF, GC)).thenReturn(new IAttachmentStore.Attachment(REF, "report.pdf", "application/pdf", 10, PARENT));
        var binder = new GroupAttachmentBinder(store, "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachmentSelectors(List.of(AttachmentSelector.wholeFile(OWN_REF), new AttachmentSelector(REF, "2-3", null, null)));

        binder.rehydrateAttachmentsFromStore(gc);

        assertEquals(2, gc.getAttachments().size());
        assertEquals(OWN_REF, gc.getAttachments().get(0).getStorageRef());
        assertEquals("notes.txt", gc.getAttachments().get(0).getFileName());
        assertTrue(AttachmentSelector.fromAttachment(gc.getAttachments().get(0)).isWholeFile());
        assertEquals(new AttachmentSelector(REF, "2-3", null, null), AttachmentSelector.fromAttachment(gc.getAttachments().get(1)));
    }

    @Test
    void aFileTheDiscussionCanNoLongerRead_isLeftOut_neverWidened() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.getMetadata(REF, GC)).thenThrow(new IAttachmentStore.AttachmentAccessDeniedException("denied"));
        var binder = new GroupAttachmentBinder(store, "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachmentSelectors(List.of(new AttachmentSelector(REF, "2-3", null, null)));

        binder.rehydrateAttachmentsFromStore(gc);

        assertNull(gc.getAttachments());
        verify(store, never()).listByConversation(anyString());
        verify(store, times(1)).getMetadata(REF, GC);
    }

    @Test
    void aStoreThatDoesNotAnswerOnce_isAskedAgain_soTheFileIsNotLeftOut() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.getMetadata(REF, GC)).thenThrow(new IAttachmentStore.AttachmentStoreException("store down"))
                .thenReturn(new IAttachmentStore.Attachment(REF, "report.pdf", "application/pdf", 3, "other"));
        var binder = new GroupAttachmentBinder(store, "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachmentSelectors(List.of(new AttachmentSelector(REF, "2-3", null, null)));

        binder.rehydrateAttachmentsFromStore(gc);

        assertNotNull(gc.getAttachments());
        assertEquals(new AttachmentSelector(REF, "2-3", null, null), AttachmentSelector.fromAttachment(gc.getAttachments().get(0)));
        verify(store, times(2)).getMetadata(REF, GC);
    }

    @Test
    void aStoreThatKeepsFailing_leavesTheFileOut_andKeepsTheListForTheNextLeg() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.getMetadata(REF, GC)).thenThrow(new IAttachmentStore.AttachmentStoreException("store down"));
        var binder = new GroupAttachmentBinder(store, "default");
        var gc = new GroupConversation();
        gc.setId(GC);
        gc.setAttachmentSelectors(List.of(new AttachmentSelector(REF, "2-3", null, null)));

        binder.rehydrateAttachmentsFromStore(gc);

        assertNull(gc.getAttachments(), "never sent unchecked");
        assertEquals(1, gc.getAttachmentSelectors().size(), "the next resumed leg restores it");
        verify(store, never()).listByConversation(anyString());
    }

    @Test
    void aDocumentWrittenBeforeTheField_rebuildsTheOwnedFilesAsBefore() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.listByConversation(GC)).thenReturn(List.of(new IAttachmentStore.Attachment(OWN_REF, "notes.txt", "text/plain", 3, GC)));
        var binder = new GroupAttachmentBinder(store, "default");
        ObjectMapper mapper = new PersistenceMapperProducer().persistenceMapper();
        var written = new GroupConversation();
        written.setId(GC);
        String json = mapper.writeValueAsString(written);
        assertFalse(json.contains("attachmentSelectors"));
        GroupConversation gc = mapper.readValue(json, GroupConversation.class);

        binder.rehydrateAttachmentsFromStore(gc);

        assertNotNull(gc.getAttachments());
        assertEquals(OWN_REF, gc.getAttachments().get(0).getStorageRef());
    }
}
