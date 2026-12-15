/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import java.util.Base64;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Focused unit tests for {@link GroupAttachmentBinder}, extracted from
 * {@code GroupConversationServiceTest}'s {@code Attachments} nested class
 * during the Wave R (R1 step 1) refactor — same coverage, new home.
 *
 * @author tests
 */
class GroupAttachmentBinderTest {

    private static final String DEFAULT_TENANT = "default";

    private GroupConversation gc(String id) {
        var gc = new GroupConversation();
        gc.setId(id);
        return gc;
    }

    @Test
    void materialize_base64_storesAndBinds() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        // eq(decoded bytes), not any(): with any() in the payload position, replacing
        // the Base64 decode with getBytes(UTF_8) — persisting every inline attachment
        // as its base64 TEXT rather than the file — passed this test.
        // The userId argument is the M4 fix: with the 5-argument overload the blob had
        // no owner, so the per-user quota never counted a group upload.
        when(store.store(eq("png".getBytes(java.nio.charset.StandardCharsets.UTF_8)), eq("image/png"), eq("a.png"), eq("gc-1"),
                eq(DEFAULT_TENANT), eq("user-1")))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "a.png", "image/png", 3, "gc-1"));

        var inline = new Attachment();
        inline.setMimeType("image/png");
        inline.setFileName("a.png");
        inline.setBase64Data(Base64.getEncoder().encodeToString("png".getBytes()));
        var gc = gc("gc-1");
        gc.setUserId("user-1");

        binder.materializeAttachments(gc, List.of(inline));

        assertEquals(1, gc.getAttachments().size());
        assertEquals("ref-1", gc.getAttachments().get(0).getStorageRef());
    }

    @Test
    void materialize_inlineFile_isCountedAgainstTheDiscussionsUser() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.store(any(), any(), any(), any(), any(), any()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "a.png", "image/png", 3, "gc-1"));
        var gc = gc("gc-1");
        gc.setUserId("alice");

        binder.materializeAttachments(gc, List.of(inline("a.png")));

        verify(store).store(any(), eq("image/png"), eq("a.png"), eq("gc-1"), eq(DEFAULT_TENANT), eq("alice"));
        // The ownerless overload must not be used at all — it skips the per-user quota.
        verify(store, never()).store(any(), any(), any(), any(), any());
    }

    @Test
    void materialize_quotaExceeded_rollsBackWhatThisCallStoredAndRethrows() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.store(any(), any(), eq("first.png"), any(), any(), any()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "first.png", "image/png", 3, "gc-1"));
        when(store.store(any(), any(), eq("second.png"), any(), any(), any()))
                .thenThrow(new IAttachmentStore.AttachmentQuotaExceededException(
                        IAttachmentStore.AttachmentQuotaExceededException.SCOPE_USER, "user quota"));
        var gc = gc("gc-1");
        gc.setUserId("alice");

        var thrown = assertThrows(IAttachmentStore.AttachmentQuotaExceededException.class,
                () -> binder.materializeAttachments(gc, List.of(inline("first.png"), inline("second.png"))));

        assertEquals(IAttachmentStore.AttachmentQuotaExceededException.SCOPE_USER, thrown.getScope());
        // A refused request leaves nothing behind: the blob stored before the refusal
        // is removed again, and nothing is bound to the discussion.
        verify(store).delete("ref-1", "gc-1");
        assertNull(gc.getAttachments());
    }

    @Test
    void materialize_quotaExceeded_rollbackFails_stillRefusesAndBindsNothing() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.store(any(), any(), eq("first.png"), any(), any(), any()))
                .thenReturn(new IAttachmentStore.Attachment("ref-1", "first.png", "image/png", 3, "gc-1"));
        when(store.store(any(), any(), eq("second.png"), any(), any(), any()))
                .thenThrow(new IAttachmentStore.AttachmentQuotaExceededException(
                        IAttachmentStore.AttachmentQuotaExceededException.SCOPE_USER, "user quota"));
        when(store.delete("ref-1", "gc-1")).thenThrow(new IAttachmentStore.AttachmentStoreException("store down"));
        var gc = gc("gc-1");
        gc.setUserId("alice");

        // The refusal stands and nothing is bound; the leftover blob stays owned by
        // the discussion (which the service marks FAILED and keeps), so its delete
        // and the user's erasure still reach it. A rollback failure must not turn
        // into a swallowed quota error that lets the discussion run.
        var thrown = assertThrows(IAttachmentStore.AttachmentQuotaExceededException.class,
                () -> binder.materializeAttachments(gc, List.of(inline("first.png"), inline("second.png"))));

        assertEquals(IAttachmentStore.AttachmentQuotaExceededException.SCOPE_USER, thrown.getScope());
        verify(store).delete("ref-1", "gc-1");
        assertNull(gc.getAttachments());
    }

    @Test
    void materialize_clientSuppliedStorageRef_isRefused() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        var gc = gc("gc-1");
        gc.setUserId("mallory");

        // A storageRef naming someone else's blob, with no server-side source: passed
        // through, grantAndInjectAttachments would have granted every member access.
        binder.materializeAttachments(gc, List.of(new Attachment("application/pdf", "victim.pdf", 10, "victims-ref")));

        assertNull(gc.getAttachments());
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    void materialize_storageRefFromTrustedSource_thatCanReadIt_passesAndIsGrantedToTheChild() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.getMetadata("parent-ref", "parent-gc"))
                .thenReturn(new IAttachmentStore.Attachment("parent-ref", "doc.pdf", "application/pdf", 10, "parent-gc"));
        var child = gc("child-gc");

        binder.materializeAttachments(child, List.of(new Attachment("application/pdf", "doc.pdf", 10, "parent-ref")), "parent-gc");

        assertEquals(1, child.getAttachments().size());
        assertEquals("parent-ref", child.getAttachments().get(0).getStorageRef());
        verify(store).grantAccess("parent-ref", "child-gc");
    }

    @Test
    void materialize_storageRefTheSourceCannotRead_isRefused() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.getMetadata("foreign-ref", "parent-gc"))
                .thenThrow(new IAttachmentStore.AttachmentAccessDeniedException("not owner, no grant"));
        var child = gc("child-gc");

        binder.materializeAttachments(child, List.of(new Attachment("application/pdf", "x.pdf", 10, "foreign-ref")), "parent-gc");

        assertNull(child.getAttachments());
        verify(store, never()).grantAccess(any(), any());
    }

    private static Attachment inline(String fileName) {
        var a = new Attachment();
        a.setMimeType("image/png");
        a.setFileName(fileName);
        a.setBase64Data(Base64.getEncoder().encodeToString("png".getBytes()));
        return a;
    }

    @Test
    void materialize_url_passesThrough() throws Exception {
        var binder = new GroupAttachmentBinder(mock(IAttachmentStore.class), DEFAULT_TENANT);
        var url = new Attachment();
        url.setMimeType("image/png");
        url.setUrl("https://example.com/y.png");
        var gc = gc("gc-1");

        binder.materializeAttachments(gc, List.of(url));

        assertEquals("https://example.com/y.png", gc.getAttachments().get(0).getUrl());
    }

    @Test
    void materialize_noStore_dropsInlineButKeepsUrl() throws Exception {
        var binder = new GroupAttachmentBinder(null, DEFAULT_TENANT);
        var inline = new Attachment();
        inline.setBase64Data("x");
        var url = new Attachment();
        url.setMimeType("image/png");
        url.setUrl("https://example.com/y.png");
        var gc = gc("gc-1");

        binder.materializeAttachments(gc, List.of(inline, url));

        // inline base64 dropped (no store), url kept (no store needed)
        assertEquals(1, gc.getAttachments().size());
        assertEquals("https://example.com/y.png", gc.getAttachments().get(0).getUrl());
    }

    @Test
    void materialize_nullOrEmpty_noop() throws Exception {
        var binder = new GroupAttachmentBinder(mock(IAttachmentStore.class), DEFAULT_TENANT);
        var gc = gc("gc-1");
        binder.materializeAttachments(gc, null);
        binder.materializeAttachments(gc, List.of());
        assertNull(gc.getAttachments());
    }

    @Test
    void grantAndInject_storedRef_grantsAndInjects() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        var gc = gc("gc-1");
        gc.setAttachments(List.of(new Attachment("application/pdf", "doc.pdf", 10, "ref-1")));
        Map<String, Context> context = new LinkedHashMap<>();

        binder.grantAndInjectAttachments(gc, "member-conv", context);

        verify(store).grantAccess("ref-1", "member-conv");
        assertTrue(context.containsKey("attachment_0"));
        var value = (Map<?, ?>) context.get("attachment_0").getValue();
        assertEquals("ref-1", value.get("storageRef"));
        assertEquals("doc.pdf", value.get("fileName"));
    }

    @Test
    void grantAndInject_url_injectsWithoutGrant() {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        var gc = gc("gc-1");
        var url = new Attachment();
        url.setMimeType("image/png");
        url.setUrl("https://example.com/y.png");
        gc.setAttachments(List.of(url));
        Map<String, Context> context = new LinkedHashMap<>();

        binder.grantAndInjectAttachments(gc, "member-conv", context);

        verifyNoInteractions(store);
        var value = (Map<?, ?>) context.get("attachment_0").getValue();
        assertEquals("https://example.com/y.png", value.get("url"));
    }

    @Test
    void grantAndInject_grantFailure_skipsEntry() throws Exception {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        doThrow(new IAttachmentStore.AttachmentStoreException("nope")).when(store).grantAccess(any(), any());
        var gc = gc("gc-1");
        gc.setAttachments(List.of(new Attachment("application/pdf", "d.pdf", 1, "ref-1")));
        Map<String, Context> context = new LinkedHashMap<>();

        binder.grantAndInjectAttachments(gc, "m", context);
        assertFalse(context.containsKey("attachment_0"));
    }

    @Test
    void grantAndInject_noAttachments_noop() {
        var binder = new GroupAttachmentBinder(mock(IAttachmentStore.class), DEFAULT_TENANT);
        Map<String, Context> context = new LinkedHashMap<>();
        binder.grantAndInjectAttachments(gc("gc-1"), "m", context);
        assertTrue(context.isEmpty());
    }

    // rehydrateAttachmentsFromStore — recovers the transient attachments list
    // after a HITL resume reloads the GroupConversation (attachments are
    // @JsonIgnore transient, so a reloaded GC has none).

    @Test
    void rehydrate_nullAttachments_rebuildsFromStore() {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.listByConversation("gc-1")).thenReturn(
                List.of(new IAttachmentStore.Attachment("ref-1", "doc.pdf", "application/pdf", 10, "gc-1")));
        var gc = gc("gc-1");

        binder.rehydrateAttachmentsFromStore(gc);

        assertEquals(1, gc.getAttachments().size());
        assertEquals("ref-1", gc.getAttachments().get(0).getStorageRef());
        assertEquals("doc.pdf", gc.getAttachments().get(0).getFileName());
        assertEquals("application/pdf", gc.getAttachments().get(0).getMimeType());
        assertEquals(10L, gc.getAttachments().get(0).getSizeBytes());
    }

    @Test
    void rehydrate_attachmentsAlreadyPresent_noop() {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        var gc = gc("gc-1");
        gc.setAttachments(List.of(new Attachment("image/png", "keep.png", 5, "ref-keep")));

        binder.rehydrateAttachmentsFromStore(gc);

        // fresh discussion already has its list — the store must not be consulted
        verifyNoInteractions(store);
        assertEquals(1, gc.getAttachments().size());
        assertEquals("ref-keep", gc.getAttachments().get(0).getStorageRef());
    }

    @Test
    void rehydrate_emptyStore_leavesAttachmentsNull() {
        var store = mock(IAttachmentStore.class);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        when(store.listByConversation("gc-1")).thenReturn(List.of());

        var gc = gc("gc-1");
        binder.rehydrateAttachmentsFromStore(gc);

        assertNull(gc.getAttachments());
    }

    @Test
    void rehydrate_noStore_noop() {
        var binder = new GroupAttachmentBinder(null, DEFAULT_TENANT);
        var gc = gc("gc-1");
        binder.rehydrateAttachmentsFromStore(gc);
        assertNull(gc.getAttachments());
    }

    // =================================================================
    // WP 3.1 — a task turn's file parts
    // =================================================================

    private static final String GC_ID = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String MEMBER_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String PDF_REF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String OTHER_REF = "6560a1b2c3d4e5f6a7b8c9d1";
    private static final String FOREIGN_REF = "6560a1b2c3d4e5f6a7b8c9d4";
    private static final String STRANGER = "64b7f0c2a1d3e4f5a6b7c8db";

    private GroupConversation gcWithTwoFiles(byte[] pdf) {
        var gc = gc(GC_ID);
        gc.setAttachments(List.of(new Attachment("application/pdf", "report.pdf", pdf.length, PDF_REF),
                new Attachment("application/pdf", "appendix.pdf", pdf.length, OTHER_REF)));
        return gc;
    }

    @Test
    void taskParts_injectOnlyThoseParts_withTheirPages_andGrantTheMember() throws Exception {
        byte[] pdf = PdfFixtures.chapters(3, 4, 5);
        var store = new InMemoryAttachmentStore().put(PDF_REF, "report.pdf", "application/pdf", pdf, GC_ID)
                .put(OTHER_REF, "appendix.pdf", "application/pdf", pdf, GC_ID);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        var gc = gcWithTwoFiles(pdf);
        Map<String, Context> context = new LinkedHashMap<>();

        binder.grantAndInjectAttachments(gc, MEMBER_CONV, context,
                List.of(new AttachmentSelector(PDF_REF, "4-7", "u2", "0123456789abcdef")));

        assertEquals(List.of("attachment_0"), List.copyOf(context.keySet()), "only the task's part, not the discussion's two files");
        @SuppressWarnings("unchecked")
        var value = (Map<String, Object>) context.get("attachment_0").getValue();
        assertEquals(PDF_REF, value.get("storageRef"));
        assertEquals("report.pdf", value.get("fileName"));
        assertEquals("4-7", value.get(AttachmentContextExtractor.FIELD_PAGES));
        assertEquals("u2", value.get(AttachmentContextExtractor.FIELD_UNIT));
        assertEquals("0123456789abcdef", value.get(AttachmentContextExtractor.FIELD_SPLIT));
        assertTrue(store.isGranted(PDF_REF, MEMBER_CONV));
        assertFalse(store.isGranted(OTHER_REF, MEMBER_CONV), "the discussion's other file is not granted on a task turn");
    }

    /**
     * The member's own agent cuts the same file differently: the task's pages still
     * reach it, because the pages travel and are authoritative.
     */
    @Test
    void taskParts_aMemberWithADifferentSplit_stillReceivesTheTasksPages() throws Exception {
        byte[] pdf = PdfFixtures.chapters(3, 4, 5);
        var store = new InMemoryAttachmentStore().put(PDF_REF, "report.pdf", "application/pdf", pdf, GC_ID);
        var structure = new DocumentStructureService(store, new PdfStructureExtractor(), DocumentSettings.none());
        // The task's part, resolved under the group's split.
        var gc = gc(GC_ID);
        gc.setAttachments(List.of(new Attachment("application/pdf", "report.pdf", pdf.length, PDF_REF)));
        AttachmentSelector part = structure.resolve(PDF_REF, GC_ID, "u2", null, structure.deploymentSplit());
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        Map<String, Context> context = new LinkedHashMap<>();
        binder.grantAndInjectAttachments(gc, MEMBER_CONV, context, List.of(part));

        // The member's turn intake, under its own split: two-page windows, in which
        // "u2" would be pages 3-4.
        var membersSplit = new SplitConfig(SplitStrategy.PAGES, 2, 12_000, 0, 60);
        var received = AttachmentContextExtractor.resolveAndGuard(AttachmentContextExtractor.extractAttachments(context), store,
                MEMBER_CONV, 5, structure.partResolver(membersSplit));

        assertTrue(received.errors().isEmpty(), received.errors().toString());
        assertEquals(1, received.attachments().size());
        assertEquals("4-7", received.attachments().getFirst().getMetadata().get(AttachmentSelector.META_PAGES));
    }

    @Test
    void taskParts_aFileTheDiscussionCannotRead_isNeitherGrantedNorInjected() throws Exception {
        byte[] pdf = PdfFixtures.chapters(3, 4, 5);
        var store = new InMemoryAttachmentStore().put(FOREIGN_REF, "other.pdf", "application/pdf", pdf, STRANGER);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        var gc = gc(GC_ID);
        Map<String, Context> context = new LinkedHashMap<>();

        int missing = binder.grantAndInjectAttachments(gc, MEMBER_CONV, context,
                List.of(new AttachmentSelector(FOREIGN_REF, "1-3", null, null)));

        assertEquals(1, missing, "the caller must learn the part was left out");
        assertTrue(context.isEmpty());
        assertFalse(store.isGranted(FOREIGN_REF, MEMBER_CONV));
    }

    @Test
    void taskParts_aFailedGrant_leavesThePartOut() throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.getMetadata(PDF_REF, GC_ID)).thenReturn(new IAttachmentStore.Attachment(PDF_REF, "report.pdf", "application/pdf", 1, GC_ID));
        doThrow(new IAttachmentStore.AttachmentStoreException("nope")).when(store).grantAccess(PDF_REF, MEMBER_CONV);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        Map<String, Context> context = new LinkedHashMap<>();

        int missing = binder.grantAndInjectAttachments(gc(GC_ID), MEMBER_CONV, context,
                List.of(new AttachmentSelector(PDF_REF, "1-3", null, null)));

        assertEquals(1, missing);
        assertTrue(context.isEmpty());
    }

    @Test
    void taskParts_oneOfTwoPartsFailing_isReported_soTheTaskDoesNotRunOnASubset() throws Exception {
        byte[] pdf = PdfFixtures.chapters(3, 4, 5);
        var store = new InMemoryAttachmentStore().put(PDF_REF, "report.pdf", "application/pdf", pdf, GC_ID)
                .put(FOREIGN_REF, "other.pdf", "application/pdf", pdf, STRANGER);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);
        Map<String, Context> context = new LinkedHashMap<>();

        int missing = binder.grantAndInjectAttachments(gcWithTwoFiles(pdf), MEMBER_CONV, context,
                List.of(new AttachmentSelector(PDF_REF, "1-3", null, null), new AttachmentSelector(FOREIGN_REF, "1-3", null, null)));

        assertEquals(1, missing);
        assertEquals(1, context.size());
    }

    @Test
    void taskParts_everyPartDelivered_reportsNothingMissing() throws Exception {
        byte[] pdf = PdfFixtures.chapters(3, 4, 5);
        var store = new InMemoryAttachmentStore().put(PDF_REF, "report.pdf", "application/pdf", pdf, GC_ID);
        var binder = new GroupAttachmentBinder(store, DEFAULT_TENANT);

        assertEquals(0, binder.grantAndInjectAttachments(gcWithTwoFiles(pdf), MEMBER_CONV, new LinkedHashMap<>(),
                List.of(new AttachmentSelector(PDF_REF, "1-3", null, null))));
    }

    @Test
    void taskParts_noneOrNoStore_injectNothing() {
        var store = mock(IAttachmentStore.class);
        Map<String, Context> context = new LinkedHashMap<>();
        var gc = gc(GC_ID);
        gc.setAttachments(List.of(new Attachment("application/pdf", "report.pdf", 1, PDF_REF)));

        new GroupAttachmentBinder(store, DEFAULT_TENANT).grantAndInjectAttachments(gc, MEMBER_CONV, context, List.of());
        assertEquals(1, new GroupAttachmentBinder(null, DEFAULT_TENANT).grantAndInjectAttachments(gc, MEMBER_CONV, context,
                List.of(new AttachmentSelector(PDF_REF, "1-3", null, null))));

        assertTrue(context.isEmpty());
        verifyNoInteractions(store);
    }
}
