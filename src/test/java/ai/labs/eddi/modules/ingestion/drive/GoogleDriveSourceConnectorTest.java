/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.ingestion.ContentHashes;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.KnownVersion;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceCredentials;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.extract.CsvTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Drive connector against {@link FakeDrive}: no network, no credentials, no
 * containers.
 */
class GoogleDriveSourceConnectorTest {

    private static final String DRIVE = "0AdriveAAA";
    private static final String CHAIN_AT_TOP = "#" + ContentHashes.sha256("/").substring(0, 12);
    private static final ResolvedCredential TOKEN = new ResolvedCredential("Authorization", "Bearer fixture-token");

    private FakeDrive fake;
    private GoogleDriveSourceConnector connector;
    private List<Duration> waits;
    private GoogleDriveSource config;
    private IngestionSource source;
    private SourceCredentials credentials;

    @BeforeEach
    void setUp() {
        fake = new FakeDrive(DRIVE);
        connector = new GoogleDriveSourceConnector(fake,
                new DocumentExtractors(List.of(new PlainTextExtractor(), new CsvTextExtractor())));
        waits = new ArrayList<>();
        connector.sleeper = waits::add;
        config = new GoogleDriveSource();
        config.setConnection("google-drive-sa");
        config.setSharedDriveId(DRIVE);
        source = new IngestionSource();
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(config);
        credentials = (name, url) -> TOKEN;
    }

    private SourceContext context(boolean preview) {
        return new SourceContext(source, "kb/handbook", preview ? "preview" : "run-1", preview, credentials);
    }

    private Recorder discover() throws SourceException {
        Recorder recorder = new Recorder(context(false));
        recorder.result = connector.discover(recorder);
        return recorder;
    }

    private SourceDocument fetch(String id, boolean preview) throws SourceException {
        Recorder recorder = new Recorder(context(false));
        recorder.result = connector.discover(recorder);
        WorkItem item = recorder.item(id);
        return connector.fetch(item, context(preview));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Nested
    @DisplayName("listing")
    class Listing {

        @Test
        @DisplayName("pages through a folder and asks Drive for a Shared Drive listing every time")
        void paging() throws SourceException {
            fake.pageSize = 2;
            for (int i = 1; i <= 5; i++) {
                fake.file("f" + i, "note-" + i + ".txt", "text/plain", DRIVE, "text " + i);
            }

            Recorder run = discover();

            assertEquals(List.of("f1", "f2", "f3", "f4", "f5"), run.acceptedIds());
            assertEquals(3, fake.countRequests("/drive/v3/files?"));
            assertEquals(StopReason.COMPLETED, run.result.stopReason());
            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertTrue(fake.requests.stream().filter(uri -> uri.getPath().equals("/drive/v3/files"))
                    .allMatch(uri -> uri.getRawQuery().contains("corpora=drive")
                            && uri.getRawQuery().contains("driveId=" + DRIVE)
                            && uri.getRawQuery().contains("supportsAllDrives=true")
                            && uri.getRawQuery().contains("includeItemsFromAllDrives=true")));
            assertTrue(fake.authorizations.stream().allMatch("Bearer fixture-token"::equals));
        }

        @Test
        @DisplayName("descends breadth-first into subfolders, carrying the folder path")
        void recursion() throws SourceException {
            fake.folder("fa", "Policies", DRIVE)
                    .folder("fb", "Travel", "fa")
                    .file("top", "readme.md", "text/markdown", DRIVE, "# top")
                    .file("deep", "rules.txt", "text/plain", "fb", "rules")
                    .file("mid", "leave.txt", "text/plain", "fa", "leave");

            Recorder run = discover();

            assertEquals(List.of("top", "mid", "deep"), run.acceptedIds());
            assertEquals("Policies/Travel/rules.txt", run.item("deep").hints().get(GoogleDriveSourceConnector.HINT_PATH));
        }

        @Test
        @DisplayName("does not descend when includeSubfolders is off")
        void noSubfolders() throws SourceException {
            config.setIncludeSubfolders(false);
            fake.folder("fa", "Policies", DRIVE).file("top", "a.txt", "text/plain", DRIVE, "a")
                    .file("mid", "b.txt", "text/plain", "fa", "b");

            assertEquals(List.of("top"), discover().acceptedIds());
        }

        @Test
        @DisplayName("a shortcut cycle is listed once and terminates; a folder shortcut is followed once")
        void shortcutCycle() throws SourceException {
            fake.folder("fa", "A", DRIVE)
                    .folder("fb", "B", "fa")
                    .shortcut("s1", "back to A", "fb", "fa", FakeDrive.FOLDER)
                    .shortcut("s2", "loop to root", "fa", DRIVE, FakeDrive.FOLDER)
                    .file("x", "x.txt", "text/plain", "fb", "x");

            Recorder run = discover();

            assertEquals(List.of("x"), run.acceptedIds());
            assertEquals(1, fake.countRequests("%27fa%27"));
            assertEquals(1, fake.countRequests("%27" + DRIVE + "%27"));
            assertTrue(run.result.summary().contains("not followed"), run.result.summary());
        }

        @Test
        @DisplayName("a shortcut to a file is skipped, not followed out of its folder")
        void fileShortcut() throws SourceException {
            fake.shortcut("s1", "elsewhere.pdf", DRIVE, "outside", "application/pdf");

            Recorder run = discover();

            assertTrue(run.accepted.isEmpty());
            assertEquals(List.of("s1"), run.skipped);
        }

        @Test
        @DisplayName("only the configured folders are read")
        void folderScope() throws SourceException {
            fake.folder("fa", "In", DRIVE).folder("fz", "Out", DRIVE)
                    .file("in", "in.txt", "text/plain", "fa", "in")
                    .file("out", "out.txt", "text/plain", "fz", "out");
            config.setFolderIds(List.of("fa"));

            assertEquals(List.of("in"), discover().acceptedIds());
            assertEquals(0, fake.countRequests("%27" + DRIVE + "%27"));
        }

        @Test
        @DisplayName("maxFiles stops the listing short, which is no coverage")
        void maxFiles() throws SourceException {
            config.setMaxFiles(2);
            for (int i = 1; i <= 3; i++) {
                fake.file("f" + i, i + ".txt", "text/plain", DRIVE, "t");
            }

            Recorder run = discover();

            assertEquals(2, run.accepted.size());
            assertEquals(StopReason.PAGE_LIMIT, run.result.stopReason());
            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a listing answer with a second JSON value after the first is malformed, not a complete listing")
        void trailingJsonIsNotAListing() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            fake.script("/files?", new DriveTransport.DriveResponse(200, Map.of(),
                    "{\"files\":[{\"id\":\"f1\",\"name\":\"a.txt\",\"mimeType\":\"text/plain\"}]} {\"incompleteSearch\":true}"
                            .getBytes(StandardCharsets.UTF_8),
                    false));

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a repeated continuation token ends the folder's listing as partial instead of looping")
        void repeatedPageTokenStopsTheListing() throws SourceException {
            byte[] page = "{\"files\":[{\"id\":\"f1\",\"name\":\"a.txt\",\"mimeType\":\"text/plain\"}],\"nextPageToken\":\"t1\"}"
                    .getBytes(StandardCharsets.UTF_8);
            var answer = new DriveTransport.DriveResponse(200, Map.of(), page, false);
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            fake.script("/files?", answer, answer, answer, answer, answer);

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(2, fake.countRequests("/files?"), "the second answer repeats t1, so no third request");
        }

        @Test
        @DisplayName("folder metadata that names another file is rejected, not taken as the folder's access check")
        void mismatchedFolderMetadataIsRejected() {
            fake.folder("fa", "A", DRIVE);
            config.setFolderIds(List.of("fa"));
            byte[] other = ("{\"id\":\"someone-else\",\"mimeType\":\"application/vnd.google-apps.folder\","
                    + "\"driveId\":\"" + DRIVE + "\",\"trashed\":false,"
                    + "\"capabilities\":{\"canListChildren\":true}}").getBytes(StandardCharsets.UTF_8);
            fake.script("/files/fa?", new DriveTransport.DriveResponse(200, Map.of(), other, false));

            assertThrows(SourceException.class,
                    () -> connector.verifyAccess(context(false), new Partition(DRIVE, null)));
        }

        @Test
        @DisplayName("an empty folder reached by a shortcut before its own entry is verified, and not believed when unlistable")
        void shortcutToUnlistableEmptyFolder() throws SourceException {
            fake.shortcut("s0", "alias", DRIVE, "fx", FakeDrive.FOLDER).folder("fx", "Locked", DRIVE).unlistable("fx");

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("an accessible empty folder reached by a shortcut still counts as full coverage")
        void shortcutToListableEmptyFolder() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "alias", DRIVE, "fx", FakeDrive.FOLDER)
                    .folder("fx", "Empty", DRIVE);

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
        }

        @Test
        @DisplayName("an empty shortcut target in someone's My Drive is out of scope, not a reason for partial coverage")
        void shortcutToMyDriveFolderIsFullCoverage() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "personal", DRIVE, "fm", FakeDrive.FOLDER)
                    .folder("fm", "Personal", "my-drive-root").outsideSharedDrives("fm")
                    .file("fp", "private.txt", "text/plain", "fm", "p");

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertEquals(List.of("f1"), run.acceptedIds(), "a listing scoped to the drive cannot reach My Drive");
        }

