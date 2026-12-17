/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AttachmentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.MemberShare;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoResourceStorage;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorage;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * WP 3.4 through the real stores: a group's {@code attachmentConfig} and a
 * discussion's member shares load back from MongoDB and PostgreSQL alike, and
 * documents without them load with them absent.
 */
@DisplayName("Member file sharing — store round trip (MongoDB and PostgreSQL)")
class GroupMemberSharePersistenceTest extends MongoTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();

    static Stream<Arguments> groupStores() {
        Supplier<AgentGroupStore> mongo = () -> new AgentGroupStore(new IResourceStorageFactory() {
            @Override
            public <T> IResourceStorage<T> create(String name, IDocumentBuilder builder, Class<T> type, String... indexes) {
                return new MongoResourceStorage<>(getDatabase(), "groups" + SEQ.incrementAndGet(), documentBuilder, type, indexes);
            }
        }, documentBuilder);
        Supplier<AgentGroupStore> postgres = () -> new AgentGroupStore(new IResourceStorageFactory() {
            @Override
            public <T> IResourceStorage<T> create(String name, IDocumentBuilder builder, Class<T> type, String... indexes) {
                return new PostgresResourceStorage<>(PostgresTestBase.createDataSourceInstance().get(), "groups" + SEQ.incrementAndGet(),
                        jsonSerialization, type, indexes);
            }
        }, documentBuilder);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    static Stream<Arguments> conversationStores() {
        Supplier<GroupConversationStore> mongo = () -> new GroupConversationStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
        Supplier<GroupConversationStore> postgres = () -> new GroupConversationStore(
                new PostgresResourceStorageFactory(PostgresTestBase.createDataSourceInstance(), jsonSerialization), null);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static AgentGroupConfiguration group(AttachmentConfig config) {
        var group = new AgentGroupConfiguration();
        group.setName("Readers");
        group.setStyle(DiscussionStyle.TASK_FORCE);
        group.setModeratorAgentId("mod");
        group.setMembers(List.of(new GroupMember("mod", "Moderator", 0, null), new GroupMember("a", "A", 1, null)));
        group.setAttachmentConfig(config);
        return group;
    }

    private static AttachmentConfig roundTrip(AgentGroupStore store, AttachmentConfig config) throws Exception {
        var id = store.create(group(config));
        return store.read(id.getId(), id.getVersion()).getAttachmentConfig();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("groupStores")
    @DisplayName("attachmentConfig: full, partial and absent blocks load back unchanged")
    void attachmentConfig(String backend, Supplier<AgentGroupStore> factory) throws Exception {
        AgentGroupStore store = factory.get();
        assertEquals(new AttachmentConfig(true, 7), roundTrip(store, new AttachmentConfig(true, 7)), backend);
        assertEquals(new AttachmentConfig(false, null), roundTrip(store, new AttachmentConfig(false, null)), backend);
        assertNull(roundTrip(store, null), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("member shares load back with their parts and deliveries; a discussion without them reads none")
    void memberShares(String backend, Supplier<GroupConversationStore> factory) throws Exception {
        GroupConversationStore store = factory.get();
        var part = new AttachmentSelector("6560a1b2c3d4e5f6a7b8c9d0", "4-7", "u2", "0123456789abcdef");
        var share = new MemberShare(part, "report.pdf", "application/pdf", 1_000L, "6560a1b2c3d4e5f6a7b8c901",
                List.of("6560a1b2c3d4e5f6a7b8c901", "6560a1b2c3d4e5f6a7b8c902"));
        var gc = new GroupConversation();
        gc.setGroupId("g-1");
        gc.setState(GroupConversationState.IN_PROGRESS);
        gc.setAttachmentSelectors(List.of(part));
        gc.setMemberShares(List.of(share));
        store.create(gc);

        GroupConversation after = store.read(gc.getId());
        assertEquals(List.of(share), after.getMemberShares(), backend);
        assertEquals(List.of(part), after.getAttachmentSelectors(), backend);

        var plain = new GroupConversation();
        plain.setGroupId("g-1");
        plain.setState(GroupConversationState.IN_PROGRESS);
        store.create(plain);
        assertNull(store.read(plain.getId()).getMemberShares(), backend);
    }
}
