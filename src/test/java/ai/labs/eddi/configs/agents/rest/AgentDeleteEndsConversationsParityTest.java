/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.mongo.AgentStore;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ConfigChangeRecorder;
import ai.labs.eddi.configs.deployment.IDeploymentStorage;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.configs.deployment.mongo.DeploymentStore;
import ai.labs.eddi.configs.deployment.mongo.MongoDeploymentStorage;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.mongo.DocumentDescriptorStore;
import ai.labs.eddi.configs.rest.ResourceInUseGuard;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore.ResourceModifiedException;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresDeploymentStorage;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.internal.ConversationEndHarness;
import ai.labs.eddi.engine.memory.ConversationDescriptorStore;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.rest.RestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import org.bson.codecs.configuration.CodecRegistries;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.security.Principal;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Deleting an agent with {@code endAllActiveConversations=true} as its owner,
 * who is not an admin, with workspace enforcement on, on MongoDB and PostgreSQL
 * (#1571).
 * <p>
 * The conversations are ended after the agent is deleted, and ending them asks
 * the access guard for EDIT on that agent again. The answer comes from the
 * agent's descriptor, so it depends on what the delete leaves in the database.
 * Real here: the agent, descriptor, deployment, conversation and conversation
 * descriptor stores, both access guards, the in-use guard, the conversation
 * REST store and the conversation service. Mocked: the identity (a name without
 * roles), the running agents (none), and what these paths do not decide on —
 * workflows, schedules, capabilities, signing, the change log.
 */
@DisplayName("Agent delete by a non-admin owner ends its conversations — MongoDB and PostgreSQL alike")
class AgentDeleteEndsConversationsParityTest extends MongoTestBase {

    private static final JsonSerialization SERIALIZATION = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());
    private static final String OWNER = "agent-owner";
    private static final String ENVIRONMENT = Deployment.Environment.production.toString();

    /** The database-backed part of the wiring. */
    record Backend(String name, IResourceStorageFactory storage, IDeploymentStorage deployments, IConversationMemoryStore conversations) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Backend> backends() {
        var bsonMapper = new ObjectMapper(new BsonFactory().enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH));
        bsonMapper.registerModule(new JavaTimeModule());
        bsonMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(bsonMapper);
        var codecDatabase = getDatabase().withCodecRegistry(
                CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(), CodecRegistries.fromProviders(new JacksonProvider(bsonMapper))));
        var dataSource = PostgresTestBase.createDataSourceInstance();
        return Stream.of(
                new Backend("mongo", new MongoResourceStorageFactory(getDatabase()), new MongoDeploymentStorage(getDatabase(), documentBuilder),
                        new ConversationMemoryStore(codecDatabase)),
                new Backend("postgres", new PostgresResourceStorageFactory(dataSource, SERIALIZATION), new PostgresDeploymentStorage(dataSource),
                        new PostgresConversationMemoryStore(dataSource, SERIALIZATION)));
    }

    static Stream<Arguments> backendsAndDeleteKinds() {
        return backends().flatMap(backend -> Stream.of(Arguments.of(backend, false), Arguments.of(backend, true)));
    }

    @ParameterizedTest(name = "{0}, permanent={1}")
    @MethodSource("backendsAndDeleteKinds")
    @DisplayName("the agent is deleted, its open conversations are ENDED, one awaiting a human is left alone, nothing is reported as left open")
    void ownerDeleteEndsOpenConversations(Backend backend, boolean permanent) throws Exception {
        var wiring = new Wiring(backend, OWNER);
        String agentId = wiring.deployedAgent();
        String ready = wiring.conversation(agentId, ConversationState.READY);
        String inProgress = wiring.conversation(agentId, ConversationState.IN_PROGRESS);
        String awaitingHuman = wiring.conversation(agentId, ConversationState.AWAITING_HUMAN);

        var response = wiring.rest.deleteAgent(agentId, 1, permanent, false, true);

        assertEquals(200, response.getStatus());
        assertFalse(response.getHeaders().containsKey(RestAgentStore.CONVERSATIONS_LEFT_OPEN_HEADER),
                "every conversation that had to end was ended, so none may be reported as left open");
        assertThrows(ResourceNotFoundException.class, () -> wiring.agentStore.read(agentId, 1), "the agent is deleted");
        assertTrue(wiring.descriptorStore.readCurrentDescriptor(agentId).isDeleted(), "its descriptor says so");
        assertEquals(ConversationState.ENDED, backend.conversations().getConversationState(ready));
        assertEquals(ConversationState.ENDED, backend.conversations().getConversationState(inProgress));
        assertEquals(ConversationState.ENDED, wiring.descriptorState(ready), "the conversation's descriptor is marked too");

        assertEquals(ConversationState.AWAITING_HUMAN, backend.conversations().getConversationState(awaitingHuman));
        assertEquals(ConversationState.AWAITING_HUMAN, wiring.descriptorState(awaitingHuman));
        assertNotNull(backend.conversations().loadConversationMemorySnapshot(awaitingHuman).getHitlPauseReason(),
                "the pending approval keeps its bookmark");
    }

    @ParameterizedTest(name = "{0}, permanent={1}")
    @MethodSource("backendsAndDeleteKinds")
    @DisplayName("afterwards the owner can still list the deleted agent's leftover conversations and end them")
    void ownerEndsLeftoversAfterTheDelete(Backend backend, boolean permanent) throws Exception {
        var wiring = new Wiring(backend, OWNER);
        String agentId = wiring.deployedAgent();
        wiring.rest.deleteAgent(agentId, 1, permanent, false, true);
        // One that the delete could not end.
        String leftover = wiring.conversation(agentId, ConversationState.READY);

        var open = wiring.restConversations.getActiveConversations(agentId, null);
        var ended = wiring.restConversations.endActiveConversations(open, IConversationService.END_REASON_AGENT_DELETED);

        assertEquals(200, ended.getStatus());
        assertEquals(ConversationState.ENDED, backend.conversations().getConversationState(leftover));

        var stranger = new Wiring(backend, "somebody-else");
        assertThrows(ForbiddenException.class, () -> stranger.restConversations.getActiveConversations(agentId, null));
    }

    @ParameterizedTest(name = "{0}, permanent={1}")
    @MethodSource("backendsAndDeleteKinds")
    @DisplayName("a delete refused with 409 for a stale version ends no conversation")
    void staleDeleteEndsNothing(Backend backend, boolean permanent) throws Exception {
        var wiring = new Wiring(backend, OWNER);
        String agentId = wiring.deployedAgent();
        String ready = wiring.conversation(agentId, ConversationState.READY);
        // Someone saved the agent since: version 1 is still deployed, but not current.
        assertEquals(2, wiring.agentStore.update(agentId, 1, new AgentConfiguration()));

        Exception refused = assertThrows(Exception.class, () -> wiring.rest.deleteAgent(agentId, 1, permanent, false, true));

        if (refused instanceof WebApplicationException conflict) {
            assertEquals(409, conflict.getResponse().getStatus());
        } else {
            // Answered as 409 by the exception mapper of the REST layer.
            assertEquals(ResourceModifiedException.class, refused.getClass());
        }
        assertEquals(ConversationState.READY, backend.conversations().getConversationState(ready));
        assertEquals(ConversationState.READY, wiring.descriptorState(ready));
        assertNotNull(wiring.agentStore.read(agentId, 2), "the agent is still there");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("control: enforcement is on — someone else's delete is refused and ends nothing")
    void anotherUserIsRefused(Backend backend) throws Exception {
        var owner = new Wiring(backend, OWNER);
        String agentId = owner.deployedAgent();
        String ready = owner.conversation(agentId, ConversationState.READY);

        var stranger = new Wiring(backend, "somebody-else");
        assertThrows(ForbiddenException.class, () -> stranger.rest.deleteAgent(agentId, 1, false, false, true));

        assertEquals(ConversationState.READY, backend.conversations().getConversationState(ready));
        assertNotNull(owner.agentStore.read(agentId, 1));
    }

    /**
     * The stores and guards behind an agent delete, for one caller on one database.
     */
    private static final class Wiring {
        private final Backend backend;
        private final IAgentStore agentStore;
        private final DocumentDescriptorStore descriptorStore;
        private final ConversationDescriptorStore conversationDescriptorStore;
        private final IDeploymentStore deploymentStore;
        private final RestAgentStore rest;
        private final RestConversationStore restConversations;

        @SuppressWarnings("unchecked")
        Wiring(Backend backend, String caller) throws Exception {
            this.backend = backend;
            var workflowStore = mock(IWorkflowStore.class);
            descriptorStore = new DocumentDescriptorStore(backend.storage(), documentBuilder, mock(ConfigChangeRecorder.class));
            conversationDescriptorStore = new ConversationDescriptorStore(backend.storage(), documentBuilder);
            agentStore = new AgentStore(backend.storage(), documentBuilder, descriptorStore, () -> workflowStore);
            deploymentStore = new DeploymentStore(backend.deployments());

            Principal principal = mock(Principal.class);
            when(principal.getName()).thenReturn(caller);
            SecurityIdentity identity = mock(SecurityIdentity.class);
            when(identity.getPrincipal()).thenReturn(principal);

            var settings = new WorkspaceSettings(true, true, "groups", null, Optional.empty());
            assertTrue(settings.isEnforcing(), "workspace enforcement is on");
            var ownership = new OwnershipValidator(true);
            var accessGuard = new ResourceAccessGuard(identity, ownership, new SpaceContext(identity, settings), settings, descriptorStore);

            Instance<IAttachmentStore> noAttachments = mock(Instance.class);
            restConversations = new RestConversationStore(descriptorStore, conversationDescriptorStore, backend.conversations(),
                    new ConversationEndHarness(backend.conversations()).service, null, mock(IRuntime.class),
                    new ConversationAccessGuard(identity, ownership, conversationDescriptorStore), accessGuard, -1, -1, noAttachments);
            var inUseGuard = new ResourceInUseGuard(agentStore, workflowStore, deploymentStore, descriptorStore, backend.conversations(),
                    restConversations, accessGuard);

            var agentFactory = mock(IAgentFactory.class);
            when(agentFactory.getAllDeployedAgents(any())).thenReturn(List.of());
            rest = new RestAgentStore(agentStore, mock(IRestWorkflowStore.class), descriptorStore, mock(IJsonSchemaCreator.class),
                    mock(IScheduleStore.class), mock(CapabilityRegistryService.class), deploymentStore, accessGuard,
                    mock(AgentSigningService.class), agentFactory, "default", mock(AgentCascadeService.class), inUseGuard);
        }

        /** An agent of {@link #OWNER} at version 1, deployed. */
        String deployedAgent() throws Exception {
            String agentId = agentStore.create(new AgentConfiguration()).getId();
            var descriptor = new DocumentDescriptor();
            descriptor.setResource(agentUri(agentId));
            descriptor.setOwnerId(OWNER);
            descriptorStore.createDescriptor(agentId, 1, descriptor, ChangeKind.CREATE);
            deploymentStore.setDeploymentInfo(ENVIRONMENT, agentId, 1, DeploymentStatus.deployed);
            return agentId;
        }

        String conversation(String agentId, ConversationState state) throws Exception {
            String conversationId = ConversationEndHarness.seed(backend.conversations(), state, agentId);
            var descriptor = new ConversationDescriptor();
            descriptor.setResource(URI.create("eddi://ai.labs.conversation/conversationstore/conversations/" + conversationId + "?version=0"));
            descriptor.setAgentResource(agentUri(agentId));
            descriptor.setConversationState(state);
            conversationDescriptorStore.createDescriptor(conversationId, 0, descriptor);
            return conversationId;
        }

        ConversationState descriptorState(String conversationId) throws Exception {
            return conversationDescriptorStore.readDescriptor(conversationId, 0).getConversationState();
        }

        private static URI agentUri(String agentId) {
            return URI.create("eddi://ai.labs.agent/agentstore/agents/" + agentId + "?version=1");
        }
    }
}
