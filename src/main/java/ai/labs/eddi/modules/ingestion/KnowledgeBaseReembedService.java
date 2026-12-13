/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseStorageGuard;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory.RemovalOutcome;
import ai.labs.eddi.modules.rag.KnowledgeBaseFailureRedactor;
import ai.labs.eddi.modules.rag.RagFailures;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.utils.LogSanitizer;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Makes a knowledge base's vectors again, in the embedding space it is now
 * configured for.
 *
 * <p>
 * What a changed embedding model needs is not an edit but a rebuild: every
 * vector in the store was made by the old model and means nothing next to the
 * new one. The order is chosen so that a crash at any point leaves the
 * knowledge base refillable, never empty with an ingestion state that says
 * "unchanged":
 * <ol>
 * <li>take the knowledge base's re-embed claim
 * ({@link VectorSpaceGuard#claimReembed}): exclusive on every node, held until
 * the re-embed returns, and expiring so a node that dies cannot block the
 * knowledge base for good. A second re-embed while one holds it is refused
 * ({@link #CODE_REEMBED_IN_PROGRESS}), not queued. It is what excludes two
 * re-embeds of a knowledge base that has no sources, and what keeps the first
 * of two re-embeds from resetting the record while the second is still removing
 * vectors;</li>
 * <li>refuse what cannot be done safely (another knowledge base keeps the same
 * chunks; the new settings cannot embed; the store would refuse vectors of the
 * new size — measured with one embedding call and, for a collection store, one
 * search with that vector);</li>
 * <li>claim every source's run slot, so nothing runs while the vectors go (a
 * run in flight anywhere refuses the whole operation, and nothing has been
 * changed);</li>
 * <li><b>mark the vector-space record "rebuilding"</b>
 * ({@link VectorSpaceGuard#markRebuilding}), durably: every node refuses search
 * and ingest from here until the record is reset, also after a crash;</li>
 * <li><b>forget every source's content hashes</b>
 * ({@link IIngestionStateStore#invalidateContent}): from here a run, scheduled
 * or manual, embeds everything again whatever happens next;</li>
 * <li>remove the knowledge base's vectors — for a pgvector table that changes
 * its size, by dropping the whole table in one locked transaction, refused as a
 * whole when it is busy — record the configured space (which clears the mark),
 * and per source forget the state and start an ordinary run. Those runs are the
 * background run with status: they appear in each source's run history.</li>
 * </ol>
 * A refusal before anything was removed takes the mark back; a failure in the
 * middle of a delete leaves it, so the knowledge base is refused, with the
 * advice to re-embed again, instead of answering from what is left.
 *
 * <p>
 * What it cannot rebuild is reported, not hidden. Text sent through
 * {@code POST /ingest} is embedded and then dropped — EDDI keeps no copy — so
 * it goes with the old vectors and has to be sent again. Uploaded files are
 * kept and web pages are fetched again, so those sources come back by
 * themselves.
 */
@ApplicationScoped
public class KnowledgeBaseReembedService {

    private static final Logger LOGGER = Logger.getLogger(KnowledgeBaseReembedService.class);

    /** What is listed under {@code notReEmbedded} for a direct ingest. */
    static final String DIRECT_INGEST_NOTE = "Documents sent through POST /ragstore/rags/{id}/ingest: EDDI does not keep their "
            + "text, so they were removed with the old vectors and have to be sent again.";

    /** Re-embedding was refused before anything was changed. */
    public static final String CODE_SHARED_CHUNKS = "SHARED_CHUNKS";
    public static final String CODE_SHARED_TABLE_SIZE = "SHARED_TABLE_SIZE";
    public static final String CODE_EMBEDDING_FAILED = "EMBEDDING_PROBE_FAILED";
    public static final String CODE_NOT_A_PGVECTOR_TABLE = "NOT_A_PGVECTOR_TABLE";
    public static final String CODE_DIMENSION_SETTING = "DIMENSION_SETTING_MISMATCH";
    public static final String CODE_STORE_CANNOT_RESIZE = "STORE_CANNOT_CHANGE_SIZE";
    public static final String CODE_STORE_PROBE_FAILED = "STORE_PROBE_FAILED";
    public static final String CODE_TABLE_BUSY = "TABLE_BUSY";
    /** Another re-embed of this knowledge base holds its claim, on any node. */
    public static final String CODE_REEMBED_IN_PROGRESS = "REEMBED_IN_PROGRESS";

    private final IngestionPipeline pipeline;
    private final RagSourceIngestionService sources;
    private final IIngestionStateStore stateStore;
    private final EmbeddingStoreFactory embeddingStoreFactory;
    private final VectorSpaceGuard vectorSpaceGuard;
    private final KnowledgeBaseStorageGuard storageGuard;
    private final EmbeddingModelFactory embeddingModelFactory;

    /**
     * Redacts a model or store failure for the log line, which never gets the
     * exception object: a provider's message can quote a key. Field-injected; null
     * in tests built with {@code new}, which then redact credential shapes only.
     */
    @Inject
    KnowledgeBaseFailureRedactor failureRedactor;

    @Inject
    public KnowledgeBaseReembedService(IngestionPipeline pipeline, RagSourceIngestionService sources, IIngestionStateStore stateStore,
            EmbeddingStoreFactory embeddingStoreFactory, VectorSpaceGuard vectorSpaceGuard, KnowledgeBaseStorageGuard storageGuard,
            EmbeddingModelFactory embeddingModelFactory) {
        this.embeddingModelFactory = embeddingModelFactory;
        this.pipeline = pipeline;
        this.sources = sources;
        this.stateStore = stateStore;
        this.embeddingStoreFactory = embeddingStoreFactory;
        this.vectorSpaceGuard = vectorSpaceGuard;
        this.storageGuard = storageGuard;
    }

    /**
     * What happened to one source.
     *
     * @param runId
     *            the run that re-embeds it, or null when none was started
     * @param note
     *            why none was started, or null
     */
    public record SourceOutcome(String sourceId, String runId, String note) {
    }

    /**
     * @param busySourceId
     *            the source whose run was in flight, in which case nothing was
     *            changed; otherwise null
     * @param notReEmbedded
     *            what could not be made again from what EDDI keeps
     * @param tableRecreated
     *            pgvector only: whether the table was dropped, to be recreated by
     *            the next write at the configured vector size (false when only this
     *            knowledge base's rows were deleted, because the table already has
     *            the new size and is busy or holds other knowledge bases' rows);
     *            null for any other store
     * @param warnings
     *            what the operator still has to do, in words; empty today — a
     *            situation that would need one is refused instead
     */
    public record Result(String busySourceId, List<SourceOutcome> sources, List<String> notReEmbedded, Boolean tableRecreated,
            List<String> warnings) {

        public Result(String busySourceId, List<SourceOutcome> sources, List<String> notReEmbedded) {
            this(busySourceId, sources, notReEmbedded, null, List.of());
        }

        public boolean refused() {
            return busySourceId != null;
        }
    }

    /**
     * Re-embedding cannot be done safely; nothing was changed.
     */
    public static class ReembedRefusedException extends RuntimeException {

        private final String code;
        private final List<String> knowledgeBases;

        public ReembedRefusedException(String code, String message, List<String> knowledgeBases) {
            super(message);
            this.code = code;
            this.knowledgeBases = List.copyOf(knowledgeBases);
        }

        public String code() {
            return code;
        }

        /** The other knowledge bases involved. */
        public List<String> knowledgeBases() {
            return knowledgeBases;
        }
    }

    /**
     * The removal failed part-way: some vectors may be gone. The knowledge base
     * keeps its "rebuilding" mark — search and ingest are refused — and its
     * sources' content hashes are forgotten, so re-embedding again is the recovery.
     */
    public static class ReembedIncompleteException extends RuntimeException {

        public ReembedIncompleteException(RuntimeException cause) {
            super("The vectors could not all be removed", cause);
        }
    }

    /**
     * @throws ReembedRefusedException
     *             when it cannot be done safely (the codes are the class's
     *             {@code CODE_*} constants); no vector was removed. A refusal after
     *             the claims ({@link #CODE_TABLE_BUSY}, or a table that became
     *             shared) has already forgotten the sources' content hashes
     * @throws UnsupportedOperationException
     *             when the vector store cannot delete by metadata; the content
     *             hashes are forgotten, the vectors and the record untouched
     * @throws ReembedIncompleteException
     *             when the store failed in the middle of the removal (or the record
     *             could not be reset after it); the claims are released, the record
     *             keeps its "rebuilding" mark and the content hashes are forgotten,
     *             so re-embedding again is the recovery
     * @throws SecretResolver.SecretNotGrantedException
     *             when the vault grant of the knowledge base's vector store refuses
     *             knowledge-base work, before anything was removed; the record is
     *             as it was (a refusal once vectors are gone is a
     *             {@link ReembedIncompleteException})
     * @throws RuntimeException
     *             any other failure, before anything was removed; the record is as
     *             it was
     */
    public Result reembed(String ragConfigId, RagConfiguration knowledgeBase) {
        // Before anything is claimed or removed: an unresolved variable refuses the
        // whole operation.
        vectorSpaceGuard.configured(knowledgeBase);
        // For the whole re-embed, before anything is read or touched. The source claims
        // below cannot exclude a second re-embed of a knowledge base without sources,
        // and the node-local maintenance flag cannot exclude one on another node.
        Optional<String> knowledgeBaseClaim = vectorSpaceGuard.claimReembed(ragConfigId);
        if (knowledgeBaseClaim.isEmpty()) {
            throw new ReembedRefusedException(CODE_REEMBED_IN_PROGRESS, "This knowledge base is being re-embedded already (on this "
                    + "or another instance). Nothing was changed. Retry later, once that re-embed has answered. A re-embed whose instance "
                    + "died stops blocking this after "
                    + VectorSpaceGuard.REEMBED_CLAIM_LEASE.toMinutes() + " minutes.", List.of());
        }
        try {
            return reembedClaimed(ragConfigId, knowledgeBase, knowledgeBaseClaim.get());
        } finally {
            releaseKnowledgeBaseClaim(ragConfigId, knowledgeBaseClaim.get());
        }
    }

    private void releaseKnowledgeBaseClaim(String ragConfigId, String claim) {
        try {
            vectorSpaceGuard.releaseReembed(ragConfigId, claim);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not release the re-embed claim of knowledge base %s; it expires after %d minutes",
                    LogSanitizer.sanitize(ragConfigId), VectorSpaceGuard.REEMBED_CLAIM_LEASE.toMinutes());
        }
    }

    private Result reembedClaimed(String ragConfigId, RagConfiguration knowledgeBase, String knowledgeBaseClaim) {
        // The grant of the store credential, before anything below opens a connection
        // with it: the sharer scan, the size probe and the store search all read the
        // store (its layout, vector size and other rows) and answer with a conflict
        // that says what they found there, so a credential withheld from knowledge-base
        // work (#1179) must refuse here, not after such an answer. Asked again before
        // anything is marked or removed.
        embeddingStoreFactory.requireGranted(knowledgeBase, EmbeddingStoreFactory.KNOWLEDGE_BASE_MAINTENANCE);
        List<KnowledgeBaseStorageGuard.Sharer> sharers = storageGuard == null
                ? List.of()
                : storageGuard.sharersOf(ragConfigId, knowledgeBase, vectorSpaceGuard::locationOf);
        requireNoSharedChunks(ragConfigId, knowledgeBase, sharers);
        // One embedding call with the new settings, before anything is removed: it
        // proves the credentials and the model work, and it measures the size the new
        // vectors have — the number every check below needs.
        Embedding probe = probe(knowledgeBase);
        int newSize = probe.dimension();
        Integer columnBefore = requireSizeFeasible(ragConfigId, knowledgeBase, sharers, probe);
        // A pgvector table changes its vector size only by being dropped and recreated.
        // The drop is then the removal itself — atomic, and refused as a whole while
        // the table is busy — instead of deleting the chunks first and finding out
        // afterwards that the table cannot go, which left an empty knowledge base
        // whose new vectors the old column refused.
        boolean recreateTable = "pgvector".equals(knowledgeBase.getStoreType()) && columnBefore != null && columnBefore != newSize;

        List<IngestionSource> all = new ArrayList<>();
        if (knowledgeBase.getSources() != null) {
            knowledgeBase.getSources().stream().filter(source -> source != null).forEach(all::add);
        }

        List<IngestionSource> claimed = new ArrayList<>();
        List<String> claims = new ArrayList<>();
        try {
            for (IngestionSource source : all) {
                Optional<String> claim = pipeline.claimForMaintenance(ragConfigId, source);
                if (claim.isEmpty()) {
                    release(ragConfigId, claimed, claims);
                    return new Result(source.effectiveId(), List.of(), List.of());
                }
                claimed.add(source);
                claims.add(claim.get());
            }
        } catch (RuntimeException e) {
            // A later claim failed (the state store, say): the earlier ones would stay
            // RUNNING until they go stale, and refuse every run of those sources meanwhile.
            release(ragConfigId, claimed, claims);
            throw e;
        }

        // A direct /ingest on this instance is refused until the vectors are made
        // again.
        RemovalOutcome removal = null;
        String recordBefore = null;
        boolean marked = false;
        boolean removing = false;
        vectorSpaceGuard.beginMaintenance(ragConfigId);
        try {
            // The claim has no heartbeat: one held past its lease may have been taken
            // over. So it is checked again right before every step that marks, removes
            // or resets — a re-embed that stalled (a GC pause, a slow store) and lost it
            // stops there instead of acting on a knowledge base another re-embed owns.
            requireStillHeld(ragConfigId, knowledgeBaseClaim);
            // The sharers once more, now that the probe and the claims are done: a
            // knowledge base repointed at this store since the first scan would lose
            // its chunks to a removal by tag. What remains is the moment between this
            // scan and the removal.
            if (storageGuard != null) {
                requireNoSharedChunks(ragConfigId, knowledgeBase,
                        storageGuard.sharersOf(ragConfigId, knowledgeBase, vectorSpaceGuard::locationOf));
            }
            // The grant the removal needs, before the knowledge base is marked: a store
            // credential withheld from knowledge-base work (#1179) refuses the re-embed
            // here, with nothing marked, rather than in the removal, after every node
            // has started refusing the knowledge base.
            embeddingStoreFactory.requireGranted(knowledgeBase, EmbeddingStoreFactory.KNOWLEDGE_BASE_MAINTENANCE);
            // The lookup can wait: a claim taken over meanwhile stops this re-embed
            // before it writes the mark, which a successor has already cleared.
            requireStillHeld(ragConfigId, knowledgeBaseClaim);
            // Durable and cluster-wide, before anything is touched: every node refuses
            // search and ingest from here, and a re-embed that dies below leaves the mark
            // behind — the knowledge base is refused until it is re-embedded again,
            // never answered from half its vectors.
            recordBefore = vectorSpaceGuard.markRebuildingUnderClaim(ragConfigId, knowledgeBase, knowledgeBaseClaim);
            marked = true;
            // Durable too: from here every run — scheduled, manual, or the next one after
            // a crash — embeds everything again, whatever happens below. Without it,
            // vectors gone + record reset + state "unchanged" left the knowledge base
            // empty with nothing to say so.
            for (IngestionSource source : all) {
                stateStore.invalidateContent(IngestionPipeline.stateKey(ragConfigId, source));
            }
            requireStillHeld(ragConfigId, knowledgeBaseClaim);
            removing = true;
            if (recreateTable) {
                // Checked once more under the table's exclusive lock, right before the
                // DROP: the drop then never removes a table a successor recreated.
                removal = embeddingStoreFactory.dropKnowledgeBaseTable(ragConfigId, knowledgeBase,
                        () -> holdsClaim(ragConfigId, knowledgeBaseClaim));
                if (removal == RemovalOutcome.NOT_ENTITLED) {
                    removing = false;
                    throw claimLost();
                }
                if (removal == RemovalOutcome.TABLE_BUSY || removal == RemovalOutcome.TABLE_KEPT_SHARED) {
                    removing = false;
                    throw tableNotDropped(removal, columnBefore, newSize);
                }
            } else {
                removal = embeddingStoreFactory.removeKnowledgeBaseVectors(ragConfigId, knowledgeBase);
            }
            boolean emptied = removal == RemovalOutcome.STORE_DROPPED || removal == RemovalOutcome.TABLE_DROPPED
                    || removal == RemovalOutcome.NO_TABLE;
            // Only while the claim is still this re-embed's: one that outlived its lease
            // may have been taken over, and resetting the record here would clear the
            // mark of the re-embed that is removing vectors now. Left marked instead,
            // for that one to reset.
            if (!vectorSpaceGuard.holdsReembed(ragConfigId, knowledgeBaseClaim)) {
                // Lost while removing: the removal may have landed after the successor
                // had rebuilt, taking its new vectors. The successor's record says
                // "complete" and its sources' state "embedded", so nothing else would
                // notice. The knowledge base is marked as being rebuilt again — refused
                // until the next re-embed — rather than answered from what is left.
                remarkAfterLostClaim(ragConfigId, knowledgeBase);
                throw claimLost();
            }
            // Replaces the mark with the configured space.
            vectorSpaceGuard.reset(ragConfigId, knowledgeBase, emptied || sharers.isEmpty());
        } catch (RuntimeException e) {
            boolean untouched = nothingRemoved(removing, removal, e);
            if (marked && untouched) {
                restoreRecord(ragConfigId, knowledgeBase, recordBefore, knowledgeBaseClaim);
            }
            release(ragConfigId, claimed, claims);
            if (!untouched) {
                throw new ReembedIncompleteException(e);
            }
            throw e;
        } finally {
            vectorSpaceGuard.endMaintenance(ragConfigId);
        }
        LOGGER.infof("Re-embedding knowledge base %s: its vectors were removed and %d source(s) are being run again",
                LogSanitizer.sanitize(ragConfigId), all.size());

        List<SourceOutcome> outcomes = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            IngestionSource source = all.get(i);
            String sourceId = source.effectiveId();
            // Every source was claimed above, in this order.
            List<IngestionSource> ownSource = List.of(claimed.get(i));
            List<String> ownClaim = List.of(claims.get(i));
            // Purging forgets a source by its key, whoever runs it: a re-embed that lost
            // its claim since must not purge, or start a run over, the state of the
            // re-embed that took over.
            if (!holdsClaim(ragConfigId, knowledgeBaseClaim)) {
                // This re-embed's own maintenance run on the source is finished by its
                // id; a run that has replaced it is left alone.
                release(ragConfigId, ownSource, ownClaim);
                outcomes.add(new SourceOutcome(sourceId, null, "This re-embed's claim expired and another re-embed took the knowledge "
                        + "base over; that one runs the source."));
                continue;
            }
            try {
                // Takes the claim's own row with it, which is what releases the claim.
                stateStore.purgeSource(IngestionPipeline.stateKey(ragConfigId, source));
            } catch (RuntimeException e) {
                LOGGER.errorf(e, "Could not forget the ingestion state of source %s of knowledge base %s; run it after "
                        + "purging it by hand", LogSanitizer.sanitize(sourceId), LogSanitizer.sanitize(ragConfigId));
                // The purge did not take the claim's row with it: finish that run by its
                // id, or manual runs and the next re-embed wait until it goes stale. A
                // run that has replaced it is not touched.
                release(ragConfigId, ownSource, ownClaim);
                outcomes.add(new SourceOutcome(sourceId, null,
                        "Its ingestion state could not be cleared; purge the source, then run it."));
                continue;
            }
            if (!source.isEnabled()) {
                outcomes.add(new SourceOutcome(sourceId, null, "The source is disabled; enable and run it to embed it again."));
                continue;
            }
            Optional<String> runId;
            try {
                runId = sources.runAsync(ragConfigId, knowledgeBase, source, IngestionRun.Trigger.MANUAL, report -> {
                });
            } catch (RuntimeException e) {
                // Its state is gone, so its next run — scheduled or manual — embeds it all.
                LOGGER.errorf("Could not start the run of source %s of knowledge base %s after re-embedding: %s",
                        LogSanitizer.sanitize(sourceId), LogSanitizer.sanitize(ragConfigId), failureLog(knowledgeBase, e));
                outcomes.add(new SourceOutcome(sourceId, null, "Its run could not be started; run the source to embed it again."));
                continue;
            }
            outcomes.add(runId.isPresent()
                    ? new SourceOutcome(sourceId, runId.get(), null)
                    : new SourceOutcome(sourceId, null, "A run started for it in the meantime and will embed everything again."));
        }
        Boolean tableRecreated = null;
        if ("pgvector".equals(knowledgeBase.getStoreType()) && removal != null) {
            // A table that keeps its size (busy, or shared) is fine here: its size is
            // already the new one — a size change goes through the drop above, or is
            // refused.
            tableRecreated = removal == RemovalOutcome.TABLE_DROPPED || removal == RemovalOutcome.NO_TABLE;
        }
        return new Result(null, outcomes, List.of(DIRECT_INGEST_NOTE), tableRecreated, List.of());
    }

    private void requireStillHeld(String ragConfigId, String claim) {
        if (!vectorSpaceGuard.holdsReembed(ragConfigId, claim)) {
            throw claimLost();
        }
    }

    /**
     * Read failures count as lost: the safe answer for a step that would delete.
     */
    private boolean holdsClaim(String ragConfigId, String claim) {
        try {
            return vectorSpaceGuard.holdsReembed(ragConfigId, claim);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the re-embed claim of knowledge base %s; not touching its sources: %s",
                    LogSanitizer.sanitize(ragConfigId), LogSanitizer.sanitize(String.valueOf(e.getMessage())));
            return false;
        }
    }

    private static IllegalStateException claimLost() {
        return new IllegalStateException("the re-embed claim expired and another re-embed took the knowledge base over");
    }

    private void remarkAfterLostClaim(String ragConfigId, RagConfiguration knowledgeBase) {
        try {
            vectorSpaceGuard.markRebuilding(ragConfigId, knowledgeBase);
            LOGGER.warnf("The re-embed claim of knowledge base %s expired while its vectors were being removed, and another re-embed "
                    + "took it over; the knowledge base is marked as being rebuilt and is refused until it is re-embedded again",
                    LogSanitizer.sanitize(ragConfigId));
        } catch (RuntimeException e) {
            LOGGER.errorf("The re-embed claim of knowledge base %s expired while its vectors were being removed, and the knowledge "
                    + "base could not be marked as being rebuilt; re-embed it again: %s", LogSanitizer.sanitize(ragConfigId),
                    failureLog(knowledgeBase, e));
        }
    }

    /**
     * Whether a failure inside the removal step left every vector where it was: the
     * step had not started, or it refused before deleting (a busy or shared table,
     * a store that cannot delete by metadata, a table that is not EDDI's). A store
     * error in the middle of a delete is not such a case — some vectors may be
     * gone.
     * <p>
     * A vault grant refusal from the removal step counts as nothing removed only
     * while that step has not returned: the factory checks the grant before it
     * deletes, and reports a refusal after a delete as another failure. Once the
     * step has returned the vectors are gone, and a refusal keeps the mark.
     */
    private static boolean nothingRemoved(boolean removing, RemovalOutcome removal, RuntimeException e) {
        if (!removing) {
            return true;
        }
        if (e instanceof SecretResolver.SecretNotGrantedException) {
            return removal == null;
        }
        return e instanceof UnsupportedOperationException || e instanceof IllegalArgumentException;
    }

    private void restoreRecord(String ragConfigId, RagConfiguration knowledgeBase, String recordBefore, String knowledgeBaseClaim) {
        try {
            // A re-embed that took this one's expired claim over has marked the record
            // itself; putting back what this one saw would clear that mark.
            if (!vectorSpaceGuard.holdsReembed(ragConfigId, knowledgeBaseClaim)) {
                LOGGER.warnf("The re-embed claim of knowledge base %s expired and was taken over; its rebuild mark is left to the "
                        + "re-embed that holds it", LogSanitizer.sanitize(ragConfigId));
                return;
            }
            // Written under the claim, at the location this re-embed marked: a takeover
            // between the check above and the write cannot have its mark cleared.
            if (!vectorSpaceGuard.unmarkRebuildingUnderClaim(ragConfigId, knowledgeBase, recordBefore, knowledgeBaseClaim)) {
                LOGGER.warnf("The rebuild mark of knowledge base %s was not taken back: its re-embed claim is no longer held",
                        LogSanitizer.sanitize(ragConfigId));
            }
        } catch (RuntimeException e) {
            // Safe as it is: the mark refuses the knowledge base until it is re-embedded.
            LOGGER.errorf("Could not take back the rebuild mark of knowledge base %s although nothing was removed; it is refused "
                    + "until it is re-embedded: %s", LogSanitizer.sanitize(ragConfigId), failureLog(knowledgeBase, e));
        }
    }

    private static ReembedRefusedException tableNotDropped(RemovalOutcome removal, int columnBefore, int newSize) {
        if (removal == RemovalOutcome.TABLE_BUSY) {
            return new ReembedRefusedException(CODE_TABLE_BUSY, "The pgvector table has vectors of " + columnBefore + " dimensions "
                    + "and the new ones have " + newSize + ", so it has to be dropped and recreated, but it stayed in use (searches or "
                    + "writes still running after " + EmbeddingStoreFactory.DROP_LOCK_TIMEOUT + "). Nothing was removed. Re-embed "
                    + "again when the knowledge base is less busy.", List.of());
        }
        return new ReembedRefusedException(CODE_SHARED_TABLE_SIZE, "Rows of another knowledge base appeared in the pgvector table "
                + "after the check, and a table cannot change its vector size (" + columnBefore + " to " + newSize + ") while it is "
                + "shared. Nothing was removed. Give this knowledge base a table of its own (storeParameters.table).", List.of());
    }

    /**
     * In the 6.5.0 name layout two knowledge bases with one name share a location
     * <em>and</em> a chunk tag: deleting by the tag would take the other one's
     * chunks, and its ingestion state would go on saying "unchanged".
     */
    private static void requireNoSharedChunks(String ragConfigId, RagConfiguration knowledgeBase,
                                              List<KnowledgeBaseStorageGuard.Sharer> sharers) {
        String chunkKbId;
        try {
            chunkKbId = KnowledgeBaseStorage.chunkKbId(ragConfigId, knowledgeBase);
        } catch (IllegalArgumentException e) {
            return;
        }
        List<String> same = sharers.stream().filter(sharer -> chunkKbId.equals(sharer.chunkKbId())).map(KnowledgeBaseStorageGuard.Sharer::id)
                .toList();
        if (!same.isEmpty()) {
            // The ids go in knowledgeBases only, where the REST layer keeps those the
            // caller may see; the message is read as it is.
            throw new ReembedRefusedException(CODE_SHARED_CHUNKS, "At least one other knowledge base keeps its chunks "
                    + "under the same tag in the same store (6.5.0 layout: same name, same table), so removing this one's vectors would "
                    + "remove its chunks too, and its ingestion state would still say \"unchanged\". Nothing was changed. Give the knowledge "
                    + "bases separate tables (storeParameters.table / collectionName) and re-embed each.", same);
        }
    }

    /**
     * One embedding call with the knowledge base's settings: the vector size, and a
     * proof that the credentials and the model work. A re-embed that cannot embed
     * must not delete anything.
     *
     * @throws SecretResolver.SecretNotGrantedException
     *             when a secret behind the model is refused, changing or missing:
     *             propagated as it is, so the REST layer answers with its status
     */
    private Embedding probe(RagConfiguration knowledgeBase) {
        try {
            Embedding embedding = embeddingModelFactory
                    .getOrCreate(knowledgeBase, EmbeddingInputType.DOCUMENT, RagIngestionService.KNOWLEDGE_BASE_INGESTION)
                    .embed("vector size probe")
                    .content();
            if (embedding == null || embedding.dimension() <= 0) {
                throw new IllegalStateException("the embedding model returned an empty vector");
            }
            return embedding;
        } catch (SecretResolver.SecretNotGrantedException e) {
            // A grant refusal (or a secret changing or missing) keeps its own status
            // (403, 503, 400) rather than reading as a model that does not work (#1179).
            throw e;
        } catch (RuntimeException e) {
            LOGGER.warnf("The embedding probe of a re-embed failed: %s", failureLog(knowledgeBase, e));
            throw new ReembedRefusedException(CODE_EMBEDDING_FAILED, "The embedding model could not be called with this knowledge "
                    + "base's settings, so nothing was removed. " + RagFailures.clientMessage(e), List.of());
        }
    }

    /**
     * Decides, with the real size of the new vectors, whether the store can take
     * them, before anything is removed.
     *
     * <ul>
     * <li><b>pgvector</b>: a table that is not an EDDI table is refused; the
     * {@code storeParameters.dimension} must be the new size (the table is
     * recreated from it); a table whose column has another size is dropped and
     * recreated, which is refused while other knowledge bases keep rows in it.</li>
     * <li><b>Qdrant, Chroma, Elasticsearch, Atlas</b>: a collection keeps its
     * dimension and EDDI cannot recreate it. When a size is recorded for the
     * location and differs: refused while other knowledge bases keep vectors there,
     * and refused with what the operator must do when this one is alone. Then —
     * because most locations have no recorded size (nothing records one for vectors
     * written before sizes were tracked) — one search with the probe vector: a
     * collection of another size rejects it, and the re-embed is refused before
     * anything is deleted.</li>
     * <li><b>in-memory</b>: nothing to decide, the store is replaced.</li>
     * </ul>
     *
     * @return the pgvector column size before the re-embed, or null
     */
    private Integer requireSizeFeasible(String ragConfigId, RagConfiguration knowledgeBase, List<KnowledgeBaseStorageGuard.Sharer> sharers,
                                        Embedding probe) {
        int newSize = probe.dimension();
        String type = knowledgeBase.getStoreType();
        if ("pgvector".equals(type)) {
            String chunkKbId = KnowledgeBaseStorage.chunkKbId(ragConfigId, knowledgeBase);
            var info = embeddingStoreFactory.inspectPgVectorTable(ragConfigId, knowledgeBase, chunkKbId);
            if (info.exists() && !info.layoutMatches()) {
                throw new ReembedRefusedException(CODE_NOT_A_PGVECTOR_TABLE, "The table named in storeParameters.table is not a pgvector "
                        + "table EDDI created, so EDDI will not delete from or drop it. Nothing was changed. Name a table of this "
                        + "knowledge base's own.", List.of());
            }
            int declared = declaredDimension(knowledgeBase);
            if (declared != newSize) {
                throw new ReembedRefusedException(CODE_DIMENSION_SETTING, "The embedding model returns vectors of " + newSize
                        + " dimensions, but storeParameters.dimension is " + (declared > 0 ? declared : "not a number")
                        + " (default " + VectorSpaceGuard.PGVECTOR_DEFAULT_DIMENSION + "), and the table is recreated from it. Nothing "
                        + "was changed. Set storeParameters.dimension to " + newSize + ", then re-embed.", List.of());
            }
            if (info.exists() && info.columnDimension() != null && info.columnDimension() != newSize && info.otherRows()) {
                throw new ReembedRefusedException(CODE_SHARED_TABLE_SIZE, "The table holds other knowledge bases' rows and its vectors "
                        + "have " + info.columnDimension() + " dimensions, but the new vectors have " + newSize + ". A table cannot change "
                        + "its vector size while it is shared. Nothing was changed. Give this knowledge base a table of its own "
                        + "(storeParameters.table), or use a model of " + info.columnDimension() + " dimensions.", List.of());
            }
            return info.exists() ? info.columnDimension() : null;
        }
        if (type == null || "in-memory".equals(type)) {
            return null;
        }
        Integer recorded = vectorSpaceGuard.recordedSize(ragConfigId, knowledgeBase);
        String location = KnowledgeBaseStorage.physicalNameParameter(type);
        if (recorded == null || recorded == newSize) {
            requireStoreAcceptsSize(ragConfigId, knowledgeBase, probe, location);
            return null;
        }
        if (!sharers.isEmpty()) {
            throw new ReembedRefusedException(CODE_SHARED_TABLE_SIZE, "Other knowledge bases keep vectors of " + recorded + " dimensions in "
                    + "this store, and the new vectors have " + newSize + ". A store keeps one vector size. Nothing was changed. Give "
                    + "this knowledge base a " + location + " of its own, or use a model of " + recorded + " dimensions.",
                    sharers.stream().map(KnowledgeBaseStorageGuard.Sharer::id).toList());
        }
        // Alone in the location, and the record says another size: the collection may
        // have been recreated at the new size since (which is what the refusal below
        // tells the operator to do), and the record cannot know. Ask the collection.
        // One that still rejects the new vector keeps the refusal.
        if (acceptsSize(ragConfigId, knowledgeBase, probe)) {
            return null;
        }
        throw new ReembedRefusedException(CODE_STORE_CANNOT_RESIZE, "This store's " + location + " holds vectors of " + recorded
                + " dimensions and keeps that size: EDDI can delete chunks from it but cannot recreate it. The new vectors have " + newSize
                + ". Nothing was changed. Delete or recreate the " + location + " in the vector store with the new size, or point "
                + "storeParameters." + location + " at a new one, then re-embed.", List.of());
    }

    /**
     * Whether one search with the probe vector is accepted.
     *
     * @throws SecretResolver.SecretNotGrantedException
     *             when the store's vault grant refuses knowledge-base work: that
     *             says nothing about the collection's size, so it is not answered
     *             as a size the store refuses
     */
    private boolean acceptsSize(String ragConfigId, RagConfiguration knowledgeBase, Embedding probe) {
        try {
            EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase,
                    RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            store.search(EmbeddingSearchRequest.builder().queryEmbedding(probe).maxResults(1).minScore(0.0)
                    .filter(EmbeddingStoreFactory.retrievalFilter(ragConfigId, knowledgeBase)).build());
            return true;
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw e;
        } catch (RuntimeException e) {
            LOGGER.debugf("The vector store of knowledge base %s still refuses vectors of %d dimensions: %s",
                    LogSanitizer.sanitize(ragConfigId), probe.dimension(), failureLog(knowledgeBase, e));
            return false;
        }
    }

    /**
     * One search with the probe vector, filtered to this knowledge base's chunks:
     * Qdrant, Chroma, Elasticsearch and Atlas reject a query vector whose size is
     * not the collection's, so a collection that would refuse every new vector is
     * found before the old ones are deleted. A vault grant refusal propagates as it
     * is, with its own reason: it is not a store that failed the probe.
     */
    private void requireStoreAcceptsSize(String ragConfigId, RagConfiguration knowledgeBase, Embedding probe, String location) {
        try {
            EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase,
                    RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            store.search(EmbeddingSearchRequest.builder().queryEmbedding(probe).maxResults(1).minScore(0.0)
                    .filter(EmbeddingStoreFactory.retrievalFilter(ragConfigId, knowledgeBase)).build());
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw e;
        } catch (RuntimeException e) {
            LOGGER.warnf("The vector store of knowledge base %s did not accept a search with a vector of %d dimensions: %s",
                    LogSanitizer.sanitize(ragConfigId), probe.dimension(), failureLog(knowledgeBase, e));
            throw new ReembedRefusedException(CODE_STORE_PROBE_FAILED, "A search in this knowledge base's vector store with a vector "
                    + "of the new size (" + probe.dimension() + " dimensions) failed, so nothing was removed. Either its " + location
                    + " holds vectors of another size — it keeps that size: delete or recreate it in the vector store, or point "
                    + "storeParameters." + location + " at a new one — or it does not exist yet (run the sources instead), or the "
                    + "store could not be reached (try again). The server log has the store's answer.", List.of());
        }
    }

    /**
     * What a log line says about a failure that may have come from the knowledge
     * base's embedding model or vector store, in place of the exception object.
     */
    private String failureLog(RagConfiguration knowledgeBase, Throwable e) {
        return KnowledgeBaseFailureRedactor.logText(failureRedactor, knowledgeBase, e);
    }

    private static int declaredDimension(RagConfiguration knowledgeBase) {
        var params = knowledgeBase.getStoreParameters();
        String raw = params == null ? null : params.get("dimension");
        if (raw == null || raw.isBlank()) {
            return VectorSpaceGuard.PGVECTOR_DEFAULT_DIMENSION;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void release(String ragConfigId, List<IngestionSource> claimed, List<String> claims) {
        for (int i = 0; i < claimed.size(); i++) {
            try {
                pipeline.releaseClaim(ragConfigId, claimed.get(i), claims.get(i));
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not release the claim on source %s of knowledge base %s; it is reaped after its time budget",
                        LogSanitizer.sanitize(claimed.get(i).effectiveId()), LogSanitizer.sanitize(ragConfigId));
            }
        }
    }
}
