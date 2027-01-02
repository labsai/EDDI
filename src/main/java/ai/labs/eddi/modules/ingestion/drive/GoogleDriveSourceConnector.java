/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.modules.ingestion.ContentHashes;
import ai.labs.eddi.modules.ingestion.connector.ChangeFeed;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.KnownVersion;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.media.MediaTypes;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.ResponseValidators;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.connector.WorkItem.Citation;
import ai.labs.eddi.modules.ingestion.drive.DriveApi.DriveApiException;
import ai.labs.eddi.modules.ingestion.drive.DriveApi.DriveFile;
import ai.labs.eddi.modules.ingestion.drive.DriveApi.Page;
import ai.labs.eddi.modules.ingestion.drive.DriveTransport.DriveResponse;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The {@code googleDrive} source: a Google Shared Drive, or folders of one,
 * read with a {@code SERVICE}-bound connection (a service account).
 *
 * <h2>Discovery</h2>
 * <p>
 * Style A of {@link SourceConnector} — a listing plus the change feed. The
 * first run takes Drive's start page token ({@code changes.getStartPageToken})
 * <em>before</em> it lists the scope in full, breadth-first from the configured
 * folders (or the drive's root); later runs read {@code changes.list} from the
 * stored token and queue only what changed ({@link DriveChangeFeed}). A full
 * listing comes back when the token is refused, when the scope's signature
 * changed, when the last listing did not complete, when the feed reports
 * something only a listing settles, and every
 * {@code googleDrive.fullRelistEveryDays}. {@code googleDrive.changeFeed:
 * false} lists in full on every run, and the framework's version comparison
 * skips what has not changed — a run over an unchanged drive costs its listing
 * requests and nothing else.
 *
 * <p>
 * Every listing is scoped to the Shared Drive ({@code corpora=drive}), so a
 * shortcut to a folder elsewhere lists nothing and cannot widen the source.
 * Shortcuts to folders inside it are followed, with a cycle guard; shortcuts to
 * files are skipped, since the file they point at is either listed in its own
 * folder or outside the scope.
 *
 * <h2>When the drive looks empty</h2>
 * <p>
 * A service account removed from a Shared Drive, or a folder moved out of it,
 * can produce an empty listing rather than an error. Believed, a complete
 * listing that finds nothing deletes the whole knowledge base. So a folder
 * whose first page comes back empty has its access checked again: a root with
 * {@code drives.get} or {@code files.get}, failing the run if access is gone;
 * any other folder with {@code files.get}, making the run partial (it deletes
 * nothing) if the folder cannot be confirmed as listable and inside the drive.
 * A confirmed folder is listed again, and only that second listing counts: if
 * it finds files they are read, and if it is empty too, access is confirmed
 * once more. Access lost during each listing and back by each check is the one
 * case it cannot see.
 *
 * <h2>Change detection</h2>
 * <ul>
 * <li>A stored file's version is its {@code md5Checksum} (its
 * {@code headRevisionId} where Drive has no checksum), known from the listing,
 * tagged with the format it is listed as and the stored-file formats
 * {@code mimeTypes} lets in: an unchanged file of an unchanged type under an
 * unchanged filter is not downloaded. The type is part of it because it picks
 * the extractor: {@code prices.txt} renamed {@code prices.csv} keeps its bytes
 * and checksum but must be read as CSV.</li>
 * <li>A Google Doc, Sheet or Slides file has no checksum. Its {@code version}
 * is kept as the document's validator: an equal version is reported unchanged
 * without exporting. A different version is exported, and the hash of the
 * export decides whether to embed — {@code version} also moves on renames and
 * sharing changes, which must not re-embed a document.</li>
 * </ul>
 */
@ApplicationScoped
public class GoogleDriveSourceConnector implements SourceConnector {

    private static final Logger LOGGER = Logger.getLogger(GoogleDriveSourceConnector.class);

    static final String HINT_NAME = "name";
    static final String HINT_MIME = "mimeType";
    static final String HINT_PATH = "path";
    static final String HINT_LINK = "webViewLink";
    static final String HINT_MODIFIED = "modifiedTime";
    static final String HINT_AUTHOR = "author";
    public static final String HINT_VERSION = "version";
    static final String HINT_PARENT = "parentId";
    static final String HINT_FOLDERS = "folderIds";
    /** The size the listing gave for a stored file. */
    static final String HINT_SIZE = "size";

    /**
     * A folder chain longer than this is not recorded; retrieval keeps such a
     * chunk.
     */
    static final int MAX_CHAIN_LENGTH = 4096;

    /** Folders one picker page shows at most. */
    static final int PICKER_PAGE_SIZE = 200;

    /** How long one picker request may take, retries included. */
    private static final Duration PICKER_DEADLINE = Duration.ofSeconds(20);

    /** The longest page token the picker passes on to Drive. */
    static final int MAX_PAGE_TOKEN_LENGTH = 2048;

    /** What the picker accepts as Drive's opaque page token. */
    private static final Pattern PAGE_TOKEN = Pattern.compile("^[\\x21-\\x7E]{1," + MAX_PAGE_TOKEN_LENGTH + "}$");

    /** The picker's name for the drive's top level. */
    public static final String PICKER_ROOT = "root";

    /** A stored file's version token: Drive's MD5 of its bytes, in hex. */
    private static final String MD5_PREFIX = "md5:";

    /**
     * Separates a stored file's version from the format filter it was read under
     * ({@link #formatTag}).
     */
    private static final char FORMATS_SEPARATOR = '#';

    /**
     * Separates, after {@link #FORMATS_SEPARATOR}, the format a stored file was
     * listed as from the filter it was read under.
     */
    private static final char FORMAT_FILTER_SEPARATOR = ';';

    /** How long a fetch may spend waiting on Drive's rate limit. */
    private static final Duration FETCH_RETRY_WINDOW = Duration.ofMinutes(2);

    /** A Markdown image reference definition holding a data URI. */
    private static final Pattern DATA_URI_DEFINITION = Pattern.compile(
            "^\\s{0,3}\\[([^\\]\\n]{1,200})\\]:\\s{0,10}<?data:", Pattern.CASE_INSENSITIVE);

    /** An image that points at a reference ({@code ![][image1]}). */
    private static final Pattern REFERENCED_IMAGE = Pattern.compile("!\\[[^\\]\\n]{0,200}\\]\\[([^\\]\\n]{1,200})\\]");

    private final DriveTransport transport;
    private final DocumentExtractors extractors;

    /** Replaced in tests, so a retry does not really wait. */
    DriveApi.Sleeper sleeper = DriveApi.THREAD_SLEEPER;

    /** Replaced in tests. */
    Supplier<Instant> clock = Instant::now;

    /**
     * The cooldown Drive gave each running run, keyed by source and run: every
     * request of a run waits it out or is not sent ({@link DriveApi.Cooldown}). An
     * entry outlives its run only until it expires, and expired entries are dropped
     * whenever one is written, so the map holds at most the runs Drive is
     * throttling right now.
     */
    private final Map<String, Instant> cooldowns = new ConcurrentHashMap<>();

    /**
     * Drive's quota in units, and the cooldown shared across the cluster.
     * Field-injected; a connector assembled by hand gets no limit and shares
     * nothing, as before.
     */
    @Inject
    DriveQuota quota = DriveQuota.unlimited();

    @Inject
    public GoogleDriveSourceConnector(DriveTransport transport, DocumentExtractors extractors) {
        this.transport = transport;
        this.extractors = extractors;
    }

    @Override
    public String type() {
        return IngestionSource.TYPE_GOOGLE_DRIVE;
    }

    /** A file's name and link come from the listing. */
    @Override
    public boolean reportsCitationAtDiscovery() {
        return true;
    }

    @Override
    public List<Partition> listPartitions(SourceContext context) {
        return List.of(new Partition(drive(context).getSharedDriveId(), null));
    }

    @Override
    public void verifyAccess(SourceContext context, Partition partition) throws SourceException {
        GoogleDriveSource drive = drive(context);
        DriveApi api = api(context, requestDeadline(context));
        requireDrive(api, drive);
        Set<String> checked = new HashSet<>();
        // Folders named by path are resolved, and every configured folder checked,
        // by discovery, which has the recorded ids to resolve them with.
        for (String folderId : drive.rootFolderIds()) {
            if (!folderId.equals(drive.getSharedDriveId()) && checked.add(folderId)) {
                requireFolder(api, drive, folderId);
            }
        }
    }

