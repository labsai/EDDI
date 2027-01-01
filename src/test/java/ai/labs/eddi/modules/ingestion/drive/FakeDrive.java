/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.modules.ingestion.IngestionBudgets;
import java.time.Instant;
import java.util.function.Supplier;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Shared Drive in memory, answering the Drive v3 calls the connector makes at
 * the {@link DriveTransport} seam. Synthetic ids and names only.
 *
 * <p>
 * It serves what Drive serves for a Shared Drive listing — the direct children
 * of one folder that are not trashed, paged — and can be told to answer any
 * request matching a URL fragment with a scripted error first.
 */
public final class FakeDrive implements DriveTransport {

    public static final String FOLDER = DriveFormat.FOLDER_MIME;
    public static final String SHORTCUT = DriveFormat.SHORTCUT_MIME;
    public static final String DOC = "application/vnd.google-apps.document";
    public static final String SHEET = "application/vnd.google-apps.spreadsheet";
    public static final String SLIDES = "application/vnd.google-apps.presentation";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PARENT = Pattern.compile("^'([^']+)' in parents and trashed = false$");
    private static final Pattern FOLDERS = Pattern.compile(
            "^'([^']+)' in parents and mimeType = 'application/vnd.google-apps.folder' and trashed = false$");

    /** One file or folder. */
    record Item(String id, String name, String mimeType, String parent, Long size, String md5, Long version,
            String shortcutTarget, String shortcutTargetMime, boolean trashed) {
    }

    final String driveId;
    final Map<String, Item> items = new LinkedHashMap<>();
    final Map<String, byte[]> contents = new LinkedHashMap<>();
    final Map<String, String> pendingEdits = new LinkedHashMap<>();
    final Map<String, Deque<DriveResponse>> scripted = new LinkedHashMap<>();
    public final List<URI> requests = new ArrayList<>();
    final List<String> authorizations = new ArrayList<>();
    public boolean driveVisible = true;
    int pageSize = 1000;

    public FakeDrive(String driveId) {
        this.driveId = driveId;
    }

    /**
     * The change feed: one entry per mutation, in order. A page token is the index
     * of the next entry to read ({@code c<n>}); each entry reports the item as it
     * is when the feed is read, as Drive's does.
     */
    final List<String> changeLog = new ArrayList<>();

    /** Tokens Drive answers as no longer valid. */
    public final Set<String> expiredTokens = new HashSet<>();

    /** Entries one change-feed page carries at most. */
    public int changePageSize = 1000;

    private void changed(String id) {
        changeLog.add(id);
    }

    /**
     * Actions run once, before the first request whose URL holds their fragment.
     */
    private final Map<String, Runnable> onFirstRequest = new LinkedHashMap<>();

    /**
     * Runs {@code action} just before the first request whose URL contains
     * {@code fragment} is answered — a change made while a listing is running.
     */
    public FakeDrive onFirstRequest(String fragment, Runnable action) {
        onFirstRequest.put(fragment, action);
        return this;
    }

    /** The token {@code changes.getStartPageToken} answers now. */
    public String currentToken() {
        return "c" + changeLog.size();
    }

    /** Changes a stored file's bytes, as an upload of a new version does. */
    public FakeDrive edit(String id, String content) {
        Item item = items.get(id);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        items.put(id, new Item(item.id(), item.name(), item.mimeType(), item.parent(), (long) bytes.length,
                "md5-" + id + "-" + changeLog.size(), item.version() + 1, item.shortcutTarget(),
                item.shortcutTargetMime(), item.trashed()));
        contents.put(id, bytes);
        changed(id);
        return this;
    }

    /** Takes an item out of the trash. */
    public FakeDrive restore(String id) {
        Item item = items.get(id);
        items.put(id, new Item(item.id(), item.name(), item.mimeType(), item.parent(), item.size(), item.md5(),
                item.version(), item.shortcutTarget(), item.shortcutTargetMime(), false));
        changed(id);
        return this;
    }

    /**
     * Whether an item, or a folder above it, is in the trash — as Drive reports it.
     */
    private boolean trashedOrBelowTrash(Item item) {
        Item current = item;
        for (int depth = 0; current != null && depth < 100; depth++) {
            if (current.trashed()) {
                return true;
            }
            current = current.parent() == null ? null : items.get(current.parent());
        }
        return false;
    }