        @Test
        @DisplayName("an empty folder listed in the drive without its driveId is not believed")
        void directFolderWithoutDriveIdIsPartial() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Odd", DRIVE).outsideSharedDrives("fx");

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("an empty subfolder whose access was taken away after its parent was listed is not believed")
        void directFolderRevokedAfterListingIsPartial() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Shared", DRIVE).revokedAfterListing("fx")
                    .file("fc", "child.txt", "text/plain", "fx", "c");

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(1, fake.countRequests("/drive/v3/files/fx"));
            assertEquals(List.of("f1"), run.acceptedIds());
        }

        @Test
        @DisplayName("an accessible, genuinely empty subfolder still counts as full coverage")
        void directEmptyFolderStillFullCoverage() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Empty", DRIVE);

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
        }

        @Test
        @DisplayName("an empty listing during a brief loss of access is listed again once access is confirmed")
        void emptyListingIsRepeatedAfterTheAccessCheck() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Shared", DRIVE)
                    .file("fc", "child.txt", "text/plain", "fx", "c")
                    .script("%27fx%27", new DriveTransport.DriveResponse(200, Map.of(),
                            utf8("{\"files\":[]}"), false));

            Recorder run = discover();

            assertEquals(List.of("f1", "fc"), run.acceptedIds(), "the child the first listing missed is read");
            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
        }

        @Test
        @DisplayName("an empty root listing during a brief loss of access is listed again once access is confirmed")
        void emptyRootListingIsRepeatedAfterTheAccessCheck() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").script("%27" + DRIVE + "%27",
                    new DriveTransport.DriveResponse(200, Map.of(), utf8("{\"files\":[]}"), false));

            Recorder run = discover();

            assertEquals(List.of("f1"), run.acceptedIds(), "the file the first listing missed is read");
            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
        }

        @Test
        @DisplayName("a subfolder that lists empty again after its access check is confirmed once more")
        void emptyRelistAfterARevocationIsPartial() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Shared", DRIVE)
                    .file("fc", "child.txt", "text/plain", "fx", "c")
                    .script("%27fx%27", new DriveTransport.DriveResponse(200, Map.of(),
                            utf8("{\"files\":[]}"), false));
            fake.beforeRequest = () -> {
                if (fake.countRequests("%27fx%27") == 2) {
                    // Access goes after the check that allowed the second listing.
                    fake.revokedAfterListing("fx");
                }
            };

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(List.of("f1"), run.acceptedIds());
            assertEquals(2, fake.countRequests("/drive/v3/files/fx"), "confirmed before and after the second listing");
        }

        @Test
        @DisplayName("an empty subfolder that now answers from another Shared Drive is not believed")
        void directFolderMovedToAnotherDriveIsPartial() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Shared", DRIVE).movedToOtherDrive("fx")
                    .file("fc", "child.txt", "text/plain", "fx", "c");

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a shortcut to a folder of another Shared Drive is out of scope and leaves coverage full")
        void shortcutToOtherSharedDriveIsFullCoverage() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s1", "Elsewhere", DRIVE, "fo", FakeDrive.FOLDER)
                    .folder("fo", "Other", "elsewhere").movedToOtherDrive("fo");

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertTrue(run.result.summary().contains("1 shortcut(s) to a folder outside the drive, trashed or deleted"),
                    run.result.summary());
        }

        @Test
        @DisplayName("a shortcut to a deleted or invisible folder lists nothing and leaves coverage full")
        void shortcutToDeletedFolderIsFullCoverage() throws SourceException {
            // No item "fgone": files.get answers 404, as Drive does for a deleted target
            // and for one the service account cannot see.
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "gone", DRIVE, "fgone", FakeDrive.FOLDER);

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage(),
                    "deletions are still reconciled: " + run.result.incompleteReason());
            assertTrue(run.result.summary().contains("1 shortcut(s) to a folder outside the drive, trashed or deleted"),
                    run.result.summary());
        }

        @Test
        @DisplayName("a shortcut to a trashed folder of the drive lists nothing and leaves coverage full")
        void shortcutToTrashedFolderIsFullCoverage() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "binned", DRIVE, "fbin", FakeDrive.FOLDER)
                    .folder("fbin", "Binned", DRIVE).trash("fbin");

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage(),
                    "deletions are still reconciled: " + run.result.incompleteReason());
            assertTrue(run.result.summary().contains("1 shortcut(s) to a folder outside the drive, trashed or deleted"),
                    run.result.summary());
        }

        @Test
        @DisplayName("a shortcut target that listed files and then answers 404 is not believed")
        void shortcutTargetLostDuringTheListingIsPartial() throws SourceException {
            // The target listed a page of files, then an empty last page, and files.get
            // answers 404: access went during the listing, so the unread pages are
            // unknown rather than absent.
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "moving", DRIVE, "fmov", FakeDrive.FOLDER);
            fake.script("%27fmov%27",
                    new DriveTransport.DriveResponse(200, Map.of(),
                            "{\"files\":[{\"id\":\"m1\",\"name\":\"m.txt\",\"mimeType\":\"text/plain\"}],\"nextPageToken\":\"t1\"}"
                                    .getBytes(StandardCharsets.UTF_8),
                            false),
                    new DriveTransport.DriveResponse(200, Map.of(), "{\"files\":[]}".getBytes(StandardCharsets.UTF_8), false));
            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a shortcut target read as present when the shortcut was met, and gone when it is listed, is not believed")
        void shortcutTargetSeenThenGoneIsPartial() throws SourceException {
            // files.get answers for the target once, when the shortcut is met, and 404
            // after that: deleted or access lost in between, which this run cannot tell.
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "lost", DRIVE, "flost", FakeDrive.FOLDER);
            String live = "{\"id\":\"flost\",\"name\":\"Lost\",\"mimeType\":\"" + FakeDrive.FOLDER + "\",\"driveId\":\"" + DRIVE
                    + "\",\"trashed\":false,\"parents\":[\"" + DRIVE + "\"],\"capabilities\":{\"canListChildren\":true}}";
            fake.script("/files/flost?", new DriveTransport.DriveResponse(200, Map.of(), utf8(live), false));

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a shortcut target an empty-listing confirmation read as present, and gone at the next one, is not believed")
        void shortcutTargetConfirmedThenGoneIsPartial() throws SourceException {
            // files.get for the target: refused when the shortcut is met (no chain is
            // read), answered by the first confirmation of its empty listing, and 404
            // at the second one.
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "lost", DRIVE, "flost", FakeDrive.FOLDER);
            String live = "{\"id\":\"flost\",\"name\":\"Lost\",\"mimeType\":\"" + FakeDrive.FOLDER + "\",\"driveId\":\"" + DRIVE
                    + "\",\"trashed\":false,\"parents\":[\"" + DRIVE + "\"],\"capabilities\":{\"canListChildren\":true}}";
            fake.script("/files/flost?", FakeDrive.error(400, "badRequest", "Invalid field selection"),
                    new DriveTransport.DriveResponse(200, Map.of(), utf8(live), false));

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("an empty folder listed in the drive whose files.get answers 404 is not believed")
        void directFolderNotFoundIsPartial() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Vanished", DRIVE);
            fake.script("/files/fx?", FakeDrive.error(404, "notFound", "File not found: fx"));

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a shortcut whose target cannot be checked for another reason is still not believed")
        void shortcutTargetCheckFailingIsPartial() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").shortcut("s0", "alias", DRIVE, "fx", FakeDrive.FOLDER)
                    .folder("fx", "Empty", DRIVE);
            // Twice: the target is read once for its folder chain when the shortcut is
            // met, and once more to confirm its empty listing. The second is the check.
            DriveTransport.DriveResponse refused = FakeDrive.error(400, "badRequest", "Invalid field selection");
            fake.script("/files/fx?", refused, refused);

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a listing whose files are not a list is not coverage")
        void malformedListingIsNotCoverage() throws SourceException {
            var malformed = new DriveTransport.DriveResponse(200, Map.of(), utf8("{\"files\":{}}"), false);
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").script("%27" + DRIVE + "%27", malformed, malformed);

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(SourceError.Kind.REJECTED, run.failures.get(0).kind());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{\"files\":[{}]}", "{\"files\":[{\"id\":\"f9\"}]}",
                "{\"files\":[{\"id\":{},\"mimeType\":\"text/plain\"}]}",
                "{\"files\":[{\"id\":\"bad id\",\"mimeType\":\"text/plain\"}]}",
                "{\"files\":[{\"id\":\"f9\",\"mimeType\":7}]}", "{\"files\":[\"f9\"]}",
                "{\"files\":[{\"id\":\"s9\",\"mimeType\":\"application/vnd.google-apps.shortcut\","
                        + "\"shortcutDetails\":{\"targetMimeType\":\"application/vnd.google-apps.folder\"}}]}",
                "{\"files\":[{\"id\":\"f9\",\"mimeType\":\"text/plain\"}],\"nextPageToken\":{}}",
                "{\"files\":[{\"id\":\"f9\",\"mimeType\":\"text/plain\"}],\"nextPageToken\":\"\"}"})
        @DisplayName("a listing with an entry or a page token it cannot read is not coverage")
        void malformedEntryIsNotCoverage(String body) throws SourceException {
            var malformed = new DriveTransport.DriveResponse(200, Map.of(), utf8(body), false);
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").script("%27" + DRIVE + "%27", malformed);

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(SourceError.Kind.REJECTED, run.failures.get(0).kind());
        }

        @Test
        @DisplayName("a valid entry of a type nothing reads is skipped, not refused")
        void validEntryOfAnUnreadTypeIsSkipped() throws SourceException {
            fake.script("%27" + DRIVE + "%27", new DriveTransport.DriveResponse(200, Map.of(),
                    utf8("{\"files\":[{\"id\":\"f9\",\"mimeType\":\"image/png\"}],\"nextPageToken\":null}"),
                    false));

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertEquals(List.of("f9"), run.skipped);
            assertTrue(run.failures.isEmpty());
        }

        @Test
        @DisplayName("a folder a shortcut names before the drive lists it is still a folder of the drive")
        void shortcutBeforeTheFolderOnTheSamePage() throws SourceException {
            fake.shortcut("s1", "Link", DRIVE, "fx", FakeDrive.FOLDER).folder("fx", "Shared", DRIVE)
                    .movedToOtherDrive("fx").file("fc", "child.txt", "text/plain", "fx", "c");

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a folder a shortcut led to first, then listed in a later folder, is still a folder of the drive")
        void shortcutBeforeTheFolderInALaterFolder() throws SourceException {
            fake.shortcut("s1", "Link", DRIVE, "fx", FakeDrive.FOLDER).folder("fb", "Later", DRIVE)
                    .folder("fx", "Shared", "fb").movedToOtherDrive("fx")
                    .file("fc", "child.txt", "text/plain", "fx", "c");

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertTrue(fake.requests.indexOf(fake.requests.stream()
                    .filter(uri -> uri.toString().contains("%27fx%27")).findFirst().orElseThrow()) < fake.requests
                            .indexOf(fake.requests.stream().filter(uri -> uri.toString().contains("%27fb%27"))
                                    .findFirst().orElseThrow()),
                    "the shortcut's target is listed before the folder that lists it directly");
        }

        @Test
        @DisplayName("an empty folder whose access cannot be confirmed is not listed again")
        void unconfirmedEmptyFolderIsNotListedAgain() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").folder("fx", "Shared", DRIVE).revokedAfterListing("fx");

            discover();

            assertEquals(1, fake.countRequests("%27fx%27"));
        }

        @Test
        @DisplayName("a stop that arrives during the final access check is not reported as complete")
        void cancelledDuringAccessCheck() throws SourceException {
            Recorder recorder = new Recorder(context(false));
            fake.beforeRequest = () -> {
                // The request is counted before this runs: the second drives.get is the
                // confirmation after the repeated listing.
                if (fake.countRequests("/drives/") == 2) {
                    recorder.cancelled = true;
                }
            };

            DiscoveryResult result = connector.discover(recorder);

            assertEquals(StopReason.CANCELLED, result.stopReason());
            assertEquals(Coverage.PARTIAL, result.coverage());
            assertEquals(2, fake.countRequests("%27" + DRIVE + "%27"), "the repeated listing ran");
            assertEquals(2, fake.countRequests("/drives/"), "the final confirmation was reached");
        }

        @Test
        @DisplayName("a deadline that passes during the final access check is not reported as complete")
        void deadlineDuringAccessCheck() throws SourceException {
            Instant[] now = {Instant.now()};
            connector.clock = () -> now[0];
            Recorder recorder = new Recorder(context(false));
            fake.beforeRequest = () -> {
                if (fake.countRequests("/drives/") == 2) {
                    now[0] = recorder.deadline().plusMillis(1);
                }
            };

            DiscoveryResult result = connector.discover(recorder);

            assertEquals(StopReason.TIME_LIMIT, result.stopReason());
            assertEquals(Coverage.PARTIAL, result.coverage());
            assertEquals(2, fake.countRequests("%27" + DRIVE + "%27"), "the repeated listing ran");
            assertEquals(2, fake.countRequests("/drives/"), "the final confirmation was reached");
        }

        @Test
        @DisplayName("a folder whose listing capability Drive does not report is not believed when empty")
        void missingCapabilityEmptyFolder() throws SourceException {
            fake.folder("fx", "Unknown", DRIVE);
            fake.omitCapabilities = true;

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
        }

        @Test
        @DisplayName("a cancelled run stops before the next request")
        void cancelled() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            Recorder recorder = new Recorder(context(false));
            recorder.cancelled = true;

            DiscoveryResult result = connector.discover(recorder);

            assertEquals(StopReason.CANCELLED, result.stopReason());
            assertEquals(Coverage.PARTIAL, result.coverage());
            assertTrue(fake.requests.isEmpty());
        }
    }

    @Nested
    @DisplayName("skips")
    class Skips {

        @Test
        @DisplayName("unsupported types, filtered formats, excluded names and oversized files are skipped and counted")
        void skippedAndCounted() throws SourceException {
            config.setMimeTypes(List.of("text", "google-docs"));
            config.setExcludeNamePatterns(List.of("*DRAFT*"));
            config.setMaxFileBytes(10L);
            fake.file("img", "photo.png", "image/png", DRIVE, "png")
                    .file("pdf", "manual.pdf", "application/pdf", DRIVE, "%PDF-1.4")
                    .file("draft", "Plan DRAFT.txt", "text/plain", DRIVE, "d")
                    .file("big", "huge.txt", "text/plain", DRIVE, "more than ten bytes")
                    .file("ok", "ok.txt", "text/plain", DRIVE, "fine");

            Recorder run = discover();

            assertEquals(List.of("ok"), run.acceptedIds());
            assertEquals(List.of("img", "pdf", "draft", "big"), run.skipped);
            assertTrue(run.failures.isEmpty(), "a skip is not a failure");
            String summary = run.result.summary();
            assertTrue(summary.contains("1 file(s) to read"), summary);
            assertTrue(summary.contains("Skipped 4"), summary);
            assertTrue(summary.contains("1 image/png"), summary);
            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
        }
        @Test
        @DisplayName("name globs are case-insensitive, and * crosses the slash a Drive name may hold")
        void nameGlobs() {
            assertTrue(GoogleDriveSourceConnector.nameMatches("*draft*", "Plan DRAFT v2"));
            assertTrue(GoogleDriveSourceConnector.nameMatches("~$*", "~$budget.xlsx"));
            assertTrue(GoogleDriveSourceConnector.nameMatches("a?c", "ABC"));
            assertTrue(GoogleDriveSourceConnector.nameMatches("*", "2026/11 notes"));
            assertFalse(GoogleDriveSourceConnector.nameMatches("*.tmp", "a.tmp.txt"));
            assertFalse(GoogleDriveSourceConnector.nameMatches("draft", "draft.txt"));
            // A literal "*" in the name must not be consumed as an ordinary character.
            assertTrue(GoogleDriveSourceConnector.nameMatches("*.tmp", "*draft.tmp"));
            assertTrue(GoogleDriveSourceConnector.nameMatches("*.tmp", "draft.tmp"));
            assertTrue(GoogleDriveSourceConnector.nameMatches("*?", "*a"));
            assertEquals("see ![x](a.png) and more text",
                    GoogleDriveSourceConnector.withoutEmbeddedImages("see ![x](a.png) and more text"));
            assertEquals("[link](data:text/plain,hi)  tail",
                    GoogleDriveSourceConnector.withoutEmbeddedImages(
                            "[link](data:text/plain,hi) ![image](data:image/png;base64,AAAA) tail"));
            assertEquals("pre  post",
                    GoogleDriveSourceConnector.withoutEmbeddedImages("pre ![x](data:image/png;base64,AAAA) post"));
            assertEquals("![x](a.png) keep this [data](data:text/plain,hi)",
                    GoogleDriveSourceConnector.withoutEmbeddedImages("![x](a.png) keep this [data](data:text/plain,hi)"));
            // A reference image does not claim the data link after it.
            assertEquals("![logo][ref] Keep this [link](data:text/plain,hi)",
                    GoogleDriveSourceConnector.withoutEmbeddedImages(
                            "![logo][ref] Keep this [link](data:text/plain,hi)"));
            // A long line of unclosed openers and data links is handled in one pass: the
            // timeout fails a scan that rescans the line for every marker.
            String hostile = "![[ x](data:a) ".repeat(20_000) + "![i](data:image/png;base64,AA) end";
            String cleaned = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> GoogleDriveSourceConnector.withoutEmbeddedImages(hostile));
            assertTrue(cleaned.endsWith(" end"));
            assertFalse(cleaned.contains("base64"));
            // Several images on one line, in any case, are all removed in one pass.
            assertEquals("a  b  c",
                    GoogleDriveSourceConnector.withoutEmbeddedImages(
                            "a ![x](data:image/png;base64,AA) b ![y](DATA:image/png;base64,BB) c"));
            // A very long line of many images stays linear and is removed entirely.
            String image = "![i](data:image/png;base64,AAAA)";
            String longLine = image.repeat(20_000) + "end";
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertEquals("end", GoogleDriveSourceConnector.withoutEmbeddedImages(longLine)));
        }
    }

    @Nested
    @DisplayName("versions")
    class Versions {

        @Test
        @DisplayName("a stored file's version is its checksum, known without downloading")
        void storedFileVersion() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, utf8("a"), "abc123");

            WorkItem item = discover().item("f1");

            assertEquals("md5:abc123#text;" + GoogleDriveSourceConnector.formatTag(config.formatsOrDefault()),
                    item.versionToken());
            assertEquals(0, fake.countRequests("alt=media"));
        }

        @Test
        @DisplayName("a stored file's version moves with the stored formats the source reads, and only with those")
        void storedVersionFollowsTheFormatFilter() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            config.setMimeTypes(List.of("text", "pdf"));
            String withPdf = discover().item("f1").versionToken();

            config.setMimeTypes(List.of("text"));
            String textOnly = discover().item("f1").versionToken();
            config.setMimeTypes(List.of("text", "google-docs"));
            String withDocs = discover().item("f1").versionToken();

            assertNotEquals(withPdf, textOnly, "dropping pdf must recheck a file whose bytes may be a PDF");
            assertEquals(textOnly, withDocs, "a native format says nothing about a stored file's bytes");
            assertEquals(textOnly, fetch("f1", false).versionToken(), "the download records the listing's tag");
        }

        @Test
        @DisplayName("a stored file's version moves with the type it is listed as, so a .txt renamed .csv is read again")
        void storedVersionFollowsTheListedFormat() throws SourceException {
            fake.file("f1", "prices.txt", "text/plain", DRIVE, "item,price");
            String asText = discover().item("f1").versionToken();
            fake.file("f1", "prices.csv", "text/csv", DRIVE, "item,price");
            String asCsv = discover().item("f1").versionToken();
            fake.file("f1", "price-list.csv", "text/csv", DRIVE, "item,price");
            String renamed = discover().item("f1").versionToken();

            assertNotEquals(asText, asCsv, "the same bytes listed as another type pick another extractor");
            assertEquals(asCsv, renamed, "a rename within the same type still skips the download");
        }

        @Test
        @DisplayName("a native file whose version matches the stored validator is unchanged and not exported")
        void nativeUnchanged() throws SourceException {
            fake.nativeFile("d1", "Handbook", FakeDrive.DOC, DRIVE, 7, Map.of("text/markdown", utf8("# H")));
            Recorder recorder = new Recorder(context(false));
            // The folder chain is part of a native file's token: "/" at the drive's top.
            recorder.known.put("d1", new KnownVersion("hash", "v:7@26214400" + CHAIN_AT_TOP, null));

            connector.discover(recorder);

            assertEquals(WorkItem.Action.UNCHANGED, recorder.accepted.get(0).action());
        }

        @Test
        @DisplayName("a changed maxFileBytes makes an unchanged native version be rechecked")
        void nativeLimitChanged() throws SourceException {
            fake.nativeFile("d1", "Handbook", FakeDrive.DOC, DRIVE, 7, Map.of("text/markdown", utf8("# H")));
            Recorder recorder = new Recorder(context(false));
            recorder.known.put("d1", new KnownVersion("hash", "v:7@1", null));

            connector.discover(recorder);

            assertEquals(WorkItem.Action.UPSERT, recorder.accepted.get(0).action());
        }

        @Test
        @DisplayName("a native file with a new version is fetched, and its export's hash decides")
        void nativeChanged() throws SourceException {
            fake.nativeFile("d1", "Handbook", FakeDrive.DOC, DRIVE, 8, Map.of("text/markdown", utf8("# H")));
            Recorder recorder = new Recorder(context(false));
            recorder.known.put("d1", new KnownVersion("hash", "v:7", null));

            connector.discover(recorder);
            WorkItem item = recorder.accepted.get(0);
            SourceDocument document = connector.fetch(item, context(false));

            assertEquals(WorkItem.Action.UPSERT, item.action());
            assertNull(item.versionToken());
            assertNull(document.versionToken(), "the hash of the export is the change key");
            assertEquals("v:8@26214400" + CHAIN_AT_TOP, document.validators().etag());
        }
    }

    @Nested
    @DisplayName("content")
    class Contents {

        @Test
        @DisplayName("a Google Doc is exported as Markdown, without its inlined base64 images")
        void googleDoc() throws SourceException {
            String markdown = "# Travel\n\n![][image1]\nBook early.\n![logo](data:image/png;base64,AAAA) end\n\n"
                    + "[image1]: <data:image/png;base64,iVBORw0KGgo=>";
            fake.nativeFile("d1", "Travel", FakeDrive.DOC, DRIVE, 1, Map.of("text/markdown", utf8(markdown)));

            SourceDocument document = fetch("d1", false);

            Content.FileBytes file = assertInstanceOf(Content.FileBytes.class, document.content());
            assertEquals("text/markdown", file.mimeType());
            String text = new String(file.bytes(), StandardCharsets.UTF_8);
            assertTrue(text.contains("Book early."), text);
            assertFalse(text.contains("base64"), text);
            assertFalse(text.contains("[image1]"), text);
            assertEquals("https://docs.google.com/fake/d1", document.citationUrl());
            assertEquals("document", document.metadata().get(SourceMetadataKeys.FORMAT));
            assertEquals(IngestionSource.TYPE_GOOGLE_DRIVE, document.metadata().get(SourceMetadataKeys.PROVIDER));
        }

        @Test
        @DisplayName("a Doc whose Markdown export is refused falls back to HTML")
        void googleDocHtmlFallback() throws SourceException {
            fake.nativeFile("d1", "Travel", FakeDrive.DOC, DRIVE, 1, Map.of("text/html", utf8("<p>Hi</p>")));

            Content.FileBytes file = assertInstanceOf(Content.FileBytes.class, fetch("d1", false).content());

            assertEquals("text/html", file.mimeType());
        }

        @Test
        @DisplayName("a Sheet is exported as XLSX, which carries every sheet")
        void googleSheet() throws SourceException {
            fake.nativeFile("s1", "Budget", FakeDrive.SHEET, DRIVE, 1, Map.of(DriveFormat.XLSX_MIME, utf8("PK")));

            Content.FileBytes file = assertInstanceOf(Content.FileBytes.class, fetch("s1", false).content());

            assertEquals(DriveFormat.XLSX_MIME, file.mimeType());
            assertTrue(fake.countRequests("mimeType=application%2Fvnd.openxmlformats") > 0);
        }

        @Test
        @DisplayName("Slides are exported as plain text")
        void googleSlides() throws SourceException {
            fake.nativeFile("p1", "Deck", FakeDrive.SLIDES, DRIVE, 1, Map.of("text/plain", utf8("Slide one")));

            Content.FileBytes file = assertInstanceOf(Content.FileBytes.class, fetch("p1", false).content());

            assertEquals("text/plain", file.mimeType());
        }

        @Test
        @DisplayName("a stored file is downloaded and typed from its bytes, its extension restored where missing")
        void storedFiles() throws SourceException {
            fake.file("pdf", "manual.pdf", "application/pdf", DRIVE, "%PDF-1.4\n%fake\n")
                    .file("csv", "prices", "text/csv", DRIVE, "a,b\n1,2\n");

            assertEquals("application/pdf",
                    assertInstanceOf(Content.FileBytes.class, fetch("pdf", false).content()).mimeType());
            assertEquals("text/csv", assertInstanceOf(Content.FileBytes.class, fetch("csv", false).content()).mimeType());
            assertTrue(fake.countRequests("alt=media") >= 2);
        }

        @Test
        @DisplayName("a file whose bytes are a format mimeTypes leaves out is skipped, whatever Drive listed it as")
        void detectedFormatOutsideMimeTypesIsSkipped() throws SourceException {
            byte[] pdf = "%PDF-1.4\n%\u0000\u0001binary\n".getBytes(StandardCharsets.ISO_8859_1);
            fake.file("p1", "notes.txt", "text/plain", DRIVE, pdf, GoogleDriveSourceConnector.md5Hex(pdf));
            config.setMimeTypes(List.of("text"));

            SourceDocument document = fetch("p1", false);

            assertEquals("", assertInstanceOf(Content.Text.class, document.content()).text());
            assertNull(document.versionToken(), "a skip is not recorded as the file's version");
        }

        @Test
        @DisplayName("the same file is read when its detected format is enabled")
        void detectedFormatInsideMimeTypesIsRead() throws SourceException {
            byte[] pdf = "%PDF-1.4\n%\u0000\u0001binary\n".getBytes(StandardCharsets.ISO_8859_1);
            fake.file("p1", "notes.txt", "text/plain", DRIVE, pdf, GoogleDriveSourceConnector.md5Hex(pdf));
            config.setMimeTypes(List.of("text", "pdf"));

            assertEquals("application/pdf",
                    assertInstanceOf(Content.FileBytes.class, fetch("p1", false).content()).mimeType());
        }

        @Test
        @DisplayName("a file whose bytes are not what Drive says is a permanent failure")
        void mislabelled() throws SourceException {
            fake.file("pdf", "manual.pdf", "application/pdf", DRIVE, "just text");

            var failure = assertThrows(SourceException.class, () -> fetch("pdf", false));

            assertEquals(SourceError.Kind.PERMANENT, failure.error().kind());
        }

        @Test
        @DisplayName("an export over Google's limit, or a download over maxFileBytes, is skipped as empty text")
        void oversizedContent() throws SourceException {
            fake.nativeFile("d1", "Huge", FakeDrive.DOC, DRIVE, 1, Map.of())
                    .script("/files/d1/export", FakeDrive.error(403, "exportSizeLimitExceeded",
                            "This file is too large to be exported."));
            config.setMaxFileBytes(4L);
            fake.nativeFile("d2", "Long", FakeDrive.DOC, DRIVE, 1, Map.of("text/markdown", utf8("0123456789")));

            assertEquals("", assertInstanceOf(Content.Text.class, fetch("d1", false).content()).text());
            assertEquals("", assertInstanceOf(Content.Text.class, fetch("d2", false).content()).text());
        }

        @Test
        @DisplayName("a preview reads nothing beyond the listing")
        void previewDownloadsNothing() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a")
                    .nativeFile("d1", "Doc", FakeDrive.DOC, DRIVE, 1, Map.of("text/markdown", utf8("# d")));

            assertInstanceOf(Content.Text.class, fetch("f1", true).content());
            assertInstanceOf(Content.Text.class, fetch("d1", true).content());

            assertEquals(0, fake.countRequests("alt=media"));
            assertEquals(0, fake.countRequests("/export"));
        }
    }

    @Nested
    @DisplayName("errors")
    class Errors {

        @Test
        @DisplayName("403 rateLimitExceeded is a throttle: waited out, honouring Retry-After, then retried")
        void rateLimitRetried() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a")
                    .script("/drive/v3/files?", FakeDrive.error(403, "rateLimitExceeded", "Rate Limit Exceeded", "3"),
                            FakeDrive.error(403, "userRateLimitExceeded", "User Rate Limit Exceeded"));

            Recorder run = discover();

            assertEquals(List.of("f1"), run.acceptedIds());
            assertEquals(List.of(Duration.ofSeconds(3), Duration.ofSeconds(2)), waits);
        }

        @Test
        @DisplayName("a throttle that outlasts the retries stops the listing as partial, deleting nothing")
        void rateLimitExhausted() throws SourceException {
            var limited = FakeDrive.error(403, "rateLimitExceeded", "Rate Limit Exceeded");
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a")
                    .script("/drive/v3/files?", limited, limited, limited, limited);

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(StopReason.CANCELLED, run.result.stopReason());
            assertEquals(SourceError.Kind.THROTTLED, run.failures.get(0).kind());
            assertEquals(4, fake.countRequests("/drive/v3/files?"));
        }

        @Test
        @DisplayName("a fetch near the run's deadline does not wait on a rate limit past it")
        void fetchRetriesStopAtTheRunDeadline() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            WorkItem item = listing.item("f1");
            fake.script("alt=media", FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded", "5"));
            Instant now = Instant.now();
            connector.clock = () -> now;
            Instant runDeadline = now.plus(Duration.ofSeconds(2));
            var nearDeadline = new SourceContext(source, "kb/handbook", "run-1", false, credentials, runDeadline);

            var failure = assertThrows(SourceException.class, () -> connector.fetch(item, nearDeadline));

            assertEquals(SourceError.Kind.THROTTLED, failure.error().kind());
            assertEquals(List.of(), waits, "a five-second wait would end past the run's deadline");
        }

        @Test
        @DisplayName("a credential that resolves past the run's deadline sends no request")
        void deadlineSpentWhileAuthorising() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            WorkItem item = listing.item("f1");
            Instant[] now = {Instant.now()};
            connector.clock = () -> now[0];
            Instant runDeadline = now[0].plus(Duration.ofSeconds(5));
            SourceCredentials slowRefresh = (name, url) -> {
                now[0] = runDeadline.plusSeconds(1);
                return TOKEN;
            };
            var context = new SourceContext(source, "kb/handbook", "run-1", false, slowRefresh, runDeadline);

            var failure = assertThrows(SourceException.class, () -> connector.fetch(item, context));

            assertEquals(SourceError.Kind.TRANSIENT, failure.error().kind());
            assertEquals(0, fake.countRequests("alt=media"));
        }

        @Test
        @DisplayName("a Retry-After one file could not wait out holds back the rest of the run, and only that run")
        void longThrottleHoldsBackTheRun() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            Instant now = Instant.now();
            connector.clock = () -> now;
            var run = new SourceContext(source, "kb/handbook", "run-1", false, credentials, now.plus(Duration.ofHours(1)));
            fake.script("f1?alt=media", FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded", "120"));

            assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            var held = assertThrows(SourceException.class, () -> connector.fetch(listing.item("f2"), run));

            assertEquals(SourceError.Kind.THROTTLED, held.error().kind());
            assertEquals(0, fake.countRequests("f2?alt=media"), "no request inside the cooldown");
            Recorder rediscovery = new Recorder(run);
            int listings = fake.countRequests("/drive/v3/files?");
            DiscoveryResult result = connector.discover(rediscovery);
            assertEquals(Coverage.PARTIAL, result.coverage(), "discovery stops rather than list through it");
            assertEquals(listings, fake.countRequests("/drive/v3/files?"));

            var otherRun = new SourceContext(source, "kb/handbook", "run-2", false, credentials,
                    now.plus(Duration.ofHours(1)));
            connector.fetch(listing.item("f2"), otherRun);
            assertEquals(1, fake.countRequests("f2?alt=media"));
        }

        @Test
        @DisplayName("a Retry-After beyond a fetch's own window still holds the run back for the whole hint")
        void cooldownOutlivesTheFetchWindow() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            Instant now = Instant.now();
            connector.clock = () -> now;
            var run = new SourceContext(source, "kb/handbook", "run-1", false, credentials, now.plus(Duration.ofHours(1)));
            fake.script("f1?alt=media", FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded", "600"));

            assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            Instant later = now.plus(Duration.ofMinutes(5));
            connector.clock = () -> later;
            var held = assertThrows(SourceException.class, () -> connector.fetch(listing.item("f2"), run));

            assertEquals(SourceError.Kind.THROTTLED, held.error().kind());
            assertEquals(0, fake.countRequests("f2?alt=media"), "ten minutes were asked for, five have passed");
        }

        @Test
        @DisplayName("a short Retry-After left by one file is waited out before the next file's request")
        void shortThrottleIsWaitedOutByTheNextRequest() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            Instant[] now = {Instant.now()};
            connector.clock = () -> now[0];
            // A wait moves the clock, so the time a request is sent at is observable.
            connector.sleeper = wait -> {
                waits.add(wait);
                now[0] = now[0].plus(wait);
            };
            var run = new SourceContext(source, "kb/handbook", "run-1", false, credentials,
                    now[0].plus(Duration.ofHours(1)));
            DriveTransport.DriveResponse throttled = FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded",
                    "10");
            fake.script("f1?alt=media", throttled, throttled, throttled, throttled);

            assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            waits.clear();
            Instant cooldownEnds = now[0].plusSeconds(10);
            fake.beforeRequest = () -> assertFalse(now[0].isBefore(cooldownEnds),
                    "the request is sent only after the cooldown has expired");
            connector.fetch(listing.item("f2"), run);

            assertEquals(List.of(Duration.ofSeconds(10)), waits);
            assertEquals(1, fake.countRequests("f2?alt=media"));
        }

        @Test
        @DisplayName("a Retry-After given as an HTTP date holds back the run as the same number of seconds does")
        void retryAfterDateHoldsBackTheRun() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            connector.clock = () -> now;
            var run = new SourceContext(source, "kb/handbook", "run-1", false, credentials, now.plus(Duration.ofHours(1)));
            String inTwoMinutes = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(120).atZone(ZoneOffset.UTC));
            fake.script("f1?alt=media", FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded", inTwoMinutes));

            var failure = assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            assertThrows(SourceException.class, () -> connector.fetch(listing.item("f2"), run));

            assertEquals(Optional.of(Duration.ofSeconds(120)), failure.error().retryAfter());
            assertEquals(List.of(), waits, "two minutes is longer than a retry may wait");
            assertEquals(1, fake.countRequests("f1?alt=media"));
            assertEquals(0, fake.countRequests("f2?alt=media"), "no request inside the cooldown");
        }

        @Test
        @DisplayName("a fetch after the run's deadline sends no request")
        void fetchAfterTheRunDeadlineSendsNothing() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            WorkItem item = listing.item("f1");
            var spent = new SourceContext(source, "kb/handbook", "run-1", false, credentials,
                    Instant.now().minus(Duration.ofSeconds(1)));

            var failure = assertThrows(SourceException.class, () -> connector.fetch(item, spent));

            assertEquals(SourceError.Kind.TRANSIENT, failure.error().kind());
            assertEquals(0, fake.countRequests("alt=media"));
        }

        @Test
        @DisplayName("403 insufficientPermissions is an access failure: not retried, and the run fails")
        void insufficientPermissions() {
            fake.script("/drive/v3/files?", FakeDrive.error(403, "insufficientPermissions",
                    "Insufficient permissions for this file"));

            var failure = assertThrows(SourceException.class, GoogleDriveSourceConnectorTest.this::discover);

            assertEquals(SourceError.Kind.AUTH, failure.error().kind());
            assertTrue(failure.getMessage().contains("insufficientPermissions"), failure.getMessage());
            assertEquals(1, fake.requests.size());
            assertTrue(waits.isEmpty());
        }

        @Test
        @DisplayName("the same status means different things by reason")
        void classificationByReason() {
            assertEquals(SourceError.Kind.THROTTLED,
                    DriveApi.classify(FakeDrive.error(403, "rateLimitExceeded", "x")).error().kind());
            assertEquals(SourceError.Kind.AUTH,
                    DriveApi.classify(FakeDrive.error(403, "insufficientPermissions", "x")).error().kind());
            assertEquals(SourceError.Kind.PERMANENT,
                    DriveApi.classify(FakeDrive.error(403, "cannotDownloadFile", "x")).error().kind());
            assertEquals(SourceError.Kind.PERMANENT,
                    DriveApi.classify(FakeDrive.error(403, "fileNotExportable", "x")).error().kind());
            assertEquals(SourceError.Kind.THROTTLED, DriveApi.classify(FakeDrive.error(429, null, "x")).error().kind());
            assertEquals(SourceError.Kind.NOT_FOUND,
                    DriveApi.classify(FakeDrive.error(404, "notFound", "x")).error().kind());
            assertEquals(SourceError.Kind.TRANSIENT,
                    DriveApi.classify(FakeDrive.error(503, "backendError", "x")).error().kind());
            assertEquals(SourceError.Kind.REJECTED,
                    DriveApi.classify(FakeDrive.error(400, "invalid", "x")).error().kind());
            assertEquals(SourceError.Kind.AUTH, DriveApi.classify(FakeDrive.error(401, "authError", "x")).error().kind());
        }

        @Test
        @DisplayName("a 401 replaces the stored token once: the listing goes on, and a second 401 is the account's")
        void aRefusedTokenIsReplacedOnce() throws SourceException {
            var dropped = new AtomicInteger();
            credentials = new SourceCredentials() {
                @Override
                public ResolvedCredential resolve(String connectionName, URI targetUrl) {
                    return TOKEN;
                }

                @Override
                public boolean rejected(String connectionName, ResolvedCredential credential) {
                    dropped.incrementAndGet();
                    return true;
                }
            };
            fake.folder("fa", "A", DRIVE).file("a", "a.txt", "text/plain", "fa", "a");
            var refused = FakeDrive.error(401, "authError", "Invalid Credentials");
            fake.script("%27fa%27", refused);

            assertEquals(List.of("a"), discover().acceptedIds());
            assertEquals(1, dropped.get());

            fake.script("%27fa%27", refused, refused);
            var refusal = assertThrows(SourceException.class, () -> discover());
            assertEquals(SourceError.Kind.AUTH, refusal.error().kind());
            assertEquals(2, dropped.get(), "asked once per request");

            var down = FakeDrive.error(503, "backendError", "Backend Error");
            fake.script("%27fa%27", refused, down, down, down);
            assertEquals(List.of("a"), discover().acceptedIds(), "the renewal takes none of the three retries");
        }

        @Test
        @DisplayName("a subfolder that cannot be listed makes the run partial, and the rest is still read")
        void subfolderFailure() throws SourceException {
            fake.folder("fa", "A", DRIVE).folder("fb", "B", DRIVE)
                    .file("a", "a.txt", "text/plain", "fa", "a").file("b", "b.txt", "text/plain", "fb", "b");
            var down = FakeDrive.error(500, "backendError", "Backend Error");
            fake.script("%27fa%27", down, down, down, down);

            Recorder run = discover();

            assertEquals(List.of("b"), run.acceptedIds());
            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(3, waits.size());
        }

        @Test
        @DisplayName("a listed file Drive answers 404 for is a failure to look, not a deletion")
        void fetchNotFound() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            WorkItem item = discover().item("f1");
            fake.items.remove("f1");

            var failure = assertThrows(SourceException.class, () -> connector.fetch(item, context(false)));

            // Drive answers 404 for a file the account can no longer read, too: the
            // file is kept until a complete listing omits it.
            assertEquals(SourceError.Kind.AUTH, failure.error().kind());
            assertFalse(failure.error().isDefinitive());
        }

        @Test
        @DisplayName("a credential the connection refuses — off its allowlist, say — sends no request at all")
        void refusedCredentialSendsNothing() {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            credentials = (name, url) -> {
                throw new SourceException(new SourceError.Auth("TARGET_NOT_ALLOWED"));
            };

            assertThrows(SourceException.class, GoogleDriveSourceConnectorTest.this::discover);
            assertThrows(SourceException.class,
                    () -> connector.verifyAccess(context(false), new Partition(DRIVE, null)));

            assertTrue(fake.requests.isEmpty());
        }
    }

    @Nested
    @DisplayName("an empty listing")
    class EmptyListing {

        @Test
        @DisplayName("after the service account lost the drive, fails the run rather than reporting it empty")
        void accessLost() {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            fake.driveVisible = false;

            var failure = assertThrows(SourceException.class, GoogleDriveSourceConnectorTest.this::discover);

            assertEquals(SourceError.Kind.AUTH, failure.error().kind());
            assertTrue(failure.getMessage().contains("not a member"), failure.getMessage());
            assertEquals(1, fake.countRequests("/drive/v3/drives/"));
        }

        @Test
        @DisplayName("of a drive that really is empty is believed, once access is confirmed")
        void reallyEmpty() throws SourceException {
            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertEquals(2, fake.countRequests("/drive/v3/drives/"), "before and after the second listing");
        }

        @Test
        @DisplayName("of a configured folder that was trashed fails the run")
        void folderTrashed() {
            fake.folder("fa", "A", DRIVE).trash("fa");
            config.setFolderIds(List.of("fa"));

            var failure = assertThrows(SourceException.class, GoogleDriveSourceConnectorTest.this::discover);

            assertTrue(failure.getMessage().contains("trash"), failure.getMessage());
        }

        @Test
        @DisplayName("a listing that found something does not re-check access")
        void nonEmptyNotRechecked() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");

            discover();

            assertEquals(0, fake.countRequests("/drive/v3/drives/"));
        }
    }

    @Nested
    @DisplayName("access check before a run")
    class VerifyAccess {

        @Test
        @DisplayName("checks the drive and every configured folder")
        void checksDriveAndFolders() throws SourceException {
            fake.folder("fa", "A", DRIVE);
            config.setFolderIds(List.of("fa"));

            connector.verifyAccess(context(false), new Partition(DRIVE, null));

            assertEquals(1, fake.countRequests("/drive/v3/drives/" + DRIVE));
            assertEquals(1, fake.countRequests("/drive/v3/files/fa?"));
        }

        @Test
        @DisplayName("refuses a folder id that is a file")
        void notAFolder() {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a");
            config.setFolderIds(List.of("f1"));

            var failure = assertThrows(SourceException.class,
                    () -> connector.verifyAccess(context(false), new Partition(DRIVE, null)));

            assertTrue(failure.getMessage().contains("not a folder"), failure.getMessage());
        }

        @Test
        @DisplayName("names the Shared Drive as the partition")
        void partition() {
            assertEquals(List.of(new Partition(DRIVE, null)), connector.listPartitions(context(false)));
        }
    }

    /** A discovery that records what the connector hands over. */
    private static final class Recorder implements DiscoveryContext {

        private final SourceContext source;
        /** Fixed when the recorder is made, as a run's deadline is. */
        private final Instant deadline = Instant.now().plus(Duration.ofMinutes(10));
        final List<WorkItem> accepted = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
        final List<SourceError> failures = new ArrayList<>();
        final Map<String, KnownVersion> known = new HashMap<>();
        boolean cancelled;
        DiscoveryResult result;

        Recorder(SourceContext source) {
            this.source = source;
        }

        List<String> acceptedIds() {
            return accepted.stream().map(WorkItem::documentId).toList();
        }

        WorkItem item(String id) {
            return accepted.stream().filter(item -> item.documentId().equals(id)).findFirst().orElseThrow();
        }

        @Override
        public SourceContext source() {
            return source;
        }

        @Override
        public Partition partition() {
            return new Partition(DRIVE, null);
        }

        @Override
        public Optional<String> cursor() {
            return Optional.empty();
        }

        @Override
        public Instant deadline() {
            return deadline;
        }

        @Override
        public Optional<KnownVersion> knownVersion(String documentId) {
            return Optional.ofNullable(known.get(documentId));
        }

        @Override
        public void accept(WorkItem item) {
            accepted.add(item);
        }

        @Override
        public void reportFailure(String documentId, String location, SourceError error) {
            failures.add(error);
        }

        @Override
        public void reportSkipped(String documentId, String reason) {
            skipped.add(documentId);
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
    }

    @Nested
    @DisplayName("review findings")
    class ReviewFindings {

        private DriveTransport.DriveResponse json(String body) {
            return new DriveTransport.DriveResponse(200, Map.of(), utf8(body), false);
        }

        private SourceContext runContext(Instant now) {
            connector.clock = () -> now;
            return new SourceContext(source, "kb/handbook", "run-1", false, credentials, now.plus(Duration.ofHours(1)));
        }

        @Test
        @DisplayName("a drive lookup that does not name the drive is no proof of access")
        void driveLookupMustNameTheDrive() {
            fake.script("/drive/v3/drives/", json("{}"));
            SourceContext context = context(false);
            Partition partition = connector.listPartitions(context).get(0);

            var failure = assertThrows(SourceException.class, () -> connector.verifyAccess(context, partition));

            assertEquals(SourceError.Kind.REJECTED, failure.error().kind());
        }

        @Test
        @DisplayName("a listing whose incompleteSearch is not a boolean is not coverage")
        void malformedIncompleteSearchIsNotCoverage() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").script("%27" + DRIVE + "%27",
                    json("{\"files\":[{\"id\":\"f9\",\"mimeType\":\"text/plain\"}],\"incompleteSearch\":{}}"));

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(SourceError.Kind.REJECTED, run.failures.get(0).kind());
        }

        @Test
        @DisplayName("a shortcut that does not name its target's type is refused, so a folder behind it is not reconciled away")
        void shortcutWithoutTargetTypeIsRefused() throws SourceException {
            fake.script("%27" + DRIVE + "%27", json("{\"files\":[{\"id\":\"s9\",\"mimeType\":"
                    + "\"application/vnd.google-apps.shortcut\",\"shortcutDetails\":{\"targetId\":\"fx\"}}]}"));

            Recorder run = discover();

            assertEquals(Coverage.PARTIAL, run.result.coverage());
            assertEquals(SourceError.Kind.REJECTED, run.failures.get(0).kind());
        }

        @Test
        @DisplayName("empty pages that carry a token are confirmed once the listing ends")
        void emptyPagesWithATokenAreConfirmedAtTheEnd() throws SourceException {
            fake.script("%27" + DRIVE + "%27", json("{\"files\":[],\"nextPageToken\":\"t1\"}"),
                    json("{\"files\":[]}"));

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertTrue(fake.countRequests("/drive/v3/drives/") >= 1, "the empty listing was confirmed");
        }

        @Test
        @DisplayName("access lost behind empty pages with a token fails the run instead of counting as an empty drive")
        void lostAccessBehindEmptyPagesIsNotAnEmptyDrive() {
            fake.driveVisible = false;
            fake.script("%27" + DRIVE + "%27", json("{\"files\":[],\"nextPageToken\":\"t1\"}"),
                    json("{\"files\":[]}"));

            assertThrows(SourceException.class, () -> discover());
        }

        @Test
        @DisplayName("a text-named file that starts as a PDF is filtered as a PDF")
        void pdfNamedAsTextIsFilteredAsPdf() throws SourceException {
            byte[] pdf = "%PDF-1.4 no binary bytes in the first kilobytes".getBytes(StandardCharsets.ISO_8859_1);
            fake.file("p1", "notes.txt", "text/plain", DRIVE, pdf, GoogleDriveSourceConnector.md5Hex(pdf));
            config.setMimeTypes(List.of("text"));

            SourceDocument document = fetch("p1", false);

            assertEquals("", assertInstanceOf(Content.Text.class, document.content()).text());
            assertNull(document.versionToken());
        }

        @Test
        @DisplayName("a text file that only mentions %PDF- is still text")
        void textMentioningPdfIsText() throws SourceException {
            fake.file("t1", "notes.txt", "text/plain", DRIVE, "see the %PDF- header in the spec");
            config.setMimeTypes(List.of("text"));

            assertEquals("text/plain", assertInstanceOf(Content.FileBytes.class, fetch("t1", false).content()).mimeType());
        }

        @Test
        @DisplayName("an empty last page after listed files is confirmed before the listing is full")
        void emptyLastPageAfterFilesIsConfirmed() throws SourceException {
            fake.script("%27" + DRIVE + "%27",
                    json("{\"files\":[{\"id\":\"f1\",\"name\":\"a.txt\",\"mimeType\":\"text/plain\"}],"
                            + "\"nextPageToken\":\"t1\"}"),
                    json("{\"files\":[]}"));

            Recorder run = discover();

            assertEquals(Coverage.FULL_LISTING, run.result.coverage());
            assertTrue(fake.countRequests("/drive/v3/drives/") >= 1, "the empty last page was confirmed");
        }

        @Test
        @DisplayName("access lost after the first page cannot end a listing as full through an empty last page")
        void lostAccessBehindAnEmptyLastPageIsNotFull() {
            fake.driveVisible = false;
            fake.script("%27" + DRIVE + "%27",
                    json("{\"files\":[{\"id\":\"f1\",\"name\":\"a.txt\",\"mimeType\":\"text/plain\"}],"
                            + "\"nextPageToken\":\"t1\"}"),
                    json("{\"files\":[]}"));

            assertThrows(SourceException.class, () -> discover());
        }

        @Test
        @DisplayName("a folder listed several times in the configuration is checked once by the access check")
        void repeatedFolderIsCheckedOnce() throws SourceException {
            fake.folder("fa", "A", DRIVE);
            config.setFolderIds(List.of("fa", "fa", "fa"));

            connector.verifyAccess(context(false), new Partition(DRIVE, null));

            assertEquals(1, fake.countRequests("/drive/v3/files/fa?"));
        }

        @Test
        @DisplayName("data images are stripped outside code and kept inside code spans and fences")
        void codeExamplesKeepTheirImages() {
            String example = "![x](data:image/png;base64,AA)";
            assertEquals("see `" + example + "` here ",
                    GoogleDriveSourceConnector.withoutEmbeddedImages("see `" + example + "` here " + example));
            assertEquals("``a ` " + example + "``",
                    GoogleDriveSourceConnector.withoutEmbeddedImages("``a ` " + example + "``"));
            assertEquals("```code``` text ", GoogleDriveSourceConnector.withoutEmbeddedImages("```code``` text " + example));
            String fenced = "```\n" + example + "\n[ref]: <data:image/png;base64,AA>\n```";
            assertEquals(fenced, GoogleDriveSourceConnector.withoutEmbeddedImages(fenced));
            assertEquals(fenced + "\nafter ", GoogleDriveSourceConnector.withoutEmbeddedImages(fenced + "\nafter " + example));
        }

        @Test
        @DisplayName("many data-link openers with one distant closing parenthesis stay untouched, in linear time")
        void distantTerminatorIsLinear() {
            String line = "[l](data:text/plain,hi ".repeat(200_000) + ")";

            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertEquals(line, GoogleDriveSourceConnector.withoutEmbeddedImages(line)));
        }

        @Test
        @DisplayName("a Retry-After counts from the answer, not from the wait it interrupted")
        void retryAfterKeepsItsOriginalExpiry() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            Instant[] now = {Instant.now()};
            connector.clock = () -> now[0];
            // The wait is cut short after five seconds.
            connector.sleeper = wait -> {
                now[0] = now[0].plusSeconds(5);
                throw new InterruptedException();
            };
            var run = new SourceContext(source, "kb/handbook", "run-1", false, credentials,
                    now[0].plus(Duration.ofHours(1)));
            fake.script("f1?alt=media", FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded", "10"));

            assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            assertTrue(Thread.interrupted());
            waits.clear();
            connector.sleeper = waits::add;
            connector.fetch(listing.item("f2"), run);

            assertEquals(List.of(Duration.ofSeconds(5)), waits, "only what is left of the original ten seconds");
        }

        @Test
        @DisplayName("a long line of data links that are not images is handled in linear time and left alone")
        void longLineOfDataLinksIsLinear() {
            String links = "[l](data:text/plain,hi) ".repeat(20_000);

            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertEquals(links, GoogleDriveSourceConnector.withoutEmbeddedImages(links)));
        }

        @Test
        @DisplayName("a 503 Retry-After one file could not wait out holds back the rest of the run")
        void serverErrorRetryAfterHoldsBackTheRun() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            SourceContext run = runContext(Instant.now());
            fake.script("f1?alt=media", FakeDrive.error(503, null, "Backend Error", "120"));

            assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            var held = assertThrows(SourceException.class, () -> connector.fetch(listing.item("f2"), run));

            assertEquals(SourceError.Kind.THROTTLED, held.error().kind());
            assertEquals(0, fake.countRequests("f2?alt=media"), "no request inside the cooldown");
        }

        @Test
        @DisplayName("a Retry-After too large to add to the clock is still classified, and holds the run to its deadline")
        void unboundedRetryAfterDoesNotEscape() throws SourceException {
            fake.file("f1", "a.txt", "text/plain", DRIVE, "a").file("f2", "b.txt", "text/plain", DRIVE, "b");
            Recorder listing = new Recorder(context(false));
            listing.result = connector.discover(listing);
            SourceContext run = runContext(Instant.now());
            fake.script("f1?alt=media",
                    FakeDrive.error(429, "rateLimitExceeded", "Rate Limit Exceeded", String.valueOf(Long.MAX_VALUE)));

            var failure = assertThrows(SourceException.class, () -> connector.fetch(listing.item("f1"), run));
            var held = assertThrows(SourceException.class, () -> connector.fetch(listing.item("f2"), run));

            assertEquals(SourceError.Kind.THROTTLED, failure.error().kind());
            assertEquals(SourceError.Kind.THROTTLED, held.error().kind());
            assertEquals(0, fake.countRequests("f2?alt=media"));
        }
    }
}