    @Override
    public DiscoveryResult discover(DiscoveryContext context) throws SourceException {
        SourceContext source = context.source();
        GoogleDriveSource drive = drive(source);
        DriveApi api = api(source, context.deadline());
        DriveScope scope = DriveScope.resolve(api, drive, context.resolvedScope());
        String resolvedState = scope.recordedState();
        if (resolvedState != null) {
            context.recordResolvedScope(resolvedState);
        }
        for (String warning : scope.warnings()) {
            LOGGER.warnf("Source '%s': %s", LogSanitizer.sanitize(source.source().getName()),
                    LogSanitizer.sanitize(warning));
        }
        String signature = scope.signature();
        String filters = filterSignature(drive, source.mediaModalities(), source.mediaSignature(),
                source.source().settings().mediaOrDefault().maxMediaBytesOrDefault());

        // The change feed: only for a run whose discovered documents are queued
        // durably, never for a preview, and not when the operator turned it off.
        boolean feed = drive.changeFeedOrDefault() && context.keepsCursor() && !source.preview();
        FeedCursor cursor = feed ? FeedCursor.parse(context.cursor().orElse(null)) : null;
        ChangeFeed.Status feedStatus = null;
        int changes = 0;
        String baseline = null;
        if (feed) {
            if (cursor != null && cursor.driveId().equals(drive.getSharedDriveId())) {
                boolean scopeChanged = !signature.equals(cursor.scopeSignature());
                boolean filtersChanged = !filters.equals(cursor.filterSignature());
                DriveChangeFeed reader = new DriveChangeFeed(this, context, drive, scope, api,
                        cursor.shortcutTargets(), cursor.shortcutsOverflow());
                if (scopeChanged) {
                    // The old token is still good: it is read on under the new scope, after
                    // the deletions the change itself makes, and then the new scope is listed.
                    reader.scopeChanged(cursor.roots(), cursor.excluded());
                }
                DriveChangeFeed.Outcome outcome = reader.drain(cursor, filtersChanged);
                // With the targets the reader's own subtree listings found.
                cursor = cursor.knowing(reader.shortcutTargets());
                changes = outcome.changes();
                switch (outcome.kind()) {
                    case STOPPED -> {
                        FeedCursor reached = cursor.at(outcome.newStartToken(), outcome.relistOwed() || scopeChanged
                                || filtersChanged);
                        if (outcome.passing()
                                || !reached.listingDue(clock.get(), drive.fullRelistEveryDaysOrDefault())) {
                            // What was read is queued and its cursor committed page by page; the
                            // rest waits for the next run. A feed proves nothing about absence.
                            LOGGER.infof("Source '%s': the change feed stopped after %d change(s): %s",
                                    LogSanitizer.sanitize(source.source().getName()), changes,
                                    LogSanitizer.sanitize(outcome.reason()));
                            return new DiscoveryResult(outcome.stopReason(), Coverage.INCREMENTAL, outcome.reason(),
                                    reached.serialize(), feedSummary(changes, api.requests(), scope.warnings()),
                                    signature, new ChangeFeed(ChangeFeed.Status.STOPPED, changes));
                        }
                        // The feed cannot be read on for now, yet a listing is due: list,
                        // and keep the token the feed reached for the next run.
                        feedStatus = ChangeFeed.Status.STOPPED;
                        cursor = reached;
                        baseline = outcome.newStartToken();
                    }
                    case INVALID -> {
                        LOGGER.infof("Source '%s': Google Drive no longer accepts the change feed's token (%s); "
                                + "the source is listed in full", LogSanitizer.sanitize(source.source().getName()),
                                LogSanitizer.sanitize(outcome.reason()));
                        feedStatus = ChangeFeed.Status.RESET;
                        cursor = cursor.at(cursor.token(), true);
                        // Before the listing: whatever changes while it runs is in the feed.
                        baseline = takeBaseline(api, drive);
                    }
                    case DRAINED -> {
                        FeedCursor drained = cursor.at(outcome.newStartToken(), outcome.relistOwed());
                        if (!scopeChanged && !filtersChanged
                                && !drained.listingDue(clock.get(), drive.fullRelistEveryDaysOrDefault())) {
                            return new DiscoveryResult(StopReason.COMPLETED, Coverage.INCREMENTAL, null,
                                    drained.serialize(), feedSummary(changes, api.requests(), scope.warnings()),
                                    signature, new ChangeFeed(ChangeFeed.Status.APPLIED, changes));
                        }
                        feedStatus = ChangeFeed.Status.APPLIED_THEN_LISTED;
                        cursor = drained;
                        // Just read to its end: a starting point taken before the listing.
                        baseline = outcome.newStartToken();
                    }
                }
            } else {
                feedStatus = cursor == null && !context.cursorWithheld()
                        ? ChangeFeed.Status.STARTED
                        : ChangeFeed.Status.RESET;
                cursor = null;
                baseline = takeBaseline(api, drive);
            }
        }
        Instant listingStarted = clock.get();

        Listing listing = new Listing(context, drive, scope);

        Deque<Folder> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        // Shortcut targets whose empty listing was dismissed as out of the drive.
        Set<String> outOfScope = new HashSet<>();
        // Folders an empty-listing confirmation read as present during this run.
        Set<String> confirmedPresent = new HashSet<>();
        for (DriveScope.Root root : scope.roots()) {
            if (visited.add(root.id())) {
                queue.add(new Folder(root.id(), "", true, true, false, realChain(scope, root.id())));
            }
        }

        Walk walk = walk(context, drive, api, listing, queue, visited, outOfScope, confirmedPresent, scope);
        StopReason stopReason = walk.stopReason();
        boolean complete = walk.complete();
        String incompleteReason = walk.incompleteReason();

        if (stopReason == StopReason.COMPLETED && context.isCancelled()) {
            stopReason = StopReason.CANCELLED;
        } else if (stopReason == StopReason.COMPLETED && clock.get().isAfter(context.deadline())) {
            stopReason = StopReason.TIME_LIMIT;
        }
        if (listing.incompleteReason != null) {
            complete = false;
            incompleteReason = listing.incompleteReason;
        }

        Coverage coverage = stopReason == StopReason.COMPLETED && complete ? Coverage.FULL_LISTING : Coverage.PARTIAL;
        String nextCursor = null;
        String settledCursor = null;
        if (feed && baseline != null) {
            // A complete listing settles what is owed and restarts the clock of the
            // periodic one; an incomplete one leaves it owed, and the next run reads the
            // feed from the baseline and lists again.
            boolean listed = coverage == Coverage.FULL_LISTING;
            // The shortcut targets this listing followed; an incomplete one keeps those
            // the last one knew too, since it may not have reached them.
            Set<String> targets = new LinkedHashSet<>(listing.shortcutTargets);
            if (!listed && cursor != null) {
                targets.addAll(cursor.shortcutTargets());
            }
            FeedCursor reached = new FeedCursor(baseline, drive.getSharedDriveId(), signature,
                    listed ? listingStarted : cursor == null ? null : cursor.listedAt(), !listed, filters,
                    scope.roots().stream().map(DriveScope.Root::id).toList(), List.copyOf(scope.excluded()),
                    List.copyOf(targets), !listed && cursor != null && cursor.shortcutsOverflow());
            // A listing is only done once what it did not find has been dealt with: it is
            // stored as still owed, and as complete after the reconciliation.
            nextCursor = reached.at(baseline, true).serialize();
            settledCursor = listed ? reached.serialize() : null;
        }
        return new DiscoveryResult(stopReason, coverage, coverage == Coverage.PARTIAL ? incompleteReason : null,
                nextCursor, listing.summary(visited.size(), api.requests(), outOfScope.size(), scope.warnings()), signature,
                // Without a token nothing was started or reset. Still a status, never
                // null: the pipeline reads "a cursor served and no status" as a run that
                // saw only what came after the cursor.
                feed ? new ChangeFeed(baseline != null ? feedStatus : ChangeFeed.Status.NOT_STARTED, changes) : null,
                settledCursor);
    }

    /**
     * Drive's start page token for the feed, taken before a listing. A failure to
     * read it that does not stop listing (a server error, a throttle) costs only
     * the cursor: the source is listed in full without publishing one, and the next
     * run takes a baseline again. Anything else (access, a rejected request) still
     * fails.
     */
    private static String takeBaseline(DriveApi api, GoogleDriveSource drive) throws SourceException {
        try {
            return api.getStartPageToken(drive.getSharedDriveId());
        } catch (SourceException e) {
            SourceError.Kind kind = e.error().kind();
            if (kind == SourceError.Kind.TRANSIENT || kind == SourceError.Kind.THROTTLED) {
                LOGGER.warnf("Google Drive did not give a start page token (%s); the source is listed without a change cursor",
                        LogSanitizer.sanitize(e.error().reason()));
                return null;
            }
            throw e;
        }
    }

    /**
     * The file filters a cursor was read under: the formats, the excluded name
     * patterns and the size limit. When they change, the feed reports nothing for a
     * file they now refuse or admit, so the source is listed in full.
     */
    static String filterSignature(GoogleDriveSource drive) {
        return filterSignature(drive, Set.of());
    }

    /**
     * As above, with the media the source reads: switching images on or off admits
     * or refuses files the feed would report nothing for. Left out while media is
     * off, so a cursor written before media existed stays valid.
     */
    static String filterSignature(GoogleDriveSource drive, Set<MediaModality> media) {
        return filterSignature(drive, media, null);
    }

    /**
     * As above, with the fingerprint of the media settings that shape an image's
     * entries (vector mode, companion model): changing them re-embeds the images
     * already stored, which a feed that reports nothing would never do.
     */
    static String filterSignature(GoogleDriveSource drive, Set<MediaModality> media, String mediaSignature) {
        return filterSignature(drive, media, mediaSignature, 0);
    }

    /**
     * As above, with {@code settings.media.maxMediaBytes}: an image the old limit
     * skipped did not change, so the feed would never report it.
     */
    static String filterSignature(GoogleDriveSource drive, Set<MediaModality> media, String mediaSignature,
                                  long maxMediaBytes) {
        StringBuilder text = new StringBuilder("formats=")
                .append(String.join(",", new TreeSet<>(drive.formatsOrDefault())))
                .append("\nexclude=");
        TreeSet<String> patterns = new TreeSet<>();
        for (String pattern : drive.getExcludeNamePatterns()) {
            patterns.add(pattern.toLowerCase(Locale.ROOT));
        }
        text.append(String.join("\n", patterns)).append("\nmaxFileBytes=").append(drive.maxFileBytesOrDefault());
        if (media != null && !media.isEmpty()) {
            text.append("\nmedia=").append(String.join(",",
                    new TreeSet<>(media.stream().map(MediaModality::id).toList())));
            if (mediaSignature != null) {
                text.append("\nmediaSettings=").append(mediaSignature);
            }
            if (maxMediaBytes > 0) {
                text.append("\nmaxMediaBytes=").append(maxMediaBytes);
            }
        }
        return "drive-filters:" + ContentHashes.sha256(text.toString()).substring(0, 32);
    }

