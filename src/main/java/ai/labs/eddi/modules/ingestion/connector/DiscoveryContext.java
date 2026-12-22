/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.connector;

import java.time.Instant;
import java.util.Optional;

/**
 * What a connector discovers against, and where it puts what it finds.
 *
 * <p>
 * Implemented by the framework. Every method may be called from the thread that
 * called {@link SourceConnector#discover} only.
 */
public interface DiscoveryContext {

    /** The run this discovery is part of. */
    SourceContext source();

    /** The partition being discovered. */
    Partition partition();

    /**
     * The cursor the previous discovery of this partition returned, or empty on the
     * first run and after a reset.
     */
    Optional<String> cursor();

    /**
     * When discovery must have stopped, for connectors that do not enforce a time
     * budget of their own. Report {@link StopReason#TIME_LIMIT} when it passes.
     */
    Instant deadline();

    /**
     * What is stored for a document whose vectors are live, so the connector can
     * ask the provider for changes only (a conditional request, a revision
     * comparison). Empty when the document must be read in full — never stored,
     * tombstoned, or the vector store was rebuilt and every document has to be
     * embedded again.
     */
    Optional<KnownVersion> knownVersion(String documentId);

    /**
     * Whether an earlier run stored this document and it is not tombstoned. Unlike
     * {@link #knownVersion}, the answer survives a rebuild: a connector uses it to
     * tell that an unreadable page was part of the source, not to ask for changes
     * only.
     */
    default boolean storedByEarlierRun(String documentId) {
        return knownVersion(documentId).isPresent();
    }

    /**
     * Hands one discovered document to the framework. In this version the framework
     * processes it — fetch, convert, embed, record — before returning, so a
     * connector sees its effects (and its exceptions) at once.
     */
    void accept(WorkItem item);

    /**
     * Reports a failure that discovery met and moved past.
     *
     * @param documentId
     *            the document it concerns, or null when it concerns the source as a
     *            whole — which never counts as evidence about any one document
     * @param location
     *            where it happened, for the log (a URL, a path); may be null
     */
    void reportFailure(String documentId, String location, SourceError error);

    /**
     * Records the cursor discovery would resume from if it stopped now — after a
     * listing or change-feed page, once every document of that page has gone
     * through {@link #accept}.
     *
     * <p>
     * What makes a backfill larger than one run resumable: the next run starts from
     * the last checkpoint instead of from the beginning. The framework stores it
     * only while everything accepted for this partition so far is durably settled.
     * Once a document could not be recorded (a transient failure, an embedding that
     * did not land, a document deferred to the next run), the stored cursor stays
     * where it was for the rest of the run, because a change feed never reports
     * that document again. The next run replays from there; documents already
     * ingested come back unchanged and cost no embedding.
     *
     * <p>
     * Never call it with a cursor that covers documents not yet handed over. The
     * value returned in {@link DiscoveryResult#nextCursor()} is a final checkpoint
     * under the same rule. A preview stores nothing.
     */
    default void checkpoint(String cursor) {
        // A framework that stores no cursors has nothing to do.
    }

    /**
     * Whether the knowledge base holds anything this source ingested before,
     * tombstoned documents included.
     *
     * <p>
     * For a connector that can start a change feed "from now" instead of listing
     * (Graph's {@code token=latest}). That is only safe for a source that never
     * ingested anything. Once it has, a missing cursor means a reset, an expired
     * token or a full resync, and starting from now would silently skip every
     * change since the last good cursor.
     */
    default boolean hasIngestedDocuments() {
        return true;
    }

    /**
     * Reports a document discovery found and deliberately did not hand over — a
     * format nothing can read, a name the source excludes, a file over the size
     * limit. Counted as skipped, not as failed: a drive full of images is not a
     * drive full of errors. The document is not recorded as seen, so one that was
     * ingested before and is now skipped is reconciled like any other absence.
     *
     * @param reason
     *            for the log; never a credential
     */
    default void reportSkipped(String documentId, String reason) {
        // A framework that does not count skips loses nothing but the number.
    }

    /**
     * What this source's configured scope resolved to, as the connector last
     * recorded it with {@link #recordResolvedScope} — an opaque string only the
     * connector reads. A Google Drive source keeps the folder id each configured
     * path resolved to, so a folder renamed later stays in scope. Empty when
     * nothing was recorded, or for a framework that keeps no such state.
     */
    default Optional<String> resolvedScope() {
        return Optional.empty();
    }

    /**
     * Records what the scope resolved to, in the source's ingestion state — never
     * in its configuration. Ignored for a preview, which writes nothing.
     */
    default void recordResolvedScope(String resolvedScope) {
        // A framework that keeps no state resolves again on every run.
    }

    /**
     * Whether the framework wants discovery to stop: the run was cancelled or
     * superseded, or a budget was spent. Checked between documents; a connector
     * that sees true returns with {@link StopReason#CANCELLED} and
     * {@link Coverage#PARTIAL}.
     */
    boolean isCancelled();
}
