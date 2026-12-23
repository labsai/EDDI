/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;

/**
 * Database-agnostic versioning layer on top of {@link IResourceStorage}.
 * <p>
 * Manages the current/history lifecycle:
 * <ul>
 * <li>Create - store as version 1</li>
 * <li>Update - archive current to history, create new version</li>
 * <li>Delete - archive with deleted flag, remove current</li>
 * <li>Read - try current, fall back to history</li>
 * </ul>
 * This class has <b>zero</b> database-specific dependencies.
 * <p>
 * Concurrent writers are decided by the storage's version-checked writes
 * ({@link IResourceStorage#storeHistoryAndUpdate storeHistoryAndUpdate},
 * {@link IResourceStorage#storeHistoryAndRemove storeHistoryAndRemove},
 * {@link IResourceStorage#storeIfCurrentVersion storeIfCurrentVersion}). Those
 * settle update against update, update against delete and delete against
 * delete. They do not settle a permanent removal against a write of the same id
 * on MongoDB: without a transaction, a {@link #delete} or {@link #update} that
 * read the resource before a {@link #deleteAllPermanently} ran to completion
 * then writes its history row (the tombstone, or the archived predecessor) into
 * an erased resource, and the erasure has already reported success. PostgreSQL
 * settles it in its transactions.
 * <p>
 * So {@link #update}, {@link #delete} and {@link #deleteAllPermanently} hold a
 * lock <em>per resource id</em>, one of {@value #LOCK_STRIPES} stripes chosen
 * by the id's hash, for their whole read-then-write sequence: same-id sequences
 * on this node run one after the other, and different ids contend only when
 * they share a stripe. Each call takes exactly one stripe and calls nothing but
 * the storage while holding it, so no two stripes are ever held together. The
 * lock is per JVM: a second node is not excluded, exactly as it was not by the
 * {@code synchronized} store-wide monitor this replaces.
 *
 * @param <T>
 *            the resource document type
 */
public class HistorizedResourceStore<T> implements IResourceStore<T> {

    static ResourceNotFoundException createResourceNotFoundException(String id, Integer version) {
        String message = "Resource not found. (id=%s, version=%s)";
        message = String.format(message, id, version);
        return new ResourceNotFoundException(message);
    }

    private static ResourceModifiedException createResourceAlreadyModifiedException(String id, Integer version) {
        String message = "Resource already modified. Local update is necessary. (id=%s, version=%s)";
        message = String.format(message, id, version);
        return new ResourceModifiedException(message);
    }

    /** A power of two, so {@link #stripeOf} spreads ids evenly. */
    static final int LOCK_STRIPES = 64;

    protected IResourceStorage<T> resourceStorage;

    private final ReentrantLock[] idLocks = new ReentrantLock[LOCK_STRIPES];

