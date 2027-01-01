/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Backend-facing half of the versioned store contract: raw persistence of
 * resource revisions and their history, without the validation or interception
 * {@link IResourceStore} adds on top.
 * <p>
 * Implementations are database-specific (MongoDB by default, PostgreSQL as an
 * alternative) and are obtained through {@link IResourceStorageFactory} rather
 * than injected directly. Reads are version-addressed, {@link #store} appends a
 * revision, and history is written separately so a superseded revision stays
 * retrievable.
 * <p>
 * {@link #MAX_RESULT_LIMIT} and {@link #resolveLimit} live here so every
 * backend clamps unbounded queries identically.
 *
 * @param <T>
 *            the configuration model being stored
 */
public interface IResourceStorage<T> {

    /**
     * Hard safety ceiling for any single {@link #findResources} query. Applies even
     * when the caller asks for "no limit" — an unbounded query against a large
     * collection is a memory risk, so the storage layer never returns more than
     * this many ids in one call.
     * <p>
     * Callers that must be exhaustive on collections this large have to page (see
     * {@code RestOrphanAdmin} for the pattern).
     */
    int MAX_RESULT_LIMIT = 10_000;

    /**
     * Resolve a caller-supplied limit into the concrete number of rows a backend
     * should fetch.
     * <p>
     * {@code limit <= 0} is the explicit "no caller-imposed limit" sentinel and
     * resolves to {@link #MAX_RESULT_LIMIT}; a positive limit is honoured but still
     * clamped to the ceiling. Shared by every backend so the two implementations
     * cannot drift apart.
     *
     * @param limit
     *            the caller-supplied limit ({@code <= 0} means unlimited)
     * @return a positive row count, never above {@link #MAX_RESULT_LIMIT}
     */
    static int resolveLimit(int limit) {
        return limit < 1 ? MAX_RESULT_LIMIT : Math.min(limit, MAX_RESULT_LIMIT);
    }

    /**
     * Guards {@link #raiseNumberField}: the name becomes part of a MongoDB update
     * path and a PostgreSQL JSON path, so only plain top-level names are accepted.
     */
    static void requireTopLevelFieldName(String fieldName) {
        if (fieldName == null || !fieldName.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("Not a top-level field name: " + fieldName);
        }
    }

    /**
     * A view of this storage whose reads are served by the authoritative copy of
     * the data (the replica-set primary on MongoDB). The MongoDB client reads from
     * the primary by default too ({@code PersistenceModule}); a caller that acts on
     * the <em>latest</em> write (a credential's allow-list just narrowed, say) asks
     * for this view explicitly for the reads that decide it, so it stays correct if
     * that default ever moves. Writes through the view behave exactly as through
     * this storage.
     * <p>
     * The default returns {@code this}: a backend with no replicas has nothing
     * fresher to offer.
     */
    default IResourceStorage<T> primaryReads() {
        return this;
    }

    IResource<T> newResource(T content) throws IOException;

    IResource<T> newResource(String id, Integer version, T content) throws IOException;

    void store(IResource<T> resource);

    void createNew(IResource<T> resource);

    IResource<T> read(String id, Integer version);

    /**
     * {@link #read} from the authoritative copy: a storage that reads from replicas
     * answers from the primary, so a change another node just stored is not missed.
     * Defaults to {@link #read} for a storage that has no replicas to lag.
     */
    default IResource<T> readFromPrimary(String id, Integer version) {
        return read(id, version);
    }

    /**
     * Batch counterpart of {@link #read(String, Integer)}.
     * <p>
     * Exists so listing code does not have to issue one round trip per id. The
     * default implementation is the naive N+1 loop and is only there so backends
     * that cannot batch keep working; every backend that can express an
     * {@code IN (...)} should override it.
     * <p>
     * Contract: the returned list is in the <b>same order</b> as {@code ids}, and
     * entries that no longer exist (or whose version no longer matches) are
     * silently skipped — so the result may be shorter than the input.
     *
     * @param ids
     *            the resource ids (with versions) to read
     * @return the resources, in request order, missing ones omitted
     */
    default List<IResource<T>> readMany(List<IResourceStore.IResourceId> ids) {
        List<IResource<T>> resources = new ArrayList<>(ids.size());
        for (IResourceStore.IResourceId id : ids) {
            IResource<T> resource = read(id.getId(), id.getVersion());
            if (resource != null) {
                resources.add(resource);
            }
        }
        return resources;
    }

    void remove(String id);

    void removeAllPermanently(String id);

    /**
     * Removes the current row only while every listed field matches, decided inside
     * the one delete; {@code null} means the field must be absent, as in
     * {@link #storeIfFieldsEqual}. History rows are not touched.
     *
     * @return whether the row was removed
     * @throws IllegalArgumentException
     *             when {@code expectedFields} is null or empty
     */
    default boolean removeIfFieldsEqual(String id, Map<String, String> expectedFields) {
        throw new UnsupportedOperationException("removeIfFieldsEqual is not implemented by " + getClass().getName());
    }

    /**
     * Removes {@code id}'s version history, but only while {@code id} has no
     * current version — unlike {@link #removeAllPermanently}, it never removes a
     * current version. For finishing a permanent delete that removed the current
     * version and then failed: a retry that runs after the id was written again
     * must not erase what was written.
     * <p>
     * The check reads the authoritative copy (the replica-set primary on MongoDB).
     * PostgreSQL makes the check and the removal one statement; MongoDB, which has
     * no transaction here, checks and then removes, so a write of the same id from
     * another node between the two is not excluded. On one node the per-id lock of
     * {@code HistorizedResourceStore} keeps them apart.
     * <p>
     * The default refuses: only the MongoDB and PostgreSQL backends implement it.
     *
     * @return {@code true} when the id has no current version (its history, if any,
     *         is now gone); {@code false} when it has one, and nothing was removed
     */
    default boolean removeHistoryIfNoCurrentVersion(String id) {
        throw new UnsupportedOperationException("removeHistoryIfNoCurrentVersion is not supported by " + getClass().getSimpleName());
    }

    /**
     * Removes {@code id}'s version history and nothing else, whether or not it has
     * a current version. For an erasure that rewrites the history of a resource
     * which stays: {@link #store(IHistoryResource)} does not overwrite a row that
     * exists.
     * <p>
     * The default refuses: only the MongoDB and PostgreSQL backends implement it.
     */
    default void removeHistory(String id) {
        throw new UnsupportedOperationException("removeHistory is not supported by " + getClass().getSimpleName());
    }

    IHistoryResource<T> readHistory(String id, Integer version);

    IHistoryResource<T> readHistoryLatest(String id);

    IHistoryResource<T> newHistoryResourceFor(IResource<T> resource, boolean deleted);

    void store(IHistoryResource<T> history);

    Integer getCurrentVersion(String id);

    /**
     * Store a new version of a resource only if the current version in the database
     * matches {@code expectedCurrentVersion}.
     * <p>
     * Implementations that support conditional writes should override this method
     * to enforce the check atomically. The default implementation delegates to
     * {@link #store(IResource)} and does <strong>not</strong> provide optimistic
     * locking.
     * <p>
     * Used by {@link ai.labs.eddi.datastore.HistorizedResourceStore#update} for
     * optimistic locking.
     *
     * @param newResource
     *            the resource with the new version to store
     * @param expectedCurrentVersion
     *            the version the caller believes is currently stored
     * @throws IResourceStore.ResourceModifiedException
     *             if the current version no longer matches (concurrent edit)
     */
    default void storeIfCurrentVersion(IResource<T> newResource, int expectedCurrentVersion)
            throws IResourceStore.ResourceModifiedException {
        store(newResource);
    }

    /**
     * Store a new version of a resource only if the JSON field {@code fieldName}
     * currently equals {@code expectedValue}. Atomic compare-and-swap on an
     * arbitrary indexed field (not _version).
     * <p>
     * Zero-match outcomes are distinguished so callers can report honestly:
     * {@link IResourceStore.ResourceNotFoundException} when the resource no longer
     * exists (REST: 404), {@link IResourceStore.ResourceModifiedException} when it
     * exists but the field value did not match (a genuine CAS conflict — REST:
     * 409).
     * <p>
     * There is deliberately NO fallback default: silently degrading a CAS to an
     * unconditional store would defeat every race-hardening built on it. New
     * backends must implement this.
     */
    default void storeIfFieldEquals(IResource<T> newResource, String fieldName, String expectedValue)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        throw new UnsupportedOperationException(
                "storeIfFieldEquals is not implemented by " + getClass().getName()
                        + " — a compare-and-swap must never silently degrade to an unconditional store");
    }

    /**
     * As {@link #storeIfFieldEquals(IResource, String, String)}, but the write also
     * lands when the stored document has <em>no</em> value for {@code fieldName}
     * (the field is absent or JSON {@code null}). For stamping a guard field onto a
     * document written before that field existed: the stored value is still
     * compared inside the one atomic write, so of two writers that both read the
     * field-less document only the first lands — its write stamps the field, and
     * the second then matches neither branch and gets
     * {@link IResourceStore.ResourceModifiedException}. Same zero-match and
     * no-fallback contract as the plain overload.
     */
    default void storeIfFieldEqualsOrMissing(IResource<T> newResource, String fieldName, String expectedValue)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        throw new UnsupportedOperationException(
                "storeIfFieldEqualsOrMissing is not implemented by " + getClass().getName()
                        + " — a compare-and-swap must never silently degrade to an unconditional store");
    }

    /**
     * As {@link #storeIfFieldEquals(IResource, String, String)}, but comparing a
     * JSON <em>number</em> field. A separate overload because the two backends
     * disagree about text-comparing numbers: PostgreSQL's {@code data ->> field}
     * renders a JSON number as text so {@code "3"} matches, but MongoDB's typed
     * BSON equality never matches an int64 against a string — a string-typed CAS on
     * a numeric field would "work" on one backend and silently never match on the
     * other. Used by the shared-artifact store's version CAS (I17).
     * <p>
     * Same no-fallback contract as the String overload.
     */
    default void storeIfFieldEquals(IResource<T> newResource, String fieldName, long expectedValue)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        throw new UnsupportedOperationException(
                "storeIfFieldEquals(long) is not implemented by " + getClass().getName()
                        + " — a compare-and-swap must never silently degrade to an unconditional store");
    }

    /**
     * As {@link #storeIfFieldEquals(IResource, String, String)}, but the write
     * lands only when <em>every</em> listed field matches, evaluated inside the one
     * atomic write. A {@code null} expected value means the field must be absent
     * (or JSON {@code null}). For compare-and-swaps that must bind to more than one
     * fact at once — e.g. "still in state X <em>and</em> still the pause with id Y"
     * — where a single-field CAS lets a stale writer through after the first field
     * has been moved away and back (ABA). Same zero-match and no-fallback contract
     * as the single-field overload.
     */
    default void storeIfFieldsEqual(IResource<T> newResource, Map<String, String> expectedFields)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        throw new UnsupportedOperationException(
                "storeIfFieldsEqual is not implemented by " + getClass().getName()
                        + " — a compare-and-swap must never silently degrade to an unconditional store");
    }

    /**
     * Archive {@code history} and apply the version-checked update as ONE unit of
     * work.
     * <p>
     * {@link ai.labs.eddi.datastore.HistorizedResourceStore#update} previously
     * issued the two writes back to back: a crash in between left the old version
     * archived twice-over or the new version stored without its predecessor
     * archived. Backends that have transactions must override this and run both
     * statements inside one.
     * <p>
     * The default is the historical sequential behaviour — history FIRST, so a
     * failure of the second write can never lose the archived predecessor.
     *
     * @param history
     *            the archived predecessor
     * @param newResource
     *            the new version to store
     * @param expectedCurrentVersion
     *            the version the caller believes is currently stored
     * @throws IResourceStore.ResourceModifiedException
     *             if the current version no longer matches (concurrent edit)
     */
    default void storeHistoryAndUpdate(IHistoryResource<T> history, IResource<T> newResource, int expectedCurrentVersion)
            throws IResourceStore.ResourceModifiedException {
        store(history);
        storeIfCurrentVersion(newResource, expectedCurrentVersion);
    }

    /**
     * As {@link #storeHistoryAndUpdate}, but the update lands only while the
     * current row is still exactly what {@code expected} - a row returned by
     * {@link #read} - holds, and {@code expected} is what is archived.
     * <p>
     * For a document whose current version is also rewritten in place (a
     * descriptor: sharing, renames, GDPR erasure): the version alone does not tell
     * such a rewrite apart, and a successor built from the older content would undo
     * it.
     *
     * @return {@code false} when the current row changed, moved on or is gone; the
     *         current row is then untouched
     */
    default boolean storeHistoryAndUpdateIfUnchanged(IResource<T> newResource, IResource<T> expected) {
        throw new UnsupportedOperationException(
                "storeHistoryAndUpdateIfUnchanged is not implemented by " + getClass().getName());
    }

    /**
     * Archive {@code history} (flagged deleted) and remove the current row - but
     * only while the current row is still at {@code expectedCurrentVersion} - as
     * ONE unit of work.
     * <p>
     * Non-atomically, a crash between the two writes leaves an archived-as-deleted
     * row while the live row is still present — the resource looks deleted in
     * history and alive in the current collection at the same time.
     * <p>
     * The version predicate is what makes a delete safe against an update racing
     * it. Removing by id alone, a delete that read version N erased the version N+1
     * an update had just committed — never archived, so gone for good — and its
     * tombstone for N lost the insert race to the update's non-deleted history row
     * of N, so the resource then looked neither live nor deleted.
     * <p>
     * There is no default: a conditional delete must never silently degrade to an
     * unconditional one.
     *
     * @param history
     *            the archived, deleted-flagged version
     * @param id
     *            the resource id to remove from the current collection
     * @param expectedCurrentVersion
     *            the version the caller read and means to delete
     * @throws IResourceStore.ResourceModifiedException
     *             if the resource is live at another version; nothing is deleted
     *             and the tombstone is not left behind. A resource that is already
     *             gone is not an error — it is deleted, as asked.
     */
    default void storeHistoryAndRemove(IHistoryResource<T> history, String id, int expectedCurrentVersion)
            throws IResourceStore.ResourceModifiedException {
        throw new UnsupportedOperationException(
                "storeHistoryAndRemove is not implemented by " + getClass().getName()
                        + " — a version-checked delete must never silently degrade to an unconditional one");
    }

    /**
     * Raises one top-level numeric field of the <em>current</em> version of a
     * resource in place, in a single write, leaving every other field and the
     * version untouched: the stored value becomes {@code value} unless it already
     * is a larger number (a value that is not a number is replaced). Nothing is
     * read first and nothing is historized. Monotonic, so two writers that stamp
     * the same resource out of order (a turn that moved to another node, a slow
     * write) cannot move it backwards.
     * <p>
     * For bookkeeping fields such as a descriptor's {@code lastModifiedOn}, which
     * every conversation turn stamps: a read-modify-write costs three reads and a
     * full-document replace, and the replace can overwrite a concurrent edit of any
     * other field with the copy it read. The single update cannot.
     * <p>
     * The value is stored as a JSON number — the format the persistence mapper
     * writes dates in (epoch millis), so range queries and sorts on the field see
     * no difference from a full write.
     *
     * @param fieldName
     *            a top-level field name (letters, digits, underscore)
     * @return {@code false} when there is no current version of {@code id} (it was
     *         deleted or never existed), so nothing was written; {@code true} when
     *         it exists, also when the stored value was already larger
     * @throws UnsupportedOperationException
     *             when the backend cannot do it; callers fall back to a full write
     *             (for a descriptor stamp: a read-modify-write that keeps the
     *             larger value too, but is not atomic; both shipped storages
     *             implement this)
     */
    default boolean raiseNumberField(String id, String fieldName, long value) {
        throw new UnsupportedOperationException(
                "raiseNumberField is not implemented by " + getClass().getName());
    }

    /**
     * Sets top-level fields of the <em>current</em> version of a resource in place,
     * in a single conditional write — like {@link #raiseNumberField}, nothing is
     * read first, nothing is historized, and every other field and the version stay
     * as they are.
     * <p>
     * The condition makes it a compare-and-set: when {@code guardField} is not
     * null, the write happens only if the stored document's {@code guardField} is
     * absent, null, or one of {@code allowedGuardValues}. That is what lets a
     * generated conversation title never overwrite one the owner set, without a
     * read-modify-write that could interleave with the owner's rename.
     *
     * @param fields
     *            top-level field names (letters, digits, underscore) to values,
     *            each a {@link String}, {@link Boolean} or {@code null} (stored as
     *            JSON null); not empty
     * @param guardField
     *            the field the condition reads, or null for an unconditional write
     * @param allowedGuardValues
     *            the stored values of {@code guardField}, besides absent and null,
     *            that admit the write; may be empty
     * @return {@code false} when nothing was written: no current version of
     *         {@code id}, or the condition did not hold
     * @throws UnsupportedOperationException
     *             when the backend cannot do it; callers fall back to a full write
     */
    default boolean setFieldsIf(String id, Map<String, Object> fields, String guardField, Collection<String> allowedGuardValues) {
        throw new UnsupportedOperationException(
                "setFieldsIf is not implemented by " + getClass().getName());
    }

    /**
     * Guards {@link #setFieldsIf}: every name a plain top-level name, every value a
     * string, a boolean or null.
     */
    static void requireSettableFields(Map<String, Object> fields, String guardField) {
        if (fields == null || fields.isEmpty()) {
            throw new IllegalArgumentException("No fields to set");
        }
        fields.forEach((name, value) -> {
            requireTopLevelFieldName(name);
            if (value != null && !(value instanceof String) && !(value instanceof Boolean)) {
                throw new IllegalArgumentException("Field " + name + " must be a string, a boolean or null, got: " + value.getClass().getName());
            }
        });
        if (guardField != null) {
            requireTopLevelFieldName(guardField);
        }
    }

    /**
     * Rewrite an existing history row — the version {@code history} names — in
     * place.
     * <p>
     * {@link #store(IHistoryResource)} is insert-if-absent, which is right for
     * archiving and made every in-place edit of a historized version a silent
     * no-op.
     *
     * @return {@code false} when there is no such history row, so nothing was
     *         written
     */
    default boolean replaceHistory(IHistoryResource<T> history) {
        throw new UnsupportedOperationException(
                "replaceHistory is not implemented by " + getClass().getName());
    }

    /**
     * Replaces the current row only while what is stored is still exactly what
     * {@code expected} - a row returned by {@link #read} - holds, evaluated inside
     * the one atomic write.
     * <p>
     * For a rewrite that changes neither the version nor any revision stamp, such
     * as GDPR erasure: two of them reading the same row both pass a version or
     * stamp check, and the second write would put back what the first removed.
     *
     * @return {@code false} when the row changed or is gone; nothing was written
     */
    default boolean replaceIfUnchanged(IResource<T> replacement, IResource<T> expected) {
        throw new UnsupportedOperationException(
                "replaceIfUnchanged is not implemented by " + getClass().getName());
    }

    /**
     * {@link #replaceHistory}, made conditional like {@link #replaceIfUnchanged}:
     * the history row is replaced only while its content and deleted flag are still
     * those of {@code expected}, a row returned by {@link #readHistory}. It never
     * creates a row.
     *
     * @return {@code false} when the row changed or is gone; nothing was written
     */
    default boolean replaceHistoryIfUnchanged(IHistoryResource<T> history, IHistoryResource<T> expected) {
        throw new UnsupportedOperationException(
                "replaceHistoryIfUnchanged is not implemented by " + getClass().getName());
    }

    /**
     * Find resource IDs where the JSON data contains the given value at the given
     * path. Used by AgentStore/WorkflowStore for "find configs containing resource"
     * queries.
     * <p>
     * {@code jsonPath} is a dot-separated path and every backend MUST traverse it,
     * descending into arrays along the way: {@code workflowSteps.config.uri}
     * matches a document whose {@code workflowSteps} array holds an element with
     * {@code config.uri == value}. A backend that treats the dotted string as a
     * single literal key silently returns nothing forever, which is worse than
     * failing.
     *
     * @param jsonPath
     *            the JSON field/array path (e.g. "workflows",
     *            "workflowSteps.config.uri")
     * @param value
     *            the value to search for within the field
     * @return list of matching resource IDs with their current versions
     */
    default List<IResourceStore.IResourceId> findResourceIdsContaining(String jsonPath, String value) {
        return Collections.emptyList();
    }

    /**
     * Find resource IDs where the JSON data contains the given value at the given
     * path, searching in the history collection as well.
     *
     * @param jsonPath
     *            the JSON field/array path
     * @param value
     *            the value to search for
     * @return list of matching resource IDs with versions from history
     */
    default List<IResourceStore.IResourceId> findHistoryResourceIdsContaining(String jsonPath, String value) {
        return Collections.emptyList();
    }

    /**
     * {@link #findResourceIdsContaining} for several values at once: the ids of
     * current resources holding any of {@code values} at {@code jsonPath}. MongoDB
     * and PostgreSQL answer it with one indexed query (the same indexes as the
     * single-value form); this default asks once per value.
     */
    default List<IResourceStore.IResourceId> findResourceIdsContainingAny(String jsonPath, Collection<String> values) {
        List<IResourceStore.IResourceId> ids = new ArrayList<>();
        values.forEach(value -> ids.addAll(findResourceIdsContaining(jsonPath, value)));
        return ids;
    }

    /** {@link #findHistoryResourceIdsContaining} for several values at once. */
    default List<IResourceStore.IResourceId> findHistoryResourceIdsContainingAny(String jsonPath, Collection<String> values) {
        List<IResourceStore.IResourceId> ids = new ArrayList<>();
        values.forEach(value -> ids.addAll(findHistoryResourceIdsContaining(jsonPath, value)));
        return ids;
    }

    /**
     * Filter and paginate resources by field values, with optional regex matching.
     * Used by DescriptorStore for listing/searching descriptors.
     *
     * @param filters
     *            the filter criteria (field/value pairs, strings are treated as
     *            regex unless built with
     *            {@link IResourceFilter.QueryFilter#exact(String, String)})
     * @param sortField
     *            field to sort by (descending)
     * @param skip
     *            number of results to skip
     * @param limit
     *            maximum number of results; {@code <= 0} means "no caller-imposed
     *            limit" and returns up to {@link #MAX_RESULT_LIMIT}.
     *            Implementations must resolve this through
     *            {@link #resolveLimit(int)}.
     * @return list of matching resource IDs
     */
    default List<IResourceStore.IResourceId> findResources(IResourceFilter.QueryFilters[] filters, String sortField, int skip, int limit) {
        return Collections.emptyList();
    }

    interface IResource<T> extends IResourceStore.IResourceId {

        T getData() throws IOException;

    }

    interface IHistoryResource<T> extends IResource<T> {

        boolean isDeleted();

    }
}
