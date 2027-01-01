/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.memory.ConversationDescriptorStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Conversation descriptors without a memory — erasure and export, MongoDB and PostgreSQL alike")
class StrandedConversationDescriptorGdprParticipantTest extends MongoTestBase {

    private static final JsonSerialization SERIALIZATION = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    record Backend(String name, IResourceStorageFactory factory, Supplier<String> newId) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Arguments> backends() {
        return Stream.of(
                Arguments.of(new Backend("mongo", new MongoResourceStorageFactory(getDatabase()), () -> new ObjectId().toHexString())),
                Arguments.of(new Backend("postgres",
                        new PostgresResourceStorageFactory(PostgresTestBase.createDataSourceInstance(), SERIALIZATION),
                        () -> UUID.randomUUID().toString())));
    }

    private final Set<String> withMemory = new HashSet<>();

    private IConversationMemoryStore memories() throws Exception {
        var store = mock(IConversationMemoryStore.class);
        when(store.existingConversationIds(anyCollection())).thenAnswer(
                call -> call.<Collection<String>>getArgument(0).stream().filter(withMemory::contains).collect(Collectors.toSet()));
        return store;
    }

    private static ConversationDescriptor descriptor(String resource, String userId) {
        var descriptor = new ConversationDescriptor();
        descriptor.setResource(URI.create(resource));
        descriptor.setUserId(userId);
        descriptor.setTitle("Title of " + userId);
        return descriptor;
    }

    private static ConversationDescriptor conversation(String id, String userId) {
        return descriptor(IConversationDescriptorStore.resourceUri + id, userId);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("takes the person's own, live and soft-deleted, and leaves everything else")
    void takesExactlyTheirOwn(Backend backend) throws Exception {
        String person = "person-" + UUID.randomUUID();
        var store = new ConversationDescriptorStore(backend.factory(), new DocumentBuilder(SERIALIZATION));
        String live = backend.newId().get();
        store.createDescriptor(live, 0, conversation(live, person));
        String softDeleted = backend.newId().get();
        store.createDescriptor(softDeleted, 0, conversation(softDeleted, person));
        store.deleteDescriptor(softDeleted, 0);

        // Its memory decides whose it is, so the cascade's own steps handle it.
        String remembered = backend.newId().get();
        store.createDescriptor(remembered, 0, conversation(remembered, person));
        withMemory.add(remembered);
        // Somebody else's, which the person only created.
        String created = backend.newId().get();
        var others = conversation(created, "colleague");
        others.setCreatedByUserName(person);
        others.setCreatedBy(URI.create(person));
        store.createDescriptor(created, 0, others);
        // Named the person once; the newest version decides.
        String reassigned = backend.newId().get();
        store.createDescriptor(reassigned, 0, conversation(reassigned, person));
        store.updateDescriptor(reassigned, 0, conversation(reassigned, "colleague"));
        String longerName = backend.newId().get();
        store.createDescriptor(longerName, 0, conversation(longerName, person + "2"));
        String configuration = backend.newId().get();
        store.createDescriptor(configuration, 0, descriptor("eddi://ai.labs.llm/llmstore/llms/" + configuration, person));

        var participant = new StrandedConversationDescriptorGdprParticipant(store, memories());

        Map<?, ?> section = (Map<?, ?>) participant.export(person);
        assertNotNull(section);
        List<?> exported = (List<?>) section.get("conversations");
        assertEquals(Set.of(live, softDeleted), exported.stream().map(e -> ((Map<?, ?>) e).get("conversationId")).collect(Collectors.toSet()));
        assertEquals("Title of " + person, ((Map<?, ?>) exported.getFirst()).get("title"));

        assertEquals(2, participant.erase(person));

        assertNull(store.readNewestFromPrimary(live));
        assertNull(store.readNewestFromPrimary(softDeleted));
        for (String kept : List.of(remembered, created, reassigned, longerName, configuration)) {
            assertNotNull(store.readNewestFromPrimary(kept));
        }
        assertEquals(0, participant.erase(person));
        assertNull(participant.export(person));
    }

    @Test
    @DisplayName("one that cannot be deleted fails the step, and the others are still deleted")
    void failedDeleteFailsTheStep() throws Exception {
        var descriptors = mock(IConversationDescriptorStore.class);
        when(descriptors.findIdsByUserId("alice")).thenReturn(new LinkedHashSet<>(List.of("c1", "c2")));
        when(descriptors.readNewestFromPrimary(anyString())).thenAnswer(call -> conversation(call.getArgument(0), "alice"));
        doThrow(new IllegalStateException("db down")).when(descriptors).deleteAllDescriptor("c1");

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> new StrandedConversationDescriptorGdprParticipant(descriptors, memories()).erase("alice"));

        verify(descriptors).deleteAllDescriptor("c2");
    }

    @Test
    @DisplayName("nothing is deleted when it is not known which conversations have a memory")
    void unknownMemoriesDeleteNothing() throws Exception {
        var descriptors = mock(IConversationDescriptorStore.class);
        when(descriptors.findIdsByUserId("alice")).thenReturn(Set.of("c1"));
        when(descriptors.readNewestFromPrimary("c1")).thenReturn(conversation("c1", "alice"));
        var memories = mock(IConversationMemoryStore.class);
        when(memories.existingConversationIds(anyCollection())).thenThrow(new IllegalStateException("db down"));

        assertThrows(IllegalStateException.class, () -> new StrandedConversationDescriptorGdprParticipant(descriptors, memories).erase("alice"));

        verify(descriptors, never()).deleteAllDescriptor(anyString());
    }

    @Test
    @DisplayName("many are worked through in batches; an export says when it is cut off")
    void worksInBatches() throws Exception {
        int count = StrandedConversationDescriptorGdprParticipant.MAX_EXPORTED + 1;
        var descriptors = mock(IConversationDescriptorStore.class);
        when(descriptors.findIdsByUserId("alice"))
                .thenReturn(IntStream.range(0, count).mapToObj(i -> "c" + i).collect(Collectors.toCollection(LinkedHashSet::new)));
        when(descriptors.readNewestFromPrimary(anyString())).thenAnswer(call -> conversation(call.getArgument(0), "alice"));
        var memories = memories();
        var participant = new StrandedConversationDescriptorGdprParticipant(descriptors, memories);

        assertEquals(count, participant.erase("alice"));
        verify(memories, times(3))
                .existingConversationIds(argThat(ids -> ids.size() <= StrandedConversationDescriptorGdprParticipant.BATCH_SIZE));

        Object section = participant.export("alice");
        assertTrue(UserDataExport.isSectionTruncated(section));
        assertEquals(count - 1, ((List<?>) ((Map<?, ?>) section).get("conversations")).size());
    }
}
