/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.microsoft;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.integrations.microsoft.graph.GraphCall;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.KnownVersion;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Microsoft365FilesSourceConnectorTest {

    static final String DRIVE = "b!drive1";
    static final String DELTA = "/drives/b!drive1/root/delta";
    static final String NEXT = "https://graph.microsoft.com/v1.0/drives/b!drive1/root/delta?$skiptoken=page2";
    static final String DELTA_LINK = "https://graph.microsoft.com/v1.0/drives/b!drive1/root/delta?token=t1";

    private static final ObjectMapper JSON = new ObjectMapper();

    private GraphClient graph;
    private Microsoft365FilesSourceConnector connector;

    @BeforeEach
    void setUp() {
        graph = mock(GraphClient.class);
        connector = new Microsoft365FilesSourceConnector(graph, new DocumentExtractors(List.of(new PlainTextExtractor())), JSON);
    }

    static JsonNode json(String text) {
        try {
            return JSON.readTree(text.replace('\'', '"'));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    static String file(String id, String name, String cTag, long size) {
        return "{'id':'" + id + "','name':'" + name + "','cTag':'" + cTag + "','size':" + size
                + ",'file':{'mimeType':'text/plain'},'webUrl':'https://contoso.sharepoint.com/HR/" + name
                + "','parentReference':{'path':'/drives/b!drive1/root:/Policies'},"
                + "'lastModifiedBy':{'user':{'displayName':'Ada'}}}";
    }

    static String page(String link, boolean last, String... items) {
        return "{'value':[" + String.join(",", items) + "],'" + (last ? "@odata.deltaLink" : "@odata.nextLink") + "':'" + link + "'}";
    }

    static IngestionSource source(IngestionSource.Microsoft365FilesSource block) {
        var source = new IngestionSource();
        source.setId("sp");
        source.setName("hr-policies");
        source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
        source.setMicrosoft365Files(block);
        return source;
    }

    static IngestionSource.Microsoft365FilesSource byDrive() {
        var block = new IngestionSource.Microsoft365FilesSource();
        block.setConnection("graph-app");
        block.setDriveId(DRIVE);
        return block;
    }

    /** A discovery context that records what the connector does. */
    static class Recording implements DiscoveryContext {
        final SourceContext source;
        final String cursor;
        final List<WorkItem> accepted = new ArrayList<>();
        final List<String> checkpoints = new ArrayList<>();
        final Set<String> known = new HashSet<>();
        /** The version token a known document was recorded with. */
        String knownToken = "c";
        boolean cancelled;
        boolean ingestedBefore;
        /** Deadline checks answered before the deadline passes; negative for never. */
        int deadlineChecksLeft = -1;

        Recording(IngestionSource source, String cursor) {
            this.source = new SourceContext(source, "kb:sp", "run-1", false);
            this.cursor = cursor;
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
            return Optional.ofNullable(cursor);
        }

        @Override
        public Instant deadline() {
            if (deadlineChecksLeft == 0) {
                return Instant.now().minusSeconds(1);
            }
            if (deadlineChecksLeft > 0) {
                deadlineChecksLeft--;
            }
            return Instant.now().plus(Duration.ofMinutes(5));
        }

        @Override
        public Optional<KnownVersion> knownVersion(String documentId) {
            return known.contains(documentId) ? Optional.of(new KnownVersion(knownToken, null, null)) : Optional.empty();
        }

        @Override
        public boolean hasIngestedDocuments() {
            return ingestedBefore;
        }

        @Override
        public void accept(WorkItem item) {
            accepted.add(item);
        }

        @Override
        public void reportFailure(String documentId, String location, SourceError error) {
        }

        @Override
        public void checkpoint(String next) {
            checkpoints.add(next);
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }
    }

    @Nested
    class Discovery {

        @Test
        @DisplayName("a first run pages the library's delta, checkpoints each page and ends on the delta link")
        void firstRunListsEverything() throws Exception {
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(NEXT, false,
                    file("i1", "intro.txt", "c1", 10),
                    "{'id':'f1','name':'Policies','folder':{}}",
                    file("i2", "setup.exe", "c2", 10))));
            when(graph.getJson(any(), eq(NEXT))).thenReturn(json(page(DELTA_LINK, true, file("i3", "leave.txt", "c3", 10))));
            var context = new Recording(source(byDrive()), null);

            DiscoveryResult result = connector.discover(context);

            assertEquals(StopReason.COMPLETED, result.stopReason());
            assertEquals(Coverage.FULL_LISTING, result.coverage());
            assertEquals(List.of("i1", "i3"), context.accepted.stream().map(WorkItem::documentId).toList(),
                    "the folder and the unreadable type are skipped");
            WorkItem first = context.accepted.getFirst();
            assertEquals("c1", first.versionToken(), "cTag: content changes only");
            assertEquals("/Policies/intro.txt", first.hints().get(Microsoft365FilesSourceConnector.HINT_PATH));
            // The citation rides along, so a file renamed without a content change (same
            // hash, not downloaded) still gets its new name and link.
            assertEquals(new WorkItem.Citation("intro.txt", "https://contoso.sharepoint.com/HR/intro.txt"), first.citation());
            assertTrue(connector.reportsCitationAtDiscovery());
            assertEquals(1, context.checkpoints.size());
            assertEquals(NEXT, JSON.readTree(context.checkpoints.getFirst()).path("link").asText());
            assertEquals(DELTA_LINK, JSON.readTree(result.nextCursor()).path("link").asText());
        }

        @Test
        @DisplayName("a run with a cursor resumes from its link and is incremental")
        void resumesFromTheCursor() throws Exception {
            when(graph.getJson(any(), eq(DELTA_LINK))).thenReturn(json(page(DELTA_LINK + "2", true, file("i4", "new.txt", "c4", 10))));
            var context = new Recording(source(byDrive()), "{\"v\":1,\"link\":\"" + DELTA_LINK + "\"}");

            DiscoveryResult result = connector.discover(context);

            assertEquals(Coverage.INCREMENTAL, result.coverage());
            verify(graph, never()).getJson(any(), eq(DELTA));
            assertEquals(List.of("i4"), context.accepted.stream().map(WorkItem::documentId).toList());
        }

        @Test
        @DisplayName("startFromLatest asks for token=latest and lists nothing, so absence means nothing")
        void startFromLatest() throws Exception {
            var block = byDrive();
            block.setStartFromLatest(true);
            when(graph.getJson(any(), eq(DELTA + "?token=latest"))).thenReturn(json(page(DELTA_LINK, true)));
            var context = new Recording(source(block), null);

            DiscoveryResult result = connector.discover(context);

            assertEquals(Coverage.INCREMENTAL, result.coverage());
            assertTrue(context.accepted.isEmpty());
        }

        @Test
        @DisplayName("a deleted item the knowledge base holds is a DELETE; one it never held is nothing")
        void deletions() throws Exception {
            when(graph.getJson(any(), eq(DELTA_LINK))).thenReturn(json(page(DELTA_LINK, true,
                    "{'id':'i1','deleted':{'state':'deleted'}}", "{'id':'zz','deleted':{}}")));
            var context = new Recording(source(byDrive()), "{\"v\":1,\"link\":\"" + DELTA_LINK + "\"}");
            context.known.add("i1");

            connector.discover(context);

            assertEquals(1, context.accepted.size());
            assertEquals(WorkItem.Action.DELETE, context.accepted.getFirst().action());
            assertEquals("i1", context.accepted.getFirst().documentId());
        }

        @Test
        @DisplayName("a file over maxFileBytes is skipped without being handed over")
        void oversizedFileSkipped() throws Exception {
            var block = byDrive();
            block.setMaxFileBytes(100L);
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(DELTA_LINK, true, file("i1", "big.txt", "c1", 101))));
            var context = new Recording(source(block), null);

            connector.discover(context);

            assertTrue(context.accepted.isEmpty());
        }

        @Test
        @DisplayName("maxFiles stops at the end of the page that reaches it, checkpointed, so every run gets further")
        void maxFilesStopsAtAPageBoundary() throws Exception {
            var block = byDrive();
            block.setMaxFiles(1);
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(NEXT, false,
                    file("i1", "a.txt", "c1", 1), file("i2", "b.txt", "c2", 1))));
            var context = new Recording(source(block), null);

            DiscoveryResult result = connector.discover(context);

            assertEquals(StopReason.PAGE_LIMIT, result.stopReason());
            assertEquals(Coverage.PARTIAL, result.coverage());
            assertNull(result.nextCursor());
            assertEquals(List.of("i1", "i2"), context.accepted.stream().map(WorkItem::documentId).toList(),
                    "the page is finished, not replayed");
            assertEquals(1, context.checkpoints.size());
            assertEquals(NEXT, JSON.readTree(context.checkpoints.getFirst()).path("link").asText());
            verify(graph, never()).getJson(any(), eq(NEXT));
        }

        @Test
        @DisplayName("a resync from nothing over an ingested library is not cut short by maxFiles, so it can reconcile deletions")
        void aResyncOfAnIngestedLibraryIsListedWholeInOneRun() throws Exception {
            var block = byDrive();
            block.setMaxFiles(1);
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(NEXT, false,
                    file("i1", "a.txt", "c1", 1), file("i2", "b.txt", "c2", 1))));
            when(graph.getJson(any(), eq(NEXT))).thenReturn(json(page(DELTA_LINK, true, file("i3", "c.txt", "c3", 1))));
            var context = new Recording(source(block), null);
            context.ingestedBefore = true;

            DiscoveryResult result = connector.discover(context);

            assertEquals(StopReason.COMPLETED, result.stopReason());
            assertEquals(Coverage.FULL_LISTING, result.coverage(), "one run lists the whole library, so deleted documents are reconciled");
            assertEquals(List.of("i1", "i2", "i3"), context.accepted.stream().map(WorkItem::documentId).toList());
        }

        @Test
        @DisplayName("a page of files that all count again cannot stall the run: the next run starts past it")
        void aPageOfFilesThatAlwaysCountDoesNotStall() throws Exception {
            var block = byDrive();
            block.setMaxFiles(1);
            String noVersion = "{'id':'i1','name':'a.txt','size':1,'file':{'mimeType':'text/plain'}}";
            String noVersion2 = "{'id':'i2','name':'b.txt','size':1,'file':{'mimeType':'text/plain'}}";
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(NEXT, false, noVersion, noVersion2)));
            var first = new Recording(source(block), null);
            connector.discover(first);
            assertNull(first.accepted.getFirst().versionToken());

            when(graph.getJson(any(), eq(NEXT))).thenReturn(json(page(DELTA_LINK, true, file("i3", "c.txt", "c3", 1))));
            var second = new Recording(source(block), first.checkpoints.getLast());
            DiscoveryResult result = connector.discover(second);

            assertEquals(List.of("i3"), second.accepted.stream().map(WorkItem::documentId).toList());
            assertEquals(StopReason.COMPLETED, result.stopReason());
        }

        @Test
        @DisplayName("without a cTag the content hash versions a file, so a re-listing of an ingested library downloads nothing")
        void quickXorHashVersionsWhenDeltaOmitsTheCTag() throws Exception {
            var block = byDrive();
            block.setMaxFiles(1);
            String a = "{'id':'i1','name':'a.txt','size':1,'file':{'mimeType':'text/plain','hashes':{'quickXorHash':'h1'}}}";
            String b = "{'id':'i2','name':'b.txt','size':1,'file':{'mimeType':'text/plain','hashes':{'quickXorHash':'h1'}}}";
            String c = "{'id':'i3','name':'c.txt','size':1,'file':{'mimeType':'text/plain','hashes':{'quickXorHash':'h1'}}}";
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(NEXT, false, a, b)));
            when(graph.getJson(any(), eq(NEXT))).thenReturn(json(page(DELTA_LINK, true, c)));
            var context = new Recording(source(block), null);
            context.known.addAll(List.of("i1", "i2", "i3"));
            context.knownToken = "qxh:h1";

            DiscoveryResult result = connector.discover(context);

            assertEquals(StopReason.COMPLETED, result.stopReason(), "no file changed, so maxFiles is never reached");
            assertEquals(Coverage.FULL_LISTING, result.coverage(), "one run lists the whole library, so absence is reconciled");
            assertEquals("qxh:h1", context.accepted.getFirst().versionToken());
        }

        @Test
        @DisplayName("the version is the content hash, else the cTag, else the eTag, each kept apart by its prefix")
        void versionPrefersTheContentHash() {
            assertEquals("qxh:h", Microsoft365FilesSourceConnector.versionOf(
                    json("{'cTag':'c','eTag':'e','file':{'hashes':{'quickXorHash':'h'}}}")));
            assertEquals("c", Microsoft365FilesSourceConnector.versionOf(json("{'cTag':'c','eTag':'e','file':{}}")));
            assertEquals("etag:e", Microsoft365FilesSourceConnector.versionOf(json("{'eTag':'e','file':{}}")));
            assertNull(Microsoft365FilesSourceConnector.versionOf(json("{'file':{}}")));
        }

        @Test
        @DisplayName("startFromLatest never skips changes once the source holds documents: it lists in full instead")
        void startFromLatestOnlyForAFreshSource() throws Exception {
            var block = byDrive();
            block.setStartFromLatest(true);
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(DELTA_LINK, true, file("i1", "a.txt", "c1", 1))));
            var context = new Recording(source(block), null);
            context.ingestedBefore = true;

            DiscoveryResult result = connector.discover(context);

            verify(graph, never()).getJson(any(), eq(DELTA + "?token=latest"));
            assertEquals(Coverage.FULL_LISTING, result.coverage());
            assertEquals(1, context.accepted.size());
        }

        @Test
        @DisplayName("maxFiles counts downloads, so a page of unchanged files replayed next run does not stop it again")
        void maxFilesCountsOnlyChangedFiles() throws Exception {
            var block = byDrive();
            block.setMaxFiles(1);
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(DELTA_LINK, true,
                    file("i1", "a.txt", "c1", 1), file("i2", "b.txt", "c1", 1), file("i3", "c.txt", "c9", 1))));
            var context = new Recording(source(block), null);
            context.known.addAll(List.of("i1", "i2", "i3"));
            context.knownToken = "c1";

            DiscoveryResult result = connector.discover(context);

            assertEquals(StopReason.COMPLETED, result.stopReason(), "i1 and i2 are unchanged; only i3 is downloaded");
            assertEquals(3, context.accepted.size());
        }

        @Test
        @DisplayName("the deadline is checked per item, because each one is downloaded and embedded before the next")
        void deadlinePerItem() throws Exception {
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(DELTA_LINK, true,
                    file("i1", "a.txt", "c1", 1), file("i2", "b.txt", "c2", 1))));
            var context = new Recording(source(byDrive()), null);
            context.deadlineChecksLeft = 2;

            DiscoveryResult result = connector.discover(context);

            assertEquals(StopReason.TIME_LIMIT, result.stopReason());
            assertEquals(Coverage.PARTIAL, result.coverage());
            assertEquals(1, context.accepted.size());
            assertNull(result.nextCursor());
        }

        @Test
        @DisplayName("a held file renamed to an unreadable format, or grown past the limit, is deleted")
        void knownFileThatBecameUnreadableIsDeleted() throws Exception {
            var block = byDrive();
            block.setMaxFileBytes(100L);
            when(graph.getJson(any(), eq(DELTA_LINK))).thenReturn(json(page(DELTA_LINK, true,
                    file("i1", "a.txt.old", "c2", 1), file("i2", "b.txt", "c2", 101), file("i3", "never.bin", "c1", 1))));
            var context = new Recording(source(block), "{\"v\":1,\"link\":\"" + DELTA_LINK + "\"}");
            context.known.addAll(List.of("i1", "i2"));

            connector.discover(context);

            assertEquals(List.of("i1", "i2"), context.accepted.stream().map(WorkItem::documentId).toList());
            assertTrue(context.accepted.stream().allMatch(item -> item.action() == WorkItem.Action.DELETE));
        }

        @Test
        @DisplayName("a cursor Graph no longer accepts is CURSOR_INVALID, for the framework to list again")
        void goneCursorIsInvalid() throws Exception {
            when(graph.getJson(any(), eq(DELTA_LINK)))
                    .thenThrow(new GraphException(GraphException.Kind.CURSOR_INVALID, 410, "resyncRequired", null, "gone", null));
            var context = new Recording(source(byDrive()), "{\"v\":1,\"link\":\"" + DELTA_LINK + "\"}");

            SourceException e = assertThrows(SourceException.class, () -> connector.discover(context));
            assertInstanceOf(SourceError.CursorInvalid.class, e.error());
        }

        @Test
        @DisplayName("an unreadable cursor lists the library again rather than failing")
        void unreadableCursorListsAgain() throws Exception {
            when(graph.getJson(any(), eq(DELTA))).thenReturn(json(page(DELTA_LINK, true)));

            connector.discover(new Recording(source(byDrive()), "{\"v\":99}"));

            verify(graph).getJson(any(), eq(DELTA));
        }
    }

    @Nested
    class Partitions {

        @Test
        @DisplayName("a configured driveId is the partition, with no lookup")
        void driveIdIsThePartition() throws Exception {
            var partitions = connector.listPartitions(new SourceContext(source(byDrive()), "kb:sp", "r", false));
            assertEquals(List.of(new Partition(DRIVE, null)), partitions);
            verify(graph, never()).getJson(any(), anyString());
        }

        @Test
        @DisplayName("a site and library name resolve to the drive, the site path encoded per segment")
        void siteAndNameResolve() throws Exception {
            var block = new IngestionSource.Microsoft365FilesSource();
            block.setConnection("graph-app");
            block.setSite("contoso.sharepoint.com:/sites/HR Team");
            block.setDriveName(" Policies ");
            when(graph.getJson(any(), eq("/sites/contoso.sharepoint.com:/sites/HR%20Team?$select=id"))).thenReturn(json("{'id':'site,1,2'}"));
            when(graph.getJson(any(), eq("/sites/site,1,2/drives?$select=id,name")))
                    .thenReturn(json("{'value':[{'id':'b!x','name':'Documents'},{'id':'b!y','name':'policies'}]}"));

            var partitions = connector.listPartitions(new SourceContext(source(block), "kb:sp", "r", false));

            assertEquals("b!y", partitions.getFirst().id(), "the library name matches case-insensitively");
        }

        @Test
        @DisplayName("the library list is followed across pages")
        void drivesArePaged() throws Exception {
            var block = new IngestionSource.Microsoft365FilesSource();
            block.setConnection("graph-app");
            block.setSite("contoso.sharepoint.com");
            String second = "https://graph.microsoft.com/v1.0/sites/s1/drives?$skiptoken=2";
            when(graph.getJson(any(), eq("/sites/contoso.sharepoint.com?$select=id"))).thenReturn(json("{'id':'s1'}"));
            when(graph.getJson(any(), eq("/sites/s1/drives?$select=id,name")))
                    .thenReturn(json("{'value':[{'id':'b!x','name':'Archive'}],'@odata.nextLink':'" + second + "'}"));
            when(graph.getJson(any(), eq(second))).thenReturn(json("{'value':[{'id':'b!d','name':'Documents'}]}"));

            var partitions = connector.listPartitions(new SourceContext(source(block), "kb:sp", "r", false));

            assertEquals("b!d", partitions.getFirst().id());
        }

        @Test
        @DisplayName("a library the site does not have is NOT_FOUND, naming the grant to check")
        void missingLibrary() throws Exception {
            var block = new IngestionSource.Microsoft365FilesSource();
            block.setConnection("graph-app");
            block.setSite("contoso.sharepoint.com");
            when(graph.getJson(any(), eq("/sites/contoso.sharepoint.com?$select=id"))).thenReturn(json("{'id':'s1'}"));
            when(graph.getJson(any(), eq("/sites/s1/drives?$select=id,name"))).thenReturn(json("{'value':[]}"));

            SourceException e = assertThrows(SourceException.class,
                    () -> connector.listPartitions(new SourceContext(source(block), "kb:sp", "r", false)));
            assertInstanceOf(SourceError.NotFound.class, e.error());
            assertTrue(e.error().reason().contains("Sites.Selected"), e.error().reason());
        }

        @Test
        @DisplayName("every call is app-only on the source's connection")
        void appOnlyCalls() throws Exception {
            when(graph.getJson(any(), anyString())).thenReturn(json("{'id':'" + DRIVE + "'}"));
            connector.verifyAccess(new SourceContext(source(byDrive()), "kb:sp", "r", false), new Partition(DRIVE, null));
            ArgumentCaptor<GraphCall> call = ArgumentCaptor.forClass(GraphCall.class);
            verify(graph).getJson(call.capture(), eq("/drives/b!drive1?$select=id"));
            assertEquals("graph-app", call.getValue().connection());
            assertTrue(!call.getValue().perUser());
        }
    }

    @Nested
    class Fetch {

        @Test
        @DisplayName("content comes from /content within maxFileBytes, cited by its webUrl")
        void downloadsAndCites() throws Exception {
            when(graph.downloadContent(any(), eq("/drives/b!drive1/items/i1/content"),
                    eq(IngestionSource.Microsoft365FilesSource.DEFAULT_MAX_FILE_BYTES)))
                    .thenReturn("Leave policy".getBytes(StandardCharsets.UTF_8));
            var item = WorkItem.upsert("i1", "c1", new Partition(DRIVE, null),
                    Map.of(Microsoft365FilesSourceConnector.HINT_NAME, "leave.txt",
                            Microsoft365FilesSourceConnector.HINT_WEB_URL, "https://contoso.sharepoint.com/HR/leave.txt"));

            SourceDocument document = connector.fetch(item, new SourceContext(source(byDrive()), "kb:sp", "r", false));

            assertEquals("https://contoso.sharepoint.com/HR/leave.txt", document.citationUrl());
            assertEquals("leave.txt", document.title());
            assertEquals("c1", document.versionToken());
            assertEquals(IngestionSource.TYPE_MICROSOFT_365_FILES, document.metadata().get(SourceMetadataKeys.PROVIDER));
        }

        @Test
        @DisplayName("a file gone since the listing is NOT_FOUND; a refused grant is AUTH with the grant to check")
        void fetchFailures() throws Exception {
            var item = WorkItem.upsert("i1", "c1", new Partition(DRIVE, null), Map.of());
            var context = new SourceContext(source(byDrive()), "kb:sp", "r", false);
            when(graph.downloadContent(any(), anyString(), anyLong()))
                    .thenThrow(new GraphException(GraphException.Kind.NOT_FOUND, 404, null, null, "gone", null))
                    .thenThrow(new GraphException(GraphException.Kind.FORBIDDEN, 403, "accessDenied", null, "denied", null));

            assertInstanceOf(SourceError.NotFound.class, assertThrows(SourceException.class, () -> connector.fetch(item, context)).error());
            SourceError denied = assertThrows(SourceException.class, () -> connector.fetch(item, context)).error();
            assertInstanceOf(SourceError.Auth.class, denied);
            assertTrue(denied.reason().contains("Lists.SelectedOperations.Selected"), denied.reason());
        }
    }

    @Test
    @DisplayName("an id Graph returns that could change the path or query is refused before any call")
    void graphIdsAreCheckedBeforeTheyAreSpliced() throws Exception {
        var block = new IngestionSource.Microsoft365FilesSource();
        block.setConnection("graph-app");
        block.setSite("contoso.sharepoint.com");
        when(graph.getJson(any(), eq("/sites/contoso.sharepoint.com?$select=id"))).thenReturn(json("{'id':'s1/../../users'}"));

        SourceException e = assertThrows(SourceException.class,
                () -> connector.listPartitions(new SourceContext(source(block), "kb:sp", "r", false)));
        assertInstanceOf(SourceError.Rejected.class, e.error());
        verify(graph, never()).getJson(any(), eq("/sites/s1/../../users/drives?$select=id,name"));
        assertEquals("b!a,b.c_d-e", Microsoft365FilesSourceConnector.id("b!a,b.c_d-e"));
        assertThrows(SourceException.class, () -> Microsoft365FilesSourceConnector.id(".."));
        assertThrows(SourceException.class, () -> Microsoft365FilesSourceConnector.id("."));
    }

    @Test
    @DisplayName("throttling keeps Graph's Retry-After as the hint")
    void throttledKeepsRetryAfter() {
        SourceError error = Microsoft365FilesSourceConnector.classify(
                new GraphException(GraphException.Kind.THROTTLED, 429, null, Duration.ofSeconds(30), "slow down", null));
        assertInstanceOf(SourceError.Throttled.class, error);
        assertEquals(Duration.ofSeconds(30), ((SourceError.Throttled) error).retryAfterHint());
    }
}
