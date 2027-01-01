/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.ingestion.connector.ChangeFeed;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.KnownVersion;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Drive connector's change-feed calls against {@link FakeDrive}: the Shared
 * Drive parameters on every call, the quota units each costs, and what a cursor
 * that cannot be used leads to.
 */
class GoogleDriveChangeFeedTest {

    private static final String DRIVE = "0AdriveAAA";

    private FakeDrive fake;
    private GoogleDriveSourceConnector connector;
    private IngestionSource source;
    private final List<Integer> charged = new ArrayList<>();

    @BeforeEach
    void setUp() {
        fake = new FakeDrive(DRIVE);
        connector = new GoogleDriveSourceConnector(fake, new DocumentExtractors(List.of(new PlainTextExtractor())));
        connector.sleeper = duration -> {
        };
        connector.quota = new DriveQuota(1_000_000, null) {
            @Override
            Duration reserve(String connection, int units, Instant now) {
                charged.add(units);
                return super.reserve(connection, units, now);
            }
        };
        GoogleDriveSource config = new GoogleDriveSource();
        config.setConnection("google-drive-sa");
        config.setSharedDriveId(DRIVE);
        source = new IngestionSource();
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(config);
        fake.folder("fa", "Policies", DRIVE).file("f1", "leave.txt", "text/plain", "fa", "Leave is 25 days.");
    }

    @Test
    @DisplayName("every change-feed call names the Shared Drive and the all-drives flags, and is charged in units")
    void sharedDriveParametersAndUnits() throws SourceException {
        Context first = new Context(null);
        DiscoveryResult backfill = connector.discover(first);
        assertEquals(ChangeFeed.Status.STARTED, backfill.changeFeed().status());
        int listingCharges = charged.size();
        assertEquals(fake.requests.size(), listingCharges, "every request is charged, retries included");

        fake.file("f2", "travel.txt", "text/plain", "fa", "Travel is booked through the portal.");
        charged.clear();
        int before = fake.requests.size();
        Context second = new Context(backfill.settledCursor());
        DiscoveryResult feed = connector.discover(second);

        assertEquals(ChangeFeed.Status.APPLIED, feed.changeFeed().status());
        assertEquals(Coverage.INCREMENTAL, feed.coverage());
        assertEquals(List.of("f2"), second.accepted.stream().map(WorkItem::documentId).toList());
        List<URI> calls = fake.requests.subList(before, fake.requests.size());
        assertEquals(calls.size(), charged.size(), "the feed's calls are charged too");
        assertTrue(charged.stream().allMatch(units -> units == DriveQuota.LIST_UNITS));
        assertTrue(fake.requests.stream().filter(uri -> uri.getPath().startsWith("/drive/v3/changes"))
                .allMatch(uri -> uri.getRawQuery().contains("driveId=" + DRIVE)
                        && uri.getRawQuery().contains("supportsAllDrives=true")),
                String.valueOf(fake.requests));
        assertTrue(fake.requests.stream().filter(uri -> uri.getPath().equals("/drive/v3/changes"))
                .allMatch(uri -> uri.getRawQuery().contains("includeItemsFromAllDrives=true")
                        && uri.getRawQuery().contains("includeRemoved=true")));
        assertEquals(1, fake.countRequests("/drive/v3/changes?"));
    }

    @Test
    @DisplayName("a file the feed hands over carries the same path and chain the listing gives it")
    void feedHintsMatchTheListing() throws SourceException {
        fake.folder("fb", "Travel", "fa").file("f3", "rules.txt", "text/plain", "fb", "Book early.");
        Context first = new Context(null);
        DiscoveryResult backfill = connector.discover(first);
        WorkItem listed = first.accepted.stream().filter(item -> item.documentId().equals("f3")).findFirst()
                .orElseThrow();
        fake.file("f4", "visas.txt", "text/plain", "fb", "Visas are applied for early.");

        Context second = new Context(backfill.settledCursor());
        connector.discover(second);

        WorkItem fed = second.accepted.get(0);
        assertEquals("f4", fed.documentId());
        assertEquals("Policies/Travel/visas.txt", fed.hints().get(GoogleDriveSourceConnector.HINT_PATH));
        assertEquals("Policies/Travel/rules.txt", listed.hints().get(GoogleDriveSourceConnector.HINT_PATH));
        assertEquals(listed.hints().get(GoogleDriveSourceConnector.HINT_FOLDERS),
                fed.hints().get(GoogleDriveSourceConnector.HINT_FOLDERS));
    }

