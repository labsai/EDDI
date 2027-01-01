/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.IngestionSource.Microsoft365FilesSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Save-time validation of a {@code microsoft365Files} source.
 */
class Microsoft365FilesSourceValidationTest {

    private static IngestionSource source(Consumer<Microsoft365FilesSource> configure) {
        var block = new Microsoft365FilesSource();
        block.setConnection("graph-app");
        block.setSite("contoso.sharepoint.com:/sites/HR");
        configure.accept(block);
        var source = new IngestionSource();
        source.setName("hr");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        source.setMicrosoft365Files(block);
        return source;
    }

    private static String refusal(Consumer<Microsoft365FilesSource> configure) {
        return assertThrows(IllegalArgumentException.class, () -> source(configure).validate()).getMessage();
    }

    @Test
    void aSiteOrADriveIdIsValid() {
        assertDoesNotThrow(() -> source(block -> {
        }).validate());
        assertDoesNotThrow(() -> source(block -> block.setSite("contoso.sharepoint.com")).validate(), "the root site");
        assertDoesNotThrow(() -> source(block -> block.setSite("contoso.sharepoint.com:/sites/Équipe RH (Paris) & Co")).validate(),
                "letters beyond ASCII and the punctuation SharePoint site names use");
        assertDoesNotThrow(() -> source(block -> {
            block.setSite(null);
            block.setDriveId("b!AbC-123_x.y");
        }).validate());
    }

    @Test
    void theBlockIsRequired() {
        var source = new IngestionSource();
        source.setName("hr");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        assertTrue(assertThrows(IllegalArgumentException.class, source::validate).getMessage().contains("microsoft365Files"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "tenant/graph-app", "-x", "a b"})
    void theConnectionMustBeAConnectionName(String connection) {
        assertTrue(refusal(block -> block.setConnection(connection.isEmpty() ? null : connection)).contains("connection"));
    }

    @Test
    void exactlyOneOfSiteAndDriveId() {
        assertTrue(refusal(block -> block.setDriveId("b!x")).contains("exactly one"));
        assertTrue(refusal(block -> block.setSite(null)).contains("exactly one"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"contoso.sharepoint.com:/sites/../admin", "https://contoso.sharepoint.com/sites/HR",
            "contoso.sharepoint.com:/sites/HR?x=1", "contoso.sharepoint.com:/sites/HR#a", "contoso.sharepoint.com:/sites/%2e%2e"})
    void aSiteThatCouldEscapeItsPathIsRefused(String site) {
        assertTrue(refusal(block -> block.setSite(site)).contains("site"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"b!x/../y", "b!x?y", "b!x y", "..", "."})
    void aDriveIdThatIsNotAnIdIsRefused(String driveId) {
        assertTrue(refusal(block -> {
            block.setSite(null);
            block.setDriveId(driveId);
        }).contains("driveId"));
    }

    @Test
    void driveNameBelongsToASite() {
        assertTrue(refusal(block -> {
            block.setSite(null);
            block.setDriveId("b!x");
            block.setDriveName("Documents");
        }).contains("driveName"));
        assertEquals("Documents", new Microsoft365FilesSource().driveNameOrDefault());
    }

    @Test
    void limitsAreBounded() {
        assertTrue(refusal(block -> block.setMaxFiles(0)).contains("maxFiles"));
        assertTrue(refusal(block -> block.setMaxFileBytes(51L * 1024 * 1024)).contains("maxFileBytes"));
    }

    @Test
    void captureAclIsRefusedNotIgnored() {
        assertTrue(refusal(block -> block.setCaptureAcl(true)).contains("captureAcl"));
        assertDoesNotThrow(() -> source(block -> block.setCaptureAcl(false)).validate());
    }

    @Test
    void aTypeChangeIsADifferentSource() {
        var sharepoint = source(block -> {
        });
        var web = new IngestionSource();
        web.setType(null);
        assertFalse(sharepoint.sameTypeAs(web), "web (the default type) is not microsoft365Files");
        assertTrue(sharepoint.sameTypeAs(source(block -> block.setSite("x.sharepoint.com"))));
        assertFalse(sharepoint.sameTypeAs(null));
    }

    @Test
    void webAndSitemapAreOneKindOfSource() {
        var web = new IngestionSource();
        var sitemap = new IngestionSource();
        sitemap.setType(IngestionSource.TYPE_SITEMAP);
        var upload = new IngestionSource();
        upload.setType(IngestionSource.TYPE_UPLOAD);
        assertTrue(web.sameTypeAs(sitemap), "a website narrowed to its sitemaps keeps the pages it holds");
        assertTrue(sitemap.sameTypeAs(web));
        assertFalse(sitemap.sameTypeAs(upload));
    }

    @Test
    void theLibraryNameIsTrimmed() {
        var block = new IngestionSource.Microsoft365FilesSource();
        block.setDriveName(" Policies ");
        assertEquals("Policies", block.driveNameOrDefault());
        block.setDriveName("  ");
        assertEquals("Documents", block.driveNameOrDefault());
    }

    @Test
    void foldersByPathOrIdAreValid() {
        assertDoesNotThrow(() -> source(block -> {
            block.setFolders(List.of(DriveFolder.ofPath("/Policies/Équipe RH (Paris) & Co/"), DriveFolder.ofId("01ABC!x")));
            block.setExcludeFolders(List.of(DriveFolder.ofPath("Policies/Drafts")));
            block.setIncludeSubfolders(false);
        }).validate());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Policies/../Finance", "..", "./x", "Policies:/children", "a?b", "a*b", "a\\b", "a//b"})
    void aFolderPathThatCouldEscapeItsPlaceIsRefused(String path) {
        assertTrue(refusal(block -> block.setFolders(List.of(DriveFolder.ofPath(path)))).contains("folders.path"));
        assertTrue(refusal(block -> block.setExcludeFolders(List.of(DriveFolder.ofPath(path)))).contains("excludeFolders.path"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"x/../y", "x?y", "..", "x y"})
    void aFolderIdThatIsNotAnIdIsRefused(String id) {
        assertTrue(refusal(block -> block.setFolders(List.of(DriveFolder.ofId(id)))).contains("folders.id"));
    }

    @Test
    void startFromLatestHasNoMeaningWithAFolderScope() {
        assertTrue(refusal(block -> {
            block.setStartFromLatest(true);
            block.setFolders(List.of(DriveFolder.ofPath("Policies")));
        }).contains("startFromLatest"));
    }

    @Test
    void theFolderScopeIsPartOfWhatASourceReads() {
        var whole = source(block -> {
        });
        var scoped = source(block -> block.setFolders(List.of(DriveFolder.ofPath("Policies/HR"))));
        assertFalse(whole.sameScopeAs(scoped));
        assertTrue(scoped.sameScopeAs(source(block -> block.setFolders(List.of(DriveFolder.ofPath("/policies / hr"))))));
        assertFalse(whole.sameScopeAs(source(block -> block.setExcludeFolders(List.of(DriveFolder.ofPath("HR"))))));
        assertFalse(whole.sameScopeAs(source(block -> block.setIncludeSubfolders(false))));
    }
}
