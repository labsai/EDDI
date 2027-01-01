/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.drive;

import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext.FolderMember;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.drive.DriveApi.Change;
import ai.labs.eddi.modules.ingestion.drive.DriveApi.ChangePage;
import ai.labs.eddi.modules.ingestion.drive.DriveApi.DriveFile;
import ai.labs.eddi.modules.ingestion.drive.GoogleDriveSourceConnector.Folder;
import ai.labs.eddi.modules.ingestion.drive.GoogleDriveSourceConnector.Listing;
import ai.labs.eddi.modules.ingestion.drive.GoogleDriveSourceConnector.Walk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a Google Drive source's change feed ({@code changes.list}) from its
 * cursor and turns each entry into work for the framework: an upsert for a file
 * that is in scope and readable, a deletion for one that is gone or has left
 * the scope.
 *
 * <h2>Decided entry by entry, committed page by page</h2>
 * <p>
 * Each entry is decided in full — its place in the drive looked up — before its
 * work is handed over, and the cursor moves past a page only once every entry
 * of it was handed over or set aside. A lookup that fails for a passing reason
 * (a 5xx, a throttle, the run's time budget) abandons the page: the cursor
 * stays, and the next run reads the page again — what was already handed over
 * reflects the drive as it is and is queued idempotently. A lookup that would
 * fail the same way on every run sets only that entry aside and owes a full
 * listing, so one bad entry can neither stall the feed nor delete anything. A
 * page's work is buffered and handed over in bounded batches, never all of a
 * huge folder at once.
 *
 * <h2>In scope or not: the retrieval predicate</h2>
 * <p>
 * Whether a file is in scope is decided on its folder chain by
 * {@link DriveRetrievalScope#admits} — exactly what retrieval applies — so an
 * excluded subtree is excluded here as it is at query time. The chain is the
 * one the document was last listed under while the file stays in the same
 * folder, and its real ancestry once it moves.
 *
 * <h2>Folders</h2>
 * <p>
 * Drive reports a moved, trashed or removed folder, not the files below it. The
 * documents recorded under the folder are therefore looked up by their folder
 * chain and decided one by one: those whose new chain is out of scope (or whose
 * folder is gone) are deleted. A folder that enters the scope, moves within it,
 * or comes back while deletions of its documents are still queued is listed —
 * its subtree only — so what it holds is queued with the right chain and the
 * deletions are replaced. A rename in place lists nothing.
 *
 * <h2>Shortcuts</h2>
 * <p>
 * A folder the listing reached through a shortcut lies in the scope only by the
 * path the listing took, which the feed cannot see. The listing records the
 * shortcut targets it followed ({@link FeedCursor#shortcutTargets()}); any
 * entry whose chain passes through one, a target itself, or a folder above a
 * target is not decided by the feed: it owes a full listing.
 */
final class DriveChangeFeed {

    /** Documents read per page when looking up a folder's documents. */
    static final int MEMBER_PAGE = 1_000;

    /** Work items held before they are handed over. */
    static final int MAX_BUFFERED_ITEMS = 5_000;

    /** Moved chains remembered within one run. */
    static final int MAX_MOVED_CHAINS = 100_000;

    /** How reading the feed ended. */
    enum Kind {
        /** Read to the end: {@code newStartToken} is where the next run starts. */
        DRAINED,
        /** Drive refused the token: list in full from a new one. */
        INVALID,
        /** Stopped early; the committed cursor is where the next run reads on. */
        STOPPED
    }

    /**
     * @param newStartToken
     *            on {@link Kind#DRAINED}, where the next run starts; on
     *            {@link Kind#STOPPED}, the token the next run reads on from
     * @param passing
     *            on {@link Kind#STOPPED}, whether the stop is about time, a
     *            cancellation or a throttle — a full listing would not get further
     */
    record Outcome(Kind kind, int changes, String newStartToken, boolean relistOwed, StopReason stopReason,
            String reason, boolean passing) {
    }

    private final GoogleDriveSourceConnector connector;
    private final DiscoveryContext context;
    private final GoogleDriveSource drive;
    private final DriveScope scope;
    private final DriveRetrievalScope admission;
    private final DriveApi api;
    private final Partition partition;
    private final Listing listing;
    private final Set<String> shortcutTargets;
    private final boolean shortcutsOverflow;
    private final Set<String> rootIds = new HashSet<>();

    /**
     * The chain each document was moved to by a folder change this run read, so a
     * later entry for the same file is decided by where it is now rather than where
     * it was last listed.
     */
    private final Map<String, String> movedChains = new HashMap<>();

    /** Folders above a shortcut target, computed once per run. */
    private Set<String> aboveShortcuts;

    DriveChangeFeed(GoogleDriveSourceConnector connector, DiscoveryContext context, GoogleDriveSource drive,
            DriveScope scope, DriveApi api, Collection<String> shortcutTargets, boolean shortcutsOverflow) {
        this.connector = connector;
        this.context = context;
        this.drive = drive;
        this.scope = scope;
        this.admission = scope.retrievalScope();
        this.api = api;
        this.partition = context.partition();
        this.listing = new Listing(context, drive, scope);
        this.shortcutTargets = new LinkedHashSet<>(shortcutTargets);
        this.shortcutsOverflow = shortcutsOverflow;
        scope.roots().forEach(root -> rootIds.add(root.id()));
    }

    /**
     * The shortcut targets known, those this run's subtree listings met included.
     */
    Set<String> shortcutTargets() {
        return shortcutTargets;
    }

    /**
     * Queues the deletions a scope change makes — §6.3 of the ingestion plan: the
     * documents under a folder taken out of the roots, or newly excluded, whose
     * chain the new scope does not admit. Needs no call to Drive.
     */
    void scopeChanged(List<String> oldRoots, List<String> oldExcluded) {
        Set<String> gone = new HashSet<>();
        for (String root : oldRoots) {
            if (!rootIds.contains(root) && !root.equals(drive.getSharedDriveId())) {
                gone.add(root);
            }
        }
        for (String excluded : scope.excluded()) {
            if (!oldExcluded.contains(excluded)) {
                gone.add(excluded);
            }
        }
        Map<String, WorkItem> items = new LinkedHashMap<>();
        for (String folderId : gone) {
            String after = null;
            for (;;) {
                List<FolderMember> members = context.documentsUnderFolder(folderId, after, MEMBER_PAGE);
                for (FolderMember member : members) {
                    if (!throughShortcut(member.folderChain()) && !admission.admits(member.folderChain())) {
                        items.put(member.documentId(), deletion(member.documentId(), member.folderChain()));
                        flushIfFull(items);
                    }
                }
                if (members.size() < MEMBER_PAGE) {
                    break;
                }
                after = members.get(members.size() - 1).documentId();
            }
        }
        items.values().forEach(context::accept);
    }

    /**
     * Reads the feed from {@code cursor} until its end, a stop, or a page it cannot
     * settle — committing the cursor after every page whose work is handed over.
     *
     * @param filtersChanged
     *            whether the source reads other files than when the cursor was
     *            written. A full listing is then owed with every page committed: a
     *            run that dies in between, followed by the old settings, would
     *            otherwise leave what these pages skipped unread
     * @throws SourceException
     *             when the credential is refused, or a configured folder is gone:
     *             the run fails as a listing would
     */
    Outcome drain(FeedCursor cursor, boolean filtersChanged) throws SourceException {
        String token = cursor.token();
        boolean relist = cursor.relistOwed() || filtersChanged;
        int changes = 0;
        for (;;) {
            if (context.isCancelled()) {
                return stopped(changes, token, relist, StopReason.CANCELLED, "the run was stopped", true);
            }
            if (pastDeadline()) {
                return stopped(changes, token, relist, StopReason.TIME_LIMIT, "the run's time budget was spent",
                        true);
            }
            ChangePage page;
            try {
                page = api.listChanges(drive.getSharedDriveId(), token);
            } catch (SourceException e) {
                SourceError error = e.error();
                if (error.kind() == SourceError.Kind.CURSOR_INVALID) {
                    return new Outcome(Kind.INVALID, changes, null, relist, StopReason.COMPLETED, error.reason(),
                            false);
                }
                if (error.kind() == SourceError.Kind.AUTH) {
                    throw e;
                }
                return readFailure(changes, token, relist, error, "the change feed could not be read");
            }
            String next = page.nextPageToken() != null ? page.nextPageToken() : page.newStartPageToken();
            if (next == null || next.length() > FeedCursor.MAX_TOKEN_LENGTH) {
                return stopped(changes, token, relist, StopReason.CANCELLED,
                        "Google Drive answered a change-feed page without a token to continue from", false);
            }
            Decision decision;
            try {
                decision = decide(page);
            } catch (RootGone e) {
                throw e;
            } catch (OutOfTime e) {
                return stopped(changes, token, relist, StopReason.TIME_LIMIT,
                        "the run's time budget was spent within a change-feed page", true);
            } catch (SourceException e) {
                return readFailure(changes, token, relist, e.error(), "a change could not be placed in the drive");
            }
            relist |= decision.relist();
            for (Folder folder : decision.subtrees()) {
                // A listing of its own, so the subtree's maxFiles budget is not the
                // feed's: a feed that read many changes still lists a folder in full.
                Listing subtree = new Listing(context, drive, scope);
                Walk walk = connector.walk(context, drive, api, subtree, new ArrayDeque<>(List.of(folder)),
                        new HashSet<>(Set.of(folder.id())), new HashSet<>(), new HashSet<>(), scope);
                if (walk.stopReason() == StopReason.CANCELLED && context.isCancelled()) {
                    // The run itself was stopped: what it did list is queued, and the
                    // page is read again next run.
                    return stopped(changes, token, relist, StopReason.CANCELLED, "the run was stopped", true);
                }
                if (walk.stopReason() != StopReason.COMPLETED || !walk.complete() || subtree.incompleteReason != null) {
                    // Over maxFiles, out of time, throttled or partly unreadable. Listing
                    // it again next run could end the same way and stall the feed for
                    // good, so a full listing is owed instead and the feed moves on.
                    relist = true;
                }
                if (shortcutTargets.addAll(subtree.shortcutTargets)) {
                    // Persisted with this page's cursor, and settled by a full listing.
                    aboveShortcuts = null;
                    relist = true;
                }
            }
            changes += page.changes().size();
            if (!context.commitCursor(cursor.knowing(shortcutTargets).at(next, relist).serialize())
                    && !context.readsPastUnstoredCursor()) {
                return stopped(changes, token, relist, StopReason.CANCELLED,
                        "the change cursor could not be recorded; the next run reads on from the last one that was",
                        true);
            }
            if (page.nextPageToken() == null) {
                return new Outcome(Kind.DRAINED, changes, next, relist, StopReason.COMPLETED, null, false);
            }
            token = next;
        }
    }

    private Outcome readFailure(int changes, String token, boolean relist, SourceError error, String what) {
        if (error.kind() == SourceError.Kind.THROTTLED) {
            context.reportSourceThrottled(error);
            return stopped(changes, token, relist, StopReason.CANCELLED, what + ": " + error.reason(), true);
        }
        context.reportFailure(null, "the change feed", error);
        return stopped(changes, token, relist, StopReason.CANCELLED, what + ": " + error.reason(), false);
    }

    private static Outcome stopped(int changes, String token, boolean relist, StopReason stopReason, String reason,
                                   boolean passing) {
        return new Outcome(Kind.STOPPED, changes, token, relist, stopReason, reason, passing);
    }

    private boolean pastDeadline() {
        return connector.clock.get().isAfter(context.deadline());
    }

    /**
     * What one page asks for: folders to list, a listing owed. Its work is already
     * handed over.
     */
    private record Decision(List<Folder> subtrees, boolean relist) {
    }

    /** The run's time budget ran out while a page was being decided. */
    private static final class OutOfTime extends SourceException {
        OutOfTime() {
            super(new SourceError.Transient("the run's time budget was spent"));
        }
    }

    /**
     * Decides every entry of a page, handing its work over in bounded batches.
     *
     * @throws SourceException
     *             a lookup failed for a passing reason, the deadline passed, or a
     *             configured folder is gone
     */
    private Decision decide(ChangePage page) throws SourceException {
        // Keyed by document, last decision wins: a later entry reflects the file as
        // it is now just as well, and two entries never queue contradicting work for
        // one document in one batch.
        Map<String, WorkItem> items = new LinkedHashMap<>();
        List<Folder> subtrees = new ArrayList<>();
        boolean relist = false;
        for (Change change : page.changes()) {
            if (pastDeadline()) {
                throw new OutOfTime();
            }
            if (!"file".equals(change.changeType())) {
                // A change to the Shared Drive itself — its name, its settings.
                continue;
            }
            DriveFile file = change.file();
            String id = change.fileId() != null ? change.fileId() : file == null ? null : file.id();
            if (id == null || !GoogleDriveSource.DRIVE_ID.matcher(id).matches()) {
                continue;
            }
            try {
                relist |= decideOne(id, change, file, items, subtrees);
            } catch (RootGone | OutOfTime e) {
                throw e;
            } catch (SourceException e) {
                SourceError.Kind kind = e.error().kind();
                if (kind == SourceError.Kind.TRANSIENT || kind == SourceError.Kind.THROTTLED) {
                    throw e;
                }
                // Would fail the same way on every run (a refusal, a folder nested too
                // deep, one the account may not read): this entry is set aside, nothing
                // is concluded from it, and a full listing settles it.
                context.reportFailure(null, "the change feed", e.error());
                relist = true;
            }
            flushIfFull(items);
        }
        items.values().forEach(context::accept);
        return new Decision(subtrees, relist);
    }

    /**
     * @return whether only a full listing can settle this entry
     */
    private boolean decideOne(String id, Change change, DriveFile file, Map<String, WorkItem> items,
                              List<Folder> subtrees)
            throws SourceException {
        boolean gone = change.removed() || file == null || file.trashed()
                || (file.driveId() != null && !file.driveId().equals(drive.getSharedDriveId()));
        if (file == null) {
            // A removed entry says nothing about what it was. A document the source
            // holds is a file; anything else may be a folder.
            if (context.isKnown(id)) {
                removeIfKnown(id, null, items);
                return false;
            }
            return folderChanged(id, true, items, subtrees);
        }
        if (DriveFormat.FOLDER_MIME.equals(file.mimeType())) {
            return folderChanged(id, gone, items, subtrees);
        }
        if (DriveFormat.SHORTCUT_MIME.equals(file.mimeType())) {
            // A shortcut to a folder widens the listing, which follows it; the feed
            // cannot see what it reaches, so a full listing settles it.
            return drive.isIncludeSubfolders() && DriveFormat.FOLDER_MIME.equals(file.shortcutTargetMimeType());
        }
        if (gone) {
            removeIfKnown(id, null, items);
            return false;
        }
        return fileChanged(file, items);
    }

    /**
     * A file that is still in the drive: in scope and readable, or removed.
     *
     * @return whether only a full listing can settle it
     */
    private boolean fileChanged(DriveFile file, Map<String, WorkItem> items) throws SourceException {
        String id = file.id();
        String parent = file.parent();
        if (parent == null || !GoogleDriveSource.DRIVE_ID.matcher(parent).matches()) {
            // No usable place in the drive: nothing can be concluded from it.
            return context.isKnown(id);
        }
        String recorded = movedChains.containsKey(id)
                ? movedChains.get(id)
                : context.folderChainOf(id).orElse(null);
        if (throughShortcut(recorded)) {
            return true;
        }
        String chain = recorded != null && parent.equals(lastFolder(recorded))
                ? recorded
                : chainOf(parent);
        if (throughShortcut(chain)) {
            return true;
        }
        if (chain == null) {
            // The parent cannot be read: gone, or no longer visible to the account. That is
            // not proof the file left the scope, so the known file stays and a full listing
            // settles it.
            return context.isKnown(id);
        }
        if (!admission.admits(chain)) {
            // Outside the scope, or in an excluded subtree: never ingested, and
            // removed when it was.
            removeIfKnown(id, chain, items);
            return false;
        }
        String name = file.name() == null ? id : file.name();
        if (!listing.readable(file, name)) {
            // Renamed into an excluded pattern, grown past the size limit, or a
            // format the source does not read (any more).
            if (listing.mediaSwitchedOff(file) && !listing.excludedByNameOrSize(file, name) && context.isKnown(id)) {
                if (recorded != null && !recorded.equals(chain)) {
                    // It stays at the source: the folder it left must not remove it.
                    remember(id, chain);
                }
                items.put(id, WorkItem.withdrawMedia(id, partition, MediaModality.IMAGE.id(), chain));
            } else {
                removeIfKnown(id, chain, items);
            }
            return false;
        }
        if (recorded != null && !recorded.equals(chain)) {
            remember(id, chain);
        }
        items.put(id, listing.item(file, name, new Folder(parent, pathOf(chain), false, true, false, chain)));
        return false;
    }

    /**
     * A folder that was created, renamed, moved, trashed or removed.
     *
     * @return whether only a full listing can settle it
     */
    private boolean folderChanged(String folderId, boolean gone, Map<String, WorkItem> items, List<Folder> subtrees)
            throws SourceException {
        if (gone) {
            requireNotARoot(folderId);
        }
        if (shortcutsOverflow || shortcutTargets.contains(folderId) || aboveShortcuts().contains(folderId)) {
            return true;
        }
        if (!gone) {
            // As this page reports it, not as an earlier page of the run read it.
            scope.refresh(folderId);
        }
        String now = gone ? null : chainOf(folderId);
        if (!gone && now == null) {
            // Live, yet its place cannot be read (no access, an ancestor gone): nothing can
            // be
            // concluded about its members, so they stay and a full listing settles it.
            return true;
        }
        if (throughShortcut(now)) {
            return true;
        }
        boolean moved = false;
        boolean any = false;
        boolean comingBack = false;
        boolean relist = false;
        String after = null;
        for (;;) {
            List<FolderMember> members = context.documentsUnderFolder(folderId, after, MEMBER_PAGE);
            for (FolderMember member : members) {
                any = true;
                if (throughShortcut(member.folderChain())) {
                    relist = true;
                    continue;
                }
                String movedTo = movedChains.get(member.documentId());
                if (movedTo != null && !movedTo.contains("/" + folderId + "/")) {
                    // An earlier change of this run already moved it out from under this
                    // folder, which therefore says nothing about it any more.
                    continue;
                }
                WorkItem buffered = items.get(member.documentId());
                if (buffered != null && buffered.action() != WorkItem.Action.DELETE
                        && !stillBelow(buffered, folderId)) {
                    // The file's own change on this page already read where it is now, and
                    // it is in scope: the folder it left says nothing about it any more.
                    continue;
                }
                // From where this run last placed it: the row does not show an earlier
                // folder move yet, and rebasing the row's chain would undo that move.
                String rebased = now == null
                        ? null
                        : rebase(movedTo != null ? movedTo : member.folderChain(), folderId, now);
                if (now != null && rebased == null) {
                    continue;
                }
                remember(member.documentId(), rebased);
                if (rebased == null || !admission.admits(rebased)) {
                    removeIfKnown(member.documentId(), rebased, items);
                } else if (!rebased.equals(member.folderChain())) {
                    moved = true;
                } else if (member.deletionPending()) {
                    // Back where it was, with its deletion still queued (a folder put in the
                    // trash and taken out again): listed, so the deletion is replaced.
                    comingBack = true;
                }
                flushIfFull(items);
            }
            if (members.size() < MEMBER_PAGE) {
                break;
            }
            after = members.get(members.size() - 1).documentId();
        }
        if (now == null) {
            return relist;
        }
        if (admission.admits(now)) {
            // In scope now: if it brought anything in, its documents' chains moved, or
            // deletions of its documents are queued, its subtree is listed so every file
            // is queued with its chain. A rename in place lists nothing.
            if (!any || moved || comingBack) {
                subtrees.add(new Folder(folderId, pathOfFolder(now), false, true, false, now));
            }
            return relist;
        }
        // Not in scope itself, yet documents below it moved and stay in scope: a
        // configured folder lies below it. Only a listing knows their new chains.
        return relist || moved;
    }

    /**
     * Whether a buffered item's own chain still runs through the folder: then the
     * folder's new placement applies to it. An item with no chain is taken to have
     * left.
     */
    private static boolean stillBelow(WorkItem buffered, String folderId) {
        String chain = buffered.citation() == null ? null : buffered.citation().folderIds();
        return chain != null && chain.contains("/" + folderId + "/");
    }

    private void remember(String documentId, String chain) {
        if (movedChains.size() < MAX_MOVED_CHAINS || movedChains.containsKey(documentId)) {
            movedChains.put(documentId, chain);
        }
    }

    /** Hands the buffered work over when it reached its bound. */
    private void flushIfFull(Map<String, WorkItem> items) {
        if (items.size() >= MAX_BUFFERED_ITEMS) {
            items.values().forEach(context::accept);
            items.clear();
        }
    }

    /**
     * Whether a chain passes through a folder the listing reached by a shortcut.
     */
    private boolean throughShortcut(String chain) {
        if (chain == null) {
            return false;
        }
        if (shortcutsOverflow) {
            return true;
        }
        for (String target : shortcutTargets) {
            if (chain.contains("/" + target + "/")) {
                return true;
            }
        }
        return false;
    }

    /** Every folder above a shortcut target, from the targets' real ancestry. */
    private Set<String> aboveShortcuts() throws SourceException {
        if (aboveShortcuts == null) {
            Set<String> above = new HashSet<>();
            for (String target : shortcutTargets) {
                String chain = chainOf(target);
                if (chain == null) {
                    continue;
                }
                for (String id : chain.split("/")) {
                    if (!id.isEmpty() && !id.equals(target)) {
                        above.add(id);
                    }
                }
            }
            aboveShortcuts = above;
        }
        return aboveShortcuts;
    }

    /**
     * A configured folder, or one above it, gone from the drive: the run fails as a
     * listing would rather than delete the source's documents on the strength of
     * one entry.
     */
    private void requireNotARoot(String folderId) throws SourceException {
        String segment = "/" + folderId + "/";
        for (DriveScope.Root root : scope.roots()) {
            if (root.id().equals(drive.getSharedDriveId())) {
                continue;
            }
            if (root.id().equals(folderId) || scope.chainOf(root.id()).contains(segment)) {
                throw new RootGone(new SourceError.Auth("Folder " + folderId + ", which is or holds a folder "
                        + "of googleDrive.folders, was deleted, put in the trash, moved out of the Shared Drive or "
                        + "taken from the service account. Restore it, or remove it from the source's folders."));
            }
        }
    }

    /**
     * A configured folder gone from the drive: fails the run, never resets the
     * feed.
     */
    private static final class RootGone extends SourceException {
        RootGone(SourceError error) {
            super(error);
        }
    }

    /**
     * Queues a deletion of a document the framework holds anything for — vectors,
     * or queued work. A row already gone with nothing queued gets none.
     */
    private void removeIfKnown(String documentId, String chain, Map<String, WorkItem> items) {
        if (!context.isKnown(documentId)) {
            items.remove(documentId);
            return;
        }
        items.put(documentId, deletion(documentId, chain));
    }

    private WorkItem deletion(String documentId, String chain) {
        WorkItem.Citation citation = chain == null ? null : new WorkItem.Citation(null, null, chain);
        return new WorkItem(documentId, null, WorkItem.Action.DELETE, partition.id(), Map.of(), null, citation);
    }

    /**
     * The chain of a folder as it is now, or null when it is gone.
     *
     * @throws SourceException
     *             anything but "gone"
     */
    private String chainOf(String folderId) throws SourceException {
        if (folderId.equals(drive.getSharedDriveId())) {
            return "/";
        }
        try {
            return scope.chainOf(folderId);
        } catch (SourceException e) {
            if (e.error().kind() == SourceError.Kind.NOT_FOUND) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The path a listing would give a folder with this chain, from its root, so a
     * file the feed queues carries the same path as one the listing queued. Names
     * that cannot be read leave the path empty, and the file is cited by its name.
     */
    private String pathOfFolder(String chain) {
        List<String> ids = new ArrayList<>();
        for (String id : chain.split("/")) {
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        int start = 0;
        for (int i = ids.size() - 1; i >= 0; i--) {
            if (rootIds.contains(ids.get(i))) {
                start = i + 1;
                break;
            }
        }
        StringBuilder path = new StringBuilder();
        for (String id : ids.subList(start, ids.size())) {
            String name;
            try {
                name = scope.nameOf(id);
            } catch (SourceException e) {
                return "";
            }
            if (!path.isEmpty()) {
                path.append('/');
            }
            path.append(name);
        }
        return path.toString();
    }

    private String pathOf(String chain) {
        return pathOfFolder(chain);
    }

    /** The folder a chain ends in; the drive itself for {@code /}. */
    private String lastFolder(String chain) {
        if (chain.length() <= 1) {
            return drive.getSharedDriveId();
        }
        String trimmed = chain.substring(0, chain.length() - 1);
        return trimmed.substring(trimmed.lastIndexOf('/') + 1);
    }

    /**
     * A document's chain with the part up to {@code folderId} replaced by the
     * folder's chain now; null when the chain does not hold the folder.
     */
    static String rebase(String chain, String folderId, String folderChainNow) {
        if (chain == null) {
            return null;
        }
        String segment = "/" + folderId + "/";
        int at = chain.indexOf(segment);
        if (at < 0) {
            return null;
        }
        return folderChainNow + chain.substring(at + segment.length());
    }
}
