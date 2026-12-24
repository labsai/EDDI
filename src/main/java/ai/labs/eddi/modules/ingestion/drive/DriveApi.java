/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.drive.DriveTransport.DriveResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The Drive v3 calls one run makes, and what Drive's answers mean.
 *
 * <p>
 * Built per run, not shared: it carries the run's context and deadline. Every
 * request is authorised separately — the credential is resolved for its exact
 * URL — and retried on a rate limit or a transient failure with capped backoff
 * charged to the run's deadline.
 *
 * <h2>Classification by reason, not by status</h2>
 * <p>
 * Drive answers both "slow down" and "you may not" with 403; only the
 * {@code reason} in the error body tells them apart. Read as a status alone,
 * either a throttled run fails as an access problem, or a revoked grant is
 * retried as if it were a rate limit.
 */
final class DriveApi {

    /** The API origin; the connection's {@code baseUrlAllowlist} must list it. */
    static final String ORIGIN = "https://www.googleapis.com";

    static final String BASE = ORIGIN + "/drive/v3";

    /** Bytes of a JSON answer; a listing page of 1000 files is well under it. */
    private static final long MAX_JSON_BYTES = 8L * 1024 * 1024;

    private static final int MAX_RETRIES = 3;
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** The longest cooldown shared with other runs, whatever Drive's hint says. */
    private static final Duration MAX_SHARED_COOLDOWN = Duration.ofHours(24);
    private static final int MAX_REASON_LENGTH = 300;

    private static final String LIST_FIELDS = "nextPageToken,incompleteSearch,files(id,name,mimeType,size,"
            + "md5Checksum,headRevisionId,version,modifiedTime,webViewLink,lastModifyingUser(displayName),"
            + "shortcutDetails(targetId,targetMimeType),capabilities(canListChildren))";

    /**
     * What a change-feed page carries: each file as the listing describes it, plus
     * where it is now — its parents, whether it is in the trash, and its drive.
     */
    private static final String CHANGE_FIELDS = "nextPageToken,newStartPageToken,changes(changeType,removed,fileId,"
            + "file(id,name,mimeType,size,md5Checksum,headRevisionId,version,modifiedTime,webViewLink,"
            + "lastModifyingUser(displayName),shortcutDetails(targetId,targetMimeType),capabilities(canListChildren),"
            + "parents,trashed,driveId))";

    private static final Set<String> THROTTLE_REASONS = Set.of("rateLimitExceeded", "userRateLimitExceeded",
            "dailyLimitExceeded", "sharingRateLimitExceeded", "quotaExceeded");

    /** The file exists but this file can never be read as it is. */
    private static final Set<String> UNREADABLE_REASONS = Set.of("cannotDownloadFile", "fileNotDownloadable",
            "cannotExportFile", "fileNotExportable");

    /** The export exceeds Google's own export limit (10 MB of output). */
    static final String EXPORT_TOO_LARGE = "exportSizeLimitExceeded";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectReader JSON_STRICT = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Waits between retries; replaced in tests so nothing actually sleeps. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    static final Sleeper THREAD_SLEEPER = duration -> Thread.sleep(duration.toMillis());

    /**
     * How long Drive asked the whole run to wait. A rate limit answered to one
     * request applies to the next as well: without this, a file that gave up on a
     * long {@code Retry-After} is followed at once by the next file's request, and
     * a large listing keeps calling Drive through the cooldown it was given. Shared
     * by every {@code DriveApi} of one run; see {@link GoogleDriveSourceConnector}.
     */
    interface Cooldown {

        /** Until when no request may start, or null. */
        Instant until();

        /**
         * Drive asked to wait until {@code until}; a later instant already held wins.
         */
        void extend(Instant until);

        /** No shared cooldown: each request is on its own. */
        Cooldown NONE = new Cooldown() {
            @Override
            public Instant until() {
                return null;
            }

            @Override
            public void extend(Instant until) {
                // Nothing is shared.
            }
        };
    }

    private final DriveTransport transport;
    private final SourceContext context;
    private final String connection;
    private final Instant deadline;
    private final Sleeper sleeper;
    private final Supplier<Instant> clock;
    private final Cooldown cooldown;
    /** Drive's quota in units, and its shared cooldown — see {@link DriveQuota}. */
    private final DriveQuota quota;
    private int requests;