    public HistorizedResourceStore(IResourceStorage<T> resourceStore) {
        this.resourceStorage = resourceStore;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            idLocks[i] = new ReentrantLock();
        }
    }

    static int stripeOf(String id) {
        // Null-safe: deleteAllPermanently never checked its id, and the storage
        // treats a null id as naming nothing.
        return Math.floorMod(Objects.hashCode(id), LOCK_STRIPES);
    }

    protected final ReentrantLock lockFor(String id) {
        return idLocks[stripeOf(id)];
    }

    @Override
    public Integer update(String id, Integer version, T content) throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {

        checkNotNull(id, "id");
        checkNotNull(version, "version");
        checkNotNull(content, "content");

        var lock = lockFor(id);
        lock.lock();
        try {
            return updateLocked(id, version, content);
        } finally {
            lock.unlock();
        }
    }

    private Integer updateLocked(String id, Integer version, T content)
            throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {

        var resource = resourceStorage.read(id, version);

        checkIfFoundAndLatest(id, version, resource);

        var history = resourceStorage.newHistoryResourceFor(resource, false);

        try {
            Integer newVersion = resource.getVersion() + 1;
            var newResource = resourceStorage.newResource(resource.getId(), newVersion, content);
            // One unit of work: archiving the predecessor and storing the successor
            // must not be separable by a crash. Backends without transactions fall
            // back to history-first sequencing (see IResourceStorage).
            resourceStorage.storeHistoryAndUpdate(history, newResource, version);
            return newVersion;
        } catch (IOException e) {
            throw new ResourceStoreException(e.getLocalizedMessage(), e);
        }

    }

    @Override
    public IResourceStore.IResourceId create(T content) throws ResourceStoreException {
        checkNotNull(content, "content");

        try {
            var currentResource = resourceStorage.newResource(content);
            resourceStorage.store(currentResource);
            return currentResource;
        } catch (IOException e) {
            throw new ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public void delete(String id, Integer version) throws ResourceModifiedException, ResourceNotFoundException {

        checkNotNull(id, "id");
        checkNotNull(version, "version");

        var lock = lockFor(id);
        lock.lock();
        try {
            deleteLocked(id, version);
        } finally {
            lock.unlock();
        }
    }

    private void deleteLocked(String id, Integer version) throws ResourceModifiedException, ResourceNotFoundException {
        var resource = resourceStorage.read(id, version);

        checkIfFoundAndLatest(id, version, resource);

        var historyResource = resourceStorage.newHistoryResourceFor(resource, true);
        // One unit of work — otherwise a crash in between leaves the resource
        // archived as deleted while the live row is still there. Version-checked, so
        // an update that committed after the read above is refused rather than
        // erased (see IResourceStorage.storeHistoryAndRemove).
        resourceStorage.storeHistoryAndRemove(historyResource, id, version);
    }

    final void checkIfFoundAndLatest(String id, Integer version, IResourceStorage.IResource<?> resource)
            throws ResourceNotFoundException, ResourceModifiedException {

        if (resource == null) {
            var historyLatest = resourceStorage.readHistoryLatest(id);

            if (historyLatest == null || historyLatest.isDeleted() || version > historyLatest.getVersion()) {
                throw createResourceNotFoundException(id, version);
            }

            throw createResourceAlreadyModifiedException(id, version);
        }
    }

    @Override
    public void deleteAllPermanently(String id) {
        var lock = lockFor(id);
        lock.lock();
        try {
            resourceStorage.removeAllPermanently(id);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes the version history of {@code id} only while it has no current
     * version, under the same per-id lock as {@link #update} and {@link #delete},
     * so a same-node write of the id cannot fall between the check and the removal.
     * See {@link IResourceStorage#removeHistoryIfNoCurrentVersion} for the
     * cross-node limit on MongoDB.
     *
     * @return {@code false} when the id has a current version and nothing was
     *         removed
     */
    public boolean deleteHistoryIfNoCurrentVersion(String id) {
        checkNotNull(id, "id");
        var lock = lockFor(id);
        lock.lock();
        try {
            return resourceStorage.removeHistoryIfNoCurrentVersion(id);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether {@code id} has a current version, read from the primary
     * ({@link IResourceStorage#primaryReads()}): a caller that deletes on a "no"
     * must not take it from a lagging secondary that has not seen a delete — or a
     * write — yet.
     */
    public boolean hasCurrentVersionOnPrimary(String id) {
        checkNotNull(id, "id");
        return resourceStorage.primaryReads().getCurrentVersion(id) != -1;
    }

    /**
     * The current version of {@code id} and its content, both read from the primary
     * ({@link IResourceStorage#primaryReads()}), for a caller that deletes or
     * undeploys on what the content says.
     *
     * @return {@code null} when {@code id} has no current version
     * @throws ResourceStoreException
     *             when the content cannot be read, or kept changing while it was
     */
    public Map.Entry<Integer, T> readCurrentOnPrimary(String id) throws ResourceStoreException {
        checkNotNull(id, "id");
        IResourceStorage<T> primary = resourceStorage.primaryReads();
        for (int attempt = 0; attempt < 3; attempt++) {
            Integer version = primary.getCurrentVersion(id);
            if (version == null || version == -1) {
                return null;
            }
            IResourceStorage.IResource<T> resource = primary.read(id, version);
            if (resource != null) {
                try {
                    return Map.entry(version, resource.getData());
                } catch (IOException e) {
                    throw new ResourceStoreException("Unable to deserialize resource (id=%s, version=%s)".formatted(id, version), e);
                }
            }
            // A newer version replaced it between the two reads: read again.
        }
        throw new ResourceStoreException("The current version of resource " + id + " kept changing while it was read");
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(final String id) throws ResourceNotFoundException {

        checkNotNull(id, "id");

        final Integer version = resourceStorage.getCurrentVersion(id);

        if (version == -1) {
            throw new ResourceNotFoundException("No document found for id (" + id + ")");
        }

        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    /**
     * The newest version of {@code id}, a soft-deleted one included: the current
     * version while there is one, otherwise the newest version in history — after a
     * soft delete, the version that was deleted. Unlike
     * {@link #getCurrentResourceId}, this still answers for a soft-deleted
     * resource, whose last version {@link #readIncludingDeleted} can read.
     * <p>
     * Read from the primary ({@link IResourceStorage#primaryReads()}): a permanent
     * delete checks every version up to this one against the in-use guard and then
     * removes them all, so a lagging secondary that answered an older version left
     * the newer ones unchecked.
     *
     * @throws ResourceNotFoundException
     *             if no version is left at all: the resource never existed, or was
     *             deleted permanently
     */
    public Integer getNewestVersionIncludingDeleted(String id) throws ResourceNotFoundException {

        checkNotNull(id, "id");

        IResourceStorage<T> storage = resourceStorage.primaryReads();
        Integer current = storage.getCurrentVersion(id);
        if (current != -1) {
            return current;
        }
        var historyLatest = storage.readHistoryLatest(id);
        if (historyLatest == null) {
            throw new ResourceNotFoundException("No version left for id (" + id + ")");
        }
        return historyLatest.getVersion();
    }

    @Override
    public T read(String id, Integer version) throws ResourceNotFoundException, ResourceStoreException {

        checkNotNull(id, "id");
        checkNotNull(version, "version");

        IResourceStorage.IResource<T> current = resourceStorage.read(id, version);

        if (current == null) {
            var historyResource = resourceStorage.readHistory(id, version);

            if (historyResource == null || historyResource.isDeleted()) {
                throw createResourceNotFoundException(id, version);
            }

            current = historyResource;
        }

        try {
            return current.getData();
        } catch (IOException e) {
            String message = "Unable to deserialize resource (id=%s, version=%s)";
            message = String.format(message, id, version);
            throw new ResourceStoreException(message, e);
        }
    }

    @Override
    public T readIncludingDeleted(String id, Integer version) throws ResourceNotFoundException, ResourceStoreException {

        checkNotNull(id, "id");
        checkNotNull(version, "version");

        IResourceStorage.IResource<T> current = resourceStorage.read(id, version);

        if (current == null) {
            var historyResource = resourceStorage.readHistory(id, version);

            if (historyResource == null) {
                throw createResourceNotFoundException(id, version);
            }

            current = historyResource;
        }

        try {
            return current.getData();
        } catch (IOException e) {
            String message = "Unable to deserialize resource (id=%s, version=%s)";
            message = String.format(message, id, version);
            throw new ResourceStoreException(message, e);
        }
    }
}
