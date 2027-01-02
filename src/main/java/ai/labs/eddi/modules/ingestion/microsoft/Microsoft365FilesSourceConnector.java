/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.microsoft;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.Microsoft365FilesSource;
import ai.labs.eddi.integrations.microsoft.graph.GraphCall;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A SharePoint document library (or a OneDrive) as a knowledge source, read
 * through Microsoft Graph — type {@code microsoft365Files}, phase S1 of the
 * ingestion source plan (§7).
 *
 * <h2>Discovery: Graph {@code delta}, style B</h2>
 * <p>
 * One call is both the backfill and the change feed: {@code GET
 * /drives/{id}/root/delta} pages through every item of the library
 * ({@code @odata.nextLink}) and ends with an {@code @odata.deltaLink}, which
 * the next run resumes from and which returns only what changed. Each page's
 * link is checkpointed once its items are handed over, so a library larger than
 * one run is read over several, and the framework stores a link only when
 * everything before it was recorded. A first run with {@code startFromLatest}
 * asks for {@code token=latest} and ingests only later changes. A link Graph no
 * longer accepts ({@code 410 Gone}, with {@code resyncChangesApplyDifferences}
 * or {@code resyncChangesUploadDifferences}) is
 * {@link SourceError.CursorInvalid}: the framework lists the library again,
 * which is the comparison with local state Microsoft asks for.
 *
 * <p>
 * {@code maxFiles} is checked at the end of a page, never in the middle of one:
 * the run stops on the page where it reaches the limit, with that page
 * checkpointed. Every run therefore gets at least one page further, whatever
 * the page holds — files without a usable version, files that cannot be read
 * and are downloaded again on every replay.
 *
 * <p>
 * The cursor is {@code {"v":1,"link":"https://graph.microsoft.com/..."}}. The
 * Graph client follows only links on its own host and path.
 *
 * <h2>Discovery with a folder scope: a walk, style C</h2>
 * <p>
 * {@code delta} covers only a whole library, does not report paths, and does
 * not return the files below a folder that was renamed. So a source that names
 * folders lists them instead, on every run, folder by folder
 * ({@code /items/{id}/children}), and keeps no cursor. Unchanged files are
 * recognised by their version and not downloaded, a file moved out of the scope
 * or deleted is absent from a complete listing, and each chunk carries its
 * folder chain ({@link SourceMetadataKeys#FOLDER_IDS}) for retrieval to apply
 * the scope. A folder that could not be listed makes the run partial, never the
 * folder empty.
 *
 * <h2>Items</h2>
 * <ul>
 * <li>a file with a {@code file} facet and a readable extension is a document,
 * keyed by its item id (stable across renames and moves), versioned by its
 * content: {@code file.hashes.quickXorHash}, else {@code cTag}, else
 * {@code eTag} (see {@link #versionOf});</li>
 * <li>a {@code deleted} item the knowledge base holds is a {@code DELETE};</li>
 * <li>folders, files of other types and files over {@code maxFileBytes} are
 * skipped.</li>
 * </ul>
 *
 * <h2>Content</h2>
 * <p>
 * {@code /content}, through {@link GraphClient#downloadContent}. Until
 * 2027-04-01 Graph answers with a redirect to a pre-authenticated
 * ({@code tempauth}) download URL, which is fetched without the Graph token.
 * From then on Graph returns the content on the same request, as it already
 * does for an app a tenant opted in with
 * {@code Set-SPOTenantPreAuthSettings -UseGraphUrlIsEnabled}.
 *
 * <h2>Permissions</h2>
 * <p>
 * An app-only {@code OAUTH2_CLIENT_CREDENTIALS} connection with
 * {@code Sites.Selected} (read, granted on the site) or
 * {@code Lists.SelectedOperations.Selected} (read, granted on the library).
 * Never a tenant-wide read permission.
 *
 * <p>
 * With {@code drive: "me"} instead, the OneDrive of the person who owns the
 * knowledge base, through their own grant ({@code Files.Read}, delegated) and
 * {@link GraphCall#ingestion}. The drive's id is asked for on every run and the
 * rest is the same as for a library. Every Graph call carries the decorated
 * {@code User-Agent}, from the client.
 */
@ApplicationScoped
public class Microsoft365FilesSourceConnector implements SourceConnector {

    private static final Logger LOGGER = Logger.getLogger(Microsoft365FilesSourceConnector.class);

    static final String HINT_NAME = "name";
    static final String HINT_MIME_TYPE = "mimeType";
    static final String HINT_WEB_URL = "webUrl";
    static final String HINT_PATH = "path";
    static final String HINT_MODIFIED_AT = "modifiedAt";
    static final String HINT_AUTHOR = "author";
    static final String HINT_FOLDER_IDS = "folderIds";

    private static final int CURSOR_VERSION = 1;
    private static final String PERMISSION_HINT = "Grant the connection's app read access to this site "
            + "(Sites.Selected) or library (Lists.SelectedOperations.Selected).";

    private static final String OWN_DRIVE_HINT = "Link the account again with the delegated permission Files.Read.";

    private final GraphClient graph;
    private final DocumentExtractors extractors;
    private final ObjectMapper objectMapper;

    @Inject
    public Microsoft365FilesSourceConnector(GraphClient graph, DocumentExtractors extractors, ObjectMapper objectMapper) {
        this.graph = graph;
        this.extractors = extractors;
        this.objectMapper = objectMapper;
    }

    /** A file's name and link come from the delta listing. */
    @Override
    public boolean reportsCitationAtDiscovery() {
        return true;
    }

    @Override
    public String type() {
        return IngestionSource.TYPE_MICROSOFT_365_FILES;
    }

    private static Microsoft365FilesSource config(SourceContext context) {
        return context.source().getMicrosoft365Files();
    }

    private static GraphCall call(SourceContext context, String driveId, String operation) throws SourceException {
        Microsoft365FilesSource config = config(context);
        String concurrencyKey = driveId == null ? null : "drive:" + driveId;
        if (!config.readsOwnDrive()) {
            return GraphCall.service(config.getConnection(), concurrencyKey, operation);
        }
        if (context.stored() == null) {
            throw new SourceException(new SourceError.Auth("This run names no saved source, so there is nobody whose OneDrive it may read"));
        }
        return GraphCall.ingestion(config.getConnection(), context.stored(), concurrencyKey, operation);
    }

    /**
     * The library is the one partition, keyed by its drive id — resolved from the
     * site and library name every run, so a renamed library is found again and a
     * deleted one fails rather than reading nothing.
     */
    @Override
    public List<Partition> listPartitions(SourceContext context) throws SourceException {
        Microsoft365FilesSource config = config(context);
        if (config.readsOwnDrive()) {
            JsonNode drive = get(context, null, "onedrive.me", "/me/drive?$select=id");
            return List.of(new Partition(id(drive.path("id").asText(null)), "OneDrive"));
        }
        if (config.getDriveId() != null && !config.getDriveId().isBlank()) {
            return List.of(new Partition(config.getDriveId(), null));
        }
        String siteId = resolveSiteId(context, config.getSite());
        String wanted = config.driveNameOrDefault();
        String link = "/sites/" + id(siteId) + "/drives?$select=id,name";
        // Paged like every Graph collection; a site with more libraries than this is
        // better named by driveId.
        for (int page = 0; link != null && page < MAX_DRIVE_PAGES; page++) {
            JsonNode drives = get(context, null, "sharepoint.drives", link);
            for (JsonNode drive : drives.path("value")) {
                if (wanted.equalsIgnoreCase(drive.path("name").asText())) {
                    return List.of(new Partition(id(drive.path("id").asText()), drive.path("name").asText()));
                }
            }
            String next = drives.path("@odata.nextLink").asText(null);
            link = next == null || next.isBlank() ? null : next;
        }
        throw new SourceException(new SourceError.NotFound("Site '" + config.getSite() + "' has no document library named '"
                + wanted + "' that the connection can see. " + PERMISSION_HINT));
    }

    private String resolveSiteId(SourceContext context, String site) throws SourceException {
        int colon = site.indexOf(':');
        String host = colon < 0 ? site : site.substring(0, colon);
        String path = colon < 0 ? "" : site.substring(colon + 1);
        StringBuilder address = new StringBuilder("/sites/").append(GraphClient.segment(host));
        if (!path.isEmpty() && !"/".equals(path)) {
            address.append(':');
            for (String segment : path.split("/")) {
                if (!segment.isEmpty()) {
                    address.append('/').append(GraphClient.segment(segment));
                }
            }
        }
        address.append("?$select=id");
        String id = get(context, null, "sharepoint.site", address.toString()).path("id").asText(null);
        if (id == null || id.isBlank()) {
            throw new SourceException(new SourceError.NotFound("Graph returned no id for site '" + site + "'."));
        }
        return id;
    }

    @Override
    public void verifyAccess(SourceContext context, Partition partition) throws SourceException {
        get(context, partition.id(), "sharepoint.drive", "/drives/" + id(partition.id()) + "?$select=id");
    }

    @Override
    public DiscoveryResult discover(DiscoveryContext context) throws SourceException {
        SourceContext source = context.source();
        Microsoft365FilesSource config = config(source);
        String driveId = context.partition().id();
        if (config.hasFolderScope()) {
            if (context.cursor().isPresent()) {
                // Left by the time the whole library was read. A listing resumed from a
                // cursor counts as incremental, and would never find what the folder
                // scope dropped: the framework forgets it and starts again at once.
                throw new SourceException(new SourceError.CursorInvalid("the source now reads folders, not the whole "
                        + "library's change feed"));
            }
            return discoverFolders(context, config, driveId);
        }
        String resumeLink = context.cursor().map(this::linkOf).orElse(null);
        boolean fromNothing = resumeLink == null;
        // "From now" only for a source that never ingested anything. Without a cursor
        // after that — a reset, an expired token, a resync — starting from now would
        // skip every change since the last good cursor without a trace.
        boolean fromLatest = fromNothing && config.isStartFromLatest() && !context.hasIngestedDocuments();
        String link = fromNothing
                ? "/drives/" + id(driveId) + "/root/delta" + (fromLatest ? "?token=latest" : "")
                : resumeLink;
        // With token=latest the first answer is only a link: nothing was listed, so
        // absence must mean nothing.
        boolean listsEverything = fromNothing && !fromLatest;
        // A listing from nothing over a source that already holds documents (a reset
        // cursor, an
        // expired token) is the only thing that can find what was deleted meanwhile:
        // Graph reports
        // no deletions for a fresh enumeration. Listed over several runs it concludes
        // nothing, so
        // maxFiles does not cut it short; only the deadline and a cancel can.
        boolean resyncOfIngested = listsEverything && context.hasIngestedDocuments();

        // Files to download, not files seen: a page whose files are all unchanged costs
        // nothing and must not count.
        int toRead = 0;
        while (true) {
            if (context.isCancelled()) {
                return new DiscoveryResult(StopReason.CANCELLED, Coverage.PARTIAL, null, null);
            }
            if (Instant.now().isAfter(context.deadline())) {
                return new DiscoveryResult(StopReason.TIME_LIMIT, Coverage.PARTIAL, null, null);
            }
            JsonNode page = get(source, driveId, "sharepoint.delta", link);
            for (JsonNode item : page.path("value")) {
                // Each stop below is mid-page: the page gets no checkpoint and is replayed
                // next run, where what was recorded comes back unchanged by its version.
                if (context.isCancelled()) {
                    return new DiscoveryResult(StopReason.CANCELLED, Coverage.PARTIAL, null, null);
                }
                if (Instant.now().isAfter(context.deadline())) {
                    // Per item, because each one is downloaded and embedded before the next.
                    return new DiscoveryResult(StopReason.TIME_LIMIT, Coverage.PARTIAL, null, null);
                }
                if (handle(context, item, config, null)) {
                    toRead++;
                }
            }
            String next = page.path("@odata.nextLink").asText(null);
            String delta = page.path("@odata.deltaLink").asText(null);
            if (next != null && !next.isBlank()) {
                context.checkpoint(cursorOf(next));
                // A run that takes in nothing downloads nothing either, and stopping here would
                // read the same pages in every run.
                if (toRead >= config.maxFilesOrDefault() && !resyncOfIngested && !context.readsPastUnstoredCursor()) {
                    // At a page boundary only. Stopping mid-page replays that page next run,
                    // and a page whose files all count again (no usable version, unreadable
                    // formats downloaded every time) would stop at the same place for ever.
                    return new DiscoveryResult(StopReason.PAGE_LIMIT, Coverage.PARTIAL,
                            "maxFiles (" + config.maxFilesOrDefault() + ") reached", null);
                }
                link = next;
                continue;
            }
            if (delta == null || delta.isBlank()) {
                throw new SourceException(new SourceError.Transient("Graph ended a delta page with neither a next "
                        + "nor a delta link"));
            }
            return new DiscoveryResult(StopReason.COMPLETED, listsEverything ? Coverage.FULL_LISTING : Coverage.INCREMENTAL,
                    null, cursorOf(delta), null, Microsoft365FolderScope.wholeLibrarySignature(driveId));
        }
    }

    /** A folder still to be listed. */
    private record Folder(String id, String chain, String label) {
    }

    /**
     * Lists the folders in scope, breadth-first.
     *
     * <p>
     * {@code maxFiles} counts files to download, as for {@code delta}: files
     * already ingested cost nothing, so a scope larger than one run gets further
     * every run, without a cursor. The runs before the last are partial and
     * conclude nothing about deletions.
     */
    private DiscoveryResult discoverFolders(DiscoveryContext context, Microsoft365FilesSource config, String driveId)
            throws SourceException {
        SourceContext source = context.source();
        Microsoft365FolderScope scope = Microsoft365FolderScope.resolve(
                (operation, path) -> get(source, driveId, operation, path), config, driveId, context.resolvedScope().orElse(null));
        String resolved = scope.recordedState();
        if (resolved != null) {
            context.recordResolvedScope(resolved);
        }
        for (String warning : scope.warnings()) {
            LOGGER.warnf("Source '%s': %s", LogSanitizer.sanitize(source.source().getName()), LogSanitizer.sanitize(warning));
        }
        Deque<Folder> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        for (Microsoft365FolderScope.Root root : scope.roots()) {
            if (visited.add(root.id())) {
                queue.add(new Folder(root.id(), root.chain(), root.label()));
            }
        }
        int toRead = 0;
        String incomplete = null;
        while (!queue.isEmpty()) {
            Folder folder = queue.poll();
            String link = "/drives/" + id(driveId) + "/items/" + id(folder.id()) + "/children?$top=200&$select=" + CHILD_FIELDS;
            Set<String> links = new HashSet<>();
            while (link != null) {
                StopReason stop = stopReason(context);
                if (stop != null) {
                    return new DiscoveryResult(stop, Coverage.PARTIAL, null, null);
                }
                if (!links.add(link)) {
                    incomplete = "Graph repeated a page while listing " + folder.label();
                    break;
                }
                JsonNode page;
                try {
                    page = get(source, driveId, "sharepoint.children", link);
                } catch (SourceException e) {
                    SourceError.Kind kind = e.error().kind();
                    if (kind == SourceError.Kind.AUTH || kind == SourceError.Kind.THROTTLED) {
                        throw e;
                    }
                    context.reportFailure(null, folder.label(), e.error());
                    incomplete = folder.label() + " could not be listed: " + e.error().reason();
                    break;
                }
                for (JsonNode item : page.path("value")) {
                    stop = stopReason(context);
                    if (stop != null) {
                        return new DiscoveryResult(stop, Coverage.PARTIAL, null, null);
                    }
                    if (item.has("remoteItem") || item.has("package")) {
                        // A shortcut into another library, or a OneNote notebook: neither is
                        // a folder of this one.
                        continue;
                    }
                    if (item.has("folder")) {
                        String child = item.path("id").asText(null);
                        if (config.isIncludeSubfolders() && child != null && !child.isBlank() && !scope.excluded().contains(child)
                                && visited.add(child)) {
                            queue.add(new Folder(id(child), folder.chain() + child + "/", folder.label() + "/" + item.path("name").asText("")));
                        }
                    } else if (handle(context, item, config, folder.chain())) {
                        toRead++;
                    }
                }
                String next = page.path("@odata.nextLink").asText(null);
                link = next == null || next.isBlank() ? null : next;
                // As for delta: a run that takes in nothing gets no further next time, so
                // stopping here would leave what was removed unfound in every run.
                if (toRead >= config.maxFilesOrDefault() && (link != null || !queue.isEmpty())
                        && !context.readsPastUnstoredCursor()) {
                    return new DiscoveryResult(StopReason.PAGE_LIMIT, Coverage.PARTIAL,
                            "maxFiles (" + config.maxFilesOrDefault() + ") reached", null);
                }
            }
        }
        return new DiscoveryResult(StopReason.COMPLETED, incomplete == null ? Coverage.FULL_LISTING : Coverage.PARTIAL, incomplete,
                null, null, scope.signature());
    }

    private static StopReason stopReason(DiscoveryContext context) {
        if (context.isCancelled()) {
            return StopReason.CANCELLED;
        }
        return Instant.now().isAfter(context.deadline()) ? StopReason.TIME_LIMIT : null;
    }

    /**
     * One listed item.
     *
     * @param chain
     *            the ids of the folders above it, or null when the listing does not
     *            know them ({@code delta})
     * @return whether a document was handed over that has to be downloaded — new,
     *         or changed by its cTag
     */
    private boolean handle(DiscoveryContext context, JsonNode item, Microsoft365FilesSource config, String chain) {
        String id = item.path("id").asText(null);
        if (id == null || id.isBlank()) {
            return false;
        }
        if (item.has("deleted")) {
            // Only what the knowledge base holds: a delete of something never ingested
            // (a folder, a skipped file) is nothing to do.
            if (context.knownVersion(id).isPresent()) {
                context.accept(WorkItem.delete(id, context.partition()));
            }
            return false;
        }
        if (!item.has("file") || item.has("root") || item.has("remoteItem")) {
            // remoteItem: a shortcut to a file in somebody else's drive.
            return false;
        }
        String name = item.path("name").asText("");
        long size = item.path("size").asLong(0);
        boolean tooLarge = size > config.maxFileBytesOrDefault();
        if (!readable(name) || tooLarge) {
            if (tooLarge) {
                LOGGER.infof("File '%s' of source '%s' is skipped: %d bytes is over maxFileBytes (%d)",
                        LogSanitizer.sanitize(config.readsOwnDrive() ? id : name),
                        LogSanitizer.sanitize(context.source().source().getName()), size, config.maxFileBytesOrDefault());
            }
            // A file the knowledge base holds that is now renamed to a format nothing
            // reads, or has grown past the limit: its old text must not keep answering
            // until the next full resync.
            if (context.knownVersion(id).isPresent()) {
                context.accept(WorkItem.delete(id, context.partition()));
            }
            return false;
        }
        Map<String, String> hints = new LinkedHashMap<>();
        hints.put(HINT_NAME, name);
        putIfText(hints, HINT_MIME_TYPE, item.path("file").path("mimeType"));
        putIfText(hints, HINT_WEB_URL, item.path("webUrl"));
        putIfText(hints, HINT_MODIFIED_AT, item.path("lastModifiedDateTime"));
        putIfText(hints, HINT_AUTHOR, item.path("lastModifiedBy").path("user").path("displayName"));
        String parent = parentPath(item.path("parentReference").path("path").asText(null));
        hints.put(HINT_PATH, parent == null ? name : parent + "/" + name);
        if (chain != null) {
            hints.put(HINT_FOLDER_IDS, chain);
        }
        String version = versionOf(item);
        boolean unchanged = version != null && context.knownVersion(id).map(known -> version.equals(known.versionToken())).orElse(false);
        // With its citation: a renamed file keeps its quickXorHash and is not
        // downloaded,
        // and only the listing knows its new name and link.
        context.accept(WorkItem.upsert(id, version, context.partition(), hints, new WorkItem.Citation(name, hints.get(HINT_WEB_URL), chain)));
        return !unchanged;
    }

    /**
     * What decides whether a file changed, known before it is downloaded.
     *
     * <p>
     * Microsoft's pages disagree on whether {@code delta} returns {@code cTag} for
     * a SharePoint library: the delta reference says it is omitted on OneDrive for
     * Business, the scan guidance says to use it. Without a version every file of
     * every listing would be downloaded again. So the content hash comes first —
     * {@code quickXorHash}, the one hash Microsoft guarantees on business drives —
     * then {@code cTag}, which moves with the content only, then {@code eTag},
     * which also moves with a rename: a renamed file is downloaded once more, and
     * the hash of its text then finds nothing to re-embed. The prefixes keep the
     * three apart, so a file whose answer changes kind is read once, never mistaken
     * for unchanged.
     *
     * @return null when the item carries none of them
     */
    static String versionOf(JsonNode item) {
        String hash = item.path("file").path("hashes").path("quickXorHash").asText(null);
        if (hash != null && !hash.isBlank()) {
            return "qxh:" + hash;
        }
        String cTag = item.path("cTag").asText(null);
        if (cTag != null && !cTag.isBlank()) {
            return cTag;
        }
        String eTag = item.path("eTag").asText(null);
        return eTag == null || eTag.isBlank() ? null : "etag:" + eTag;
    }

    private static void putIfText(Map<String, String> hints, String key, JsonNode value) {
        if (value.isTextual() && !value.asText().isBlank()) {
            hints.put(key, value.asText());
        }
    }

    /**
     * The library-relative folder of a {@code parentReference.path} such as
     * {@code /drives/b!x/root:/Policies/HR}; null when Graph omits it, which delta
     * often does.
     */
    static String parentPath(String path) {
        if (path == null) {
            return null;
        }
        int root = path.indexOf("root:");
        if (root < 0) {
            return null;
        }
        String relative = path.substring(root + "root:".length());
        return relative.isEmpty() ? "" : relative;
    }

    private static boolean readable(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && DocumentExtractors.supportedExtensions().contains(name.substring(dot).toLowerCase(Locale.ROOT));
    }

    @Override
    public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
        Microsoft365FilesSource config = config(context);
        String driveId = item.partitionId();
        byte[] content;
        try {
            content = graph.downloadContent(call(context, driveId, "sharepoint.content"),
                    "/drives/" + id(driveId) + "/items/" + id(item.documentId()) + "/content",
                    config.maxFileBytesOrDefault());
        } catch (GraphException e) {
            throw new SourceException(classify(e, config.readsOwnDrive()), e);
        }
        String name = item.hints().getOrDefault(HINT_NAME, item.documentId());
        String mimeType;
        try {
            mimeType = extractors.resolveMimeType(name, content, ExtractionLimits.defaults(), context.timeLeft(), context.stillWanted());
        } catch (UnreadableDocumentException e) {
            throw new SourceException(new SourceError.Permanent(e.getMessage()), e);
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(SourceMetadataKeys.TITLE, name);
        metadata.put(SourceMetadataKeys.CITATION_URL, item.hints().get(HINT_WEB_URL));
        metadata.put(SourceMetadataKeys.PATH, item.hints().get(HINT_PATH));
        metadata.put(SourceMetadataKeys.MIME_TYPE, mimeType);
        metadata.put(SourceMetadataKeys.MODIFIED_AT, item.hints().get(HINT_MODIFIED_AT));
        metadata.put(SourceMetadataKeys.AUTHOR, item.hints().get(HINT_AUTHOR));
        if (item.hints().containsKey(HINT_FOLDER_IDS)) {
            metadata.put(SourceMetadataKeys.FOLDER_IDS, item.hints().get(HINT_FOLDER_IDS));
        }
        metadata.put(SourceMetadataKeys.PARTITION_ID, driveId);
        metadata.put(SourceMetadataKeys.PROVIDER, IngestionSource.TYPE_MICROSOFT_365_FILES);
        return new SourceDocument(item.documentId(), new Content.FileBytes(content, mimeType), item.versionToken(), null, false, metadata);
    }

    /**
     * A Graph id spliced into a path as it is — site ids carry commas, drive ids
     * {@code !}, and Graph's own examples send both unencoded — after checking that
     * it holds nothing that could change the path or the query.
     */
    static String id(String value) throws SourceException {
        if (value == null || !GRAPH_ID.matcher(value).matches()) {
            throw new SourceException(new SourceError.Rejected("Not a Graph id: " + LogSanitizer.sanitize(String.valueOf(value))));
        }
        return value;
    }

    /** Not dots alone: {@code ..} would be a path step, not an id. */
    private static final Pattern GRAPH_ID = Pattern.compile("^(?!\\.+$)[A-Za-z0-9!_.,-]{1,200}$");

    private static final int MAX_DRIVE_PAGES = 20;

    private static final String CHILD_FIELDS = "id,name,size,file,folder,package,remoteItem,webUrl,cTag,eTag,"
            + "lastModifiedDateTime,lastModifiedBy,parentReference";

    private JsonNode get(SourceContext context, String driveId, String operation, String pathOrLink) throws SourceException {
        try {
            JsonNode node = graph.getJson(call(context, driveId, operation), pathOrLink);
            if (node == null) {
                throw new SourceException(new SourceError.Transient("Graph answered " + operation + " with no body"));
            }
            return node;
        } catch (GraphException e) {
            throw new SourceException(classify(e, config(context).readsOwnDrive()), e);
        }
    }

    /** What a Graph failure means for ingestion. */
    static SourceError classify(GraphException e) {
        return classify(e, false);
    }

    private static SourceError classify(GraphException e, boolean ownDrive) {
        String reason = e.getMessage();
        return switch (e.kind()) {
            case CREDENTIAL, UNAUTHORIZED -> new SourceError.Auth(reason);
            case FORBIDDEN -> new SourceError.Auth(reason + " " + (ownDrive ? OWN_DRIVE_HINT : PERMISSION_HINT));
            case NOT_FOUND -> new SourceError.NotFound(reason);
            case CURSOR_INVALID -> new SourceError.CursorInvalid(reason);
            case THROTTLED -> new SourceError.Throttled(reason, e.retryAfter());
            case TOO_LARGE -> new SourceError.Permanent(reason);
            case POLICY, BAD_REQUEST -> new SourceError.Rejected(reason);
            case SERVER, TRANSPORT -> new SourceError.Transient(reason);
        };
    }

    private String cursorOf(String link) {
        ObjectNode cursor = objectMapper.createObjectNode();
        cursor.put("v", CURSOR_VERSION);
        cursor.put("link", link);
        return cursor.toString();
    }

    /**
     * The link a stored cursor resumes from.
     *
     * @throws IllegalStateException
     *             never; an unreadable cursor reads as none, so the library is
     *             listed again
     */
    private String linkOf(String cursor) {
        try {
            JsonNode node = objectMapper.readTree(cursor);
            if (node.path("v").asInt() == CURSOR_VERSION && node.path("link").isTextual()) {
                return node.path("link").asText();
            }
        } catch (IOException e) {
            // Falls through: listed again from the start.
        }
        LOGGER.warn("A stored SharePoint cursor could not be read; the library is listed in full");
        return null;
    }
}
