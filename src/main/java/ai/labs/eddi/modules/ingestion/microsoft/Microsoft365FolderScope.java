/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.microsoft;

import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.IngestionSource.Microsoft365FilesSource;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.drive.DriveRetrievalScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The folders one run of a SharePoint or OneDrive source reads, and those it
 * must not.
 *
 * <p>
 * A configured path is resolved to a folder id once, the id is recorded in the
 * source's ingestion state, and later runs read by that id: a renamed or moved
 * folder stays in scope, and stays excluded. SharePoint does not allow two
 * folders of one name side by side, so a path never matches more than one.
 *
 * <h2>Failing rather than shrinking</h2>
 * <p>
 * A folder to read that cannot be found fails the run: read as "nothing there",
 * a typo or a deleted folder would let a complete listing remove its documents.
 * A folder to exclude that was never found fails it too, since a mistyped
 * exclusion would index what was meant to stay out. One that was found before
 * and is gone stays excluded by its id, with a warning.
 */
final class Microsoft365FolderScope {

    /** Folders above any folder; a deeper chain is refused. */
    static final int MAX_ANCESTRY = 64;

    private static final String ITEM_FIELDS = "?$select=id,name,folder,root,parentReference";

    /** One Graph GET. */
    @FunctionalInterface
    interface Graph {
        JsonNode get(String operation, String path) throws SourceException;
    }

    /**
     * A folder to list, with the ids of the folders from the library's root down to
     * and including it ({@code /a/b/}; {@code /} for the root itself).
     */
    record Root(String id, String chain, String label) {
    }

    private final Graph graph;
    private final Microsoft365FilesSource config;
    private final String driveId;
    private final Map<String, String> recorded;
    private final Map<String, String> resolved = new LinkedHashMap<>();
    private final Map<String, JsonNode> items = new HashMap<>();
    private final Set<String> excluded = new LinkedHashSet<>();
    private final List<Root> roots = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    private Microsoft365FolderScope(Graph graph, Microsoft365FilesSource config, String driveId, Map<String, String> recorded) {
        this.graph = graph;
        this.config = config;
        this.driveId = driveId;
        this.recorded = recorded;
    }

    /**
     * Resolves a source's folders.
     *
     * @param recordedState
     *            what an earlier run recorded, from {@link #recordedState()}, or
     *            null
     */
    static Microsoft365FolderScope resolve(Graph graph, Microsoft365FilesSource config, String driveId, String recordedState)
            throws SourceException {
        var scope = new Microsoft365FolderScope(graph, config, driveId, DriveRetrievalScope.recordedFolders(recordedState));
        for (DriveFolder folder : config.getExcludeFolders()) {
            scope.excluded.add(scope.excludedId(folder));
        }
        scope.resolveRoots();
        return scope;
    }

    List<Root> roots() {
        return List.copyOf(roots);
    }

    Set<String> excluded() {
        return Set.copyOf(excluded);
    }

    List<String> warnings() {
        return List.copyOf(warnings);
    }

    /**
     * What to record for the next run, or null when it is what is already recorded.
     */
    String recordedState() {
        if (resolved.equals(recorded)) {
            return null;
        }
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        ObjectNode paths = node.putObject("paths");
        resolved.forEach(paths::put);
        return node.toString();
    }

    /**
     * What this scope reads, by folder id: renaming a folder does not change it.
     */
    String signature() {
        return signature("drive=" + driveId + "\nsubfolders=" + config.isIncludeSubfolders() + "\nroots="
                + String.join(",", new TreeSet<>(roots.stream().map(Root::id).toList())) + "\nexcluded="
                + String.join(",", new TreeSet<>(excluded)));
    }

    /** The signature of a library read whole. */
    static String wholeLibrarySignature(String driveId) {
        return signature("drive=" + driveId + "\nwhole");
    }

