/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.utils.LogSanitizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * DB-agnostic store for group conversation transcripts. Uses
 * {@link IResourceStorageFactory} to create storage backed by either MongoDB or
 * PostgreSQL.
 * <p>
 * Group conversations are non-versioned entities (single version = 1).
 *
 * @author ginccc
 */
@ApplicationScoped
public class GroupConversationStore implements IGroupConversationStore {

    private static final Logger LOGGER = Logger.getLogger(GroupConversationStore.class);
    /** The stored path of {@code SharedTaskList.approvedActionsRevision}. */
    static final String APPROVED_ACTIONS_REVISION_FIELD = "taskList.approvedActionsRevision";
    private static final int SINGLE_VERSION = 1;

    /**
     * Ids are hex ObjectIds or UUIDs — no regex metacharacters. This makes plain
     * anchoring ({@code ^id$}) an exact match on BOTH regex engines. Never use
     * {@link Pattern#quote} here: its {@code \Q...\E} output is Java-specific and
     * rejected by PostgreSQL's regex engine (the DB-agnostic findResources maps
     * String filters to {@code ~} on Postgres and to a Mongo regex on MongoDB).
     */
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9-]+");

    private final IResourceStorage<GroupConversation> storage;

    @Inject
    public GroupConversationStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder) {
        this.storage = storageFactory.create("groupconversations", documentBuilder, GroupConversation.class, "groupId", "state");
    }

    @Override
    public String create(GroupConversation conversation) throws IResourceStore.ResourceStoreException {
        try {
            IResourceStorage.IResource<GroupConversation> resource = storage.newResource(conversation);
            storage.store(resource);
            String id = resource.getId();
            conversation.setId(id);
            return id;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to create group conversation: " + e.getMessage(), e);
        }
    }

    @Override
    public GroupConversation read(String id) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return read(id, false);
    }

    @Override
    public GroupConversation readFromPrimary(String id) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return read(id, true);
    }

    private GroupConversation read(String id, boolean fromPrimary)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        try {
            IResourceStorage.IResource<GroupConversation> resource = fromPrimary
                    ? storage.readFromPrimary(id, SINGLE_VERSION)
                    : storage.read(id, SINGLE_VERSION);
            if (resource == null) {
                throw new IResourceStore.ResourceNotFoundException("Group conversation not found.");
            }
            GroupConversation conversation = resource.getData();
            conversation.setId(id);
            settleOwedApprovedActionsIfEnded(conversation, false);
            return conversation;
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read group conversation: " + e.getMessage(), e);
        }
    }

    @Override
    public void update(GroupConversation conversation) throws IResourceStore.ResourceStoreException {
        settleOwedApprovedActionsIfEnded(conversation, true);
        try {
            IResourceStorage.IResource<GroupConversation> resource = storage.newResource(conversation.getId(), SINGLE_VERSION, conversation);
            // A replace that matches an existing row only. Every document is written at
            // SINGLE_VERSION, so the version predicate is always true while the row
            // exists and false once it is gone — which is the whole point: a plain store
            // is an upsert, and a discussion running while its document was deleted
            // (GDPR erasure, the delete endpoint) recreated it on its next write.
            storage.storeIfCurrentVersion(resource, SINGLE_VERSION);
        } catch (IResourceStore.ResourceModifiedException e) {
            throw new GroupConversationGoneException("Group conversation no longer exists.", e);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to update group conversation: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String id) throws IResourceStore.ResourceStoreException {
        storage.removeAllPermanently(id);
    }

    @Override
    public List<GroupConversation> listByGroupId(String groupId, int index, int limit) throws IResourceStore.ResourceStoreException {
        return listByGroupId(groupId, null, index, limit);
    }

    @Override
    public List<GroupConversation> listByGroupId(String groupId, String ownerUserId, int index, int limit)
            throws IResourceStore.ResourceStoreException {
        var results = new ArrayList<GroupConversation>();
        if (groupId == null || groupId.isBlank() || !SAFE_ID.matcher(groupId).matches()) {
            // no stored group can carry such an id — honest empty result, and the
            // value never reaches either backend's regex engine
            LOGGER.warnf("listByGroupId called with non-id value — returning empty");
            return results;
        }
        try {
            // Anchored exact match (see SAFE_ID): findResources turns a String
            // filter value into an unanchored regex, so a raw groupId would
            // substring-match other groups.
            var filterList = new ArrayList<IResourceFilter.QueryFilter>();
            filterList.add(new IResourceFilter.QueryFilter("groupId", "^" + groupId + "$"));
            if (ownerUserId != null) {
                // Escaped and anchored like the erasure sweep, and re-checked exactly
                // below: the regex only narrows the query, equality decides.
                filterList.add(new IResourceFilter.QueryFilter("userId", "^" + escapeRegex(ownerUserId) + "$"));
            }
            var filter = new IResourceFilter.QueryFilters(filterList);
            // index is a page number, and findResources skips rows: page 1 starts at row
            // `limit`, not at row 1 (which overlapped every page with the one before).
            // The page size storage applies (a limit below 1, or above its cap, is resolved
            // there), so
            // the offset never skips or repeats a row.
            int skip = (int) Math.min(Integer.MAX_VALUE, (long) Math.max(0, index) * IResourceStorage.resolveLimit(limit));
            var resourceIds = storage.findResources(new IResourceFilter.QueryFilters[]{filter}, "lastModified", skip, limit);
            for (var resourceId : resourceIds) {
                try {
                    var resource = storage.read(resourceId.getId(), SINGLE_VERSION);
                    if (resource != null && (ownerUserId == null || ownerUserId.equals(resource.getData().getUserId()))) {
                        GroupConversation gc = resource.getData();
                        gc.setId(resourceId.getId());
                        results.add(gc);
                    }
                } catch (IOException e) {
                    LOGGER.warnf("Failed to read group conversation %s: %s", resourceId.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to list group conversations: " + e.getMessage(), e);
        }
        return results;
    }

    @Override
    public boolean compareAndSetState(String id, GroupConversation.GroupConversationState expectedState,
                                      GroupConversation.GroupConversationState newState)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        GroupConversation gc = read(id);
        if (gc.getState() != expectedState) {
            // Fast path: clearly the wrong state — no need to attempt the write.
            return false;
        }
        gc.setState(newState);
        // A close records what it closed: CLOSED is reached only from an ended state,
        // and a team cadence run closed before its claim was settled is written back
        // from that state (GroupConversation#getClosedFromState). Same write as the
        // state, so no reader sees CLOSED without it.
        if (newState == GroupConversation.GroupConversationState.CLOSED) {
            gc.setClosedFromState(expectedState);
        }
        gc.setLastModified(Instant.now());
        try {
            // Conditional write — the persisted state must STILL be expectedState. The
            // read-check above alone was a read-check-update (single-node only): two
            // racing callers could both pass it and both write. storeIfFieldEquals makes
            // the transition atomic across processes.
            updateIfState(gc, expectedState);
            return true;
        } catch (IResourceStore.ResourceModifiedException e) {
            // Another writer transitioned the conversation between our read and our
            // write — this CAS lost the race.
            return false;
        } catch (GroupConversationGoneException e) {
            throw new IResourceStore.ResourceNotFoundException(
                    "Group conversation no longer exists.");
        }
    }

    @Override
    public void updateIfState(GroupConversation gc, GroupConversation.GroupConversationState expectedState)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException {
        // The revision is captured before settling, which never changes it: it is
        // the one this writer read.
        String readRevision = gc.getTaskList() != null ? gc.getTaskList().getApprovedActionsRevision() : null;
        boolean settled = settleOwedApprovedActionsIfEnded(gc, true);
        try {
            IResourceStorage.IResource<GroupConversation> resource = storage.newResource(gc.getId(), SINGLE_VERSION, gc);
            if (settled) {
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put("state", expectedState.name());
                fields.put(APPROVED_ACTIONS_REVISION_FIELD, readRevision);
                storage.storeIfFieldsEqual(resource, fields);
            } else {
                storage.storeIfFieldEquals(resource, "state", expectedState.name());
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            // deleted-vs-mismatch distinction from the storage CAS: surface the
            // deletion as its own (unchecked) type so callers can answer 404
            throw new GroupConversationGoneException(
                    "Group conversation no longer exists.", e);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed conditional update: " + e.getMessage(), e);
        }
    }

    @Override
    public void updateIfStateAndPause(GroupConversation gc, GroupConversation.GroupConversationState expectedState,
                                      String expectedPauseId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException {
        if (expectedPauseId == null) {
            updateIfState(gc, expectedState);
            return;
        }
        String readRevision = gc.getTaskList() != null ? gc.getTaskList().getApprovedActionsRevision() : null;
        boolean settled = settleOwedApprovedActionsIfEnded(gc, true);
        try {
            IResourceStorage.IResource<GroupConversation> resource = storage.newResource(gc.getId(), SINGLE_VERSION, gc);
            try {
                storage.storeIfFieldsEqual(resource, fenced(pauseBinding(expectedState, expectedPauseId), settled, readRevision));
            } catch (IResourceStore.ResourceModifiedException e) {
                // A document written before pauseId existed has no stored id: match it
                // as absent (still state-bound, still atomic). A newer pause on such a
                // document would already have stamped the field, so a stale writer
                // cannot take this branch.
                storage.storeIfFieldsEqual(resource, fenced(pauseBinding(expectedState, null), settled, readRevision));
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw new GroupConversationGoneException(
                    "Group conversation no longer exists.", e);
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed conditional update: " + e.getMessage(), e);
        }
    }

    /**
     * An ended discussion owes no approved-result action any more: no leg is left
     * to send it. Settles each still-owed record (PENDING → NOT_SENT, an orphaned
     * RUNNING claim → OUTCOME_UNKNOWN) on every read and write of a document in a
     * terminal state — one place for every way a discussion ends, crash recovery
     * and a cancel stored by another pod included, on both databases. Never sends:
     * a crash must not turn into a publish nobody watched.
     * <p>
     * A read does not persist what it settles, so an ended document that is never
     * written again is settled anew on each read. The finish time is therefore the
     * discussion's own {@code lastModified} (stamped when it reached its terminal
     * state), falling back to each record's own claim or approval time — never
     * {@code now()} — so every read, and the write that finally persists it, shows
     * the same time. A read logs at DEBUG (the Manager polls); a write, which
     * settles once, logs at INFO.
     *
     * <p>
     * <b>Fenced.</b> A conditional write ({@link #updateIfState},
     * {@link #updateIfStateAndPause}) that settles anything is additionally bound
     * to the task list's {@code approvedActionsRevision} as this writer read it.
     * The leg that runs an action changes that revision with its claim, so a writer
     * that read the running discussion before the claim landed — a cancel on
     * another pod, whose state and pause binding the claim leaves untouched — loses
     * its compare-and-set instead of replacing the RUNNING claim with its stale
     * PENDING record and settling it NOT_SENT while the call is sent. It re-reads
     * and decides again (a cancel answers 409, as for any lost race).
     *
     * @param persisting
     *            whether the caller is about to write the document
     * @return whether any record was settled
     */
    static boolean settleOwedApprovedActionsIfEnded(GroupConversation gc, boolean persisting) {
        if (gc == null || gc.getTaskList() == null || gc.getTaskList().getApprovedActions().isEmpty() || !isEnded(gc.getState())) {
            return false;
        }
        List<String> settled = gc.getTaskList().settleOwedApprovedActions(
                "Not sent: the discussion ended (" + gc.getState() + ") before the action ran — post it by hand if it is still "
                        + "wanted",
                gc.getLastModified());
        if (settled.isEmpty()) {
            return false;
        }
        if (persisting) {
            LOGGER.infof("Group conversation %s ended (%s) owing %d approved-result action(s); settled them without sending",
                    LogSanitizer.sanitize(gc.getId()), gc.getState(), settled.size());
        } else {
            LOGGER.debugf("Group conversation %s ended (%s) owing %d approved-result action(s); read them as settled (not persisted)",
                    LogSanitizer.sanitize(gc.getId()), gc.getState(), settled.size());
        }
        return true;
    }

    /**
     * {@code fields} plus the approved-actions revision this writer read, when its
     * write settles owed records ({@code null}: the field must be absent).
     */
    private static Map<String, String> fenced(Map<String, String> fields, boolean settled, String readRevision) {
        if (settled) {
            fields.put(APPROVED_ACTIONS_REVISION_FIELD, readRevision);
        }
        return fields;
    }

    private static boolean isEnded(GroupConversation.GroupConversationState state) {
        return state == GroupConversation.GroupConversationState.COMPLETED || state == GroupConversation.GroupConversationState.FAILED
                || state == GroupConversation.GroupConversationState.REJECTED || state == GroupConversation.GroupConversationState.CANCELLED
                || state == GroupConversation.GroupConversationState.CLOSED;
    }

    private static Map<String, String> pauseBinding(GroupConversation.GroupConversationState expectedState,
                                                    String pauseId) {
        // LinkedHashMap, not Map.of: Map.of rejects the null that means "absent".
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("state", expectedState.name());
        fields.put("pauseId", pauseId);
        return fields;
    }

    /**
     * Upper bound on erasure pages, purely so a pathological store cannot spin
     * forever. At {@link IResourceStorage#MAX_RESULT_LIMIT} per pass this covers
     * far more transcripts than any single user plausibly has.
     */
    private static final int MAX_ERASURE_PASSES = 1_000;

    /**
     * Delete every group-conversation transcript belonging to {@code userId} (GDPR
     * Art. 17 erasure).
     * <p>
     * A {@link GroupConversation} stores the user's id alongside the verbatim
     * transcript of the discussion — the original question and every agent turn —
     * so a cascade that skipped this store left the user's own words behind after
     * an erasure that reported success.
     * <p>
     * Candidates are fetched with an anchored, escaped regex and then
     * <em>re-checked in Java</em> with an exact string comparison before deletion.
     * The storage layer turns a String filter into a regex on both backends (Mongo
     * {@code $regex}, Postgres {@code ~}) whose metacharacter handling is not
     * identical, and an over-broad match here would delete another user's
     * transcripts. The regex therefore only narrows the scan; the equality check
     * decides.
     *
     * @param userId
     *            the user whose transcripts to erase
     * @return number of transcripts deleted
     */
    public long deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException {
        if (userId == null || userId.isBlank()) {
            return 0;
        }

        long deleted = 0;
        var processed = new HashSet<String>();
        try {
            var filter = new IResourceFilter.QueryFilters(
                    List.of(new IResourceFilter.QueryFilter("userId", "^" + escapeRegex(userId) + "$")));

            // findResources caps any page at MAX_RESULT_LIMIT (a limit < 1 does NOT
            // mean "unbounded" — it resolves to the cap). A single call would erase
            // at most 10,000 transcripts and then report success, leaving the rest of
            // the user's words in the store; a partial erasure that claims to be
            // complete is the worst outcome available here. Page until a pass finds
            // nothing. Rows are removed as we go, so the next page is always fetched
            // from offset 0.
            for (int pass = 0; pass < MAX_ERASURE_PASSES; pass++) {
                var resourceIds = storage.findResources(
                        new IResourceFilter.QueryFilters[]{filter}, "lastModified", 0, IResourceStorage.MAX_RESULT_LIMIT);
                if (resourceIds == null || resourceIds.isEmpty()) {
                    return deleted;
                }

                long newThisPass = 0;
                long failedToDelete = 0;
                for (var resourceId : resourceIds) {
                    if (!processed.add(resourceId.getId())) {
                        // already handled in an earlier pass — the query is handing back
                        // rows we have dealt with, so this page carries no new work
                        continue;
                    }
                    newThisPass++;
                    try {
                        var resource = storage.read(resourceId.getId(), SINGLE_VERSION);
                        if (resource == null) {
                            continue;
                        }
                        if (!userId.equals(resource.getData().getUserId())) {
                            // regex matched more than it should have — never delete on it
                            LOGGER.warnf("Skipping group conversation %s during erasure: userId is not an exact match", resourceId.getId());
                            continue;
                        }
                        storage.removeAllPermanently(resourceId.getId());
                        deleted++;
                    } catch (IOException e) {
                        failedToDelete++;
                        LOGGER.warnf("Failed to erase group conversation %s: %s", resourceId.getId(), e.getMessage());
                    }
                }

                // A row this user owns that we could not remove must NOT be reported as a
                // completed erasure. The query always runs at offset 0, so an
                // undeletable row stays in the first page and would eventually make a
                // pass look like "no new work", ending the sweep early with a partial
                // count that claims success. Fail instead: a partial erasure presented
                // as complete is the worst outcome available here.
                if (failedToDelete > 0) {
                    throw new IResourceStore.ResourceStoreException(
                            "Erasure incomplete: " + failedToDelete + " group conversation(s) belonging to the user could not be deleted after "
                                    + deleted + " successful deletion(s)");
                }

                // No row in this page was new, and nothing failed — so every remaining
                // candidate was rejected by the exact-match re-check (the regex matched
                // more than it should). There is genuinely nothing left to erase for
                // this user, and re-querying would return the same page forever.
                if (newThisPass == 0) {
                    return deleted;
                }
            }
            LOGGER.warnf("Erasure stopped after %d passes; more group conversations may remain", MAX_ERASURE_PASSES);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete group conversations for user: " + e.getMessage(), e);
        }
        return deleted;
    }

    /**
     * One page of the group conversations whose {@code userId} is exactly
     * {@code userId}, newest first — for GDPR export and for the erasure cascade,
     * which needs the conversation ids (their attachment blobs are keyed by them)
     * before {@link #deleteAllForUser} removes the documents.
     * <p>
     * Same narrow-then-recheck rule as {@link #deleteAllForUser}: the anchored,
     * escaped regex only narrows the query, an exact comparison decides. A page can
     * therefore hold fewer owned rows than it scanned, so a caller pages on
     * {@link UserPage#scanned()} and stops at a page that scanned fewer rows than
     * it asked for.
     *
     * @param skip
     *            rows of the narrowed query to skip
     * @param limit
     *            at most this many rows of the narrowed query are read (capped at
     *            {@link IResourceStorage#MAX_RESULT_LIMIT})
     * @return the owned conversations among those rows, with their ids set, and how
     *         many rows were scanned
     */
    public UserPage listAllForUser(String userId, int skip, int limit) throws IResourceStore.ResourceStoreException {
        var results = new ArrayList<GroupConversation>();
        if (userId == null || userId.isBlank()) {
            return new UserPage(results, 0);
        }
        try {
            var filter = new IResourceFilter.QueryFilters(
                    List.of(new IResourceFilter.QueryFilter("userId", "^" + escapeRegex(userId) + "$")));
            var resourceIds = storage.findResources(new IResourceFilter.QueryFilters[]{filter}, "lastModified", skip, limit);
            if (resourceIds == null) {
                return new UserPage(results, 0);
            }
            for (var resourceId : resourceIds) {
                var resource = storage.read(resourceId.getId(), SINGLE_VERSION);
                if (resource != null && userId.equals(resource.getData().getUserId())) {
                    GroupConversation gc = resource.getData();
                    gc.setId(resourceId.getId());
                    results.add(gc);
                }
            }
            return new UserPage(results, resourceIds.size());
        } catch (Exception e) {
            // A row that cannot be read is NOT skipped here, unlike the group listing:
            // for export and erasure a silently missing conversation is a wrong answer.
            throw new IResourceStore.ResourceStoreException("Failed to list group conversations for user: " + e.getMessage(), e);
        }
    }

    /**
     * One page of {@link #listAllForUser}.
     *
     * @param owned
     *            the conversations the user owns, by exact match
     * @param scanned
     *            how many rows the narrowed query returned — the paging cursor
     */
    public record UserPage(List<GroupConversation> owned, int scanned) {
    }

    /**
     * Backslash-escape the regex metacharacters shared by both backends' engines.
     * Deliberately not {@link Pattern#quote}: its {@code \Q...\E} form is
     * Java-specific and PostgreSQL rejects it.
     */
    private static String escapeRegex(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    @Override
    public List<GroupConversation> findByState(GroupConversation.GroupConversationState state)
            throws IResourceStore.ResourceStoreException {
        return findByState(state, null, 1000);
    }

    @Override
    public List<GroupConversation> findByState(GroupConversation.GroupConversationState state, String groupId, int limit)
            throws IResourceStore.ResourceStoreException {
        var filterList = new ArrayList<IResourceFilter.QueryFilter>();
        filterList.add(new IResourceFilter.QueryFilter("state", "^" + state.name() + "$"));
        if (groupId != null) {
            if (!SAFE_ID.matcher(groupId).matches()) {
                LOGGER.warnf("findByState called with non-id groupId — returning empty");
                return new ArrayList<>();
            }
            // Anchored exact match (see SAFE_ID): a raw groupId would leak
            // conversations from other groups whose id contains it as a substring.
            filterList.add(new IResourceFilter.QueryFilter(
                    "groupId", "^" + groupId + "$"));
        }
        var filters = new IResourceFilter.QueryFilters[]{
                new IResourceFilter.QueryFilters(filterList)};
        List<IResourceStore.IResourceId> ids = storage.findResources(filters, "lastModified", 0, limit);
        List<GroupConversation> out = new ArrayList<>();
        for (var id : ids) {
            try {
                GroupConversation gc = read(id.getId());
                if (gc != null)
                    out.add(gc);
            } catch (IResourceStore.ResourceNotFoundException e) {
                LOGGER.warnf("Group conversation %s disappeared during findByState: %s", id.getId(), e.getMessage());
            } catch (IResourceStore.ResourceStoreException e) {
                // A single unreadable record (e.g. wrapped IOException) must not abort
                // the whole scan — this backs crash recovery and pending-approvals
                // listing. Log the id and continue (mirrors listByGroupId).
                LOGGER.warnf("Failed to read group conversation %s during findByState: %s", id.getId(), e.getMessage());
            }
        }
        if (ids.size() >= limit) {
            // never truncate silently — callers (pending listings, crash recovery)
            // must be able to see that there were more results than the cap
            LOGGER.warnf("findByState(%s) hit its limit of %d — results are truncated", state, limit);
        }
        return out;
    }
}
