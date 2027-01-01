/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A small in-memory {@link IAttachmentStore} with the real stores' rules that
 * the share and structure tests depend on: owner-or-grant reads, decided on the
 * root for a derived blob; derived blobs owned by their root's owner
 * (conversation scope), de-duplicated by {@code (ownerKey, rootRef, sha256)};
 * {@link #listAccessible} returns roots only. A small personal library
 * ({@link #promote}, {@link #listByOwner}, soft removal): a library root is
 * read through grants only. Wrap it in a Mockito {@code spy} to verify calls.
 * <p>
 * Thread-safe like the real stores: every method holds the store's monitor,
 * since the members of a group discussion store and look up at the same time.
 */
public class InMemoryAttachmentStore implements IAttachmentStore {

    private final Map<String, Attachment> blobs = new LinkedHashMap<>();
    private final Map<String, byte[]> bytes = new HashMap<>();
    private final Map<String, Derivation> derivations = new LinkedHashMap<>();
    private final Map<String, Set<String>> grants = new LinkedHashMap<>();
    private final Map<String, Integer> pageCounts = new HashMap<>();
    private final Map<String, OwnerRef> owners = new HashMap<>();
    private final Map<String, LibraryEntry> library = new LinkedHashMap<>();
    private Instant clock = Instant.parse("2026-12-01T00:00:00Z");
    private long libraryMaxDocuments;
    private int sequence;

    /**
     * Caps every library at {@code max} documents, as
     * {@code eddi.documents.library.max-per-user} does; zero or less: no cap.
     */
    public synchronized InMemoryAttachmentStore libraryMaxDocuments(long max) {
        this.libraryMaxDocuments = max;
        return this;
    }

    /** Library documents, by reference (soft-removed ones included). */
    public synchronized Map<String, LibraryEntry> libraryEntries() {
        return Map.copyOf(library);
    }

    private Instant tick() {
        clock = clock.plusSeconds(1);
        return clock;
    }

    /** Adds a root blob owned by {@code ownerConversationId}. */
    public synchronized InMemoryAttachmentStore put(String storageRef, String filename, String mimeType, long size, String ownerConversationId) {
        blobs.put(storageRef, new Attachment(storageRef, filename, mimeType, size, ownerConversationId));
        return this;
    }

    /** Adds a root blob with content. */
    public synchronized InMemoryAttachmentStore put(String storageRef, String filename, String mimeType, byte[] content, String ownerConversationId) {
        put(storageRef, filename, mimeType, content.length, ownerConversationId);
        bytes.put(storageRef, content);
        return this;
    }

    /** Adds a derived blob of {@code rootRef}, owned with the root. */
    public synchronized InMemoryAttachmentStore putDerived(String storageRef, String filename, String mimeType, String rootRef,
                                                           Derivation.Kind kind) {
        Attachment root = blobs.get(rootRef);
        blobs.put(storageRef, new Attachment(storageRef, filename, mimeType, 1, root.conversationId()));
        derivations.put(storageRef, Derivation.of(rootRef, kind, null));
        return this;
    }

    /** Whether {@code conversationId} holds a grant on {@code storageRef}. */
    public synchronized boolean isGranted(String storageRef, String conversationId) {
        return grants.getOrDefault(storageRef, Set.of()).contains(conversationId);
    }

    /** The number of grants on {@code storageRef}. */
    public synchronized int grantCount(String storageRef) {
        return grants.getOrDefault(storageRef, Set.of()).size();
    }

    /** The derived blobs of a root and kind, in insertion order. */
    public synchronized List<String> derivedRefs(String rootRef, Derivation.Kind kind) {
        List<String> refs = new ArrayList<>();
        derivations.forEach((ref, d) -> {
            if (rootRef.equals(d.rootRef()) && d.kind() == kind) {
                refs.add(ref);
            }
        });
        return refs;
    }

    private String root(String storageRef) {
        Derivation d = derivations.get(storageRef);
        return d != null ? d.rootRef() : storageRef;
    }

    private boolean canRead(Attachment a, String conversationId) {
        Attachment root = blobs.get(root(a.storageRef()));
        if (root == null) {
            return false;
        }
        LibraryEntry entry = library.get(root.storageRef());
        if (entry != null) {
            // A library document's conversation id is origin information only: reads
            // go through a grant, like the real stores, and none while it is removed.
            return !entry.removed() && isGranted(root.storageRef(), conversationId);
        }
        return root.conversationId().equals(conversationId) || isGranted(root.storageRef(), conversationId);
    }

    private Attachment readable(String storageRef, String conversationId) throws AttachmentStoreException {
        Attachment a = storageRef != null ? blobs.get(storageRef) : null;
        if (a == null) {
            throw new AttachmentNotFoundException("Attachment not found");
        }
        if (!canRead(a, conversationId)) {
            throw new AttachmentAccessDeniedException("Access denied");
        }
        return a;
    }

    @Override
    public synchronized Attachment store(byte[] bytes, String declaredMime, String filename, String conversationId, String tenantId,
                                         String userId) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized byte[] load(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        return bytes.getOrDefault(storageRef, new byte[0]);
    }

    @Override
    public synchronized Attachment getMetadata(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        return readable(storageRef, requestingConversationId);
    }

    @Override
    public synchronized void grantAccess(String storageRef, String conversationId) throws AttachmentStoreException {
        if (!blobs.containsKey(storageRef)) {
            throw new AttachmentNotFoundException("Attachment not found");
        }
        grants.computeIfAbsent(root(storageRef), k -> new HashSet<>()).add(conversationId);
    }

    @Override
    public synchronized void grantAccessIfOwnedBy(String storageRef, String conversationId, String expectedOwnerKey)
            throws AttachmentStoreException {
        var held = blobs.containsKey(storageRef) ? library.get(root(storageRef)) : null;
        if (held == null || !expectedOwnerKey.equals(held.ownerKey())) {
            throw new AttachmentNotFoundException("Attachment not found");
        }
        grantAccess(storageRef, conversationId);
    }

    @Override
    public synchronized boolean delete(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        List<String> lineage = new ArrayList<>(List.of(storageRef));
        derivations.forEach((ref, derivation) -> {
            if (storageRef.equals(derivation.rootRef())) {
                lineage.add(ref);
            }
        });
        for (String ref : lineage) {
            blobs.remove(ref);
            bytes.remove(ref);
            derivations.remove(ref);
            grants.remove(ref);
        }
        return true;
    }

    @Override
    public synchronized long deleteByConversation(String conversationId) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized List<Attachment> listByConversation(String conversationId) {
        return blobs.values().stream().filter(a -> !derivations.containsKey(a.storageRef()) && !library.containsKey(a.storageRef())
                && a.conversationId().equals(conversationId)).toList();
    }

    @Override
    public synchronized List<Attachment> listAccessible(String conversationId) {
        List<Attachment> result = new ArrayList<>();
        for (Attachment a : blobs.values()) {
            LibraryEntry entry = library.get(a.storageRef());
            if (!derivations.containsKey(a.storageRef()) && canRead(a, conversationId) && (entry == null || !entry.removed())) {
                result.add(a);
            }
        }
        return result;
    }

    @Override
    public synchronized Attachment storeDerived(byte[] content, String mimeType, String filename, Derivation derivation,
                                                String requestingConversationId)
            throws AttachmentStoreException {
        Attachment root = readable(root(derivation.rootRef()), requestingConversationId);
        String sha = DerivedBlobs.sha256Hex(content);
        for (Map.Entry<String, Derivation> e : derivations.entrySet()) {
            if (root.storageRef().equals(e.getValue().rootRef()) && sha.equals(e.getValue().sha256())) {
                return blobs.get(e.getKey());
            }
        }
        String ref = String.format("%024x", 0xd0000000L + ++sequence);
        // Owned with the root, never with the requesting conversation.
        Attachment stored = new Attachment(ref, filename, mimeType, content.length, root.conversationId());
        blobs.put(ref, stored);
        bytes.put(ref, content);
        derivations.put(ref, derivation.resolved(root.storageRef(), root.storageRef(), sha));
        return stored;
    }

    @Override
    public synchronized Optional<Derivation> getDerivation(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        return Optional.ofNullable(derivations.get(storageRef));
    }

    @Override
    public synchronized List<Attachment> listDerived(String rootRef, Derivation.Kind kind, String requestingConversationId)
            throws AttachmentStoreException {
        readable(rootRef, requestingConversationId);
        List<Attachment> found = new ArrayList<>();
        derivations.forEach((ref, d) -> {
            if (rootRef.equals(d.rootRef()) && (kind == null || d.kind() == kind)) {
                found.add(blobs.get(ref));
            }
        });
        return found;
    }

    @Override
    public synchronized Optional<Attachment> findDerived(String rootRef, Derivation.Kind kind, String unitId, String requestingConversationId)
            throws AttachmentStoreException {
        readable(rootRef, requestingConversationId);
        Attachment found = null;
        for (Map.Entry<String, Derivation> e : derivations.entrySet()) {
            Derivation d = e.getValue();
            if (rootRef.equals(d.rootRef()) && d.kind() == kind && unitId != null && unitId.equals(d.unitId())) {
                found = blobs.get(e.getKey());
            }
        }
        return Optional.ofNullable(found);
    }

    @Override
    public synchronized String rootOf(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        return root(storageRef);
    }

    @Override
    public synchronized OwnerRef ownerOf(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        Attachment root = blobs.get(root(storageRef));
        LibraryEntry entry = library.get(root.storageRef());
        if (entry != null) {
            return new OwnerRef(entry.scope(), entry.ownerKey(), entry.contributedBy());
        }
        OwnerRef override = owners.get(root.storageRef());
        return override != null ? override : new OwnerRef(OwnerScope.CONVERSATION, root.conversationId(), null);
    }

    /**
     * Sets the owner {@link #ownerOf} reports for a root (and so for its lineage);
     * by default a root is owned by its conversation, with no user.
     */
    public synchronized InMemoryAttachmentStore owner(String rootRef, OwnerRef owner) {
        owners.put(rootRef, owner);
        return this;
    }

    @Override
    public synchronized Integer pageCount(String rootRef, String requestingConversationId) throws AttachmentStoreException {
        readable(rootRef, requestingConversationId);
        return pageCounts.get(rootRef);
    }

    @Override
    public synchronized void setPageCount(String rootRef, int pages) {
        pageCounts.put(rootRef, pages);
    }

    @Override
    public synchronized QuotaReservation reserve(OwnerRef owner, String conversationId, String userId, long bytes, int count, Duration ttl,
                                                 QuotaMode mode) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized void release(String reservationId) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized void convert(String reservationId, String storageRef) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized Attachment store(InputStream in, long declaredLength, String declaredMime, String filename, String conversationId,
                                         String tenantId, String userId, String reservationId, QuotaMode quotaMode) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized InputStream open(String storageRef, String requestingConversationId) throws AttachmentStoreException {
        readable(storageRef, requestingConversationId);
        return new ByteArrayInputStream(bytes.getOrDefault(storageRef, new byte[0]));
    }

    @Override
    public synchronized InputStream openRange(String storageRef, String requestingConversationId, long offset, long length) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized long pendingTombstones(String ownerKeyOrNull) {
        return 0;
    }

    @Override
    public synchronized int sweepTombstones(int max) {
        return 0;
    }

    /**
     * The next promotion moves the file and then fails, as a GridFS move whose
     * later step fails does.
     */
    public boolean failAfterNextPromotion;
    private final Set<String> unfinished = new HashSet<>();

    @Override
    public synchronized Optional<Attachment> unfinishedTeamAdd(String storageRef, String conversationId, OwnerRef newOwner) {
        Attachment root = storageRef != null ? blobs.get(storageRef) : null;
        LibraryEntry e = root != null ? library.get(storageRef) : null;
        boolean his = e != null && unfinished.contains(storageRef) && !e.removed() && newOwner.scope() == OwnerScope.TEAM
                && e.scope() == OwnerScope.TEAM && e.ownerKey().equals(newOwner.ownerKey())
                && newOwner.ownerUserId().equals(e.contributedBy()) && root.conversationId().equals(conversationId);
        return his ? Optional.of(root) : Optional.empty();
    }

    @Override
    public synchronized LibraryEntry promote(String storageRef, String owningConversationId, OwnerRef newOwner, LibraryMeta meta)
            throws AttachmentStoreException {
        LibraryStoreSupport.requirePromotionOwner(newOwner);
        Attachment root = storageRef != null ? blobs.get(storageRef) : null;
        if (root == null) {
            throw new AttachmentNotFoundException("Attachment not found");
        }
        if (unfinishedTeamAdd(storageRef, owningConversationId, newOwner).isPresent()) {
            unfinished.remove(storageRef);
            return library.get(storageRef);
        }
        if (derivations.containsKey(storageRef) || library.containsKey(storageRef) || !root.conversationId().equals(owningConversationId)) {
            throw new AttachmentAccessDeniedException("Only the owning conversation may promote a root it owns");
        }
        long count = library.values().stream().filter(e -> e.ownerKey().equals(newOwner.ownerKey())).count();
        if (libraryMaxDocuments > 0 && count >= libraryMaxDocuments) {
            throw new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_LIBRARY,
                    "The library is full: %d of %d documents. A removed document counts until it is purged, after the grace period.".formatted(count,
                            libraryMaxDocuments));
        }
        String slug = LibraryStoreSupport.uniqueSlug(meta.slug(),
                candidate -> library.values().stream().anyMatch(e -> e.ownerKey().equals(newOwner.ownerKey()) && e.slug().equals(candidate)));
        Instant now = tick();
        LibraryEntry entry = new LibraryEntry(storageRef, meta.title(), slug, newOwner.scope(), newOwner.ownerKey(), meta.agentScope(),
                newOwner.ownerUserId(), root.filename(), root.mimeType(), root.sizeBytes(), pageCounts.get(storageRef), now, now, null,
                meta.retentionDays(), meta.approvedBy(), meta.onBehalfOf());
        library.put(storageRef, entry);
        grants.computeIfAbsent(storageRef, k -> new HashSet<>()).add(owningConversationId);
        if (failAfterNextPromotion) {
            failAfterNextPromotion = false;
            unfinished.add(storageRef);
            throw new AttachmentStoreException("A step after the move failed");
        }
        return entry;
    }

    /** Every move is then refused, as into a full library. */
    public boolean refuseMoves;

    @Override
    public synchronized LibraryEntry moveOwner(String storageRef, String oldOwnerKey, OwnerRef newOwner) throws AttachmentStoreException {
        LibraryStoreSupport.requireLibraryOwner(newOwner);
        if (newOwner.ownerKey().equals(oldOwnerKey)) {
            throw new IllegalArgumentException("A document moves to another owner, not to its own");
        }
        LibraryEntry e = library.get(storageRef);
        if (e == null || !e.ownerKey().equals(oldOwnerKey)) {
            throw new AttachmentNotFoundException("Library document not found");
        }
        long count = library.values().stream().filter(x -> x.ownerKey().equals(newOwner.ownerKey())).count();
        if (refuseMoves || libraryMaxDocuments > 0 && count >= libraryMaxDocuments) {
            throw new AttachmentQuotaExceededException(AttachmentQuotaExceededException.SCOPE_LIBRARY,
                    "The library is full: %d of %d documents. Remove a document first.".formatted(count, libraryMaxDocuments));
        }
        String slug = LibraryStoreSupport.uniqueSlug(e.slug(),
                candidate -> library.values().stream().anyMatch(x -> x.ownerKey().equals(newOwner.ownerKey()) && x.slug().equals(candidate)));
        LibraryEntry moved = new LibraryEntry(e.storageRef(), e.title(), slug, newOwner.scope(), newOwner.ownerKey(), e.agentScope(),
                e.contributedBy(), e.filename(), e.mimeType(), e.sizeBytes(), e.pageCount(), tick(), e.lastAccessedAt(), e.removedAt(),
                e.retentionDays(), e.approvedBy(), e.onBehalfOf());
        library.put(storageRef, moved);
        unfinished.remove(storageRef);
        return moved;
    }

    @Override
    public synchronized Map<String, OwnerRef> currentOwners(Collection<String> rootRefs) {
        Map<String, OwnerRef> found = new HashMap<>();
        for (String ref : rootRefs) {
            Attachment blob = blobs.get(ref);
            if (blob == null || !root(ref).equals(ref)) {
                continue;
            }
            LibraryEntry entry = library.get(ref);
            found.put(ref, entry != null
                    ? new OwnerRef(entry.scope(), entry.ownerKey(), entry.contributedBy())
                    : owners.getOrDefault(ref, new OwnerRef(OwnerScope.CONVERSATION, blob.conversationId(), null)));
        }
        return found;
    }

    @Override
    public synchronized List<LibraryEntry> pageOfLibrary(String ownerKey, String afterStorageRefOrNull, int limit) {
        return library.values().stream().filter(e -> e.ownerKey().equals(ownerKey))
                .filter(e -> afterStorageRefOrNull == null || e.storageRef().compareTo(afterStorageRefOrNull) > 0)
                .sorted(Comparator.comparing(LibraryEntry::storageRef)).limit(LibraryStoreSupport.pageLimit(limit)).toList();
    }

    @Override
    public synchronized List<LibraryEntry> listByOwner(String ownerKey, String agentScopeOrNull, boolean includeRemoved, int offset, int limit) {
        List<LibraryEntry> all = library.values().stream().filter(e -> e.ownerKey().equals(ownerKey))
                .filter(e -> agentScopeOrNull == null || e.agentScope() == null || e.agentScope().equals(agentScopeOrNull))
                .filter(e -> includeRemoved || !e.removed())
                .sorted(Comparator.comparing(LibraryEntry::lastAccessedAt).reversed().thenComparing(LibraryEntry::storageRef)).toList();
        int from = Math.min(Math.max(0, offset), all.size());
        int to = limit <= 0 ? all.size() : Math.min(all.size(), from + limit);
        return all.subList(from, to);
    }

    @Override
    public synchronized Optional<LibraryEntry> getLibraryEntry(String ownerKey, String storageRef) {
        LibraryEntry entry = library.get(storageRef);
        return entry != null && entry.ownerKey().equals(ownerKey) ? Optional.of(entry) : Optional.empty();
    }

    @Override
    public synchronized void touchAccess(String storageRef) {
        library.computeIfPresent(storageRef, (ref, e) -> new LibraryEntry(e.storageRef(), e.title(), e.slug(), e.scope(), e.ownerKey(),
                e.agentScope(), e.contributedBy(), e.filename(), e.mimeType(), e.sizeBytes(), e.pageCount(), e.savedAt(), tick(),
                e.removedAt(), e.retentionDays(), e.approvedBy(), e.onBehalfOf()));
    }

    @Override
    public synchronized boolean softRemove(String ownerKey, String storageRef, Instant when) {
        LibraryEntry e = library.get(storageRef);
        if (e == null || !e.ownerKey().equals(ownerKey) || e.removed()) {
            return false;
        }
        library.put(storageRef, new LibraryEntry(e.storageRef(), e.title(), e.slug(), e.scope(), e.ownerKey(), e.agentScope(),
                e.contributedBy(), e.filename(), e.mimeType(), e.sizeBytes(), e.pageCount(), e.savedAt(), e.lastAccessedAt(), when,
                e.retentionDays(), e.approvedBy(), e.onBehalfOf()));
        unfinished.remove(storageRef);
        return true;
    }

    @Override
    public synchronized boolean restore(String ownerKey, String storageRef) {
        LibraryEntry e = library.get(storageRef);
        if (e == null || !e.ownerKey().equals(ownerKey) || !e.removed()) {
            return false;
        }
        library.put(storageRef, new LibraryEntry(e.storageRef(), e.title(), e.slug(), e.scope(), e.ownerKey(), e.agentScope(),
                e.contributedBy(), e.filename(), e.mimeType(), e.sizeBytes(), e.pageCount(), e.savedAt(), e.lastAccessedAt(), null,
                e.retentionDays(), e.approvedBy(), e.onBehalfOf()));
        return true;
    }

    @Override
    public synchronized long deleteByOwner(String ownerKey) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized boolean deleteLibraryDocumentSavedBy(String ownerKey, String storageRef, Instant savedNotAfter) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized boolean deleteLibraryDocument(String ownerKey, String storageRef) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized List<LibraryEntry> expired(Instant now, int offset, int limit) {
        // As the real stores: user-owned only. This fake has no deployment default,
        // so only a document with a retention of its own runs out.
        return library.values().stream().filter(e -> e.scope() == OwnerScope.USER && !e.removed())
                .filter(e -> e.retentionDays() != null && e.retentionDays() > 0
                        && !e.lastAccessedAt().plus(Duration.ofDays(e.retentionDays())).isAfter(now))
                .sorted(Comparator.comparing(LibraryEntry::lastAccessedAt).thenComparing(LibraryEntry::storageRef))
                .skip(offset).limit(limit).toList();
    }

    @Override
    public List<LibraryEntry> expiredOfTeam(String ownerKey, int teamRetentionDays, Instant now, int offset, int limit) {
        throw new UnsupportedOperationException();
    }

    @Override
    public List<LibraryEntry> teamDocumentsContributedBy(String contributor, int offset, int limit) {
        throw new UnsupportedOperationException();
    }

    @Override
    public long pseudonymizeTeamReferences(String userId, String pseudonym, boolean contributions) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized long revokeTeamGrants(String conversationId, Collection<String> keptOwnerKeys) {
        return library.values().stream().filter(e -> e.scope() == OwnerScope.TEAM && !keptOwnerKeys.contains(e.ownerKey()))
                .filter(e -> grants.getOrDefault(e.storageRef(), Set.of()).remove(conversationId)).count();
    }

    @Override
    public long revokeGrantsOfTeam(String ownerKey) {
        throw new UnsupportedOperationException();
    }

    @Override
    public List<ViewSummary> libraryViews(String ownerKey, String storageRef) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized List<LibraryEntry> removedBefore(Instant cutoff, int offset, int limit) {
        throw new UnsupportedOperationException();
    }

    @Override
    public InputStream openLibraryRange(String ownerKey, String storageRef, long offset, long length) throws AttachmentStoreException {
        if (offset < 0 || length < 0) {
            throw new IllegalArgumentException("offset and length must not be negative");
        }
        LibraryEntry entry = storageRef != null ? library.get(storageRef) : null;
        if (entry == null || ownerKey == null || !entry.ownerKey().equals(ownerKey)) {
            throw new AttachmentNotFoundException("Attachment not found");
        }
        byte[] content = bytes.getOrDefault(storageRef, new byte[0]);
        int from = (int) Math.min(offset, content.length);
        int count = (int) Math.min(length, content.length - from);
        return new ByteArrayInputStream(content, from, count);
    }

    @Override
    public Optional<LibraryEntry> teamDocument(String storageRef) {
        throw new UnsupportedOperationException();
    }

    @Override
    public synchronized Optional<LibraryEntry> libraryEntryBySlug(String ownerKey, String agentScopeOrNull, String slug) {
        return library.values().stream().filter(e -> e.ownerKey().equals(ownerKey) && e.slug().equals(slug) && !e.removed()
                && (agentScopeOrNull == null || e.agentScope() == null || e.agentScope().equals(agentScopeOrNull))).findFirst();
    }
}
