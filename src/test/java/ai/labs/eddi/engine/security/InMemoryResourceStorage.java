/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.datastore.IResourceStorage;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A versioned, in-memory {@link IResourceStorage}: enough of the contract for
 * {@code HistorizedResourceStore} to create, update and read documents, so a
 * test can drive a real store class without a database. Ids are 24 hex
 * characters, the shape EDDI's URI parsing accepts.
 */
final class InMemoryResourceStorage<T> implements IResourceStorage<T> {

    private static final AtomicLong IDS = new AtomicLong(0xA0000000L);

    private record Resource<T>(String id, Integer version, T data, boolean deleted) implements IHistoryResource<T> {
        @Override
        public String getId() {
            return id;
        }

        @Override
        public Integer getVersion() {
            return version;
        }

        @Override
        public T getData() {
            return data;
        }

        @Override
        public boolean isDeleted() {
            return deleted;
        }
    }

    private final Map<String, Resource<T>> current = new HashMap<>();
    private final Map<String, Resource<T>> history = new HashMap<>();

    @Override
    public IResource<T> newResource(T content) {
        return new Resource<>(String.format("%024x", IDS.incrementAndGet()), 1, content, false);
    }

    @Override
    public IResource<T> newResource(String id, Integer version, T content) {
        return new Resource<>(id, version, content, false);
    }

    @Override
    public void store(IResource<T> resource) {
        current.put(resource.getId(), (Resource<T>) resource);
    }

    @Override
    public void createNew(IResource<T> resource) {
        store(resource);
    }

    @Override
    public IResource<T> read(String id, Integer version) {
        Resource<T> resource = current.get(id);
        return resource != null && resource.version().equals(version) ? resource : null;
    }

    @Override
    public void remove(String id) {
        current.remove(id);
    }

    @Override
    public void removeAllPermanently(String id) {
        current.remove(id);
        history.keySet().removeIf(key -> key.startsWith(id + ":"));
    }

    @Override
    public IHistoryResource<T> readHistory(String id, Integer version) {
        return history.get(id + ":" + version);
    }

    @Override
    public IHistoryResource<T> readHistoryLatest(String id) {
        return history.entrySet().stream().filter(e -> e.getKey().startsWith(id + ":")).map(Map.Entry::getValue)
                .max((a, b) -> Integer.compare(a.version(), b.version())).orElse(null);
    }

    @Override
    public IHistoryResource<T> newHistoryResourceFor(IResource<T> resource, boolean deleted) {
        Resource<T> stored = (Resource<T>) resource;
        return new Resource<>(stored.id(), stored.version(), stored.data(), deleted);
    }

    @Override
    public void store(IHistoryResource<T> historyResource) {
        history.put(historyResource.getId() + ":" + historyResource.getVersion(), (Resource<T>) historyResource);
    }

    @Override
    public boolean replaceIfUnchanged(IResource<T> replacement, IResource<T> expected) {
        if (current.get(expected.getId()) != expected) {
            return false;
        }
        store(replacement);
        return true;
    }

    @Override
    public boolean replaceHistoryIfUnchanged(IHistoryResource<T> replacement, IHistoryResource<T> expected) {
        if (readHistory(expected.getId(), expected.getVersion()) != expected) {
            return false;
        }
        store(replacement);
        return true;
    }

    @Override
    public boolean storeHistoryAndUpdateIfUnchanged(IResource<T> newResource, IResource<T> expected) {
        if (current.get(expected.getId()) != expected) {
            return false;
        }
        store(newHistoryResourceFor(expected, false));
        store(newResource);
        return true;
    }

    @Override
    public Integer getCurrentVersion(String id) {
        Resource<T> resource = current.get(id);
        return resource == null ? -1 : resource.version();
    }
}
