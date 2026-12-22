/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Naming a connection in an ingestion source is using it: EDIT on the knowledge
 * base is not enough, the caller needs USE on the connection.
 */
class SourceConnectionAccessTest {

    static final String ALLOWED = "drive-team-sa";
    static final String FORBIDDEN = "drive-finance-sa";
    static final String ALLOWED_ID = "c0ffee000000000000000001";
    static final String FORBIDDEN_ID = "c0ffee000000000000000002";

    private IConnectionStore connectionStore;
    private ResourceAccessGuard accessGuard;
    private SourceConnectionAccess access;

    @BeforeEach
    void setUp() throws Exception {
        connectionStore = mock(IConnectionStore.class);
        accessGuard = mock(ResourceAccessGuard.class);
        stubConnections(connectionStore, accessGuard);
        access = new SourceConnectionAccess(connectionStore, accessGuard);
    }

    /**
     * Two connections in the default tenant: the caller may use one and not the
     * other.
     */
    static void stubConnections(IConnectionStore connectionStore, ResourceAccessGuard accessGuard) throws Exception {
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, ALLOWED)).thenReturn(ALLOWED_ID);
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, FORBIDDEN)).thenReturn(FORBIDDEN_ID);
        doThrow(new ForbiddenException("Access denied")).when(accessGuard).requireUseAccess(FORBIDDEN_ID, "connection");
    }

    static IngestionSource driveSource(String connection) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection(connection);
        drive.setSharedDriveId("0AdriveAAA");
        var source = new IngestionSource();
        source.setId("src-drive");
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        return source;
    }

    static IngestionSource sharePointSource(String connection) {
        var library = new IngestionSource.Microsoft365FilesSource();
        library.setConnection(connection);
        library.setSite("contoso.sharepoint.com:/sites/HR");
        var source = new IngestionSource();
        source.setId("src-sharepoint");
        source.setName("policies");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        source.setMicrosoft365Files(library);
        return source;
    }

    @Test
    @DisplayName("a SharePoint source needs USE on its connection, and the refusal names its own field")
    void sharePointConnectionIsChecked() {
        assertEquals(Optional.empty(), access.refusalFor(sharePointSource(ALLOWED)));
        verify(accessGuard).requireUseAccess(ALLOWED_ID, "connection");

        String refusal = access.refusalFor(sharePointSource(FORBIDDEN)).orElseThrow();
        assertTrue(refusal.startsWith("microsoft365Files.connection of source 'policies'"), refusal);
        assertThrows(ForbiddenException.class, () -> access.requireMayUse(sharePointSource(FORBIDDEN)));
    }

    @Test
    @DisplayName("a source switched away from SharePoint does not need the connection its old block names")
    void leftoverSharePointBlockOnAnotherTypeIsIgnored() throws Exception {
        IngestionSource source = sharePointSource(FORBIDDEN);
        source.setType(IngestionSource.TYPE_UPLOAD);

        assertEquals(Optional.empty(), access.refusalFor(source));
        verify(connectionStore, never()).idOfName(anyString(), anyString());
    }

    @Test
    @DisplayName("a connection the caller may use passes")
    void usableConnectionPasses() {
        assertEquals(Optional.empty(), access.refusalFor(driveSource(ALLOWED)));
        verify(accessGuard).requireUseAccess(ALLOWED_ID, "connection");
    }

    @Test
    @DisplayName("a connection the caller may not use is refused")
    void forbiddenConnectionIsRefused() {
        Optional<String> refusal = access.refusalFor(driveSource(FORBIDDEN));

        assertTrue(refusal.isPresent());
        assertTrue(refusal.get().contains(FORBIDDEN), refusal.get());
        assertTrue(refusal.get().startsWith("googleDrive.connection of source 'handbook'"), refusal.get());
        assertThrows(ForbiddenException.class, () -> access.requireMayUse(driveSource(FORBIDDEN)));
    }

    @Test
    @DisplayName("a missing connection gets the same answer as a forbidden one")
    void missingAndForbiddenLookAlike() {
        String missing = access.refusalFor(driveSource("no-such-sa")).orElseThrow();
        String forbidden = access.refusalFor(driveSource(FORBIDDEN)).orElseThrow();

        assertEquals(forbidden.replace(FORBIDDEN, "X"), missing.replace("no-such-sa", "X"));
    }

    @Test
    @DisplayName("one forbidden source among several refuses the knowledge base")
    void anyForbiddenSourceRefusesTheKnowledgeBase() {
        var config = new RagConfiguration();
        config.setSources(List.of(driveSource(ALLOWED), driveSource(FORBIDDEN)));

        assertTrue(access.refusalFor(config).isPresent());
        assertThrows(ForbiddenException.class, () -> access.requireMayUseAll(config));
    }

    @Test
    @DisplayName("a connection that cannot be looked up is refused, not let through")
    void unreadableConnectionFailsClosed() throws Exception {
        when(connectionStore.idOfName(anyString(), anyString()))
                .thenThrow(new IResourceStore.ResourceStoreException("store down"));

        assertTrue(access.refusalFor(driveSource(ALLOWED)).isPresent());
    }

    @Test
    @DisplayName("an administrator, or a deployment without workspace enforcement, is not asked")
    void seesEverythingSkips() {
        when(accessGuard.seesEverything()).thenReturn(true);

        assertEquals(Optional.empty(), access.refusalFor(driveSource(FORBIDDEN)));
        verifyNoInteractions(connectionStore);
    }

    @Test
    @DisplayName("a source switched away from Google Drive does not need the connection its old block names")
    void leftoverDriveBlockOnAnotherTypeIsIgnored() throws Exception {
        IngestionSource source = driveSource(FORBIDDEN);
        source.setType(IngestionSource.TYPE_UPLOAD);

        assertEquals(Optional.empty(), access.refusalFor(source));
        verify(connectionStore, never()).idOfName(anyString(), anyString());
    }

    @Test
    @DisplayName("a source that names no connection is not checked")
    void sourceWithoutConnection() throws Exception {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setName("site");
        source.setWeb(web);

        assertEquals(Optional.empty(), access.refusalFor(source));
        verify(connectionStore, never()).idOfName(anyString(), anyString());
    }
}