    public FakeDrive folder(String id, String name, String parent) {
        items.put(id, new Item(id, name, FOLDER, parent, null, null, 1L, null, null, false));
        changed(id);
        return this;
    }

    public FakeDrive file(String id, String name, String mimeType, String parent, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        // The real digest, as Drive reports it: the connector records the MD5 of what
        // it downloaded, and a made-up one would never match the next listing.
        return file(id, name, mimeType, parent, bytes, GoogleDriveSourceConnector.md5Hex(bytes));
    }

    /**
     * Edits a stored file the moment it is next downloaded — after the listing
     * reported its old checksum, before the bytes are served.
     */
    public FakeDrive editOnNextDownload(String id, String content) {
        pendingEdits.put(id, content);
        return this;
    }

    /** A stored file with the real digest of {@code bytes}. */
    public FakeDrive file(String id, String name, String mimeType, String parent, byte[] bytes) {
        return file(id, name, mimeType, parent, bytes, GoogleDriveSourceConnector.md5Hex(bytes));
    }

    public FakeDrive file(String id, String name, String mimeType, String parent, byte[] bytes, String md5) {
        items.put(id, new Item(id, name, mimeType, parent, (long) bytes.length, md5, 3L, null, null, false));
        changed(id);
        contents.put(id, bytes);
        return this;
    }

    /** A Google-native file; {@code exports} maps export MIME type to content. */
    public FakeDrive nativeFile(String id, String name, String mimeType, String parent, long version,
                                Map<String, byte[]> exports) {
        items.put(id, new Item(id, name, mimeType, parent, null, null, version, null, null, false));
        changed(id);
        contents.keySet().removeIf(key -> key.startsWith(id + "|"));
        exports.forEach((mime, bytes) -> contents.put(id + "|" + mime, bytes));
        return this;
    }

    public FakeDrive shortcut(String id, String name, String parent, String target, String targetMime) {
        items.put(id, new Item(id, name, SHORTCUT, parent, null, null, 1L, target, targetMime, false));
        changed(id);
        return this;
    }

    /** Renames an item, keeping its id. */
    public FakeDrive rename(String id, String name) {
        Item item = items.get(id);
        items.put(id, new Item(item.id(), name, item.mimeType(), item.parent(), item.size(), item.md5(),
                item.version(), item.shortcutTarget(), item.shortcutTargetMime(), item.trashed()));
        changed(id);
        return this;
    }

    /** Moves an item to another folder, keeping its id. */
    public FakeDrive move(String id, String parent) {
        Item item = items.get(id);
        items.put(id, new Item(item.id(), item.name(), item.mimeType(), parent, item.size(), item.md5(),
                item.version(), item.shortcutTarget(), item.shortcutTargetMime(), item.trashed()));
        changed(id);
        return this;
    }

    /** Deletes an item outright: it is neither listed nor found. */
    public FakeDrive delete(String id) {
        items.remove(id);
        changed(id);
        return this;
    }

    /** Items Drive reports as belonging to another drive. */
    final Set<String> otherDrive = new HashSet<>();

    public FakeDrive inOtherDrive(String id) {
        otherDrive.add(id);
        changed(id);
        return this;
    }

    /** Moves an item to the trash: it stops being listed, and reads as trashed. */
    public FakeDrive trash(String id) {
        Item item = items.get(id);
        items.put(id, new Item(item.id(), item.name(), item.mimeType(), item.parent(), item.size(), item.md5(),
                item.version(), item.shortcutTarget(), item.shortcutTargetMime(), true));
        changed(id);
        return this;
    }

    /**
     * Answers the next request whose URL contains {@code fragment} with these
     * responses first.
     */
    public FakeDrive script(String fragment, DriveResponse... responses) {
        scripted.computeIfAbsent(fragment, key -> new ArrayDeque<>()).addAll(List.of(responses));
        return this;
    }

    public static DriveResponse error(int status, String reason, String message) {
        return error(status, reason, message, null);
    }

    public static DriveResponse error(int status, String reason, String message, String retryAfter) {
        ObjectNode body = JSON.createObjectNode();
        ObjectNode error = body.putObject("error");
        error.put("code", status);
        error.put("message", message);
        if (reason != null) {
            error.putArray("errors").addObject().put("domain", "global").put("reason", reason).put("message", message);
        }
        Map<String, List<String>> headers = retryAfter == null ? Map.of() : Map.of("Retry-After", List.of(retryAfter));
        return new DriveResponse(status, headers, bytes(body), false);
    }

