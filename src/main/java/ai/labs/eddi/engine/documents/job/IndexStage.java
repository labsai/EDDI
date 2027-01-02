/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.cluster.lease.LeaseUnavailableException;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentParts.TextPartRef;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.index.DocumentIndexLookup;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate.Admission;
import ai.labs.eddi.engine.pricing.SpendOwner;
import ai.labs.eddi.engine.pricing.SystemSpendMeter;
import ai.labs.eddi.modules.llm.pricing.MeteredTokenUsage;
import ai.labs.eddi.modules.llm.pricing.ReportedUsage;
import ai.labs.eddi.modules.llm.pricing.ModelPriceResolver;
import ai.labs.eddi.modules.rag.ConnectionFailure;
import ai.labs.eddi.modules.rag.PreparedSegment;
import ai.labs.eddi.modules.rag.RagIngestionService.LeaseLostException;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.EmbeddingProviderUnreachableException;
import ai.labs.eddi.modules.rag.VectorStoreUnreachableException;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.store.embedding.IngestionResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Stage 2 of a document job, {@code INDEX}: the text the {@code STRUCTURE}
 * stage stored, embedded into the document index the job names
 * ({@link DocumentIndexJobs#indexOf}), a window of pages at a time.
 * <p>
 * <b>What is indexed.</b> The text of every page, one prepared segment per page
 * (chunked by the index's own splitter), with the page as metadata
 * ({@value #META_PAGE}) so that a match is reported with the page a model can
 * read or hand on. Image captions and summaries are not in the stored text yet
 * and are indexed once their stages store them.
 * <p>
 * <b>Whose chunks.</b> Always the root's owner, read from the attachment store
 * before every write ({@code ownerOf(root).ownerKey()}) — never the requesting
 * conversation's. A root whose owner is no longer the job's is not indexed: the
 * owner change deleted its chunks and asked for a new index job.
 * <p>
 * <b>Before every write</b>: the index is read again and must still be eligible
 * ({@link DocumentIndexEligibility}); the spend gate admits the window's
 * estimate ({@link DocumentSpendGate}); a heartbeat confirms the job still runs
 * — its root exists, its user is neither erased nor restricted; and, last,
 * {@link Context#mayPublish()} confirms the run still holds its claim and the
 * root its owner. A run that lost either stops and discards its chunks. A
 * refusal fails this job, which only builds the index: the document's own
 * reading job, and with it the document tools, are not affected, and search
 * stays lexical.
 * <p>
 * <b>Replacement.</b> The windows are added under one ingestion id per claim
 * ({@link DocumentIndexJobs#ingestionId}) and the document's other chunks are
 * removed once every window is in
 * ({@link RagIngestionService#finalizePrepared}). A run that stops early —
 * postponed, refused, cancelled, failed — discards what it added; the next
 * claim starts again from the first window.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class IndexStage implements DocumentJobStage {

    private static final Logger LOGGER = Logger.getLogger(IndexStage.class);

    /** Chunk metadata: the page the text is on. */
    public static final String META_PAGE = RagIngestionService.PREPARED_PAGE_KEY;

    /** Chunk metadata: what the text is ({@value #KIND_TEXT} for page text). */
    public static final String META_KIND = "kind";

    /** {@link #META_KIND} of page text. */
    public static final String KIND_TEXT = "text";

    /** Characters per token, for the spend estimate before a window is embedded. */
    static final int CHARS_PER_TOKEN = 4;

    private final Function<Reference, RagConfiguration> ragLookup;
    private final RagIngestionService ingestion;
    private final Supplier<DocumentSpendGate> spendGate;

    @Inject
    public IndexStage(IRagStore ragStore, RagIngestionService ingestion, Instance<DocumentSpendGate> spendGate) {
        this(DocumentIndexLookup.of(ragStore), ingestion, () -> spendGate.isResolvable() ? spendGate.get() : null);
    }

    /** Explicit collaborators (tests); the spend gate may supply {@code null}. */
    public IndexStage(Function<Reference, RagConfiguration> ragLookup, RagIngestionService ingestion, Supplier<DocumentSpendGate> spendGate) {
        this.ragLookup = ragLookup;
        this.ingestion = ingestion;
        this.spendGate = spendGate;
    }

    @Override
    public Stage stage() {
        return Stage.INDEX;
    }

    /**
     * On a node that is drained or stopping: each write would be refused the
     * document's lease, so a job claimed there would only go round in the queue.
     */
    @Override
    public boolean paused() {
        return ingestion.refusesNewWrites();
    }

    @Override
    public Progress run(Context context) throws Exception {
        DocumentJob job = context.job();
        Reference index = DocumentIndexJobs.indexOf(job.configHash())
                .orElseThrow(() -> new Refused("The job names no document index."));
        String conversation = context.readingConversation();
        IAttachmentStore store = context.attachments();
        String root = job.rootRef();
        RagConfiguration config = eligibleIndex(index);
        String ingestionId = DocumentIndexJobs.ingestionId(job);
        SpendOwner spendOwner = new SpendOwner(job.ownerKey(), job.actingAs().userId(), null, job.actingAs().tenantId());
        boolean finished = false;
        try {
            Progress progress = context.progress();
            List<TextPartRef> parts = DocumentParts.textParts(store, root, conversation);
            // The whole document is admitted before anything is embedded: a run that
            // restarts from its first window must not spend a daily ceiling window by
            // window and never finish. The stored size (JSON included) over-estimates.
            long storedBytes = 0;
            for (TextPartRef part : parts) {
                storedBytes += Math.max(0, part.sizeBytes());
            }
            admit(spendOwner, config, Math.max(1, storedBytes / CHARS_PER_TOKEN), false);
            boolean spent = false;
            for (TextPartRef part : parts) {
                if (context.stopped()) {
                    return context.progress();
                }
                context.checkTime();
                List<PreparedSegment> segments = segments(store, conversation, part);
                if (segments.isEmpty()) {
                    // An unread window: STRUCTURE named it in failedWindows already.
                    continue;
                }
                String sourceKey = DocumentIndexJobs.sourceKey(currentOwner(store, root, conversation, job));
                config = eligibleIndex(index);
                long estimatedTokens = Math.max(1, characters(segments) / CHARS_PER_TOKEN);
                admit(spendOwner, config, estimatedTokens, spent);
                if (!context.heartbeat(progress) || !context.mayPublish()) {
                    return context.progress();
                }
                IngestionResult result = ingestion.appendPrepared(index.id(), config, segments, sourceKey, root, ingestionId);
                spent = true;
                double usd = SystemSpendMeter.charge(spendOwner, "document index " + DocumentParts.windowUnit(part.firstPage(), part.lastPage()),
                        null, usage(config, tokens(result, estimatedTokens, config)), "document index");
                progress = new Progress(progress.windowsDone(), progress.failedWindows(), progress.pagesDone(), progress.pagesTotal(),
                        progress.costUsd() + usd);
                if (!context.heartbeat(progress)) {
                    return context.progress();
                }
            }
            currentOwner(store, root, conversation, job);
            if (!context.heartbeat(progress) || !context.mayPublish()) {
                return context.progress();
            }
            // Asked again under the lease: while this run waited for it, the job may have
            // been taken over and the document indexed by the later run.
            RagIngestionService.DeleteOutcome outcome = ingestion.finalizePrepared(index.id(), config, root, ingestionId, context::mayPublish);
            if (context.stopped()) {
                return context.progress();
            }
            if (outcome != RagIngestionService.DeleteOutcome.DELETED) {
                LOGGER.warnf("Document job %s indexed its document, but its previous chunks could not be removed (%s)", sanitize(job.id()),
                        outcome);
            }
            finished = true;
            return context.progress();
        } catch (VectorStoreUnreachableException e) {
            // An outage passes: the job waits in the queue, and only one that meets it at
            // every attempt fails. The reason is shown to users and models: never the
            // driver's text.
            LOGGER.warnf("The vector store of document index %s could not be reached by document job %s: %s", sanitize(index.id()),
                    sanitize(job.id()), sanitize(e.getMessage()));
            throw unreachable("the vector store of the document index could not be reached");
        } catch (EmbeddingProviderUnreachableException e) {
            LOGGER.warnf("The embedding provider of document index %s could not be reached by document job %s: %s", sanitize(index.id()),
                    sanitize(job.id()), sanitize(e.getMessage()));
            throw unreachable("the embedding provider of the document index could not be reached");
        } catch (LeaseUnavailableException e) {
            LOGGER.infof("Document job %s could not take the lease on its document's chunks (%s)", sanitize(job.id()), e.reason());
            throw withoutLease(e.reason());
        } catch (LeaseLostException e) {
            LOGGER.warnf("Document job %s lost the lease on its document's chunks", sanitize(job.id()));
            String what = "the lock on its part of the document index was lost while it was written";
            throw new Postponed(what, true, what, Outage.NONE);
        } finally {
            if (!finished) {
                ingestion.discardPrepared(index.id(), config, root, ingestionId);
            }
        }
    }

    /**
     * The document's lease could not be had. That this node is drained or stopping
     * says nothing about the job, which keeps its attempts and goes on on another
     * node ({@link #paused}); the other two may last, so they use one up.
     */
    private static Postponed withoutLease(LeaseUnavailableException.Reason reason) {
        return switch (reason) {
            case DRAINING, SHUTTING_DOWN -> new Postponed("the server that worked on it takes no more work, another one continues with it");
            case TIMEOUT -> {
                String what = "its part of the document index was being written or removed by something else for too long";
                yield new Postponed(what, true, what, Outage.NONE);
            }
            case DEGRADED -> unreachable("the servers of this installation could not reach each other to lock its part of the document index");
        };
    }

    private static Postponed unreachable(String what) {
        return new Postponed(what, true, what, Outage.DOCUMENT_INDEX);
    }

    /** The index, read now, if it may still hold document chunks. */
    private RagConfiguration eligibleIndex(Reference index) {
        RagConfiguration config;
        try {
            config = ragLookup.apply(index);
        } catch (RuntimeException e) {
            String what = "its document index could not be read";
            if (ConnectionFailure.isOne(e)) {
                throw unreachable(what);
            }
            // Not the index's outage: an attempt, and its other jobs are not held back.
            throw new Postponed(what, true, what, Outage.NONE);
        }
        if (config == null) {
            throw new Refused("Its document index (RAG configuration " + index.id() + ") does not exist.");
        }
        String reason = DocumentIndexEligibility.ineligibility(config);
        if (reason != null) {
            throw new Refused("Its document index can no longer hold document chunks: " + reason + ".");
        }
        return config;
    }

    /**
     * The root's owner key now, which must still be the job's, and the one the job
     * was requested for: a root that changed owner is indexed by a job requested
     * for its new owner. A queued job is moved with its root and then has the new
     * owner's key, but keeps the old owner's digest; what it wrote would be paid
     * for and never searched.
     */
    private static String currentOwner(IAttachmentStore store, String root, String conversation, DocumentJob job) throws Exception {
        OwnerRef owner = store.ownerOf(root, conversation);
        if (owner == null || owner.ownerKey() == null || !owner.ownerKey().equals(job.ownerKey())
                || !DocumentIndexJobs.requestedFor(job.configHash(), owner.ownerKey())) {
            throw new Refused("The document changed owner; it is indexed again for its new owner.");
        }
        return owner.ownerKey();
    }

    /**
     * Admits an estimate through the spend gate. A daily ceiling postpones the job;
     * once this run has embedded a window, that postponement counts as an attempt
     * ({@code eddi.documents.processing.max-attempts}), because the next run starts
     * again from the first window. Any other refusal fails the job.
     */
    private void admit(SpendOwner owner, RagConfiguration config, long estimatedTokens, boolean spent) {
        DocumentSpendGate gate = spendGate.get();
        if (gate == null) {
            return;
        }
        double estimate = ModelPriceResolver.price(null, usage(config, estimatedTokens)).usd();
        Admission admission = gate.admit(owner, estimate);
        if (admission.admitted()) {
            return;
        }
        String message = admission.message() != null ? admission.message() : "its spend was not admitted";
        if (admission.refusal() == DocumentSpendGate.Refusal.USER_DAILY_CEILING
                || admission.refusal() == DocumentSpendGate.Refusal.TEAM_DAILY_CEILING
                || admission.refusal() == DocumentSpendGate.Refusal.ACCOUNTING_UNAVAILABLE) {
            throw new Postponed(message, spent, "each time, its spend was not admitted after a part of it had been indexed",
                    Outage.NONE);
        }
        throw new Refused(message);
    }

    /** The usage map the price resolver reads, for an embedding call. */
    static Map<String, Object> usage(RagConfiguration config, long inputTokens) {
        Map<String, Object> usage = new HashMap<>();
        usage.put("inputTokens", inputTokens);
        String provider = config.getEmbeddingProvider();
        Map<String, String> parameters = config.getEmbeddingParameters();
        String model = parameters != null ? parameters.get("model") : null;
        if (provider != null && !provider.isBlank() && model != null && !model.isBlank()) {
            usage.put(MeteredTokenUsage.PRICING_MODEL, provider.strip() + "/" + model.strip());
        }
        return usage;
    }

    /** What the provider reported, else the estimate: never nothing. */
    private static long tokens(IngestionResult result, long estimated, RagConfiguration config) {
        TokenUsage usage = result != null ? result.tokenUsage() : null;
        Integer reported = usage != null ? usage.inputTokenCount() : null;
        return ReportedUsage.embeddingTokens(reported, estimated, config.getEmbeddingProvider(), config.getName());
    }

    private static long characters(List<PreparedSegment> segments) {
        long total = 0;
        for (PreparedSegment segment : segments) {
            total += segment.text().length();
        }
        return total;
    }

    /** One segment per page of a stored text part, in page order. */
    static List<PreparedSegment> segments(IAttachmentStore store, String conversation, TextPartRef part) throws Exception {
        Map<Integer, StringBuilder> pages = new TreeMap<>();
        boolean readable;
        try (InputStream in = store.open(part.storageRef(), conversation)) {
            readable = DocumentParts.readText(in, part, (page, text) -> {
                StringBuilder buffer = pages.computeIfAbsent(page, p -> new StringBuilder());
                if (!buffer.isEmpty()) {
                    buffer.append('\n');
                }
                buffer.append(text);
            });
        }
        if (!readable) {
            return List.of();
        }
        List<PreparedSegment> segments = new ArrayList<>(pages.size());
        for (Map.Entry<Integer, StringBuilder> page : pages.entrySet()) {
            String text = page.getValue().toString();
            if (!text.isBlank()) {
                segments.add(new PreparedSegment(text, Map.of(META_PAGE, Objects.requireNonNull(page.getKey()), META_KIND, KIND_TEXT)));
            }
        }
        return segments;
    }
}
