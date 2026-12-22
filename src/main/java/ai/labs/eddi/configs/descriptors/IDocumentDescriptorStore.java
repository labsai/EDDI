/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.security.spaces.AccessScope;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.utils.RestUtilities;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Persistence store for document descriptors — display name, ownership, sharing
 * and timestamps listed in the Manager UI, kept separate from the configuration
 * document itself. REST list endpoints and {@code ResourceAccessGuard} query
 * this store, including the {@link AccessScope}-filtered overload for
 * caller-visible results.
 */
public interface IDocumentDescriptorStore extends IDescriptorStore<DocumentDescriptor> {

    /**
     * Lists descriptors, returning only what {@code scope} admits.
     * <p>
     * The scope is a required argument rather than something resolved inside this
     * method, so a caller that genuinely operates below the access model — the
     * export service walking a config graph, the orphan sweep, a startup migration
     * — has to write {@link AccessScope#unrestricted()} at the call site rather
     * than getting unfiltered results by omission.
     * <p>
     * {@link #readDescriptors(String, String, Integer, Integer, boolean)} without a
     * scope remains unrestricted, for the same internal callers and for backward
     * compatibility; new list endpoints should use this overload.
     *
     * @param scope
     *            what the caller may see; {@code null} is treated as unrestricted
     */
    List<DocumentDescriptor> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted, AccessScope scope)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * The current descriptor for a resource id, regardless of which version the
     * caller happens to be addressing.
     * <p>
     * Ownership belongs to the resource, not to one of its versions, so every
     * access decision resolves through here — otherwise reading version 3 of a
     * resource whose version 4 was re-shared would be decided against stale
     * sharing.
     *
     * @return the descriptor at the current version
     */
    DocumentDescriptor readCurrentDescriptor(String resourceId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    // ─── Writes ──────────────────────────────────────────────────────────────
    //
    // Each one names the ChangeKind it records in the configuration change log
    // (IConfigChangeStore), after the write succeeded. ChangeKind.NONE records
    // nothing, and every use of it says why at the call site. The kind is a
    // required
    // parameter so that a new writer cannot compile without deciding what it
    // records.

    /**
     * Writes the next descriptor version (historized).
     *
     * @param version
     *            the descriptor version being replaced
     * @param kind
     *            what the write records; for {@link ChangeKind#UPDATE} the row's
     *            {@code basedOnVersion} is the resource version before
     *            {@code descriptor.resource}'s
     */
    Integer updateDescriptor(String resourceId, Integer version, DocumentDescriptor descriptor, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException;

    /** Rewrites a descriptor version in place. */
    void setDescriptor(String resourceId, Integer version, DocumentDescriptor descriptor, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    void createDescriptor(String resourceId, Integer version, DocumentDescriptor descriptor, ChangeKind kind)
            throws IResourceStore.ResourceStoreException;

    void deleteDescriptor(String resourceId, Integer version, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException;

    /** Removes every version of a descriptor; the change-log rows stay. */
    void deleteAllDescriptor(String resourceId, ChangeKind kind);

    /**
     * Records {@code kind} for {@code resource} in the change log without writing a
     * descriptor: for a version a later write overtook before its descriptor could
     * name it ({@link #advanceDescriptor}). For an {@link ChangeKind#UPDATE} the
     * row's {@code basedOnVersion} is the resource version before
     * {@code resource}'s, as {@link #updateDescriptor} records it.
     */
    void recordChange(URI resource, ChangeKind kind);

    /**
     * Rewrites, in place, without a version and without a change-log row, every
     * descriptor row — current and history, soft-deleted included — in which one of
     * the given fields holds one of its values; {@code rewrite} returns the new
     * descriptor, or {@code null} to leave a row alone. For GDPR erasure, which
     * must reach every row naming a person.
     *
     * @return how many rows were rewritten
     */
    long rewriteMatching(Map<String, ? extends Collection<String>> fieldValues, UnaryOperator<DocumentDescriptor> rewrite)
            throws IResourceStore.ResourceStoreException;

    /** How often {@link #advanceDescriptor} re-reads after a concurrent move. */
    int ADVANCE_ATTEMPTS = 5;

    /**
     * Moves the current descriptor on to name {@code newResource}, the version a
     * write just produced, and records {@code kind} for it.
     * <p>
     * For writers that no {@code DocumentDescriptorFilter} follows: an in-process
     * caller (an MCP tool, an import), or an endpoint whose answer the filter does
     * not treat as an update. Nothing moves when the current descriptor already
     * names that version or a later one, which is also how the filter, running
     * after such a write on an HTTP request, knows not to move it a second time.
     * <p>
     * Every version gets its row, whatever the descriptor does. When it already
     * names this version, whoever moved it there recorded it. When it names a later
     * one, a concurrent write overtook this one between its resource write and this
     * call: the descriptor stays where it is, and this version's row is recorded
     * here ({@link #recordChange}). When a concurrent move lands between the read
     * and the write here ({@code ResourceModifiedException}), the descriptor is
     * read again and the same decision taken, up to {@link #ADVANCE_ATTEMPTS}
     * times.
     *
     * @return whether the descriptor moved
     */
    default boolean advanceDescriptor(String resourceId, URI newResource, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        IResourceStore.IResourceId target = newResource == null ? null : RestUtilities.extractResourceId(newResource);
        if (target == null || target.getVersion() == null || target.getVersion() <= 0) {
            return false;
        }
        for (int attempt = 1;; attempt++) {
            IResourceStore.IResourceId current = getCurrentResourceId(resourceId);
            if (current == null || current.getVersion() == null) {
                return false;
            }
            DocumentDescriptor descriptor = readDescriptor(resourceId, current.getVersion());
            Integer described = describedVersion(descriptor);
            if (described != null && described >= target.getVersion()) {
                if (described > target.getVersion()) {
                    recordChange(newResource, kind);
                }
                return false;
            }
            DocumentDescriptor sharingRead = sharingSnapshot(descriptor);
            descriptor.setResource(newResource);
            descriptor.setLastModifiedOn(new Date());
            // Carrying the descriptor forward carries its ownership; rebuilding lets one
            // written before the access index existed acquire it, as the filter does.
            DescriptorAccess.rebuildIndex(descriptor);
            try {
                updateDescriptor(resourceId, current.getVersion(), descriptor, kind);
                keepSharingChangedMeanwhile(resourceId, current.getVersion(), sharingRead);
                return true;
            } catch (IResourceStore.ResourceModifiedException e) {
                if (attempt >= ADVANCE_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    /**
     * Carries a sharing change that landed while {@link #advanceDescriptor} was
     * moving the descriptor on.
     * <p>
     * Sharing is written in place on the version it read and the move is guarded by
     * the version alone, so a revoke committed between the read and the write ended
     * up on the superseded version only, while the new one carried the grants read
     * earlier: the revoked grant came back. Once the move has landed, the
     * superseded version is read again and what changed on it since the read
     * (grants revoked, added or re-levelled, and owner, space or visibility) is
     * applied to the new version. Only the change is applied, never the superseded
     * version's whole sharing: the new version is current and may have been changed
     * again since, and a revoke made there must not come back. Owner, space and
     * visibility are carried only while the new version still holds what the move
     * wrote. A change landing after this read is written against a version that is
     * no longer current, which the sharing writer detects and reports as not
     * applied.
     */
    private void keepSharingChangedMeanwhile(String resourceId, int supersededVersion, DocumentDescriptor sharingRead)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        DocumentDescriptor superseded = readDescriptorWithHistory(resourceId, supersededVersion);
        if (superseded == null || sharingSignature(superseded).equals(sharingSignature(sharingRead))) {
            return;
        }
        for (int attempt = 1;; attempt++) {
            DocumentDescriptor moved = readDescriptor(resourceId, supersededVersion + 1);
            if (moved == null) {
                return;
            }
            String before = sharingSignature(moved);
            boolean carryOwnership = Objects.equals(moved.getOwnerId(), sharingRead.getOwnerId())
                    && Objects.equals(moved.getSpaceId(), sharingRead.getSpaceId())
                    && Objects.equals(moved.getVisibility(), sharingRead.getVisibility());
            List<ResourceGrant> merged = mergeGrants(moved, superseded, sharingRead);
            // The store offers no compare-and-set, so the version is read once more right
            // before the write: a sharing change made on it since the first read (a revoke)
            // would be written over by this whole-descriptor write. When it differs, the
            // merge is redone from what is stored now. A change landing between this read
            // and the write remains possible, as it is for every sharing writer
            // (ResourceSharingService#writeBack).
            DocumentDescriptor target = readDescriptor(resourceId, supersededVersion + 1);
            if (target == null) {
                return;
            }
            if (!sharingSignature(target).equals(before)) {
                if (attempt >= ADVANCE_ATTEMPTS) {
                    throw new IResourceStore.ResourceStoreException(
                            "The sharing of '" + resourceId + "' kept changing while its descriptor was being moved on");
                }
                continue;
            }
            if (carryOwnership) {
                target.setOwnerId(superseded.getOwnerId());
                target.setSpaceId(superseded.getSpaceId());
                target.setVisibility(superseded.getVisibility());
            }
            target.setGrants(merged);
            if (sharingSignature(target).equals(before)) {
                return;
            }
            DescriptorAccess.rebuildIndex(target);
            setDescriptor(resourceId, supersededVersion + 1, target, ChangeKind.SHARING);
            return;
        }
    }

    private static List<ResourceGrant> mergeGrants(DocumentDescriptor moved, DocumentDescriptor superseded, DocumentDescriptor sharingRead) {
        Map<String, String> readLevels = grantLevels(sharingRead);
        Map<String, ResourceGrant> nowOnOld = new LinkedHashMap<>();
        if (superseded.getGrants() != null) {
            superseded.getGrants().forEach(grant -> nowOnOld.put(grant.getSubject(), grant));
        }
        List<ResourceGrant> merged = new ArrayList<>();
        Set<String> present = new HashSet<>();
        if (moved.getGrants() != null) {
            for (ResourceGrant grant : moved.getGrants()) {
                String subject = grant.getSubject();
                if (readLevels.containsKey(subject) && !nowOnOld.containsKey(subject)) {
                    continue; // revoked on the superseded version since the read
                }
                ResourceGrant onOld = nowOnOld.get(subject);
                boolean relevelled = onOld != null && readLevels.containsKey(subject) && !Objects.equals(readLevels.get(subject), onOld.getLevel())
                        && Objects.equals(readLevels.get(subject), grant.getLevel());
                merged.add(relevelled ? onOld : grant);
                present.add(subject);
            }
        }
        nowOnOld.forEach((subject, grant) -> {
            if (!readLevels.containsKey(subject) && present.add(subject)) {
                merged.add(grant); // granted on the superseded version since the read
            }
        });
        return merged;
    }

    private static Map<String, String> grantLevels(DocumentDescriptor descriptor) {
        Map<String, String> levels = new LinkedHashMap<>();
        if (descriptor.getGrants() != null) {
            descriptor.getGrants().forEach(grant -> levels.put(grant.getSubject(), String.valueOf(grant.getLevel())));
        }
        return levels;
    }

    private static DocumentDescriptor sharingSnapshot(DocumentDescriptor descriptor) {
        DocumentDescriptor snapshot = new DocumentDescriptor();
        snapshot.setOwnerId(descriptor.getOwnerId());
        snapshot.setSpaceId(descriptor.getSpaceId());
        snapshot.setVisibility(descriptor.getVisibility());
        snapshot.setGrants(descriptor.getGrants() == null ? null : new ArrayList<>(descriptor.getGrants()));
        return snapshot;
    }

    /** Owner, space, visibility and grants of {@code descriptor}, as one string. */
    private static String sharingSignature(DocumentDescriptor descriptor) {
        StringBuilder signature = new StringBuilder();
        signature.append(descriptor.getOwnerId()).append('|').append(descriptor.getSpaceId()).append('|').append(descriptor.getVisibility());
        if (descriptor.getGrants() != null) {
            for (ResourceGrant grant : descriptor.getGrants()) {
                signature.append('|').append(grant.getSubject()).append('=').append(grant.getLevel());
            }
        }
        return signature.toString();
    }

    /**
     * Whether {@code descriptor} names resource version {@code version} or a later
     * one.
     */
    static boolean describesAtLeast(DocumentDescriptor descriptor, int version) {
        Integer described = describedVersion(descriptor);
        return described != null && described >= version;
    }

    /** The resource version {@code descriptor} names, or {@code null}. */
    private static Integer describedVersion(DocumentDescriptor descriptor) {
        if (descriptor == null || descriptor.getResource() == null) {
            return null;
        }
        IResourceStore.IResourceId described = RestUtilities.extractResourceId(descriptor.getResource());
        return described == null ? null : described.getVersion();
    }
}
