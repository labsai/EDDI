/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.utils.StringUtilities;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Database-agnostic descriptor store. Uses {@link IResourceStorageFactory} to
 * obtain the underlying storage, and {@link IResourceStorage#findResources} for
 * filter/pagination queries.
 * <p>
 * <b>Collection sharing.</b> All descriptor types default to the single
 * {@value #COLLECTION_DESCRIPTORS} collection — config descriptors and one row
 * per conversation alike — so listing agents pages through a collection whose
 * size tracks conversation volume. The collection name is a constructor
 * argument so a caller can move a descriptor type onto its own collection;
 * doing so needs a data migration for existing deployments (rows already
 * written to {@value #COLLECTION_DESCRIPTORS} would otherwise become
 * invisible), which is why the default is unchanged.
 *
 * @author ginccc
 */
public class DescriptorStore<T> implements IDescriptorStore<T> {
    private static final Logger LOGGER = Logger.getLogger(DescriptorStore.class);

    /**
     * Default collection/table for descriptors.
     * <p>
     * Every descriptor type shares it today — including one row per conversation —
     * which is why {@link #INDEXED_FIELDS} matters so much here: without those
     * indexes, listing agents scans a collection that grows with conversation
     * volume. The collection name is a constructor argument so descriptor types can
     * be split apart; see the class javadoc.
     */
    public static final String COLLECTION_DESCRIPTORS = "descriptors";

    private static final String FIELD_RESOURCE = "resource";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_AGENT_NAME = "agentName";
    private static final String FIELD_DESCRIPTION = "description";
    public static final String FIELD_LAST_MODIFIED = "lastModifiedOn";
    private static final String FIELD_DELETED = "deleted";
    private static final String FIELD_USER_ID = "userId";
    private static final String FIELD_ORIGIN_ID = "originId";

    /**
     * The materialised access-control index on {@code DocumentDescriptor}, which
     * every owner-filtered listing ANDs a predicate on.
     *
     * <h3>What this index does and does not buy</h3> Declared here so both backends
     * create it, and so a future exact-match or prefix query on the field is
     * served. It does <b>not</b> make the current access predicate index-backed:
     * that predicate is an unanchored regex ({@code |token|} has to match
     * mid-string), and neither MongoDB nor PostgreSQL can use a btree index for
     * one. The scoped listing is therefore a scan.
     * <p>
     * That is not a regression — the type predicate this store has always applied
     * ({@code "eddi://" + type + ".*"}) is a regex scan too, so the access group
     * adds predicates to a scan rather than turning an indexed lookup into one —
     * but it is a real ceiling on a collection shared with conversation
     * descriptors. Making it index-backed means storing the tokens as an
     * <em>array</em> and querying with {@code $in} / a GIN index, which needs
     * {@link IResourceFilter} to grow an operator beyond "string means regex".
     * Worth doing; deliberately not done blind, since the PostgreSQL half cannot be
     * verified without a PostgreSQL to run it on.
     */
    public static final String FIELD_ACCESS_INDEX = "accessIndex";

    /**
     * Every field this store filters or sorts on. Passed to the storage factory so
     * BOTH backends index them — MongoDB as ascending single-field indexes,
     * PostgreSQL as expression indexes on the shared {@code resources} table.
     * <p>
     * These were declared by the (now dead) MongoDB-specific descriptor store and
     * were lost when the DB-agnostic store replaced it, leaving every descriptor
     * listing as a full scan with a regex and a text sort on top.
     */
    private static final String[] INDEXED_FIELDS = {FIELD_RESOURCE, FIELD_USER_ID, FIELD_NAME, FIELD_AGENT_NAME, FIELD_DESCRIPTION,
            FIELD_LAST_MODIFIED, FIELD_DELETED, FIELD_ORIGIN_ID, FIELD_ACCESS_INDEX};

    /**
     * The fields a listing's search looks in, in order — and the fields a storage
     * that can ({@link ISubstringSearchIndexing}) indexes for substring search.
     */
    private static final String[] SEARCHED_FIELDS = {FIELD_USER_ID, FIELD_NAME, FIELD_AGENT_NAME, FIELD_DESCRIPTION, FIELD_RESOURCE};

    private final ModifiableHistorizedResourceStore<T> descriptorResourceStore;
    private final IResourceStorage<T> resourceStorage;
    /** Built on first use by {@link #readDescriptorFromPrimary}. */
    private volatile HistorizedResourceStore<T> primaryDescriptorStore;

    public DescriptorStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, Class<T> documentType) {
        this(storageFactory, documentBuilder, documentType, COLLECTION_DESCRIPTORS);
    }

    public DescriptorStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, Class<T> documentType, String collectionName) {
        this.resourceStorage = storageFactory.create(collectionName, documentBuilder, documentType, INDEXED_FIELDS);
        this.descriptorResourceStore = new ModifiableHistorizedResourceStore<>(resourceStorage);
        if (resourceStorage instanceof ISubstringSearchIndexing searchable) {
            // The fields a listing's search box looks in (readDescriptorsRestricted).
            searchable.indexForSubstringSearch(SEARCHED_FIELDS);
        }
    }

    @Override
    public List<T> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return readDescriptors(type, filter, index, limit, includeDeleted, null);
    }

    /**
     * As {@link #readDescriptors(String, String, Integer, Integer, boolean)}, with
     * an extra group of filters ANDed into the query.
     * <p>
     * Used to restrict a listing to what the caller may see. The restriction is
     * applied <em>in the query</em>, not to the returned page: filtering afterwards
     * would return short pages and force the kind of scan-budgeted back-fill
     * {@code RestConversationStore} still has to do for conversations, whose owner,
     * state and orphan checks depend on the conversation memory.
     * <p>
     * The parameter is a raw {@code QueryFilters} rather than the
     * {@code AccessScope} that produces it, so this package keeps knowing nothing
     * about the security model — {@code DocumentDescriptorStore} does the
     * conversion.
     *
     * @param accessRestriction
     *            an additional filter group, or {@code null} for no restriction
     */
    public List<T> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted,
                                   IResourceFilter.QueryFilters accessRestriction)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return readDescriptors(type, filter, index, limit, includeDeleted, accessRestriction, null);
    }

    /**
     * As above, with a further AND-ed group — used to narrow a listing to one
     * space.
     *
     * @param extraRestriction
     *            an additional filter group, or {@code null}
     */
    public List<T> readDescriptors(String type, String filter, Integer index, Integer limit, boolean includeDeleted,
                                   IResourceFilter.QueryFilters accessRestriction, IResourceFilter.QueryFilters extraRestriction)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        List<IResourceFilter.QueryFilters> restrictions = new LinkedList<>();
        restrictions.add(accessRestriction);
        restrictions.add(extraRestriction);
        return readDescriptorsRestricted(type, filter, index, limit, includeDeleted, restrictions);
    }

    /**
     * As above, with any number of further AND-ed groups. The conversation listing
     * uses it to push its field filters into the query, so that a page of
     * descriptors is a page of candidates rather than of everything.
     *
     * @param restrictions
     *            additional filter groups; {@code null} entries and empty groups
     *            are ignored, and so is a {@code null} list
     */
    public List<T> readDescriptorsRestricted(String type, String filter, Integer index, Integer limit, boolean includeDeleted,
                                             List<IResourceFilter.QueryFilters> restrictions)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        List<IResourceFilter.QueryFilter> queryFiltersRequired = new LinkedList<>();
        queryFiltersRequired.add(new IResourceFilter.QueryFilter(FIELD_RESOURCE, resourceTypePrefixPattern(type)));
        // includeDeleted is an INCLUSION flag, not an equality filter: true means "do
        // not constrain on `deleted` at all" (live AND soft-deleted), false means live
        // only. It previously added eq(deleted, includeDeleted), so includeDeleted=true
        // matched ONLY soft-deleted descriptors — making a scan and a purge that
        // differed on the flag operate on disjoint sets.
        if (!includeDeleted) {
            queryFiltersRequired.add(new IResourceFilter.QueryFilter(FIELD_DELETED, false));
        }
        IResourceFilter.QueryFilters required = new IResourceFilter.QueryFilters(queryFiltersRequired);

        List<IResourceFilter.QueryFilter> queryFiltersOptional = new LinkedList<>();
        if (filter != null) {
            // A literal substring search, which each backend runs in its cheapest form
            // (see IResourceFilter.Contains) — not a .*<text>.* regex.
            var contains = new IResourceFilter.Contains(StringUtilities.searchText(filter));
            for (String field : SEARCHED_FIELDS) {
                queryFiltersOptional.add(new IResourceFilter.QueryFilter(field, contains));
            }
        }

        int effectiveLimit = IDescriptorStore.resolveDescriptorLimit(limit);
        int skip;
        if (index != null && index > 0) {
            long skipLong = (long) index * effectiveLimit;
            skip = (int) Math.min(skipLong, Integer.MAX_VALUE);
        } else {
            skip = 0;
        }

        // Groups are always ANDed together, so appending the access restriction as its
        // own group narrows the result without disturbing how the optional text filter
        // ORs within itself.
        List<IResourceFilter.QueryFilters> filterGroups = new LinkedList<>();
        filterGroups.add(required);
        if (!queryFiltersOptional.isEmpty()) {
            filterGroups.add(new IResourceFilter.QueryFilters(IResourceFilter.QueryFilters.ConnectingType.OR, queryFiltersOptional));
        }
        if (restrictions != null) {
            for (IResourceFilter.QueryFilters restriction : restrictions) {
                if (restriction != null && !restriction.getQueryFilters().isEmpty()) {
                    filterGroups.add(restriction);
                }
            }
        }
        IResourceFilter.QueryFilters[] allFilters = filterGroups.toArray(new IResourceFilter.QueryFilters[0]);

        // Use the storage-level findResources for database-agnostic querying
        List<IResourceStore.IResourceId> matchingIds = resourceStorage.findResources(allFilters, FIELD_LAST_MODIFIED, skip, effectiveLimit);

        if (matchingIds.size() >= IResourceStorage.MAX_RESULT_LIMIT) {
            // Never truncate silently — a short list that looks complete is
            // exactly the bug the explicit NO_LIMIT contract exists to prevent.
            // `type` reaches this method from a @QueryParam, so it is sanitized
            // before it is logged (CWE-117).
            LOGGER.warnv("Descriptor query for type ''{0}'' hit the internal {1}-result ceiling — the returned list is "
                    + "INCOMPLETE and features reading this type will silently miss entries. This query needs to page.",
                    sanitize(type), IResourceStorage.MAX_RESULT_LIMIT);
        }

        return readAll(matchingIds);
    }

    /**
     * Materialise the matched ids in one batch round trip.
     * <p>
     * This used to issue one {@code read()} per id — up to
     * {@link IResourceStorage#MAX_RESULT_LIMIT} of them for a single listing. Every
     * id here came out of a query against the CURRENT collection at its current
     * version, so a plain batch read of current rows returns the same documents the
     * per-id reads did.
     */
    private List<T> readAll(List<IResourceStore.IResourceId> resourceIds) throws IResourceStore.ResourceStoreException {
        List<T> ret = new LinkedList<>();
        if (resourceIds.isEmpty()) {
            return ret;
        }
        for (IResourceStorage.IResource<T> resource : resourceStorage.readMany(resourceIds)) {
            try {
                ret.add(resource.getData());
            } catch (IOException e) {
                String message = String.format("Unable to deserialize descriptor (id=%s, version=%s)", resource.getId(), resource.getVersion());
                throw new IResourceStore.ResourceStoreException(message, e);
            }
        }
        return ret;
    }

    @Override
    public T readDescriptor(String resourceId, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return descriptorResourceStore.read(resourceId, version);
    }

    /**
     * {@link #readDescriptor}, served by the authoritative copy
     * ({@link IResourceStorage#primaryReads()}: the replica-set primary on MongoDB)
     * rather than the nearest member, which may not have applied a descriptor
     * written a moment ago. For a caller that acts on a missing descriptor as
     * final.
     */
    public T readDescriptorFromPrimary(String resourceId, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        HistorizedResourceStore<T> primary = primaryDescriptorStore;
        if (primary == null) {
            IResourceStorage<T> storage = resourceStorage.primaryReads();
            primary = storage == resourceStorage ? descriptorResourceStore : new HistorizedResourceStore<>(storage);
            primaryDescriptorStore = primary;
        }
        return primary.read(resourceId, version);
    }

    /**
     * The ids of the descriptors of which a current or an archived version,
     * soft-deleted ones included, holds {@code value} in {@code field}. Read from
     * the primary.
     */
    public Set<String> findIdsByField(String field, String value) {
        IResourceStorage<T> primary = resourceStorage.primaryReads();
        Set<String> ids = new LinkedHashSet<>();
        primary.findResourceIdsContainingAny(field, List.of(value)).forEach(id -> ids.add(id.getId()));
        primary.findHistoryResourceIdsContainingAny(field, List.of(value)).forEach(id -> ids.add(id.getId()));
        return ids;
    }

    /**
     * The current version of a descriptor or, when it was soft-deleted, the version
     * that was deleted; {@code null} when no version is left. Read from the
     * primary.
     */
    public T readNewestFromPrimary(String resourceId) throws IResourceStore.ResourceStoreException {
        Map.Entry<Integer, T> current = descriptorResourceStore.readCurrentOnPrimary(resourceId);
        if (current != null) {
            return current.getValue();
        }
        IResourceStorage.IHistoryResource<T> archived = resourceStorage.primaryReads().readHistoryLatest(resourceId);
        try {
            return archived == null ? null : archived.getData();
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Unable to deserialize descriptor (id=%s)".formatted(resourceId), e);
        }
    }

    @Override
    public T readDescriptorWithHistory(String resourceId, Integer version)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return descriptorResourceStore.readIncludingDeleted(resourceId, version);
    }

    public Integer updateDescriptor(String resourceId, Integer version, T documentDescriptor)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        return descriptorResourceStore.update(resourceId, version, documentDescriptor);
    }

    public void setDescriptor(String resourceId, Integer version, T documentDescriptor)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        descriptorResourceStore.set(resourceId, version, documentDescriptor);
    }

    /**
     * Writes the next version of a descriptor, computed from the row it supersedes:
     * see
     * {@link ModifiableHistorizedResourceStore#update(String, Integer, UnaryOperator)}.
     */
    public Integer updateDescriptor(String resourceId, Integer version, UnaryOperator<T> change)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        return descriptorResourceStore.update(resourceId, version, change);
    }

    /**
     * Rewrites a descriptor version, current or historic, in place, only while the
     * stored row is the one {@code change} was applied to: see
     * {@link ModifiableHistorizedResourceStore#modify}.
     */
    public T rewriteDescriptor(String resourceId, Integer version, UnaryOperator<T> change)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        try {
            return descriptorResourceStore.modify(resourceId, version, change, false);
        } catch (IResourceStore.ResourceModifiedException e) {
            throw new IllegalStateException("Only a write of the current version is refused as stale", e);
        }
    }

    /**
     * {@link #rewriteDescriptor} of the current version only: one that has moved on
     * is refused.
     */
    public T modifyDescriptor(String resourceId, Integer version, UnaryOperator<T> change)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        return descriptorResourceStore.modify(resourceId, version, change, true);
    }

    /**
     * Stamps {@code lastModifiedOn} on the live descriptor with one update, without
     * reading it first or rewriting any other field, and never to an earlier time
     * than it holds (see {@link IResourceStorage#raiseNumberField}).
     *
     * @return {@code false} when there is no live descriptor (deleted, or never
     *         written)
     * @throws UnsupportedOperationException
     *             when the storage backend cannot update a single field
     */
    public boolean touchLastModified(String resourceId, long epochMillis) {
        return resourceStorage.raiseNumberField(resourceId, FIELD_LAST_MODIFIED, epochMillis);
    }

    /**
     * Sets top-level fields of the live descriptor in one conditional update,
     * without reading it first or rewriting any other field (see
     * {@link IResourceStorage#setFieldsIf}).
     *
     * @return {@code false} when there is no live descriptor or the guard did not
     *         hold
     * @throws UnsupportedOperationException
     *             when the storage backend cannot update single fields
     */
    public boolean setFieldsIf(String resourceId, Map<String, Object> fields, String guardField, Collection<String> allowedGuardValues) {
        return resourceStorage.setFieldsIf(resourceId, fields, guardField, allowedGuardValues);
    }

    public void createDescriptor(String resourceId, Integer version, T documentDescriptor) throws IResourceStore.ResourceStoreException {
        descriptorResourceStore.createNew(resourceId, version, documentDescriptor);
    }

    public void deleteDescriptor(String resourceId, Integer version)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        descriptorResourceStore.delete(resourceId, version);
    }

    public void deleteAllDescriptor(String resourceId) {
        descriptorResourceStore.deleteAllPermanently(resourceId);
    }

    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return descriptorResourceStore.getCurrentResourceId(id);
    }

    /**
     * Rewrites, in place and without creating a version, every descriptor row —
     * current and history, soft-deleted ones included — in which one of the given
     * fields holds one of its values (a dotted path descends into arrays,
     * {@code grants.subject}). {@code rewrite} returns the new content, or
     * {@code null} to leave a row alone.
     * <p>
     * Current rows first, then history rows (a history row keeps its deleted flag)
     * — and the whole round is repeated until one rewrites nothing. A row that
     * moved into history between the lookup and the write is found by the history
     * pass; a new current version saved meanwhile (by anyone: an update carries the
     * owner over) is found by the next round, which looks the rows up again. After
     * {@value #MAX_REWRITE_ROUNDS} rounds that still found work the store is
     * refused, so a caller such as GDPR erasure reports its step incomplete and is
     * re-run rather than reporting success. Used by GDPR erasure, which must reach
     * every row that names a person, not only the readable ones.
     * <p>
     * Every write, current and history, lands only while the stored row is still
     * the one that was read ({@link IResourceStorage#replaceIfUnchanged}). A
     * version or a {@value #FIELD_LAST_MODIFIED} check is not enough: two erasures
     * of different people named on one row change neither, and the second
     * replacement, built from the older snapshot, would put the first person back —
     * unnoticed, because each erasure only looks for its own person. The same holds
     * for a share revoked while the row was being rewritten. A row that changed is
     * counted as pending, and the next round reads it again and applies
     * {@code rewrite} to what is stored now.
     *
     * @return how many rows were rewritten
     */
    public long rewriteMatching(Map<String, ? extends Collection<String>> fieldValues, UnaryOperator<T> rewrite)
            throws IResourceStore.ResourceStoreException {
        long rewritten = 0;
        for (int round = 1; round <= MAX_REWRITE_ROUNDS; round++) {
            long[] work = rewriteRound(fieldValues, rewrite);
            rewritten += work[0];
            if (work[0] == 0 && work[1] == 0) {
                return rewritten;
            }
        }
        throw new IResourceStore.ResourceStoreException("Descriptor rows kept changing while they were rewritten (" + MAX_REWRITE_ROUNDS
                + " rounds); " + rewritten + " rewritten so far. Run it again.");
    }

    /**
     * Rounds of {@link #rewriteMatching} before it gives up on a store that keeps
     * changing.
     */
    static final int MAX_REWRITE_ROUNDS = 5;

    /**
     * One current pass and one history pass.
     *
     * @return rows rewritten, and rows that moved on before they could be written
     */
    private long[] rewriteRound(Map<String, ? extends Collection<String>> fieldValues, UnaryOperator<T> rewrite)
            throws IResourceStore.ResourceStoreException {
        long rewritten = 0;
        long movedOn = 0;
        try {
            Set<String> seen = new HashSet<>();
            for (var entry : fieldValues.entrySet()) {
                for (IResourceStore.IResourceId id : resourceStorage.findResourceIdsContainingAny(entry.getKey(), entry.getValue())) {
                    if (!seen.add(id.getId() + "#" + id.getVersion())) {
                        continue;
                    }
                    IResourceStorage.IResource<T> current = resourceStorage.read(id.getId(), id.getVersion());
                    T replacement = current == null ? null : rewrite.apply(current.getData());
                    if (replacement == null) {
                        continue;
                    }
                    if (resourceStorage.replaceIfUnchanged(resourceStorage.newResource(id.getId(), id.getVersion(), replacement), current)) {
                        rewritten++;
                    } else {
                        // Changed, or archived since the lookup: the history pass below
                        // finds an archived one there, and the next round reads it again.
                        movedOn++;
                    }
                }
            }
            seen.clear();
            for (var entry : fieldValues.entrySet()) {
                for (IResourceStore.IResourceId id : resourceStorage.findHistoryResourceIdsContainingAny(entry.getKey(), entry.getValue())) {
                    if (!seen.add(id.getId() + "#" + id.getVersion())) {
                        continue;
                    }
                    IResourceStorage.IHistoryResource<T> history = resourceStorage.readHistory(id.getId(), id.getVersion());
                    T replacement = history == null ? null : rewrite.apply(history.getData());
                    if (replacement == null) {
                        continue;
                    }
                    var rewrittenRow = resourceStorage.newHistoryResourceFor(resourceStorage.newResource(id.getId(), id.getVersion(), replacement),
                            history.isDeleted());
                    if (resourceStorage.replaceHistoryIfUnchanged(rewrittenRow, history)) {
                        rewritten++;
                    } else {
                        // Changed or removed since the read: the next round looks again,
                        // and a removed row is simply not found then.
                        movedOn++;
                    }
                }
            }
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
        return new long[]{rewritten, movedOn};
    }

    /**
     * The pattern selecting descriptors of one resource type: an anchored prefix
     * match on the {@code resource} URI, with {@code type} taken literally.
     * <p>
     * {@code type} reaches this from a query parameter, and it used to be pasted
     * into an unanchored regex as-is - so a caller could send a catastrophically
     * backtracking pattern (ReDoS), a syntactically broken one (a 500), or one that
     * matched every descriptor of every type in a full scan, conversations
     * included. String filters are regexes on both backends, so the value is
     * escaped rather than {@code Pattern.quote}d: PostgreSQL's {@code ~} does not
     * understand {@code \Q...\E}.
     */
    static String resourceTypePrefixPattern(String type) {
        return "^" + StringUtilities.escapeRegexChars("eddi://" + type);
    }

    /**
     * Exact match: {@code originId} comes from an archive's file names, and was
     * pasted into a regex unescaped and unanchored, so a crafted name matched other
     * resources' descriptors - which a merge import would then update. An escaped
     * {@code ^...$} regex is not enough either: on MongoDB {@code $} also matches
     * before a final newline, so {@code name} would select {@code name\n}. Hence an
     * equality filter, not a pattern.
     */
    @Override
    public List<T> findByOriginId(String originId) throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        List<IResourceFilter.QueryFilter> queryFilters = new LinkedList<>();
        queryFilters.add(IResourceFilter.QueryFilter.exact(FIELD_ORIGIN_ID, String.valueOf(originId)));
        queryFilters.add(new IResourceFilter.QueryFilter(FIELD_DELETED, false));
        IResourceFilter.QueryFilters required = new IResourceFilter.QueryFilters(queryFilters);

        // Every match, not the first ten: callers pick the descriptor the caller may
        // merge into (workspace, EDIT) from this list, so a cap applied before that
        // filter could drop the caller's own resource behind ten foreign ones and make
        // an import create a duplicate instead of updating it.
        List<IResourceStore.IResourceId> matchingIds = resourceStorage.findResources(new IResourceFilter.QueryFilters[]{required},
                FIELD_LAST_MODIFIED, 0, IResourceStorage.MAX_RESULT_LIMIT);

        return readAll(matchingIds);
    }
}
