/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.descriptors;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.engine.security.spaces.AccessScope;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.utils.RestUtilities;

import java.net.URI;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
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

    /**
     * Changes the current descriptor in place: {@code change} gets a copy of what
     * is stored and returns what to store, and the write lands only while the
     * stored row is still that one. Otherwise it is read and changed again, so of
     * two concurrent changes neither undoes the other.
     * <p>
     * The only write that changes who may use a resource: {@link #updateDescriptor}
     * and {@link #setDescriptor} keep the owner, space, visibility and grants the
     * stored row holds, whatever the descriptor they are given says.
     *
     * @param version
     *            the descriptor's current version
     * @param change
     *            may run several times, under a lock: it must only compute, and
     *            decide from the descriptor it is given. {@code null} writes
     *            nothing
     * @return the descriptor written, or {@code null} when {@code change} declined
     * @throws IResourceStore.ResourceModifiedException
     *             when the descriptor moved past {@code version}; nothing was
     *             written
     */
    DocumentDescriptor modifyDescriptor(String resourceId, Integer version, UnaryOperator<DocumentDescriptor> change, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException;

    /** Removes every version of a descriptor; the change-log rows stay. */
    void deleteAllDescriptor(String resourceId, ChangeKind kind);

    /**
     * Records {@code kind} for {@code resource} in the change log without writing a
     * descriptor: for a written version whose descriptor this caller does not move
     * ({@link #advanceDescriptor}). An UPDATE, IMPORT or SYNC of a version that has
     * one already adds nothing. For an {@link ChangeKind#UPDATE} the row's
     * {@code basedOnVersion} is the resource version before {@code resource}'s, as
     * {@link #updateDescriptor} records it.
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
     * <b>One descriptor version per resource version.</b> Deployment and
     * conversation start look a descriptor up by the version of the resource, and
     * one write moves a descriptor by one version. A descriptor that missed earlier
     * versions (the write that should have moved it failed) is therefore walked
     * forward: each version it missed gets its descriptor, recording nothing
     * ({@link ChangeKind#NONE}: who wrote that version is not known here), and the
     * last write names {@code newResource} and records {@code kind}. A walk that is
     * cut short leaves a descriptor that still lags, for the next call to continue.
     * <p>
     * Every version written through here gets one row, whatever the descriptor
     * does. When it already names this version or a later one, the descriptor stays
     * where it is and the version is claimed here ({@link #recordChange}): a later
     * save may have overtaken this one, or its catch-up may have filled this
     * version in without recording it. The change log keeps the first claim of a
     * version, so a second one adds nothing. Only the caller that wrote a version
     * may therefore pass it with a recording kind. When a concurrent move lands
     * between the read and the write here ({@code ResourceModifiedException}), the
     * descriptor is read again and the same decision taken, up to
     * {@link #ADVANCE_ATTEMPTS} times.
     *
     * <p>
     * A version whose descriptor is missing, or kept being moved, is claimed too
     * before the exception is thrown: it is stored all the same, and no later
     * caller knows who wrote it.
     *
     * @return whether the descriptor moved to {@code newResource}
     */
    default boolean advanceDescriptor(String resourceId, URI newResource, ChangeKind kind)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        IResourceStore.IResourceId target = newResource == null ? null : RestUtilities.extractResourceId(newResource);
        if (target == null || target.getVersion() == null || target.getVersion() <= 0) {
            return false;
        }
        try {
            int refused = 0;
            while (true) {
                IResourceStore.IResourceId current = getCurrentResourceId(resourceId);
                if (current == null || current.getVersion() == null) {
                    return false;
                }
                DocumentDescriptor descriptor = readDescriptor(resourceId, current.getVersion());
                Integer described = describedVersion(descriptor);
                if (described != null && described >= target.getVersion()) {
                    recordChange(newResource, kind);
                    return false;
                }
                int next = current.getVersion() + 1;
                boolean arrives = next >= target.getVersion();
                if (arrives) {
                    descriptor.setResource(newResource);
                    descriptor.setLastModifiedOn(new Date());
                } else {
                    // Never back to an earlier version than the descriptor names already.
                    descriptor.setResource(withVersion(newResource, described == null ? next : Math.max(next, described)));
                }
                // Carrying the descriptor forward carries its ownership; rebuilding lets one
                // written before the access index existed acquire it.
                DescriptorAccess.rebuildIndex(descriptor);
                try {
                    updateDescriptor(resourceId, current.getVersion(), descriptor, arrives ? kind : ChangeKind.NONE);
                    if (arrives) {
                        return true;
                    }
                } catch (IResourceStore.ResourceModifiedException e) {
                    if (++refused >= ADVANCE_ATTEMPTS) {
                        throw e;
                    }
                }
            }
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceModifiedException e) {
            recordChange(newResource, kind);
            throw e;
        }
    }

    /** {@code resource}, which carries a version, naming {@code version}. */
    private static URI withVersion(URI resource, int version) {
        String uri = resource.toString();
        return URI.create(uri.substring(0, uri.lastIndexOf("version=") + "version=".length()) + version);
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
