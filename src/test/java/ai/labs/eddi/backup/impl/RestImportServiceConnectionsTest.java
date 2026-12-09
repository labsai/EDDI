/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.changes.ChangeKind;
import java.util.Optional;
import ai.labs.eddi.backup.IZipArchive;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.IRestConnectionStore;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.NameClaim;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Withdrawal;
import ai.labs.eddi.configs.connections.names.InMemoryConnectionNameClaimStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.TemplateSyntaxMigrator;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What happens to the {@code connections/} directory of an archive.
 * <p>
 * Two rules, each with a test that fails without it: a connection of a name the
 * target already holds is never overwritten, and a document the deployment
 * refuses is a skipped item with its reason rather than a failed import. Both
 * are counted on the response, because a script restoring an agent has no
 * reason to read this instance's log.
 */
@DisplayName("RestImportService — connections")
@SharedWorkingDirTmp
class RestImportServiceConnectionsTest {

    private static final String AGENT_ORIGIN_ID = "aabb11112222333344445555";
    private static final String NEW_AGENT_ID = "ccdd11112222333344445555";
    private static final String ARCHIVED_CONNECTION_ID = "68a1b2c3d4e5f60718293a4b";
    private static final String CREATED_CONNECTION_ID = "68a1b2c3d4e5f60718293a4c";
    private static final String CREATED_CONNECTION_URI = "eddi://ai.labs.connection/connectionstore/connections/" + CREATED_CONNECTION_ID
            + "?version=1";

    private static final String JIRA_JSON = "{\"name\":\"jira\",\"authType\":\"STATIC\",\"binding\":\"SERVICE\","
            + "\"staticAuth\":{\"headerName\":\"Authorization\",\"valueTemplate\":\"Bearer ${vault:jira-token}\"},"
            + "\"baseUrlAllowlist\":[\"https://api.atlassian.com\"]}";

    private IZipArchive zipArchive;
    private IJsonSerialization jsonSerialization;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IRestConnectionStore restConnectionStore;
    private IConnectionStore connectionStore;
    private IAgentStore agentStore;
    private UpgradeExecutor upgradeExecutor;
    private RestImportService importService;
    private ResourceAccessGuard guard;
    /**
     * The name claims, as the database keeps them. Seeded with the claim the
     * connection store's create leaves behind for {@link #CREATED_CONNECTION_ID}.
     */
    private InMemoryConnectionNameClaimStore claims;

    private static final String EXISTING_CONNECTION_ID = "1111222233334444aaaabbbb";

    private static final String TARGET_AGENT_ID = "eeff11112222333344445555";

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        zipArchive = mock(IZipArchive.class);
        claims = new InMemoryConnectionNameClaimStore();
        claims.seed("default", "jira", "create-token", CREATED_CONNECTION_ID);
        jsonSerialization = mock(IJsonSerialization.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        restConnectionStore = mock(IRestConnectionStore.class);
        connectionStore = mock(IConnectionStore.class);
        var templateSyntaxMigrator = mock(TemplateSyntaxMigrator.class);
        when(templateSyntaxMigrator.migrate(anyString())).thenAnswer(inv -> inv.getArgument(0));

        upgradeExecutor = mock(UpgradeExecutor.class);
        // Creating connections is administrator-only, as over REST.
        guard = mock(ResourceAccessGuard.class);
        when(guard.isAdmin()).thenReturn(true);
        importService = new RestImportService(zipArchive, jsonSerialization, mock(IMigrationManager.class), documentDescriptorStore,
                templateSyntaxMigrator, mock(StructuralMatcher.class), upgradeExecutor, mock(IScheduleStore.class),
                mock(BackupMetrics.class), guard, mock(SpaceContext.class), mock(RagSourceIngestionService.class),
                true, false, Optional.empty());

        when(jsonSerialization.deserialize(anyString(), eq(AgentConfiguration.class)))
                .thenAnswer(inv -> mapper.readValue((String) inv.getArgument(0), AgentConfiguration.class));
        when(jsonSerialization.deserialize(anyString(), eq(DocumentDescriptor.class)))
                .thenAnswer(inv -> mapper.readValue((String) inv.getArgument(0), DocumentDescriptor.class));
        when(jsonSerialization.deserialize(anyString(), eq(ConnectionConfiguration.class)))
                .thenAnswer(inv -> mapper.readValue((String) inv.getArgument(0), ConnectionConfiguration.class));

        agentStore = mock(IAgentStore.class);
        when(agentStore.create(any())).thenReturn(resourceId(NEW_AGENT_ID, 1));
        when(documentDescriptorStore.getCurrentResourceId(NEW_AGENT_ID)).thenReturn(resourceId(NEW_AGENT_ID, 1));
        var agentDescriptor = new DocumentDescriptor();
        agentDescriptor.setResource(URI.create("eddi://ai.labs.agent/agentstore/agents/" + NEW_AGENT_ID + "?version=1"));
        when(documentDescriptorStore.readDescriptor(NEW_AGENT_ID, 1)).thenReturn(agentDescriptor);

        // The archive: an agent with no workflows, and one connection it references.
        doAnswer(inv -> {
            File dir = inv.getArgument(1);
            assertTrue(dir.mkdirs() || dir.isDirectory());
            Files.writeString(new File(dir, AGENT_ORIGIN_ID + ".agent.json").toPath(), "{\"workflows\":[]}");
            File connectionsDir = new File(dir, "connections");
            assertTrue(connectionsDir.mkdirs());
            Files.writeString(new File(connectionsDir, ARCHIVED_CONNECTION_ID + ".connection.json").toPath(), JIRA_JSON);
            return null;
        }).when(zipArchive).unzip(any(InputStream.class), any(File.class));
    }

