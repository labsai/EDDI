/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.Microsoft365FilesSource;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A Google Drive or SharePoint source's folder scope as retrieval applies it:
 * which chunks of the source may be returned, judged by the folder chain each
 * chunk carries.
 *
 * <p>
 * Built from the source's <em>current</em> configuration and the folder ids its
 * paths were last resolved to, so a folder taken out of the scope or excluded
 * stops answering at once — not only after the next complete listing has
 * removed its vectors. A listing that never completes (throttled, over its time
 * budget) would otherwise leave them retrievable for good.
 *
 * <p>
 * What it cannot judge, it keeps: a chunk written before chains were recorded,
 * and a configured path no run has resolved yet. The next complete listing
 * settles both. A root path that is not resolved yet lifts the root restriction
 * (exclusions still apply), rather than hide every chunk of a source whose
 * scope was just narrowed to it.
 *
 * @param driveId
 *            the Shared Drive (or {@link #LIBRARY_ROOT}), the folder of a file
 *            at its top level
 * @param roots
 *            folder ids a chunk must lie under, or null for no restriction
 * @param excluded
 *            folder ids a chunk must not lie under
 * @param parents
 *            when subfolders are not read: the folder ids a chunk's own folder
 *            must be; null when subfolders are read
 */
public record DriveRetrievalScope(String driveId, Set<String> roots, Set<String> excluded, Set<String> parents) {

    /** Stands for a SharePoint library's root folder. */
    static final String LIBRARY_ROOT = "root";

    /** The recorded key of a library root that the configuration names by id. */
    public static final String RECORDED_ROOT = "library-root";

    /** A marker no chain can hold: a scope with it admits no chunk at all. */
    private static final String NOTHING = "/nothing/";

    /**
     * The scope of a source whose restriction cannot be told: it admits nothing.
     */
    public static DriveRetrievalScope nothing() {
        return new DriveRetrievalScope(NOTHING, Set.of(), Set.of(), null);
    }

    /**
     * The scope of a source.
     *
     * @param recordedState
     *            what its runs recorded (the ingestion state's resolved scope), or
     *            null
     */
    public static DriveRetrievalScope of(GoogleDriveSource drive, String recordedState) {
        return of(drive.getSharedDriveId(), drive.includedFolders(), drive.getExcludeFolders(), drive.isIncludeSubfolders(), recordedState);
    }

    /**
     * The scope of a SharePoint or OneDrive source, whose chunks carry the same
     * kind of chain. The library's root is in no chain, so {@value #LIBRARY_ROOT}
     * stands for it.
     * <p>
     * It never widens on what is not known, unlike a Drive scope. Every run of a
     * scoped source records the root, so without it nothing has been resolved since
     * the ingestion state began (a new scope, a purged state), and a scope with a
     * path or an exclusion admits nothing. An exclusion by a path not resolved yet
     * admits nothing either, a folder to read by such a path adds nothing, and
     * excluding the root excludes everything.
     */
    public static DriveRetrievalScope of(Microsoft365FilesSource files, String recordedState) {
        Map<String, String> recorded = DriveScope.recordedPaths(recordedState);
        String rootId = recorded.get(RECORDED_ROOT);
        List<DriveFolder> included = files.getFolders().stream().filter(folder -> resolved(folder, true, recorded)).toList();
        // Without the root's id an exclusion cannot be checked against it, and a path
        // says nothing yet. Folders to read by id apply as they are written.
        boolean rootNeeded = !files.getExcludeFolders().isEmpty()
                || files.getFolders().stream().anyMatch(folder -> folder.getPath() != null);
        if (rootId == null && rootNeeded || !files.getExcludeFolders().stream().allMatch(folder -> resolved(folder, false, recorded))
                || included.isEmpty() && !files.getFolders().isEmpty()) {
            return nothing();
        }
        DriveRetrievalScope scope = of(LIBRARY_ROOT, included, files.getExcludeFolders(), files.isIncludeSubfolders(), recordedState);
        if (rootId == null) {
            return scope;
        }
        return scope.excluded().contains(rootId) ? nothing() : scope.withRootNamed(rootId);
    }

    private static boolean resolved(DriveFolder folder, boolean include, Map<String, String> recorded) {
        return folder.getId() != null && !folder.getId().isBlank()
                || folder.getPath() != null && recorded.containsKey(recordedKey(folder, include));
    }

    /**
     * A configuration that names the library's root by its id means the same folder
     * as {@value #LIBRARY_ROOT}, which is what stands for it here.
     */
    private DriveRetrievalScope withRootNamed(String rootId) {
        return new DriveRetrievalScope(driveId, renamed(roots, rootId), excluded, renamed(parents, rootId));
    }

    private Set<String> renamed(Set<String> ids, String rootId) {
        if (ids == null || !ids.contains(rootId)) {
            return ids;
        }
        Set<String> renamed = new LinkedHashSet<>(ids);
        renamed.remove(rootId);
        renamed.add(driveId);
        return Set.copyOf(renamed);
    }

    /**
     * The key a configured path's folder id is recorded under in the source's
     * resolved scope.
     */
    public static String recordedKey(DriveFolder folder, boolean include) {
        return (include ? DriveScope.INCLUDE : DriveScope.EXCLUDE) + DriveScope.nfc(safePath(folder));
    }

    /** The folder ids a source's runs recorded, by {@link #recordedKey}. */
    public static Map<String, String> recordedFolders(String recordedState) {
        return DriveScope.recordedPaths(recordedState);
    }

    private static DriveRetrievalScope of(String rootId, List<DriveFolder> included, List<DriveFolder> excludedFolders,
                                          boolean includeSubfolders, String recordedState) {
        Map<String, String> recorded = DriveScope.recordedPaths(recordedState);
        Set<String> excluded = new LinkedHashSet<>();
        for (DriveFolder folder : excludedFolders) {
            if (folder.getId() != null && !folder.getId().isBlank()) {
                excluded.add(folder.getId());
            } else if (folder.getPath() != null) {
                String id = recorded.get(recordedKey(folder, false));
                if (id != null) {
                    excluded.add(id);
                }
            }
        }
        Set<String> roots = null;
        if (!included.isEmpty()) {
            roots = new LinkedHashSet<>();
            for (DriveFolder folder : included) {
                if (folder.getId() != null && !folder.getId().isBlank()) {
                    roots.add(folder.getId());
                    continue;
                }
                String id = folder.getPath() == null
                        ? null
                        : recorded.get(recordedKey(folder, true));
                if (id == null) {
                    roots = null;
                    break;
                }
                roots.add(id);
            }
        }
        Set<String> parents = null;
        if (!includeSubfolders) {
            parents = roots == null && included.isEmpty()
                    ? Set.of(rootId)
                    : roots;
        }
        return new DriveRetrievalScope(rootId, roots == null ? null : Set.copyOf(roots),
                Set.copyOf(excluded), parents == null ? null : Set.copyOf(parents));
    }

    /** Whether this scope restricts anything at all. */
    public boolean restricts() {
        return roots != null || !excluded.isEmpty() || parents != null;
    }

    /**
     * Whether a chunk with this folder chain may be returned.
     *
     * @param chain
     *            the chunk's {@code folderIds}, {@code /a/b/}; null for a chunk
     *            written before chains were recorded, which is kept
     */
    public boolean admits(String chain) {
        if (NOTHING.equals(driveId)) {
            return false;
        }
        if (chain == null || !chain.startsWith("/")) {
            return true;
        }
        String last = null;
        // The Shared Drive itself as a root admits everything under it: no chain
        // lists the drive, so it is the implicit ancestor of every chunk.
        boolean underRoot = roots == null || roots.contains(driveId);
        for (String id : chain.split("/")) {
            if (id.isEmpty()) {
                continue;
            }
            if (excluded.contains(id)) {
                return false;
            }
            if (!underRoot && roots != null && roots.contains(id)) {
                underRoot = true;
            }
            last = id;
        }
        if (!underRoot) {
            return false;
        }
        // A top-level file's chain is "/": its folder is the drive's root.
        return parents == null || parents.contains(last == null ? driveId : last);
    }

    private static String safePath(DriveFolder folder) {
        try {
            return folder.normalizedPath();
        } catch (IllegalArgumentException e) {
            return folder.getPath();
        }
    }
}
