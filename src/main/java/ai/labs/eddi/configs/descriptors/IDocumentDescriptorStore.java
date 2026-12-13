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
import java.util.Date;
import java.util.List;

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
            String sharingRead = sharingSignature(descriptor);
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
     * superseded version is read again; when its sharing is no longer what the move
     * carried, that sharing is applied to the new version. A change landing after
     * this read is written against a version that is no longer current, which the
     * sharing writer detects and reports as not applied.
     */
    private void keepSharingChangedMeanwhile(String resourceId, int supersededVersion, String sharingRead)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        DocumentDescriptor superseded = readDescriptorWithHistory(resourceId, supersededVersion);
        if (superseded == null || sharingSignature(superseded).equals(sharingRead)) {
            return;
        }
        DocumentDescriptor moved = readDescriptor(resourceId, supersededVersion + 1);
        if (moved == null) {
            return;
        }
        moved.setOwnerId(superseded.getOwnerId());
        moved.setSpaceId(superseded.getSpaceId());
        moved.setVisibility(superseded.getVisibility());
        moved.setGrants(superseded.getGrants());
        DescriptorAccess.rebuildIndex(moved);
        setDescriptor(resourceId, supersededVersion + 1, moved, ChangeKind.SHARING);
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