    @Test
    @DisplayName("a connection the target does not have is created through the REST gate, with a descriptor")
    void createsAMissingConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertNull(response.getHeaderString("X-Connections-Skipped"), "nothing was skipped");
        var created = ArgumentCaptor.forClass(ConnectionConfiguration.class);
        verify(restConnectionStore).createConnection(created.capture());
        assertEquals("jira", created.getValue().getName());
        assertEquals("Bearer ${vault:jira-token}", created.getValue().getStaticAuth().getValueTemplate(),
                "the document travels as references — the target needs the same vault entry, never a value");
        // The store found no descriptor for the new document (the mock knows none),
        // so the import writes one: without it the name never resolves —
        // ${connection:jira} is found through the descriptor index, and no response
        // filter runs on an in-process call.
        verify(documentDescriptorStore).createDescriptor(eq(CREATED_CONNECTION_ID), eq(1), any(), any());
    }

    @Test
    @DisplayName("an editor's import does not create a connection — that takes eddi-admin, as over REST")
    void editorCannotCreateAConnection() throws Exception {
        when(guard.isAdmin()).thenReturn(false);
        // The name is free: no connection, and no claim of a create in flight.
        claims = new InMemoryConnectionNameClaimStore();
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus(), "the agent is still imported");
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        verify(restConnectionStore, never()).createConnection(any());
    }

    @Test
    @DisplayName("the descriptor the connection store wrote inside its name lock is not written a second time")
    void doesNotDuplicateTheDescriptorTheStoreWrote() throws Exception {
        // RestConnectionStore writes the descriptor itself, before the name lock is
        // released, so that a concurrent create can see the document. The import must
        // find that one and leave it alone rather than produce a second descriptor for
        // the same document.
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        var written = new DocumentDescriptor();
        written.setResource(URI.create(CREATED_CONNECTION_URI));
        when(documentDescriptorStore.readDescriptor(CREATED_CONNECTION_ID, 1)).thenReturn(written);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        verify(documentDescriptorStore, never()).createDescriptor(eq(CREATED_CONNECTION_ID), any(), any(), any());
    }

    @Test
    @DisplayName("a connection whose name the target already holds is skipped, never overwritten, and the skip is counted")
    void skipsAnExistingConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus(), "the agent is still imported");
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        verify(restConnectionStore, never()).createConnection(any());
        verify(restConnectionStore, never()).updateConnection(any(), any(), any());
    }

    @Test
    @DisplayName("a connection this deployment refuses is skipped with its reason, and the agent still lands")
    void skipsARefusedConnection() throws Exception {
        // The same 400 the REST boundary answers — here a PER_USER document on a
        // deployment without OIDC — must not become a failed import: the agent is
        // still worth having, and the refusal names what to fix.
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new BadRequestException("A PER_USER connection requires authorization.enabled=true."));

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        verify(agentStore).create(any());
        verify(documentDescriptorStore, never()).createDescriptor(eq(CREATED_CONNECTION_ID), any(), any(), any());
    }

    @Test
    @DisplayName("a name claim that cannot be taken (an outage, 503) fails the import instead of skipping the connection")
    void claimOutageFailsTheImport() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        claims = new InMemoryConnectionNameClaimStore();
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ServiceUnavailableException("Could not claim the connection name 'jira'", (Long) null, new IllegalStateException()));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a connection this import created is rolled back when a later resource fails")
    void rollsBackACreatedConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(documentDescriptorStore).deleteAllDescriptor(CREATED_CONNECTION_ID, ChangeKind.ROLLBACK);
    }

    @Test
    @DisplayName("a created connection whose response carries no resource URI fails the import, and the connection is found by name and rolled back")
    void missingResourceUriFailsTheImportAndRollsBack() throws Exception {
        // Before: logged, counted as imported, and left outside the transaction — a
        // connection nobody could roll back, on an import that reported success.
        when(connectionStore.idOfName("default", "jira")).thenReturn(null, CREATED_CONNECTION_ID);
        when(restConnectionStore.createConnection(any())).thenReturn(Response.status(201).build());

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a created connection whose descriptor cannot be written fails the import and is rolled back")
    void descriptorWriteFailureFailsTheImportAndRollsBack() throws Exception {
        // Without a descriptor ${connection:jira} never resolves, so the agent would
        // land with a reference to a connection that is there and invisible.
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        doThrow(new IllegalStateException("descriptor store down")).when(documentDescriptorStore).createDescriptor(eq(CREATED_CONNECTION_ID),
                eq(1), any(), any());

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(documentDescriptorStore).deleteAllDescriptor(CREATED_CONNECTION_ID, ChangeKind.ROLLBACK);
        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("strategy=upgrade creates the archive's missing connections before the upgrade writes configs that reference them")
    void upgradeImportsConnectionsFirst() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        when(upgradeExecutor.executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any())).thenReturn(upgraded());

        Response response;
        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null);
        }

        assertTrue(response.getStatus() < 300, "status " + response.getStatus());
        assertNull(response.getHeaderString("X-Connections-Skipped"));
        var order = inOrder(restConnectionStore, upgradeExecutor);
        order.verify(restConnectionStore).createConnection(any());
        order.verify(upgradeExecutor).executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any());
        verify(connectionStore, never()).deleteAllPermanently(any());
    }

    @Test
    @DisplayName("strategy=upgrade never overwrites an existing connection, and counts the skip")
    void upgradeSkipsAnExistingConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        when(upgradeExecutor.executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any())).thenReturn(upgraded());

        Response response;
        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null);
        }

        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        verify(restConnectionStore, never()).createConnection(any());
        verify(upgradeExecutor).executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("a connection strategy=upgrade created is removed again when the upgrade fails")
    void upgradeRollsBackACreatedConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        // The target changed before the upgrade's first write: nothing references it.
        when(upgradeExecutor.executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any()))
                .thenThrow(new ClientErrorException("the target agent changed", Response.Status.CONFLICT));

        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            WebApplicationException thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
            assertEquals(409, thrown.getResponse().getStatus());
        }

        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(documentDescriptorStore).deleteAllDescriptor(CREATED_CONNECTION_ID, ChangeKind.ROLLBACK);
    }

    @Test
    @DisplayName("strategy=upgrade whose second connection fails (503) before the upgrade started removes the first connection again")
    void upgradeConnectionPhaseFailureRollsBackTheFirstConnection() throws Exception {
        doAnswer(inv -> {
            File dir = inv.getArgument(1);
            assertTrue(dir.mkdirs() || dir.isDirectory());
            Files.writeString(new File(dir, AGENT_ORIGIN_ID + ".agent.json").toPath(), "{\"workflows\":[]}");
            File connectionsDir = new File(dir, "connections");
            assertTrue(connectionsDir.mkdirs());
            Files.writeString(new File(connectionsDir, ARCHIVED_CONNECTION_ID + ".connection.json").toPath(), JIRA_JSON);
            Files.writeString(new File(connectionsDir, "zzzzzzzzzzzzzzzzzzzzzzzz.connection.json").toPath(),
                    JIRA_JSON.replace("\"jira\"", "\"slack\""));
            return null;
        }).when(zipArchive).unzip(any(InputStream.class), any(File.class));
        when(connectionStore.idOfName(eq("default"), anyString())).thenReturn(null);
        when(restConnectionStore.createConnection(any())).thenAnswer(inv -> {
            ConnectionConfiguration c = inv.getArgument(0);
            if ("slack".equals(c.getName())) {
                throw new ServiceUnavailableException("Could not claim the connection name 'slack'", (Long) null, new IllegalStateException());
            }
            return Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build();
        });

        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            assertThrows(RuntimeException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
        }

        verify(upgradeExecutor, never()).executeUpgrade(any(), any(), any(), any(), anyBoolean(), any());
        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
    }

    @Test
    @DisplayName("a connection strategy=upgrade created is kept when the upgrade fails after it may have written: a workflow it wrote may "
            + "reference it")
    void upgradeFailingAfterItsWritesKeepsTheConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        when(upgradeExecutor.executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any()))
                .thenThrow(new RuntimeException("Agent config update failed: store down"));

        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
        }

        verify(connectionStore, never()).deleteAllPermanently(CREATED_CONNECTION_ID);
    }

    @Test
    @DisplayName("strategy=upgrade refuses agent settings the upgrade would refuse before it creates a connection")
    void upgradeRefusedSettingsCreateNoConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        doThrow(new BadRequestException("healthConfig.outcomes.order_confirmed")).when(upgradeExecutor)
                .checkAdoptedSettings(any(), eq(TARGET_AGENT_ID), any());

        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            assertThrows(BadRequestException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
        }

        verify(restConnectionStore, never()).createConnection(any());
        verify(upgradeExecutor, never()).executeUpgrade(any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("strategy=upgrade holds the check's decision through to the write: a target changed in between is a 409, and the connection is removed again")
    void upgradeOfATargetChangedAfterTheCheckIsAConflict() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        var checked = new UpgradeExecutor.AdoptionCheck(5, true);
        when(upgradeExecutor.checkAdoptedSettings(any(), eq(TARGET_AGENT_ID), any())).thenReturn(checked);
        when(upgradeExecutor.executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), eq(checked)))
                .thenThrow(new WebApplicationException("The target agent changed after the import was checked",
                        Response.status(Response.Status.CONFLICT).build()));

        WebApplicationException thrown;
        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        verify(upgradeExecutor).executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), eq(checked));
        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(documentDescriptorStore).deleteAllDescriptor(CREATED_CONNECTION_ID, ChangeKind.ROLLBACK);
    }

    // ==================== Reliance and rollback ====================

    @Test
    @DisplayName("a skipped connection is marked as relied on, so the import that created it can no longer roll it back")
    void skipMarksTheClaimAsReliedOn() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        NameClaim claim = claims.find("default", "jira").orElseThrow();
        assertTrue(claim.permanentlyReliedOn(), "the import landed: its reliance is confirmed");
        assertTrue(claim.reliants().isEmpty(), "and no longer provisional");
        // The other import's rollback now fails to withdraw it, and keeps it.
        assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
    }

    @Test
    @DisplayName("a connection being rolled back by the import that created it cannot be relied on: the import is a 409 and writes nothing")
    void skipOverAWithdrawingConnectionIsAConflict() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        assertEquals(Withdrawal.WITHDRAWN, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        WebApplicationException thrown;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("being removed again"), thrown.getMessage());
        verify(restConnectionStore, never()).createConnection(any());
        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a merge over a connection being rolled back is a 409 before it updates a matched live snippet")
    void mergeOverAWithdrawingConnectionLeavesTheSnippetsAlone() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        assertEquals(Withdrawal.WITHDRAWN, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        doAnswer(inv -> {
            File dir = inv.getArgument(1);
            assertTrue(dir.mkdirs() || dir.isDirectory());
            Files.writeString(new File(dir, AGENT_ORIGIN_ID + ".agent.json").toPath(), "{\"workflows\":[]}");
            File connectionsDir = new File(dir, "connections");
            assertTrue(connectionsDir.mkdirs());
            Files.writeString(new File(connectionsDir, ARCHIVED_CONNECTION_ID + ".connection.json").toPath(), JIRA_JSON);
            File snippetsDir = new File(dir, "snippets");
            assertTrue(snippetsDir.mkdirs());
            Files.writeString(new File(snippetsDir, "aaaa11112222333344445555.snippet.json").toPath(),
                    "{\"name\":\"cautious_mode\",\"content\":\"be careful\"}");
            return null;
        }).when(zipArchive).unzip(any(InputStream.class), any(File.class));
        IRestPromptSnippetStore restSnippetStore = mock(IRestPromptSnippetStore.class);
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.snippet/snippetstore/snippets/bbbb11112222333344445555?version=2"));
        when(restSnippetStore.readSnippetDescriptors("", 0, 0)).thenReturn(List.of(descriptor));
        // A live snippet of the archive's name, so the merge would update it.
        var existing = new PromptSnippet();
        existing.setName("cautious_mode");
        when(restSnippetStore.readSnippet("bbbb11112222333344445555", 2)).thenReturn(existing);
        var snippetStore = mock(IPromptSnippetStore.class);
        when(snippetStore.read("bbbb11112222333344445555", 2)).thenReturn(existing);

        WebApplicationException thrown;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore, IRestPromptSnippetStore.class, restSnippetStore, IPromptSnippetStore.class, snippetStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "merge", null, null, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        verify(restSnippetStore, never()).updateSnippet(any(), any(), any());
        verify(restSnippetStore, never()).createSnippet(any());
    }

    @Test
    @DisplayName("a merge whose agent carries a setting the agent write refuses (appearance.accentColor) is refused before any live "
            + "snippet or connection is written")
    void mergeWithARefusedPresentationSettingWritesNothing() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        doAnswer(inv -> {
            File dir = inv.getArgument(1);
            assertTrue(dir.mkdirs() || dir.isDirectory());
            Files.writeString(new File(dir, AGENT_ORIGIN_ID + ".agent.json").toPath(),
                    "{\"workflows\":[],\"appearance\":{\"accentColor\":\"red\"}}");
            File connectionsDir = new File(dir, "connections");
            assertTrue(connectionsDir.mkdirs());
            Files.writeString(new File(connectionsDir, ARCHIVED_CONNECTION_ID + ".connection.json").toPath(), JIRA_JSON);
            File snippetsDir = new File(dir, "snippets");
            assertTrue(snippetsDir.mkdirs());
            Files.writeString(new File(snippetsDir, "aaaa11112222333344445555.snippet.json").toPath(),
                    "{\"name\":\"cautious_mode\",\"content\":\"be careful\"}");
            return null;
        }).when(zipArchive).unzip(any(InputStream.class), any(File.class));
        IRestPromptSnippetStore restSnippetStore = mock(IRestPromptSnippetStore.class);

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore, IRestPromptSnippetStore.class, restSnippetStore)) {
            assertThrows(IllegalArgumentException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "merge", null, null, null));
        }

        verify(restSnippetStore, never()).updateSnippet(any(), any(), any());
        verify(restSnippetStore, never()).createSnippet(any());
        verify(restConnectionStore, never()).createConnection(any());
    }

    @Test
    @DisplayName("strategy=upgrade over a connection being rolled back is a 409 before the upgrade writes anything")
    void upgradeOverAWithdrawingConnectionIsAConflict() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        assertEquals(Withdrawal.WITHDRAWN, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        WebApplicationException thrown;
        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        verify(upgradeExecutor, never()).executeUpgrade(any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("a connection whose create has written the document but not yet recorded it on the claim is never an unmarked skip: "
            + "while it stays unrecorded the import is a 409")
    void skipOverAnUnrecordedCreateIsAConflict() throws Exception {
        claims.seed("default", "jira", "other-import", null);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        // This import's own create then arbitrates, and is refused: the other create
        // is still in flight.
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ClientErrorException("Another create of a connection named 'jira' is in progress", Response.Status.CONFLICT));

        WebApplicationException thrown;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("still in progress"), thrown.getMessage());
        verify(agentStore, never()).create(any());
        // Once the create records its connection, its rollback can still withdraw it:
        // nothing relied on it.
        assertTrue(claims.recordConnection("default", "jira", "other-import", EXISTING_CONNECTION_ID));
        assertEquals(Withdrawal.WITHDRAWN, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
    }

    @Test
    @DisplayName("a create that records its connection while the import waits is relied on, and its own rollback then keeps it")
    void skipWaitsForAnUnrecordedCreate() throws Exception {
        claims.seed("default", "jira", "other-import", null);
        // First look: the document exists, the claim does not name it yet. Second look,
        // after the pause: the other create has recorded its connection.
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID).thenAnswer(invocation -> {
            claims.recordConnection("default", "jira", "other-import", EXISTING_CONNECTION_ID);
            return EXISTING_CONNECTION_ID;
        });

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn());
        assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
    }

    @Test
    @DisplayName("a create that records its connection between a refused mark and the claim re-read is marked, never skipped unmarked")
    void skipMarksACreateRecordedBetweenMarkAndReread() throws Exception {
        claims = new InMemoryConnectionNameClaimStore() {
            private boolean first = true;

            @Override
            public synchronized Reliance markReliedOn(String tenantId, String name, String connectionId, String relianceToken) {
                Reliance reliance = super.markReliedOn(tenantId, name, connectionId, relianceToken);
                if (first) {
                    first = false;
                    // Refused (no connection recorded yet); the create records it right after.
                    assertEquals(Reliance.OTHER_HOLDER, reliance);
                    recordConnection(tenantId, name, "other-import", connectionId);
                }
                return reliance;
            }
        };
        claims.seed("default", "jira", "other-import", null);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn());
        assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
    }

    @Test
    @DisplayName("a claim left unrecorded by a create that crashed is taken over by this import's own create, which hands it to the "
            + "existing document; the import then relies on that document with a mark")
    void anUnrecordedClaimOfACrashedCreateIsRepairedAndMarked() throws Exception {
        claims.seed("default", "jira", "crashed-create", null);
        claims.markStale("default", "jira");
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        // RestConnectionStore: takes the stale claim over, finds the document that
        // predates its claim, backfills the claim to it and answers 409.
        when(restConnectionStore.createConnection(any())).thenAnswer(invocation -> {
            NameClaim stale = claims.find("default", "jira").orElseThrow();
            assertTrue(claims.takeOver(stale, "this-import", Duration.ZERO));
            assertTrue(claims.recordConnection("default", "jira", "this-import", EXISTING_CONNECTION_ID));
            throw new ClientErrorException("A connection named 'jira' already exists", Response.Status.CONFLICT);
        });

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn());
    }

    @Test
    @DisplayName("a connection that predates name claims is skipped as before: no rollback removes it")
    void skipOfAConnectionWithoutAClaim() throws Exception {
        claims = new InMemoryConnectionNameClaimStore();
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        verify(restConnectionStore, never()).createConnection(any());
    }

    @Test
    @DisplayName("a name whose claim no longer vouches for it, and whose connection is gone on the second look, is created by this import")
    void aConnectionRemovedWhileCheckedIsCreated() throws Exception {
        // Found, then gone on the second look: a withdrawal removes the descriptor
        // before it releases the claim.
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID, null, null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertNull(response.getHeaderString("X-Connections-Skipped"));
        verify(restConnectionStore).createConnection(any());
    }

    @Test
    @DisplayName("a create refused with 409 because another request created the name meanwhile relies on that connection")
    void aCreateLostToAConcurrentCreateReliesOnTheWinner() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(null, EXISTING_CONNECTION_ID);
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ClientErrorException("A connection named 'jira' already exists", Response.Status.CONFLICT));

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn(), "the winner's rollback must not remove what this import references");
    }

    @Test
    @DisplayName("a 409 from a create whose winner has no descriptor yet (another replica) is not relied on from the claim alone: once the "
            + "name resolves, the import relies on it")
    void aCreateLostToAnUnindexedCreateWaitsForTheName() throws Exception {
        claims.seed("default", "jira", "other-replica", EXISTING_CONNECTION_ID);
        // The winner's descriptor lands while this import asks again.
        when(connectionStore.idOfName("default", "jira")).thenReturn(null, null, null, EXISTING_CONNECTION_ID);
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ClientErrorException("A connection named 'jira' already exists", Response.Status.CONFLICT));

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn());
    }

    @Test
    @DisplayName("a 409 from a create whose name never resolves (its descriptor write may still fail) is a 409 for the import, and no "
            + "reliance is left on the claim")
    void aCreateLostToAnUnresolvedCreateIsAConflict() throws Exception {
        claims.seed("default", "jira", "other-replica", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ClientErrorException("A connection named 'jira' already exists", Response.Status.CONFLICT));

        WebApplicationException thrown;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        NameClaim claim = claims.find("default", "jira").orElseThrow();
        assertFalse(claim.reliedOn(), "nothing relies on a create that may still be removed");
        assertTrue(claim.reliants().isEmpty());
        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a name lookup that fails after a 409 fails the import, never a skip that leaves the configs unmarked")
    void aLookupFailureAfterAConflictFailsTheImport() throws Exception {
        claims.seed("default", "jira", "other-replica", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(null).thenThrow(new IResourceStore.ResourceStoreException("down"));
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ClientErrorException("A connection named 'jira' already exists", Response.Status.CONFLICT));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("an editor's import relies on an existing connection like any skip, so its creator's rollback keeps it")
    void editorImportReliesOnAnExistingConnection() throws Exception {
        when(guard.isAdmin()).thenReturn(false);
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        Response response;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            response = importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null);
        }

        assertEquals(201, response.getStatus());
        assertEquals("1", response.getHeaderString("X-Connections-Skipped"));
        assertTrue(claims.find("default", "jira").orElseThrow().permanentlyReliedOn());
        assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
        verify(restConnectionStore, never()).createConnection(any());
    }

    @Test
    @DisplayName("an editor's import over a create still in flight (a claim, no connection yet) is a 409, never an unmarked skip")
    void editorImportOverAnInFlightCreateIsAConflict() throws Exception {
        when(guard.isAdmin()).thenReturn(false);
        claims.seed("default", "jira", "other-replica", null);
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);

        WebApplicationException thrown;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        verify(restConnectionStore, never()).createConnection(any());
        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a 409 from a create still in flight elsewhere (claim without a connection) is a 409 for the import, never an unmarked skip")
    void aCreateLostToAnInFlightCreateIsAConflict() throws Exception {
        claims.seed("default", "jira", "other-replica", null);
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenThrow(new ClientErrorException("Another create of a connection named 'jira' is in progress", Response.Status.CONFLICT));

        WebApplicationException thrown;
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            thrown = assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        assertEquals(409, thrown.getResponse().getStatus());
        assertTrue(thrown.getMessage().contains("still in progress"), thrown.getMessage());
        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a claim store that cannot record the reliance fails the import instead of skipping unprotected")
    void aRelianceThatCannotBeRecordedFailsTheImport() throws Exception {
        claims = mock(InMemoryConnectionNameClaimStore.class);
        when(claims.markReliedOn(eq("default"), eq("jira"), eq(EXISTING_CONNECTION_ID), anyString()))
                .thenThrow(new IllegalStateException("claim store down"));
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(agentStore, never()).create(any());
    }

    @Test
    @DisplayName("a rollback withdraws the claim, deletes the connection and then releases the claim")
    void rollbackWithdrawsDeletesAndReleases() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(documentDescriptorStore).deleteAllDescriptor(CREATED_CONNECTION_ID, ChangeKind.ROLLBACK);
        assertTrue(claims.find("default", "jira").isEmpty(), "the name is free again");
    }

    @Test
    @DisplayName("a rollback keeps a connection another import relies on")
    void rollbackKeepsARelianceAnotherImportMarked() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any())).thenAnswer(inv -> {
            // Another import found the name taken right after this create and relies on it.
            assertEquals(IConnectionNameClaimStore.Reliance.MARKED, claims.markReliedOn("default", "jira", CREATED_CONNECTION_ID, "another-import"));
            return Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build();
        });
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore, never()).deleteAllPermanently(CREATED_CONNECTION_ID);
        verify(documentDescriptorStore, never()).deleteAllDescriptor(CREATED_CONNECTION_ID, ChangeKind.ROLLBACK);
        NameClaim claim = claims.find("default", "jira").orElseThrow();
        assertEquals(CREATED_CONNECTION_ID, claim.connectionId());
        assertTrue(claim.abandoned(), "left to the import relying on it");
        // That import rolls back too: the last reliance taken back withdraws it.
        assertTrue(claims.releaseReliance("default", "jira", CREATED_CONNECTION_ID, "another-import"));
    }

    @Test
    @DisplayName("an import that relied on a connection and then rolls back takes its reliance back: the creator can still remove it")
    void aFailedImportTakesItsRelianceBack() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        NameClaim claim = claims.find("default", "jira").orElseThrow();
        assertFalse(claim.reliedOn(), "nothing of the failed import references it");
        verify(connectionStore, never()).deleteAllPermanently(any());
        assertEquals(Withdrawal.WITHDRAWN, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
    }

    @Test
    @DisplayName("an import whose creator rolled back first and left the connection to it removes the connection when it rolls back too")
    void theLastFailedRelierRemovesAnAbandonedConnection() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        when(agentStore.create(any())).thenAnswer(inv -> {
            // The creator's rollback runs while this import is still writing: it finds
            // the connection relied on and leaves it to this import.
            assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
            throw new IResourceStore.ResourceStoreException("agent store down");
        });

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore).deleteAllPermanently(EXISTING_CONNECTION_ID);
        verify(documentDescriptorStore).deleteAllDescriptor(EXISTING_CONNECTION_ID, ChangeKind.ROLLBACK);
        assertTrue(claims.find("default", "jira").isEmpty(), "the name is free again");
    }

    @Test
    @DisplayName("a hand-off whose delete fails takes the withdrawal back, so the connection is held normally again")
    void aHandOffWhoseDeleteFailsIsCancelled() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        when(agentStore.create(any())).thenAnswer(inv -> {
            assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
            throw new IResourceStore.ResourceStoreException("agent store down");
        });
        doThrow(new IllegalStateException("connection store down")).when(connectionStore).deleteAllPermanently(EXISTING_CONNECTION_ID);

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        NameClaim claim = claims.find("default", "jira").orElseThrow();
        assertEquals(EXISTING_CONNECTION_ID, claim.connectionId());
        assertFalse(claim.withdrawing());
        verify(documentDescriptorStore, never()).deleteAllDescriptor(eq(EXISTING_CONNECTION_ID), any());
    }

    @Test
    @DisplayName("a rollback that cannot delete a config it created keeps its reliance: that config may still reference the connection, "
            + "so even an abandoned one is not removed")
    void aFailedCleanupKeepsTheReliance() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        // The agent lands, then its descriptor fails: the rollback deletes the agent,
        // and that delete fails too.
        doAnswer(inv -> {
            // Meanwhile the creator rolled back and left the connection to this import.
            assertEquals(Withdrawal.LEFT_TO_RELIERS, claims.withdraw("default", "jira", EXISTING_CONNECTION_ID));
            throw new IllegalStateException("descriptor store down");
        }).when(documentDescriptorStore).createDescriptor(eq(NEW_AGENT_ID), eq(1), any(), any());
        doThrow(new IllegalStateException("agent store down")).when(agentStore).deleteAllPermanently(NEW_AGENT_ID);

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(agentStore).deleteAllPermanently(NEW_AGENT_ID);
        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn(), "the reliance stays");
        verify(connectionStore, never()).deleteAllPermanently(any());
    }

    @Test
    @DisplayName("a rollback that cannot delete a config it created keeps the connection it created too: that config may reference it")
    void aFailedCleanupKeepsTheCreatedConnection() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        doThrow(new IllegalStateException("descriptor store down")).when(documentDescriptorStore).createDescriptor(eq(NEW_AGENT_ID), eq(1), any(),
                any());
        doThrow(new IllegalStateException("agent store down")).when(agentStore).deleteAllPermanently(NEW_AGENT_ID);

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(agentStore).deleteAllPermanently(NEW_AGENT_ID);
        verify(connectionStore, never()).deleteAllPermanently(CREATED_CONNECTION_ID);
        assertFalse(claims.find("default", "jira").orElseThrow().withdrawing(), "not withdrawn either");
    }

    @Test
    @DisplayName("a reliance that cannot be taken back stays: the rollback keeps the connection and does not fail")
    void aRelianceThatCannotBeTakenBackStays() throws Exception {
        claims = new InMemoryConnectionNameClaimStore() {
            @Override
            public synchronized boolean releaseReliance(String tenantId, String name, String connectionId, String relianceToken) {
                throw new IllegalStateException("claim store down");
            }
        };
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        assertTrue(claims.find("default", "jira").orElseThrow().reliedOn());
        verify(connectionStore, never()).deleteAllPermanently(any());
    }

    @Test
    @DisplayName("strategy=upgrade confirms its reliance when it lands, takes it back when the upgrade fails before its first write, and "
            + "keeps it after a later failure")
    void upgradeConfirmsOrTakesBackItsReliance() throws Exception {
        claims.seed("default", "jira", "other-import", EXISTING_CONNECTION_ID);
        when(connectionStore.idOfName("default", "jira")).thenReturn(EXISTING_CONNECTION_ID);
        when(upgradeExecutor.executeUpgrade(any(), eq(TARGET_AGENT_ID), any(), any(), anyBoolean(), any()))
                .thenThrow(new ClientErrorException("the target agent changed", Response.Status.CONFLICT))
                .thenThrow(new RuntimeException("Agent config update failed: store down")).thenReturn(upgraded());

        try (var cdi = stubCdi(IRestConnectionStore.class, restConnectionStore, IConnectionStore.class, connectionStore)) {
            assertThrows(WebApplicationException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
            assertFalse(claims.find("default", "jira").orElseThrow().reliedOn(), "the failed upgrade took its reliance back");

            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null));
            assertTrue(claims.find("default", "jira").orElseThrow().reliedOn(), "a workflow it wrote may reference it: kept");

            importService.importAgent(new ByteArrayInputStream(new byte[0]), "upgrade", null, TARGET_AGENT_ID, null);
        }

        assertTrue(claims.find("default", "jira").orElseThrow().permanentlyReliedOn(), "the upgrade that landed confirmed it");
    }

    @Test
    @DisplayName("a rollback keeps a created connection that has no claim, and one whose claim cannot be withdrawn")
    void rollbackKeepsWhatItCannotWithdraw() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));

        claims = new InMemoryConnectionNameClaimStore(); // no claim at all
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }
        claims = mock(InMemoryConnectionNameClaimStore.class);
        when(claims.withdraw(any(), any(), any())).thenThrow(new IllegalStateException("claim store down"));
        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        verify(connectionStore, never()).deleteAllPermanently(CREATED_CONNECTION_ID);
    }

    @Test
    @DisplayName("a rollback whose delete fails takes the withdrawal back, so the connection is held normally again")
    void rollbackCancelsAWithdrawalWhoseDeleteFailed() throws Exception {
        when(connectionStore.idOfName("default", "jira")).thenReturn(null);
        when(restConnectionStore.createConnection(any()))
                .thenReturn(Response.status(201).header("X-Resource-URI", CREATED_CONNECTION_URI).build());
        when(agentStore.create(any())).thenThrow(new IResourceStore.ResourceStoreException("agent store down"));
        doThrow(new IllegalStateException("connection store down")).when(connectionStore)
                .deleteAllPermanently(CREATED_CONNECTION_ID);

        try (var cdi = stubCdi(IAgentStore.class, agentStore, IRestConnectionStore.class, restConnectionStore, IConnectionStore.class,
                connectionStore)) {
            assertThrows(InternalServerErrorException.class,
                    () -> importService.importAgent(new ByteArrayInputStream(new byte[0]), "create", null, null, null));
        }

        var claim = claims.find("default", "jira").orElseThrow();
        assertEquals(CREATED_CONNECTION_ID, claim.connectionId());
        assertFalse(claim.withdrawing(), "a later import can rely on it again");
        verify(documentDescriptorStore, never()).deleteAllDescriptor(eq(CREATED_CONNECTION_ID), any());
    }

    private static UpgradeResult upgraded() {
        return new UpgradeResult(URI.create("eddi://ai.labs.agent/agentstore/agents/" + TARGET_AGENT_ID + "?version=2"), true, 1, 0, 0, List.of());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    /** Every store named, plus {@link #claims} as the name-claim store. */
    private AutoCloseable stubCdi(Object... classThenStore) {
        if (classThenStore.length % 2 != 0) {
            throw new IllegalArgumentException("stubCdi takes (interface, store) PAIRS");
        }
        var cdiMock = mockStatic(CDI.class);
        var cdi = mock(CDI.class);
        cdiMock.when(CDI::current).thenReturn(cdi);
        var claimInstance = (Instance<Object>) mock(Instance.class);
        when(cdi.select((Class) IConnectionNameClaimStore.class)).thenReturn(claimInstance);
        when(claimInstance.get()).thenReturn(claims);
        for (int index = 0; index < classThenStore.length; index += 2) {
            Class storeClass = (Class) classThenStore[index];
            Object store = classThenStore[index + 1];
            var instance = (Instance<Object>) mock(Instance.class);
            when(cdi.select(storeClass)).thenReturn(instance);
            when(instance.get()).thenReturn(store);
        }
        return cdiMock;
    }

    private static IResourceId resourceId(String id, int version) {
        return new IResourceId() {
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

}