    DriveApi(DriveTransport transport, SourceContext context, Instant deadline, Sleeper sleeper,
            Supplier<Instant> clock) {
        this(transport, context, deadline, sleeper, clock, Cooldown.NONE, DriveQuota.unlimited());
    }

    DriveApi(DriveTransport transport, SourceContext context, Instant deadline, Sleeper sleeper,
            Supplier<Instant> clock, Cooldown cooldown) {
        this(transport, context, deadline, sleeper, clock, cooldown, DriveQuota.unlimited());
    }

    DriveApi(DriveTransport transport, SourceContext context, Instant deadline, Sleeper sleeper,
            Supplier<Instant> clock, DriveQuota quota) {
        this(transport, context, deadline, sleeper, clock, Cooldown.NONE, quota);
    }

    DriveApi(DriveTransport transport, SourceContext context, Instant deadline, Sleeper sleeper,
            Supplier<Instant> clock, Cooldown cooldown, DriveQuota quota) {
        this.cooldown = cooldown == null ? Cooldown.NONE : cooldown;
        this.quota = quota == null ? DriveQuota.unlimited() : quota;
        this.transport = transport;
        this.context = context;
        GoogleDriveSource drive = context.source().getGoogleDrive();
        this.connection = drive == null ? null : drive.getConnection();
        this.deadline = deadline;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    /** Requests sent so far, retries included. */
    int requests() {
        return requests;
    }

    /** {@code drives.get}: the drive exists and this credential is a member. */
    JsonNode getDrive(String driveId) throws SourceException {
        JsonNode drive = json(call(BASE + "/drives/" + driveId + "?fields=" + encode("id,name"), MAX_JSON_BYTES,
                DriveQuota.LIST_UNITS));
        JsonNode id = drive.path("id");
        if (!id.isTextual() || !driveId.equals(id.asText())) {
            // An answer that does not name this drive (an empty object) proves nothing
            // about
            // access, and an empty listing confirmed by it could reconcile documents away.
            throw new SourceException(new SourceError.Rejected("Google Drive answered a drive lookup that does not "
                    + "name the requested drive"));
        }
        return drive;
    }

    /**
     * {@code files.get} for metadata only, with the parent the folder walk needs.
     */
    JsonNode getFile(String fileId) throws SourceException {
        JsonNode file = json(call(BASE + "/files/" + fileId + "?supportsAllDrives=true&fields="
                + encode("id,name,mimeType,driveId,trashed,parents,capabilities(canListChildren)"), MAX_JSON_BYTES,
                DriveQuota.LIST_UNITS));
        JsonNode id = file.path("id");
        if (!id.isTextual() || !fileId.equals(id.asText())) {
            // Metadata of another file proves nothing about this one: an empty listing
            // confirmed by it could reconcile documents away.
            throw new SourceException(new SourceError.Rejected("Google Drive answered a file lookup that does not "
                    + "name the requested file"));
        }
        return file;
    }

    /**
     * One page of a folder's direct subfolders that are not in the trash — folders
     * only, never a file, and nothing about any file's content. What the folder
     * picker shows and what a configured path is resolved against.
     *
     * @param pageSize
     *            at most 1000, Drive's own limit
     */
    FolderPage listFolders(String driveId, String folderId, String pageToken, int pageSize) throws SourceException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("corpora", "drive");
        query.put("driveId", driveId);
        query.put("includeItemsFromAllDrives", "true");
        query.put("supportsAllDrives", "true");
        query.put("pageSize", String.valueOf(Math.max(1, Math.min(1000, pageSize))));
        // folderId passed GoogleDriveSource.DRIVE_ID (or came from Drive and was
        // checked against it), so it cannot close the quote.
        query.put("q", "'" + folderId + "' in parents and mimeType = '" + DriveFormat.FOLDER_MIME
                + "' and trashed = false");
        query.put("orderBy", "name");
        query.put("fields", "nextPageToken,incompleteSearch,files(id,name,mimeType)");
        if (pageToken != null) {
            query.put("pageToken", pageToken);
        }
        JsonNode page = json(call(BASE + "/files?" + queryString(query), MAX_JSON_BYTES,
                DriveQuota.LIST_UNITS));
        JsonNode listed = page.path("files");
        if (!listed.isMissingNode() && !listed.isArray()) {
            throw new SourceException(new SourceError.Rejected("Google Drive answered a folder listing whose files "
                    + "are not a list"));
        }
        List<Folder> folders = new ArrayList<>();
        for (JsonNode file : listed) {
            if (!file.isObject()) {
                // Dropped, an entry would leave a page that looks complete: a path with
                // one match on it could resolve while the folder it stood for is lost.
                throw new SourceException(new SourceError.Rejected("Google Drive answered a folder listing entry "
                        + "that is not an object"));
            }
            String id = file.path("id").asText(null);
            if (id == null || !GoogleDriveSource.DRIVE_ID.matcher(id).matches()
                    || !DriveFormat.FOLDER_MIME.equals(file.path("mimeType").asText(null))) {
                continue;
            }
            String name = file.path("name").asText(null);
            folders.add(new Folder(id, name == null ? id : name));
        }
        JsonNode incomplete = page.path("incompleteSearch");
        if (!incomplete.isMissingNode() && !incomplete.isBoolean()) {
            throw new SourceException(new SourceError.Rejected("Google Drive answered a folder listing whose "
                    + "incompleteSearch is not a boolean"));
        }
        JsonNode next = page.path("nextPageToken");
        if (next.isMissingNode() || next.isNull()) {
            return new FolderPage(folders, null, incomplete.asBoolean(false));
        }
        if (!next.isTextual() || next.asText().isBlank()) {
            // Read as text, an object is "" and would end the listing early: a path
            // would resolve on a truncated page.
            throw new SourceException(new SourceError.Rejected("Google Drive answered a folder listing whose next "
                    + "page token is not a token"));
        }
        return new FolderPage(folders, next.asText(), incomplete.asBoolean(false));
    }

