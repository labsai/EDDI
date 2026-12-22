/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.mongo;

import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;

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