    /** One line for a run that read the change feed and listed nothing. */
    private static String feedSummary(int changes, int requests, List<String> warnings) {
        StringBuilder text = new StringBuilder("Google Drive change feed: ").append(changes)
                .append(" change(s) read; ").append(requests).append(" API request(s)");
        for (String warning : warnings) {
            text.append(". Warning: ").append(warning);
        }
        return text.toString();
    }

    /** How one walk of folders ended. */
    record Walk(StopReason stopReason, boolean complete, String incompleteReason) {
    }

    /**
     * Lists the folders in {@code queue} and, when subfolders are read, everything
     * below them, breadth-first, handing every file to {@code listing}. The full
     * listing walks from the scope's roots; the change feed walks a folder that
     * entered the scope.
     */
    Walk walk(DiscoveryContext context, GoogleDriveSource drive, DriveApi api, Listing listing, Deque<Folder> queue,
              Set<String> visited, Set<String> outOfScope, Set<String> confirmedPresent, DriveScope scope)
            throws SourceException {
        StopReason stopReason = StopReason.COMPLETED;
        boolean complete = true;
        String incompleteReason = null;

        outer : while (!queue.isEmpty()) {
            Folder folder = queue.poll();
            String pageToken = null;
            // Files this folder has listed so far, and the empty-listing confirmations it
            // has had: an empty answer is judged once the listing ends, not on its first
            // page, because an empty page may carry a token to pages that are not.
            int filesSeen = 0;
            boolean replacementListing = false;
            Set<String> tokensSeen = new HashSet<>();
            do {
                if (context.isCancelled()) {
                    stopReason = StopReason.CANCELLED;
                    break outer;
                }
                if (clock.get().isAfter(context.deadline())) {
                    stopReason = StopReason.TIME_LIMIT;
                    break outer;
                }
                Page page;
                try {
                    page = api.listChildren(drive.getSharedDriveId(), folder.id(), pageToken);
                } catch (SourceException e) {
                    SourceError error = e.error();
                    if (error.kind() == SourceError.Kind.AUTH) {
                        // The credential cannot look at all: fail the run so the operator
                        // sees it, rather than report a partial listing every night.
                        throw e;
                    }
                    context.reportFailure(null, folder.label(), error);
                    complete = false;
                    incompleteReason = "a folder of the drive could not be listed: " + error.reason();
                    if (error.kind() == SourceError.Kind.THROTTLED) {
                        // Drive is still saying "wait" after the retries; every further
                        // request would hear the same.
                        stopReason = StopReason.CANCELLED;
                        break outer;
                    }
                    break;
                }
                if (page.incompleteSearch()) {
                    complete = false;
                    incompleteReason = "Google Drive reported an incomplete listing";
                }
                boolean emptyListing = page.nextPageToken() == null && filesSeen == 0 && page.files().isEmpty();
                if (folder.listable() && emptyListing && replacementListing) {
                    // The listing made after the confirmation ended empty too, on a later
                    // page: access is checked once more rather than the listing restarted
                    // again, which a Drive that keeps answering this shape never ends.
                    String unconfirmed = confirmEmpty(api, drive, folder, outOfScope, scope, confirmedPresent);
                    if (unconfirmed != null) {
                        complete = false;
                        incompleteReason = unconfirmed;
                    }
                } else if (folder.listable() && emptyListing) {
                    // A removed member, a moved folder or a revoked share lists nothing
                    // rather than failing, and an empty listing believed deletes what was
                    // indexed from the folder. So access is confirmed, the folder listed
                    // again, and a second empty answer confirmed once more: only an
                    // empty listing made between two confirmations counts.
                    String unconfirmed = confirmEmpty(api, drive, folder, outOfScope, scope, confirmedPresent);
                    if (unconfirmed == null) {
                        if (context.isCancelled()) {
                            stopReason = StopReason.CANCELLED;
                            break outer;
                        }
                        if (clock.get().isAfter(context.deadline())) {
                            stopReason = StopReason.TIME_LIMIT;
                            break outer;
                        }
                        // The empty answer came before the check: access lost during the
                        // listing and back by the check would pass. Only a listing made
                        // after the confirmation counts, and one that finds files is read
                        // like any other.
                        try {
                            page = api.listChildren(drive.getSharedDriveId(), folder.id(), null);
                        } catch (SourceException e) {
                            if (e.error().kind() == SourceError.Kind.AUTH) {
                                throw e;
                            }
                            context.reportFailure(null, folder.label(), e.error());
                            unconfirmed = "a folder of the drive could not be listed: " + e.error().reason();
                            page = new Page(List.of(), null, false);
                        }
                        replacementListing = true;
                        tokensSeen.clear();
                        if (page.incompleteSearch()) {
                            complete = false;
                            incompleteReason = "Google Drive reported an incomplete listing";
                        }
                        if (unconfirmed == null && page.files().isEmpty() && page.nextPageToken() == null) {
                            // Empty again: access lost after the confirmation would list
                            // this way too, and is still lost now if so.
                            unconfirmed = confirmEmpty(api, drive, folder, outOfScope, scope, confirmedPresent);
                        }
                    }
                    if (unconfirmed != null) {
                        complete = false;
                        incompleteReason = unconfirmed;
                    }
                }
                if (folder.listable() && filesSeen > 0 && page.nextPageToken() == null && page.files().isEmpty()) {
                    // An empty last page after listed files: access lost mid-listing answers
                    // this way, and the unread pages would count as absent. Access is
                    // confirmed before the listing may stand as full.
                    String unconfirmed = unconfirmedEmpty(api, drive, folder, outOfScope, false);
                    if (unconfirmed != null) {
                        complete = false;
                        incompleteReason = unconfirmed;
                    }
                }
                filesSeen += page.files().size();
                if (!folder.listable() && emptyListing) {
                    // Shown to the account but not listable by it: empty here is a
                    // lack of access, not a lack of files.
                    complete = false;
                    incompleteReason = "the service account cannot list " + folder.label();
                }
                for (DriveFile file : page.files()) {
                    if (context.isCancelled()) {
                        stopReason = StopReason.CANCELLED;
                        break outer;
                    }
                    if (clock.get().isAfter(context.deadline())) {
                        stopReason = StopReason.TIME_LIMIT;
                        break outer;
                    }
                    if (!listing.add(file, folder, queue, visited)) {
                        stopReason = StopReason.PAGE_LIMIT;
                        break outer;
                    }
                }
                pageToken = page.nextPageToken();
                if (pageToken != null && !tokensSeen.add(pageToken)) {
                    // Drive answered with a continuation token this listing already
                    // followed: asking again hears the same, until the budget is gone.
                    complete = false;
                    incompleteReason = "Google Drive repeated a page token while listing " + folder.label();
                    break;
                }
            } while (pageToken != null);
        }

        if (outOfScope.stream().anyMatch(listing.directFolders::contains)) {
            // A folder reached first through a shortcut, then listed in the drive itself
            // — on the same page or a later one. Its emptiness was dismissed as a
            // target elsewhere, but a folder of this drive that answers from another
            // one was moved out during the run, and what it held is not known to be gone.
            complete = false;
            incompleteReason = "a folder of the drive moved to another drive during the listing";
        }
        return new Walk(stopReason, complete, incompleteReason);
    }

    /**
     * One level of the source's Shared Drive, folders only — what the Manager's
     * folder picker shows. Never a file, and nothing about any file's content.
     *
     * <p>
     * It reads with the source's own connection, so the connection's binding and
     * base-URL allowlist apply to it exactly as to a run.
     *
     * @param parentId
     *            {@value #PICKER_ROOT} (or null) for the drive's top level, or the
     *            id of a folder of the source's Shared Drive
     * @param pageToken
     *            from the previous page's {@code nextPageToken}, or null
     * @throws SourceException
     *             {@link SourceError.Rejected} for a malformed id or token, or a
     *             folder of another drive; {@link SourceError.NotFound} for a
     *             folder that does not exist; otherwise as Drive answered
     */
    public FolderPage listFolders(SourceContext context, String parentId, String pageToken) throws SourceException {
        GoogleDriveSource drive = drive(context);
        String parent = parentId == null || parentId.isBlank() || PICKER_ROOT.equals(parentId)
                ? drive.getSharedDriveId()
                : parentId;
        if (!GoogleDriveSource.DRIVE_ID.matcher(parent).matches()) {
            throw new SourceException(new SourceError.Rejected("parentId is not a Drive id (letters, digits, '-' "
                    + "and '_') or '" + PICKER_ROOT + "'"));
        }
        if (pageToken != null && !PAGE_TOKEN.matcher(pageToken).matches()) {
            throw new SourceException(new SourceError.Rejected("pageToken is not a page token this endpoint returned"));
        }
        DriveApi api = api(context, clock.get().plus(PICKER_DEADLINE));
        if (parent.equals(drive.getSharedDriveId())) {
            requireDrive(api, drive);
        } else {
            JsonNode folder;
            try {
                folder = api.getFile(parent);
            } catch (DriveApiException e) {
                if (e.error().kind() == SourceError.Kind.NOT_FOUND) {
                    throw new SourceException(new SourceError.NotFound("Folder " + parent + " does not exist or is "
                            + "not visible to connection '" + drive.getConnection() + "'"), e);
                }
                throw e;
            }
            if (!drive.getSharedDriveId().equals(folder.path("driveId").asText())) {
                throw new SourceException(new SourceError.Rejected("Folder " + parent + " is not in Shared Drive "
                        + drive.getSharedDriveId()));
            }
            if (!DriveFormat.FOLDER_MIME.equals(folder.path("mimeType").asText())
                    || folder.path("trashed").asBoolean(false)) {
                throw new SourceException(new SourceError.NotFound(parent + " is not a folder of the drive, or it is "
                        + "in the trash"));
            }
            if (!folder.path("capabilities").path("canListChildren").asBoolean(true)) {
                // Drive lists such a folder as empty, which the picker would show as
                // an empty folder rather than one the account cannot open.
                throw new SourceException(new SourceError.Auth("The service account cannot list the children of "
                        + "folder " + parent + ". Share the folder with the account."));
            }
        }
        DriveApi.FolderPage page = api.listFolders(drive.getSharedDriveId(), parent, pageToken, PICKER_PAGE_SIZE);
        if (page.incompleteSearch()) {
            throw new SourceException(new SourceError.Transient("Google Drive returned an incomplete list of the "
                    + "folders in " + parent + "; try again"));
        }
        List<PickerFolder> folders = page.folders().stream().map(f -> new PickerFolder(f.id(), f.name())).toList();
        return new FolderPage(folders, page.nextPageToken());
    }

