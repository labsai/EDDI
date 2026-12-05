/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.backup.IZipArchive;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.TemplateSyntaxMigrator;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import io.quarkus.security.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A knowledge base imported from an archive is written straight to the store,
 * past RestRagStore: its Google Drive sources are held to the same rule here —
 * the importer needs USE on each connection they name.
 */
@DisplayName("RestImportService — connections named by imported ingestion sources")
@SharedWorkingDirTmp
class RestImportServiceRagConnectionTest {

    private static final String ALLOWED = "drive-team-sa";
    private static final String FORBIDDEN = "drive-finance-sa";
    private static final String FORBIDDEN_ID = "c0ffee000000000000000002";

    private RestImportService importService;

    @BeforeEach
    void setUp() throws Exception {
        ResourceAccessGuard accessGuard = mock(ResourceAccessGuard.class);
        importService = new RestImportService(
                mock(IZipArchive.class), mock(IJsonSerialization.class),
                mock(IMigrationManager.class), mock(IDocumentDescriptorStore.class),
                mock(TemplateSyntaxMigrator.class), mock(StructuralMatcher.class),
                mock(UpgradeExecutor.class), mock(IScheduleStore.class), mock(BackupMetrics.class),
                accessGuard, mock(SpaceContext.class),
                mock(RagSourceIngestionService.class), true, false, Optional.empty());
        IConnectionStore connectionStore = mock(IConnectionStore.class);
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, ALLOWED)).thenReturn("c0ffee000000000000000001");
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, FORBIDDEN)).thenReturn(FORBIDDEN_ID);
        doThrow(new ForbiddenException("Access denied")).when(accessGuard).requireUseAccess(FORBIDDEN_ID, "connection");
        importService.useSourceConnectionAccess(new SourceConnectionAccess(connectionStore, accessGuard));
    }

    private static RagConfiguration knowledgeBase(String connection) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection(connection);
        drive.setSharedDriveId("0AdriveAAA");
        var source = new IngestionSource();
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        var config = new RagConfiguration();
        config.setName("kb");
        config.setSources(List.of(source));
        return config;
    }

    @Test
    @DisplayName("a Drive source on a connection the importer may not use fails the import")
    void forbiddenConnectionFailsTheImport() {
        assertThrows(ForbiddenException.class, () -> importService.prepareImportedRag(knowledgeBase(FORBIDDEN)));
    }

    @Test
    @DisplayName("a Drive source on a connection the importer may use is imported")
    void usableConnectionIsImported() {
        assertDoesNotThrow(() -> importService.prepareImportedRag(knowledgeBase(ALLOWED)));
    }

    @Test
    @DisplayName("a merge over a knowledge base naming a connection the importer may not use is refused before writing, "
            + "since its rollback could not write that version back")
    void mergeOverAnUnusableConnectionIsRefused() {
        assertThrows(ForbiddenException.class,
                () -> importService.requireRestorable(knowledgeBase(FORBIDDEN), "c0ffee000000000000000099"));
    }

    @Test
    @DisplayName("a merge over a knowledge base on a usable connection may go ahead")
    void mergeOverAUsableConnectionIsAllowed() {
        assertDoesNotThrow(() -> importService.requireRestorable(knowledgeBase(ALLOWED), "c0ffee000000000000000099"));
    }
}