    /**
     * One page of a folder's direct children that are not in the trash, limited to
     * the Shared Drive — a shortcut to a folder of another drive therefore lists
     * nothing, and cannot widen the source.
     */
    Page listChildren(String driveId, String folderId, String pageToken) throws SourceException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("corpora", "drive");
        query.put("driveId", driveId);
        query.put("includeItemsFromAllDrives", "true");
        query.put("supportsAllDrives", "true");
        query.put("pageSize", "1000");
        // Both ids passed GoogleDriveSource.DRIVE_ID (or came from Drive and were
        // checked against it), so neither can close the quote.
        query.put("q", "'" + folderId + "' in parents and trashed = false");
        query.put("fields", LIST_FIELDS);
        if (pageToken != null) {
            query.put("pageToken", pageToken);
        }
        JsonNode page = json(call(BASE + "/files?" + queryString(query), MAX_JSON_BYTES,
                DriveQuota.LIST_UNITS));
        JsonNode listed = page.path("files");
        if (!listed.isMissingNode() && !listed.isArray()) {
            // An object or a null iterates as nothing, and an empty page can end up as
            // coverage that reconciles documents away. Only an array is a list of
            // files. A missing field is read as no files, as an empty array is: every
            // empty listing is confirmed by an access check before it counts.
            throw new SourceException(new SourceError.Rejected("Google Drive answered a listing whose files are not "
                    + "a list"));
        }
        List<DriveFile> files = new ArrayList<>();
        for (JsonNode file : listed) {
            String malformed = malformedEntry(file);
            if (malformed != null) {
                // Dropped, an entry would leave a page that is not empty, so not checked,
                // yet lists nothing — and the file it stood for would count as missing.
                throw new SourceException(new SourceError.Rejected("Google Drive answered a listing entry " + malformed));
            }
            files.add(DriveFile.of(file));
        }
        JsonNode incomplete = page.path("incompleteSearch");
        if (!incomplete.isMissingNode() && !incomplete.isBoolean()) {
            // Read as a boolean, an object is false: a page Drive says it did not fully
            // cover would count as complete and reconcile what it did not list.
            throw new SourceException(new SourceError.Rejected("Google Drive answered a listing whose "
                    + "incompleteSearch is not a boolean"));
        }
        boolean incompleteSearch = incomplete.asBoolean(false);
        JsonNode next = page.path("nextPageToken");
        if (next.isMissingNode() || next.isNull()) {
            return new Page(files, null, incompleteSearch);
        }
        if (!next.isTextual() || next.asText().isBlank()) {
            // Read as text, an object is "" and would end the listing early: what the
            // pages not reached hold would count as deleted.
            throw new SourceException(new SourceError.Rejected("Google Drive answered a listing whose next page "
                    + "token is not a token"));
        }
        return new Page(files, next.asText(), incompleteSearch);
    }

    /**
     * Why a listing entry cannot be read, or null when it can. Every entry must
     * name a valid id and a type; a shortcut to a folder must name its target. A
     * valid entry of a type nothing reads is not malformed: the listing skips it.
     */
    static String malformedEntry(JsonNode file) {
        if (!file.isObject()) {
            return "that is not an object";
        }
        if (!validId(file.path("id"))) {
            return "without a valid id";
        }
        JsonNode mimeType = file.path("mimeType");
        if (!mimeType.isTextual() || mimeType.asText().isBlank()) {
            return file.path("id").asText() + " without a type";
        }
        JsonNode shortcut = file.path("shortcutDetails");
        if (DriveFormat.SHORTCUT_MIME.equals(mimeType.asText())) {
            JsonNode targetType = shortcut.path("targetMimeType");
            if (!targetType.isTextual() || targetType.asText().isBlank()) {
                // Without its target's type a shortcut to a folder would pass as one to a file,
                // and the folder's children would count as missing.
                return file.path("id").asText() + ", a shortcut, without a target type";
            }
            if (DriveFormat.FOLDER_MIME.equals(targetType.asText()) && !validId(shortcut.path("targetId"))) {
                return file.path("id").asText() + ", a shortcut to a folder, without a valid target";
            }
        }
        return null;
    }

    private static boolean validId(JsonNode id) {
        return id.isTextual() && GoogleDriveSource.DRIVE_ID.matcher(id.asText()).matches();
    }

    /**
     * {@code changes.getStartPageToken} for the Shared Drive: where the change feed
     * starts. Taken before a full listing, so nothing that changes while the
     * listing runs is missed.
     */
    String getStartPageToken(String driveId) throws SourceException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("driveId", driveId);
        query.put("supportsAllDrives", "true");
        query.put("fields", "startPageToken");
        JsonNode answer = json(call(BASE + "/changes/startPageToken?" + queryString(query), MAX_JSON_BYTES,
                DriveQuota.LIST_UNITS));
        String token = answer.path("startPageToken").asText(null);
        if (token == null || token.isBlank()) {
            throw new SourceException(new SourceError.Rejected("Google Drive returned no start page token"));
        }
        return token;
    }

    /**
     * One page of {@code changes.list} for the Shared Drive, removals included.
     *
     * @throws SourceException
     *             {@link SourceError.CursorInvalid} when Drive refuses the page
     *             token itself — expired, or not one of this drive's — so the
     *             caller lists in full from a new start token; otherwise as Drive
     *             answered
     */
    ChangePage listChanges(String driveId, String pageToken) throws SourceException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("pageToken", pageToken);
        query.put("driveId", driveId);
        query.put("includeItemsFromAllDrives", "true");
        query.put("supportsAllDrives", "true");
        query.put("includeRemoved", "true");
        query.put("pageSize", "1000");
        query.put("fields", CHANGE_FIELDS);
        JsonNode page;
        try {
            page = json(call(BASE + "/changes?" + queryString(query), MAX_JSON_BYTES, DriveQuota.LIST_UNITS));
        } catch (DriveApiException e) {
            int status = e.status();
            if (e.error().kind() != SourceError.Kind.THROTTLED && e.error().kind() != SourceError.Kind.AUTH
                    && (status == 400 || status == 404 || status == 410)) {
                // The token is the only caller input on this request, so a client error
                // means Drive no longer accepts it. Listing in full is the safe answer.
                throw new SourceException(new SourceError.CursorInvalid(e.error().reason()), e);
            }
            throw e;
        }
        List<Change> changes = new ArrayList<>();
        for (JsonNode change : page.path("changes")) {
            JsonNode file = change.path("file");
            changes.add(new Change(change.path("changeType").asText("file"), change.path("fileId").asText(null),
                    change.path("removed").asBoolean(false),
                    file.isObject() ? DriveFile.of(file) : null));
        }
        String next = page.path("nextPageToken").asText(null);
        String newStart = page.path("newStartPageToken").asText(null);
        return new ChangePage(changes, next == null || next.isBlank() ? null : next,
                newStart == null || newStart.isBlank() ? null : newStart);
    }

    /** {@code files.export}: a Google-native file in another format. */
    DriveResponse export(String fileId, String mimeType, long maxBytes) throws SourceException {
        return call(BASE + "/files/" + fileId + "/export?mimeType=" + encode(mimeType), maxBytes,
                DriveQuota.DOWNLOAD_UNITS);
    }

    /** {@code files.get?alt=media}: a stored file's bytes. */
    DriveResponse download(String fileId, long maxBytes) throws SourceException {
        return call(BASE + "/files/" + fileId + "?alt=media&supportsAllDrives=true", maxBytes,
                DriveQuota.DOWNLOAD_UNITS);
    }

    /**
     * One request, authorised for its own URL and retried while Drive says to wait.
     *
     * @return a 2xx answer, or one whose body was over the cap
     * @throws DriveApiException
     *             every other answer, classified
     */
    private DriveResponse call(String url, long maxBytes, int units) throws SourceException {
        URI uri = URI.create(url);
        if (!clock.get().isBefore(deadline)) {
            // No budget left to start a request in: a run past its deadline only
            // waits for the answer.
            throw new SourceException(new SourceError.Transient("The run's time budget is spent; the Google Drive "
                    + "API was not called"));
        }
        awaitCooldown();
        boolean renewed = false;
        int attempt = 0;
        while (true) {
            pace(units);
            SourceException failure;
            try {
                // Resolved per request: the allowlist is checked against this URL, and
                // the grant cache decides whether the token needs renewing.
                ResolvedCredential credential = context.credentials().resolve(connection, uri);
                if (!clock.get().isBefore(deadline)) {
                    // Resolving may have refreshed a token and taken the rest of the
                    // budget: a request started now would run on the transport's own
                    // timeout, past the run's.
                    throw new SourceException(new SourceError.Transient("The run's time budget was spent while "
                            + "authorising; the Google Drive API was not called"));
                }
                chargeDaily(units);
                requests++;
                DriveResponse response = transport.get(uri, credential, maxBytes);
                if (response.tooLarge() || (response.status() >= 200 && response.status() < 300)) {
                    return response;
                }
                if (response.status() == 401 && !renewed && context.credentials().rejected(connection, credential)) {
                    // The stored token was refused before it expired; once more with a new
                    // one. A second 401 is the account's. It counts as no attempt: those are
                    // for answers that may pass by waiting.
                    renewed = true;
                    continue;
                }
                failure = classify(response, clock.get());
            } catch (SourceException e) {
                if (e.error() instanceof SourceError.BudgetSpent) {
                    // Nothing was sent: not a throttle Drive asked for, so no cooldown is
                    // shared and nothing is retried.
                    throw e;
                }
                failure = e;
            }
            // Retry-After counts from the answer, not from after the waiting it caused.
            Instant arrived = clock.get();
            SourceError error = failure.error();
            if (error.kind() == SourceError.Kind.THROTTLED) {
                // Shared at once, whether this call then waits or gives up: every other
                // run on this connection, on any node, stops asking until then.
                // Capped: a hint too large to add to the clock would throw.
                Duration shared = error.retryAfter().filter(hint -> !hint.isNegative() && !hint.isZero())
                        .orElse(DriveQuota.DEFAULT_COOLDOWN);
                quota.recordThrottle(connection,
                        clock.get().plus(shared.compareTo(MAX_SHARED_COOLDOWN) > 0 ? MAX_SHARED_COOLDOWN : shared));
            }
            boolean retryable = error.kind() == SourceError.Kind.THROTTLED
                    || error.kind() == SourceError.Kind.TRANSIENT;
            if (!retryable || attempt >= MAX_RETRIES) {
                throw givingUp(failure, arrived);
            }
            Duration hinted = error.retryAfter().filter(hint -> !hint.isNegative()).orElse(null);
            if (hinted != null && hinted.compareTo(MAX_BACKOFF) > 0) {
                // The provider asked for longer than this run will wait: retrying
                // sooner only hears the same answer.
                throw givingUp(failure, arrived);
            }
            Duration wait = backoff(error, attempt);
            if (clock.get().plus(wait).isAfter(deadline)) {
                // Waiting would outlive the run; the next run starts fresh.
                throw givingUp(failure, arrived);
            }
            try {
                sleeper.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // Records the Retry-After hint, so the run's next request does not start
                // inside it.
                throw givingUp(failure, arrived);
            }
            if (!clock.get().isBefore(deadline)) {
                // The sleep overran: no budget is left for another request.
                throw givingUp(failure, arrived);
            }
            attempt++;
        }
    }

    /**
     * Waits out a cooldown an earlier request of the run was given, as a retry
     * would: only as long as a retry may wait, and never past the deadline. A
     * longer cooldown fails the request unsent, as throttled — discovery then stops
     * with partial coverage, and a fetch is recorded as unreachable.
     */
    private void awaitCooldown() throws SourceException {
        Instant until = cooldown.until();
        Instant now = clock.get();
        if (until == null || !until.isAfter(now)) {
            return;
        }
        Duration remaining = Duration.between(now, until);
        if (remaining.compareTo(MAX_BACKOFF) > 0 || until.isAfter(deadline)) {
            throw new SourceException(new SourceError.Throttled("Google Drive asked this run to wait until " + until
                    + "; the request was not sent", remaining));
        }
        try {
            sleeper.sleep(remaining);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SourceException(new SourceError.Transient("Interrupted while waiting on Google Drive's rate "
                    + "limit"), e);
        }
        if (!clock.get().isBefore(deadline)) {
            throw new SourceException(new SourceError.Transient("The run's time budget was spent waiting on Google "
                    + "Drive's rate limit; the Google Drive API was not called"));
        }
    }

    /**
     * The failure a request ends with, after it records a {@code Retry-After} it
     * could not wait out, so the run's next request does not start inside it.
     */
    private SourceException givingUp(SourceException failure, Instant arrived) {
        SourceError error = failure.error();
        if (error.kind() == SourceError.Kind.THROTTLED || error.kind() == SourceError.Kind.TRANSIENT) {
            error.retryAfter().filter(hint -> !hint.isNegative() && !hint.isZero()).ifPresent(hint -> {
                Instant now = arrived;
                // The cooldown is shared by the whole run, so it is capped at the run's own
                // deadline, not at this request's shorter window: the window limits how long
                // this request waits, not how long Drive asked the run to stay away. A hint
                // beyond the cap holds requests back to it; adding an unbounded one to the
                // clock would throw.
                Instant cap = context.deadline() != null && context.deadline().isAfter(deadline)
                        ? context.deadline()
                        : deadline;
                Instant until = hint.compareTo(Duration.between(now, cap)) >= 0 ? cap : now.plus(hint);
                cooldown.extend(until);
            });
        }
        return failure;
    }

    /**
     * Waits until a call costing {@code units} may go: past any shared cooldown of
     * this connection, and until the unit budget can pay for it. A wait that would
     * outlive the run is not started; the call fails as throttled instead, which
     * the drain defers rather than counting as a failure.
     */
    private void pace(int units) throws SourceException {
        Optional<Instant> cooling = quota.cooldownUntil(connection);
        if (cooling.isPresent()) {
            waitWithinDeadline(Duration.between(clock.get(), cooling.get()),
                    "Google Drive is refusing this connection's calls until " + cooling.get());
        }
        for (;;) {
            Duration wait = quota.reserve(connection, units, clock.get());
            if (wait.isZero() || wait.isNegative()) {
                break;
            }
            waitWithinDeadline(wait, "this connection's Google Drive quota units are spent for the minute");
        }
    }

    /**
     * Takes {@code units} from the source's own daily ceiling, kept for the whole
     * cluster. Not a throttle to wait out: when it is spent, nothing more goes
     * today. Asked only for a request about to be sent — Drive counts one whether
     * or not it succeeds, and one that never leaves costs nothing.
     */
    private void chargeDaily(int units) throws SourceException {
        Optional<Duration> spent = quota.chargeDaily(context, units, clock.get());
        if (spent.isPresent()) {
            throw new SourceException(new SourceError.BudgetSpent("the source's daily Google Drive budget "
                    + "(googleDrive.maxQuotaUnitsPerDay, " + context.source().getGoogleDrive().getMaxQuotaUnitsPerDay()
                    + " units) is spent" + (units == DriveQuota.DOWNLOAD_UNITS
                            ? " but for the share kept for listing"
                            : ""),
                    spent.get()));
        }
    }

    private void waitWithinDeadline(Duration wait, String reason) throws SourceException {
        if (wait.isNegative() || wait.isZero()) {
            return;
        }
        if (clock.get().plus(wait).isAfter(deadline)) {
            throw new SourceException(new SourceError.Throttled(reason, wait));
        }
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SourceException(new SourceError.Throttled(reason, wait));
        }
    }

    private static Duration backoff(SourceError error, int attempt) {
        Duration exponential = Duration.ofSeconds(1L << attempt);
        Duration wait = error.retryAfter().filter(hint -> !hint.isNegative()).orElse(exponential);
        return wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait;
    }

    /**
     * What a non-2xx answer means, from Drive's error {@code reason} first and the
     * status only where the reason does not decide it.
     */
    static DriveApiException classify(DriveResponse response) {
        return classify(response, Instant.now());
    }

    /**
     * {@link #classify(DriveResponse)}, reading a {@code Retry-After} date against
     * {@code now}, the run's clock.
     */
    static DriveApiException classify(DriveResponse response, Instant now) {
        int status = response.status();
        Set<String> reasons = new LinkedHashSet<>();
        String message = null;
        try {
            JsonNode error = JSON.readTree(response.body()).path("error");
            message = error.path("message").asText(null);
            for (JsonNode item : error.path("errors")) {
                String reason = item.path("reason").asText(null);
                if (reason != null && !reason.isBlank()) {
                    reasons.add(reason);
                }
            }
        } catch (IOException | RuntimeException e) {
            // Not Drive's JSON error shape — a proxy page, an empty body. The status
            // decides.
        }
        Duration retryAfter = response.header("Retry-After").map(value -> retryAfter(value, now)).orElse(null);
        String reason = describe(status, reasons, message);

        SourceError error;
        if (status == 429 || reasons.stream().anyMatch(THROTTLE_REASONS::contains)) {
            error = new SourceError.Throttled(reason, retryAfter);
        } else if (reasons.contains(EXPORT_TOO_LARGE)) {
            error = new SourceError.Permanent(reason);
        } else if (reasons.stream().anyMatch(UNREADABLE_REASONS::contains)) {
            error = new SourceError.Permanent(reason);
        } else if (status == 401 || status == 403) {
            // insufficientPermissions, forbidden, accessNotConfigured (the API is not
            // enabled for the key's project), domainPolicy, or a reason not known
            // here: in every case the credential could not look, which says nothing
            // about the file.
            error = new SourceError.Auth(reason);
        } else if (status == 404 || status == 410) {
            error = new SourceError.NotFound(reason);
        } else if (status >= 500) {
            error = new SourceError.Transient(reason, retryAfter);
        } else {
            error = new SourceError.Rejected(reason);
        }
        return new DriveApiException(error, status, reasons);
    }

    private static String describe(int status, Set<String> reasons, String message) {
        StringBuilder text = new StringBuilder("Google Drive answered ").append(status);
        if (!reasons.isEmpty()) {
            text.append(" (").append(String.join(", ", reasons)).append(')');
        }
        if (message != null && !message.isBlank()) {
            text.append(": ").append(message.strip());
        }
        return text.length() <= MAX_REASON_LENGTH ? text.toString() : text.substring(0, MAX_REASON_LENGTH) + "…";
    }

    /**
     * A {@code Retry-After} in either of its forms: seconds, or an HTTP date read
     * against the run's clock. Both then meet the same wait limit and cooldown — a
     * date two minutes ahead must hold the run back as {@code 120} does, not be
     * dropped for a one-second backoff that only hears "wait" again. A date already
     * past means now; anything unreadable is no hint.
     */
    static Duration retryAfter(String value, Instant now) {
        String text = value.trim();
        try {
            long seconds = Long.parseLong(text);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException e) {
            // Not seconds: an HTTP date, below.
        }
        try {
            Instant at = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration wait = Duration.between(now, at);
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static JsonNode json(DriveResponse response) throws SourceException {
        if (response.tooLarge()) {
            throw new SourceException(new SourceError.Rejected("A Google Drive API answer exceeded "
                    + MAX_JSON_BYTES + " bytes"));
        }
        try {
            // Strict: a second value after the first object is a malformed body, not a
            // listing that may be trusted as complete.
            JsonNode node = JSON_STRICT.readTree(response.body());
            if (node == null || !node.isObject()) {
                throw new IOException("not a JSON object");
            }
            return node;
        } catch (IOException e) {
            throw new SourceException(new SourceError.Rejected(
                    "The Google Drive API answered with something that is not JSON"), e);
        }
    }

    private static String queryString(Map<String, String> query) {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> entry : query.entrySet()) {
            if (!text.isEmpty()) {
                text.append('&');
            }
            text.append(entry.getKey()).append('=').append(encode(entry.getValue()));
        }
        return text.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** One page of a listing. */
    record Page(List<DriveFile> files, String nextPageToken, boolean incompleteSearch) {
    }

    /** One folder: its id and its name as Drive shows it. */
    record Folder(String id, String name) {
    }

    /** One page of a folder's subfolders. */
    record FolderPage(List<Folder> folders, String nextPageToken, boolean incompleteSearch) {
    }

    /**
     * One entry of the change feed.
     *
     * @param file
     *            the file as it is now; null when it was removed, or for a change
     *            to the drive itself
     */
    record Change(String changeType, String fileId, boolean removed, DriveFile file) {
    }

    /**
     * One page of the change feed: {@code nextPageToken} while there is more, and
     * {@code newStartPageToken} — where the next run starts — once there is not.
     */
    record ChangePage(List<Change> changes, String nextPageToken, String newStartPageToken) {
    }

    /**
     * A file as a listing describes it — enough to filter it, to know whether it
     * changed, and to cite it, without downloading anything. A change-feed entry
     * adds where it is now: its first parent, whether it is in the trash, and its
     * drive (null from a listing, which asks for none of them).
     */
    record DriveFile(String id, String name, String mimeType, Long size, String md5Checksum, String headRevisionId,
            Long version, String modifiedTime, String webViewLink, String author, String shortcutTargetId,
            String shortcutTargetMimeType, Boolean canListChildren, String parent, boolean trashed, String driveId) {

        DriveFile(String id, String name, String mimeType, Long size, String md5Checksum, String headRevisionId,
                Long version, String modifiedTime, String webViewLink, String author, String shortcutTargetId,
                String shortcutTargetMimeType, Boolean canListChildren) {
            this(id, name, mimeType, size, md5Checksum, headRevisionId, version, modifiedTime, webViewLink, author,
                    shortcutTargetId, shortcutTargetMimeType, canListChildren, null, false, null);
        }

        DriveFile(String id, String name, String mimeType, Long size, String md5Checksum, String headRevisionId,
                Long version, String modifiedTime, String webViewLink, String author, String shortcutTargetId,
                String shortcutTargetMimeType) {
            this(id, name, mimeType, size, md5Checksum, headRevisionId, version, modifiedTime, webViewLink, author,
                    shortcutTargetId, shortcutTargetMimeType, null);
        }

        static DriveFile of(JsonNode node) {
            JsonNode shortcut = node.path("shortcutDetails");
            JsonNode parents = node.path("parents");
            String parent = parents.isArray() && !parents.isEmpty() ? parents.get(0).asText(null) : null;
            return new DriveFile(text(node, "id"), text(node, "name"), text(node, "mimeType"),
                    number(node, "size"), text(node, "md5Checksum"), text(node, "headRevisionId"),
                    number(node, "version"), text(node, "modifiedTime"), text(node, "webViewLink"),
                    text(node.path("lastModifyingUser"), "displayName"), text(shortcut, "targetId"),
                    text(shortcut, "targetMimeType"), flag(node.path("capabilities"), "canListChildren"),
                    parent, node.path("trashed").asBoolean(false), text(node, "driveId"));
        }

        private static Boolean flag(JsonNode node, String field) {
            JsonNode value = node.path(field);
            return value.isBoolean() ? value.asBoolean() : null;
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node.path(field);
            return value.isMissingNode() || value.isNull() ? null : value.asText();
        }

        /** Drive sends int64 values as strings. */
        private static Long number(JsonNode node, String field) {
            String value = text(node, field);
            if (value == null) {
                return null;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    /** A classified Drive error answer, with the reasons it carried. */
    static final class DriveApiException extends SourceException {

        private final int status;
        private final transient Set<String> reasons;

        DriveApiException(SourceError error, int status, Set<String> reasons) {
            super(error);
            this.status = status;
            this.reasons = Set.copyOf(reasons);
        }

        int status() {
            return status;
        }

        boolean hasReason(String reason) {
            return reasons.contains(reason);
        }
    }
}