    /** A folder as the picker shows it. */
    public record PickerFolder(String id, String name) {
    }

    /**
     * One page of the picker, and the token for the next one (null on the last).
     */
    public record FolderPage(List<PickerFolder> folders, String nextPageToken) {
    }

    @Override
    public SourceDocument fetch(WorkItem item, SourceContext context) throws SourceException {
        GoogleDriveSource drive = drive(context);
        Map<String, String> hints = item.hints();
        String name = hints.getOrDefault(HINT_NAME, item.documentId());
        String driveMime = hints.get(HINT_MIME);
        DriveFormat format = DriveFormat.of(driveMime);
        if (format == null) {
            throw new SourceException(new SourceError.Permanent("Files of type " + driveMime + " are not read"));
        }
        Map<String, Object> metadata = metadata(item, drive, format, name, driveMime);
        String version = hints.get(HINT_VERSION);
        ResponseValidators validators = format.isNative() && version != null
                ? new ResponseValidators(version, null)
                : null;
        String versionToken = format.isNative() ? null : item.versionToken();

        if (context.preview()) {
            // A preview reports what a run would do from the listing alone. Exporting
            // and downloading every new file to show a count would make the dry run
            // cost what the real one does.
            return new SourceDocument(item.documentId(), new Content.Text("Preview of " + name), versionToken,
                    validators, false, metadata);
        }

        DriveApi api = api(context, requestDeadline(context));
        // A media file is read into memory: its own limit caps the download too, so a
        // file that grew after it was listed is not buffered up to a larger general
        // one.
        long maxMediaBytes = context.source().settings().mediaOrDefault().maxMediaBytesOrDefault();
        boolean mediaLimitApplies = format.isMedia() && maxMediaBytes < drive.maxFileBytesOrDefault();
        long maxBytes = mediaLimitApplies ? maxMediaBytes : drive.maxFileBytesOrDefault();
        DriveResponse response;
        try {
            response = format.isNative()
                    ? export(api, item.documentId(), format, maxBytes)
                    : api.download(item.documentId(), maxBytes);
        } catch (DriveApiException e) {
            if (e.hasReason(DriveApi.EXPORT_TOO_LARGE)) {
                return skipped(item, context, name, "it is larger than Google's export limit", metadata);
            }
            if (e.error().kind() == SourceError.Kind.NOT_FOUND) {
                // The listing just returned this file, and Drive answers 404 both for a
                // file deleted since and for one the service account can no longer
                // read. Read as "gone", the second would lose its chunks this run; as a
                // failure to look, the file is kept, and a deleted one is reconciled once
                // a complete listing no longer returns it.
                throw new SourceException(new SourceError.Auth("Google Drive no longer serves " + name
                        + " (404): deleted since it was listed, or not readable by the service account"), e);
            }
            throw e;
        }
        if (response.tooLarge()) {
            if (item.hints().containsKey(HINT_SIZE)) {
                // The listing let it through by its size, so the limit was lowered, or the file
                // grew, since. Without a listed size every listing would queue it again.
                metadata = new LinkedHashMap<>(metadata);
                metadata.put(SourceDocument.OVER_LIMIT, true);
            }
            return skipped(item, context, name, "it is larger than "
                    + (mediaLimitApplies ? "settings.media.maxMediaBytes" : "googleDrive.maxFileBytes")
                    + " (" + maxBytes + " bytes)", metadata);
        }

        Content content;
        if (format.isNative()) {
            content = switch (format) {
                case GOOGLE_DOCS -> googleDoc(response);
                case GOOGLE_SHEETS -> new Content.FileBytes(response.body(), DriveFormat.XLSX_MIME);
                default -> new Content.FileBytes(response.body(), "text/plain");
            };
        } else if (format.isMedia()) {
            content = mediaFile(response.body(), driveMime);
        } else {
            String detectedMime = storedFileMime(response.body(), name, format, context);
            DriveFormat detected = DriveFormat.of(baseMime(detectedMime));
            if (detected != null && !drive.formatsOrDefault().contains(detected.key())) {
                // googleDrive.mimeTypes chose formats, and the listing's type is only what
                // the uploader's browser claimed: a PDF listed as text/plain would
                // otherwise be indexed by a source told to read text only.
                return skipped(item, context, name, "its content is " + detected.key()
                        + ", which is not in googleDrive.mimeTypes", metadata);
            }
            content = new Content.FileBytes(response.body(), detectedMime);
        }
        return new SourceDocument(item.documentId(), content, downloadedVersion(versionToken, response.body()),
                validators, false, metadata);
    }

    /**
     * The version token to record with what was downloaded. The listing's token
     * names the bytes Drive listed, and the download is a separate request: a file
     * edited in between is downloaded new and would be recorded under the old
     * checksum — and if it were then edited back, the next listing would match that
     * checksum and never fetch it again, leaving the newer bytes indexed. So a
     * checksum token is computed from the bytes actually downloaded, the same MD5
     * Drive reports: equal to the listing's when nothing changed, and otherwise one
     * the next listing will not match.
     *
     * <p>
     * A {@code rev:} token (a file Drive keeps no checksum for) cannot be derived
     * from bytes and is kept as listed: the window it leaves needs an edit between
     * listing and download, then a revert before the next run.
     *
     * <p>
     * The format filter the listing tagged the token with ({@link #formatTag}) is
     * carried over unchanged: it describes the source, not the bytes.
     */
    static String downloadedVersion(String listedToken, byte[] downloaded) {
        if (listedToken == null || !listedToken.startsWith(MD5_PREFIX)) {
            return listedToken;
        }
        int tag = listedToken.indexOf(FORMATS_SEPARATOR);
        return MD5_PREFIX + md5Hex(downloaded) + (tag < 0 ? "" : listedToken.substring(tag));
    }

    /**
     * The stored-file formats {@code googleDrive.mimeTypes} lets in, as a tag for a
     * stored file's version token. Which formats are read decides what a download
     * is allowed to turn out to be: a file listed as {@code text/plain} whose bytes
     * are a PDF is indexed while {@code pdf} is enabled and skipped once it is not
     * ({@link #fetch}). That check runs only on a download, and an unchanged
     * checksum skips the download — so without the filter in the token, removing
     * {@code pdf} would leave that file indexed until its bytes changed. With it, a
     * changed filter reads every stored file once more and then rests again.
     */
    static String formatTag(Set<String> formats) {
        return Arrays.stream(DriveFormat.values()).filter(format -> !format.isNative())
                .map(DriveFormat::key).filter(formats::contains).sorted().collect(Collectors.joining(","));
    }

