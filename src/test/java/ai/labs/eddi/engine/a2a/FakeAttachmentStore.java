/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.a2a;

import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.LibraryMeta;
import ai.labs.eddi.engine.attachments.MimeValidator;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.QuotaReservation;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * An attachment store in memory with the rules of the real ones that inbound
 * A2A files depend on: the size limit, the MIME check by signature,
 * owner-or-grant reads, owner-only deletes, and an optional per-user file
 * quota. It holds roots only: inbound A2A files never store derived views, so
 * {@link #storeDerived} is unsupported and every lineage query answers for a
 * root (no derivation, no views, itself as its root, its conversation as
 * owner), after the same read check.
 */
final class FakeAttachmentStore implements IAttachmentStore {

    record Blob(byte[] bytes, String mimeType, String fileName, String conversationId, String userId, Set<String> grants) {
    }

    final Map<String, Blob> blobs = new LinkedHashMap<>();
    private final long maxSizeBytes;
    private int maxPerUser = Integer.MAX_VALUE;
    /** Fail the n-th store call (1-based), 0 for never. */
    private int failOnStoreNumber;
    private boolean failReads;
    private int stores;

    FakeAttachmentStore(long maxSizeBytes) {
        this.maxSizeBytes = maxSizeBytes;
    }

    FakeAttachmentStore maxPerUser(int max) {
        this.maxPerUser = max;
        return this;
    }

    FakeAttachmentStore failOnStore(int number) {
        this.failOnStoreNumber = number;
        return this;
    }

    /** Every {@link #load} fails, as in an outage. */
    FakeAttachmentStore failReads() {
        this.failReads = true;
        return this;
    }

    @Override
    public synchronized Attachment store(byte[] bytes, String declaredMime, String filename, String conversationId, String tenantId,
                                         String userId)
            throws AttachmentStoreException {
        stores++;
        if (stores == failOnStoreNumber) {
            throw new AttachmentStoreException("internal detail: mongodb://secret-host:27017 refused");
        }
        if (bytes == null || bytes.length == 0) {
            throw new AttachmentRejectedException("Attachment data is empty");
        }
        if (bytes.length > maxSizeBytes) {
            throw new AttachmentRejectedException("too large");
        }
        if (!MimeValidator.isCompatibleContent(declaredMime, bytes)) {
            throw new AttachmentRejectedException("MIME type mismatch");
        }
        if (userId != null && blobs.values().stream().filter(b -> userId.equals(b.userId())).count() >= maxPerUser) {
            throw new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_USER, "user quota for " + userId);
        }
        String ref = UUID.randomUUID().toString();
        String mime = MimeValidator.normalize(declaredMime != null ? declaredMime : MimeValidator.detectMime(bytes));
        blobs.put(ref, new Blob(bytes, mime, filename, conversationId, userId, new HashSet<>()));
        return new Attachment(ref, filename, mime, bytes.length, conversationId);
    }

    private Blob readable(String ref, String conversationId) throws AttachmentStoreException {
        Blob blob = blobs.get(ref);
        if (blob == null || !(blob.conversationId().equals(conversationId) || blob.grants().contains(conversationId))) {
            throw new AttachmentNotFoundException("not found");
        }
        return blob;
    }

    @Override
    public synchronized byte[] load(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        if (failReads) {
            throw new AttachmentStoreException("internal detail: mongodb://secret-host:27017 refused");
        }
        return readable(storageRef, requestingConversationId).bytes();
    }

    @Override
    public synchronized Attachment getMetadata(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        Blob blob = readable(storageRef, requestingConversationId);
        return new Attachment(storageRef, blob.fileName(), blob.mimeType(), blob.bytes().length, blob.conversationId());
    }

    @Override
    public void grantAccessIfOwnedBy(String storageRef, String conversationId, String expectedOwnerKey) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized void grantAccess(String storageRef, String conversationId) throws AttachmentStoreException {
        Blob blob = blobs.get(storageRef);
        if (blob == null) {
            throw new AttachmentNotFoundException("not found");
        }
        blob.grants().add(conversationId);
    }

    @Override
    public synchronized boolean delete(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        Blob blob = blobs.get(storageRef);
        if (blob == null) {
            return false;
        }
        if (!blob.conversationId().equals(requestingConversationId)) {
            throw new AttachmentAccessDeniedException("not the owner");
        }
        blobs.remove(storageRef);
        return true;
    }

    @Override
    public synchronized long deleteByConversation(String conversationId) {
        List<String> owned = blobs.entrySet().stream().filter(e -> e.getValue().conversationId().equals(conversationId)).map(Map.Entry::getKey)
                .toList();
        owned.forEach(blobs::remove);
        return owned.size();
    }

    @Override
    public synchronized List<Attachment> listByConversation(String conversationId) {
        List<Attachment> result = new ArrayList<>();
        blobs.forEach((ref, blob) -> {
            if (blob.conversationId().equals(conversationId)) {
                result.add(new Attachment(ref, blob.fileName(), blob.mimeType(), blob.bytes().length, conversationId));
            }
        });
        return result;
    }

    @Override
    public synchronized List<Attachment> listAccessible(String conversationId) {
        List<Attachment> result = new ArrayList<>();
        blobs.forEach((ref, blob) -> {
            if (blob.conversationId().equals(conversationId) || blob.grants().contains(conversationId)) {
                result.add(new Attachment(ref, blob.fileName(), blob.mimeType(), blob.bytes().length, blob.conversationId()));
            }
        });
        return result;
    }

    @Override
    public Attachment storeDerived(byte[] bytes, String mimeType, String filename, Derivation derivation,
                                   String requestingConversationId) {
        throw new UnsupportedOperationException("inbound A2A files store roots only");
    }

    @Override
    public synchronized Optional<Derivation> getDerivation(String storageRef, String requestingConversationId)
            throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        return Optional.empty();
    }

    @Override
    public synchronized List<Attachment> listDerived(String rootRef, Derivation.Kind kind, String requestingConversationId)
            throws AttachmentStoreException {
        readable(rootRef, requestingConversationId);
        return List.of();
    }

    @Override
    public synchronized Optional<Attachment> findDerived(String rootRef, Derivation.Kind kind, String unitId,
                                                         String requestingConversationId)
            throws AttachmentStoreException {
        readable(rootRef, requestingConversationId);
        return Optional.empty();
    }

    @Override
    public synchronized String rootOf(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        return storageRef;
    }

    @Override
    public synchronized OwnerRef ownerOf(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        Blob blob = readable(storageRef, requestingConversationId);
        return new OwnerRef(OwnerScope.CONVERSATION, blob.conversationId(), blob.userId());
    }

    @Override
    public synchronized Integer pageCount(String rootRef, String requestingConversationId) throws AttachmentStoreException {
        readable(rootRef, requestingConversationId);
        return null;
    }

    @Override
    public void setPageCount(String rootRef, int pages) {
        // page counts are not tracked here
    }

    @Override
    public QuotaReservation reserve(OwnerRef owner, String conversationId, String userId, long bytes, int count, Duration ttl) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public void release(String reservationId) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public void convert(String reservationId, String storageRef) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    // --- not used by the inbound A2A tests: the streaming and tombstone methods
    // (4.1b) ---

    @Override
    public QuotaReservation reserve(OwnerRef owner, String conversationId, String userId, long bytes, int count, Duration ttl, QuotaMode mode) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public Attachment store(InputStream in, long declaredLength, String declaredMime, String filename, String conversationId, String tenantId,
                            String userId, String reservationId, QuotaMode quotaMode) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public InputStream open(String storageRef, String requestingConversationId) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public InputStream openRange(String storageRef, String requestingConversationId, long offset, long length) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public long pendingTombstones(String ownerKeyOrNull) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public int sweepTombstones(int max) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public LibraryEntry promote(String storageRef, String owningConversationId, OwnerRef newOwner, LibraryMeta meta) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public LibraryEntry moveOwner(String storageRef, String oldOwnerKey, OwnerRef newOwner) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public Map<String, OwnerRef> currentOwners(Collection<String> rootRefs) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public List<LibraryEntry> pageOfLibrary(String ownerKey, String afterStorageRefOrNull, int limit) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public List<LibraryEntry> listByOwner(String ownerKey, String agentScopeOrNull, boolean includeRemoved, int offset, int limit) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public Optional<LibraryEntry> libraryEntryBySlug(String ownerKey, String agentScopeOrNull, String slug) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public Optional<LibraryEntry> getLibraryEntry(String ownerKey, String storageRef) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public void touchAccess(String storageRef) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public boolean softRemove(String ownerKey, String storageRef, Instant when) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public boolean restore(String ownerKey, String storageRef) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public long deleteByOwner(String ownerKey) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public boolean deleteLibraryDocumentSavedBy(String ownerKey, String storageRef, Instant savedNotAfter) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public boolean deleteLibraryDocument(String ownerKey, String storageRef) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public List<LibraryEntry> expired(Instant now, int offset, int limit) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public List<LibraryEntry> expiredOfTeam(String ownerKey, int teamRetentionDays, Instant now, int offset, int limit) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public List<LibraryEntry> teamDocumentsContributedBy(String contributor, int offset, int limit) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public long pseudonymizeTeamReferences(String userId, String pseudonym, boolean contributions) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public long revokeTeamGrants(String conversationId, Collection<String> keptOwnerKeys) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public long revokeGrantsOfTeam(String ownerKey) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public List<ViewSummary> libraryViews(String ownerKey, String storageRef) {
        throw new UnsupportedOperationException();
    }

    @Override
    public List<LibraryEntry> removedBefore(Instant cutoff, int offset, int limit) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public InputStream openLibraryRange(String ownerKey, String storageRef, long offset, long length) {
        throw new UnsupportedOperationException("not used by the inbound A2A tests");
    }

    @Override
    public Optional<LibraryEntry> teamDocument(String storageRef) {
        throw new UnsupportedOperationException();
    }
}
