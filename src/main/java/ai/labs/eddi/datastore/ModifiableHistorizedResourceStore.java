/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.utils.RuntimeUtilities;

import java.io.IOException;
import java.util.function.UnaryOperator;

/**
 * Extended version of {@link HistorizedResourceStore} that supports in-place
 * modification (set) and explicit ID creation.
 * <p>
 * Used by descriptor stores and other stores that need to update specific
 * versions without creating a new version.
 *
 * @param <T>
 *            the resource document type
 */
public class ModifiableHistorizedResourceStore<T> extends HistorizedResourceStore<T> {
    public ModifiableHistorizedResourceStore(IResourceStorage<T> resourceStore) {
        super(resourceStore);
        this.resourceStorage = resourceStore;
    }

    /**
     * Rewrites version {@code version} of a resource in place, without creating a
     * new version.
     * <p>
     * Two defects used to hide here. Writing the <em>current</em> version replaced
     * the row by id alone, so an update that committed between the read and the
     * write was overwritten with the older content — the resource rolled back to
     * {@code version} while the caller's view said nothing had happened. It is now
     * version-checked, and a version that turns out to have moved into history is
     * written there instead. Writing a <em>historized</em> version went through the
     * archive's insert-if-absent path and was therefore a silent no-op that still
     * answered success; it now rewrites the history row.
     *
     * @throws IResourceStore.ResourceNotFoundException
     *             if the version does not exist, or the resource was deleted
     */
    public Integer set(String id, Integer version, T content) throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(content, "content");

        try {
            IResourceStorage.IResource<T> updatedResource = resourceStorage.newResource(id, version, content);
            if (resourceStorage.read(id, version) != null) {
                try {
                    resourceStorage.storeIfCurrentVersion(updatedResource, version);
                    return version;
                } catch (IResourceStore.ResourceModifiedException e) {
                    // Moved on since the read: the version is history now — write it there,
                    // never over the newer current row.
                }
            }

            IResourceStorage.IHistoryResource<T> historyLatest = resourceStorage.readHistoryLatest(id);
            if (historyLatest == null || historyLatest.isDeleted() || version > historyLatest.getVersion()) {
                throw createResourceNotFoundException(id, version);
            }
            IResourceStorage.IHistoryResource<T> historized = resourceStorage.readHistory(id, version);
            if (historized == null || historized.isDeleted()) {
                throw createResourceNotFoundException(id, version);
            }
            if (!resourceStorage.replaceHistory(resourceStorage.newHistoryResourceFor(updatedResource, false))) {
                throw createResourceNotFoundException(id, version);
            }
            return version;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    /** How often a conditional write reads the row again before it gives up. */
    static final int MAX_CONDITIONAL_WRITE_ATTEMPTS = 10;

    /**
     * Reads version {@code version}, applies {@code change} to it and writes the
     * result in place, only while the stored row is still the one that was read; on
     * a mismatch the row is read again and {@code change} applied to what is stored
     * now. So a change made meanwhile, to the version's content or by moving it
     * into history, is never written over.
     *
     * @param change
     *            called once per attempt, each time with a fresh copy, under this
     *            store's lock on the id: it must only compute. {@code null} writes
     *            nothing
     * @param currentOnly
     *            refuse a version that is not the current one, instead of rewriting
     *            its history row
     * @return what was written, or {@code null} when {@code change} declined
     * @throws IResourceStore.ResourceModifiedException
     *             with {@code currentOnly}, when {@code version} is history
     * @throws IResourceStore.ResourceNotFoundException
     *             if the version does not exist, or the resource was deleted
     * @throws IResourceStore.ResourceStoreException
     *             also when the row kept changing for
     *             {@value #MAX_CONDITIONAL_WRITE_ATTEMPTS} attempts
     */
    public T modify(String id, Integer version, UnaryOperator<T> change, boolean currentOnly)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(change, "change");

        var lock = lockFor(id);
        lock.lock();
        try {
            for (int attempt = 0; attempt < MAX_CONDITIONAL_WRITE_ATTEMPTS; attempt++) {
                IResourceStorage.IResource<T> current = resourceStorage.read(id, version);
                if (current == null && currentOnly) {
                    checkIfFoundAndLatest(id, version, null);
                }
                IResourceStorage.IHistoryResource<T> history = current == null ? readLiveHistory(id, version) : null;
                T written = change.apply((current != null ? current : history).getData());
                if (written == null) {
                    return null;
                }
                IResourceStorage.IResource<T> replacement = resourceStorage.newResource(id, version, written);
                boolean landed = current != null
                        ? resourceStorage.replaceIfUnchanged(replacement, current)
                        : resourceStorage.replaceHistoryIfUnchanged(resourceStorage.newHistoryResourceFor(replacement, false), history);
                if (landed) {
                    return written;
                }
            }
            throw keptChanging(id, version);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * As {@link #update(String, Integer, Object)}, with the new version computed
     * from the row it supersedes: {@code change} gets that row's content and
     * returns the successor's, and the write lands only while the row is unchanged
     * (read again and recomputed otherwise). An in-place rewrite of the current
     * version is therefore never undone by the next one, nor missing from the
     * archived predecessor.
     *
     * @param change
     *            as for {@link #modify}, except that it may not decline
     */
    public Integer update(String id, Integer version, UnaryOperator<T> change)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(change, "change");

        var lock = lockFor(id);
        lock.lock();
        try {
            for (int attempt = 0; attempt < MAX_CONDITIONAL_WRITE_ATTEMPTS; attempt++) {
                IResourceStorage.IResource<T> current = resourceStorage.read(id, version);
                checkIfFoundAndLatest(id, version, current);
                int newVersion = version + 1;
                T successor = change.apply(current.getData());
                RuntimeUtilities.checkNotNull(successor, "content");
                if (resourceStorage.storeHistoryAndUpdateIfUnchanged(resourceStorage.newResource(id, newVersion, successor), current)) {
                    return newVersion;
                }
            }
            throw keptChanging(id, version);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    private IResourceStorage.IHistoryResource<T> readLiveHistory(String id, Integer version) throws IResourceStore.ResourceNotFoundException {
        IResourceStorage.IHistoryResource<T> latest = resourceStorage.readHistoryLatest(id);
        if (latest == null || latest.isDeleted() || version > latest.getVersion()) {
            throw createResourceNotFoundException(id, version);
        }
        IResourceStorage.IHistoryResource<T> history = resourceStorage.readHistory(id, version);
        if (history == null || history.isDeleted()) {
            throw createResourceNotFoundException(id, version);
        }
        return history;
    }

    private static IResourceStore.ResourceStoreException keptChanging(String id, Integer version) {
        return new IResourceStore.ResourceStoreException(
                "Resource kept changing while it was written, nothing was written. Try again. (id=%s, version=%s)".formatted(id, version));
    }

    public IResourceStore.IResourceId create(final String id, final Integer version, T content) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(content, "content");

        try {
            IResourceStorage.IResource<T> currentResource = resourceStorage.newResource(id, version, content);
            resourceStorage.store(currentResource);
            return currentResource;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    public IResourceStore.IResourceId createNew(final String id, final Integer version, T content) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(content, "content");

        try {
            IResourceStorage.IResource<T> currentResource = resourceStorage.newResource(id, version, content);
            resourceStorage.createNew(currentResource);
            return currentResource;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

}