    static String md5Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform must provide MD5.
            throw new IllegalStateException(e);
        }
    }

    /**
     * A Google Doc as Markdown, or as HTML from a Drive that does not offer the
     * Markdown export.
     */
    private static DriveResponse export(DriveApi api, String fileId, DriveFormat format, long maxBytes)
            throws SourceException {
        if (format != DriveFormat.GOOGLE_DOCS) {
            return api.export(fileId, format.exportMime(), maxBytes);
        }
        try {
            DriveResponse markdown = api.export(fileId, "text/markdown", maxBytes);
            return markdown.tooLarge() ? markdown : withMime(markdown, "text/markdown");
        } catch (DriveApiException e) {
            if (e.error().kind() != SourceError.Kind.REJECTED) {
                throw e;
            }
            return withMime(api.export(fileId, "text/html", maxBytes), "text/html");
        }
    }

    private static DriveResponse withMime(DriveResponse response, String mime) {
        Map<String, List<String>> headers = new HashMap<>(response.headers());
        headers.put("X-Eddi-Export", List.of(mime));
        return new DriveResponse(response.status(), headers, response.body(), response.tooLarge());
    }

    private static Content googleDoc(DriveResponse response) {
        String mime = response.header("X-Eddi-Export").orElse("text/markdown");
        if ("text/html".equals(mime)) {
            return new Content.FileBytes(response.body(), "text/html");
        }
        String markdown = withoutEmbeddedImages(new String(response.body(), StandardCharsets.UTF_8));
        return new Content.FileBytes(markdown.getBytes(StandardCharsets.UTF_8), "text/markdown");
    }

    /**
     * Drops the images Google's Markdown export inlines as base64 data URIs. They
     * are most of a document's bytes, and embedded as text they are noise that
     * crowds the real content out of every chunk they touch.
     */
    static String withoutEmbeddedImages(String markdown) {
        StringBuilder kept = new StringBuilder(markdown.length());
        Set<String> dropped = new HashSet<>();
        // The fence that is open, if any: its lines are code and kept as written.
        String openFence = null;
        for (String line : markdown.split("\n", -1)) {
            String fence = fenceOf(line);
            if (openFence != null) {
                if (fence != null && fence.charAt(0) == openFence.charAt(0) && fence.length() >= openFence.length()
                        && line.strip().length() == fence.length()) {
                    openFence = null;
                }
                kept.append(line).append('\n');
                continue;
            }
            if (fence != null) {
                openFence = fence;
                kept.append(line).append('\n');
                continue;
            }
            Matcher definition = DATA_URI_DEFINITION.matcher(line);
            if (definition.find()) {
                dropped.add(definition.group(1).trim().toLowerCase(Locale.ROOT));
                continue;
            }
            kept.append(removeInlineDataImages(line)).append('\n');
        }
        if (!kept.isEmpty()) {
            kept.setLength(kept.length() - 1);
        }
        Matcher referenced = REFERENCED_IMAGE.matcher(kept);
        // Only a reference image whose definition was dropped goes with it; one that
        // points at a real URL is content.
        return referenced.replaceAll(
                match -> dropped.contains(match.group(1).trim().toLowerCase(Locale.ROOT)) ? "" : Matcher.quoteReplacement(match.group()));
    }

    /**
     * Removes {@code ![alt](data:…)} from one line, without a regex over the
     * payload.
     */
    private static String removeInlineDataImages(String line) {
        // One forward pass over the original line: no per-iteration copy or
        // lower-casing.
        StringBuilder out = null;
        int copied = 0;
        int from = 0;
        int marker;
        // The latest image opener before the marker, kept by one forward scan: a
        // backwards search from every marker would rescan a long line of links.
        int start = -1;
        // The end of the alt text of the opener at altFor, found when a marker needs it
        // and once per opener, so a run of openers is not rescanned.
        int altEnd = -1;
        int altFor = -1;
        int scanned = 0;
        int depth = 0;
        int nextOpener = line.indexOf("![");
        int[] codeSpans = null;
        while ((marker = indexOfDataDestination(line, from)) >= 0) {
            while (nextOpener >= 0 && nextOpener < marker) {
                start = nextOpener;
                nextOpener = line.indexOf("![", nextOpener + 1);
            }
            // The opener must own this destination: a "](" between it and the marker
            // closes an earlier construct, and the prose after that is not ours to cut.
            if (start >= 0 && altFor != start) {
                altFor = start;
                scanned = start + 2;
                depth = 1;
                altEnd = -1;
            }
            // Brackets are counted once, resuming where the last marker's check ended,
            // so the line is scanned a single time however many markers it holds.
            while (start >= 0 && altEnd < 0 && scanned <= marker) {
                char c = line.charAt(scanned);
                if (c == '\\') {
                    scanned++;
                } else if (c == '[') {
                    depth++;
                } else if (c == ']' && --depth == 0) {
                    altEnd = scanned;
                }
                scanned++;
            }
            if (start < copied || altEnd != marker) {
                // A data link that is not an image: leave it, and look further on.
                from = marker + 1;
                continue;
            }
            if (codeSpans == null) {
                codeSpans = codeSpans(line);
            }
            if (inCodeSpan(codeSpans, start) || inCodeSpan(codeSpans, marker)) {
                // An example of the markup, shown as code: literal text, not an image.
                from = marker + 1;
                continue;
            }
            // The image owns this marker; only now is its closing parenthesis looked for.
            int end = line.indexOf(')', marker);
            if (end < 0) {
                break;
            }
            if (out == null) {
                out = new StringBuilder(line.length());
            }
            out.append(line, copied, start);
            copied = end + 1;
            from = copied;
        }
        if (out == null) {
            return line;
        }
        return out.append(line, copied, line.length()).toString();
    }

    /**
     * The inline code spans of a line as [start, end) pairs: a backtick run opens a
     * span that the next run of the same length closes; a run with no partner is
     * literal.
     */
    private static int[] codeSpans(String line) {
        List<int[]> runs = new ArrayList<>();
        for (int i = 0; i < line.length();) {
            if (line.charAt(i) == '`') {
                int j = i;
                while (j < line.length() && line.charAt(j) == '`') {
                    j++;
                }
                runs.add(new int[]{i, j - i});
                i = j;
            } else if (line.charAt(i) == '\\') {
                i += 2;
            } else {
                i++;
            }
        }
        // The next run of the same length after each run, found in one backward pass.
        int[] partner = new int[runs.size()];
        Map<Integer, Integer> nextOfLength = new HashMap<>();
        for (int r = runs.size() - 1; r >= 0; r--) {
            Integer next = nextOfLength.put(runs.get(r)[1], r);
            partner[r] = next == null ? -1 : next;
        }
        List<Integer> spans = new ArrayList<>();
        for (int r = 0; r < runs.size(); r++) {
            if (partner[r] >= 0) {
                int[] close = runs.get(partner[r]);
                spans.add(runs.get(r)[0]);
                spans.add(close[0] + close[1]);
                r = partner[r];
            }
        }
        return spans.stream().mapToInt(Integer::intValue).toArray();
    }

    private static boolean inCodeSpan(int[] spans, int position) {
        int lo = 0;
        int hi = spans.length / 2 - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (position < spans[2 * mid]) {
                hi = mid - 1;
            } else if (position >= spans[2 * mid + 1]) {
                lo = mid + 1;
            } else {
                return true;
            }
        }
        return false;
    }

    /**
     * The fence marker a line opens or closes ({@code ```} or {@code ~~~}, three or
     * more, after at most three spaces), or null.
     */
    private static String fenceOf(String line) {
        int i = 0;
        while (i < line.length() && i < 4 && line.charAt(i) == ' ') {
            i++;
        }
        if (i > 3 || i >= line.length()) {
            return null;
        }
        char c = line.charAt(i);
        if (c != '`' && c != '~') {
            return null;
        }
        int j = i;
        while (j < line.length() && line.charAt(j) == c) {
            j++;
        }
        // A backtick fence's info string holds no backtick: ```code``` is an inline
        // span.
        if (j - i < 3 || (c == '`' && line.indexOf('`', j) >= 0)) {
            return null;
        }
        return line.substring(i, j);
    }

    /** The index of {@code ](data:} (any case) at or after {@code from}, or -1. */
    private static int indexOfDataDestination(String line, int from) {
        final String needle = "](data:";
        int last = line.length() - needle.length();
        for (int i = line.indexOf(']', from); i >= 0 && i <= last; i = line.indexOf(']', i + 1)) {
            if (line.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * A media file, its type confirmed from its bytes like any stored file's; the
     * pipeline segments it. Bytes that are no media keep the type Drive listed: the
     * segmenter then refuses them as unreadable, which retires what an earlier,
     * readable version had indexed. Thrown from here, that version would go on
     * answering queries.
     */
    private static Content mediaFile(byte[] bytes, String listedMime) {
        String media = MediaTypes.detect(bytes);
        return new Content.FileBytes(bytes, media == null ? baseMime(listedMime) : media);
    }

    /**
     * A stored file's type, confirmed from its bytes: Drive's MIME type is what the
     * uploader's browser claimed, and a renamed file would otherwise reach the
     * wrong extractor and fail as damaged.
     */
    private String storedFileMime(byte[] bytes, String name, DriveFormat format, SourceContext context) throws SourceException {
        String fileName = name.toLowerCase(Locale.ROOT).endsWith(format.extension()) ? name : name + format.extension();
        try {
            if (startsWithPdfHeader(bytes)) {
                // Named like a text file, a PDF with no NUL byte early on would resolve as
                // text and bypass the format filter. A text file that merely mentions
                // "%PDF-" further in does not start with it.
                return "application/pdf";
            }
            return extractors.resolveMimeType(fileName, bytes, ExtractionLimits.defaults(), context.timeLeft(), context.stillWanted());
        } catch (UnreadableDocumentException e) {
            throw new SourceException(new SourceError.Permanent(e.getMessage()), e);
        }
    }

    private static boolean startsWithPdfHeader(byte[] bytes) {
        byte[] header = {'%', 'P', 'D', 'F', '-'};
        if (bytes == null || bytes.length < header.length) {
            return false;
        }
        for (int i = 0; i < header.length; i++) {
            if (bytes[i] != header[i]) {
                return false;
            }
        }
        return true;
    }

    /** A MIME type without its parameters ({@code ; charset=…}). */
    private static String baseMime(String mime) {
        if (mime == null) {
            return null;
        }
        int semicolon = mime.indexOf(';');
        return (semicolon < 0 ? mime : mime.substring(0, semicolon)).trim();
    }

    /**
     * A file this run will not ingest because of its size. Returned as empty text,
     * which the framework counts as skipped rather than failed — and, not being
     * recorded as seen, an older indexed version of it is reconciled away like any
     * other absence.
     */
    private static SourceDocument skipped(WorkItem item, SourceContext context, String name, String why,
                                          Map<String, Object> metadata) {
        LOGGER.infof("Skipped '%s' of source '%s': %s", LogSanitizer.sanitize(name),
                LogSanitizer.sanitize(context.source().getName()), why);
        return new SourceDocument(item.documentId(), new Content.Text(""), null, null, false, metadata);
    }

    /**
     * What a file's chunks are cited as — the same two values {@link #metadata}
     * writes, so discovery can hand them to the framework and a renamed file with
     * an unchanged checksum gets its new name without being downloaded.
     */
    static Citation citationOf(String documentId, Map<String, String> hints) {
        return new Citation(hints.getOrDefault(HINT_NAME, documentId), citationUrl(documentId, hints),
                hints.get(HINT_FOLDERS));
    }

    /**
     * The provider's own page, opened under the reader's own permissions — never an
     * EDDI URL that would serve the content to whoever holds the link.
     */
    private static String citationUrl(String documentId, Map<String, String> hints) {
        String link = hints.get(HINT_LINK);
        return link != null ? link : "https://drive.google.com/open?id=" + documentId;
    }

    private static Map<String, Object> metadata(WorkItem item, GoogleDriveSource drive, DriveFormat format,
                                                String name, String driveMime) {
        Map<String, String> hints = item.hints();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(SourceMetadataKeys.TITLE, name);
        metadata.put(SourceMetadataKeys.CITATION_URL, citationUrl(item.documentId(), hints));
        metadata.put(SourceMetadataKeys.PATH, hints.get(HINT_PATH));
        metadata.put(SourceMetadataKeys.MIME_TYPE, driveMime);
        metadata.put(SourceMetadataKeys.FORMAT, format.formatClass());
        metadata.put(SourceMetadataKeys.AUTHOR, hints.get(HINT_AUTHOR));
        metadata.put(SourceMetadataKeys.MODIFIED_AT, hints.get(HINT_MODIFIED));
        metadata.put(SourceMetadataKeys.PARTITION_ID, drive.getSharedDriveId());
        metadata.put(SourceMetadataKeys.PARENT_ID, hints.get(HINT_PARENT));
        metadata.put(SourceMetadataKeys.FOLDER_IDS, hints.get(HINT_FOLDERS));
        metadata.put(SourceMetadataKeys.PROVIDER, IngestionSource.TYPE_GOOGLE_DRIVE);
        return metadata;
    }

    /**
     * Why an empty folder below a root cannot count as coverage, or null when it
     * can. Roots are confirmed by {@link #requireDrive} and {@link #requireFolder}
     * instead, which fail the run.
     *
     * <p>
     * Whether a folder may be listed was said by the listing of its parent — or by
     * nothing, for one reached through a shortcut — and access can be taken away
     * between that listing and this one. A folder whose children can no longer be
     * listed lists as empty, and believed, that empty answer deletes everything
     * indexed from it. So an empty folder is asked about once more
     * ({@code files.get}) before it counts.
     *
     * <p>
     * A shortcut can point out of the drive. Every listing is scoped to the drive,
     * so such a target lists nothing whether or not it has files: its emptiness
     * says nothing about the drive and does not make the run partial. Drive gives a
     * {@code driveId} only to items in a Shared Drive, and the request asks for it,
     * so a well-formed answer without one is a target in someone's My Drive. A
     * folder listed directly in the drive must carry the drive's id.
     */
    /**
     * {@link #unconfirmedEmpty} for a folder that has listed nothing so far. A
     * shortcut's target may be dismissed as absent only when this run never read it
     * as present: not when the shortcut was met, and not in an earlier confirmation
     * of the same listing. Read once and gone afterwards, it was deleted or its
     * access was lost during the run.
     */
    private static String confirmEmpty(DriveApi api, GoogleDriveSource drive, Folder folder, Set<String> outOfScope,
                                       DriveScope scope, Set<String> confirmedPresent)
            throws SourceException {
        boolean mayBeAbsent = !scope.sawUntrashed(folder.id()) && !confirmedPresent.contains(folder.id());
        String unconfirmed = unconfirmedEmpty(api, drive, folder, outOfScope, mayBeAbsent);
        if (unconfirmed == null && !outOfScope.contains(folder.id())) {
            confirmedPresent.add(folder.id());
        }
        return unconfirmed;
    }

    private static String unconfirmedEmpty(DriveApi api, GoogleDriveSource drive, Folder folder,
                                           Set<String> outOfScope, boolean mayBeAbsent)
            throws SourceException {
        if (!folder.root()) {
            return unconfirmedEmptyFolder(api, drive, folder, outOfScope, mayBeAbsent);
        }
        // A root whose access is gone fails the run, so the operator sees it.
        if (folder.id().equals(drive.getSharedDriveId())) {
            requireDrive(api, drive);
        } else {
            requireFolder(api, drive, folder.id());
        }
        return null;
    }

    private static String unconfirmedEmptyFolder(DriveApi api, GoogleDriveSource drive, Folder folder,
                                                 Set<String> outOfScope, boolean mayBeAbsent)
            throws SourceException {
        JsonNode meta;
        try {
            meta = api.getFile(folder.id());
        } catch (SourceException e) {
            if (e.error().kind() == SourceError.Kind.AUTH) {
                throw e;
            }
            if (e.error().kind() == SourceError.Kind.NOT_FOUND && folder.verify() && mayBeAbsent) {
                // A shortcut whose target is deleted, or one the service account cannot
                // see. Neither lists a file of this source: a folder of the drive the
                // account can no longer see is missing from the drive's own listing
                // too, and is reconciled like one, after tombstoneAfterMissedRuns
                // complete runs. Counted against coverage, one dangling shortcut would
                // turn off deletion reconciliation for the whole source on every run.
                // Only a target that listed nothing from the start: one that listed files
                // and then stopped answering lost its access during the listing, and its
                // unread pages must not count as absent.
                // Nor a target this run read as present when it met the shortcut: gone by
                // the time it is listed, it was deleted or its access was lost in between,
                // and only the next run, which no longer finds it, can tell.
                return outOfScope(folder, outOfScope);
            }
            return "could not confirm access to " + folder.label();
        }
        boolean wellFormed = folder.id().equals(meta.path("id").asText(null))
                && DriveFormat.FOLDER_MIME.equals(meta.path("mimeType").asText(null));
        if (!wellFormed) {
            return "could not confirm where " + folder.label() + " lives";
        }
        String targetDrive = meta.path("driveId").asText("");
        if (targetDrive.isEmpty()) {
            // Outside every Shared Drive: out of scope for a shortcut, impossible for a
            // folder listed in the drive.
            return outOfScope(folder, outOfScope);
        }
        if (!drive.getSharedDriveId().equals(targetDrive)) {
            // A shortcut into another Shared Drive is out of scope and lists as nothing.
            // A folder listed directly in this drive that now answers from another one
            // was moved out while the run listed it, and its emptiness says nothing.
            return outOfScope(folder, outOfScope);
        }
        if (meta.path("trashed").asBoolean(false) && folder.verify() && mayBeAbsent) {
            // A shortcut into the trash: every listing excludes trashed items, so the
            // target lists nothing whatever it held, as a target outside the drive
            // does. A folder listed directly and trashed during the run is not
            // dismissed: it falls to the check below.
            return outOfScope(folder, outOfScope);
        }
        if (!meta.path("capabilities").path("canListChildren").isBoolean()
                || !meta.path("capabilities").path("canListChildren").booleanValue()
                || meta.path("trashed").asBoolean(false)) {
            return "the service account cannot confirm it can list " + folder.label();
        }
        return null;
    }

    /**
     * A folder that answers from outside the drive: out of scope when a shortcut
     * led to it, unknown otherwise. A shortcut may name a folder before the drive
     * lists it directly, so the dismissal is recorded, and {@link #discover} checks
     * it against every folder listed directly once the listing is done.
     */
    private static String outOfScope(Folder folder, Set<String> outOfScope) {
        if (!folder.verify()) {
            return "could not confirm where " + folder.label() + " lives";
        }
        outOfScope.add(folder.id());
        return null;
    }

    private static void requireDrive(DriveApi api, GoogleDriveSource drive) throws SourceException {
        try {
            api.getDrive(drive.getSharedDriveId());
        } catch (DriveApiException e) {
            if (e.error().kind() == SourceError.Kind.NOT_FOUND) {
                throw new SourceException(new SourceError.Auth("Shared Drive " + drive.getSharedDriveId()
                        + " is not visible to connection '" + drive.getConnection() + "': it does not exist, or the "
                        + "service account is not a member. Add the service account's email to the Shared Drive "
                        + "(Viewer is enough)."), e);
            }
            throw e;
        }
    }

    private static void requireFolder(DriveApi api, GoogleDriveSource drive, String folderId)
            throws SourceException {
        JsonNode folder;
        try {
            folder = api.getFile(folderId);
        } catch (DriveApiException e) {
            if (e.error().kind() == SourceError.Kind.NOT_FOUND) {
                throw new SourceException(new SourceError.Auth("Folder " + folderId + " is not visible to connection '"
                        + drive.getConnection() + "': it was deleted, or the service account lost access to it"), e);
            }
            throw e;
        }
        if (!DriveFormat.FOLDER_MIME.equals(folder.path("mimeType").asText())) {
            throw new SourceException(new SourceError.Rejected("googleDrive.folderIds lists " + folderId
                    + ", which is not a folder"));
        }
        if (!drive.getSharedDriveId().equals(folder.path("driveId").asText())) {
            throw new SourceException(new SourceError.Rejected("Folder " + folderId + " is not in Shared Drive "
                    + drive.getSharedDriveId()));
        }
        JsonNode canList = folder.path("capabilities").path("canListChildren");
        if (!canList.isBoolean() || !canList.booleanValue()) {
            throw new SourceException(new SourceError.Auth("The service account cannot list the children of folder "
                    + folderId + ": Drive shows it but lists it as empty. Share the folder with the account."));
        }
        if (folder.path("trashed").asBoolean(false)) {
            throw new SourceException(new SourceError.Auth("Folder " + folderId + " is in the trash. Restore it, or "
                    + "remove it from googleDrive.folderIds."));
        }
    }

    /**
     * How long a request outside discovery's own loop — the access check, a fetch —
     * may spend on Drive's rate limit: {@link #FETCH_RETRY_WINDOW}, but never past
     * the run's deadline. A file reached in the run's last second must not open a
     * fresh two-minute window that discovery then waits out.
     */
    private Instant requestDeadline(SourceContext context) {
        Instant window = clock.get().plus(FETCH_RETRY_WINDOW);
        Instant run = context.deadline();
        return run != null && run.isBefore(window) ? run : window;
    }

    private DriveApi api(SourceContext context, Instant deadline) {
        return new DriveApi(transport, context, deadline, sleeper, clock, cooldown(context), quota);
    }

    private DriveApi.Cooldown cooldown(SourceContext context) {
        String key = context.sourceKey() + '|' + context.runId();
        return new DriveApi.Cooldown() {
            @Override
            public Instant until() {
                return cooldowns.get(key);
            }

            @Override
            public void extend(Instant until) {
                Instant now = clock.get();
                cooldowns.values().removeIf(held -> !held.isAfter(now));
                cooldowns.merge(key, until, (held, asked) -> asked.isAfter(held) ? asked : held);
            }
        };
    }

    private static GoogleDriveSource drive(SourceContext context) {
        GoogleDriveSource drive = context.source().getGoogleDrive();
        if (drive == null) {
            // Validation refuses this before any run; reaching here is a defect.
            throw new IllegalStateException("Source '" + context.source().getName() + "' has no googleDrive block");
        }
        return drive;
    }

    /**
     * Whether a file name matches a glob, case-insensitively: {@code *} is any run
     * of characters, {@code ?} exactly one, everything else literal. A name is not
     * a path, so unlike the crawler's URL patterns {@code *} crosses a {@code /} a
     * Drive name may contain. Greedy with one backtrack point, so the work is
     * bounded by the two lengths whatever the pattern.
     *
     * @param glob
     *            already lower-cased
     */
    static boolean nameMatches(String glob, String name) {
        String text = name.toLowerCase(Locale.ROOT);
        int g = 0;
        int t = 0;
        int star = -1;
        int resume = 0;
        while (t < text.length()) {
            if (g < glob.length() && glob.charAt(g) == '*') {
                star = g++;
                resume = t;
            } else if (g < glob.length() && (glob.charAt(g) == '?' || glob.charAt(g) == text.charAt(t))) {
                g++;
                t++;
            } else if (star >= 0) {
                g = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (g < glob.length() && glob.charAt(g) == '*') {
            g++;
        }
        return g == glob.length();
    }

    /**
     * The chain a folder's documents record: its real ancestors, so an exclusion
     * saved later applies to them whichever way the walk reached them (a shortcut
     * target is judged by where it really is, not by the folder holding the
     * shortcut). Where the ancestry cannot be read, no chain is recorded —
     * retrieval then keeps such chunks, as for any chunk written before chains
     * existed — but only when no exclusion needs the chain; with exclusions
     * configured the unknown ancestry stays an error, as in the scope resolution.
     */
    private static String realChain(DriveScope scope, String folderId) throws SourceException {
        try {
            return scope.chainOf(folderId);
        } catch (SourceException e) {
            if (!scope.excluded().isEmpty()) {
                throw e;
            }
            return null;
        }
    }

    /** A folder waiting to be listed, and the path to it from its root. */
    record Folder(String id, String path, boolean root, boolean listable, boolean verify, String chain) {

        /**
         * The chain of a folder below this one: the walk's own path, so a folder
         * reached through a shortcut carries the folder it was reached from. Exclusions
         * by the target's real place in the drive are applied at listing time.
         */
        String childChain(String childId) {
            if (chain == null || chain.length() + childId.length() + 1 > MAX_CHAIN_LENGTH) {
                return null;
            }
            return chain + childId + "/";
        }

        String label() {
            return path.isEmpty() ? "folder " + id : path;
        }

        String child(String name) {
            return path.isEmpty() ? name : path + "/" + name;
        }
    }

    /**
     * What one discovery has found so far: the files handed over, what was skipped
     * and why, and the counts the summary reports.
     */
    static final class Listing {

        private final DiscoveryContext context;
        private final GoogleDriveSource drive;
        private final DriveScope scope;
        private final Set<String> formats;
        private final String formatTag;
        /** Whether the source's {@code settings.media} reads images. */
        private final boolean readsImages;
        private final long maxMediaBytes;
        private final List<String> excluded;
        private final Partition partition;
        private final Set<String> seenFiles = new HashSet<>();
        /** Folders the drive listed as children of a folder, not through a shortcut. */
        private final Set<String> directFolders = new HashSet<>();
        private final Map<String, Integer> acceptedByFormat = new TreeMap<>();
        private final Map<String, Integer> unsupportedByMime = new TreeMap<>();
        private int accepted;
        private long acceptedBytes;
        private int sizedFiles;
        private int skippedFormat;
        private int skippedName;
        private int skippedSize;
        private int skippedMediaSize;
        private int skippedShortcuts;
        private int repeatedFolders;
        private int excludedFolders;

        /** Why this listing cannot count as coverage, when something says so. */
        String incompleteReason;

        /** The folders this listing reached through a shortcut. */
        final Set<String> shortcutTargets = new LinkedHashSet<>();

        Listing(DiscoveryContext context, GoogleDriveSource drive, DriveScope scope) {
            this.context = context;
            this.drive = drive;
            this.scope = scope;
            this.formats = drive.formatsOrDefault();
            this.formatTag = formatTag(formats);
            this.readsImages = context.source().mediaModalities().contains(MediaModality.IMAGE);
            this.maxMediaBytes = context.source().source().settings().mediaOrDefault().maxMediaBytesOrDefault();
            this.excluded = drive.getExcludeNamePatterns().stream().map(p -> p.toLowerCase(Locale.ROOT)).toList();
            this.partition = context.partition();
        }

        /**
         * Takes one listed item.
         *
         * @return false when the file limit is reached and discovery must stop
         */
        boolean add(DriveFile file, Folder folder, Deque<Folder> queue, Set<String> visited) {
            if (file.id() == null || !GoogleDriveSource.DRIVE_ID.matcher(file.id()).matches()) {
                return true;
            }
            String name = file.name() == null ? file.id() : file.name();
            if (DriveFormat.FOLDER_MIME.equals(file.mimeType())) {
                directFolders.add(file.id());
                if (!drive.isIncludeSubfolders()) {
                    return true;
                }
                if (scope.admit(file.id(), false) == DriveScope.Admission.EXCLUDED) {
                    excludedFolders++;
                    return true;
                }
                if (visited.add(file.id())) {
                    queue.add(new Folder(file.id(), folder.child(name), false, Boolean.TRUE.equals(file.canListChildren()),
                            false, folder.childChain(file.id())));
                }
                return true;
            }
            if (DriveFormat.SHORTCUT_MIME.equals(file.mimeType())) {
                String target = file.shortcutTargetId();
                if (DriveFormat.FOLDER_MIME.equals(file.shortcutTargetMimeType())) {
                    if (!drive.isIncludeSubfolders() || target == null
                            || !GoogleDriveSource.DRIVE_ID.matcher(target).matches()) {
                        return true;
                    }
                    // Exclusion wins over the shortcut: the target is judged by where it
                    // really is in the drive, not by the folder the shortcut sits in.
                    DriveScope.Admission admission = scope.admit(target, true);
                    if (admission == DriveScope.Admission.EXCLUDED) {
                        excludedFolders++;
                        return true;
                    }
                    if (admission == DriveScope.Admission.GONE) {
                        skippedShortcuts++;
                        context.reportSkipped(file.id(), "a shortcut to a folder that no longer exists");
                        return true;
                    }
                    if (admission == DriveScope.Admission.UNKNOWN) {
                        incompleteReason = "could not establish whether the target of shortcut " + file.id()
                                + " lies inside an excluded folder";
                        return true;
                    }
                    // A shortcut back to a folder already listed is how Drive makes a
                    // cycle; the visited set is what stops the listing going round it.
                    // Recorded for the change feed, also when the walk already reached the
                    // target directly: what lies below it is in the scope by this path too,
                    // which the feed cannot see.
                    shortcutTargets.add(target);
                    if (visited.add(target)) {
                        String chain;
                        try {
                            chain = realChain(scope, target);
                        } catch (SourceException e) {
                            // An exclusion needs the target's ancestry and it cannot be read:
                            // the listing stays incomplete rather than admitting the target.
                            incompleteReason = "could not read the ancestry of the target of shortcut " + file.id();
                            return true;
                        }
                        queue.add(new Folder(target, folder.child(name), false, true, true, chain));
                    } else {
                        repeatedFolders++;
                    }
                    return true;
                }
                skippedShortcuts++;
                context.reportSkipped(file.id(), "a shortcut to a file");
                return true;
            }
            if (!seenFiles.add(file.id())) {
                return true;
            }
            if (mediaSwitchedOff(file) && context.storedByEarlierRun(file.id())) {
                // Media switched off: the image is out of what the source indexes, a
                // change of scope. Deleted now, not left to the miss counter, which a
                // run that reads only the change feed never moves.
                // Excluded by its name or size as well, it is a plain deletion: switching
                // media on again must not keep it.
                context.accept(excludedByNameOrSize(file, name)
                        ? WorkItem.delete(file.id(), partition)
                        : WorkItem.withdrawMedia(file.id(), partition, MediaModality.IMAGE.id(), folder.chain()));
                return true;
            }
            if (!readable(file, name)) {
                return true;
            }
            if (accepted >= drive.maxFilesOrDefault()) {
                return false;
            }
            context.accept(item(file, name, folder));
            return true;
        }

        /** Whether a file is media the source does not read now. */
        boolean mediaSwitchedOff(DriveFile file) {
            DriveFormat format = DriveFormat.of(file.mimeType());
            return format != null && format.isMedia() && !readsImages;
        }

        /**
         * Whether an image would be left out with media on too: by an excluded name, or
         * by either size limit.
         */
        boolean excludedByNameOrSize(DriveFile file, String name) {
            return excluded.stream().anyMatch(glob -> nameMatches(glob, name))
                    || file.size() != null
                            && file.size() > Math.min(drive.maxFileBytesOrDefault(), maxMediaBytes);
        }

        /**
         * Whether a file is of a format the source reads, under no excluded name, and
         * within the size limit; reports it skipped when not.
         */
        boolean readable(DriveFile file, String name) {
            DriveFormat format = DriveFormat.of(file.mimeType());
            if (format != null && format.isMedia() && !readsImages) {
                // Media off: an image is the unsupported type it always was, counted the
                // same way, so nothing about a media-off source changes.
                format = null;
            }
            if (format == null) {
                unsupportedByMime.merge(String.valueOf(file.mimeType()), 1, Integer::sum);
                context.reportSkipped(file.id(), "files of type " + file.mimeType() + " are not read");
                return false;
            }
            if (!format.isMedia() && !formats.contains(format.key())) {
                skippedFormat++;
                context.reportSkipped(file.id(), "format " + format.key() + " is not in googleDrive.mimeTypes");
                return false;
            }
            if (excluded.stream().anyMatch(glob -> nameMatches(glob, name))) {
                skippedName++;
                context.reportSkipped(file.id(), "excluded by googleDrive.excludeNamePatterns");
                return false;
            }
            if (!format.isNative() && file.size() != null && file.size() > drive.maxFileBytesOrDefault()) {
                skippedSize++;
                if (format.isMedia()) {
                    context.reportMediaSkipped(file.id(), "larger than googleDrive.maxFileBytes");
                } else {
                    context.reportSkipped(file.id(), "larger than googleDrive.maxFileBytes");
                }
                return false;
            }
            if (format.isMedia() && file.size() != null && file.size() > maxMediaBytes) {
                // From the listing's size, so an oversized image is never downloaded —
                // on this run or any other.
                skippedMediaSize++;
                context.reportMediaSkipped(file.id(), "larger than settings.media.maxMediaBytes");
                return false;
            }
            return true;
        }

        /**
         * The work item for a readable file in {@code folder} — the one shape both the
         * listing and the change feed hand over, so neither re-embeds what the other
         * queued: the same hints, the same version token, the same folder chain.
         */
        WorkItem item(DriveFile file, String name, Folder folder) {
            DriveFormat format = DriveFormat.of(file.mimeType());
            accepted++;
            acceptedByFormat.merge(format.key(), 1, Integer::sum);
            if (file.size() != null) {
                acceptedBytes += file.size();
                sizedFiles++;
            }
            Map<String, String> hints = hints(file, name, folder.child(name), drive.maxFileBytesOrDefault());
            hints.put(HINT_PARENT, folder.id());
            if (!format.isNative() && file.size() != null) {
                hints.put(HINT_SIZE, String.valueOf(file.size()));
            }
            if (format.isMedia()) {
                hints.put(WorkItem.HINT_MEDIA, MediaModality.IMAGE.id());
                if (file.size() != null) {
                    hints.put(WorkItem.HINT_MEDIA_BYTES, String.valueOf(file.size()));
                }
            }
            if (folder.chain() != null) {
                hints.put(HINT_FOLDERS, folder.chain());
                String version = hints.get(HINT_VERSION);
                if (version != null) {
                    // The chain is part of a Google-native file's token: a file moved
                    // between folders is exported once more, so its chunks get the new
                    // chain — and so does every native file once, on the first run that
                    // records chains.
                    hints.put(HINT_VERSION, version + "#" + ContentHashes.sha256(folder.chain()).substring(0, 12));
                }
            }
            // With its citation, which carries the folder chain the framework records
            // on the document's row: a folder that later leaves the scope finds it.
            Citation citation = citationOf(file.id(), hints);
            if (format.isNative()) {
                String version = hints.get(HINT_VERSION);
                Optional<KnownVersion> known = context.knownVersion(file.id());
                if (version != null && known.isPresent() && version.equals(known.get().etag())) {
                    return new WorkItem(file.id(), null, WorkItem.Action.UNCHANGED, partition.id(), Map.of(), null,
                            citation);
                }
                // No version token: the hash of the export decides, because the
                // native version also moves on a rename or a sharing change.
                return WorkItem.upsert(file.id(), null, partition, hints, citation);
            }
            // A file renamed without a byte change keeps its checksum and is not
            // downloaded, and only the listing knows its new name.
            return WorkItem.upsert(file.id(), storedVersion(file, format, formatTag), partition, hints, citation);
        }

        private static String storedVersion(DriveFile file, DriveFormat format, String formatTag) {
            String version;
            if (file.md5Checksum() != null) {
                version = MD5_PREFIX + file.md5Checksum();
            } else if (file.headRevisionId() != null) {
                version = "rev:" + file.headRevisionId();
            } else {
                return null;
            }
            if (format.isMedia()) {
                // Not the text-format filter: an image is never judged against
                // googleDrive.mimeTypes after its download, so changing that list must not
                // fetch, embed and caption every image again — that is paid work.
                return version + FORMATS_SEPARATOR + format.key();
            }
            return version + FORMATS_SEPARATOR + format.key() + FORMAT_FILTER_SEPARATOR + formatTag;
        }

        private static Map<String, String> hints(DriveFile file, String name, String path, long maxBytes) {
            Map<String, String> hints = new HashMap<>();
            hints.put(HINT_NAME, name);
            hints.put(HINT_PATH, path);
            putIfPresent(hints, HINT_MIME, file.mimeType());
            putIfPresent(hints, HINT_LINK, file.webViewLink());
            putIfPresent(hints, HINT_MODIFIED, file.modifiedTime());
            putIfPresent(hints, HINT_AUTHOR, file.author());
            if (file.version() != null) {
                // The limit is part of the token: lowering it must force one recheck of an
                // export that was within the old limit.
                hints.put(HINT_VERSION, "v:" + file.version() + "@" + maxBytes);
            }
            return hints;
        }

        private static void putIfPresent(Map<String, String> hints, String key, String value) {
            if (value != null) {
                hints.put(key, value);
            }
        }

        /** One line for a preview's message and a run's log. */
        String summary(int folders, int requests, int shortcutsOutOfScope, List<String> warnings) {
            StringBuilder text = new StringBuilder("Google Drive listing: ").append(accepted).append(" file(s) to read");
            if (!acceptedByFormat.isEmpty()) {
                text.append(" (");
                appendCounts(text, acceptedByFormat);
                text.append(')');
            }
            text.append(", ").append(formatBytes(acceptedBytes)).append(" in ").append(sizedFiles)
                    .append(" stored file(s) — Google Docs, Sheets and Slides have no size before export");
            text.append("; ").append(folders).append(" folder(s), ").append(requests).append(" API request(s)");
            int unsupported = unsupportedByMime.values().stream().mapToInt(Integer::intValue).sum();
            int skipped = unsupported + skippedFormat + skippedName + skippedSize + skippedMediaSize + skippedShortcuts;
            if (skipped > 0) {
                text.append(". Skipped ").append(skipped).append(':');
                if (unsupported > 0) {
                    text.append(' ').append(unsupported).append(" unsupported type (");
                    appendCounts(text, unsupportedByMime);
                    text.append(");");
                }
                appendSkip(text, skippedFormat, "not in mimeTypes");
                appendSkip(text, skippedName, "excluded by name");
                appendSkip(text, skippedSize, "over maxFileBytes");
                appendSkip(text, skippedMediaSize, "over settings.media.maxMediaBytes");
                appendSkip(text, skippedShortcuts, "shortcut to a file");
                text.setLength(text.length() - 1);
            }
            if (repeatedFolders > 0) {
                text.append(". ").append(repeatedFolders).append(" shortcut(s) to an already listed folder not followed");
            }
            if (shortcutsOutOfScope > 0) {
                text.append(". ").append(shortcutsOutOfScope)
                        .append(" shortcut(s) to a folder outside the drive, trashed or deleted listed nothing");
            }
            if (excludedFolders > 0) {
                text.append(". ").append(excludedFolders).append(" folder(s) not read: in googleDrive.excludeFolders");
            }
            for (String warning : warnings) {
                text.append(". Warning: ").append(warning);
            }
            return text.toString();
        }

        private static void appendSkip(StringBuilder text, int count, String why) {
            if (count > 0) {
                text.append(' ').append(count).append(' ').append(why).append(';');
            }
        }

        private static void appendCounts(StringBuilder text, Map<String, Integer> counts) {
            int shown = 0;
            for (Map.Entry<String, Integer> entry : counts.entrySet()) {
                if (shown == 10) {
                    text.append(", …");
                    break;
                }
                if (shown > 0) {
                    text.append(", ");
                }
                text.append(entry.getValue()).append(' ').append(entry.getKey());
                shown++;
            }
        }

        private static String formatBytes(long bytes) {
            if (bytes < 1024) {
                return bytes + " B";
            }
            if (bytes < 1024L * 1024) {
                return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
            }
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        }
    }
}
