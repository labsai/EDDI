/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.mongo.RagStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An erasure that fails part-way can be repeated until nothing is left: neither
 * the content nor the empty configuration that stands in for it is lost on the
 * way.
 */
class PersonalKnowledgeBaseErasureRetryTest {

    private static final String KB = "aabbccddee11223344550001";

    private final Map<Integer, RagConfiguration> history = new TreeMap<>();
    private Integer currentVersion;
    private RagConfiguration current;
    private boolean historyWritesFail;
    private Runnable afterRemoveHistory = () -> {
    };

    private RagStore store;
    private final RagSourceIngestionService sources = mock(RagSourceIngestionService.class);
    private PersonalKnowledgeBaseGdprParticipant participant;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        var factory = mock(IResourceStorageFactory.class, invocation -> storage());
        store = new RagStore(factory, mock(IDocumentBuilder.class));

        RagConfiguration first = PersonalKnowledgeBases.ownedBy("alice");
        history.put(1, first);
        currentVersion = 2;
        current = PersonalKnowledgeBases.ownedBy("alice");

        var descriptors = mock(IDocumentDescriptorStore.class);
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.rag/ragstore/rags/" + KB + "?version=2"));
        when(descriptors.readDescriptors(eq("ai.labs.rag"), any(), eq(0), anyInt(), eq(true))).thenReturn(List.of(descriptor));
        when(descriptors.getCurrentResourceId(KB)).thenThrow(new IResourceStore.ResourceNotFoundException("none"));
        participant = new PersonalKnowledgeBaseGdprParticipant(store, descriptors, sources);
    }

    /** An in-memory storage of the one knowledge base. */
    private Object storage() {
        return mock(IResourceStorage.class, invocation -> {
            Object[] args = invocation.getArguments();
            switch (invocation.getMethod().getName()) {
                case "primaryReads" :
                    return invocation.getMock();
                case "getCurrentVersion" :
                    return currentVersion == null ? -1 : currentVersion;
                case "newResource" :
                    return resource((Integer) args[1], (RagConfiguration) args[2], false);
                case "newHistoryResourceFor" :
                    var from = (IResourceStorage.IResource<RagConfiguration>) args[0];
                    return resource(from.getVersion(), from.getData(), true);
                case "store" :
                    var stored = (IResourceStorage.IResource<RagConfiguration>) args[0];
                    if (stored instanceof IResourceStorage.IHistoryResource) {
                        if (historyWritesFail) {
                            throw new IllegalStateException("database down");
                        }
                        history.putIfAbsent(stored.getVersion(), stored.getData());
                    } else {
                        currentVersion = stored.getVersion();
                        current = stored.getData();
                    }
                    return null;
                case "replaceIfUnchanged" :
                    var replacement = (IResourceStorage.IResource<RagConfiguration>) args[0];
                    currentVersion = replacement.getVersion();
                    current = replacement.getData();
                    return true;
                case "replaceHistory" :
                    var rewritten = (IResourceStorage.IHistoryResource<RagConfiguration>) args[0];
                    history.put(rewritten.getVersion(), rewritten.getData());
                    return null;
                case "createNew" :
                    var created = (IResourceStorage.IResource<RagConfiguration>) args[0];
                    currentVersion = created.getVersion();
                    current = created.getData();
                    return null;
                case "read" :
                    return currentVersion != null && currentVersion.equals(args[1]) ? resource(currentVersion, current, false) : null;
                case "readHistory" :
                    return history.containsKey(args[1]) ? resource((Integer) args[1], history.get(args[1]), true) : null;
                case "readHistoryLatest" :
                    if (history.isEmpty()) {
                        return null;
                    }
                    Integer latest = new ArrayList<>(history.keySet()).getLast();
                    return resource(latest, history.get(latest), true);
                case "removeAllPermanently" :
                    history.clear();
                    currentVersion = null;
                    current = null;
                    return null;
                case "removeHistory" :
                    history.clear();
                    afterRemoveHistory.run();
                    return null;
                default :
                    return null;
            }
        });
    }

    @SuppressWarnings("unchecked")
    private Object resource(Integer version, RagConfiguration data, boolean historic) throws Exception {
        var resource = historic ? mock(IResourceStorage.IHistoryResource.class) : mock(IResourceStorage.IResource.class);
        when(resource.getVersion()).thenReturn(version);
        when(resource.getData()).thenReturn(data);
        return resource;
    }

    @Test
    @DisplayName("a failed sweep leaves the knowledge base findable, and no writer takes it for the owner's")
    void repeatAfterTheSweepFailed() throws Exception {
        var calls = new ArrayList<RagConfiguration>();
        var ownerAtSweep = new ArrayList<String>();
        doAnswer(invocation -> {
            calls.add(invocation.getArgument(1));
            ownerAtSweep.add(current == null ? null : current.getOwner());
            if (calls.size() == 1) {
                throw new IllegalStateException("vector store down");
            }
            return Set.of();
        }).when(sources).eraseContent(eq(KB), any());

        assertThrows(IllegalStateException.class, () -> participant.erase("alice"));
        assertNotEquals("alice", ownerAtSweep.get(0), "an ingestion in flight must see that it is no longer hers");

        assertEquals(1, participant.erase("alice"), "the repeated erasure finds it again");
        assertNotNull(currentVersion, "the id stays");
        assertNull(current.getOwner());
        assertTrue(current.getSources().isEmpty());
        assertEquals("id", current.getStoreNamespace());
        history.values().forEach(version -> assertNull(version.getOwner()));
    }

    @Test
    @DisplayName("a replacement write that fails leaves the id with a record, and a repeat completes it")
    void failedReplacementWrite() throws Exception {
        historyWritesFail = true;
        assertThrows(Exception.class, () -> store.blankForErasure(KB));
        assertNotNull(currentVersion, "the knowledge base keeps a current record");

        historyWritesFail = false;
        store.blankForErasure(KB);
        assertEquals(2, currentVersion);
        assertNull(current.getOwner());
        assertEquals(KnowledgeBaseAudience.OWNER, current.getAudience());
        // The newest version is archived blank too (RagStore.blankForErasure).
        assertEquals(2, history.size());
        history.values().forEach(version -> {
            assertNull(version.getOwner());
            assertTrue(version.getSources().isEmpty());
        });
    }

    @Test
    @DisplayName("a history row a stale save archives while the history is rewritten does not keep the owner")
    void staleArchiveOfAnOlderVersionIsOverwritten() throws Exception {
        afterRemoveHistory = () -> history.put(1, PersonalKnowledgeBases.ownedBy("alice"));

        store.blankForErasure(KB);

        history.values().forEach(version -> assertNull(version.getOwner()));
    }
}
