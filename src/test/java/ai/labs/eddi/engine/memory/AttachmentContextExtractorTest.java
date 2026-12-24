/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.MongoTimeoutException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Unit tests for {@link AttachmentContextExtractor}.
 */
class AttachmentContextExtractorTest {

    // ==================== URL References ====================

    @Nested
    class UrlReferences {

        @Test
        void shouldExtractUrlAttachment() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of(
                    "mimeType", "image/png",
                    "url", "https://example.com/image.png",
                    "fileName", "image.png")));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);

            assertEquals(1, result.size());
            Attachment att = result.get(0);
            assertEquals("image/png", att.getMimeType());
            assertEquals("https://example.com/image.png", att.getUrl());
            assertEquals("image.png", att.getFileName());
            assertNull(att.getBase64Data());
            assertEquals(Attachment.ContentSource.URL, att.getContentSource());
        }

        @Test
        void shouldExtractMultipleAttachments() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of(
                    "mimeType", "image/png", "url", "https://example.com/1.png")));
            contexts.put("attachment_1", createContext(Map.of(
                    "mimeType", "image/jpeg", "url", "https://example.com/2.jpg")));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);

            assertEquals(2, result.size());
        }
    }

    // ==================== Base64 Inline ====================

    @Nested
    class Base64Inline {

        @Test
        void shouldExtractBase64Attachment() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of(
                    "mimeType", "image/png",
                    "data", "iVBORw0KGgo=",
                    "fileName", "icon.png")));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);

            assertEquals(1, result.size());
            Attachment att = result.get(0);
            assertEquals("image/png", att.getMimeType());
            assertEquals("iVBORw0KGgo=", att.getBase64Data());
            assertEquals("icon.png", att.getFileName());
            assertNull(att.getUrl());
            assertEquals(Attachment.ContentSource.BASE64, att.getContentSource());
            assertTrue(att.getSizeBytes() > 0, "Size should be estimated from base64 length");
        }
    }

    // ==================== Edge Cases ====================

    @Nested
    class EdgeCases {

        @Test
        void shouldReturnEmptyListForNullContexts() {
            List<Attachment> result = AttachmentContextExtractor.extractAttachments(null);
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldReturnEmptyListForEmptyContexts() {
            List<Attachment> result = AttachmentContextExtractor.extractAttachments(Map.of());
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldIgnoreNonAttachmentContextKeys() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("language", createContext("en"));
            contexts.put("userId", createContext("user123"));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldSkipAttachmentWithoutMimeType() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of(
                    "url", "https://example.com/file")));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldSkipAttachmentWithoutUrlOrData() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of(
                    "mimeType", "image/png",
                    "fileName", "orphan.png")));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldSkipNonMapContextValues() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext("not a map"));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldSkipNullContextValue() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", new Context());

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);
            assertTrue(result.isEmpty());
        }

        @Test
        void shouldPreferUrlOverBase64() {
            Map<String, Object> attachMap = new HashMap<>();
            attachMap.put("mimeType", "image/png");
            attachMap.put("url", "https://example.com/image.png");
            attachMap.put("data", "base64garbage");

            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(attachMap));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);

            assertEquals(1, result.size());
            assertEquals("https://example.com/image.png", result.get(0).getUrl());
            // Base64 should not be set when URL is present
            assertNull(result.get(0).getBase64Data());
        }
    }

    // ==================== Stored References ====================

    @Nested
    class StoredReferences {

        @Test
        void shouldExtractStorageRefAttachment() {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of(
                    "storageRef", "abc-123",
                    "fileName", "report.pdf")));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);

            assertEquals(1, result.size());
            Attachment att = result.get(0);
            assertEquals("abc-123", att.getStorageRef());
            assertEquals("report.pdf", att.getFileName());
            assertEquals(Attachment.ContentSource.STORED, att.getContentSource());
            // client MIME is never trusted for stored refs — resolved from store later
            assertNull(att.getMimeType());
        }

        @Test
        void shouldPreferStorageRefOverUrlAndData() {
            Map<String, Object> map = new HashMap<>();
            map.put("storageRef", "ref-1");
            map.put("url", "https://example.com/x.png");
            map.put("data", "base64garbage");
            map.put("mimeType", "image/png");
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(map));

            List<Attachment> result = AttachmentContextExtractor.extractAttachments(contexts);

            assertEquals(1, result.size());
            assertEquals(Attachment.ContentSource.STORED, result.get(0).getContentSource());
            assertEquals("ref-1", result.get(0).getStorageRef());
            assertNull(result.get(0).getUrl());
            assertNull(result.get(0).getBase64Data());
        }
    }

    // ==================== resolveAndGuard ====================

    @Nested
    class ResolveAndGuard {

        @Test
        void shouldResolveStoredMetadataFromStore() throws Exception {
            var stored = new Attachment();
            stored.setStorageRef("ref-1");
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata("ref-1", "conv-1")).thenReturn(
                    new IAttachmentStore.Attachment("ref-1", "doc.pdf", "application/pdf", 2048, "conv-1"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(stored), store, "conv-1", 5);

            assertTrue(result.errors().isEmpty());
            assertEquals(1, result.attachments().size());
            Attachment resolved = result.attachments().get(0);
            assertEquals("application/pdf", resolved.getMimeType());
            assertEquals("doc.pdf", resolved.getFileName());
            assertEquals(2048, resolved.getSizeBytes());
        }

        private static IAttachmentStore storeHolding(String ref, String root, boolean view) throws Exception {
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq(ref), any())).thenReturn(new IAttachmentStore.Attachment(ref, "doc.pdf", "application/pdf", 10, "conv-1"));
            when(store.rootOf(eq(ref), any())).thenReturn(root);
            when(store.getDerivation(eq(ref), any()))
                    .thenReturn(view ? Optional.of(new Derivation(root, null, Derivation.Kind.TEXT_PART, "u1", null, null)) : Optional.empty());
            return store;
        }

        private static Attachment storedRef(String ref) {
            var stored = new Attachment();
            stored.setStorageRef(ref);
            return stored;
        }

        @Test
        void recordsTheRootTheStoreNamesForAView() throws Exception {
            var result = AttachmentContextExtractor.resolveAndGuard(List.of(storedRef("ref-slice")), storeHolding("ref-slice", "ref-root", true),
                    "conv-1", 5);

            Map<String, String> metadata = result.attachments().get(0).getMetadata();
            assertEquals("ref-root", metadata.get(AttachmentSelector.META_STORE_ROOT));
            assertEquals("true", metadata.get(AttachmentSelector.META_STORE_VIEW));
        }

        @Test
        void recordsTheStoresSpellingOfARoot() throws Exception {
            var result = AttachmentContextExtractor.resolveAndGuard(List.of(storedRef("REF-A")), storeHolding("REF-A", "ref-a", false), "conv-1", 5);

            Map<String, String> metadata = result.attachments().get(0).getMetadata();
            assertEquals("ref-a", metadata.get(AttachmentSelector.META_STORE_ROOT));
            assertNull(metadata.get(AttachmentSelector.META_STORE_VIEW));
        }

        @Test
        void aLineageTheClientSendsIsIgnored() throws Exception {
            Map<String, Context> contexts = new HashMap<>();
            contexts.put("attachment_0", createContext(Map.of("storageRef", "ref-slice", AttachmentSelector.META_STORE_ROOT, "ref-other",
                    AttachmentSelector.META_STORE_VIEW, "true",
                    "metadata", Map.of(AttachmentSelector.META_STORE_ROOT, "ref-other", AttachmentSelector.META_STORE_VIEW, "true"))));

            var parsed = AttachmentContextExtractor.extractAttachments(contexts);
            var result = AttachmentContextExtractor.resolveAndGuard(parsed, storeHolding("ref-slice", "ref-root", false), "conv-1", 5);

            Map<String, String> metadata = result.attachments().get(0).getMetadata();
            assertEquals("ref-root", metadata.get(AttachmentSelector.META_STORE_ROOT), "the store's answer, not the client's");
            assertNull(metadata.get(AttachmentSelector.META_STORE_VIEW));
        }

        @Test
        void aRecordAlreadyOnTheAttachmentIsReplacedByTheStoresAnswer() throws Exception {
            Attachment stored = storedRef("ref-slice");
            stored.setMetadata(new HashMap<>(Map.of(AttachmentSelector.META_STORE_ROOT, "ref-other", AttachmentSelector.META_STORE_VIEW, "true")));
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq("ref-slice"), any()))
                    .thenReturn(new IAttachmentStore.Attachment("ref-slice", "doc.pdf", "application/pdf", 10, "conv-1"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(stored), store, "conv-1", 5);

            Map<String, String> metadata = result.attachments().get(0).getMetadata();
            assertNull(metadata.get(AttachmentSelector.META_STORE_ROOT), "a store that names no root records none");
            assertNull(metadata.get(AttachmentSelector.META_STORE_VIEW));
        }

        @Test
        void aStoreThatCannotNameTheLineageKeepsTheAttachmentWithoutARecord() throws Exception {
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq("ref-1"), any()))
                    .thenReturn(new IAttachmentStore.Attachment("ref-1", "doc.pdf", "application/pdf", 10, "conv-1"));
            when(store.rootOf(eq("ref-1"), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(storedRef("ref-1")), store, "conv-1", 5);

            assertTrue(result.errors().isEmpty());
            assertEquals(1, result.attachments().size(), "dropped, a refused turn would have nothing to withhold it by");
            assertNull(AttachmentContextExtractor.recordedIdentity(result.attachments().get(0)));
        }

        @Test
        void aDerivationReadThatFailsRecordsNoRootEither() throws Exception {
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq("ref-slice"), any()))
                    .thenReturn(new IAttachmentStore.Attachment("ref-slice", "doc.pdf", "application/pdf", 10, "conv-1"));
            when(store.rootOf(eq("ref-slice"), any())).thenReturn("ref-root");
            when(store.getDerivation(eq("ref-slice"), any())).thenThrow(new IllegalStateException("down"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(storedRef("ref-slice")), store, "conv-1", 5);

            assertEquals(1, result.attachments().size());
            assertNull(AttachmentContextExtractor.recordedIdentity(result.attachments().get(0)),
                    "a root without the view flag would withhold the slice as if it were the root");
        }

        @Test
        void aBlobGoneBetweenTheTwoReadsIsStillRefused() throws Exception {
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq("ref-1"), any()))
                    .thenReturn(new IAttachmentStore.Attachment("ref-1", "doc.pdf", "application/pdf", 10, "conv-1"));
            when(store.rootOf(eq("ref-1"), any())).thenThrow(new IAttachmentStore.AttachmentNotFoundException("ref-1"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(storedRef("ref-1")), store, "conv-1", 5);

            assertTrue(result.attachments().isEmpty());
            assertEquals(1, result.errors().size());
        }

        @Test
        void aFileTakenInWhileTheLineageReadFailedIsWithheldOnceTheStoreAnswers() throws Exception {
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq("ref-slice"), any()))
                    .thenReturn(new IAttachmentStore.Attachment("ref-slice", "doc.pdf", "application/pdf", 10, "conv-1"));
            when(store.rootOf(eq("ref-slice"), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down")).thenReturn("ref-root");
            when(store.getDerivation(eq("ref-slice"), any()))
                    .thenReturn(Optional.of(new Derivation("ref-root", null, Derivation.Kind.TEXT_PART, "u1", null, null)));

            var taken = AttachmentContextExtractor.resolveAndGuard(List.of(storedRef("ref-slice")), store, "conv-1", 5).attachments();
            IConversationMemory memory = AttachmentsFromPreviousTurns.memoryWithSteps(List.<Object>copyOf(taken));
            when(memory.getConversationId()).thenReturn("conv-1");
            AttachmentsFromPreviousTurns.withhold(memory, 0);

            assertEquals(Set.of("ref-slice", "ref-root"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
        }

        @Test
        void shouldKeepClientFileNameHint() throws Exception {
            var stored = new Attachment();
            stored.setStorageRef("ref-1");
            stored.setFileName("client-name.pdf");
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(eq("ref-1"), any())).thenReturn(
                    new IAttachmentStore.Attachment("ref-1", "server-name.pdf", "application/pdf", 10, "conv-1"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(stored), store, "conv-1", 5);

            assertEquals("client-name.pdf", result.attachments().get(0).getFileName());
        }

        @Test
        void shouldRecordErrorWhenNoStoreConfigured() {
            var stored = new Attachment();
            stored.setStorageRef("ref-1");

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(stored), null, "conv-1", 5);

            assertTrue(result.attachments().isEmpty());
            assertEquals(1, result.errors().size());
            assertTrue(result.errors().get(0).contains("no attachment store"));
        }

        @Test
        void aStoreThatIsAwayIsNotAMissingFile() throws Exception {
            var stored = new Attachment();
            stored.setStorageRef("ref-1");
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(any(), any())).thenThrow(new MongoTimeoutException("db:27017"))
                    .thenThrow(new IAttachmentStore.AttachmentNotFoundException("not found"))
                    .thenThrow(new IAttachmentStore.AttachmentAccessDeniedException("another conversation's"));
            assertEquals(List.of("Stored attachment 'ref-1' could not be resolved: the file cannot be read at the moment; try again later."),
                    AttachmentContextExtractor.resolveAndGuard(List.of(stored), store, "conv-1", 5).errors());
            for (int i = 0; i < 2; i++) {
                assertEquals(List.of("Stored attachment 'ref-1' could not be resolved: it does not exist or is not part of this conversation."),
                        AttachmentContextExtractor.resolveAndGuard(List.of(stored), store, "conv-1", 5).errors());
            }
        }

        @Test
        void shouldRecordErrorWhenResolutionFails() throws Exception {
            var stored = new Attachment();
            stored.setStorageRef("bad-ref");
            var store = mock(IAttachmentStore.class);
            when(store.getMetadata(any(), any()))
                    .thenThrow(new IAttachmentStore.AttachmentStoreException("Attachment not found: bad-ref"));

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(stored), store, "conv-1", 5);

            assertTrue(result.attachments().isEmpty());
            assertEquals(1, result.errors().size());
            assertTrue(result.errors().get(0).contains("could not be resolved"));
        }

        /**
         * The note is conversation data a caller can read back (attachments:errors), so
         * it must not tell "missing" from "another conversation's".
         */
        @Test
        void missingAndForeignAttachmentsReadTheSame() throws Exception {
            var stored = new Attachment();
            stored.setStorageRef("ref-1");
            var missing = mock(IAttachmentStore.class);
            when(missing.getMetadata(any(), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("Attachment not found: ref-1"));
            var foreign = mock(IAttachmentStore.class);
            when(foreign.getMetadata(any(), any()))
                    .thenThrow(new IAttachmentStore.AttachmentStoreException("Cross-conversation access denied: requested from 'conv-1'"));

            String missingNote = AttachmentContextExtractor.resolveAndGuard(List.of(stored), missing, "conv-1", 5).errors().getFirst();
            String foreignNote = AttachmentContextExtractor.resolveAndGuard(List.of(stored), foreign, "conv-1", 5).errors().getFirst();

            assertEquals(missingNote, foreignNote);
            assertFalse(foreignNote.contains("denied") || foreignNote.contains("not found"), foreignNote);
        }

        @Test
        void shouldPassThroughUrlAndBase64Unchanged() {
            var url = new Attachment();
            url.setMimeType("image/png");
            url.setUrl("https://example.com/x.png");
            var b64 = new Attachment();
            b64.setMimeType("image/png");
            b64.setBase64Data("iVBOR");

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(url, b64), null, "conv-1", 5);

            assertTrue(result.errors().isEmpty());
            assertEquals(2, result.attachments().size());
        }

        @Test
        void shouldEnforcePerTurnCap() {
            var a = urlAttachment();
            var b = urlAttachment();
            var c = urlAttachment();

            var result = AttachmentContextExtractor.resolveAndGuard(List.of(a, b, c), null, "conv-1", 2);

            assertEquals(2, result.attachments().size());
            assertEquals(1, result.errors().size());
            assertTrue(result.errors().get(0).contains("per-turn limit"));
        }

        @Test
        void shouldTreatNonPositiveCapAsUnlimited() {
            var list = List.of(urlAttachment(), urlAttachment(), urlAttachment());
            var result = AttachmentContextExtractor.resolveAndGuard(list, null, "conv-1", 0);
            assertEquals(3, result.attachments().size());
            assertTrue(result.errors().isEmpty());
        }

        private Attachment urlAttachment() {
            var a = new Attachment();
            a.setMimeType("image/png");
            a.setUrl("https://example.com/x.png");
            return a;
        }
    }

    // ==================== Payload Scrubbing (persistence) ====================

    @Nested
    class ScrubInlinePayload {

        @Test
        void shouldRemoveBase64DataFromAttachmentContext() {
            Map<String, Object> attachMap = new HashMap<>();
            attachMap.put("mimeType", "image/png");
            attachMap.put("fileName", "icon.png");
            attachMap.put("data", "iVBORw0KGgoAAAANSUhEUgAA");
            Context original = createContext(attachMap);

            Context scrubbed = AttachmentContextExtractor.scrubInlinePayload("attachment_0", original);

            assertNotSame(original, scrubbed, "a scrubbed copy must be returned, not the original");
            @SuppressWarnings("unchecked")
            Map<Object, Object> value = (Map<Object, Object>) scrubbed.getValue();
            assertFalse(value.containsKey("data"), "base64 data must be scrubbed from the persisted copy");
            assertEquals("image/png", value.get("mimeType"), "metadata must be preserved");
            assertEquals("icon.png", value.get("fileName"), "metadata must be preserved");
            assertEquals(original.getType(), scrubbed.getType(), "context type must be preserved");
        }

        @Test
        void shouldNotMutateOriginalContext() {
            Map<String, Object> attachMap = new HashMap<>();
            attachMap.put("mimeType", "image/png");
            attachMap.put("data", "iVBORw0KGgo=");
            Context original = createContext(attachMap);

            AttachmentContextExtractor.scrubInlinePayload("attachment_0", original);

            @SuppressWarnings("unchecked")
            Map<Object, Object> originalValue = (Map<Object, Object>) original.getValue();
            assertTrue(originalValue.containsKey("data"),
                    "original context must keep its payload so the live turn can forward it");
            assertEquals("iVBORw0KGgo=", originalValue.get("data"));
        }

        @Test
        void shouldReturnSameInstanceForUrlAttachment() {
            Context original = createContext(Map.of(
                    "mimeType", "image/png", "url", "https://example.com/x.png"));

            Context result = AttachmentContextExtractor.scrubInlinePayload("attachment_0", original);

            assertSame(original, result, "url-only attachments carry no payload — return unchanged");
        }

        @Test
        void shouldReturnSameInstanceForNonAttachmentKey() {
            Context original = createContext(Map.of("data", "somevalue"));

            Context result = AttachmentContextExtractor.scrubInlinePayload("language", original);

            assertSame(original, result, "non-attachment contexts must never be scrubbed");
        }

        @Test
        void shouldHandleNullContext() {
            assertNull(AttachmentContextExtractor.scrubInlinePayload("attachment_0", null));
        }

        @Test
        void shouldHandleNullKey() {
            Context original = createContext(Map.of("data", "x"));
            assertSame(original, AttachmentContextExtractor.scrubInlinePayload(null, original));
        }

        @Test
        void shouldReturnUnchangedWhenValueNotAMap() {
            Context original = createContext("not a map");
            assertSame(original, AttachmentContextExtractor.scrubInlinePayload("attachment_0", original));
        }
    }

    // ==================== Earlier-turn lookup ====================

    /**
     * {@link AttachmentContextExtractor#attachmentsFromPreviousTurns} is what keeps
     * an uploaded file reachable after the turn it arrived on — both for the
     * reminder note on the outgoing message and for offering the readAttachment
     * tool at all.
     */
    @Nested
    class AttachmentsFromPreviousTurns {

        @Test
        void shouldReturnEmptyForNullMemory() {
            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(null).isEmpty());
        }

        @Test
        void shouldReturnEmptyWhenThereAreNoPreviousSteps() {
            IConversationMemory memory = mock(IConversationMemory.class);
            when(memory.getPreviousSteps()).thenReturn(null);
            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty());

            IConversationMemory.IConversationStepStack empty = mock(IConversationMemory.IConversationStepStack.class);
            when(empty.size()).thenReturn(0);
            when(memory.getPreviousSteps()).thenReturn(empty);
            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty());
        }

        @Test
        void shouldReturnEmptyWhenNoPreviousStepCarriedAttachments() {
            IConversationMemory memory = memoryWithSteps(List.of(), List.of());
            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty());
        }

        @Test
        void shouldCollectAttachmentsAcrossSteps() {
            Attachment pdf = stored("ref-pdf", "report.pdf");
            Attachment image = stored("ref-img", "chart.png");
            // Step 0 is the most recent previous turn.
            IConversationMemory memory = memoryWithSteps(List.of(image), List.of(pdf));

            List<Attachment> result = AttachmentContextExtractor.attachmentsFromPreviousTurns(memory);

            assertEquals(2, result.size());
            assertEquals("chart.png", result.get(0).getFileName(), "newest turn first");
            assertEquals("report.pdf", result.get(1).getFileName());
        }

        @Test
        void shouldDeduplicateTheSameFileResentAcrossTurns() {
            IConversationMemory memory = memoryWithSteps(
                    List.of(stored("ref-pdf", "report.pdf")),
                    List.of(stored("ref-pdf", "report.pdf")));

            List<Attachment> result = AttachmentContextExtractor.attachmentsFromPreviousTurns(memory);

            assertEquals(1, result.size());
        }

        /**
         * Only blob-backed attachments can be fetched on a later turn. A URL reference
         * is not in the attachment store and an inline base64 payload is never
         * persisted, so surfacing either would advertise a file that readAttachment
         * then fails to fetch.
         */
        @Test
        void shouldOmitAttachmentsThatCannotBeFetchedLater() {
            Attachment byUrl = new Attachment();
            byUrl.setUrl("https://example.com/a.png");
            byUrl.setMimeType("image/png");

            Attachment inline = new Attachment();
            inline.setMimeType("application/pdf");
            inline.setFileName("inline.pdf");
            inline.setBase64Data("JVBERi0=");

            IConversationMemory memory = memoryWithSteps(List.of(byUrl), List.of(inline));

            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty());
        }

        /**
         * The regression that mattered: everything before the current turn has been
         * through the conversation store, where {@code ResultSnapshot#result} is a bare
         * Object — so attachments come back as maps, not Attachments. Both the Mongo
         * and Postgres stores repair only {@code context*} entries on load, so an
         * {@code instanceof Attachment} test alone matched nothing from turn two
         * onwards, which is precisely when this lookup is needed.
         */
        @Test
        void shouldRecoverAttachmentsAfterAConversationStoreRoundTrip() throws Exception {
            ConversationMemory memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
            Attachment pdf = new Attachment("application/pdf", "report.pdf", 1234L, "ref-1");
            memory.getCurrentStep().storeData(
                    new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(pdf)));
            memory.startNextStep(); // the follow-up turn, carrying no file of its own

            // Persist and reload the way both stores do: Jackson to JSON and back
            // into the snapshot, then rebuild the in-memory representation.
            ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
            ConversationMemorySnapshot snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);
            ConversationMemorySnapshot reloaded = mapper.readValue(
                    mapper.writeValueAsString(snapshot), ConversationMemorySnapshot.class);
            IConversationMemory restored = ConversationMemoryUtilities.convertConversationMemorySnapshot(reloaded);

            List<Attachment> result = AttachmentContextExtractor.attachmentsFromPreviousTurns(restored);

            assertEquals(1, result.size(), "an earlier turn's file must survive the store round trip");
            assertEquals("report.pdf", result.get(0).getFileName());
            assertEquals("ref-1", result.get(0).getStorageRef());
            assertEquals("application/pdf", result.get(0).getMimeType());
            assertEquals(1234L, result.get(0).getSizeBytes());
            assertEquals(Attachment.ContentSource.STORED, result.get(0).getContentSource());
        }

        @Test
        void shouldRecoverTheMapFormWrittenBackByTheStore() {
            // The exact shape Jackson hands back for a persisted Attachment.
            Map<String, Object> persisted = new HashMap<>();
            persisted.put("mimeType", "application/pdf");
            persisted.put("fileName", "earlier.pdf");
            persisted.put("storageRef", "ref-9");
            persisted.put("sizeBytes", 42);

            IConversationMemory memory = memoryWithSteps(List.of(persisted));

            List<Attachment> result = AttachmentContextExtractor.attachmentsFromPreviousTurns(memory);

            assertEquals(1, result.size());
            assertEquals("earlier.pdf", result.get(0).getFileName());
            assertEquals(42L, result.get(0).getSizeBytes());
        }

        @Test
        void shouldIgnoreMapsThatAreNotAttachments() {
            IConversationMemory memory = memoryWithSteps(List.of(Map.of("some", "unrelated data")));
            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty());
        }

        @Test
        void shouldDeduplicateAcrossLiveAndPersistedForms() {
            Map<String, Object> persisted = new HashMap<>();
            persisted.put("storageRef", "ref-1");
            persisted.put("fileName", "report.pdf");
            persisted.put("mimeType", "application/pdf");

            IConversationMemory memory = memoryWithSteps(
                    List.of(stored("ref-1", "report.pdf")),
                    List.of(persisted));

            assertEquals(1, AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).size());
        }

        @Test
        void shouldIgnoreNonAttachmentEntries() {
            IConversationMemory memory = memoryWithSteps(List.of("not an attachment", 42));
            assertTrue(AttachmentContextExtractor.attachmentsFromPreviousTurns(memory).isEmpty());
        }

        /**
         * Flags previous step {@code index} (0 = most recent) as withheld by an input
         * guardrail.
         */
        @SuppressWarnings({"unchecked", "rawtypes"})
        private static void withhold(IConversationMemory memory, int index) {
            IData flag = mock(IData.class);
            when(flag.getResult()).thenReturn(Boolean.TRUE);
            IConversationMemory.IConversationStep step = memory.getPreviousSteps().get(index);
            when(step.getAllData(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX)).thenReturn(List.of(flag));
        }

        @Test
        void shouldSkipStepsAnInputGuardrailWithheld() {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-ok", "notes.pdf")), List.of(stored("ref-blocked", "payload.pdf")));
            withhold(memory, 1);

            List<Attachment> result = AttachmentContextExtractor.attachmentsFromPreviousTurns(memory);

            assertEquals(List.of("ref-ok"), result.stream().map(Attachment::getStorageRef).toList());
        }

        @Test
        void withheldStorageRefs_namesOnlyFilesOfWithheldTurns() {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-ok", "notes.pdf")), List.of(stored("ref-blocked", "payload.pdf")));
            withhold(memory, 1);

            assertEquals(Set.of("ref-blocked"), AttachmentContextExtractor.withheldStorageRefs(memory));
        }

        @Test
        void withheldStorageRefs_keepsAFileTheModelWasGivenOnAnEarlierAcceptedTurn() {
            // Index 0 is the most recent step: the accepted turn came first.
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-shared", "report.pdf"), stored("ref-blocked", "payload.pdf")),
                    List.of(stored("ref-shared", "report.pdf")));
            withhold(memory, 0);

            assertEquals(Set.of("ref-blocked"), AttachmentContextExtractor.withheldStorageRefs(memory));
        }

        @Test
        void withheldStorageRefs_aFileWithheldOnItsFirstTurnStaysWithheldWhenALaterTurnNamesItAgain() {
            // Most recent first: an accepted turn that names the file again, whole and
            // as a page range, after the turn that was refused with it.
            IConversationMemory memory = memoryWithSteps(
                    List.of(stored("ref-blocked", "payload.pdf"), part("ref-blocked", "payload.pdf", "3-5")),
                    List.of(stored("ref-blocked", "payload.pdf")));
            withhold(memory, 1);

            assertEquals(Set.of("ref-blocked"), AttachmentContextExtractor.withheldStorageRefs(memory));
        }

        @Test
        void withheldStorageRefs_theCurrentStepNeverReleasesAFile() {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-blocked", "payload.pdf")));
            withhold(memory, 0);
            currentStep(memory, stored("ref-blocked", "payload.pdf"), part("ref-blocked", "payload.pdf", "3-5"), stored("ref-now", "now.pdf"));

            assertEquals(Set.of("ref-blocked"), AttachmentContextExtractor.withheldStorageRefs(memory));
        }

        @Test
        void withheldStorageRefs_currentStepWhenItsInputWasWithheldWithinTheTurn() {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-ok", "notes.pdf")));
            IConversationMemory.IWritableConversationStep current = currentStep(memory, stored("ref-now", "now.pdf"));

            // Redacted only: the flag a redaction sets, and that task's redact record.
            flag(current, "llm-a");
            inputGuardrailRecords(current, Map.of("action", "redact", "taskId", "llm-a"));
            assertEquals(Set.of(), AttachmentContextExtractor.withheldStorageRefs(memory), "the model was given this turn's files");

            // Flagged without having been screened (the task's spend was refused): no
            // record accounts for the flag.
            inputGuardrailRecords(current);
            assertEquals(Set.of("ref-now"), AttachmentContextExtractor.withheldStorageRefs(memory));

            // Another task's redaction does not account for this task's flag.
            inputGuardrailRecords(current, Map.of("action", "redact", "taskId", "llm-b"));
            assertEquals(Set.of("ref-now"), AttachmentContextExtractor.withheldStorageRefs(memory));

            // A task without an id: its flag says "default", its record "".
            flag(current, "default");
            inputGuardrailRecords(current, Map.of("action", "redact", "taskId", ""));
            assertEquals(Set.of(), AttachmentContextExtractor.withheldStorageRefs(memory));

            // A task whose id is empty: its flag ends in nothing, its record says "".
            flag(current, "");
            assertEquals(Set.of(), AttachmentContextExtractor.withheldStorageRefs(memory));

            // Blocked: a later task of the same step must not read or share them.
            inputGuardrailRecords(current, Map.of("action", "block", "taskId", "llm-a"));
            assertEquals(Set.of("ref-now"), AttachmentContextExtractor.withheldStorageRefs(memory));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static IConversationMemory.IWritableConversationStep currentStep(IConversationMemory memory, Attachment... attachments) {
            IConversationMemory.IWritableConversationStep current = mock(IConversationMemory.IWritableConversationStep.class);
            IData files = mock(IData.class);
            when(files.getResult()).thenReturn(List.of(attachments));
            when(current.getData(MemoryKeys.ATTACHMENTS)).thenReturn(files);
            when(memory.getCurrentStep()).thenReturn(current);
            return current;
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static void flag(IConversationMemory.IConversationStep step, String taskId) {
            IData flag = mock(IData.class);
            when(flag.getResult()).thenReturn(Boolean.TRUE);
            when(flag.getKey()).thenReturn(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + taskId);
            when(step.getAllData(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX)).thenReturn(List.of(flag));
        }

        @SafeVarargs
        @SuppressWarnings({"unchecked", "rawtypes"})
        private static void inputGuardrailRecords(IConversationMemory.IConversationStep step, Map<String, String>... records) {
            IData entry = mock(IData.class);
            when(entry.getResult()).thenReturn(List.of(records));
            when(step.getAllData(MemoryKeys.AUDIT_GUARDRAIL_PREFIX + "input:")).thenReturn(records.length == 0 ? List.of() : List.of(entry));
        }

        private static Attachment part(String ref, String fileName, String pages) {
            Attachment att = new Attachment("application/pdf", fileName, 0, ref);
            att.getMetadata().putAll(new AttachmentSelector(ref, pages, null, null).toMetadata());
            return att;
        }

        private static IAttachmentStore storeWhere(Map<String, String> rootOf, Set<String> views) throws Exception {
            IAttachmentStore store = mock(IAttachmentStore.class);
            for (Map.Entry<String, String> entry : rootOf.entrySet()) {
                when(store.rootOf(eq(entry.getKey()), any())).thenReturn(entry.getValue());
                when(store.getDerivation(eq(entry.getKey()), any())).thenReturn(views.contains(entry.getKey())
                        ? Optional.of(new Derivation(entry.getValue(), null, Derivation.Kind.TEXT_PART, "u1", null, null))
                        : Optional.empty());
            }
            return store;
        }

        @Test
        void withheldStorageRefs_aRefusedViewNamedByItsBareReferenceWithholdsItsRoot() throws Exception {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-slice", "slice.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = storeWhere(Map.of("ref-slice", "ref-root"), Set.of("ref-slice"));

            assertEquals(Set.of("ref-slice", "ref-root"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
        }

        @Test
        void withheldStorageRefs_aRefusedViewDoesNotWithholdARootAcceptedBefore() throws Exception {
            // Most recent first: the root was accepted, then a bare view of it refused.
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-slice", "slice.pdf")), List.of(stored("ref-root", "report.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = storeWhere(Map.of("ref-slice", "ref-root", "ref-root", "ref-root"), Set.of("ref-slice"));

            assertEquals(Set.of("ref-slice"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
        }

        @Test
        void withheldStorageRefs_anAcceptedViewDoesNotReleaseItsRoot() throws Exception {
            // Most recent first: a bare view was accepted, then the root refused.
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-root", "report.pdf")), List.of(stored("ref-slice", "slice.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = storeWhere(Map.of("ref-slice", "ref-root", "ref-root", "ref-root"), Set.of("ref-slice"));

            assertEquals(Set.of("ref-root"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
        }

        @Test
        void withheldStorageRefs_aRefusedSpellingWithholdsTheStoresSpellingToo() throws Exception {
            IConversationMemory memory = memoryWithSteps(List.of(stored("REF-A", "a.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = storeWhere(Map.of("REF-A", "ref-a"), Set.of());

            assertEquals(Set.of("REF-A", "ref-a"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
        }

        @Test
        void withheldStorageRefs_aFileAcceptedUnderOneSpellingIsNotWithheldUnderAnother() throws Exception {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-a", "a.pdf")), List.of(stored("REF-A", "a.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = storeWhere(Map.of("REF-A", "ref-a", "ref-a", "ref-a"), Set.of());

            assertTrue(AttachmentContextExtractor.withheldFiles(memory, store).refs().isEmpty());
        }

        private static Attachment taken(String ref, String storeRoot, boolean view) {
            Attachment att = stored(ref, "file.pdf");
            Map<String, String> metadata = new HashMap<>();
            metadata.put(AttachmentSelector.META_STORE_ROOT, storeRoot);
            if (view) {
                metadata.put(AttachmentSelector.META_STORE_VIEW, "true");
            }
            att.setMetadata(metadata);
            return att;
        }

        @Test
        void withheldStorageRefs_aRefusedViewWithholdsTheRootIntakeRecorded_withoutTheStore() {
            IConversationMemory memory = memoryWithSteps(List.of(taken("ref-slice", "ref-root", true)));
            withhold(memory, 0);
            IAttachmentStore store = mock(IAttachmentStore.class);

            assertEquals(Set.of("ref-slice", "ref-root"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
            assertEquals(Set.of("ref-slice", "ref-root"), AttachmentContextExtractor.withheldStorageRefs(memory),
                    "the record is enough: a slice the store no longer holds still withholds its root");
            verifyNoInteractions(store);
        }

        @Test
        void withheldStorageRefs_theRecordedLineageKeepsTheOldestFirstRule() {
            // Most recent first: the root was accepted, then a view of it refused.
            IConversationMemory memory = memoryWithSteps(List.of(taken("ref-slice", "ref-root", true)),
                    List.of(taken("ref-root", "ref-root", false)));
            withhold(memory, 0);

            assertEquals(Set.of("ref-slice"), AttachmentContextExtractor.withheldStorageRefs(memory));
        }

        @Test
        void withheldStorageRefs_theStoreIsNotAskedWhenNoTurnWasRefused() {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-ok", "a.pdf")));
            IAttachmentStore store = mock(IAttachmentStore.class);

            assertTrue(AttachmentContextExtractor.withheldFiles(memory, store).refs().isEmpty());
            verifyNoInteractions(store);
        }

        @Test
        void withheldStorageRefs_aStoreThatFailsLeavesTheRecordedReferences() throws Exception {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-blocked", "payload.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = mock(IAttachmentStore.class);
            when(store.rootOf(any(), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));

            assertEquals(Set.of("ref-blocked"), AttachmentContextExtractor.withheldFiles(memory, store).refs());
        }

        @Test
        void withheldFiles_saysWhenTheStoreCouldNotResolveARefusedReference() throws Exception {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-slice", "slice.pdf")));
            withhold(memory, 0);
            IAttachmentStore down = mock(IAttachmentStore.class);
            when(down.rootOf(any(), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));

            var files = AttachmentContextExtractor.withheldFiles(memory, down);

            assertEquals(Set.of("ref-slice"), files.refs());
            assertTrue(files.unresolved(), "a miss against this set does not clear a file");
        }

        @Test
        void withheldFiles_aFailedLookupOfAnAcceptedFileDoesNotMakeTheSetUnresolved() throws Exception {
            // Most recent first: a refused file the store resolves, after an accepted
            // one it cannot.
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-refused", "b.pdf")), List.of(stored("ref-accepted", "a.pdf")));
            withhold(memory, 0);
            IAttachmentStore store = mock(IAttachmentStore.class);
            when(store.rootOf(eq("ref-refused"), any())).thenReturn("ref-refused");
            when(store.getDerivation(eq("ref-refused"), any())).thenReturn(Optional.empty());
            when(store.rootOf(eq("ref-accepted"), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));

            var files = AttachmentContextExtractor.withheldFiles(memory, store);

            assertEquals(Set.of("ref-refused"), files.refs());
            assertFalse(files.unresolved(), "only a refused reference the store could not resolve counts");
        }

        @Test
        void withheldFiles_aRefusedReferenceAcceptedBeforeStillMakesTheSetUnresolved() throws Exception {
            // Accepted, then refused: its own reference stays clear, and the failed
            // lookup was cached by the accepted step. The root is unknown all the same.
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-slice", "slice.pdf")), List.of(stored("ref-slice", "slice.pdf")));
            withhold(memory, 0);
            IAttachmentStore down = mock(IAttachmentStore.class);
            when(down.rootOf(any(), any())).thenThrow(new IAttachmentStore.AttachmentStoreException("down"));

            var files = AttachmentContextExtractor.withheldFiles(memory, down);

            assertTrue(files.refs().isEmpty());
            assertTrue(files.unresolved());
        }

        @Test
        void withheldFiles_isResolvedWhenTheStoreAnswersOrTheBlobIsGone() throws Exception {
            IConversationMemory memory = memoryWithSteps(List.of(stored("ref-slice", "slice.pdf")), List.of(stored("ref-gone", "old.pdf")));
            withhold(memory, 0);
            withhold(memory, 1);
            IAttachmentStore store = mock(IAttachmentStore.class);
            when(store.rootOf(eq("ref-slice"), any())).thenReturn("ref-root");
            when(store.getDerivation(eq("ref-slice"), any()))
                    .thenReturn(Optional.of(new Derivation("ref-root", null, Derivation.Kind.TEXT_PART, "u1", null, null)));
            when(store.rootOf(eq("ref-gone"), any())).thenThrow(new IAttachmentStore.AttachmentNotFoundException("ref-gone"));

            var files = AttachmentContextExtractor.withheldFiles(memory, store);

            assertEquals(Set.of("ref-slice", "ref-root", "ref-gone"), files.refs());
            assertFalse(files.unresolved());
        }

        @Test
        void withheldStorageRefs_emptyWithoutWithheldTurns() {
            assertTrue(AttachmentContextExtractor.withheldStorageRefs(null).isEmpty());
            assertTrue(AttachmentContextExtractor.withheldStorageRefs(memoryWithSteps(List.of(stored("ref-ok", "a.pdf")))).isEmpty());
        }

        private static Attachment stored(String ref, String fileName) {
            Attachment att = new Attachment();
            att.setStorageRef(ref);
            att.setFileName(fileName);
            att.setMimeType("application/pdf");
            return att;
        }

        /**
         * Build a memory whose previous-step stack yields one step per argument, in the
         * order given (index 0 = most recent, matching the real stack).
         */
        @SafeVarargs
        @SuppressWarnings({"unchecked", "rawtypes"})
        private static IConversationMemory memoryWithSteps(List<Object>... stepAttachments) {
            IConversationMemory memory = mock(IConversationMemory.class);
            IConversationMemory.IConversationStepStack stack = mock(IConversationMemory.IConversationStepStack.class);
            when(stack.size()).thenReturn(stepAttachments.length);

            for (int i = 0; i < stepAttachments.length; i++) {
                IConversationMemory.IConversationStep step = mock(IConversationMemory.IConversationStep.class);
                if (stepAttachments[i].isEmpty()) {
                    when(step.getData(MemoryKeys.ATTACHMENTS)).thenReturn(null);
                } else {
                    IData data = mock(IData.class);
                    when(data.getResult()).thenReturn(stepAttachments[i]);
                    when(step.getData(MemoryKeys.ATTACHMENTS)).thenReturn(data);
                }
                when(stack.get(i)).thenReturn(step);
            }

            when(memory.getPreviousSteps()).thenReturn(stack);
            return memory;
        }
    }

    // ==================== Helpers ====================

    private static Context createContext(Object value) {
        Context ctx = new Context();
        ctx.setType(Context.ContextType.object);
        ctx.setValue(value);
        return ctx;
    }
}