    /**
     * Folders the account sees but cannot list: capabilities.canListChildren is
     * false.
     */
    final Set<String> unlistable = new HashSet<>();

    /** Run before each request is answered, to model a stop arriving mid-run. */
    Runnable beforeRequest = () -> {
    };

    /** Drive answers without capabilities, as if the field were not returned. */
    boolean omitCapabilities;

    public FakeDrive unlistable(String id) {
        unlistable.add(id);
        return this;
    }

    /** Folders in someone's My Drive: {@code files.get} reports no driveId. */
    final Set<String> outsideSharedDrives = new HashSet<>();

    /**
     * Folders whose parent's listing still says they can be listed, while
     * {@code files.get} — asked later — says they cannot: access taken away between
     * the two requests.
     */
    final Set<String> revokedAfterListing = new HashSet<>();

    public FakeDrive outsideSharedDrives(String id) {
        outsideSharedDrives.add(id);
        return this;
    }

    public FakeDrive revokedAfterListing(String id) {
        revokedAfterListing.add(id);
        return this;
    }

    /**
     * Folders moved to another Shared Drive after their parent was listed:
     * {@code files.get} reports that drive's id, and a listing scoped to this drive
     * finds nothing in them.
     */
    final Set<String> movedToOtherDrive = new HashSet<>();

    public FakeDrive movedToOtherDrive(String id) {
        movedToOtherDrive.add(id);
        return this;
    }

    public int countRequests(String fragment) {
        return (int) requests.stream().filter(uri -> uri.toString().contains(fragment)).count();
    }

    @Override
    public DriveResponse get(URI uri, ResolvedCredential credential, long maxBytes) throws SourceException {
        requests.add(uri);
        beforeRequest.run();
        for (var pending = onFirstRequest.entrySet().iterator(); pending.hasNext();) {
            var entry = pending.next();
            if (uri.toString().contains(entry.getKey())) {
                pending.remove();
                entry.getValue().run();
                break;
            }
        }
        authorizations.add(credential.headerValue());
        for (Map.Entry<String, Deque<DriveResponse>> entry : scripted.entrySet()) {
            if (uri.toString().contains(entry.getKey()) && !entry.getValue().isEmpty()) {
                return entry.getValue().poll();
            }
        }
        Map<String, String> query = query(uri);
        String path = uri.getRawPath();
        if (path.startsWith("/drive/v3/drives/")) {
            String id = path.substring("/drive/v3/drives/".length());
            if (!driveVisible || !id.equals(driveId)) {
                return error(404, "notFound", "Shared drive not found: " + id);
            }
            ObjectNode drive = JSON.createObjectNode().put("id", driveId).put("name", "Handbook");
            return ok(drive, maxBytes);
        }
        if (path.equals("/drive/v3/files")) {
            return list(query, maxBytes);
        }
        if (path.equals("/drive/v3/changes/startPageToken")) {
            if (!driveId.equals(query.get("driveId")) || !"true".equals(query.get("supportsAllDrives"))) {
                return error(403, "teamDriveParams", "A Shared Drive start token needs driveId and supportsAllDrives");
            }
            return ok(JSON.createObjectNode().put("startPageToken", currentToken()), maxBytes);
        }
        if (path.equals("/drive/v3/changes")) {
            return changes(query, maxBytes);
        }
        if (path.endsWith("/export")) {
            String id = path.substring("/drive/v3/files/".length(), path.length() - "/export".length());
            byte[] content = contents.get(id + "|" + query.get("mimeType"));
            if (content == null) {
                return error(400, "badRequest", "Export only supports Docs Editors files.");
            }
            return content.length > maxBytes
                    ? DriveResponse.ofTooLarge(200)
                    : new DriveResponse(200, Map.of(), content, false);
        }
        String id = path.substring("/drive/v3/files/".length());
        Item item = items.get(id);
        if (item == null) {
            return error(404, "notFound", "File not found: " + id);
        }
        if ("media".equals(query.get("alt"))) {
            String edit = pendingEdits.remove(id);
            if (edit != null) {
                file(id, item.name(), item.mimeType(), item.parent(), edit);
            }
            byte[] content = contents.get(id);
            return content.length > maxBytes
                    ? DriveResponse.ofTooLarge(200)
                    : new DriveResponse(200, Map.of(), content, false);
        }
        ObjectNode file = JSON.createObjectNode().put("id", id).put("name", item.name())
                .put("mimeType", item.mimeType()).put("trashed", item.trashed());
        if (movedToOtherDrive.contains(id)) {
            file.put("driveId", "0AotherBBB");
        } else if (otherDrive.contains(id)) {
            file.put("driveId", "0AotherDrive");
        } else if (!outsideSharedDrives.contains(id)) {
            // Drive gives a driveId to Shared Drive items only.
            file.put("driveId", driveId);
        }
        if (item.parent() != null) {
            file.putArray("parents").add(item.parent());
        }
        if (!omitCapabilities) {
            file.putObject("capabilities").put("canListChildren",
                    !unlistable.contains(id) && !revokedAfterListing.contains(id));
        }
        return ok(file, maxBytes);
    }