    private static String signature(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return "m365-scope:" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private void resolveRoots() throws SourceException {
        if (config.getFolders().isEmpty()) {
            JsonNode root = item("/drives/" + driveId + "/root" + ITEM_FIELDS);
            if (excluded.contains(root.path("id").asText())) {
                throw rejected("microsoft365Files.excludeFolders names the library's root, which excludes everything");
            }
            roots.add(new Root(root.path("id").asText(), "/", "the library's root"));
            return;
        }
        // The root is in no chain, so an exclusion naming it by id would miss every
        // folder named below it: asked for only when something is excluded.
        if (!excluded.isEmpty()) {
            String rootId = item("/drives/" + driveId + "/root" + ITEM_FIELDS).path("id").asText();
            if (excluded.contains(rootId)) {
                throw rejected("microsoft365Files.excludeFolders names the library's root, which excludes everything");
            }
        }
        for (DriveFolder folder : config.getFolders()) {
            JsonNode item = includedFolder(folder);
            String id = item.path("id").asText();
            List<String> chain = ancestry(item);
            if (excluded.contains(id) || chain.stream().anyMatch(excluded::contains)) {
                warnings.add(describe(folder) + " lies inside microsoft365Files.excludeFolders and is not read");
                continue;
            }
            if (chain.isEmpty()) {
                // Retrieval cannot ask Graph which id the root has, so it is recorded.
                resolved.put(DriveRetrievalScope.RECORDED_ROOT, id);
            }
            roots.add(new Root(id, chain.isEmpty() ? "/" : "/" + String.join("/", chain) + "/", describe(folder)));
        }
        if (roots.isEmpty()) {
            throw rejected("Every folder microsoft365Files.folders names lies inside microsoft365Files.excludeFolders, so "
                    + "the source would read nothing, and a complete listing of nothing would remove every document it "
                    + "ingested. Remove the exclusion or the folders.");
        }
    }

    private JsonNode includedFolder(DriveFolder folder) throws SourceException {
        if (hasId(folder)) {
            JsonNode item = byId(folder.getId());
            if (item == null) {
                throw new SourceException(new SourceError.NotFound("microsoft365Files.folders names the folder "
                        + folder.getId() + ", which is not in this library or is in the recycle bin"));
            }
            return requireFolder(item, describe(folder));
        }
        String key = DriveRetrievalScope.recordedKey(folder, true);
        String recordedId = recorded.get(key);
        JsonNode item = recordedId == null ? null : byId(recordedId);
        if (item == null) {
            item = byPath(folder);
            if (item == null) {
                throw new SourceException(new SourceError.NotFound("microsoft365Files.folders names " + describe(folder)
                        + ", and the library has no such folder"
                        + (recordedId == null ? "" : " any more. Restore it, or remove it from the source")));
            }
            if (recordedId != null) {
                warnings.add("the folder " + describe(folder) + " was replaced: it is now " + item.path("id").asText());
            }
        }
        requireFolder(item, describe(folder));
        resolved.put(key, item.path("id").asText());
        return item;
    }

    private String excludedId(DriveFolder folder) throws SourceException {
        // An id is recorded too, once seen: from then on its absence is a deleted
        // folder, not a typo.
        String key = hasId(folder) ? "exclude-id:" + folder.getId() : DriveRetrievalScope.recordedKey(folder, false);
        String recordedId = recorded.get(key);
        JsonNode item = hasId(folder) ? byId(folder.getId()) : recordedId == null ? null : byId(recordedId);
        if (item == null && !hasId(folder)) {
            item = byPath(folder);
        }
        if (item == null) {
            if (recordedId == null) {
                throw rejected("microsoft365Files.excludeFolders names " + describe(folder)
                        + ", and the library has no such folder");
            }
            warnings.add("the excluded folder " + describe(folder) + " is gone from the library; it stays excluded");
            resolved.put(key, recordedId);
            return recordedId;
        }
        requireFolder(item, describe(folder));
        String id = item.path("id").asText();
        resolved.put(key, id);
        return id;
    }

    /**
     * The ids from the library's top level down to and including a folder; empty
     * for the root.
     */
    private List<String> ancestry(JsonNode folder) throws SourceException {
        List<String> chain = new ArrayList<>();
        JsonNode current = folder;
        while (!current.has("root")) {
            if (chain.size() >= MAX_ANCESTRY) {
                throw rejected("A folder of microsoft365Files.folders lies more than " + MAX_ANCESTRY + " folders deep");
            }
            chain.addFirst(current.path("id").asText());
            String parent = current.path("parentReference").path("id").asText(null);
            JsonNode above = parent == null || parent.isBlank() ? null : byId(parent);
            if (above == null) {
                // Whether an excluded folder sits above is then unknown.
                throw new SourceException(new SourceError.Transient("The folders above '" + folder.path("name").asText()
                        + "' could not be read up to the library's root"));
            }
            current = above;
        }
        return chain;
    }

    /** The item, or null when the library has none with this id. */
    private JsonNode byId(String id) throws SourceException {
        JsonNode known = items.get(id);
        return known != null ? known : itemOrNull("/drives/" + driveId + "/items/" + Microsoft365FilesSourceConnector.id(id) + ITEM_FIELDS);
    }

    private JsonNode byPath(DriveFolder folder) throws SourceException {
        StringBuilder path = new StringBuilder("/drives/").append(driveId).append("/root:");
        for (String segment : DriveFolder.segmentsOf(folder.getPath())) {
            path.append('/').append(GraphClient.segment(segment));
        }
        return itemOrNull(path.append(ITEM_FIELDS).toString());
    }

    private JsonNode itemOrNull(String path) throws SourceException {
        try {
            return item(path);
        } catch (SourceException e) {
            if (e.error().kind() == SourceError.Kind.NOT_FOUND) {
                return null;
            }
            throw e;
        }
    }

    private JsonNode item(String path) throws SourceException {
        JsonNode item = graph.get("sharepoint.folder", path);
        // Checked here because the id goes into later paths and into every chain.
        items.put(Microsoft365FilesSourceConnector.id(item.path("id").asText(null)), item);
        return item;
    }

    private static JsonNode requireFolder(JsonNode item, String name) throws SourceException {
        if (!item.has("folder") && !item.has("root")) {
            throw rejected(name + " is not a folder");
        }
        return item;
    }

    private static boolean hasId(DriveFolder folder) {
        return folder.getId() != null && !folder.getId().isBlank();
    }

    private static String describe(DriveFolder folder) {
        if (hasId(folder)) {
            return "folder " + Objects.requireNonNullElse(folder.getLabel(), folder.getId());
        }
        return "'" + folder.normalizedPath() + "'";
    }

    private static SourceException rejected(String reason) {
        return new SourceException(new SourceError.Rejected(reason));
    }
}
