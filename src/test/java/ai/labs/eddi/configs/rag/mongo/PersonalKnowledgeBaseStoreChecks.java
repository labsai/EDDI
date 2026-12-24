/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.mongo;

import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same checks on both databases. */
final class PersonalKnowledgeBaseStoreChecks {

    private PersonalKnowledgeBaseStoreChecks() {
    }

    static void roundTripAndInvariant(RagStore store) throws Exception {
        String id = store.create(PersonalKnowledgeBases.ownedBy("alice")).getId();
        RagConfiguration read = store.read(id, 1);
        assertEquals("alice", read.getOwner());
        assertEquals(KnowledgeBaseAudience.OWNER, read.getAudience());
        assertTrue(KnowledgeBaseAudience.readsPersonalAccount(read.getSources().getFirst()));

        RagConfiguration opened = store.read(id, 1);
        opened.setAudience(null);
        assertThrows(IllegalArgumentException.class, () -> store.update(id, 1, opened));
        RagConfiguration taken = store.read(id, 1);
        taken.setOwner("bob");
        assertThrows(IllegalArgumentException.class, () -> store.update(id, 1, taken));
        assertEquals(2, store.update(id, 1, store.read(id, 1)));
    }

    /**
     * A store whose storage runs {@code afterRead}, once, right after the next read
     * of a current version: where another node's write can land.
     */
    static final class Racing {
        final AtomicReference<Runnable> afterRead = new AtomicReference<>();
        IResourceStorage<RagConfiguration> storage;
        final RagStore store;

        @SuppressWarnings("unchecked")
        Racing(IResourceStorageFactory real, IDocumentBuilder documentBuilder) {
            store = new RagStore(new IResourceStorageFactory() {
                @Override
                public <T> IResourceStorage<T> create(String collectionName, IDocumentBuilder builder, Class<T> type, String... indexes) {
                    IResourceStorage<T> target = real.create(collectionName, builder, type, indexes);
                    storage = (IResourceStorage<RagConfiguration>) target;
                    return (IResourceStorage<T>) Proxy.newProxyInstance(IResourceStorage.class.getClassLoader(),
                            new Class<?>[]{IResourceStorage.class}, (proxy, method, args) -> {
                                Object result;
                                try {
                                    result = method.invoke(target, args);
                                } catch (InvocationTargetException e) {
                                    throw e.getCause();
                                }
                                if (method.getName().equals("read")) {
                                    Runnable hook = afterRead.getAndSet(null);
                                    if (hook != null) {
                                        hook.run();
                                    }
                                }
                                return result;
                            });
                }
            }, documentBuilder);
        }
    }

    /** A stale update on one node while another erases its owner. */
    static void staleUpdate(Racing racing, RagStore otherNode) throws Exception {
        String id = racing.store.create(PersonalKnowledgeBases.ownedBy("alice")).getId();
        RagConfiguration stale = racing.store.read(id, 1);
        racing.afterRead.set(() -> {
            try {
                otherNode.holdForErasure(id, "alice");
                otherNode.blankForErasure(id);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> racing.store.update(id, 1, stale));

        assertEquals(1, otherNode.getCurrentResourceId(id).getVersion());
        assertNull(otherNode.read(id, 1).getOwner());
        var archived = racing.storage.readHistory(id, 1);
        if (archived != null) {
            assertNull(archived.getData().getOwner(), "no history row names the owner either");
        }
    }

    /** An update that lands between the erasure's read and its write. */
    static void holdAfterAnUpdate(Racing racing, RagStore otherNode) throws Exception {
        String id = racing.store.create(PersonalKnowledgeBases.ownedBy("alice")).getId();
        racing.afterRead.set(() -> {
            try {
                otherNode.update(id, 1, otherNode.read(id, 1));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        racing.store.holdForErasure(id, "alice");

        assertEquals(2, otherNode.getCurrentResourceId(id).getVersion(), "the update is not rolled back");
        assertTrue(KnowledgeBaseAudience.isBeingErasedFor(otherNode.read(id, 2), "alice"));
    }

    static void erasure(RagStore store) throws Exception {
        String live = store.create(PersonalKnowledgeBases.ownedBy("alice")).getId();
        store.update(live, 1, store.read(live, 1));
        store.update(live, 2, store.read(live, 2));

        store.blankForErasure(live);

        assertEquals(3, store.getCurrentResourceId(live).getVersion());
        for (int version = 1; version <= 3; version++) {
            RagConfiguration blank = store.read(live, version);
            assertNull(blank.getOwner(), "version " + version);
            assertTrue(blank.getSources().isEmpty(), "version " + version);
            assertTrue(KnowledgeBaseAudience.isOwnerOnly(blank), "version " + version);
        }

        String deleted = store.create(PersonalKnowledgeBases.ownedBy("alice")).getId();
        store.delete(deleted, 1);
        assertEquals("alice", store.readNewestIncludingDeleted(deleted).getOwner());
        store.blankForErasure(deleted);
        assertNull(store.readNewestIncludingDeleted(deleted));
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.read(deleted, 1));
        store.blankForErasure(deleted);
    }
}