    private DriveResponse list(Map<String, String> query, long maxBytes) {
        if (!"drive".equals(query.get("corpora")) || !driveId.equals(query.get("driveId"))
                || !"true".equals(query.get("supportsAllDrives"))
                || !"true".equals(query.get("includeItemsFromAllDrives"))) {
            return error(400, "invalid", "A Shared Drive listing needs corpora, driveId and the all-drives flags");
        }
        String q = query.getOrDefault("q", "");
        Matcher parent = PARENT.matcher(q);
        Matcher folders = FOLDERS.matcher(q);
        boolean foldersOnly = folders.matches();
        if (!parent.matches() && !foldersOnly) {
            return error(400, "invalidQuery", "Invalid Value");
        }
        String parentId = foldersOnly ? folders.group(1) : parent.group(1);
        List<Item> children = new ArrayList<>();
        String listed = parentId;
        // Scoped to the drive: a folder in someone's My Drive lists nothing. And a
        // folder the account cannot list children of lists nothing either.
        boolean listable = !outsideSharedDrives.contains(listed) && !unlistable.contains(listed)
                && !revokedAfterListing.contains(listed) && !movedToOtherDrive.contains(listed);
        if (driveVisible && listable) {
            for (Item item : items.values()) {
                if (parentId.equals(item.parent()) && !item.trashed() && (!foldersOnly || FOLDER.equals(item.mimeType()))) {
                    children.add(item);
                }
            }
        }
        if (foldersOnly && "name".equals(query.get("orderBy"))) {
            children.sort((a, b) -> a.name().compareTo(b.name()));
        }
        int requestedPageSize = pageSize;
        if (query.containsKey("pageSize")) {
            try {
                requestedPageSize = Integer.parseInt(query.get("pageSize"));
            } catch (NumberFormatException e) {
                return error(400, "invalid", "Invalid pageSize");
            }
        }
        int effectivePageSize = Math.min(pageSize, requestedPageSize);
        int offset;
        try {
            offset = query.containsKey("pageToken") ? Integer.parseInt(query.get("pageToken").substring(1)) : 0;
        } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
            return error(400, "invalid", "Invalid pageToken");
        }
        if (offset < 0) {
            return error(400, "invalid", "Invalid pageToken");
        }
        int end = Math.min(children.size(), offset + effectivePageSize);
        ObjectNode page = JSON.createObjectNode();
        ArrayNode files = page.putArray("files");
        for (Item item : children.subList(offset, end)) {
            ObjectNode file = files.addObject().put("id", item.id()).put("name", item.name())
                    .put("mimeType", item.mimeType())
                    .put("webViewLink", "https://docs.google.com/fake/" + item.id())
                    .put("modifiedTime", "2026-11-01T10:00:00.000Z");
            if (!omitCapabilities) {
                file.putObject("capabilities").put("canListChildren", !unlistable.contains(item.id()));
            }
            file.putObject("lastModifyingUser").put("displayName", "Test Author");
            if (item.size() != null) {
                file.put("size", String.valueOf(item.size()));
            }
            if (item.md5() != null) {
                file.put("md5Checksum", item.md5());
            }
            if (item.version() != null) {
                file.put("version", String.valueOf(item.version()));
            }
            if (item.shortcutTarget() != null) {
                file.putObject("shortcutDetails").put("targetId", item.shortcutTarget())
                        .put("targetMimeType", item.shortcutTargetMime());
            }
        }
        if (end < children.size()) {
            page.put("nextPageToken", "p" + end);
        }
        return ok(page, maxBytes);
    }

    private DriveResponse changes(Map<String, String> query, long maxBytes) {
        if (!driveId.equals(query.get("driveId")) || !"true".equals(query.get("supportsAllDrives"))
                || !"true".equals(query.get("includeItemsFromAllDrives"))
                || !"true".equals(query.get("includeRemoved"))) {
            return error(403, "teamDriveParams", "A Shared Drive change feed needs driveId, the all-drives flags "
                    + "and includeRemoved");
        }
        String token = query.get("pageToken");
        if (token == null || expiredTokens.contains(token) || !token.startsWith("c")) {
            return error(400, "invalid", "Invalid Value");
        }
        int offset;
        try {
            offset = Integer.parseInt(token.substring(1));
        } catch (NumberFormatException e) {
            return error(400, "invalid", "Invalid Value");
        }
        if (offset < 0 || offset > changeLog.size()) {
            return error(400, "invalid", "Invalid Value");
        }
        int size = changePageSize;
        if (query.containsKey("pageSize")) {
            try {
                size = Math.min(changePageSize, Integer.parseInt(query.get("pageSize")));
            } catch (NumberFormatException e) {
                return error(400, "invalid", "Invalid pageSize");
            }
        }
        int end = Math.min(changeLog.size(), offset + size);
        ObjectNode page = JSON.createObjectNode();
        ArrayNode changes = page.putArray("changes");
        for (String id : changeLog.subList(offset, end)) {
            ObjectNode change = changes.addObject().put("changeType", "file").put("fileId", id);
            Item item = items.get(id);
            if (item == null) {
                change.put("removed", true);
                continue;
            }
            change.put("removed", false);
            ObjectNode file = change.putObject("file").put("id", item.id()).put("name", item.name())
                    .put("mimeType", item.mimeType())
                    .put("webViewLink", "https://docs.google.com/fake/" + item.id())
                    .put("modifiedTime", "2026-11-01T10:00:00.000Z")
                    .put("trashed", trashedOrBelowTrash(item))
                    .put("driveId", otherDrive.contains(id) ? "0AotherDrive" : driveId);
            file.putObject("lastModifyingUser").put("displayName", "Test Author");
            file.putObject("capabilities").put("canListChildren", !unlistable.contains(item.id()));
            if (item.parent() != null) {
                file.putArray("parents").add(item.parent());
            }
            if (item.size() != null) {
                file.put("size", String.valueOf(item.size()));
            }
            if (item.md5() != null) {
                file.put("md5Checksum", item.md5());
            }
            if (item.version() != null) {
                file.put("version", String.valueOf(item.version()));
            }
            if (item.shortcutTarget() != null) {
                file.putObject("shortcutDetails").put("targetId", item.shortcutTarget())
                        .put("targetMimeType", item.shortcutTargetMime());
            }
        }
        if (end < changeLog.size()) {
            page.put("nextPageToken", "c" + end);
        } else {
            page.put("newStartPageToken", "c" + end);
        }
        return ok(page, maxBytes);
    }

    private static DriveResponse ok(ObjectNode body, long maxBytes) {
        byte[] bytes = bytes(body);
        return bytes.length > maxBytes ? DriveResponse.ofTooLarge(200) : new DriveResponse(200, Map.of(), bytes, false);
    }

    private static byte[] bytes(ObjectNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> query(URI uri) {
        Map<String, String> query = new LinkedHashMap<>();
        String raw = uri.getRawQuery();
        if (raw == null) {
            return query;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            query.put(key, value);
        }
        return query;
    }

    /**
     * Gives {@code connector} the daily unit ledger a deployment would, so a test
     * outside this package meets a source's {@code maxQuotaUnitsPerDay}, on the
     * test's own clock.
     */
    public static void keepDailyUnits(GoogleDriveSourceConnector connector, IngestionBudgets budgets,
                                      Supplier<Instant> clock) {
        connector.clock = clock;
        DriveQuota quota = DriveQuota.unlimited();
        quota.budgets = budgets;
        connector.quota = quota;
    }
}