    @Test
    @DisplayName("a start-token request that keeps failing costs only the cursor: the source is still listed")
    void baselineFailureStillLists() throws SourceException {
        var down = FakeDrive.error(503, "backendError", "Service unavailable");
        fake.script("/drive/v3/changes/startPageToken", down, down, down, down, down, down, down, down, down, down);

        Context context = new Context(null);
        DiscoveryResult result = connector.discover(context);

        assertEquals(Coverage.FULL_LISTING, result.coverage());
        assertTrue(context.accepted.stream().anyMatch(item -> item.documentId().equals("f1")), "the listing ran");
        assertEquals(null, result.nextCursor(), "no cursor is published without a baseline");
        assertEquals(ChangeFeed.Status.NOT_STARTED, result.changeFeed().status(), "no token was taken");

        fake.script("/drive/v3/changes/startPageToken", down, down, down, down, down, down, down, down, down, down);
        DiscoveryResult unusable = connector.discover(
                new Context("{\"v\":1,\"t\":\"c1\",\"d\":\"0AotherDrive\",\"s\":\"x\",\"r\":false}"));
        assertEquals(ChangeFeed.Status.NOT_STARTED, unusable.changeFeed().status(), "nor was it reset");
        assertEquals(Coverage.FULL_LISTING, unusable.coverage());
    }
    @Test
    @DisplayName("a cursor that cannot be read, or one taken for another drive, lists in full from a new token")
    void unusableCursorLists() throws SourceException {
        for (String stored : List.of("not json", "{\"v\":1,\"t\":\"c1\",\"d\":\"0AotherDrive\",\"s\":\"x\",\"r\":false}")) {
            Context context = new Context(stored);
            DiscoveryResult result = connector.discover(context);
            assertEquals(Coverage.FULL_LISTING, result.coverage(), stored);
            assertEquals(stored.startsWith("{") ? ChangeFeed.Status.RESET : ChangeFeed.Status.STARTED,
                    result.changeFeed().status(), stored);
            assertTrue(result.nextCursor().contains("\"t\":\"" + fake.currentToken() + "\""));
        }
    }

    @Test
    @DisplayName("a revoked credential fails the run instead of reading as an empty feed")
    void revokedCredentialFails() throws SourceException {
        DiscoveryResult backfill = connector.discover(new Context(null));
        fake.script("/drive/v3/changes?", FakeDrive.error(403, "insufficientPermissions", "Forbidden"));
        Context second = new Context(backfill.settledCursor());

        SourceException failure = assertThrows(SourceException.class,
                () -> connector.discover(second));

        assertEquals(SourceError.Kind.AUTH, failure.error().kind());
        assertTrue(second.accepted.isEmpty());
        assertTrue(second.committed.isEmpty());
    }

    @Test
    @DisplayName("the folder above a configured one, trashed, fails the run rather than delete its documents")
    void rootGoneFails() throws SourceException {
        fake.folder("fb", "Travel", "fa").file("f3", "rules.txt", "text/plain", "fb", "Book early.");
        source.getGoogleDrive().setFolderIds(List.of("fb"));
        DiscoveryResult backfill = connector.discover(new Context(null));
        fake.trash("fa");
        Context second = new Context(backfill.settledCursor());
        second.known.add("f3");

        SourceException failure = assertThrows(SourceException.class, () -> connector.discover(second));

        assertEquals(SourceError.Kind.AUTH, failure.error().kind());
        assertTrue(second.accepted.isEmpty(), "nothing is deleted: " + second.accepted);
    }

    /** A framework that keeps a cursor, and records what the feed commits. */
    private final class Context implements DiscoveryContext {
        private final String cursor;
        final List<WorkItem> accepted = new ArrayList<>();
        final List<String> committed = new ArrayList<>();
        final Set<String> known = new HashSet<>();

        Context(String cursor) {
            this.cursor = cursor;
        }

        @Override
        public SourceContext source() {
            return new SourceContext(source, "kb/handbook", "run-1", false,
                    (name, url) -> new ResolvedCredential("Authorization", "Bearer fixture-token"));
        }

        @Override
        public Partition partition() {
            return new Partition(DRIVE, null);
        }

        @Override
        public Optional<String> cursor() {
            return Optional.ofNullable(cursor);
        }

        @Override
        public boolean keepsCursor() {
            return true;
        }

        @Override
        public boolean commitCursor(String next) {
            committed.add(next);
            return true;
        }

        @Override
        public boolean isKnown(String documentId) {
            return known.contains(documentId);
        }

        @Override
        public Instant deadline() {
            return Instant.now().plus(Duration.ofMinutes(10));
        }

        @Override
        public Optional<KnownVersion> knownVersion(String documentId) {
            return Optional.empty();
        }

        @Override
        public void accept(WorkItem item) {
            accepted.add(item);
        }

        @Override
        public void reportFailure(String documentId, String location, SourceError error) {
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    }
}
