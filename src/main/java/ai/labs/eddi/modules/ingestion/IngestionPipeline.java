/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.configs.rag.model.MediaVectors;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.IngestionSourceRef;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.DocumentState;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.OwedRemoval;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PartitionCursor;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PendingCleanup;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.EnqueueOutcome;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.FailOutcome;
import ai.labs.eddi.modules.ingestion.drive.GoogleDriveSourceConnector;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkClaim;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkRequest;
import ai.labs.eddi.modules.ingestion.connector.ChangeFeed;
import ai.labs.eddi.modules.ingestion.connector.Coverage;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryContext;
import ai.labs.eddi.modules.ingestion.connector.DiscoveryResult;
import ai.labs.eddi.modules.ingestion.connector.KnownVersion;
import ai.labs.eddi.modules.ingestion.connector.Partition;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.connector.SourceContext;
import ai.labs.eddi.modules.ingestion.connector.SourceCredentials;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument;
import ai.labs.eddi.modules.ingestion.connector.SourceDocument.Content;
import ai.labs.eddi.modules.ingestion.connector.SourceError;
import ai.labs.eddi.modules.ingestion.connector.SourceException;
import ai.labs.eddi.modules.ingestion.connector.StopReason;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.connector.WorkItem;
import ai.labs.eddi.modules.ingestion.crawl.WebCrawler;
import ai.labs.eddi.modules.ingestion.crawl.WebSourceConnector;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBudget;
import ai.labs.eddi.modules.ingestion.extract.ExtractionBusyException;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.modules.ingestion.extract.HtmlDocumentExtractor;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.UploadSourceConnector;
import ai.labs.eddi.modules.ingestion.media.CompanionTextGenerator;
import ai.labs.eddi.modules.ingestion.media.ImageSegmenter;
import ai.labs.eddi.modules.ingestion.media.MediaIndexer;
import ai.labs.eddi.modules.ingestion.media.MediaSegment;
import ai.labs.eddi.modules.ingestion.media.MediaTypes;
import ai.labs.eddi.modules.ingestion.media.MultimodalEmbeddingModel;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.llm.impl.InMemoryStoreFullException;
import ai.labs.eddi.modules.rag.OperatorFailureException;
import ai.labs.eddi.modules.rag.RagFailures;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.modules.llm.impl.InMemoryStoreRetiredException;
import ai.labs.eddi.engine.org.OrgQuotaKeys;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.modules.llm.impl.ProviderBillingException;
import ai.labs.eddi.modules.llm.impl.ProviderRetryHints;
import ai.labs.eddi.modules.llm.impl.ProviderThrottledException;
import ai.labs.eddi.modules.llm.impl.SegmentMetadataUpdates;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.modules.llm.impl.ThrottledEmbeddingModel;
import ai.labs.eddi.utils.LogSanitizer;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.LongToDoubleFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * Turns a knowledge base's {@link IngestionSource} into embedded documents.
 *
 * <p>
 * Crawl → convert → compare → embed, one document at a time, then reconcile
 * what has disappeared. The comparison and the reconciliation are the parts
 * that make this a knowledge base rather than a pile of vectors, and they are
 * where the draft this replaces went wrong.
 *
 * <h2>Three rules</h2>
 * <ol>
 * <li><b>The vector store is keyed by the knowledge base.</b> Not by the
 * source. The draft used the source's name, so crawled content landed in one
 * table while retrieval read another — ingestion reported success and the agent
 * retrieved nothing.</li>
 * <li><b>Re-ingesting replaces.</b> Chunks for a document are removed before
 * its new ones are added. Appending leaves last month's prices retrievable
 * beside this month's, which is worse than having no knowledge base at
 * all.</li>
 * <li><b>A document is recorded only after its vectors are stored,</b> and only
 * a crawl that covered the whole source may conclude anything is gone.</li>
 * </ol>
 */
@ApplicationScoped
public class IngestionPipeline {

    private static final Logger LOGGER = Logger.getLogger(IngestionPipeline.class);

    /** Cap on third-party text copied into vector metadata. */
    private static final int MAX_TITLE_LENGTH = 300;

    /**
     * The state row that marks a source whose state was cleared, until the orphan
     * sweep has run. Not a URL and not a file id, so no document can collide with
     * it.
     */
    static final String SWEEP_MARKER = IIngestionStateStore.SWEEP_MARKER;

    /**
     * The {@code reason} tag of {@code eddi.ingestion.cursor.resets}: why a run
     * listed a partition in full instead of resuming its cursor.
     */
    static final String CURSOR_RESET_INVALID = "invalid";
    static final String CURSOR_RESET_RESYNC = "resync";
    static final String CURSOR_RESET_DRAIN_FAILURE = "drain-failure";
    static final String CURSOR_RESET_PARTITION_REMOVED = "partition_removed";
    static final String CURSOR_RESET_OPERATOR = "operator";
    /**
     * A complete listing could not remove a deleted document: the next run lists in
     * full to retry it.
     */
    static final String CURSOR_RESET_REMOVAL_PENDING = "removal_pending";

    /**
     * The {@code scope} tag of {@code eddi.ingestion.budget.exhausted}: which cost
     * ceiling stopped a run.
     */
    static final String BUDGET_SOURCE_MONTHLY = "sourceMonthly";
    static final String BUDGET_TENANT_MONTHLY = "tenantMonthly";
    static final String BUDGET_RUN = "run";
    static final String BUDGET_DAY = "day";
    static final String BUDGET_DRIVE = "driveUnits";
    /**
     * Not a budget: the knowledge base's store cannot take what its sources hold,
     * so the run embeds nothing — see {@link Collector#refuseEmbedding}.
     */
    static final String REFUSED_SIZE = "size";

    /**
     * The tenant's budget, when the deployment has one: checked before each
     * embedding and charged after it. Null when the pipeline is built by hand
     * (tests).
     */
    private TenantQuotaService tenantQuota;

    @Inject
    void setTenantQuotaService(TenantQuotaService tenantQuota) {
        this.tenantQuota = tenantQuota;
    }

    /**
     * Tokens a batch of segments is charged as when the provider reports none: four
     * characters to a token, rounded up per segment — the estimate the large-scale
     * ingestion plan prices text with.
     */
    static long estimateTokens(List<TextSegment> segments) {
        long tokens = 0;
        for (TextSegment segment : segments) {
            String text = segment.text();
            tokens += text == null ? 0 : (text.length() + 3) / 4;
        }
        return tokens;
    }

    /**
     * The knowledge base's embedding model name, under either key it may be set
     * with.
     */
    static String embeddingModelName(RagConfiguration knowledgeBase) {
        Map<String, String> parameters = knowledgeBase.getEmbeddingParameters();
        if (parameters == null) {
            return null;
        }
        String model = parameters.get(EmbeddingParameters.MODEL);
        return model != null && !model.isBlank() ? model : parameters.get(EmbeddingParameters.MODEL_NAME);
    }

    /** Runs since a purge beyond which the sweep declines to guess. */
    private static final int SWEEP_RUN_LIMIT = 1000;

    /** Added to a run's time budget before it counts as abandoned. */
    private static final Duration STALE_RUN_MARGIN = Duration.ofMinutes(15);

    /**
     * How long a run counts as alive without a sign of life. The run renews it
     * every {@link MaintenanceClaimLease#RENEW_EVERY}, so a run whose process died
     * stops blocking its source — "Run now", a file delete, a purge — after this
     * and not after its whole time budget.
     */
    static final Duration RUN_LEASE = Duration.ofMinutes(5);

    /** Renews the runs' leases; replaced in tests. */
    MaintenanceClaimLease.Heartbeat heartbeat = MaintenanceClaimLease.SCHEDULED;

    /** How long a run without a deadline waits for an extraction thread. */
    private static final Duration EXTRACTION_WAIT = Duration.ofMinutes(10);

    /**
     * How often a crawl asks whether it still owns its source. Between pages only —
     * before embedding a document it always asks, because that is the write that
     * outlives the run.
     */
    private static final Duration OWNERSHIP_CHECK_INTERVAL = Duration.ofSeconds(5);

    /**
     * How often a run writes its counters while it works. Throttled on purpose: one
     * small update per source every couple of seconds is noise to the database, one
     * per document is not. Not final only so a test can make every document report.
     */
    Duration progressReportInterval = Duration.ofSeconds(2);

    /**
     * How long after a daily quota stop the next scheduled run waits, when the
     * provider's reset time is not known. Gemini's is: midnight Pacific time.
     * Field-injected with its default so the hand-assembled pipeline keeps it.
     */
    @ConfigProperty(name = "eddi.ingestion.throttle.daily-cooldown", defaultValue = "1h")
    Duration dailyCooldown = Duration.ofHours(1);

    /**
     * How long after a rate-limit stop the next scheduled run waits, when the
     * provider named no time.
     */
    @ConfigProperty(name = "eddi.ingestion.throttle.cooldown", defaultValue = "1m")
    Duration throttleCooldown = Duration.ofMinutes(1);

    /** The time the throttle gate compares against; replaced in tests. */
    Supplier<Instant> clock = Instant::now;

    /**
     * How often a queued document may fail before it is poisoned — left alone until
     * its version changes or "retry failed" re-arms it. A throttle, a budget stop
     * or lost ownership is not a failure and does not count.
     */
    @ConfigProperty(name = "eddi.rag.ingestion.work.max-attempts", defaultValue = "5")
    int maxWorkAttempts = 5;

    /** How many queued documents the drain claims at a time. */
    @ConfigProperty(name = "eddi.rag.ingestion.work.claim-batch", defaultValue = "20")
    int claimBatch = 20;

    /**
     * Whether discovery queues the documents it lists in the work table instead of
     * processing each where it was found. Not final only so a test can compare.
     */
    boolean queueWork = true;

    /** The first backoff after a failed attempt; it doubles per attempt. */
    static final Duration WORK_RETRY_BACKOFF = Duration.ofMinutes(1);

    /** The longest backoff after a failed attempt. */
    static final Duration MAX_WORK_RETRY_BACKOFF = Duration.ofHours(1);

    /** How often a deletion that keeps failing is tried again. */
    static final Duration DELETION_RETRY_INTERVAL = Duration.ofDays(1);

    /** How soon a continuation fires when work is due at once. */
    static final Duration CONTINUATION_DELAY = Duration.ofSeconds(30);

    /**
     * Arms and withdraws the one-shot that drains what a run left queued.
     * Field-injected; null in a hand-assembled pipeline, which then leaves queued
     * work for the next run.
     */
    @Inject
    RagIngestionContinuations continuations;

    /**
     * The source's budgets — see {@link IngestionBudgets}. Field-injected; a
     * pipeline assembled by hand without it enforces the run ceiling only, and
     * refuses to run a source with a daily one rather than ignore it.
     */
    @Inject
    IngestionBudgets budgets;

    /**
     * Metadata key that ties a segment back to its document, used to replace it.
     */
    public static final String METADATA_DOCUMENT_ID = "documentId";
    public static final String METADATA_URL = "url";
    public static final String METADATA_TITLE = "title";
    public static final String METADATA_SOURCE = "sourceName";
    public static final String METADATA_RUN_ID = "runId";

    /**
     * Which source's ingestion owns a chunk — the state key, not the source's name,
     * because a name can be edited while the state cannot.
     *
     * <p>
     * Without it, two sources of one knowledge base that overlap on a URL delete
     * each other's chunks: removal matched the document id alone, so whichever
     * source ran last owned the vectors while the other's state still claimed them,
     * and its next run reported "unchanged" over an empty store.
     */
    public static final String METADATA_SOURCE_KEY = "sourceKey";
    public static final String METADATA_INGESTED_AT = "ingestedAt";
    /**
     * {@link #METADATA_INGESTED_AT} as epoch milliseconds, the form a date filter
     * compares. Chunks written before it existed lack it.
     */
    public static final String METADATA_INGESTED_AT_MILLIS = "ingestedAtMillis";

    /**
     * The citation fingerprint ({@code ContentHashes.citation} of the title and
     * URL) a chunk was written or last re-cited with — the compare-and-set
     * condition of an in-place citation update. A run rewrites only the chunks that
     * still carry the fingerprint it read from the document's state, so a run that
     * has since been superseded cannot put back its title while the chunks carry
     * another one. A title that returns to the one it read brings its fingerprint
     * back, and the update can then match. Chunks written before it existed carry
     * none, match no update, and are embedded again on their next rename — once.
     */
    public static final String METADATA_CITATION = "citationHash";

    /**
     * The citation fingerprint a document's state holds while its chunks are being
     * re-cited in place. No chunk ever carries it, and no title and URL hash to it
     * (a fingerprint is 64 hex digits), so a row left holding it — the update's
     * outcome unknown, or the new fingerprint not recorded — matches neither the
     * source's citation nor any chunk, and the document is embedded again.
     */
    static final String CITATION_PENDING = "pending";

    private final SourceConnectors connectors;
    private final HtmlToMarkdownConverter converter;
    private final IIngestionStateStore stateStore;
    private final DocumentExtractors extractors;
    private final EmbeddingModelFactory embeddingModelFactory;
    private final EmbeddingStoreFactory embeddingStoreFactory;
    private final MeterRegistry meterRegistry;

    /**
     * Writes the companion text of media segments. Field-injected; null in a
     * hand-assembled pipeline, where a media segment that needs a caption is
     * indexed by its native vector alone (or not at all under {@code CAPTION}).
     */
    @Inject
    CompanionTextGenerator companionText;

    /**
     * §9's second acknowledgement: with this on, a source reads media only when its
     * {@code settings.media.acknowledgePaidTier} is set too — that its provider
     * keys are on a paid tier, whose terms do not use the content to improve the
     * model.
     */
    @ConfigProperty(name = "eddi.rag.multimodal.require-paid-tier-ack", defaultValue = "false")
    boolean requirePaidTierAck = false;

    /**
     * Asked by method, not by field: another bean holds this one through a client
     * proxy, whose fields are never configured.
     */
    boolean requiresPaidTierAck() {
        return requirePaidTierAck;
    }

    /**
     * The companion parameters that name the model: a {@code ${vars:…}} one is
     * expanded before it is hashed, so changing the variable re-captions. The
     * others are hashed as written — a rotated credential must not re-embed every
     * image.
     */
    private static final List<String> MODEL_NAMING_PARAMETERS = List.of("modelName", "model", "deploymentName");

    /** The signature with the companion model's name as written. */
    static String mediaSignature(MultimodalSettings multimodal) {
        return mediaSignature(multimodal, UnaryOperator.identity());
    }

    /**
     * The settings a media document's entries depend on, hashed into its change
     * key: changing any of them re-embeds the media, and nothing else does.
     *
     * @param expand
     *            expands a global variable in the parameters that name the model
     */
    static String mediaSignature(MultimodalSettings multimodal, UnaryOperator<String> expand) {
        if (multimodal == null) {
            return ContentHashes.sha256("none").substring(0, 16);
        }
        StringBuilder signature = new StringBuilder();
        signature.append("modalities=").append(multimodal.modalitiesOrDefault());
        for (MediaModality modality : MediaModality.values()) {
            signature.append(';').append(modality.id()).append('=')
                    .append(multimodal.vectorsOrDefault().configured(modality));
        }
        MultimodalSettings.CompanionText companion = multimodal.getCompanionText();
        if (companion != null && companion.configured()) {
            Map<String, String> parameters = companion.getParameters() == null
                    ? new TreeMap<>()
                    : new TreeMap<>(companion.getParameters());
            for (String name : MODEL_NAMING_PARAMETERS) {
                parameters.computeIfPresent(name, (key, value) -> expand.apply(value));
            }
            signature.append(";companion=").append(companion.getProvider().trim())
                    .append('|').append(parameters.containsKey("modelName") ? parameters.get("modelName") : parameters.get("model"))
                    .append('|').append(companion.instructionsOrDefault())
                    .append('|').append(companion.maxOutputTokensOrDefault())
                    // The provider parameters too (temperature, for one): they shape the caption.
                    .append('|').append(parameters);
        }
        return ContentHashes.sha256(signature.toString()).substring(0, 16);
    }

    /**
     * Expands {@code ${vars:…}} in the companion model's name; null when assembled
     * by hand.
     */
    @Inject
    GlobalVariableResolver globalVariables;

    String currentMediaSignature(MultimodalSettings multimodal) {
        return mediaSignature(multimodal, value -> globalVariables == null ? value : globalVariables.resolveValue(value));
    }

    /**
     * Where a connector gets the credential for an authenticated provider —
     * {@code SERVICE} connections only. Field-injected so the hand-assembled
     * pipeline keeps working: it gets {@link SourceCredentials#NONE}, which
     * refuses, and the two built-in connectors never ask.
     */
    @Inject
    SourceCredentials sourceCredentials = SourceCredentials.NONE;

    /** Null for a pipeline assembled by hand, which then writes no audit entry. */
    @Inject
    PersonalSourceAudit personalSourceAudit;

    /**
     * Refuses a run into a vector space other than the one the store holds, and
     * checks the size of the first embedding. Field-injected so the constructors
     * keep their shape; null for a pipeline assembled by hand, which then skips the
     * check.
     */
    @Inject
    VectorSpaceGuard vectorSpaceGuard;

    /**
     * The pipeline with the two built-in connectors, for callers that assemble it
     * by hand rather than through CDI.
     */
    public IngestionPipeline(WebCrawler crawler,
            HtmlToMarkdownConverter converter,
            IIngestionStateStore stateStore,
            IIngestedFileStore fileStore,
            DocumentExtractors extractors,
            EmbeddingModelFactory embeddingModelFactory,
            EmbeddingStoreFactory embeddingStoreFactory,
            MeterRegistry meterRegistry) {
        this(SourceConnectors.of(new WebSourceConnector(crawler), new UploadSourceConnector(fileStore)),
                converter, stateStore, extractors, embeddingModelFactory, embeddingStoreFactory, meterRegistry);
    }

    @Inject
    public IngestionPipeline(SourceConnectors connectors,
            HtmlToMarkdownConverter converter,
            IIngestionStateStore stateStore,
            DocumentExtractors extractors,
            EmbeddingModelFactory embeddingModelFactory,
            EmbeddingStoreFactory embeddingStoreFactory,
            MeterRegistry meterRegistry) {
        this.connectors = connectors;
        this.converter = converter;
        this.stateStore = stateStore;
        this.extractors = extractors;
        this.embeddingModelFactory = embeddingModelFactory;
        this.embeddingStoreFactory = embeddingStoreFactory;
        this.meterRegistry = meterRegistry;
    }

    /** What a run is for. */
    public enum Mode {
        /** Crawl, embed, and reconcile. */
        INGEST,
        /**
         * Crawl and report what would change, embedding nothing and recording nothing.
         * Lets an operator see the effect of a scope or exclusion before paying for it.
         */
        PREVIEW
    }

    /**
     * Runs a source. Blocks for the length of the crawl — call it on its own
     * thread.
     *
     * @param ragConfigId
     *            the knowledge base's resource id, used to scope ingestion state
     */
    public IngestionReport run(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, Mode mode) {
        return run(ragConfigId, knowledgeBase, source, mode, null);
    }

    /**
     * Claims a run for this source before any work starts, so a caller that hands
     * the work to another thread can answer its own caller truthfully.
     *
     * <p>
     * Without this, two requests arriving together both saw no active run, both
     * answered "started", and only one of the two workers won the claim inside
     * {@link #run} — the other returned {@code ALREADY_RUNNING} into a log line
     * nobody reads, having crawled nothing.
     *
     * @return the run id to pass back into {@code run}, or empty when a run is
     *         already in flight
     */
    public Optional<String> reserveRun(String ragConfigId, IngestionSource source) {
        // A run whose process died is still marked RUNNING and would block this
        // source indefinitely; nothing else calls this.
        return claimSlot(ragConfigId, source, RUN_LEASE);
    }

    private Optional<String> claimSlot(String ragConfigId, IngestionSource source, Duration lease) {
        String sourceKey = stateKey(ragConfigId, source);
        stateStore.reapStaleRuns(sourceKey, staleBefore(source));
        return stateStore.startRun(sourceKey, Instant.now().plus(lease));
    }

    /**
     * Keeps a run's claim alive while this process works on it, for as long as a
     * run may take at all: one that hangs past its budget and the margin is given
     * up as before.
     */
    private MaintenanceClaimLease keepAlive(String sourceKey, String runId, IngestionSource source) {
        Instant now = Instant.now();
        Instant last = now.plus(staleRunThreshold(source));
        return new MaintenanceClaimLease(runId, now, RUN_LEASE, () -> {
            Instant next = Instant.now().plus(RUN_LEASE);
            Instant until = next.isBefore(last) ? next : last;
            return stateStore.renewRun(sourceKey, runId, until) ? Optional.of(until) : Optional.empty();
        }, heartbeat, Clock.systemUTC(), "source " + source.getName());
    }

    /**
     * Until when a scheduled run of this source should not start, because its last
     * run was stopped by the embedding provider's rate limit and the provider is
     * not taking calls yet.
     *
     * <p>
     * Asked before the source is listed or the provider called: without it a
     * {@code *}{@code /10} cron re-listed a whole drive and spent the provider's
     * quota again on every fire until the quota came back, only to stop as
     * {@code THROTTLED} once more. The time is the last run's {@code resumeAfter};
     * a run that recorded none (the provider named no time for a rate limit) waits
     * {@link #throttleCooldown} from when it finished.
     *
     * <p>
     * Only the source's latest run counts: once a run gets past the throttle, the
     * gate is open. A store that cannot answer opens it too — a gate that fails
     * closed would stop a source for good over a read error.
     *
     * @return the time the provider takes calls again, while it is still ahead;
     *         empty when a run may start now
     */
    public Optional<Instant> throttledUntil(String ragConfigId, IngestionSource source) {
        List<IngestionRun> latest;
        try {
            latest = stateStore.listRuns(stateKey(ragConfigId, source), 1);
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not read the last run of source '%s'; not holding it back",
                    LogSanitizer.sanitize(source.getName()));
            return Optional.empty();
        }
        if (latest.isEmpty()) {
            return Optional.empty();
        }
        IngestionRun last = latest.get(0);
        if (last.status() == IngestionRun.Status.RUNNING
                || !WebCrawler.StopReason.THROTTLED.name().equals(last.stopReason())) {
            return Optional.empty();
        }
        Instant until = last.resumeAfter();
        if (until == null && last.finishedAt() != null) {
            until = last.finishedAt().plus(throttleCooldown);
        }
        return until != null && until.isAfter(clock.get()) ? Optional.of(until) : Optional.empty();
    }

    /**
     * When the provider takes calls again after the refusal that stopped a run.
     *
     * <ul>
     * <li>A daily quota: the provider's documented reset — Gemini's is midnight
     * Pacific time — or, where none is known, the delay it named, or
     * {@link #dailyCooldown}.</li>
     * <li>A rate limit: the delay the provider named, or null when it named none —
     * not the 30 s fallback, which is a guess. The gate then uses
     * {@link #throttleCooldown}.</li>
     * </ul>
     */
    Instant resumeAfter(ProviderThrottledException e, Instant now) {
        if (e.daily()) {
            if (e.quotaId() == null && e.retryAfter() != null) {
                // Judged daily only by the length of the delay the provider named, not by
                // a quota it named: that delay is the better answer.
                return now.plus(e.retryAfter());
            }
            Optional<Instant> reset = ProviderRetryHints.dailyReset(e.provider(), now);
            if (reset.isPresent()) {
                return reset.get();
            }
            return now.plus(e.retryAfter() != null ? e.retryAfter() : dailyCooldown);
        }
        return e.retryAfter() == null ? null : now.plus(e.retryAfter());
    }

    /**
     * Releases a reservation that will never be worked on — the worker thread could
     * not be started. Leaving it claimed would block the source until it is reaped.
     */
    public void abandonReservation(String ragConfigId, IngestionSource source, String runId, String reason) {
        finish(Mode.INGEST, runId, stateKey(ragConfigId, source),
                IngestionReport.failed(runId, source.effectiveId(), reason), IngestionRun.Status.FAILED);
    }

    /**
     * @param reservedRunId
     *            a run already claimed by {@link #reserveRun}, or null to claim one
     *            here. Passing one claimed elsewhere is what stops the claim being
     *            taken twice.
     */
    public IngestionReport run(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, Mode mode,
                               String reservedRunId) {
        return run(ragConfigId, knowledgeBase, source, mode, reservedRunId, null);
    }

    /**
     * @param trigger
     *            what started the run, recorded on its history row; null when the
     *            caller does not say
     */
    public IngestionReport run(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, Mode mode,
                               String reservedRunId, IngestionRun.Trigger trigger) {
        return run(ragConfigId, knowledgeBase, source, mode, reservedRunId, trigger, new RunStore());
    }

    /**
     * @param runStore
     *            told which store the run holds and whether it wrote there, also
     *            when the run throws
     */
    public IngestionReport run(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, Mode mode,
                               String reservedRunId, IngestionRun.Trigger trigger, RunStore runStore) {

        String sourceKey = stateKey(ragConfigId, source);
        IngestionReport early;
        String sizing = null;
        try {
            source.validateStored();
            String name = knowledgeBase.getName();
            boolean keyedByName = !KnowledgeBaseStorage.usesIdNamespace(knowledgeBase);
            if (keyedByName && (name == null || name.isBlank())) {
                early = IngestionReport.failed(reservedRunId, source.effectiveId(),
                        "The knowledge base has no name, and its name is what the vector store is keyed by");
            } else if (!source.isEnabled() && mode == Mode.INGEST) {
                early = IngestionReport.skipped(source.effectiveId(), "Source is disabled");
            } else {
                String refusal = mode == Mode.INGEST ? refusedAtStart(knowledgeBase, source) : null;
                sizing = mode == Mode.INGEST && refusal == null ? sizingProblem(ragConfigId, knowledgeBase, source) : null;
                early = refusal == null ? null : IngestionReport.failed(reservedRunId, source.effectiveId(), refusal);
            }
        } catch (RuntimeException e) {
            // Validation runs after the reservation exists, so an invalid source must
            // not leave the run claimed.
            releaseIfReserved(mode, reservedRunId, sourceKey, source, describe(e));
            throw e;
        }
        if (early != null) {
            releaseIfReserved(mode, reservedRunId, sourceKey, source, early.message());
            return early;
        }

        // Only a metric tag now; the store is addressed by ragConfigId.
        String knowledgeBaseId = knowledgeBase.getName() != null ? knowledgeBase.getName() : ragConfigId;
        String runId;
        if (mode == Mode.INGEST) {
            if (reservedRunId != null) {
                runId = reservedRunId;
            } else {
                stateStore.reapStaleRuns(sourceKey, staleBefore(source));
                var claimed = stateStore.startRun(sourceKey, Instant.now().plus(RUN_LEASE));
                if (claimed.isEmpty()) {
                    // Not an error: an operator clicking "run now" while a scheduled run
                    // is in flight should be told, not start a second crawl into one
                    // store.
                    return IngestionReport.alreadyRunning(source.effectiveId());
                }
                runId = claimed.get();
            }
        } else {
            // Unique per execution: a connector keys per-run state (a rate-limit
            // cooldown) by it, and two previews of one source must not share it.
            runId = "preview-" + UUID.randomUUID();
        }

        Instant startedAt = Instant.now();
        Collector collector = new Collector(knowledgeBase, ragConfigId, knowledgeBaseId, source, sourceKey, runId, mode,
                trigger);
        collector.runStore = runStore;
        if (sizing != null) {
            collector.refuseEmbedding(sizing, trigger != IngestionRun.Trigger.CONTINUATION);
        }
        // Written once at the start so the trigger is on the row before the first
        // document, not only after the first progress interval.
        collector.reportProgress(true);

        // Everything after the run is claimed is guarded, and by Throwable rather
        // than Exception. A claimed run that is never finished blocks its source for
        // good: manual runs answer 409 and every scheduled fire fails until the row
        // is reaped. The ways out are not all RuntimeExceptions — a state-store
        // failure, an OutOfMemoryError, or a StackOverflowError from a pathological
        // page are each enough.
        MaintenanceClaimLease lease = mode == Mode.INGEST ? keepAlive(sourceKey, runId, source) : null;
        try {
            reconcileStoreFingerprint(mode, ragConfigId, knowledgeBase, knowledgeBaseId, source, sourceKey, collector);
            reconcileStateGeneration(mode, ragConfigId, knowledgeBase, knowledgeBaseId, source, sourceKey, collector);
            reconcileExtractionPolicy(mode, knowledgeBaseId, source, sourceKey, collector);
            if (mode == Mode.INGEST) {
                markForSweepIfFresh(source, sourceKey, runId);
                collector.applyOwedRemovals();
                // Given up by a node from before deletions were retried for ever; its
                // document stays retrievable until somebody takes it up again.
                stateStore.rearmFailedDeletions(sourceKey, runId, clock.get());
            }
            SourceConnector connector = connectors.forType(source.getType());
            // Set before the access check, not after it: the check, discovery and every
            // fetch draw on one budget, so a request or a retry cannot start a fresh
            // allowance past the point the run has to stop. It is also the run's one
            // deadline: discovery stops at it, and a provider's rate limit is waited out
            // only as long as it allows.
            Instant deadline = uploadDeadline(clock.get(), source);
            collector.deadline = deadline;
            SourceContext context = new SourceContext(source, sourceKey, runId, mode == Mode.PREVIEW,
                    sourceCredentials, deadline,
                    // With the media the source reads, which a connector cannot work out: it
                    // depends on the knowledge base's multimodal block.
                    source.mediaModalities(knowledgeBase.getMultimodal(), requirePaidTierAck),
                    currentMediaSignature(knowledgeBase.getMultimodal()),
                    new IngestionSourceRef(ragConfigId, source.effectiveId()), collector::stillWanted);
            if (personalSourceAudit != null) {
                personalSourceAudit.runStarted(ragConfigId, knowledgeBase, source, runId, mode == Mode.PREVIEW);
            }
            // A continuation drains what an earlier listing queued and lists nothing,
            // so it concludes nothing about what is gone: INCREMENTAL coverage.
            boolean drainOnly = mode == Mode.INGEST && trigger == IngestionRun.Trigger.CONTINUATION;
            SourceRun sourceRun;
            boolean drains = true;
            if (drainOnly) {
                sourceRun = new SourceRun(WebCrawler.StopReason.COMPLETED, Coverage.INCREMENTAL, false, null, null,
                        null);
                if (KnowledgeBaseAudience.readsPersonalAccount(source)) {
                    // Listing nothing, a continuation would never see that another account
                    // was linked, and would drain what the previous one queued.
                    SourceRun stopped = checkLinkedAccount(connector, context, source, mode, collector);
                    if (stopped != null) {
                        sourceRun = stopped;
                        drains = false;
                    }
                }
            } else {
                sourceRun = discover(connector, context, source, mode, collector);
                collector.flushQueue();
            }

            // Added to, not assigned: a file retired as unreadable during the run is
            // already counted.
            collector.tombstoned += reconcileDeletions(source, sourceKey, runId, mode, sourceRun, collector);
            if (collector.absenceSettled && collector.settleCursor != null) {
                // Before the drain, which may drop the cursors again.
                collector.settleCursor.run();
            }

            if (mode == Mode.INGEST) {
                // After the reconciliation, which judges the listing alone: whatever the
                // drain then meets — a throttle, the deadline — says nothing about which
                // documents exist.
                collector.retryWithdrawals();
                if (drains) {
                    drain(connector, context, ragConfigId, source, sourceKey, runId, collector);
                }
                sourceRun = afterDrain(sourceRun, collector);
                if (!collector.claimsKept) {
                    // cancelWork leaves this run's own claims alone and reports nothing
                    // withdrawn: with claims still held, a held document must stay held.
                    collector.retryWithdrawals();
                }
                deferForBudget(sourceKey, collector);
                armContinuation(ragConfigId, source, sourceKey, collector);
            }

            // A run that wrote nothing (every document unchanged) never meets the
            // retired store's refusal, yet its documents are not in the knowledge
            // base's current store: report that rather than success.
            if (mode == Mode.INGEST && collector.storeRefused == null && collector.store != null
                    && EmbeddingStoreFactory.isRetired(collector.store)) {
                collector.storeRefused = new InMemoryStoreRetiredException(knowledgeBaseId).getMessage();
            }

            if (sourceRun.summary() != null && mode == Mode.INGEST) {
                LOGGER.infof("Source '%s': %s", LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(sourceRun.summary()));
            }
            collector.settleUnrecordedSpend();
            IngestionReport report = collector.toReport(sourceRun.stopReason(), null, startedAt,
                    mode == Mode.PREVIEW ? sourceRun.summary() : null);
            finish(mode, runId, sourceKey, report, statusFor(collector), trigger, collector.changeFeed);
            return report;
        } catch (Throwable t) {
            LOGGER.errorf(t, "Ingestion failed for source '%s'", LogSanitizer.sanitize(source.getName()));
            try {
                collector.settleUnrecordedSpend();
                // What the caller reads in the run history: no driver text or SQL. The
                // log line above has the whole failure.
                String failure = RagFailures.clientMessage(t);
                IngestionReport report = collector.toReport(null,
                        collector.sizeRefusal == null ? failure : collector.sizeRefusal + " Removing what left the source failed too: " + failure,
                        startedAt, null);
                finish(mode, runId, sourceKey, report, IngestionRun.Status.FAILED, trigger, collector.changeFeed);
                if (t instanceof Error error) {
                    // Recorded, then rethrown: an Error says the JVM is in trouble and
                    // swallowing it would hide that.
                    throw error;
                }
                return report;
            } catch (RuntimeException closingFailure) {
                LOGGER.errorf(closingFailure, "Could not close the failed ingestion run for source '%s' — it will "
                        + "be reaped", LogSanitizer.sanitize(source.getName()));
                throw closingFailure;
            }
        } finally {
            if (lease != null) {
                lease.close();
            }
        }
    }

    /**
     * Why the knowledge base's store cannot take what its sources already hold — a
     * backfill under way, or a change feed that has grown the corpus past what any
     * one run's limit says — or null. Counted only when the store would refuse a
     * large source at all, and only up to the threshold, so a store that can take
     * anything costs no reads.
     */
    private String storedSizeProblem(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource running) {
        int threshold = KnowledgeBaseSizing.LARGE_SOURCE_DOCUMENTS;
        if (KnowledgeBaseSizing.findProblemAtSize(knowledgeBase, threshold + 1L) == null) {
            return null;
        }
        // The knowledge base's sources, and the running one whether or not it is among
        // them.
        Set<String> keys = new LinkedHashSet<>();
        keys.add(stateKey(ragConfigId, running));
        if (knowledgeBase.getSources() != null) {
            for (IngestionSource each : knowledgeBase.getSources()) {
                if (each != null) {
                    keys.add(stateKey(ragConfigId, each));
                }
            }
        }
        long stored = 0;
        try {
            for (String key : keys) {
                // Ingested or queued: a backfill's queue is what is about to be stored.
                stored += stateStore.countHeldDocuments(key, threshold + 1);
                if (stored > threshold) {
                    return KnowledgeBaseSizing.findProblemAtSize(knowledgeBase, stored);
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not count the documents of knowledge base %s", LogSanitizer.sanitize(ragConfigId));
        }
        return null;
    }

    /**
     * Why the knowledge base's store cannot take more, or null. Saving refuses this
     * too; it is met here by a knowledge base stored before the rule, or one that
     * has grown. Such a run still lists the source and removes what left it, embeds
     * nothing and ends {@code FAILED} with this message: removing needs no room,
     * and without it a deleted document would stay retrievable until somebody
     * changed the store.
     */
    private String sizingProblem(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        String sizing = KnowledgeBaseSizing.findProblem(knowledgeBase);
        return sizing != null ? sizing : storedSizeProblem(ragConfigId, knowledgeBase, source);
    }

    /**
     * Why a run of {@code source} must not start, or null: a budget it cannot
     * enforce. Checked once, before the source is listed or anything is spent — a
     * run that started would fail every document the same way instead.
     */
    String refusedAtStart(RagConfiguration knowledgeBase, IngestionSource source) {
        if (source.settings().hasDollarBudget()
                && IngestionBudgets.pricePerMillionTokens(knowledgeBase, source) == null) {
            return IngestionBudgets.unpricedMessage(knowledgeBase, source);
        }
        boolean dailyBudget = source.settings().getMaxCostPerDayUsd() != null
                || (source.getGoogleDrive() != null && source.getGoogleDrive().getMaxQuotaUnitsPerDay() != null);
        if (dailyBudget && budgets == null) {
            return "Ingestion source '" + source.getName() + "' sets a daily budget, and this node has no budget "
                    + "ledger to keep it with";
        }
        return null;
    }

    /**
     * A run only counts as failed when nothing at all came through. A stable site
     * with one dead link produced failures on every run otherwise, which trains
     * operators to ignore the status.
     */
    private static IngestionRun.Status statusFor(Collector collector) {
        if (collector.sizeRefusal != null) {
            return IngestionRun.Status.FAILED;
        }
        if (collector.storeRefused != null) {
            // Not "some documents failed": the in-memory store took nothing more. When
            // it is full, every later run says the same until an operator acts; when
            // it was replaced mid-run, the next run re-embeds into the new store.
            return IngestionRun.Status.FAILED;
        }
        if (collector.providerRefused != null) {
            // The provider account's balance is spent: every run fails the same way
            // until someone fixes the account, so say FAILED, not "paused".
            return IngestionRun.Status.FAILED;
        }
        if (collector.interrupted) {
            return IngestionRun.Status.CANCELLED;
        }
        // A budget stop is not a failed run, even when the only document it reached
        // was one too costly for any budget: what it left waits, nothing was lost.
        if (collector.costCeiling != null && collector.failed == collector.neverFits) {
            return IngestionRun.Status.COMPLETED;
        }
        boolean nothingUsable = collector.usable() == 0;
        return collector.failed > 0 && nothingUsable ? IngestionRun.Status.FAILED : IngestionRun.Status.COMPLETED;
    }

    /**
     * Makes sure the content hashes this run is about to trust describe the vector
     * store it is about to write to.
     *
     * <p>
     * A hash says what a document was embedded as, not where. An in-memory store is
     * gone after a restart and is rebuilt when the embedding configuration changes,
     * while the hashes outlive both — so every document used to read "unchanged"
     * over an empty store, and a scheduled run never refilled it. The store's
     * fingerprint is therefore recorded with the source's state, and when the store
     * this run writes to has a different one, the state is invalidated before
     * anything is compared: every document is embedded again, and conditional
     * requests are not sent, since a 304 would skip the page just the same.
     *
     * <p>
     * A source with no recorded fingerprint — all state written before this check
     * existed — counts as a mismatch, but only for a store that has a fingerprint
     * at all. External stores have none today ({@code null}), keep their data
     * across restarts, and are left exactly as they were.
     *
     * <p>
     * Invalidated first, recorded second: a crash between the two leaves rows that
     * re-embed and a fingerprint that still mismatches, so the next run settles it.
     * A preview only reports what a run would do, and writes nothing.
     */
    private void reconcileStoreFingerprint(Mode mode, String ragConfigId, RagConfiguration knowledgeBase,
                                           String knowledgeBaseId, IngestionSource source, String sourceKey,
                                           Collector collector) {

        String current;
        if (mode == Mode.INGEST) {
            // Bound for the whole run: the fingerprint checked here must describe the
            // store the run writes to. A later lookup could return a newer, empty store
            // if the knowledge base were dropped or remodelled meanwhile, and every
            // document would then pass as "unchanged" against the old store's state.
            // The store's grant first: the vector-space check may read the store's
            // catalogue, with the store's credential and no grant check of its own.
            embeddingStoreFactory.requireGranted(knowledgeBase, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            if (vectorSpaceGuard != null) {
                // Before the store is built (which may create its table) and before
                // anything is embedded: the run fails with the reason, instead of
                // writing vectors of another model next to the old ones. Read from the
                // store, not this node's cache: once per run. A knowledge base with no
                // record gets one only after its first embedding came back (below).
                vectorSpaceGuard.requireCompatibleBeforeEmbedding(ragConfigId, knowledgeBase);
            }
            collector.acquireStore();
            current = EmbeddingStoreFactory.fingerprintOf(collector.store);
        } else {
            current = embeddingStoreFactory.previewIngestionFingerprint(ragConfigId, knowledgeBase);
        }
        if (current == null) {
            return;
        }
        String recorded = stateStore.storeFingerprint(sourceKey).orElse(null);
        if (current.equals(recorded)) {
            return;
        }
        collector.reembedAll = true;
        if (mode != Mode.INGEST) {
            return;
        }
        LOGGER.infof("Source '%s' of knowledge base '%s' last wrote to %s vector store than the one it writes to now "
                + "(it was restarted, rebuilt, or its embedding configuration changed); every document is embedded again",
                LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(knowledgeBaseId),
                recorded == null ? "an unrecorded" : "a different");
        stateStore.invalidateContent(sourceKey);
        stateStore.recordStoreFingerprint(sourceKey, current);
    }

    /**
     * Makes sure the document state this run is about to trust was written against
     * the vector destination it writes to — and opens a new generation of state
     * when it was not.
     *
     * <p>
     * A content hash says what a document was embedded as, not where; the store
     * fingerprint above says it only for an in-memory store. A source whose
     * knowledge base moved to another external store kept its hashes, so its first
     * run there reported every document "unchanged" and wrote nothing where
     * retrieval now looks. The usual move clears the state when it is saved; but a
     * source removed while its removal was refused, and added back after the move,
     * kept the old location's hashes and validators until the owed removal was
     * retried — and the retry must not purge what a run at the new location has
     * written since (#1179). So the state carries its generation and destination
     * ({@link IIngestionStateStore#stateGeneration}):
     * <ul>
     * <li>recorded, at this destination — trusted, as before;</li>
     * <li>recorded, elsewhere (or not decidably here) — the hashes and validators
     * are invalidated, every document is embedded again, and a new generation
     * begins. An owed removal remembers the generation it owes, so it purges the
     * old one and never this one;</li>
     * <li>none recorded — state written before generations existed, or none. It is
     * adopted as written here, which is what every run assumed before, unless a
     * removal is owed for this source somewhere else or its vectors were already
     * removed: then nothing says this state's vectors are here, and it is
     * invalidated first.</li>
     * </ul>
     * Invalidated first, recorded second, as for the store fingerprint. A preview
     * writes nothing.
     */
    private void reconcileStateGeneration(Mode mode, String ragConfigId, RagConfiguration knowledgeBase, String knowledgeBaseId,
                                          IngestionSource source, String sourceKey, Collector collector) {
        String destination;
        try {
            // The run's own binding: the destination of the store it holds, not of a
            // second expansion that a variable edit may have moved meanwhile.
            destination = destinationOf(ragConfigId, knowledgeBase,
                    mode == Mode.INGEST ? collector.storeBinding : embeddingStoreFactory.credentialBinding(knowledgeBase));
        } catch (RuntimeException e) {
            if (mode == Mode.INGEST) {
                throw e;
            }
            return;
        }
        if (mode == Mode.INGEST) {
            collector.runStore.opened(new PinnedDestination(destination, collector.storeBinding));
        }
        RemovalGate gate = removalGate;
        if (mode == Mode.INGEST && gate != null) {
            // Against the destination of the store this run holds, before anything is
            // written to it: the check at admission resolved the store parameters on
            // its own, and a variable repointed between the two could admit the run at
            // one store and let it write into another where a removal is owed (#1179).
            gate.requireNoConflictAt(ragConfigId, source, destination);
        }
        Optional<StateGeneration> recorded = stateStore.stateGeneration(sourceKey);
        boolean trusted = recorded.isPresent()
                ? compareDestinations(recorded.get().destination(), destination) == DestinationMatch.SAME
                : !owedElsewhere(ragConfigId, sourceKey, destination);
        if (trusted && recorded.isPresent()) {
            return;
        }
        if (!trusted) {
            collector.reembedAll = true;
        }
        if (mode != Mode.INGEST) {
            return;
        }
        if (!trusted) {
            LOGGER.infof("Source '%s' of knowledge base '%s' has document state that was not written where it writes now; "
                    + "every document is embedded again", LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(knowledgeBaseId));
            stateStore.invalidateContent(sourceKey);
        }
        // Fenced by the run's claim: a run reaped since its admission must not
        // overwrite
        // the generation a replacement run recorded.
        if (!stateStore.recordStateGeneration(sourceKey, new StateGeneration(UUID.randomUUID().toString(), destination),
                collector.runId)) {
            throw new IllegalStateException("The ingestion run no longer holds its source's claim; it stops before it "
                    + "records the state generation");
        }
    }

    /**
     * Refuses a run at a destination where a removal it conflicts with is owed:
     * {@code RagSourceIngestionService}'s rule, asked again under the run's claim
     * for the destination of the store the run acquired.
     */
    @FunctionalInterface
    public interface RemovalGate {
        /**
         * @throws SourceCleanupPendingException
         *             when a conflicting removal is owed at {@code destination}
         */
        void requireNoConflictAt(String ragConfigId, IngestionSource source, String destination);
    }

    private volatile RemovalGate removalGate;

    /**
     * What the current version of a knowledge base lets a source read as media.
     *
     * <p>
     * A run, and an upload, work from the version they were given, which an editor
     * may choose among the stored ones. Permission to store an image or to send it
     * to a provider is not taken from an old version: the current one has to give
     * it too.
     */
    public record MediaPermit(Set<MediaModality> modalities, long maxMediaBytes) {
        /** Nothing: the source is gone, or the current version cannot be read. */
        public static final MediaPermit NONE = new MediaPermit(Set.of(), 0);
    }

    /** See {@link MediaPermit}. */
    @FunctionalInterface
    public interface MediaPolicy {
        /**
         * @throws RuntimeException
         *             when the current version cannot be read
         */
        MediaPermit current(String ragConfigId, String sourceId);
    }

    private volatile MediaPolicy mediaPolicy;

    /** Set once, by the service that owns the runs, as the removal gate is. */
    public void useMediaPolicy(MediaPolicy policy) {
        this.mediaPolicy = policy;
    }

    /**
     * Installs the gate every run asks before it writes; see {@link RemovalGate}.
     * Set once, by the service that owns the removals.
     */
    public void useRemovalGate(RemovalGate gate) {
        this.removalGate = gate;
    }

    /**
     * Whether a removal is owed for this source key that says its state may not
     * describe vectors at {@code destination}: one owed at another destination, or
     * one whose vectors are already gone.
     */
    private boolean owedElsewhere(String ragConfigId, String sourceKey, String destination) {
        String prefix = sourceKey + "@";
        for (PendingCleanup cleanup : stateStore.pendingCleanups(ragConfigId)) {
            if (!isCleanupOf(cleanup.cleanupKey(), prefix)) {
                continue;
            }
            if (cleanup.vectorsRemoved() || compareDestinations(cleanup.destination(), destination) != DestinationMatch.SAME) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code cleanupKey} ({@code <sourceKey>@<destination>}) is a removal
     * owed for the source whose state key plus {@code @} is {@code prefix}, and not
     * for a source whose id merely extends it: a cleanup of {@code docs@archive}
     * also starts with the prefix of {@code docs}. A pinned destination is a
     * {@code sha256:} digest that holds no {@code @}: what follows the prefix is
     * then the digest alone, and a digest that is preceded by more of an id
     * ({@code archive@sha256:…}) belongs to the longer source. An unpinned record
     * names its location instead, which cannot be told apart this way; it is
     * matched by prefix, the safe direction here, since a match only has the source
     * embedded again.
     */
    static boolean isCleanupOf(String cleanupKey, String prefix) {
        if (cleanupKey == null || !cleanupKey.startsWith(prefix)) {
            return false;
        }
        String rest = cleanupKey.substring(prefix.length());
        if (rest.startsWith(DESTINATION_PREFIX)) {
            return rest.indexOf('@') < 0;
        }
        return !rest.contains("@" + DESTINATION_PREFIX);
    }

    /**
     * What every source's text was extracted under before the policy was recorded:
     * hidden text included, the only behaviour there was.
     */
    static final String LEGACY_EXTRACTION_POLICY = "visibleTextOnly=false";

    /** The state-store key of a source's recorded extraction policy. */
    static String extractionPolicyKey(String sourceKey) {
        return "extraction-policy:" + sourceKey;
    }

    /**
     * Makes sure the content hashes this run is about to trust were made under the
     * extraction policy it applies now.
     *
     * <p>
     * A hash is taken from the bytes (an upload) or answered by a validator (a
     * 304), before anything is extracted, so a document whose bytes did not change
     * is skipped whatever the policy now says: text extracted with
     * {@code visibleTextOnly} off stayed retrievable after it was turned on, and
     * uploads indexed before it became their default kept their hidden text. So the
     * effective policy is recorded per source, and when it differs from the
     * recorded one every document is extracted and embedded again. A source with
     * none recorded was extracted under {@link #LEGACY_EXTRACTION_POLICY}: an
     * upload (on by default) is re-extracted once, a web source that leaves it off
     * is not.
     *
     * <p>
     * Invalidated first, recorded second, as for the store fingerprint. A preview
     * writes nothing.
     */
    private void reconcileExtractionPolicy(Mode mode, String knowledgeBaseId, IngestionSource source, String sourceKey,
                                           Collector collector) {
        String current = "visibleTextOnly=" + source.settings().visibleTextOnlyOrDefault(source.isUpload());
        String key = extractionPolicyKey(sourceKey);
        String recorded = stateStore.storeFingerprint(key).orElse(LEGACY_EXTRACTION_POLICY);
        if (current.equals(recorded)) {
            return;
        }
        collector.reembedAll = true;
        if (mode != Mode.INGEST) {
            return;
        }
        LOGGER.infof("Source '%s' of knowledge base '%s' was extracted with %s and is now extracted with %s; every document is "
                + "extracted and embedded again", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(knowledgeBaseId),
                LogSanitizer.sanitize(recorded), current);
        stateStore.invalidateContent(sourceKey);
        stateStore.recordStoreFingerprint(key, current);
    }

    /**
     * Removes the vectors of documents that have gone from the source — but only
     * when the crawl actually covered it.
     *
     * <p>
     * A crawl that hit its page cap, ran out of time, or was cancelled saw an
     * arbitrary subset. Treating that subset as the whole truth is how a knowledge
     * base empties itself because a site was slow.
     */
    private int reconcileDeletions(IngestionSource source, String sourceKey, String runId, Mode mode,
                                   SourceRun sourceRun, Collector collector) {

        if (mode != Mode.INGEST) {
            return 0;
        }
        if (collector.grantRefused) {
            // A document this run could not process for want of a grant is still in the
            // source; counted as missed it would be tombstoned after enough refused runs.
            collector.tombstoningSkipped = true;
            LOGGER.infof("Not reconciling deletions for source '%s': the run was refused a vault grant",
                    LogSanitizer.sanitize(source.getName()));
            return 0;
        }
        if (sourceRun.coverage() == Coverage.INCREMENTAL) {
            // A change feed reports deletions as DELETE items, already applied.
            // Absence from it means nothing.
            return 0;
        }
        if (!sourceRun.coveredWholeSource()) {
            collector.tombstoningSkipped = true;
            LOGGER.infof("Not reconciling deletions for source '%s': the run stopped at %s rather than covering "
                    + "the source", LogSanitizer.sanitize(source.getName()),
                    sourceRun.incompleteReason() != null ? sourceRun.incompleteReason() : sourceRun.stopReason());
            return 0;
        }
        if (collector.unreachableMarkLost) {
            // A document the source listed could not be marked as looked at: counted
            // now, it would be a miss, and with tombstoneAfterMissedRuns=1 its chunks
            // would go although the source still has it. The next run reconciles.
            collector.tombstoningSkipped = true;
            LOGGER.infof("Not reconciling deletions for source '%s': a document the run saw but could not process "
                    + "could not be marked as seen", LogSanitizer.sanitize(source.getName()));
            return 0;
        }
        // A complete listing is also the authority on queued work: a document it did
        // not see — gone from the source, or outside its scope now — has nothing left
        // to fetch. Only here, never for a partial listing, which saw a subset.
        // Not by a superseded run: what it queued may be all its successor knows of.
        if (!collector.stillOwnsRun(true)) {
            return 0;
        }
        withdrawUnlistedWork(source, sourceKey, runId);
        int threshold = source.settings().tombstoneAfterMissedRunsOrDefault();
        boolean scopeChanged = scopeChanged(source, sourceKey, sourceRun);
        // Every miss, so that one still short of the threshold is known: the next run
        // has to list again to count it, which a change feed would not do.
        List<DocumentState> missing = stateStore.bumpAndFindMissing(sourceKey, runId, 1);
        List<DocumentState> gone = scopeChanged
                ? outsideTheNewScope(missing, runId, threshold, collector.listed)
                : missing.stream().filter(document -> document.missedRuns() >= threshold).toList();
        boolean waiting = missing.stream().filter(document -> !SWEEP_MARKER.equals(document.documentId())).count() > gone
                .stream().filter(document -> !SWEEP_MARKER.equals(document.documentId())).count();
        // Asked after the bump: a superseded run's bump matches nothing, which is not
        // "nothing is missing".
        if (!collector.stillOwnsRun(true)) {
            return 0;
        }
        if (gone.isEmpty()) {
            recordAppliedScope(sourceKey, sourceRun);
            collector.absenceSettled = !waiting;
            return 0;
        }

        // Vectors first, tombstone afterwards, and only for what was actually
        // removed. The other order is durable in the wrong direction: a crash or a
        // store that refuses the delete leaves a document flagged gone with its
        // chunks still retrievable, and a tombstoned document is never reported
        // again — so nothing would ever come back for them.
        List<String> removedIds = new ArrayList<>();
        boolean sweptOrphans = false;
        boolean allRemoved = true;
        // A removal that failed and can succeed later; not a store that cannot delete
        // at all, which would otherwise force a full listing on every run.
        boolean retryable = false;
        for (DocumentState document : gone) {
            if (SWEEP_MARKER.equals(document.documentId())) {
                sweptOrphans = sweepOrphans(source, sourceKey, runId, collector);
                // Its wait for an empty work table does not hold the listing open: one
                // permanently failing document would then have every run list again.
                retryable |= collector.grantRefused;
                continue;
            }
            if (collector.unverifiedDocuments.contains(document.documentId())) {
                // Present this run, only not confirmed as seen (the unreachable mark
                // may not have been written): its chunks are not deleted, and it is not
                // tombstoned.
                continue;
            }
            // The row's hash and validators are cleared BEFORE the removal, as
            // withdrawBlanked does: a removal that succeeds followed by a tombstone
            // write that fails would otherwise leave a live row whose hash vouches for
            // vectors that are gone, and the document coming back (its folder included
            // again) would be reported unchanged and never embedded. Cleared, the row
            // makes the next run either remove again and tombstone, or embed afresh.
            try {
                stateStore.recordContentVersion(sourceKey, document.documentId(), runId, null, null, null);
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not clear the content version of a deleted document of source '%s'; it stays live "
                        + "and the next run tries again", LogSanitizer.sanitize(source.getName()));
                allRemoved = false;
                retryable = true;
                continue;
            }
            try {
                // Per document: the store's grant is read again before each delete.
                if (!collector.removeChunks(document.documentId())) {
                    // The row was cleared above; the removal never started.
                    collector.restoreContentVersion(document.documentId(), document);
                    allRemoved = false;
                    retryable = true;
                    break;
                }
                removedIds.add(document.documentId());
            } catch (UnsupportedFeatureException e) {
                // Nothing was removed: the row goes back to describing the chunks that stay.
                collector.restoreContentVersion(document.documentId(), document);
                // The store cannot delete at all. Tombstone anyway — the state is
                // honest about what the source contains — and report it.
                collector.replaceUnsupported = true;
                if (!scopeChanged) {
                    removedIds.add(document.documentId());
                }
                // Under a changed scope the row stays live: a tombstoned row is not
                // reported missing again, so the next complete run would find nothing
                // to remove and record the new scope as applied with the vectors still
                // stored. Live, every run sees the change as pending until they are gone.
                allRemoved = false;
            } catch (SecretResolver.SecretNotGrantedException e) {
                // Stop deleting; what was removed so far is tombstoned below. The row
                // was cleared above, so it goes back to describing the chunks that stay.
                collector.restoreContentVersion(document.documentId(), document);
                collector.recordGrantRefusal(e);
                allRemoved = false;
                // A refusal that can lift later, like any removal that failed: the cursors
                // are forgotten so the next run lists in full and removes the chunks again.
                retryable = true;
                break;
            } catch (RuntimeException e) {
                // The row stays cleared: the store may have removed the chunks before the call
                // failed, and a hash put back would then vouch for nothing.
                boolean queued = collector.queueRemoval(document.documentId(), null);
                LOGGER.warnf(e, "Could not remove vectors for a deleted document of source '%s'; it stays live and %s",
                        LogSanitizer.sanitize(source.getName()),
                        queued ? "its queued deletion is retried" : "the next listing tries again");
                allRemoved = false;
                retryable = true;
            }
        }
        try {
            stateStore.markTombstoned(sourceKey, runId, sweptOrphans ? withMarker(removedIds) : removedIds);
        } finally {
            // Also when the tombstones could not be written and the run fails: the final
            // cursor is already saved, and an incremental run would not retry the removal.
            if (retryable) {
                forgetCursorsForRetry(source, sourceKey, runId, collector);
            }
        }
        if (allRemoved) {
            // Only once every document the new scope dropped has really gone: a
            // vector that could not be removed is still retrievable, and the next run
            // must still see the scope as changed and try again at once.
            recordAppliedScope(sourceKey, sourceRun);
        }
        collector.absenceSettled = !waiting && !retryable;
        return removedIds.size();
    }

    /**
     * A complete listing found documents gone and could not remove them all. The
     * listing's final cursor is already saved, and from it the next runs are
     * incremental: a change feed does not report those documents again, and an
     * incremental run reconciles nothing, so their vectors would stay retrievable
     * until a scheduled full resync. Forgetting the cursors makes the next listing
     * start in full, and that complete listing tries the removal again. The clear
     * is fenced on the run, so a reap after the ownership check cannot discard the
     * successor's progress.
     */
    private void forgetCursorsForRetry(IngestionSource source, String sourceKey, String runId, Collector collector) {
        if (!collector.stillOwnsRun(true)) {
            // The cursors are the successor's now.
            return;
        }
        try {
            if (stateStore.cursors(sourceKey).isEmpty()) {
                return;
            }
            if (!stateStore.clearCursorsOwnedBy(sourceKey, runId)) {
                // Reaped after the check above: the cursors are the successor's.
                return;
            }
            collector.cursorReset(CURSOR_RESET_REMOVAL_PENDING);
            LOGGER.infof("Source '%s': a deleted document's chunks could not be removed; its change cursors were "
                    + "reset, so its next listing starts in full and removes them",
                    LogSanitizer.sanitize(source.getName()));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not reset the change cursors of source '%s' after a failed removal; the chunks stay "
                    + "until its next full listing", LogSanitizer.sanitize(source.getName()));
        }
    }

    private void withdrawUnlistedWork(IngestionSource source, String sourceKey, String runId) {
        try {
            int withdrawn = stateStore.cancelUnlistedWork(sourceKey, runId);
            if (withdrawn > 0) {
                LOGGER.infof("Withdrew the queued work of %d document(s) of source '%s' that its complete listing "
                        + "no longer found", withdrawn, LogSanitizer.sanitize(source.getName()));
            }
        } catch (RuntimeException e) {
            // Housekeeping: such work is drained and meets a document that is gone or
            // outside the scope, which retrieval already hides.
            LOGGER.warnf(e, "Could not withdraw the queued work of documents source '%s' no longer lists",
                    LogSanitizer.sanitize(source.getName()));
        }
    }

    /**
     * Whether the scope this run listed differs from the one the last completed
     * reconciliation applied — a folder added to, removed from or excluded from a
     * Google Drive source.
     *
     * <p>
     * A source that never recorded a signature (its state predates folder scoping,
     * or this is its first run) is not treated as changed: there is no earlier
     * scope to compare with, and fast-tracking its first reconciliation would only
     * drop the miss grace of documents that are simply missing. The exception is a
     * SharePoint source with a folder scope: a library read whole never recorded a
     * signature, and its chunks carry no folder chain for retrieval to judge, so
     * without this the documents just scoped out would keep answering for the whole
     * grace.
     */
    private boolean scopeChanged(IngestionSource source, String sourceKey, SourceRun sourceRun) {
        if (sourceRun.scopeSignature() == null) {
            return false;
        }
        String applied = stateStore.scopeSignature(sourceKey).orElse(null);
        if (applied == null && !firstFolderScope(source) || sourceRun.scopeSignature().equals(applied)) {
            return false;
        }
        LOGGER.infof("The scope of source '%s' changed since its last completed listing; documents this listing did "
                + "not see are removed now, not after tombstoneAfterMissedRuns runs",
                LogSanitizer.sanitize(source.getName()));
        return true;
    }

    private static boolean firstFolderScope(IngestionSource source) {
        return IngestionSource.TYPE_MICROSOFT_365_FILES.equals(source.getType()) && source.getMicrosoft365Files() != null
                && source.getMicrosoft365Files().hasFolderScope();
    }

    /**
     * Of the documents a scope-changed run found missing at a threshold of one,
     * those that really left: not seen by this complete listing of the new scope.
     *
     * <p>
     * The connector lists the whole new scope, so a document it did not see is
     * outside it — or deleted, which reconciles it a run or two early and costs
     * nothing. Two rows keep their normal grace: one this run stamped as
     * unreachable (its miss count is from earlier runs, and this run learned
     * nothing about it), and the orphan-sweep marker, whose wait is about a purge,
     * not about the scope.
     */
    private static List<DocumentState> outsideTheNewScope(List<DocumentState> missing, String runId,
                                                          int threshold, Set<String> listed) {
        List<DocumentState> gone = new ArrayList<>();
        for (DocumentState document : missing) {
            if (runId.equals(document.lastRunId()) || listed.contains(document.documentId())) {
                // Listed by this run, so inside the new scope whatever became of it
                // after: a download or an embedding that failed is no reason to drop
                // its old vectors early, even when marking it unreachable failed too.
                continue;
            }
            if (SWEEP_MARKER.equals(document.documentId()) && document.missedRuns() < threshold) {
                continue;
            }
            gone.add(document);
        }
        return gone;
    }

    /**
     * Records the scope signature of a completed reconciliation. Best effort: a
     * failure only means the next completed listing applies the change again.
     */
    private void recordAppliedScope(String sourceKey, SourceRun sourceRun) {
        if (sourceRun.scopeSignature() == null) {
            return;
        }
        try {
            stateStore.recordScopeSignature(sourceKey, sourceRun.scopeSignature());
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not record the scope signature of source '%s'; the next completed listing "
                    + "applies the scope again", LogSanitizer.sanitize(sourceKey));
        }
    }

    private static List<String> withMarker(List<String> removedIds) {
        List<String> ids = new ArrayList<>(removedIds);
        ids.add(SWEEP_MARKER);
        return ids;
    }

    /**
     * When this run starts from no state at all — the first run, or the first after
     * a purge or a rename — records the marker the orphan sweep waits on.
     *
     * <p>
     * A read or write failure here only means no sweep: it is housekeeping, and
     * failing the run over it would stop the run that rebuilds the knowledge base.
     */
    private void markForSweepIfFresh(IngestionSource source, String sourceKey, String runId) {
        try {
            if (stateStore.listDocuments(sourceKey, 1).isEmpty()) {
                stateStore.recordIngested(sourceKey, SWEEP_MARKER, SWEEP_MARKER, null, null, runId, null);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not check whether source '%s' starts from no state; chunks it no longer has "
                    + "from before a purge will not be swept this time", LogSanitizer.sanitize(source.getName()));
        }
    }

    /**
     * Removes the chunks of this source that no run since its state was cleared
     * wrote — once the sweep marker has been missed as often as any document must
     * be before it is tombstoned.
     *
     * <p>
     * A purge forgets which documents a source has ingested but leaves their
     * vectors answering, so retrieval has no gap while the next run rebuilds. Every
     * document a run finds is re-embedded, and replacing a document removes its
     * older chunks — but a document that had disappeared from the source before the
     * purge is never found again, and with its state row gone nothing would ever
     * reconcile it: its chunks stayed retrievable for good, attributed to a source
     * that no longer claims them.
     *
     * <p>
     * The marker is a state row no crawl ever sees, so it is "missed" by every
     * complete run and reaches {@code tombstoneAfterMissedRuns} exactly as a
     * vanished page would. Waiting for it gives a page that was only briefly absent
     * after the purge the same grace any other page gets: once it comes back it is
     * re-embedded by a run since the purge and survives the sweep. The sweep then
     * keeps every chunk written by a run since the state was cleared — the purge
     * took the older run history with it, so the source's run history is exactly
     * those runs — and removes the rest.
     *
     * <p>
     * Only on a run that read every document it found: a document that failed to
     * embed, or that the server would not serve, still has only its old chunks, and
     * they are the ones to keep. Otherwise the marker stays live and the next such
     * run sweeps. A failure that answered the question does not hold the sweep
     * back: a 404 or 410 says the page is gone, and a file that yields no text has
     * had its old version retired already — so one dead link, or one unreadable
     * upload, no longer keeps every orphan retrievable for good.
     *
     * @return whether the sweep ran, so the marker can be retired
     */
    private boolean sweepOrphans(IngestionSource source, String sourceKey, String runId, Collector collector) {
        if (collector.inconclusive > 0 || collector.readPastBudget > 0 || collector.superseded) {
            return false;
        }
        if (workLeft(sourceKey)) {
            // Queued, deferred or failed documents still have only their old chunks —
            // the ones the sweep would remove. It waits for a run with nothing left.
            return false;
        }
        Set<String> runsSinceClear = new HashSet<>();
        runsSinceClear.add(runId);
        try {
            List<IngestionRun> history = stateStore.listRuns(sourceKey, SWEEP_RUN_LIMIT);
            if (history.size() >= SWEEP_RUN_LIMIT) {
                LOGGER.warnf("Not sweeping source '%s': more than %d runs since its state was cleared, so the list "
                        + "of runs whose chunks to keep might be incomplete", LogSanitizer.sanitize(source.getName()),
                        SWEEP_RUN_LIMIT);
                return false;
            }
            history.forEach(run -> runsSinceClear.add(run.runId()));
            EmbeddingStore<TextSegment> store = collector.store();
            if (!collector.stillOwnsRun(true)) {
                return false;
            }
            store.removeAll(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey)
                    .and(metadataKey(METADATA_RUN_ID).isNotIn(runsSinceClear)));
            collector.forgetContentIfSuperseded();
            return true;
        } catch (UnsupportedFeatureException e) {
            collector.replaceUnsupported = true;
            return true;
        } catch (SecretResolver.SecretNotGrantedException e) {
            // Not swept, and the run fails with the refusal rather than reporting success.
            collector.recordGrantRefusal(e);
            return false;
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not remove chunks that source '%s' no longer has from before its state was "
                    + "cleared; they stay retrievable and the next complete run tries again",
                    LogSanitizer.sanitize(source.getName()));
            return false;
        }
    }

    /**
     * Whether the source's work table still holds work, or failures. Unknown counts
     * as yes.
     */
    private boolean workLeft(String sourceKey) {
        try {
            WorkCounts counts = stateStore.workCounts(sourceKey, clock.get());
            return counts.outstanding() + counts.failed() > 0;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private void releaseIfReserved(Mode mode, String reservedRunId, String sourceKey, IngestionSource source,
                                   String reason) {
        if (mode != Mode.INGEST || reservedRunId == null) {
            return;
        }
        finish(mode, reservedRunId, sourceKey, IngestionReport.failed(reservedRunId, source.effectiveId(), reason),
                IngestionRun.Status.FAILED);
    }

    private void finish(Mode mode, String runId, String sourceKey, IngestionReport report,
                        IngestionRun.Status status) {
        finish(mode, runId, sourceKey, report, status, null);
    }

    private void finish(Mode mode, String runId, String sourceKey, IngestionReport report,
                        IngestionRun.Status status, IngestionRun.Trigger trigger) {
        finish(mode, runId, sourceKey, report, status, trigger, null);
    }

    private void finish(Mode mode, String runId, String sourceKey, IngestionReport report,
                        IngestionRun.Status status, IngestionRun.Trigger trigger, ChangeFeed changeFeed) {
        if (mode != Mode.INGEST) {
            return;
        }
        stateStore.finishRun(new IngestionRun(runId, sourceKey, status, null, Instant.now(),
                report.documentsSeen(), report.documentsIngested(), report.documentsUnchanged(),
                report.documentsFailed(), report.documentsTombstoned(), report.segmentsStored(),
                report.costUsd(), report.message(), report.documentsSkipped(),
                report.stopReason() == null ? null : report.stopReason().name(), trigger,
                report.documentsThrottled(), report.resumeAfter(),
                changeFeed == null ? null : changeFeed.status().name(),
                changeFeed == null ? 0 : changeFeed.changes(), report.media()));
    }

    /**
     * Removes one document's vectors now, rather than at the next run.
     *
     * <p>
     * Deleting an uploaded file has to take its content out of retrieval
     * immediately. Leaving that to the next run would mean an operator who removes
     * a document because it should not have been there is told it is gone while
     * agents keep answering from it until the cron fires — which, for a source with
     * no cron, is never.
     *
     * @param claimId
     *            the maintenance claim the caller holds on the source; neither the
     *            state write nor the removal reaches what a run that took over from
     *            it has written
     * @return whether the chunks are gone, still there because the store cannot
     *         delete by metadata, or still there because the delete failed — the
     *         last of which the caller must not treat as done
     */
    public ForgetOutcome forgetDocument(String ragConfigId, RagConfiguration knowledgeBase,
                                        IngestionSource source, String documentId, String claimId) {

        String sourceKey = stateKey(ragConfigId, source);
        // A key the vault grant withholds from knowledge-base work is not an outage:
        // thrown before the state changes, so nothing is tombstoned and the caller
        // reports the refusal instead of asking for a retry that cannot succeed.
        embeddingStoreFactory.requireGranted(knowledgeBase, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
        // The store is acquired before the state changes, too: its lookup checks the
        // grant again, and a grant narrowed since the check above must refuse with
        // nothing tombstoned — and as a refusal, not as FAILED, so the caller keeps
        // the refusal's status instead of asking for a retry that cannot succeed.
        EmbeddingStore<TextSegment> store;
        try {
            store = embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw e;
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not open the vector store of knowledge base '%s' to remove document '%s'",
                    LogSanitizer.sanitize(knowledgeBase.getName()), LogSanitizer.sanitize(documentId));
            return ForgetOutcome.FAILED;
        }
        // The state row goes first. If the removal below fails, a tombstoned row
        // means the next run re-ingests the document rather than reporting it
        // unchanged over vectors that were never deleted.
        stateStore.markTombstoned(sourceKey, claimId, List.of(documentId));
        try {
            BooleanSupplier held = () -> stateStore.activeRun(sourceKey).map(run -> run.runId().equals(claimId)).orElse(false);
            return removeDocumentChunks(store, sourceKey, documentId, claimId, held)
                    ? ForgetOutcome.REMOVED
                    : ForgetOutcome.FAILED;
        } catch (UnsupportedFeatureException e) {
            LOGGER.warnf("The vector store of knowledge base '%s' cannot delete by metadata, so the chunks of "
                    + "document '%s' remain retrievable", LogSanitizer.sanitize(knowledgeBase.getName()),
                    LogSanitizer.sanitize(documentId));
            return ForgetOutcome.UNSUPPORTED;
        } catch (RuntimeException e) {
            // A store that is merely unwell. Returned, not thrown, and distinct from
            // UNSUPPORTED: the caller must keep the file. Deleting it anyway left the
            // chunks retrievable for good — the row is tombstoned, reconciliation
            // skips tombstoned rows, and no file is left to delete again. Kept, the
            // file can be deleted again once the store recovers; if a run gets to it
            // first, the tombstone makes it re-embed and so replace the chunks.
            LOGGER.errorf(e, "Could not remove the chunks of document '%s' from knowledge base '%s'",
                    LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(knowledgeBase.getName()));
            return ForgetOutcome.FAILED;
        }
    }

    /**
     * Removes the chunks of one document, and only those {@code runId} may remove:
     * the ones written by the runs the document's state lists
     * ({@link IIngestionStateStore#chunkRuns}). A worker delayed in this call can
     * outlive its claim, and the run that takes over may publish the document
     * again; its chunks carry a run id the filter does not name. The list is read
     * before the claim is checked, so it cannot hold that run.
     *
     * <p>
     * A document from before the list was kept is removed by its id alone, as it
     * always was. When the claim turns out to be lost afterwards, the source's
     * content is forgotten, so that whatever the delete took from the other run is
     * embedded again.
     *
     * @return false when the claim was lost before anything was sent
     */
    private boolean removeDocumentChunks(EmbeddingStore<TextSegment> store, String sourceKey, String documentId, String runId,
                                         BooleanSupplier stillHeld) {
        Filter document = metadataKey(METADATA_DOCUMENT_ID).isEqualTo(documentId).and(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey));
        Optional<Set<String>> writers = stateStore.chunkRuns(sourceKey, documentId);
        if (!stillHeld.getAsBoolean()) {
            return false;
        }
        if (writers.isPresent()) {
            Set<String> runs = new LinkedHashSet<>(writers.get());
            runs.add(runId);
            store.removeAll(document.and(metadataKey(METADATA_RUN_ID).isIn(runs)));
            return true;
        }
        store.removeAll(document);
        if (!stillHeld.getAsBoolean()) {
            stateStore.invalidateContent(sourceKey);
        }
        return true;
    }

    /** What became of a document's chunks. */
    public enum ForgetOutcome {
        REMOVED,
        /** The store cannot delete by metadata; the chunks are still retrievable. */
        UNSUPPORTED,
        /**
         * The store failed; the chunks are still retrievable and it is worth trying
         * again.
         */
        FAILED
    }

    /**
     * Removes everything one source ever put into the knowledge base.
     *
     * <p>
     * For a source that is being deleted, or that is changing into a kind of source
     * that cannot own the documents it already has. Without it, removing an upload
     * source deletes the only copy of its files while every vector they produced
     * stays retrievable and unreachable: no endpoint lists them, because the source
     * they belong to is gone.
     *
     * @return false when the vector store cannot delete by metadata, so the chunks
     *         are still there
     * @throws ForgetRefusedException
     *             when the vault grant refuses the removal, with the destination it
     *             addressed
     * @throws VectorRemovalFailedException
     *             when the store failed (a timeout, an outage): the chunks are
     *             still there, the source's state is kept, and the removal is worth
     *             trying again, unlike a store that cannot delete at all
     */
    public boolean forgetSource(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        return forgetSourceChecked(ragConfigId, knowledgeBase, source, null);
    }

    /**
     * {@link #forgetSource(String, RagConfiguration, IngestionSource)} at the store
     * {@code pinned} names, for a caller that was authorised for exactly that
     * binding; {@code null} expands the parameters now.
     */
    public boolean forgetSource(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, PinnedDestination pinned) {
        return forgetSourceChecked(ragConfigId, knowledgeBase, source, pinned);
    }

    /**
     * Forgets what is known about one source's documents, and nothing at the vector
     * store: its content hashes and its state rows, a run's own row included, so a
     * run in flight stops before its next embedding. For a caller that may not open
     * the store.
     */
    public void forgetSourceState(String ragConfigId, IngestionSource source) {
        String sourceKey = stateKey(ragConfigId, source);
        stateStore.invalidateContent(sourceKey);
        stateStore.purgeSource(sourceKey);
        if (KnowledgeBaseAudience.readsPersonalAccount(source)) {
            stateStore.purgeSource(accountKey(sourceKey));
        }
    }

    /**
     * Removes every vector of a knowledge base, whichever source or upload made it,
     * at the destination {@code pinned} names: with the parameters the caller took
     * from {@link #pinDestination}, never a fresh expansion.
     *
     * @throws RuntimeException
     *             when they could not be removed
     */
    public void removeAllVectors(String ragConfigId, RagConfiguration knowledgeBase, PinnedDestination pinned) {
        embeddingStoreFactory.removeKnowledgeBaseVectors(ragConfigId, knowledgeBase, pinned.binding());
    }

    /**
     * Removes the chunks one direct ingestion wrote, and nothing else, at the
     * destination {@code pinned} names.
     *
     * @throws RuntimeException
     *             when they could not be removed
     */
    public void removeIngestion(String ragConfigId, RagConfiguration knowledgeBase, PinnedDestination pinned, String ingestionId) {
        embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase, pinned.binding(), RagIngestionService.KNOWLEDGE_BASE_INGESTION)
                .removeAll(RagIngestionService.chunksOf(KnowledgeBaseStorage.chunkKbId(ragConfigId, knowledgeBase), ingestionId));
    }

    /**
     * Throws when the vault grant withholds the knowledge base's store key from
     * knowledge-base work, so the caller can refuse a change whose cleanup could
     * not run: {@link #forgetSource} would fail, and the content would stay
     * retrievable with nothing left to list it (#1179).
     */
    public void requireCanForget(RagConfiguration knowledgeBase) {
        embeddingStoreFactory.requireGranted(knowledgeBase, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
    }

    /**
     * {@link #requireCanForget(RagConfiguration)} against the parameters a removal
     * was pinned to, so the grant checked is the one the removal will use.
     */
    public void requireCanForget(RagConfiguration knowledgeBase, PinnedDestination pinned) {
        embeddingStoreFactory.requireGranted(knowledgeBase, pinned.binding(), RagIngestionService.KNOWLEDGE_BASE_INGESTION);
    }

    /**
     * A removal the vault grant refused ({@link #forgetSource}), carrying the
     * destination the refused attempt addressed: the one expansion of the store
     * parameters the grant check and the deletion were made with. The caller owes
     * the removal <em>there</em> — not at wherever a {@code ${vars:...}} points
     * when it records the debt a moment later (#1179). A
     * {@link SecretResolver.SecretNotGrantedException} like the refusal it wraps,
     * so every caller that fails closed on that still does.
     */
    public static class ForgetRefusedException extends SecretResolver.SecretNotGrantedException {
        private final transient String destination;

        ForgetRefusedException(SecretResolver.SecretNotGrantedException refusal, String destination) {
            super(refusal.getMessage());
            initCause(refusal);
            this.destination = destination;
        }

        /**
         * The digest, as {@link #destinationOf}, of the store the refused removal
         * addressed.
         */
        public String destination() {
            return destination;
        }
    }

    /**
     * The vector store failed while removing a source's chunks
     * ({@link #forgetSource}): they are still retrievable and the removal is owed,
     * as opposed to a store that cannot delete by metadata, which
     * {@code forgetSource} reports by returning false.
     */
    public static class VectorRemovalFailedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient String destination;

        VectorRemovalFailedException(String message, String destination) {
            super(message);
            this.destination = destination;
        }

        /**
         * The digest, as {@link #destinationOf}, of the store the failed removal
         * addressed: where the chunks still are, whatever the store variables expand to
         * when the failure is recorded.
         */
        public String destination() {
            return destination;
        }
    }

    private boolean forgetSourceChecked(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                        PinnedDestination authorised) {
        String sourceKey = stateKey(ragConfigId, source);
        // One expansion of the store parameters: the destination, the grant check and
        // the
        // deletion all use it, so a refusal can say exactly where the removal is owed.
        PinnedDestination pinned = authorised != null ? authorised : pinDestination(ragConfigId, knowledgeBase);
        // Forgotten as content before the chunks go, not only purged after: a purge
        // that
        // fails once the delete has succeeded must not leave hashes that vouch for
        // chunks
        // that are gone, or a same-kind source re-added at this destination would skip
        // those documents as unchanged.
        stateStore.invalidateContent(sourceKey);
        VectorRemoval removal;
        try {
            removal = removeVectors(ragConfigId, knowledgeBase, source, pinned.binding());
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw new ForgetRefusedException(e, pinned.destination());
        }
        if (removal == VectorRemoval.FAILED) {
            // Not a "false": that says the store cannot delete, and nothing is owed. The
            // chunks are still there, so the caller records the removal for a retry.
            throw new VectorRemovalFailedException("The vector store failed while removing the chunks of source " + sourceKey,
                    pinned.destination());
        }
        // Forgotten on UNSUPPORTED too, as before: nothing will ever remove those
        // chunks through this source again, and its state must not outlive it.
        stateStore.purgeSource(sourceKey);
        if (KnowledgeBaseAudience.readsPersonalAccount(source)) {
            stateStore.purgeSource(accountKey(sourceKey));
        }
        return removal == VectorRemoval.REMOVED;
    }

    /**
     * Removes the vectors one source put into the store {@code knowledgeBase}
     * addresses, and nothing else: its ingestion state and uploaded files are left
     * alone.
     *
     * <p>
     * For a removal owed at a location the knowledge base has since left (see
     * {@code RagSourceIngestionService}): a source re-added under the same id at
     * the new location shares the state key, so its state and files are its own
     * now, while the vectors at the old location are owed still.
     *
     * <p>
     * At the destination {@code pinned} names: the store is opened, and the grant
     * checked, with the parameters the caller verified (see
     * {@link #pinDestination}), never with a fresh expansion of the global
     * variables — which a repointed {@code ${vars:...}} would send to another
     * store, deleting there and acknowledging a removal still owed here.
     *
     * @return whether the chunks are gone — false when the store failed
     * @throws UnsupportedFeatureException
     *             when the store cannot delete by metadata
     * @throws SecretResolver.SecretNotGrantedException
     *             when the vault grant withholds the store's key from
     *             knowledge-base work
     */
    public boolean removeSourceVectors(String ragConfigId, RagConfiguration knowledgeBase, PinnedDestination pinned,
                                       IngestionSource source) {
        VectorRemoval removal = removeVectors(ragConfigId, knowledgeBase, source, pinned.binding());
        if (removal == VectorRemoval.UNSUPPORTED) {
            throw new UnsupportedFeatureException("The vector store cannot delete by metadata");
        }
        return removal == VectorRemoval.REMOVED;
    }

    private enum VectorRemoval {
        REMOVED, UNSUPPORTED, FAILED
    }

    /**
     * @param binding
     *            the store parameters to act with, from {@link #pinDestination};
     *            {@code null} for the configuration as it expands now
     */
    private VectorRemoval removeVectors(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source,
                                        Map<String, String> binding) {
        String sourceKey = stateKey(ragConfigId, source);
        // Thrown, not swallowed: the caller must not delete the source's files when its
        // chunks could not be removed for want of a grant (#1179).
        embeddingStoreFactory.requireGranted(knowledgeBase, binding, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
        try {
            (binding == null
                    ? embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase, RagIngestionService.KNOWLEDGE_BASE_INGESTION)
                    : embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase, binding, RagIngestionService.KNOWLEDGE_BASE_INGESTION))
                    .removeAll(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey));
            return VectorRemoval.REMOVED;
        } catch (UnsupportedFeatureException e) {
            LOGGER.warnf("The vector store of knowledge base '%s' cannot delete by metadata, so the chunks of "
                    + "removed source '%s' remain retrievable", LogSanitizer.sanitize(knowledgeBase.getName()),
                    LogSanitizer.sanitize(source.getName()));
            return VectorRemoval.UNSUPPORTED;
        } catch (SecretResolver.SecretNotGrantedException e) {
            // From the store lookup's own check (the grant changed after the one above):
            // thrown, so the caller keeps the files rather than reading "false" as done.
            throw e;
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not remove the chunks of source '%s' from knowledge base '%s'; they stay "
                    + "retrievable and nothing lists them any more",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(knowledgeBase.getName()));
            return VectorRemoval.FAILED;
        }
    }

    /**
     * Where a knowledge base's vectors are, as an opaque digest: the store type,
     * the server, database or tenant, and the table or collection — with global
     * variables expanded, the defaults the factory applies filled in, and vault
     * references left as references, exactly as the store is built. Not the
     * knowledge base's name or layout as such: two configurations that resolve to
     * one table are one destination.
     *
     * <p>
     * Two configurations with the same digest address the same vectors. Used to pin
     * an owed removal to where the vectors were when it was owed: the saved store
     * parameters may name a {@code ${vars:...}} that is repointed later, and a
     * retry that expanded it again would delete at, and acknowledge, another
     * destination. A digest rather than the text, because a MongoDB connection
     * string written into the configuration is itself a credential.
     *
     * <p>
     * A vault reference whose <em>value</em> changes is not seen: the reference is
     * what is digested, not what it resolves to.
     *
     * @throws RuntimeException
     *             when the global variables cannot be expanded
     */
    public String destinationOf(String ragConfigId, RagConfiguration knowledgeBase) {
        return destinationOf(ragConfigId, knowledgeBase, embeddingStoreFactory.credentialBinding(knowledgeBase));
    }

    /**
     * {@link #destinationOf(String, RagConfiguration)} for store parameters already
     * expanded — a binding taken once, so the digest describes the very parameters
     * the caller will act with.
     *
     * <p>
     * The digest has three parts — {@code sha256:NAME:TABLE:q} or
     * {@code sha256:NAME:TABLE:u} — so that {@link #compareDestinations} can tell
     * "the same table" from "possibly the same table". A pgvector table named
     * without a schema lands in whichever schema the connection's
     * {@code search_path} gives first; {@code docs} is {@code public.docs} only for
     * a login whose own schema has no {@code docs}. The schema is therefore kept as
     * written, not dropped as {@link KnowledgeBaseStorage#vectorSpaceLocation}
     * drops {@code public.}, and a bare name carries the login it is resolved for:
     * the same bare name under two logins is "possibly the same table", never "the
     * same". The live connection is not asked, because the destination is decided
     * before any store is opened, and opening one needs the very grant a removal
     * waits for.
     */
    public String destinationOf(String ragConfigId, RagConfiguration knowledgeBase, Map<String, String> binding) {
        // Empty for in-memory, whose location does not depend on parameters.
        Map<String, String> expanded = binding != null ? binding : knowledgeBase.getStoreParameters();
        var probe = new RagConfiguration();
        probe.setName(knowledgeBase.getName());
        probe.setStoreType(knowledgeBase.getStoreType());
        probe.setStoreNamespace(knowledgeBase.getStoreNamespace());
        probe.setStoreParameters(expanded == null ? null : new HashMap<>(expanded));
        // The physical place where there is one — server, database or tenant, and the
        // table or collection — so two names or layouts that resolve to one table are
        // one destination. The layout key only for a store without one (in-memory).
        KnowledgeBaseStorage.SpaceAddress address = KnowledgeBaseStorage.vectorSpaceAddress(ragConfigId, probe);
        if (address == null) {
            String identity = "location:" + KnowledgeBaseStorage.locationKey(ragConfigId, probe);
            return DESTINATION_PREFIX + sha256(identity) + ":" + sha256(identity) + ":" + QUALIFIED;
        }
        String table = "space:" + address.server() + "|" + address.name();
        // A bare pgvector name is the table in the first schema of the LOGIN's
        // search_path: one name under two logins may be two tables, so the login is
        // part of what names it. Two logins then share the table part and differ in
        // the named part, which compareDestinations reads as AMBIGUOUS (#1179).
        String named = address.schema() != null
                ? "space:" + address.server() + "|" + address.schema() + "." + address.name()
                : "pgvector".equals(knowledgeBase.getStoreType()) ? table + "|login=" + pgVectorUserRef(expanded) : table;
        return DESTINATION_PREFIX + sha256(named) + ":" + sha256(table) + ":" + (address.schema() == null ? UNQUALIFIED : QUALIFIED);
    }

    /**
     * The login a pgvector store connects as, as the factory reads it: the
     * {@code user} parameter, else {@code eddi}. A reference, never a resolved
     * value: the login is compared by what the configuration names.
     */
    private static String pgVectorUserRef(Map<String, String> parameters) {
        String user = parameters == null ? null : parameters.get("user");
        return user == null || user.isBlank() ? "eddi" : user.trim();
    }

    private static final String DESTINATION_PREFIX = "sha256:";
    /** The name says exactly which table it is. */
    private static final String QUALIFIED = "q";
    /** A pgvector table without a schema: which one depends on the connection. */
    private static final String UNQUALIFIED = "u";

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** How two destinations from {@link #destinationOf} relate. */
    public enum DestinationMatch {
        /** One table or collection on one server. */
        SAME,
        /** Certainly not the same. */
        DIFFERENT,
        /**
         * Undecidable without the database: one table on one server, named once with a
         * schema and once without, or named without a schema under two logins — or a
         * destination that is not known at all. A caller must neither delete as if they
         * were different nor hand over as if they were the same.
         */
        AMBIGUOUS
    }

    /**
     * Compares two destinations from {@link #destinationOf}. An unknown
     * ({@code null}) destination is {@link DestinationMatch#AMBIGUOUS}, never equal
     * to anything; a value of another shape is compared as an opaque string.
     */
    public static DestinationMatch compareDestinations(String first, String second) {
        if (first == null || second == null) {
            return DestinationMatch.AMBIGUOUS;
        }
        if (first.equals(second)) {
            return DestinationMatch.SAME;
        }
        String[] a = first.split(":", -1);
        String[] b = second.split(":", -1);
        if (a.length != 4 || b.length != 4 || !first.startsWith(DESTINATION_PREFIX) || !second.startsWith(DESTINATION_PREFIX)) {
            return DestinationMatch.DIFFERENT;
        }
        if (!a[2].equals(b[2])) {
            // Another server, or another table whatever its schema.
            return DestinationMatch.DIFFERENT;
        }
        // One table name on one server, written differently: two explicit schemas are
        // two tables; a name without a schema could be either.
        return QUALIFIED.equals(a[3]) && QUALIFIED.equals(b[3]) ? DestinationMatch.DIFFERENT : DestinationMatch.AMBIGUOUS;
    }

    /**
     * A destination and the store parameters it was computed from: what an owed
     * removal verifies and then acts with, so that the two cannot come from two
     * expansions of the global variables.
     *
     * @param destination
     *            the digest, as {@link #destinationOf}
     * @param binding
     *            the store parameters, variables expanded and vault references not,
     *            as {@link EmbeddingStoreFactory#credentialBinding}
     */
    public record PinnedDestination(String destination, Map<String, String> binding) {

        /** Without the binding: a store parameter can hold a credential. */
        @Override
        public String toString() {
            return "PinnedDestination[destination=" + destination + "]";
        }
    }

    /**
     * The one store a run holds from its start to its end, for whoever takes back
     * what it wrote.
     */
    public static final class RunStore {
        private volatile PinnedDestination destination;
        private volatile boolean written;

        void opened(PinnedDestination store) {
            destination = store;
        }

        void writing() {
            written = true;
        }

        /** {@code null} for a run that ended before it had a store. */
        PinnedDestination destination() {
            return destination;
        }

        /** Whether chunks of the run can be in the store. */
        boolean written() {
            return written;
        }
    }

    /**
     * Expands the store parameters once and returns the destination they address
     * together with the expansion — see {@link PinnedDestination}.
     *
     * @throws RuntimeException
     *             when the global variables cannot be expanded
     */
    public PinnedDestination pinDestination(String ragConfigId, RagConfiguration knowledgeBase) {
        Map<String, String> binding = embeddingStoreFactory.credentialBinding(knowledgeBase);
        return new PinnedDestination(destinationOf(ragConfigId, knowledgeBase, binding), binding);
    }

    /**
     * Removes the chunks one run wrote for a source, and nothing else.
     *
     * <p>
     * For a run that outlived its source — removed, or changed into another type —
     * while another run may already be writing under the same source key. Removing
     * by the key alone deleted that run's chunks too: a source switched from a
     * crawl to Google Drive had the first Drive run's chunks taken away by the
     * cleanup of the crawl that was still finishing. Every chunk carries the run
     * that wrote it, so the filter is the fence; nothing in the ingestion state is
     * touched.
     *
     * @param pinned
     *            the store to act at, from {@link #pinDestination}; {@code null}
     *            for the configuration as it expands now
     * @return whether the run's chunks are gone; after a
     *         {@link ForgetOutcome#FAILED} the caller records them as owed
     */
    public ForgetOutcome forgetRun(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source, String runId,
                                   PinnedDestination pinned) {
        String sourceKey = stateKey(ragConfigId, source);
        try {
            Map<String, String> binding = (pinned != null ? pinned : pinDestination(ragConfigId, knowledgeBase)).binding();
            embeddingStoreFactory.requireGranted(knowledgeBase, binding, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            embeddingStoreFactory.getOrCreate(ragConfigId, knowledgeBase, binding, RagIngestionService.KNOWLEDGE_BASE_INGESTION)
                    .removeAll(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey)
                            .and(metadataKey(METADATA_RUN_ID).isEqualTo(runId)));
            return ForgetOutcome.REMOVED;
        } catch (UnsupportedFeatureException e) {
            LOGGER.warnf("The vector store of knowledge base '%s' cannot delete by metadata, so the chunks run %s "
                    + "wrote for source '%s' remain retrievable", LogSanitizer.sanitize(knowledgeBase.getName()),
                    LogSanitizer.sanitize(runId), LogSanitizer.sanitize(source.getName()));
            return ForgetOutcome.UNSUPPORTED;
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not remove the chunks run %s wrote for source '%s' of knowledge base '%s'; they "
                    + "stay retrievable", LogSanitizer.sanitize(runId), LogSanitizer.sanitize(source.getName()),
                    LogSanitizer.sanitize(knowledgeBase.getName()));
            return ForgetOutcome.FAILED;
        }
    }

    /**
     * Claims the source's run slot for something other than a run.
     *
     * <p>
     * Deleting a file has to exclude a run, not merely notice one: a run that
     * starts between the check and the delete lists the file, loads bytes that are
     * about to go, embeds them, and records the document as ingested — which clears
     * the tombstone the delete just wrote. The file is gone and its content is
     * still retrievable, for a cron-less source indefinitely. Taking the same claim
     * a run takes is what makes that impossible rather than unlikely.
     *
     * @return the claim to pass to {@link #releaseClaim}, or empty when a run holds
     *         it
     */
    public Optional<String> claimForMaintenance(String ragConfigId, IngestionSource source) {
        return claimSlot(ragConfigId, source, staleRunThreshold(source));
    }

    /**
     * Forgets every cursor of a source under its run claim, so a run in flight
     * cannot write a checkpoint back over the reset.
     *
     * @return false when a run holds the source, and nothing was reset
     */
    public boolean resetCursors(String ragConfigId, RagConfiguration knowledgeBase, IngestionSource source) {
        Optional<String> claim = claimForMaintenance(ragConfigId, source);
        if (claim.isEmpty()) {
            return false;
        }
        try {
            stateStore.clearCursors(stateKey(ragConfigId, source));
        } finally {
            try {
                releaseClaim(ragConfigId, source, claim.get());
            } catch (RuntimeException e) {
                // The cursors are cleared either way: reporting the reset as failed would
                // be false. The claim expires on its own, or the next run reaps it.
                LOGGER.warnf(e, "Could not release the maintenance claim of source '%s' after resetting its cursors",
                        LogSanitizer.sanitize(source.getName()));
            }
        }
        meterRegistry.counter("eddi.ingestion.cursor.resets",
                meterTags(knowledgeBase.getName() != null ? knowledgeBase.getName() : ragConfigId, source).and(
                        "reason", CURSOR_RESET_OPERATOR))
                .increment();
        LOGGER.infof("The change cursors of source '%s' were reset; its next run lists it in full",
                LogSanitizer.sanitize(source.getName()));
        return true;
    }

    /**
     * The tags every {@code eddi.ingestion.*} meter of a run carries. One builder
     * for all of them, because Prometheus rejects a second registration of a meter
     * name with a different set of tag keys, and a simple registry in a test does
     * not.
     */
    static Tags meterTags(String knowledgeBaseId, IngestionSource source) {
        String type = source.getType() == null || source.getType().isBlank() ? IngestionSource.TYPE_WEB : source.getType();
        return Tags.of("knowledgeBase", String.valueOf(knowledgeBaseId), "source", String.valueOf(source.getName()), "sourceType", type);
    }

    /**
     * How long a claim taken now on {@code source} lasts without renewal — the
     * deadline {@link #claimForMaintenance} records is at most this far ahead of a
     * clock read before the call.
     */
    public Duration claimLease(IngestionSource source) {
        return staleRunThreshold(source);
    }

    /**
     * The heartbeat of a maintenance claim: moves its deadline one full lease
     * ahead, while it is still the source's running claim
     * ({@link IIngestionStateStore#renewRun}).
     *
     * @return the deadline now recorded, or empty when the claim is no longer held
     *         — reaped, closed or purged — and its holder must stop writing under
     *         it
     */
    public Optional<Instant> renewClaim(String ragConfigId, IngestionSource source, String claimId) {
        Instant deadline = staleAfterClaim(source);
        return stateStore.renewRun(stateKey(ragConfigId, source), claimId, deadline) ? Optional.of(deadline) : Optional.empty();
    }

    /**
     * Releases a claim from {@link #claimForMaintenance}.
     *
     * <p>
     * Closed as {@link IngestionRun.Status#MAINTENANCE}, which the run history does
     * not list. It used to be closed as a {@code COMPLETED} run, so deleting a file
     * made the source's "last run" an empty success and pushed the real one — with
     * its errors — out of sight.
     */
    public void releaseClaim(String ragConfigId, IngestionSource source, String claimId) {
        stateStore.finishRun(new IngestionRun(claimId, stateKey(ragConfigId, source),
                IngestionRun.Status.MAINTENANCE, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
    }

    /**
     * State is scoped to a source of a knowledge base, not to a source name.
     *
     * <p>
     * Public because the uploaded files of a source are keyed by it too: a file,
     * the document state derived from it and the vectors it produced all have to
     * answer to one key, or a purge leaves two of the three behind.
     */
    public static String stateKey(String ragConfigId, IngestionSource source) {
        return stateKeyForSourceId(ragConfigId, source.effectiveId());
    }

    /**
     * The same key, for a caller that has only the source's id left. Named apart
     * from {@link #stateKey} so that a null argument still picks one of them.
     */
    public static String stateKeyForSourceId(String ragConfigId, String sourceId) {
        return ragConfigId + ":" + sourceId;
    }

    /**
     * What a run covered, and how.
     *
     * <p>
     * Coverage comes from the connector, because sources know it differently. A
     * crawl can only infer it — it stopped at a page cap, or it reached nothing at
     * all — and reports {@link Coverage#FULL_TRAVERSAL}, to which
     * {@link #learnedSomething} is added here. An upload source knows it outright:
     * it listed the store, and reports {@link Coverage#FULL_LISTING}. Applying the
     * crawl's inference to uploads would mean an operator who deletes the last file
     * of a source is told nothing was concluded, and its vectors would stay in the
     * knowledge base for good.
     *
     * @param coveredWholeSource
     *            whether absence from this run is evidence of deletion
     * @param incompleteReason
     *            the connector's explanation when coverage fell short, for the log
     */
    private record SourceRun(WebCrawler.StopReason stopReason, Coverage coverage, boolean coveredWholeSource,
            String incompleteReason, String summary, String scopeSignature) {
    }

    /**
     * Runs a connector's discovery over its source, processing every document as it
     * is found.
     *
     * <p>
     * Sequential, one document at a time, on the calling thread — exactly as the
     * crawl and the upload loop ran before connectors existed. A connector's run
     * level failure ends the run like any other exception.
     */
    private SourceRun discover(SourceConnector connector, SourceContext context, IngestionSource source, Mode mode,
                               Collector collector) {
        String sourceKey = context.sourceKey();
        Instant runStart = clock.get();
        Instant deadline = context.deadline();
        List<Partition> partitions;
        try {
            partitions = connector.listPartitions(context);
        } catch (SourceException e) {
            if (e.error() instanceof SourceError.BudgetSpent) {
                // The source's own budget refused a call before the listing could start —
                // verifying access, taking the change feed's start token: a budget stop,
                // never a failed run, or every scheduled fire would fail until the budget's
                // day is over.
                collector.onFailure(null, e.error());
                return new SourceRun(WebCrawler.StopReason.BUDGET_EXHAUSTED, Coverage.PARTIAL, false,
                        "the source's own budget stopped the run: " + e.error().reason(), null, null);
            }
            if (e.error() instanceof SourceError.Throttled throttled) {
                // As for a throttled partition below: a clean stop with the source's
                // resume time, nothing listed, so nothing concluded deleted and no drain.
                collector.listingThrottled(throttled);
                LOGGER.infof("Source '%s' was throttled while listing its partitions and stops here; the next run "
                        + "resumes (%s)", LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(throttled.reason()));
                return new SourceRun(WebCrawler.StopReason.THROTTLED, Coverage.PARTIAL, false,
                        "the source throttled its partition lookup", null, null);
            }
            // A connector's own words about its own failure.
            throw new OperatorFailureException(e.getMessage(), e);
        }
        if (partitions.isEmpty()) {
            // Nothing to list is not "everything is gone": an empty partition list is
            // far likelier a credential that lost its grants than a source emptied on
            // purpose, and believing it would tombstone the whole knowledge base.
            throw new IllegalStateException("Source type '" + connector.type() + "' lists no partitions");
        }

        Map<String, PartitionCursor> stored = storedCursors(source, sourceKey, partitions, mode, collector);

        DiscoveryResult first = null;
        SourceException firstFailure = null;
        int failedPartitions = 0;
        boolean covered = true;
        boolean incremental = false;
        boolean partial = false;
        StopReason stopReason = StopReason.COMPLETED;
        String incompleteReason = null;
        for (Partition partition : partitions) {
            if (partition != partitions.get(0) && collector.isCancelled()) {
                // The partitions not reached this run were not looked at, so nothing in
                // them may be concluded deleted.
                partial = true;
                covered = false;
                if (stopReason == StopReason.COMPLETED) {
                    stopReason = StopReason.CANCELLED;
                }
                break;
            }
            // Per partition: a partition behind a bot challenge learned nothing, whatever
            // an earlier partition of the same run ingested.
            int usableBefore = collector.usable();
            int definitiveBefore = collector.definitive;
            DiscoveryResult result;
            try {
                result = discoverPartition(connector, context, partition, stored.get(partition.id()), runStart,
                        deadline, mode, collector);
            } catch (SourceException e) {
                if (e.error() instanceof SourceError.BudgetSpent spent) {
                    // The source's own budget for its API is spent: a clean stop, never a
                    // failure, with nothing concluded deleted and no further partition asked.
                    collector.onFailure(null, spent);
                    partial = true;
                    covered = false;
                    stopReason = StopReason.BUDGET_EXHAUSTED;
                    first = first == null ? DiscoveryResult.of(StopReason.BUDGET_EXHAUSTED, Coverage.PARTIAL) : first;
                    break;
                }
                if (e.error() instanceof SourceError.Throttled throttled) {
                    // The provider asked us to come back later, past every retry. Not a
                    // failure: a clean stop like a budget, with the cursor at its last
                    // checkpoint, nothing concluded deleted, and no further partition
                    // asked of a provider that is already pushing back — not the drain either.
                    collector.listingThrottled(throttled);
                    LOGGER.infof("Source '%s' was throttled on partition '%s' and stops here; the next run resumes (%s)",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(partition.id()),
                            LogSanitizer.sanitize(throttled.reason()));
                    partial = true;
                    covered = false;
                    stopReason = StopReason.THROTTLED;
                    first = first == null ? DiscoveryResult.of(StopReason.THROTTLED, Coverage.PARTIAL) : first;
                    break;
                }
                if (partitions.size() == 1) {
                    // A connector's own words about its own failure.
                    throw new OperatorFailureException(e.getMessage(), e);
                }
                // One unreadable partition does not stop the others, and says nothing
                // about its documents: the run cannot reconcile deletions by absence.
                failedPartitions++;
                firstFailure = firstFailure == null ? e : firstFailure;
                collector.onFailure(null, e.error());
                LOGGER.warnf("Partition '%s' of source '%s' could not be read: %s",
                        LogSanitizer.sanitize(partition.id()), LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(e.getMessage()));
                partial = true;
                covered = false;
                continue;
            }
            first = first == null ? result : first;
            boolean partitionCovered = switch (result.coverage()) {
                case FULL_LISTING -> true;
                case FULL_TRAVERSAL -> learnedSomething(collector, usableBefore, definitiveBefore);
                case INCREMENTAL, PARTIAL -> false;
            };
            covered &= partitionCovered;
            incremental |= result.coverage() == Coverage.INCREMENTAL;
            partial |= result.coverage() == Coverage.PARTIAL;
            if (stopReason == StopReason.COMPLETED && result.stopReason() != StopReason.COMPLETED) {
                stopReason = result.stopReason();
            }
            if (incompleteReason == null) {
                incompleteReason = result.incompleteReason();
            }
        }
        // Over with the listing: the drain and the continuation see a stopped run.
        boolean listedPastBudget = collector.listingPastBudget;
        collector.listingPastBudget = false;
        if (collector.partitionDropped) {
            // A drive that a transient permission or paging glitch left out of the list
            // must not have all its documents counted as missed.
            partial = true;
            covered = false;
        }
        if (failedPartitions == partitions.size() && firstFailure != null) {
            // Every partition failed: the source as a whole could not be read, which
            // ends the run as it always has for a single-partition source.
            throw new OperatorFailureException(firstFailure.getMessage(), firstFailure);
        }
        String summary = first == null ? null : first.summary();
        // A scope is a single-partition source's (a Drive folder set); several
        // partitions record none, and a scope change then reconciles as any absence.
        String scopeSignature = first != null && partitions.size() == 1 ? first.scopeSignature() : null;
        if (collector.throttle != null) {
            // Not the connector's verdict: a throttle on the last document leaves a
            // connector reporting COMPLETED over a full listing, and one that does not
            // poll isCancelled never notices at all. The documents left for later were
            // not looked at, so nothing may be concluded deleted.
            return new SourceRun(WebCrawler.StopReason.THROTTLED, Coverage.PARTIAL, false,
                    "the embedding provider's rate limit stopped the run", summary, null);
        }
        if (collector.providerRefused != null || collector.interrupted) {
            // The same reasoning: the documents after the stop were not looked at.
            return new SourceRun(WebCrawler.StopReason.CANCELLED, Coverage.PARTIAL, false,
                    collector.interrupted
                            ? "the run was interrupted while waiting on the embedding provider"
                            : "the embedding provider refused the account",
                    summary, null);
        }

        Coverage coverage;
        if (first == null || partial) {
            coverage = Coverage.PARTIAL;
        } else if (incremental) {
            // Some partitions listed in full and others applied a change feed: absence
            // in a fed partition means nothing, and document rows do not record which
            // partition they belong to, so no absence is trusted anywhere this run.
            coverage = Coverage.INCREMENTAL;
        } else {
            coverage = first.coverage();
        }
        if (collector.costCeiling != null) {
            // The connector saw only "stop" and reports CANCELLED — or, when the last
            // document was the one deferred, nothing at all. The run history says which
            // it was, so an operator looks at the budget, not at the source; and a
            // budget stop that cut the listing concludes nothing about deletions,
            // whatever the connector reported. A crawl goes on past a dollar ceiling,
            // and what it reports then stands.
            stopReason = StopReason.BUDGET_EXHAUSTED;
            if (!listedPastBudget) {
                coverage = Coverage.PARTIAL;
                covered = false;
            }
        }
        return new SourceRun(WebCrawler.StopReason.valueOf(stopReason.name()), coverage, covered, incompleteReason,
                summary, scopeSignature);
    }

    /**
     * The cursors this run resumes from, by partition — empty for a partition that
     * lists in full this run.
     *
     * <p>
     * Three reasons to ignore what is stored:
     * <ul>
     * <li>the store this run writes to is not the one the source's state describes
     * ({@link Collector#reembedAll}), so every document has to be read again — on a
     * real run {@link IIngestionStateStore#invalidateContent} has already cleared
     * the cursors, and a preview must not resume either;</li>
     * <li>a full resync is due: the oldest listing a cursor continues began more
     * than {@code fullResyncEveryDays} ago. Every partition lists in full together,
     * because absence is only trusted when every partition was listed in full in
     * the same run;</li>
     * <li>a partition the source no longer lists. Its cursor is dropped, or adding
     * the partition back would resume a change feed whose earlier documents were
     * tombstoned meanwhile, and they would never be ingested again.</li>
     * </ul>
     */
    private Map<String, PartitionCursor> storedCursors(IngestionSource source, String sourceKey,
                                                       List<Partition> partitions, Mode mode, Collector collector) {
        if (KnowledgeBaseAudience.readsPersonalAccount(source)) {
            startOverForAnotherAccount(source, sourceKey, partitions, mode, collector);
        }
        // A raised dollar ceiling makes documents that never fitted eligible again:
        // their
        // version tokens are forgotten, and the source is listed in full, since a
        // change
        // feed never names an unchanged document.
        boolean repriced = mode == Mode.INGEST && stateStore.forgetPricedOut(sourceKey, collector.runId,
                wholeBudgetMicros(source)) > 0;
        // What a daily budget stop held until midnight is due again: the ceiling may
        // have been raised or removed since. Still spent, the drain holds it again.
        if (mode == Mode.INGEST) {
            Instant now = clock.get();
            stateStore.resumeDeferredWork(sourceKey, collector.runId, IngestionBudgets.dayEnd(now), now);
        }
        if (collector.reembedAll) {
            return Map.of();
        }
        Set<String> listed = new HashSet<>();
        partitions.forEach(partition -> listed.add(partition.id()));
        Map<String, PartitionCursor> stored = new HashMap<>();
        for (PartitionCursor cursor : stateStore.cursors(sourceKey)) {
            if (listed.contains(cursor.partitionId())) {
                stored.put(cursor.partitionId(), cursor);
                continue;
            }
            collector.partitionDropped = true;
            if (mode == Mode.INGEST
                    && stateStore.clearCursorOwnedBy(sourceKey, cursor.partitionId(), collector.runId)) {
                collector.cursorReset(CURSOR_RESET_PARTITION_REMOVED);
            }
        }
        if (stored.isEmpty()) {
            return stored;
        }
        Instant resyncBefore = Instant.now().minus(Duration.ofDays(source.settings().fullResyncEveryDaysOrDefault()));
        boolean resyncDue = stored.values().stream()
                .anyMatch(cursor -> cursor.listingStartedAt() == null || cursor.listingStartedAt().isBefore(resyncBefore));
        if (!resyncDue && !repriced) {
            return stored;
        }
        LOGGER.infof("Source '%s' lists in full this run: %s", LogSanitizer.sanitize(source.getName()),
                resyncDue
                        ? "its change cursors continue a listing older than " + source.settings().fullResyncEveryDaysOrDefault()
                                + " days (fullResyncEveryDays)"
                        : "a raised cost ceiling covers documents it priced out");
        if (mode == Mode.INGEST) {
            // Cleared, not merely ignored. A partition that cannot be read this run
            // would otherwise keep its old cursor, keep the resync due, and send every
            // healthy partition back to the start of a full listing on every run. Without
            // a cursor, a partition lists in full anyway, and a new listing starts the
            // clock again from its first checkpoint.
            for (String partitionId : stored.keySet()) {
                stateStore.clearCursorOwnedBy(sourceKey, partitionId, collector.runId);
            }
            collector.cursorReset(CURSOR_RESET_RESYNC);
        }
        return Map.of();
    }

    /**
     * The account check of a run that lists nothing.
     *
     * @return null to go on, or how the run ends when the account could not be
     *         asked for now: it then drains nothing. Any other failure fails the
     *         run, which drains nothing either.
     */
    private SourceRun checkLinkedAccount(SourceConnector connector, SourceContext context, IngestionSource source, Mode mode,
                                         Collector collector) {
        List<Partition> partitions;
        try {
            partitions = connector.listPartitions(context);
        } catch (SourceException e) {
            if (e.error() instanceof SourceError.BudgetSpent) {
                collector.onFailure(null, e.error());
                return new SourceRun(WebCrawler.StopReason.BUDGET_EXHAUSTED, Coverage.PARTIAL, false,
                        "the source's own budget stopped the run: " + e.error().reason(), null, null);
            }
            if (e.error() instanceof SourceError.Throttled throttled) {
                collector.listingThrottled(throttled);
                return new SourceRun(WebCrawler.StopReason.THROTTLED, Coverage.PARTIAL, false,
                        "the source throttled its partition lookup", null, null);
            }
            throw new OperatorFailureException(e.getMessage(), e);
        }
        if (partitions.isEmpty()) {
            throw new IllegalStateException("Source type '" + connector.type() + "' lists no partitions");
        }
        startOverForAnotherAccount(source, context.sourceKey(), partitions, mode, collector);
        return null;
    }

    /**
     * A source that reads its owner's own drive names one drive, so another drive
     * than the recorded one means the owner has linked a different account. What
     * the first account held is removed before the new one is read. Waiting for a
     * later listing to miss it, as for a drive that dropped out of a list, would
     * keep answering from an account the owner has replaced.
     *
     * <p>
     * The new drive is recorded last: until the removal succeeds, every run finds
     * the old one, tries again and reads nothing. Recorded on its own, because a
     * source with a folder scope keeps no cursor.
     *
     * <p>
     * A run that was taken over deletes nothing: it asks again directly before the
     * delete, which can follow a wait for the store. Nothing fences the delete
     * itself, so a takeover between that question and the store call can still
     * remove what the successor wrote; every document's content is then forgotten,
     * and a later run embeds it again. A document the successor records after that
     * forgetting, from before the delete, stays missing until it changes.
     */
    private void startOverForAnotherAccount(IngestionSource source, String sourceKey, List<Partition> partitions, Mode mode,
                                            Collector collector) {
        if (mode != Mode.INGEST) {
            return;
        }
        String linked = partitions.getFirst().id();
        String recorded = stateStore.storeFingerprint(accountKey(sourceKey)).orElse(null);
        if (linked.equals(recorded)) {
            return;
        }
        if (recorded == null) {
            stateStore.recordStoreFingerprint(accountKey(sourceKey), linked);
            return;
        }
        if (!collector.stillOwnsRun(true)) {
            throw new IllegalStateException("Another run took over this source");
        }
        LOGGER.infof("Source '%s' now reads another account; everything it stored from the previous one is removed",
                LogSanitizer.sanitize(source.getName()));
        try {
            EmbeddingStore<TextSegment> store = collector.store();
            // What the previous account queued is not to be read with the new one.
            stateStore.cancelUnlistedWork(sourceKey, collector.runId);
            // Directly before the delete, which nothing fences.
            if (!collector.stillOwnsRun(true)) {
                throw new IllegalStateException("Another run took over this source");
            }
            store.removeAll(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey));
        } catch (UnsupportedFeatureException e) {
            throw new OperatorFailureException("Another account was linked, and this vector store cannot delete what the previous one "
                    + "left. Remove this source and add it to a new knowledge base", e);
        }
        // Whoever holds the source now, those chunks are gone: a row that still calls
        // its document unchanged would keep it out of the store for good.
        stateStore.invalidateContent(sourceKey);
        if (!collector.stillOwnsRun(true)) {
            throw new IllegalStateException("Another run took over this source");
        }
        stateStore.cursors(sourceKey).forEach(cursor -> stateStore.clearCursorOwnedBy(sourceKey, cursor.partitionId(), collector.runId));
        collector.cursorReset(CURSOR_RESET_PARTITION_REMOVED);
        stateStore.recordStoreFingerprint(accountKey(sourceKey), linked);
    }

    /** Where the drive a personal source last read is recorded. */
    static String accountKey(String sourceKey) {
        return "account:" + sourceKey;
    }

    /**
     * The most one document may cost: the lower of the run's and the day's ceiling.
     */
    private static long wholeBudgetMicros(IngestionSource source) {
        Double perRun = source.settings().getMaxCostPerRunUsd();
        Double perDay = source.settings().getMaxCostPerDayUsd();
        long micros = Long.MAX_VALUE;
        if (perRun != null) {
            micros = IngestionBudgets.limitMicros(perRun);
        }
        return perDay == null ? micros : Math.min(micros, IngestionBudgets.limitMicros(perDay));
    }

    /**
     * Discovers one partition from its stored cursor, storing where it got to.
     *
     * <p>
     * A cursor the provider no longer accepts is expected, not an error — change
     * tokens expire. The partition's cursor is cleared and discovery starts again
     * from nothing in the same run, once; a connector that rejects its own fresh
     * start fails the partition.
     */
    private DiscoveryResult discoverPartition(SourceConnector connector, SourceContext context, Partition partition,
                                              PartitionCursor stored, Instant runStart, Instant deadline, Mode mode,
                                              Collector collector)
            throws SourceException {
        connector.verifyAccess(context, partition);
        String sourceKey = context.sourceKey();
        Discovery discovery = new Discovery(connector, context, partition, deadline, collector,
                stored == null ? null : stored.cursor(),
                stored == null ? runStart : stored.listingStartedAt(), mode, queueWork);
        DiscoveryResult result;
        try {
            result = connector.discover(discovery);
        } catch (SourceException e) {
            if (!(e.error() instanceof SourceError.CursorInvalid) || stored == null) {
                throw e;
            }
            LOGGER.infof("The cursor of partition '%s' of source '%s' is no longer valid (%s); listing it in full",
                    LogSanitizer.sanitize(partition.id()), LogSanitizer.sanitize(context.source().getName()),
                    LogSanitizer.sanitize(e.error().reason()));
            if (mode == Mode.INGEST) {
                stateStore.clearCursorOwnedBy(sourceKey, partition.id(), context.runId());
                collector.cursorReset(CURSOR_RESET_INVALID);
            }
            discovery = new Discovery(connector, context, partition, deadline, collector, null, runStart, mode, queueWork);
            result = connector.discover(discovery);
        }
        if (collector.throttledFetch != null) {
            // The connector saw only "stop" and says CANCELLED, or nothing if the
            // throttled document was its last. The run stops as for a throttled listing:
            // the cursor at its last checkpoint, nothing concluded deleted.
            throw new SourceException(collector.throttledFetch);
        }
        if (result.nextCursor() != null) {
            // A change-feed connector that could not list everything returns a cursor that
            // owes a
            // full listing: stored even when a document of this run was not recorded, which
            // is
            // what the owed listing is for.
            boolean owed = discovery.storeFinal(result.nextCursor(), result.changeFeed() != null);
            String settled = result.settledCursor();
            if (owed && settled != null) {
                Discovery owing = discovery;
                collector.settleCursor = () -> owing.storeFinal(settled, true);
            }
        }
        collector.changeFeed = result.changeFeed();
        // Only a cursor the connector actually read counts as resumed from: one it
        // never asked for (a
        // change feed switched off over a stored cursor) leaves a full listing a full
        // listing.
        if (discovery.cursorServed && result.changeFeed() == null
                && (result.coverage() == Coverage.FULL_LISTING || result.coverage() == Coverage.FULL_TRAVERSAL)) {
            // A discovery that resumed from a cursor saw only what came after it, however
            // the connector labels it. Counting it as a full listing would count every
            // document of the earlier runs as missed, and tombstone them.
            LOGGER.debugf("Source type '%s' reported %s for partition '%s' resumed from a cursor; treated as "
                    + "INCREMENTAL", connector.type(), result.coverage(), LogSanitizer.sanitize(partition.id()));
            result = new DiscoveryResult(result.stopReason(), Coverage.INCREMENTAL, result.incompleteReason(),
                    result.nextCursor(), result.summary(), result.scopeSignature());
        }
        return result;
    }

    /**
     * Processes the source's queued documents until none is due, the run's deadline
     * passes or the run has to stop.
     *
     * <p>
     * Claimed in small batches under a lease that outlasts the run's own stale
     * deadline, so a claim never lapses while its run is alive; a run that dies
     * leaves its claims to the reaper, which returns them to pending. Each claim is
     * settled by what processing it concluded ({@link WorkOutcome}): done, deferred
     * to a time (a throttle — never a failure), failed with a backoff, or released
     * unchanged. A document is processed at most once per run: one that comes back
     * due in the same run is left for the next.
     */
    private void drain(SourceConnector connector, SourceContext context, String ragConfigId, IngestionSource source,
                       String sourceKey, String runId, Collector collector) {
        Instant claimUntil = clock.get().plus(staleRunThreshold(source));
        Set<String> processed = new HashSet<>();
        boolean armed = false;
        collector.draining = true;
        try {
            if (collector.hasSpendBudget() && stateStore.workCounts(sourceKey, clock.get()).outstanding() > 0) {
                // Work is queued — due or waiting for a budget window. When the budget it
                // waits for is still spent, the run says so rather than "completed", and
                // claims nothing to embed: the loop below is skipped. The queued deletions
                // cost nothing and are applied all the same.
                collector.budgetSpent();
            }
            while (!collector.isCancelled() && clock.get().isBefore(collector.deadline)) {
                List<WorkClaim> batch = stateStore.claimWork(sourceKey, runId, Math.max(1, claimBatch), clock.get(),
                        claimUntil);
                if (batch.isEmpty()) {
                    break;
                }
                if (collector.coolingDown()) {
                    // The provider's shared cooldown is still running: the batch goes back
                    // unchanged (below), and no document is downloaded only to be deferred.
                    // Asked only once there is work, so a run with nothing queued is not
                    // reported throttled for another source's quota. A queued deletion
                    // needs no provider: it is applied below.
                    break;
                }
                if (collector.budgetSpent()) {
                    // The budget is spent before anything is claimed for it — on this run, or
                    // by another node's run today. The batch goes back unchanged, as for a
                    // cooldown; the queued deletions cost nothing and are applied below.
                    break;
                }
                if (!armed && continuations != null && collector.mayContinue()) {
                    // Before the first claim is worked on: should this node die now, the
                    // reaper returns the claims and this wakes the drain again, even for a
                    // source with no cron.
                    continuations.arm(ragConfigId, source.effectiveId(), claimUntil.plus(CONTINUATION_DELAY));
                    armed = true;
                }
                for (WorkClaim claim : batch) {
                    if (collector.isCancelled() || !clock.get().isBefore(collector.deadline)) {
                        break;
                    }
                    if (collector.notWithdrawn.contains(claim.documentId()) || !processed.add(claim.documentId())) {
                        // Deleted by the listing, but its queued work could not be withdrawn:
                        // indexing it now would publish it again. Or back within the same run
                        // (its backoff was short): the next run tries it, so no document is
                        // attempted twice in one.
                        stateStore.deferWork(sourceKey, claim.documentId(), runId, claim.workVersion(),
                                collector.deadline);
                        continue;
                    }
                    processClaim(claim, connector, context, collector);
                }
            }
            if (collector.isCancelled()) {
                drainDeletions(connector, context, ragConfigId, source, sourceKey, runId, collector, claimUntil,
                        processed);
            }
        } finally {
            collector.draining = false;
            try {
                stateStore.releaseClaims(sourceKey, runId);
            } catch (RuntimeException e) {
                collector.claimsKept = true;
                LOGGER.warnf(e, "Could not release the queued documents run %s still held; they wait for the "
                        + "reaper", LogSanitizer.sanitize(runId));
            }
        }
        // Only work that was due: a document waiting out a backoff was not cut off by
        // the deadline.
        try {
            collector.drainTimedOut = !clock.get().isBefore(collector.deadline)
                    && stateStore.workCounts(sourceKey, clock.get()).queued() > 0;
        } catch (RuntimeException e) {
            // Only the run's stop reason depends on it.
            LOGGER.warnf(e, "Could not count what run %s left queued", LogSanitizer.sanitize(runId));
        }
    }

    /**
     * The queued deletions of a run that may embed nothing more — a cost ceiling,
     * the segment budget, a throttle. Removing chunks needs neither budget nor
     * provider, and a deleted document stays retrievable while its deletion waits.
     * The claim order puts deletions first, so the first other claim ends it.
     */
    private void drainDeletions(SourceConnector connector, SourceContext context, String ragConfigId,
                                IngestionSource source, String sourceKey, String runId, Collector collector, Instant claimUntil,
                                Set<String> processed) {
        if (!collector.mayDelete()) {
            return;
        }
        if (!clock.get().isBefore(collector.deadline)) {
            // Whether a deletion is among what is queued is not looked at.
            collector.deletionsLeft = true;
            return;
        }
        // What the stopped run still holds goes back first, so that the deletions
        // among it are claimed again.
        try {
            stateStore.releaseClaims(sourceKey, runId);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not release the queued documents run %s held; its queued deletions wait for the "
                    + "next run", LogSanitizer.sanitize(runId));
            return;
        }
        boolean armed = false;
        while (true) {
            List<WorkClaim> batch = stateStore.claimWork(sourceKey, runId, Math.max(1, claimBatch), clock.get(),
                    claimUntil);
            if (batch.isEmpty()) {
                return;
            }
            for (WorkClaim claim : batch) {
                if (!IngestionWorkQueue.DELETE_TOKEN.equals(claim.versionToken()) || !collector.mayDelete()) {
                    return;
                }
                if (!clock.get().isBefore(collector.deadline)) {
                    collector.deletionsLeft = true;
                    return;
                }
                if (!armed && continuations != null && collector.mayContinue()) {
                    continuations.arm(ragConfigId, source.effectiveId(),
                            claimUntil.plus(CONTINUATION_DELAY));
                    armed = true;
                }
                if (!processed.add(claim.documentId())) {
                    stateStore.deferWork(sourceKey, claim.documentId(), runId, claim.workVersion(),
                            collector.deadline);
                    continue;
                }
                processClaim(claim, connector, context, collector);
            }
        }
    }

    /** One claimed document: processed, then settled by its outcome. */
    private void processClaim(WorkClaim claim, SourceConnector connector, SourceContext context,
                              Collector collector) {
        String sourceKey = collector.sourceKey;
        String runId = collector.runId;
        WorkItem item = WorkPayloads.decode(claim);
        if (item == null) {
            // Not something this build can act on, now or later.
            stateStore.failWork(sourceKey, claim.documentId(), runId, claim.workVersion(),
                    "The queued work could not be read", clock.get(), 1);
            collector.poisoned++;
            return;
        }
        if (!IngestionWorkQueue.DELETE_TOKEN.equals(claim.versionToken())) {
            int attempts = Math.max(1, maxWorkAttempts);
            if (claim.interrupted()) {
                // Named here because nothing could be logged when it happened: a process that
                // runs out of memory says nothing about what it was doing.
                LOGGER.warnf("An earlier run of source '%s' was lost while it processed document '%s' (attempt %d of %d); this file may be "
                        + "what ended it", LogSanitizer.sanitize(collector.source.getName()), LogSanitizer.sanitize(claim.documentId()),
                        claim.attempts(), attempts);
            }
            if (claim.attempts() >= attempts) {
                // By the count alone: a run that claimed the document and stopped before it
                // got there has taken the mark away, not the attempts.
                stateStore.failWork(sourceKey, claim.documentId(), runId, claim.workVersion(),
                        "Not tried again: it failed, or the run processing it was lost, " + claim.attempts()
                                + " times. If the server went down each time, this file may be what ends it.",
                        clock.get(), 1);
                collector.failed++;
                collector.poisoned++;
                return;
            }
        }
        if (!stateStore.startWork(sourceKey, claim.documentId(), runId, claim.workVersion())) {
            // Another run holds the document by now, or this one was closed: what it
            // wrote would be refused, so nothing is fetched.
            return;
        }
        collector.workOutcome = WorkOutcome.RELEASE;
        collector.relistIfRemovalFails = false;
        collector.queuedForMedia = WorkPayloads.hasComparedKey(claim.versionToken());
        collector.mediaSettingsChanged = collector.queuedForMedia
                && !claim.versionToken().equals(collector.queueToken(item));
        try {
            collector.process(item, connector, context);
        } catch (IngestionStateStoreException e) {
            // The state store is unwell, not the document: the run fails as it always
            // has, and the claim is released by the drain without counting an attempt.
            throw e;
        } catch (RuntimeException e) {
            // A failure of this document's processing, not of the run: counted against
            // the document, which is poisoned if it keeps doing this.
            LOGGER.warnf(e, "Processing queued document '%s' of source '%s' failed",
                    LogSanitizer.sanitize(claim.documentId()), LogSanitizer.sanitize(collector.source.getName()));
            collector.failed++;
            collector.inconclusive++;
            collector.workOutcome = WorkOutcome.retry(describe(e));
        }
        settle(claim, collector);
    }

    private void settle(WorkClaim claim, Collector collector) {
        String sourceKey = collector.sourceKey;
        String runId = collector.runId;
        WorkOutcome outcome = collector.workOutcome;
        Instant now = clock.get();
        switch (outcome.kind()) {
            case DONE -> stateStore.completeWork(sourceKey, claim.documentId(), runId, claim.workVersion());
            case PRICED_OUT -> stateStore.completeWorkPricedOut(sourceKey, claim.documentId(), runId, claim.workVersion(),
                    Long.parseLong(outcome.error()));
            case DEFER -> stateStore.deferWork(sourceKey, claim.documentId(), runId, claim.workVersion(),
                    outcome.notBefore() != null ? outcome.notBefore() : now);
            case RELEASE -> stateStore.deferWork(sourceKey, claim.documentId(), runId, claim.workVersion(), now);
            case FORGET -> {
                // Released first: only work this run does not hold can be withdrawn. Should
                // the withdrawal fail, the document stays queued and is looked at again.
                stateStore.deferWork(sourceKey, claim.documentId(), runId, claim.workVersion(), now);
                stateStore.cancelWork(sourceKey, claim.documentId(), runId);
            }
            case RETRY -> {
                int attempts = Math.max(1, maxWorkAttempts);
                // A deletion is never given up: its document stays retrievable until the store
                // takes it. Past the attempts other work gets, it is tried once a day.
                boolean deletion = IngestionWorkQueue.DELETE_TOKEN.equals(claim.versionToken());
                Duration backoff = deletion && claim.attempts() + 1 >= attempts
                        ? DELETION_RETRY_INTERVAL
                        : retryBackoff(claim.attempts());
                var failure = stateStore.failWork(sourceKey, claim.documentId(), runId, claim.workVersion(),
                        outcome.error(), now.plus(backoff), deletion ? Integer.MAX_VALUE : attempts);
                if (failure == FailOutcome.POISONED) {
                    collector.poisoned++;
                    LOGGER.warnf("Document '%s' of source '%s' failed %d times and is no longer retried until it "
                            + "changes or its failures are retried: %s", LogSanitizer.sanitize(claim.documentId()),
                            LogSanitizer.sanitize(collector.source.getName()), Math.max(1, maxWorkAttempts),
                            LogSanitizer.sanitize(outcome.error()));
                }
            }
        }
    }

    /** One minute after the first failure, doubling, at most an hour. */
    static Duration retryBackoff(int attemptsBefore) {
        Duration backoff = WORK_RETRY_BACKOFF.multipliedBy(1L << Math.min(Math.max(0, attemptsBefore), 20));
        return backoff.compareTo(MAX_WORK_RETRY_BACKOFF) > 0 ? MAX_WORK_RETRY_BACKOFF : backoff;
    }

    /**
     * The run's stop reason once the drain is over: a throttle or a stop the drain
     * met is the run's, even after a complete listing.
     */
    private static SourceRun afterDrain(SourceRun listing, Collector collector) {
        if (collector.costCeiling != null) {
            // The drain embeds and charges the queued documents, so it is where a cost
            // ceiling is usually met. Coverage stays the listing's: the reconciliation
            // already judged it, and a budget stop says nothing about what exists.
            return new SourceRun(WebCrawler.StopReason.BUDGET_EXHAUSTED, listing.coverage(),
                    listing.coveredWholeSource(), listing.incompleteReason(), listing.summary(),
                    listing.scopeSignature());
        }
        if (collector.throttle != null || collector.sourceThrottledUntil != null) {
            return new SourceRun(WebCrawler.StopReason.THROTTLED, listing.coverage(), listing.coveredWholeSource(),
                    listing.incompleteReason(), listing.summary(), listing.scopeSignature());
        }
        if (collector.providerRefused != null || collector.interrupted) {
            return new SourceRun(WebCrawler.StopReason.CANCELLED, listing.coverage(), listing.coveredWholeSource(),
                    listing.incompleteReason(), listing.summary(), listing.scopeSignature());
        }
        if (collector.drainTimedOut && listing.stopReason() == WebCrawler.StopReason.COMPLETED) {
            // Everything was listed, but queued documents are left for a continuation.
            return new SourceRun(WebCrawler.StopReason.TIME_LIMIT, listing.coverage(), listing.coveredWholeSource(),
                    listing.incompleteReason(), listing.summary(), listing.scopeSignature());
        }
        return listing;
    }

    /**
     * After a daily budget stop, every document still due waits until the budget's
     * window is over: its {@code notBefore} becomes the window's end. The work
     * table then says what the run's history says — paused until then — and nothing
     * claims a document only to find the budget spent. Deferring is not failing:
     * attempts are untouched. Best effort; the continuation and the pre-claim check
     * hold the source back either way.
     */
    private void deferForBudget(String sourceKey, Collector collector) {
        if (collector.costCeiling == null || collector.budgetResumeAfter == null || collector.superseded) {
            return;
        }
        try {
            stateStore.deferDueWork(sourceKey, collector.runId, collector.budgetResumeAfter);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not defer the queued documents of source '%s' to the end of its budget window",
                    LogSanitizer.sanitize(collector.source.getName()));
        }
    }

    /**
     * Arms the source's continuation for whatever the run left queued, or withdraws
     * it when nothing is left. After a monthly cost-ceiling stop (the source's or
     * the tenant's), armed for the start of the next UTC month, when those ceilings
     * admit work again. A daily budget wakes it when its window is over. Not after
     * a stop at the segment budget or the run's dollar ceiling: that is the
     * source's limit per run, and the next scheduled or manual run takes the rest —
     * except that a run-ceiling stop keeps a wake-up for a row waiting for a retry,
     * so that a deletion in its backoff is applied, and for a removal still owed.
     * Nor while a deleted document's queued work could neither be withdrawn nor
     * recorded as owed. Best effort — the work stays queued either way.
     */
    private void armContinuation(String ragConfigId, IngestionSource source, String sourceKey,
                                 Collector collector) {
        if (continuations == null) {
            return;
        }
        // Read again: continuations are named by knowledge base and source, so a run
        // reaped since its last check would replace or cancel its successor's.
        collector.stillOwnsRun(true);
        if (collector.superseded) {
            return;
        }
        try {
            if (!collector.mayContinue()) {
                // A continuation lists nothing, so it would index the deleted documents
                // still queued. The next listing replays their deletions first.
                continuations.disarm(ragConfigId, source.effectiveId());
                return;
            }
            Instant now = clock.get();
            WorkCounts counts = stateStore.workCounts(sourceKey, now);
            if (counts.outstanding() == 0 && !stateStore.owedRemovals(sourceKey).isEmpty()) {
                // Nothing is queued, but the chunks of an earlier run are still to go.
                continuations.arm(ragConfigId, source.effectiveId(), now.plus(MAX_WORK_RETRY_BACKOFF));
                return;
            }
            if (counts.outstanding() > 0 && collector.stoppedByMonthlyCeiling() && collector.storeRefused == null
                    && collector.providerRefused == null) {
                // A monthly cost ceiling (the source's or the tenant's, both on UTC
                // calendar months) admits nothing more this month; without a wake-up
                // a source with no cron would leave the queued work waiting for a
                // manual run. Raised before then, a manual run takes it at once.
                // From the month the ceiling stopped the run in, not the month the clock shows
                // when the closing work ends: a stop on the last day of a month that crosses
                // midnight must still wake at the start of the month after the stop month.
                YearMonth stoppedIn = collector.costCeilingMonth != null ? collector.costCeilingMonth : YearMonth.from(now.atZone(ZoneOffset.UTC));
                Instant resets = stoppedIn.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().plus(CONTINUATION_DELAY);
                Instant wake = resets.isAfter(now) ? resets : now.plus(CONTINUATION_DELAY);
                // A removal still owed costs nothing, and must not wait for the month.
                Instant removals = now.plus(MAX_WORK_RETRY_BACKOFF);
                if (removals.isBefore(wake) && !stateStore.owedRemovals(sourceKey).isEmpty()) {
                    wake = removals;
                }
                continuations.arm(ragConfigId, source.effectiveId(), wake);
                return;
            }
            boolean runBudgetStop = collector.budgetExhausted && collector.budgetResumeAfter == null;
            // Only the dollar ceiling: it is the chain's, while a continuation would get a
            // segment budget of its own.
            // A run refused for its size is one too: every continuation of it is refused
            // the same way, so it can only delete.
            if ((BUDGET_RUN.equals(collector.costCeiling) || REFUSED_SIZE.equals(collector.costCeiling))
                    && counts.nextAttemptAt() != null && collector.storeRefused == null
                    && collector.providerRefused == null) {
                // A budget must not hold back a deletion, and one in its retry backoff has
                // no other wake-up. The continuation is of the same run chain, so it
                // embeds nothing the chain's ceiling does not still cover.
                Instant retry = counts.nextAttemptAt();
                Instant soonest = now.plus(CONTINUATION_DELAY);
                continuations.arm(ragConfigId, source.effectiveId(), retry.isAfter(soonest) ? retry : soonest);
                return;
            }
            // Nor a removal still owed, which has no work row to wait in. The
            // continuation is of the same run chain, as above.
            if (BUDGET_RUN.equals(collector.costCeiling) && collector.storeRefused == null
                    && collector.providerRefused == null && !stateStore.owedRemovals(sourceKey).isEmpty()) {
                continuations.arm(ragConfigId, source.effectiveId(), now.plus(MAX_WORK_RETRY_BACKOFF));
                return;
            }
            // Also what a size-refused run had no time for, or still owes: no chain of
            // its own ceiling will come back for it, and documents it may not embed can
            // stay queued, so "nothing outstanding" never says it.
            if (REFUSED_SIZE.equals(collector.costCeiling) && counts.outstanding() > 0 && collector.storeRefused == null
                    && collector.providerRefused == null) {
                if (collector.deletionsLeft) {
                    continuations.arm(ragConfigId, source.effectiveId(), now.plus(CONTINUATION_DELAY));
                    return;
                }
                if (!stateStore.owedRemovals(sourceKey).isEmpty()) {
                    continuations.arm(ragConfigId, source.effectiveId(), now.plus(MAX_WORK_RETRY_BACKOFF));
                    return;
                }
            }
            if (counts.outstanding() == 0 || runBudgetStop || collector.storeRefused != null
                    || collector.providerRefused != null) {
                continuations.disarm(ragConfigId, source.effectiveId());
                return;
            }
            if (collector.costCeiling != null && collector.budgetResumeAfter != null && counts.queued() == 0) {
                // Nothing fits before the window is over: waking earlier only meets the
                // same spent budget. Work still due is a deletion the run did not get to
                // (every other row was just deferred), and that costs nothing: it falls
                // through to an early wake-up.
                continuations.arm(ragConfigId, source.effectiveId(), collector.budgetResumeAfter);
                return;
            }
            Instant at = counts.queued() + counts.inFlight() > 0 || counts.nextAttemptAt() == null
                    ? now.plus(CONTINUATION_DELAY)
                    : counts.nextAttemptAt();
            if (collector.throttle != null || collector.sourceThrottledUntil != null) {
                // Rows the drain never reached are still due: waking before the provider
                // takes calls again would only be refused again.
                Instant resume = collector.resumeAfter != null
                        ? collector.resumeAfter
                        : now.plus(throttleCooldown);
                if (resume.isAfter(at)) {
                    at = resume;
                }
            }
            if (at.isBefore(now.plus(CONTINUATION_DELAY))) {
                at = now.plus(CONTINUATION_DELAY);
            }
            continuations.arm(ragConfigId, source.effectiveId(), at);
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not check what source '%s' still has queued; it waits for its next run",
                    LogSanitizer.sanitize(source.getName()));
        }
    }

    /**
     * The budget ledger failed before a document was embedded: the run's failure,
     * not the document's.
     */
    private static final class LedgerUnavailableException extends IngestionStateStoreException {
        private static final long serialVersionUID = 1L;

        LedgerUnavailableException(Throwable cause) {
            super("Failed to reserve the ingestion budget", cause);
        }
    }

    /** What processing one queued document concluded about its row. */
    record WorkOutcome(Kind kind, Instant notBefore, String error) {

        enum Kind {
            /** Settled: ingested, unchanged, gone, unreadable, skipped. */
            DONE,
            /** Costs more than a whole ceiling: done until a ceiling covers it. */
            PRICED_OUT,
            /** Not attempted for a reason outside the document: due again at a time. */
            DEFER,
            /** A real failure: one attempt, then a backoff. */
            RETRY,
            /** Nothing learned: due again now, attempts unchanged. */
            RELEASE,
            /**
             * Queued under settings that no longer hold: the work goes, with the version it
             * was queued under, so a listing under those settings queues it again.
             */
            FORGET
        }

        static final WorkOutcome DONE_OUTCOME = new WorkOutcome(Kind.DONE, null, null);
        static final WorkOutcome RELEASE = new WorkOutcome(Kind.RELEASE, null, null);
        static final WorkOutcome FORGET = new WorkOutcome(Kind.FORGET, null, null);

        static WorkOutcome pricedOut(long costMicros) {
            return new WorkOutcome(Kind.PRICED_OUT, null, Long.toString(costMicros));
        }

        static WorkOutcome deferUntil(Instant notBefore) {
            return new WorkOutcome(Kind.DEFER, notBefore, null);
        }

        static WorkOutcome retry(String error) {
            return new WorkOutcome(Kind.RETRY, null, error);
        }
    }

    /**
     * Whether a crawl that reported coverage actually learned anything.
     *
     * <p>
     * The crawler counts a page it handed over as fetched even when the sink
     * discarded it as blank, so a site behind a JavaScript challenge or a
     * maintenance page answers 200 for everything, "covers the source", and yields
     * nothing. Two such runs would delete the whole corpus.
     *
     * <p>
     * Not simply "no usable document": a site whose pages have genuinely been
     * deleted also yields none, and that is exactly when reconciliation should run.
     * The distinction is whether anything definitive was learned about a document —
     * a 404 or a 410, a file with no text — rather than only failures that hide the
     * content. That is counted where it is learned, in
     * {@link Collector#definitive}, not inferred from the failure totals: a failure
     * of the source as a whole concerns no document, and a run made only of those,
     * or of a page that would not embed, must not pass for one that saw the corpus
     * gone.
     *
     * <p>
     * This is a statement about traversal, which is why it applies to
     * {@link Coverage#FULL_TRAVERSAL} only. An upload source that lists an empty
     * store has learned something definitive: the operator deleted the files.
     * Applying a crawler's caution to it would leave a deleted document answering
     * questions for ever, because an upload source has no next crawl to correct it.
     */
    private static boolean learnedSomething(Collector collector, int usableBefore, int definitiveBefore) {
        boolean nothingUsable = collector.usable() == usableBefore;
        return !(nothingUsable && collector.definitive == definitiveBefore);
    }

    /**
     * When a run's discovery has to stop, handed to every connector as
     * {@link DiscoveryContext#deadline()}. The crawler enforces its own budget from
     * the same setting; the upload connector uses this one.
     *
     * <p>
     * The same budget a crawl gets. Without it a run over a large upload source can
     * outlive the point at which it is treated as abandoned, and the next fire
     * starts a second worker embedding into the same store — each one deleting the
     * other's fresh chunks, because replacement filters on the run id.
     *
     * <p>
     * Its own method so a test can shorten it. The alternative is a test that
     * blocks for the shortest budget the configuration allows, which is a minute,
     * and a minute of wall clock in a unit suite is a minute nobody spends twice.
     */
    Instant uploadDeadline(Instant start, IngestionSource source) {
        return start.plus(Duration.ofMinutes(source.settings().timeBudgetMinutesOrDefault()));
    }

    /**
     * The framework's side of a discovery: what the connector asks, answered from
     * the run's state, and what it finds, handed to the run's collector.
     */
    private final class Discovery implements DiscoveryContext {

        private final SourceConnector connector;
        private final SourceContext context;
        private final Partition partition;
        private final Instant deadline;
        private final Collector collector;
        private final String cursor;
        /** When the listing the stored cursor continues began; see saveCursor. */
        private final Instant listingStartedAt;
        private final Mode mode;
        /**
         * {@link Collector#unsettled} when this partition's discovery began. Any
         * movement means something this partition handed over was not durably recorded,
         * and the cursor must not pass it.
         */
        private final int settledMark;
        private boolean held;
        /**
         * A document {@link #accept} processed inline was left unsettled: the feed
         * moves no further.
         */
        private boolean acceptUnsettled;
        /** The connector was handed a stored cursor by {@link #cursor()}. */
        private boolean cursorServed;
        /**
         * A cursor was cleared because it was too long to store; none is stored after
         * it this run.
         */
        private boolean sizeCleared;
        /**
         * A real run whose documents go to the work table: only then may a connector
         * that reads a change feed move its cursor past them ({@link #commitCursor}).
         */
        private final boolean keepsCursor;

        private Discovery(SourceConnector connector, SourceContext context, Partition partition, Instant deadline,
                Collector collector, String cursor, Instant listingStartedAt, Mode mode, boolean queueWork) {
            this.connector = connector;
            this.context = context;
            this.partition = partition;
            this.deadline = deadline;
            this.collector = collector;
            this.cursor = cursor;
            this.listingStartedAt = listingStartedAt;
            this.mode = mode;
            this.settledMark = collector.unsettled();
            this.keepsCursor = mode == Mode.INGEST && queueWork;
        }

        @Override
        public boolean keepsCursor() {
            return keepsCursor;
        }

        @Override
        public boolean commitCursor(String next) {
            // A document the feed could not place is reported and set aside with a listing
            // owed, so
            // only one processed inline and left unsettled keeps the cursor from moving.
            return keepsCursor && !acceptUnsettled && store(next, false);
        }

        @Override
        public boolean readsPastUnstoredCursor() {
            return collector.sizeRefusal != null;
        }

        @Override
        public void checkpoint(String next) {
            store(next, true);
        }

        /**
         * The connector's final cursor. A change-feed connector answers for what it
         * could not place itself (its cursor owes a full listing), so only a document
         * processed inline and left unsettled holds it back.
         */
        boolean storeFinal(String next, boolean changeFeed) {
            if (sizeCleared || (changeFeed && acceptUnsettled)) {
                // A cursor cleared for its size must not come back at the end of the run: the
                // next run would read the same oversized page again, for ever.
                return false;
            }
            return store(next, !changeFeed);
        }

        /**
         * Writes everything accepted so far to the work table, then the cursor — unless
         * this partition handed over a document that was not durably recorded, or this
         * run lost the source.
         *
         * @return whether the cursor now holds {@code next}
         */
        private boolean store(String next, boolean honourUnsettled) {
            if (mode != Mode.INGEST || next == null || (honourUnsettled && held)) {
                return false;
            }
            if (honourUnsettled && (collector.unsettled() != settledMark || collector.superseded
                    || collector.storeRefused != null)) {
                // Frozen for the rest of the run, not only for this page: the document
                // that did not land is behind every later checkpoint too.
                held = true;
                collector.cursorHeld();
                LOGGER.infof("The cursor of partition '%s' of source '%s' stays at its last checkpoint: a document "
                        + "of this run could not be recorded, and the next run replays from there",
                        LogSanitizer.sanitize(partition.id()), LogSanitizer.sanitize(context.source().getName()));
                return false;
            }
            if (next.length() > IIngestionStateStore.MAX_CURSOR_LENGTH) {
                held = true;
                sizeCleared = true;
                // Cleared, so the log tells the truth: left in place, the next run would
                // resume from an older checkpoint and stall there every time.
                stateStore.clearCursorOwnedBy(context.sourceKey(), partition.id(), context.runId());
                collector.cursorHeld();
                LOGGER.warnf("Source type '%s' returned a cursor of %d characters for partition '%s'; it is not "
                        + "stored, and the next run lists the partition in full", connector.type(), next.length(),
                        LogSanitizer.sanitize(partition.id()));
                return false;
            }
            // The documents this partition queued so far are written before the cursor
            // passes them: a cursor saved first, then a crash, would point past work
            // nobody recorded, and a change feed never reports it again. Once written,
            // the work table holds them, so a document queued here no longer holds the
            // cursor — its download and embedding are the drain's, retried on their own.
            collector.flushQueue();
            if (collector.fencedWork || !collector.stillOwnsRun(true)) {
                // Something this run discovered was not queued — a row another run owns
                // (FENCED), or the source is no longer this run's: moving past it would lose
                // it.
                held = true;
                collector.cursorHeld();
                LOGGER.infof("The cursor of partition '%s' of source '%s' stays at its last checkpoint: a document "
                        + "of this page belongs to another run", LogSanitizer.sanitize(partition.id()),
                        LogSanitizer.sanitize(context.source().getName()));
                return false;
            }
            if (!stateStore.saveCursor(context.sourceKey(), partition.id(), next, listingStartedAt, context.runId())) {
                // The fence refused it: this run no longer owns the source. The cursor
                // stays at its last accepted checkpoint, and every later save would be
                // refused the same way.
                held = true;
                collector.cursorHeld();
                LOGGER.infof("The cursor of partition '%s' of source '%s' stays at its last checkpoint: the run no "
                        + "longer owns the source", LogSanitizer.sanitize(partition.id()),
                        LogSanitizer.sanitize(context.source().getName()));
                return false;
            }
            return true;
        }

        @Override
        public boolean cursorWithheld() {
            return cursor != null && collector.reembedAll;
        }

        @Override
        public void reportSourceThrottled(SourceError error) {
            collector.onSourceThrottled(error);
        }

        @Override
        public boolean isKnown(String documentId) {
            return stateStore.lookup(context.sourceKey(), documentId).map(DocumentState::holdsAnything).orElse(false);
        }

        @Override
        public Optional<String> folderChainOf(String documentId) {
            return stateStore.lookup(context.sourceKey(), documentId).map(DocumentState::folderChain);
        }

        @Override
        public List<DiscoveryContext.FolderMember> documentsUnderFolder(String folderId, String afterDocumentId,
                                                                        int limit) {
            return stateStore.documentsUnderFolder(context.sourceKey(), folderId, afterDocumentId, limit).stream()
                    .map(member -> new DiscoveryContext.FolderMember(member.documentId(), member.folderChain(),
                            member.deletionPending()))
                    .toList();
        }

        @Override
        public Optional<String> resolvedScope() {
            return stateStore.resolvedScope(context.sourceKey());
        }

        @Override
        public void recordResolvedScope(String resolvedScope) {
            if (mode == Mode.INGEST) {
                stateStore.recordResolvedScope(context.sourceKey(), resolvedScope);
            }
        }

        @Override
        public SourceContext source() {
            return context;
        }

        @Override
        public Partition partition() {
            return partition;
        }

        /**
         * Empty, so the connector lists in full and starts the feed again, also when
         * every document must be embedded again: the changes since the cursor are not
         * enough to refill a store that was rebuilt.
         */
        @Override
        public Optional<String> cursor() {
            if (cursor != null && !collector.reembedAll) {
                cursorServed = true;
                return Optional.of(cursor);
            }
            return Optional.empty();
        }

        @Override
        public boolean hasIngestedDocuments() {
            // The sweep marker is written by this run itself when the source has no
            // state; it is not a document.
            return stateStore.listDocuments(context.sourceKey(), 2).stream()
                    .anyMatch(state -> !SWEEP_MARKER.equals(state.documentId()));
        }

        @Override
        public Instant deadline() {
            return deadline;
        }

        @Override
        public Optional<KnownVersion> knownVersion(String documentId) {
            return collector.knownVersion(documentId);
        }

        @Override
        public boolean storedByEarlierRun(String documentId) {
            return collector.storedByEarlierRun(documentId);
        }

        @Override
        public void accept(WorkItem item) {
            // Unsettled too: a budget stop defers a document through that count alone.
            int unsettledBefore = collector.inconclusive + collector.throttled + collector.unsettled;
            try {
                collector.process(item, connector, context);
                if (collector.inconclusive + collector.throttled + collector.unsettled > unsettledBefore) {
                    acceptUnsettled = true;
                }
            } catch (RuntimeException e) {
                // The document may not be recorded — a state store that threw midway. A
                // connector that catches per-item exceptions and carries on must not be
                // able to checkpoint past it.
                collector.unsettled++;
                acceptUnsettled = true;
                throw e;
            }
        }

        @Override
        public void reportFailure(String documentId, String location, SourceError error) {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debugf("Source '%s' could not read %s: %s (%s)", LogSanitizer.sanitize(context.source().getName()),
                        location == null ? "the source" : LogSanitizer.sanitize(location),
                        LogSanitizer.sanitize(error.reason()), error.getClass().getSimpleName());
            }
            collector.onFailure(documentId, error);
        }

        @Override
        public void reportMediaSkipped(String documentId, String reason) {
            reportSkipped(documentId, reason);
            collector.mediaSkipped++;
        }

        @Override
        public void reportSkipped(String documentId, String reason) {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debugf("Source '%s' skipped %s: %s", LogSanitizer.sanitize(context.source().getName()),
                        LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(reason));
            }
            collector.onSkipped();
        }

        @Override
        public boolean isCancelled() {
            return collector.isCancelled();
        }
    }

    /**
     * The size the listing gave for a media file; empty when it gave none, or one
     * that is not a number.
     */
    static OptionalLong mediaBytesHint(WorkItem item) {
        String bytes = item.hints().get(WorkItem.HINT_MEDIA_BYTES);
        if (bytes == null) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(bytes));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }

    /** Truncates third-party text before it is stored as metadata. */
    private static String cap(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        // Third-party text that ends up in a citation header, "[Image: <title>]", and
        // in every chunk's metadata: no line breaks or control characters to forge a
        // new line of context with, and no "]" to close the header early.
        String clean = TITLE_UNSAFE.matcher(value).replaceAll(" ").strip();
        return clean.length() <= maxLength ? clean : clean.substring(0, maxLength);
    }

    private static final Pattern TITLE_UNSAFE = Pattern.compile("[\\p{Cntrl}\\]]");

    /**
     * The start time before which a still-RUNNING run of this source counts as
     * abandoned — for {@link IIngestionStateStore#reapStaleRuns}. Every caller
     * reaps against this one cut-off, so a read that reaps cannot disagree with a
     * claim about which runs are dead.
     */
    public static Instant staleBefore(IngestionSource source) {
        return Instant.now().minus(staleRunThreshold(source));
    }

    /**
     * The deadline recorded on a maintenance claim taken or renewed now: from the
     * source's own budget, so a later change to its settings cannot move it. A
     * run's claim is shorter and renewed ({@link #RUN_LEASE}).
     */
    private static Instant staleAfterClaim(IngestionSource source) {
        return Instant.now().plus(staleRunThreshold(source));
    }

    /**
     * How long a run may be in flight, alive or not, before it is treated as
     * abandoned: its own time budget plus a margin, so a slow but healthy run is
     * never reaped.
     */
    private static Duration staleRunThreshold(IngestionSource source) {
        return Duration.ofMinutes(source.settings().timeBudgetMinutesOrDefault()).plus(STALE_RUN_MARGIN);
    }

    /**
     * What became of an unchanged document's citation — see
     * {@code refreshCitation}.
     */
    private enum CitationCheck {
        /** It already matched, or was adopted. */
        CURRENT,
        /** The chunks' metadata was rewritten in place. */
        UPDATED,
        /**
         * It differs and was not written this time. The run no longer owns its source,
         * or the state could not be marked, and the next run tries again; or the store
         * failed mid-update, and the next run embeds the document again, since the
         * chunks may carry either title. Unchanged for this run.
         */
        PENDING,
        /** The store cannot rewrite it, so the document is embedded again. */
        REEMBED
    }

    /**
     * Receives what a connector discovers and does the per-document work: fetch,
     * convert, compare, embed, record.
     */
    private final class Collector {

        private final RagConfiguration knowledgeBase;
        private final String knowledgeBaseId;
        /** Addresses the store; see {@link KnowledgeBaseStorage}. */
        private final String ragConfigId;
        /** What every chunk this run writes is tagged with. */
        private final String chunkKbId;
        private final IngestionSource source;
        private final String sourceKey;
        private final String runId;
        private final Mode mode;
        private final Tags metricTags;

        private EmbeddingStore<TextSegment> store;
        private EmbeddingModel model;
        /**
         * The model as the factory built it, before the run's deadline was bound to it:
         * the instance the factory's binding and vector space are recorded for.
         */
        private EmbeddingModel builtModel;
        /** Whether {@link #model()} has handed the held model to a document yet. */
        private boolean modelServed;

        private int seen;
        private int ingested;
        private int unchanged;
        private int skipped;
        private int failed;
        /**
         * Failures that are themselves an answer about one document: the source said it
         * is gone or refused it for good, or a file yielded no text. The only failures
         * {@link #learnedSomething} accepts as evidence that a traversal saw the
         * source, so a source-level failure or a document that would not embed never
         * stands in for one.
         */
        private int definitive;
        /**
         * Failures after which a document's old chunks may still be its only copy: the
         * content could not be looked at, did not embed, or its superseded chunks could
         * not be removed. The orphan sweep waits for a run with none. Not
         * {@link #failed}, which also counts the definitive answers — a 404, a file
         * with no text.
         */
        private int inconclusive;
        private int segments;
        /**
         * Segments the provider embedded and the run then refused to publish because it
         * no longer owned its source. Not stored, but paid for: they count against the
         * run's segment budget and cost.
         */
        private int discardedSegments;
        private int tombstoned;
        /**
         * Documents handed over that were not durably recorded and whose change a
         * provider's feed will not report again: a transient failure, an embedding or
         * removal that did not land, an unverified ownership, a deferral to the next
         * run. A cursor never moves past one — see {@link Discovery#checkpoint}. Not
         * {@link #inconclusive}, which also counts a document that can never fit the
         * segment budget; holding the cursor for that one would hold it for ever.
         */
        private int unsettled;
        /**
         * Documents the listing reported deleted whose queued work could not be
         * withdrawn: the drain leaves them alone.
         */
        private final Set<String> notWithdrawn = new HashSet<>();
        /**
         * Those of {@link #notWithdrawn} not reported live since: their deletion has to
         * be queued, not only their older work withdrawn.
         */
        private final Set<String> removalDue = new HashSet<>();

        /**
         * Deleted documents whose removal is recorded as owed
         * ({@link IIngestionStateStore#oweRemovals}): the source's next run queues
         * their deletion before it processes anything, whether or not it lists them.
         */
        private final Set<String> owed = new HashSet<>();

        /**
         * The claims the drain left could not be released, so rows may still be held.
         */
        private boolean claimsKept;
        /** The run's time ended with queued deletions possibly still due. */
        private boolean deletionsLeft;
        private boolean replaceUnsupported;
        /**
         * Set by {@code embed} when the superseded chunks could not be removed because
         * ownership could not be verified: the vectors were added and counted, the
         * content version stays cleared so the next run finishes the replacement.
         */
        private boolean replacementIncomplete;
        /**
         * Documents whose new chunks were stored while the superseded ones could not be
         * removed: not counted as ingested, and reported so the operator knows another
         * run is needed.
         */
        private int incompleteReplacements;
        /** Documents this run could not confirm as seen: never counted as missed. */
        private final Set<String> unverifiedDocuments = new HashSet<>();
        private boolean tombstoningSkipped;

        /**
         * A document this run saw but could not process, whose "looked at, not missing"
         * mark could not be written. Reconciliation would count it as missing, so the
         * run reconciles nothing — set where such a write failure is swallowed.
         */
        private boolean unreachableMarkLost;
        private boolean budgetExhausted;
        /**
         * A dollar ceiling stopped the run while a listing that carries its documents
         * (a crawl) was handing them over. Going over such a source costs nothing, so
         * the listing is not stopped: it embeds nothing more, and if it completes,
         * deletions are reconciled. Only until {@code discover} returns.
         */
        private boolean listingPastBudget;
        /** The item being processed carries its document: a crawled page. */
        private boolean prefetchedItem;
        /**
         * Documents such a listing read and could not embed for a dollar ceiling. They
         * count as evidence that the source was seen, and keep the orphan sweep away:
         * their old chunks may be all they have.
         */
        private int readPastBudget;
        /**
         * When the budget window that stopped the run is over — the end of the UTC day
         * for the day's dollars or Drive's daily units; null for a ceiling that names
         * no time (the run's, the month's, the tenant's), which the next run starts
         * afresh.
         */
        private Instant budgetResumeAfter;
        /**
         * The run that started this run's chain — itself, or for a continuation the run
         * whose listing queued what it drains. The run ceiling is kept per chain.
         */
        private String chainId;
        /**
         * What the document being embedded took from the run and day ceilings before
         * the provider was paid; settled at its real cost by {@code charge}, or handed
         * back.
         */
        private final List<IngestionBudgets.Reservation> reservations = new ArrayList<>(2);
        /** When the day that last refused a reservation is over. */
        private Instant refusedDayEnd;
        /** Documents failed because they alone cost more than a whole budget. */
        private int neverFits;
        /**
         * The first fetch the provider throttled past every retry. Discovery stops
         * there, as for a throttled listing: a provider that answered 429 is asked
         * nothing more this run, because every further request extends the throttle
         * (and SharePoint blocks an app that keeps going).
         */
        private SourceError.Throttled throttledFetch;
        /**
         * A partition that held a cursor is no longer listed. Document rows do not
         * record their partition, so the run that first misses it cannot tell its
         * documents from deleted ones; it concludes nothing, and a partition that stays
         * gone is reconciled from the next run on.
         */
        private boolean partitionDropped;
        /**
         * The run no longer owns its source: it was reaped, or the source was purged or
         * removed under it. Everything it would still write belongs to nobody.
         */
        private boolean superseded;
        /**
         * The vector store is not the one this source's state was written against, so
         * no document may be judged unchanged — see {@link #reconcileStoreFingerprint}.
         */
        private boolean reembedAll;
        /** Whether the first embedding of this run was checked against the store. */
        private boolean dimensionChecked;
        /**
         * The folder chain of the document being processed, for its chunks and its
         * citation fingerprint; null for a document without one. Documents are
         * processed one at a time, on the run's own thread.
         */
        private String currentFolderIds;
        /**
         * Every document discovery handed over this run. A scope-changed reconciliation
         * removes only documents outside it.
         */
        private final Set<String> listed = new HashSet<>();

        /** What discovery did with the change feed; null for a source without one. */
        private ChangeFeed changeFeed;

        /**
         * Set when the work table refused a discovered document because another run
         * owns the source: a change cursor must not move past it.
         */
        private boolean fencedWork;
        /**
         * Why the in-memory store refused this run's writes, once it has; the run stops
         * there rather than failing every remaining document the same way.
         */
        private String storeRefused;
        /**
         * Whether {@link #storeRefused} is a vault grant refusal (#1179). Such a run
         * stops without reconciling deletions: a document it could not process is still
         * in the source, and counting it as missed would tombstone it.
         */
        private boolean grantRefused;
        /**
         * The store and model parameters, variables expanded, that the clients this run
         * holds were built from. Their grants are re-read against these, not against a
         * fresh expansion: a variable repointed mid-run must not let the check pass for
         * a secret the held client does not use.
         */
        private Map<String, String> storeBinding;
        private Map<String, String> modelBinding;
        private RunStore runStore;
        /**
         * Documents left for a later run because the embedding provider refused this
         * one for its quota. Neither failed nor missing.
         */
        private int throttled;
        /**
         * The provider's refusal that stopped this run, once one has: every later
         * document is left for the next run without a fetch or a provider call.
         */
        private ProviderThrottledException throttle;
        /**
         * When the provider takes calls again: the time it named, or for a daily quota
         * its documented reset or {@link #dailyCooldown} from now. Null for a rate
         * limit that named no time — the gate then uses {@link #throttleCooldown}.
         */
        private Instant resumeAfter;
        /**
         * Why the embedding provider refused this run for good — a spent balance — once
         * it has. The run fails with this reason; no document is counted failed.
         */
        private String providerRefused;
        /** A wait on the provider was interrupted: the run is being stopped. */
        private boolean interrupted;
        /**
         * The drain is processing claimed rows: discovery's documents are processed,
         * not queued again, and each records its {@link #workOutcome}.
         */
        private boolean draining;
        /** What processing the current claimed row concluded. */
        private WorkOutcome workOutcome = WorkOutcome.RELEASE;
        /**
         * Whether the queued work being processed was queued as a media file to index.
         */
        private boolean queuedForMedia;
        /**
         * Whether the source must list in full should the removal of the current
         * claimed row's vectors fail: the deletion queued in its place brings nothing
         * back.
         */
        private boolean relistIfRemovalFails;
        /**
         * Whether that work would be queued under another version now: a media setting
         * changed since.
         */
        private boolean mediaSettingsChanged;
        /** The drain reached the run's deadline with documents still due. */
        private boolean drainTimedOut;
        /** Documents discovery queued in the work table this run. */
        private int queued;
        /**
         * Listed documents not yet written to the work table; see {@link #flushQueue}.
         */
        private final List<WorkRequest> pendingWork = new ArrayList<>();
        /**
         * Documents whose last buffered work is a deletion, not yet written: a later
         * live discovery of one must not read it as unchanged, or the deletion would
         * stand.
         */
        private final Set<String> bufferedDeletes = new HashSet<>();
        /**
         * Set once the drain has dropped the cursors, so that the next run lists in
         * full.
         */
        private boolean listingOwed;
        /**
         * The reconciliation of this run's listing ran to its end: nothing it found
         * missing is still waiting to be removed.
         */
        private boolean absenceSettled;
        /** Stores a listing as complete, once {@link #absenceSettled}. */
        private Runnable settleCursor;
        /** Whether the listing armed its safety continuation. */
        private boolean safetyNetArmed;
        /** Queued documents this run poisoned. */
        private int poisoned;
        /**
         * When the source's own API takes calls again, once it throttled a fetch in the
         * drain or the listing — Google Drive's or Graph's quota, not the embedding
         * provider's.
         */
        private Instant sourceThrottledUntil;
        /** The run's deadline, set when discovery starts. */
        private Instant deadline;
        /** A preview's answer to {@link #previewUpdatesMetadataInPlace}, once asked. */
        private Boolean previewMetadataUpdates;
        /** The connector's answer to {@link #reembedsForCitation}, once asked. */
        private Boolean reembedsForCitation;
        private ExtractionLimits extractionLimits;
        private Instant nextOwnershipCheck = Instant.MIN;
        private final IngestionRun.Trigger trigger;
        private Instant nextProgressReport = Instant.MIN;
        /** Media segments stored this run — one per image, whatever its entry count. */
        private int mediaSegments;
        /** Segments stored without their companion text under {@code BOTH}. */
        private int companionFailed;
        /**
         * Media files not indexed: too large, or a modality neither the model nor a
         * companion model can read.
         */
        private int mediaSkipped;
        private MultimodalEmbeddingModel mediaModel;
        /**
         * Native media embeddings requested this run: paid, and not in the segment
         * rate.
         */
        private int nativeEmbeds;
        /** Companion-model calls made this run: paid, and not in the segment rate. */
        private int captionCalls;
        /**
         * Media calls a provider answered, so billed: what the cost ledger is charged
         * for, whatever becomes of the document. A refused or dropped call is not one.
         */
        private int mediaCallsAnswered;
        /**
         * Native media entries among the segments stored or discarded:
         * {@code costPerThousandSegments} prices text embeddings and leaves them out.
         */
        private int nativeEntries;
        /** Segments stored with their caption owed. */
        private int captionsPending;
        /**
         * The companion model's throttle, once it threw one, and until when it holds.
         */
        private ProviderThrottledException companionPause;
        private Instant companionPausedUntil;
        private Set<MediaModality> mediaModalities;
        private String mediaSignature;

        private Collector(RagConfiguration knowledgeBase, String ragConfigId, String knowledgeBaseId,
                IngestionSource source, String sourceKey, String runId, Mode mode, IngestionRun.Trigger trigger) {
            this.trigger = trigger;
            this.knowledgeBase = knowledgeBase;
            this.knowledgeBaseId = knowledgeBaseId;
            this.ragConfigId = ragConfigId;
            this.chunkKbId = KnowledgeBaseStorage.chunkKbId(ragConfigId, knowledgeBase);
            this.source = source;
            this.sourceKey = sourceKey;
            this.runId = runId;
            this.mode = mode;
            // Tagged by source: a single global error counter tells an operator that
            // something is failing but not which source, which is the part they need.
            this.metricTags = meterTags(knowledgeBaseId, source);
        }

        EmbeddingStore<TextSegment> store() {
            if (store == null) {
                acquireStore();
            } else {
                // The same store for the whole run, but its grant read again on each use:
                // a run can take hours, and a grant narrowed meanwhile must stop it (#1179).
                embeddingStoreFactory.requireGranted(knowledgeBase, storeBinding, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            }
            return store;
        }

        /**
         * For writing: an in-memory store built under another embedding configuration
         * is replaced rather than mixed with this run's vectors. The binding is taken
         * first, so the store is built from, and later re-checked against, one
         * expansion.
         */
        void acquireStore() {
            EmbeddingStore<TextSegment> acquired = embeddingStoreFactory.getOrCreateForIngestion(ragConfigId, knowledgeBase,
                    RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            // What the store was built with, read from the factory's own cache key: a
            // second expansion could differ from the one the store's credential came from.
            // Both fields are set only once the binding is known, so a refused acquisition
            // never leaves a held store without its binding.
            Map<String, String> binding = requireBinding(embeddingStoreFactory.bindingOf(acquired),
                    () -> embeddingStoreFactory.credentialBinding(knowledgeBase), "vector store");
            storeBinding = binding;
            store = acquired;
        }

        private EmbeddingModel model() {
            if (model == null) {
                buildModel();
            } else if (modelServed) {
                embeddingModelFactory.requireGranted(knowledgeBase, modelBinding, RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            }
            modelServed = true;
            return model;
        }

        /**
         * Acquires the model, once. Asking whether the provider is cooling down builds
         * it too, and that is not a use of it: no text reaches the provider, so the
         * grant is read again only for the documents.
         */
        private EmbeddingModel buildModel() {
            // DOCUMENT: the crawler is storing these vectors. An asymmetric model
            // embeds a document differently from a query, and gets to know which.
            EmbeddingModel acquired = embeddingModelFactory.getOrCreate(knowledgeBase, EmbeddingInputType.DOCUMENT,
                    RagIngestionService.KNOWLEDGE_BASE_INGESTION);
            Map<String, String> binding = requireBinding(embeddingModelFactory.bindingOf(acquired),
                    () -> embeddingModelFactory.credentialBinding(knowledgeBase), "embedding model");
            modelBinding = binding;
            builtModel = acquired;
            // Bound to this run's deadline: a rate limit is waited out only while
            // the run has time left, and otherwise stops it as THROTTLED.
            model = ThrottledEmbeddingModel.boundTo(acquired, deadline);
            return model;
        }

        /** See {@link DiscoveryContext#knownVersion}. */
        Optional<KnownVersion> knownVersion(String documentId) {
            if (reembedAll) {
                // A 304 would report the page unchanged, and the store no longer has it.
                return Optional.empty();
            }
            return stateStore.lookup(sourceKey, documentId)
                    // A tombstoned document has no vectors any more, so revalidating it
                    // would earn a 304 and leave it permanently unretrievable. Ask for
                    // the body. A pending citation is embedded again on its next fetch
                    // (refreshCitation), and a 304 would skip that fetch: a page back at
                    // the version its validators name would keep chunks cited by a
                    // failed update for as long as it stayed there.
                    .filter(state -> !state.tombstoned() && !state.deletionPending()
                            && !bufferedDeletes.contains(documentId)
                            && !CITATION_PENDING.equals(state.citationHash()))
                    .map(state -> new KnownVersion(state.contentHash(), state.etag(), state.lastModified()));
        }

        int unsettled() {
            return unsettled;
        }

        void cursorReset(String reason) {
            meterRegistry.counter("eddi.ingestion.cursor.resets", metricTags.and("reason", reason)).increment();
        }

        void cursorHeld() {
            meterRegistry.counter("eddi.ingestion.cursor.held", metricTags).increment();
        }

        /**
         * The listing was throttled past the connector's retries. The drain that
         * follows would ask the same API for every queued download, so it does not
         * start; the queued documents wait for the continuation, armed for when the
         * source takes calls again. No document is counted as throttled: none was
         * fetched.
         */
        void listingThrottled(SourceError.Throttled throttled) {
            Instant until = clock.get().plus(throttled.retryAfter()
                    .filter(delay -> !delay.isNegative() && !delay.isZero())
                    .orElse(throttleCooldown));
            if (sourceThrottledUntil == null || until.isAfter(sourceThrottledUntil)) {
                sourceThrottledUntil = until;
            }
            if (resumeAfter == null || until.isAfter(resumeAfter)) {
                resumeAfter = until;
            }
            meterRegistry.counter("eddi.ingestion.throttled", metricTags).increment();
        }

        /** See {@link DiscoveryContext#storedByEarlierRun}. */
        boolean storedByEarlierRun(String documentId) {
            return stateStore.lookup(sourceKey, documentId).filter(state -> !state.tombstoned()).isPresent();
        }

        /** Documents the run read and has, or would have embedded with budget. */
        private int usable() {
            return ingested + unchanged + readPastBudget;
        }

        /** Whether a queued deletion may still be applied by this run. */
        boolean mayDelete() {
            return storeRefused == null && !interrupted && stillOwnsRun(false);
        }

        boolean isCancelled() {
            return (budgetExhausted && !listingPastBudget) || throttledFetch != null || storeRefused != null || throttle != null
                    || providerRefused != null || interrupted || sourceThrottledUntil != null || !stillOwnsRun(false);
        }

        /**
         * Whether the embedding provider's shared cooldown is still running — set by
         * any run on any node that the provider throttled. Asked before the drain
         * claims, so no document is fetched only to be deferred; when it is running,
         * the run stops as a throttle would have stopped it.
         */
        boolean coolingDown() {
            EmbeddingModel embeddingModel;
            try {
                embeddingModel = model != null ? model : buildModel();
            } catch (RuntimeException e) {
                // A model that cannot be built fails each document as it always has.
                return false;
            }
            if (!(embeddingModel instanceof ThrottledEmbeddingModel throttled)) {
                return false;
            }
            Optional<ProviderThrottledException> cooling = throttled.coolingDown();
            if (cooling.isEmpty()) {
                return false;
            }
            onThrottled(cooling.get());
            return true;
        }

        /**
         * Whether this run is still the one in flight for its source.
         *
         * <p>
         * A run whose row was purged — the source was removed, its knowledge base
         * renamed, or its state purged — or that was reaped, used to carry on to the
         * end of its crawl, embedding into the store and inserting state rows for a
         * source that had just been cleared. Those inserts are the one write the fence
         * cannot stop, and the vectors outlived everything: a removed source's chunks
         * stayed retrievable, and a renamed knowledge base's next run found its
         * documents "unchanged" in a store that did not have them.
         *
         * @param now
         *            ask the store now rather than at most every
         *            {@link #OWNERSHIP_CHECK_INTERVAL} — before an embedding, which is
         *            the write worth the round trip
         */
        boolean stillOwnsRun(boolean now) {
            if (mode != Mode.INGEST || superseded) {
                return !superseded;
            }
            Instant clock = Instant.now();
            if (!now && clock.isBefore(nextOwnershipCheck)) {
                return true;
            }
            nextOwnershipCheck = clock.plus(OWNERSHIP_CHECK_INTERVAL);
            try {
                superseded = stateStore.activeRun(sourceKey)
                        .map(active -> !runId.equals(active.runId()))
                        .orElse(true);
            } catch (RuntimeException e) {
                // A store that cannot answer has not taken the run away, so the run is not
                // marked superseded and keeps going. But the checks made with {@code now}
                // guard a vector write that no fence covers: publishing on an unverified
                // answer could make a removed source's text retrievable again, so those
                // refuse until the store can say. The document is not recorded, and the
                // next run takes it.
                LOGGER.debugf(e, "Could not verify that run %s still owns its source", LogSanitizer.sanitize(runId));
                return !now;
            }
            if (superseded) {
                LOGGER.warnf("Ingestion run %s of source '%s' no longer owns its source — it was purged, removed "
                        + "or reaped — and stops here", LogSanitizer.sanitize(runId),
                        LogSanitizer.sanitize(source.getName()));
            }
            return !superseded;
        }

        /**
         * Writes the counters so far onto the run's row, at most every
         * {@link #progressReportInterval} unless {@code force}d, so the Manager can
         * show a run moving instead of a spinner. Never fails the run: a progress write
         * that does not land is only a stale number until the next one.
         */
        void reportProgress(boolean force) {
            if (mode != Mode.INGEST) {
                return;
            }
            Instant clock = Instant.now();
            if (!force && clock.isBefore(nextProgressReport)) {
                return;
            }
            nextProgressReport = clock.plus(progressReportInterval);
            try {
                stateStore.reportProgress(new IngestionRun(runId, sourceKey, IngestionRun.Status.RUNNING, null, null,
                        seen, ingested, unchanged, failed, tombstoned, segments, currentCost(), null, skipped, null,
                        trigger, throttled, null, null, 0, mediaCounts()));
            } catch (RuntimeException e) {
                LOGGER.debugf(e, "Could not record the progress of ingestion run %s", LogSanitizer.sanitize(runId));
            }
        }

        /**
         * What the run has cost: priced from tokens when the embedding model has a
         * price (spent, or in a preview projected), otherwise the old per-segment rate.
         */
        private double currentCost() {
            if (pricePerMillionTokens() != null) {
                return tokenSpend;
            }
            Double rate = source.settings().getCostPerThousandSegments();
            return rate != null && rate > 0 ? (Math.max(0, segments + discardedSegments - nativeEntries) / 1000.0) * rate : 0.0;
        }

        /** USD the run spent on embedding, or in a preview would spend; from tokens. */
        private double tokenSpend;
        /**
         * The source's month-to-date spend before this run, per month it was read for.
         */
        private YearMonth spendMonth;
        private double spendBeforeRun;
        private double spendThisMonthByRun;
        /**
         * Spend a failed ledger write left unrecorded; written with the next charge,
         * and tried once more when the run ends ({@link #settleUnrecordedSpend}).
         */
        private double unrecordedSpend;
        /** The UTC month {@link #unrecordedSpend} belongs to. */
        private YearMonth unrecordedSpendMonth;
        /**
         * The same for the tenant's budget, whose store may also answer "unavailable".
         */
        private double unrecordedTenantSpend;
        /** The input tokens of {@link #unrecordedTenantSpend}, for the spend event. */
        private long unrecordedTenantTokens;
        /**
         * The UTC month {@link #unrecordedTenantSpend} belongs to. The tenant ledger
         * charges only its current window, so a carry from a month that has ended is
         * dropped rather than charged to the new one.
         */
        private YearMonth unrecordedTenantMonth;
        /**
         * Which ceiling stopped the run, for the stop reason and the log; null while
         * none has.
         */
        private String costCeiling;
        /** Why the store takes nothing more, or null; see {@link #refuseEmbedding}. */
        private String sizeRefusal;
        /**
         * The UTC month in which {@link #costCeiling} stopped the run; null while none
         * has.
         */
        private YearMonth costCeilingMonth;
        /** The UTC month the last ceiling check read the balances of. */
        private YearMonth checkedMonth;
        private boolean priceResolved;
        private boolean unpricedCeilingWarned;
        private Double price;

        /**
         * The embedding price in USD per million tokens: the source's own
         * {@code costPerMillionTokens}, else the model price catalog's input price for
         * the knowledge base's embedding model, else null — unpriced, and only the
         * segment rate reports a cost.
         */
        Double pricePerMillionTokens() {
            if (!priceResolved) {
                priceResolved = true;
                price = IngestionBudgets.pricePerMillionTokens(knowledgeBase, source);
            }
            return price;
        }

        private double priceOf(long tokens) {
            Double perMillion = pricePerMillionTokens();
            return perMillion == null ? 0.0 : tokens / 1_000_000.0 * perMillion;
        }

        /**
         * Whether embedding a document that costs {@code estimate} keeps the source and
         * the tenant within their monthly ceilings. Checked before the provider is
         * paid. A refusal stops the run like the segment budget: the document is not
         * embedded, not recorded, and holds the cursor — see {@link #deferForCost}.
         */
        private String ceilingCrossedBy(double estimate) {
            checkedMonth = utcMonth();
            Double cap = source.settings().getMaxCostPerMonthUsd();
            if (estimate <= 0) {
                if (cap != null && pricePerMillionTokens() == null && !unpricedCeilingWarned) {
                    unpricedCeilingWarned = true;
                    LOGGER.warnf("Source '%s' has a maxCostPerMonthUsd, but its embedding model has no price (set "
                            + "costPerMillionTokens or add the model to the price catalog), so the ceiling cannot be applied",
                            LogSanitizer.sanitize(source.getName()));
                }
            } else if (cap != null) {
                YearMonth month = checkedMonth;
                if (!month.equals(spendMonth)) {
                    // Read first, publish after: a read that throws must leave the month unset,
                    // or the next document would check the ceiling against a balance of zero.
                    double stored = stateStore.monthlySpend(sourceKey, month);
                    spendBeforeRun = stored;
                    spendThisMonthByRun = 0.0;
                    spendMonth = month;
                }
                if (spendBeforeRun + spendThisMonthByRun + estimate > cap) {
                    return BUDGET_SOURCE_MONTHLY;
                }
            }
            // Asked even when this document costs nothing this run can price: a tenant
            // already past its budget (LLM spend counts too) ingests nothing more, as an
            // LLM call of an unpriced model is refused once the month's budget is spent.
            if (tenantQuota != null
                    && !tenantQuota.checkCostBudget(OrgQuotaKeys.current(tenantQuota.getDefaultTenantId()), Math.max(0.0, estimate)).allowed()) {
                return BUDGET_TENANT_MONTHLY;
            }
            return reserveWindows(estimate);
        }

        /**
         * Takes {@code estimate} from the run chain's ceiling and the day's, before the
         * provider is paid: reserved in a ledger every node shares, so two runs cannot
         * spend the last of a window twice. Settled at the real cost by
         * {@link #charge}, or handed back when no call was made. Null when it fits,
         * else which ceiling is spent.
         */
        private String reserveWindows(double estimate) {
            Double perRun = source.settings().getMaxCostPerRunUsd();
            Double perDay = source.settings().getMaxCostPerDayUsd();
            if (estimate <= 0 || (perRun == null && perDay == null)) {
                return null;
            }
            if (budgets == null) {
                // Assembled by hand: the run's own spend is all there is to count (a daily
                // ceiling is refused at the start, without a ledger to keep it in).
                return perRun != null && tokenSpend + estimate > perRun ? BUDGET_RUN : null;
            }
            Instant now = clock.get();
            try {
                if (perRun != null) {
                    var reserved = budgets.reserveRunUsd(sourceKey, chainId(), estimate, perRun, now);
                    if (reserved.isEmpty()) {
                        return BUDGET_RUN;
                    }
                    reservations.add(reserved.get());
                }
                if (perDay != null) {
                    var reserved = budgets.reserveDailyUsd(sourceKey, estimate, perDay, now);
                    if (reserved.isEmpty()) {
                        releaseReservations();
                        // The end of the day that refused, not of a later read's: past
                        // midnight that would hold the queue a whole day too long.
                        refusedDayEnd = IngestionBudgets.dayEnd(now);
                        return BUDGET_DAY;
                    }
                    reservations.add(reserved.get());
                }
            } catch (RuntimeException e) {
                // The ledger, or the run history the chain id is read from: either way the
                // run ends, leaves no reservation behind and counts no attempt against the
                // document.
                releaseReservations();
                throw new LedgerUnavailableException(e);
            }
            return null;
        }

        /**
         * The ceiling a document that alone costs {@code estimate} can never fit, or
         * null: it would stop every run at itself and never be embedded.
         */
        private String exceedsWholeBudget(double estimate) {
            Double perRun = source.settings().getMaxCostPerRunUsd();
            Double perDay = source.settings().getMaxCostPerDayUsd();
            // Compared as the ledger compares: an estimate rounded up against a ceiling
            // rounded down, so a document this passes can fit an empty window.
            long micros = IngestionBudgets.micros(estimate);
            if (perRun != null && micros > IngestionBudgets.limitMicros(perRun)) {
                return "maxCostPerRunUsd ($" + perRun + ")";
            }
            return perDay != null && micros > IngestionBudgets.limitMicros(perDay) ? "maxCostPerDayUsd ($" + perDay + ")" : null;
        }

        /**
         * A document whose embedding alone costs more than a whole budget: settled as
         * failed with the price it needs, as a document over the segment ceiling is, so
         * it neither blocks the source nor is ingested in part.
         */
        private void neverFitsBudget(String documentId, boolean known, double usd, String budget) {
            if (known && mode == Mode.INGEST) {
                stateStore.recordUnreachable(sourceKey, documentId, runId);
            }
            workOutcome = WorkOutcome.pricedOut(IngestionBudgets.micros(usd));
            failed++;
            neverFits++;
            inconclusive++;
            meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
            LOGGER.warnf("Document '%s' of source '%s' was not ingested: embedding it costs $%.6f, more than the "
                    + "source's %s", LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()), usd,
                    budget);
        }

        /**
         * Hands back what the document being embedded reserved: no call was paid for
         * it.
         */
        private void releaseReservations() {
            if (budgets != null) {
                reservations.forEach(budgets::release);
            }
            reservations.clear();
        }

        /** Settles what the document reserved at {@code usd}, what it cost. */
        private void settleReservations(double usd) {
            if (budgets != null) {
                long micros = IngestionBudgets.micros(usd);
                reservations.forEach(reservation -> budgets.settle(reservation, micros));
            }
            reservations.clear();
        }

        /**
         * The run that started this run's chain: a continuation drains what an earlier
         * listing queued, so its spend counts against that run's ceiling, not a fresh
         * one. The latest run of the source that was not a continuation; this run when
         * none is recorded.
         */
        private String chainId() {
            if (chainId != null) {
                return chainId;
            }
            String origin = runId;
            if (trigger == IngestionRun.Trigger.CONTINUATION) {
                // A read that fails is the state store's failure and ends the run: falling
                // back to this run's own id would hand the continuation a fresh ceiling.
                for (int limit : new int[]{200, Integer.MAX_VALUE}) {
                    List<IngestionRun> history = stateStore.listRuns(sourceKey, limit);
                    Optional<IngestionRun> starter = history.stream()
                            .filter(run -> !runId.equals(run.runId())
                                    && run.trigger() != IngestionRun.Trigger.CONTINUATION)
                            .findFirst();
                    if (starter.isPresent() || history.size() < limit) {
                        origin = starter.map(IngestionRun::runId).orElse(runId);
                        break;
                    }
                }
            }
            chainId = origin;
            return chainId;
        }

        /** Whether the source sets a dollar ceiling, the run's or the day's. */
        boolean hasSpendBudget() {
            return source.settings().hasDollarBudget();
        }

        /**
         * Whether a window is spent before the drain claims anything for it: the run
         * chain's ceiling or the day's, as any node has spent it. Stops the run as a
         * budget stop when it is. A store that cannot answer does not stop it — the
         * reservation before each call still refuses what does not fit.
         */
        boolean budgetSpent() {
            if (costCeiling != null) {
                return true;
            }
            Double perRun = source.settings().getMaxCostPerRunUsd();
            Double perDay = source.settings().getMaxCostPerDayUsd();
            Instant now = clock.get();
            try {
                if (perRun != null
                        && (budgets == null ? tokenSpend >= perRun : budgets.runUsdSpent(sourceKey, chainId(), perRun))) {
                    stopForBudget(BUDGET_RUN, null);
                    return true;
                }
                if (perDay != null && budgets != null && budgets.dailyUsdSpent(sourceKey, perDay, now)) {
                    stopForBudget(BUDGET_DAY, IngestionBudgets.dayEnd(now));
                    return true;
                }
            } catch (RuntimeException e) {
                LOGGER.debugf(e, "Could not read the budgets of source '%s'", LogSanitizer.sanitize(source.getName()));
            }
            return false;
        }

        /**
         * Whether a monthly ceiling stopped the run: the source's or the tenant's,
         * which admit nothing more until the next UTC month.
         */
        boolean stoppedByMonthlyCeiling() {
            return BUDGET_SOURCE_MONTHLY.equals(costCeiling) || BUDGET_TENANT_MONTHLY.equals(costCeiling);
        }

        /** Records what an embedding call cost, wherever it is counted. */
        private void charge(double usd, long inputTokens) {
            // What the document reserved of the run and day ceilings becomes what it cost,
            // zero included.
            settleReservations(Double.isFinite(usd) ? usd : 0.0);
            if (!(usd > 0) || !Double.isFinite(usd)) {
                return;
            }
            // The provider has been paid: nothing here may throw, or the spend goes
            // unrecorded and the document is embedded, and paid for, again next run.
            tokenSpend += usd;
            YearMonth month = utcMonth();
            if (month.equals(spendMonth)) {
                spendThisMonthByRun += usd;
            } else {
                // No ceiling read this month yet, or the month turned during the run: the
                // next ceiling check reads the stored total, which includes this charge.
                spendMonth = null;
            }
            // A write that failed is carried and written with the next charge, so a ledger
            // outage
            // loses nothing the run can still record; the in-flight overspend is one
            // embedding.
            // A carry from a month that has ended goes to that month, never the new one.
            if (unrecordedSpend > 0 && !month.equals(unrecordedSpendMonth)) {
                settleSourceCarry();
            }
            double owed = unrecordedSpend + usd;
            try {
                stateStore.addSpend(sourceKey, month, owed);
                unrecordedSpend = 0.0;
            } catch (RuntimeException e) {
                unrecordedSpend = owed;
                unrecordedSpendMonth = month;
                LOGGER.warnf(e, "Could not record the embedding spend of source '%s'; it is written with the next charge",
                        LogSanitizer.sanitize(source.getName()));
            }
            if (tenantQuota != null) {
                dropEndedTenantCarry(month);
                recordTenantSpend(unrecordedTenantSpend + usd, unrecordedTenantTokens + inputTokens, month, false);
            }
        }

        /** The current UTC month, from the pipeline's clock. */
        private YearMonth utcMonth() {
            return YearMonth.from(clock.get().atZone(ZoneOffset.UTC));
        }

        /**
         * Writes the source carry to the month it was spent in. What still fails is
         * dropped once that month has ended: its ceiling gates nothing any more, and
         * the amount is logged.
         */
        private void settleSourceCarry() {
            double owed = unrecordedSpend;
            YearMonth carried = unrecordedSpendMonth == null ? utcMonth() : unrecordedSpendMonth;
            try {
                stateStore.addSpend(sourceKey, carried, owed);
                unrecordedSpend = 0.0;
            } catch (RuntimeException e) {
                if (carried.equals(utcMonth())) {
                    LOGGER.errorf(e, "Could not record $%.6f of embedding spend of source '%s'; its monthly ceiling "
                            + "does not count it", owed, LogSanitizer.sanitize(source.getName()));
                } else {
                    unrecordedSpend = 0.0;
                    LOGGER.errorf(e, "Could not record $%.6f of embedding spend of source '%s' for %s; that month's total "
                            + "is understated", owed, LogSanitizer.sanitize(source.getName()), carried);
                }
            }
        }

        /**
         * The tenant ledger charges its current window only, so a carry from a month
         * that has ended would be charged to the new one: it is dropped and logged.
         */
        private void dropEndedTenantCarry(YearMonth month) {
            if (unrecordedTenantSpend > 0 && unrecordedTenantMonth != null && !unrecordedTenantMonth.equals(month)) {
                LOGGER.errorf("Could not record $%.6f of embedding spend of source '%s' against the tenant budget for "
                        + "%s; that month's total is understated", unrecordedTenantSpend,
                        LogSanitizer.sanitize(source.getName()), unrecordedTenantMonth);
                unrecordedTenantSpend = 0.0;
                unrecordedTenantTokens = 0;
            }
        }

        /**
         * Charges the tenant's budget. A store that cannot be read answers
         * "unavailable" rather than throwing; either way the amount is carried, as
         * Dream carries its own, and written with the next charge or at the run's end.
         */
        private void recordTenantSpend(double owed, long tokens, YearMonth month, boolean lastAttempt) {
            try {
                String tenantId = OrgQuotaKeys.current(tenantQuota.getDefaultTenantId());
                QuotaCheckResult result = tenantQuota.recordCost(tenantId, owed);
                if (result != null && result.accountingUnavailable()) {
                    unrecordedTenantSpend = owed;
                    unrecordedTenantTokens = tokens;
                    unrecordedTenantMonth = month;
                    if (lastAttempt) {
                        return;
                    }
                    LOGGER.warnf("Could not record the embedding spend of source '%s' against the tenant budget "
                            + "(quota accounting unavailable); it is written with the next charge",
                            LogSanitizer.sanitize(source.getName()));
                } else {
                    unrecordedTenantSpend = 0.0;
                    unrecordedTenantTokens = 0;
                    // Only what the tenant counter took reaches the spend sinks, as for every
                    // other kind of spend: a carried amount with the write that took it.
                    if (budgets != null) {
                        budgets.reportSpend(tenantId, "rag:" + ragConfigId + ":" + source.effectiveId(), owed, tokens);
                    }
                }
            } catch (RuntimeException e) {
                unrecordedTenantSpend = owed;
                unrecordedTenantTokens = tokens;
                unrecordedTenantMonth = month;
                if (lastAttempt) {
                    LOGGER.debugf(e, "The last attempt to record the tenant spend of source '%s' failed",
                            LogSanitizer.sanitize(source.getName()));
                    return;
                }
                LOGGER.warnf(e, "Could not record the embedding spend of source '%s' against the tenant budget; it is "
                        + "written with the next charge", LogSanitizer.sanitize(source.getName()));
            }
        }

        /**
         * The run's last chance to write what a failed ledger write left over: without
         * it, spend owed when no further charge follows would be lost to later runs'
         * ceiling checks. Never throws; what still fails is logged with the amount.
         */
        void settleUnrecordedSpend() {
            if (unrecordedSpend > 0) {
                settleSourceCarry();
            }
            if (unrecordedTenantSpend > 0 && tenantQuota != null) {
                YearMonth month = utcMonth();
                dropEndedTenantCarry(month);
                if (unrecordedTenantSpend <= 0) {
                    return;
                }
                double owed = unrecordedTenantSpend;
                recordTenantSpend(owed, unrecordedTenantTokens, month, true);
                if (unrecordedTenantSpend > 0) {
                    LOGGER.errorf("Could not record $%.6f of embedding spend of source '%s' against the tenant budget",
                            owed, LogSanitizer.sanitize(source.getName()));
                }
            }
        }

        /**
         * A document whose embedding would cross a cost ceiling: the run stops here,
         * exactly as at the segment budget, and the document waits for the next run —
         * next month for a monthly ceiling.
         */
        private void deferForCost(String documentId, boolean known, String ceiling) {
            deferForCost(documentId, known, ceiling,
                    BUDGET_DAY.equals(ceiling) ? refusedDayEnd : null);
        }

        /**
         * As above, for a ceiling with a window: the document waits in the work table
         * until {@code resumeAfter}, when the window is over.
         */
        private void deferForCost(String documentId, boolean known, String ceiling, Instant resumeAfter) {
            boolean listed = (prefetchedItem || sizeRefusal != null) && !draining && !BUDGET_DRIVE.equals(ceiling);
            if (listed) {
                listingPastBudget = true;
                readPastBudget++;
            }
            // Seeing a retired page again lifts its tombstone, and the page holds
            // nothing until it has been embedded: it stays retired until then.
            boolean retired = known && listed
                    && stateStore.lookup(sourceKey, documentId).map(DocumentState::tombstoned).orElse(false);
            if (known && listed && !retired) {
                // The listing read it: it is there, so its misses start over. Its version
                // and validators stay those of the chunks it has.
                stateStore.recordSeen(sourceKey, documentId, runId);
            } else if (known) {
                stateStore.recordUnreachable(sourceKey, documentId, runId);
            }
            unsettled++;
            // Waiting, not failed and not missing: what the run history counts as waiting.
            throttled++;
            workOutcome = resumeAfter != null ? WorkOutcome.deferUntil(resumeAfter) : WorkOutcome.RELEASE;
            stopForBudget(ceiling, resumeAfter);
        }

        /**
         * Makes this a run that lists and removes and embeds nothing. It takes the path
         * of a spent cost ceiling, met before the first document: pages are read past
         * it, the drain applies queued deletions only, and a continuation is armed only
         * for one that waits for its retry. Unlike a ceiling it holds for every kind of
         * source, queues no document (the queue counts towards the size that was
         * refused), and fails the run.
         *
         * @param listing
         *            whether the run lists its source
         */
        void refuseEmbedding(String reason, boolean listing) {
            sizeRefusal = reason;
            costCeiling = REFUSED_SIZE;
            costCeilingMonth = utcMonth();
            budgetExhausted = true;
            listingPastBudget = listing;
            LOGGER.warnf("Source '%s' embeds nothing in this run and only removes what left it: %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(reason));
        }

        /**
         * Records the ceiling that stopped the run, once. Every later document waits;
         * none is failed for it.
         */
        private void stopForBudget(String ceiling, Instant resumeAfter) {
            budgetExhausted = true;
            if (costCeiling == null) {
                costCeiling = ceiling;
                budgetResumeAfter = resumeAfter;
                // The month the ceiling was checked in, not a fresh read after the
                // write above, which could already fall in the next month.
                costCeilingMonth = checkedMonth != null ? checkedMonth : utcMonth();
                meterRegistry.counter("eddi.ingestion.budget.exhausted", metricTags.and("scope", ceiling)).increment();
                LOGGER.warnf("Ingestion of source '%s' stopped: its %s ceiling is reached; the remaining documents wait%s",
                        LogSanitizer.sanitize(source.getName()), describeCeiling(ceiling),
                        resumeAfter == null ? "" : " until " + resumeAfter);
            }
        }

        private static String describeCeiling(String ceiling) {
            return switch (ceiling) {
                case BUDGET_SOURCE_MONTHLY -> "monthly cost (maxCostPerMonthUsd)";
                case BUDGET_RUN -> "run cost (maxCostPerRunUsd)";
                case BUDGET_DAY -> "daily cost (maxCostPerDayUsd)";
                case BUDGET_DRIVE -> "Google Drive daily unit (maxQuotaUnitsPerDay)";
                default -> "tenant's monthly cost";
            };
        }

        /**
         * One discovered document, handled before discovery moves on.
         */
        void process(WorkItem item, SourceConnector connector, SourceContext context) {
            if (item.action() != WorkItem.Action.DELETE) {
                listed.add(item.documentId());
                removalDue.remove(item.documentId());
            }
            switch (item.action()) {
                case UNCHANGED -> {
                    if (mode == Mode.INGEST && item.citation() != null && item.citation().folderIds() != null) {
                        stateStore.lookup(sourceKey, item.documentId()).ifPresent(known -> recordFolderChain(known, item));
                    }
                    onUnchanged(item.documentId());
                }
                case DELETE -> {
                    // Queued like any other change while listing, so a deletion the feed
                    // reported survives a crash before the drain reaches it.
                    if (!enqueue(item)) {
                        onDeleted(item);
                    }
                }
                case UPSERT -> upsert(item, connector, context);
            }
        }

        private void upsert(WorkItem item, SourceConnector connector, SourceContext context) {
            currentFolderIds = item.citation() == null ? null : item.citation().folderIds();
            try {
                upsertDocument(item, connector, context);
            } finally {
                currentFolderIds = null;
            }
        }

        private void upsertDocument(WorkItem item, SourceConnector connector, SourceContext context) {
            SourceDocument document = item.prefetched();
            prefetchedItem = document != null;
            if (prefetchedItem) {
                // Read just now, so a removal still queued for it is out of date.
                withdrawDeletion(item);
            }
            if (document == null) {
                // Asked before the content is fetched: an unchanged document needs
                // neither the download nor the extraction — unless it was renamed and
                // its chunks cannot be given the new citation in place, in which case it
                // is fetched and embedded again.
                Optional<DocumentState> unchanged = item.versionToken() == null
                        ? Optional.empty()
                        : unchangedVersion(item.documentId(), versionKey(item));
                if (unchanged.isPresent()) {
                    CitationCheck citation = item.citation() == null
                            ? CitationCheck.CURRENT
                            : refreshCitation(unchanged.get(), item.citation().title(), item.citation().url());
                    if (citation == CitationCheck.PENDING) {
                        seen++;
                        onCitationPending(item.documentId());
                        return;
                    }
                    if (citation != CitationCheck.REEMBED) {
                        recordFolderChain(unchanged.get(), item);
                        onUnchanged(item.documentId());
                        return;
                    }
                }
                if (withdrawListedMedia(item)) {
                    return;
                }
                if (sizeRefusal != null) {
                    // Live, so a deletion still queued is out of date; the new version waits
                    // for a run that may embed, and the held cursor lists it again then.
                    withdrawDeletion(item);
                    deferForCost(item.documentId(), stateStore.lookup(sourceKey, item.documentId()).isPresent(), REFUSED_SIZE);
                    return;
                }
                // Changed, or new: queued rather than fetched here, so the listing stays
                // a listing — cheap, complete, and not stopped by an embedding
                // provider's throttle. The drain fetches it under a claim.
                if (enqueue(item)) {
                    return;
                }
                // Processed here, so nothing queued replaces a deletion the document may
                // still have: it is live, and the deletion is withdrawn before the drain.
                // Withdrawn before the fetch, so that a fetch that fails to answer cannot let
                // the drain remove a file discovery has just reported; put back below when the
                // fetch says the file is not there.
                boolean withdrawn = withdrawDeletion(item);
                // After the unchanged check, not before it: a document that has not
                // changed needs no provider call, so it is unchanged, not throttled. One
                // that has changed is not fetched once the provider has said no: asking
                // again would only hear the same answer.
                if (providerUnavailable() && leaveForLater(item.documentId(),
                        mode == Mode.INGEST && stateStore.lookup(sourceKey, item.documentId()).isPresent())) {
                    return;
                }
                if (throttledFetch != null) {
                    // A connector that checks isCancelled only between pages still hands
                    // over the rest of its page: none of it is fetched, and the cursor
                    // stays before it.
                    unsettled++;
                    return;
                }
                try {
                    document = connector.fetch(item, context);
                } catch (SourceException e) {
                    if (withdrawn && notFound(e)) {
                        // Deleted, or no longer readable: the deletion queued before is right
                        // after all, and the drain of this run applies it.
                        restoreDeletion(item);
                    }
                    if (e.error() instanceof SourceError.NotFound) {
                        // Gone between discovery and fetch. Not an error and not a miss:
                        // the next run will see it gone and reconcile it properly.
                        workOutcome = WorkOutcome.DONE_OUTCOME;
                        return;
                    }
                    onFailure(item.documentId(), e.error());
                    // Listing only: a document fetched where it was found (a preview, or an
                    // item that could not be queued) stops the run and holds the cursor
                    // before it. In the drain, onFailure has deferred the row to the time
                    // the source asked for, and the drain stops on that.
                    if (!draining && e.error() instanceof SourceError.Throttled throttled && throttledFetch == null) {
                        throttledFetch = throttled;
                    }
                    return;
                } catch (ExtractionBusyException e) {
                    notRead(item.documentId(), e);
                    return;
                }
                if (!item.documentId().equals(document.documentId())) {
                    throw new IllegalStateException("Source type '" + connector.type() + "' fetched document '"
                            + document.documentId() + "' for work item '" + item.documentId() + "'");
                }
            }
            Object folders = document.metadata() == null
                    ? null
                    : document.metadata().get(SourceMetadataKeys.FOLDER_IDS);
            if (folders != null) {
                currentFolderIds = folders.toString();
            }
            switch (document.content()) {
                case Content.HtmlPage page -> onPage(document, page);
                case Content.FileBytes file -> onFile(document, file);
                case Content.Text text -> {
                    boolean forget = document.overLimit() && (queuedForMedia || !item.hints().containsKey(WorkItem.HINT_MEDIA));
                    relistIfRemovalFails = forget;
                    onText(document, text);
                    if (forget) {
                        // Over a limit lowered since it was queued. An image queued only to have
                        // its vectors removed is done instead.
                        forgetWork();
                    }
                }
            }
        }

        /** What the work table compares: see {@link WorkPayloads#storedToken}. */
        private String queueToken(WorkItem item) {
            if (item.action() == WorkItem.Action.DELETE) {
                return IngestionWorkQueue.DELETE_TOKEN;
            }
            return WorkPayloads.storedToken(item, versionKey(item), GoogleDriveSourceConnector.HINT_VERSION,
                    source.settings().maxSegmentsPerRunOrDefault());
        }

        /**
         * Queues a listed document in the work table instead of fetching it now.
         *
         * <p>
         * Only while listing a source for real: never in a preview (which writes
         * nothing), never in the drain (which is processing this very row), and never
         * for an item that carries its content already — a crawled page, which cannot
         * be fetched again later.
         *
         * @return whether the item was queued; false leaves it to be processed here, as
         *         before the work table
         */
        private boolean enqueue(WorkItem item) {
            if (mode != Mode.INGEST || draining || !queueWork) {
                return false;
            }
            String payload = WorkPayloads.encode(item);
            if (payload == null) {
                return false;
            }
            // Listed again after its deletion: this version is the one to index.
            if (item.action() == WorkItem.Action.DELETE) {
                notWithdrawn.remove(item.documentId());
            } else {
                forgetOwed(item.documentId());
            }
            pendingWork.add(new WorkRequest(item.documentId(), queueToken(item), payload,
                    item.citation() == null ? null : item.citation().folderIds()));
            if (item.action() == WorkItem.Action.DELETE) {
                bufferedDeletes.add(item.documentId());
            } else {
                bufferedDeletes.remove(item.documentId());
            }
            if (pendingWork.size() >= IngestionWorkQueue.MAX_ENQUEUE_BATCH) {
                flushQueue();
            }
            return true;
        }

        /**
         * See {@link IngestionWorkQueue#cancelQueuedDeletion}.
         *
         * @return whether there was a deletion, queued or still buffered, to withdraw
         */
        private boolean withdrawDeletion(WorkItem item) {
            if (mode != Mode.INGEST || draining) {
                return false;
            }
            String documentId = item.documentId();
            // Still held from the drain: what is queued is older than what is processed
            // here.
            settleOwed(List.of(documentId));
            boolean buffered = bufferedDeletes.remove(documentId);
            if (buffered) {
                pendingWork.removeIf(request -> request.documentId().equals(documentId)
                        && IngestionWorkQueue.DELETE_TOKEN.equals(request.versionToken()));
            }
            if (stateStore.cancelQueuedDeletion(sourceKey, documentId, runId)) {
                // The deletion may have rewritten the row's folder chain.
                stateStore.lookup(sourceKey, documentId).ifPresent(known -> recordFolderChain(known, item));
                return true;
            }
            return buffered;
        }

        /** Queues a withdrawn deletion again, written at once. */
        private void restoreDeletion(WorkItem item) {
            WorkItem deletion = new WorkItem(item.documentId(), null, WorkItem.Action.DELETE, item.partitionId(), Map.of(),
                    null);
            if (enqueue(deletion)) {
                flushQueue();
            } else {
                onDeleted(deletion);
            }
        }

        /**
         * Whether a fetch says the file is not there: the source's own not-found,
         * directly or behind a connector that reports it as a failure to look (Google
         * Drive, whose 404 also means "no longer readable by this account"). A refused
         * credential says nothing about the file.
         */
        private boolean notFound(SourceException failure) {
            return failure.error() instanceof SourceError.NotFound
                    || failure.getCause() instanceof SourceException cause && cause.error() instanceof SourceError.NotFound;
        }

        /**
         * Writes what the listing queued so far, a page of at most
         * {@link IngestionWorkQueue#MAX_ENQUEUE_BATCH} documents per call. Called when
         * the buffer is full and once the listing ends, before the reconciliation reads
         * the run stamps it writes.
         */
        void flushQueue() {
            if (pendingWork.isEmpty()) {
                return;
            }
            List<WorkRequest> page = new ArrayList<>(pendingWork);
            pendingWork.clear();
            bufferedDeletes.clear();
            try {
                List<EnqueueOutcome> outcomes = stateStore.enqueueWork(sourceKey, runId, page, clock.get());
                List<String> accepted = new ArrayList<>();
                for (int i = 0; i < page.size(); i++) {
                    if (outcomes.get(i) != EnqueueOutcome.FENCED) {
                        queued++;
                        accepted.add(page.get(i).documentId());
                    } else {
                        fencedWork = true;
                    }
                }
                settleOwed(accepted);
            } catch (RuntimeException e) {
                // The page is not one transaction: rows already re-armed stay due. Wake the
                // drain before failing the run, or a source without a cron leaves them
                // waiting for a manual run. A drain that finds nothing queued ends at once.
                // Not when the page carries a deletion: one that did not land leaves the
                // upsert it was to replace, and a continuation, which lists nothing, would
                // index the deleted document. Recorded as owed, it is queued again by the
                // next run, listing or not; else the next listing has to replay it.
                // Only what the page ends on: a deletion a later request of it replaced is
                // out of date.
                Map<String, String> last = new LinkedHashMap<>();
                page.forEach(request -> last.put(request.documentId(), request.versionToken()));
                List<String> deleted = last.entrySet().stream()
                        .filter(entry -> IngestionWorkQueue.DELETE_TOKEN.equals(entry.getValue()))
                        .map(Map.Entry::getKey).toList();
                if (!oweDocuments(deleted)) {
                    disarmContinuation();
                } else {
                    armSafetyNet();
                }
                throw e;
            }
            if (queued > 0) {
                // At the first page queued, not only at the drain's first claim: should
                // the node die while it is still listing, this wakes the drain once the
                // dead run has been reaped. The end of the run re-arms or withdraws it.
                armSafetyNet();
            }
            reportProgress(false);
        }

        private void armSafetyNet() {
            if (!safetyNetArmed && continuations != null && mayContinue()) {
                safetyNetArmed = true;
                continuations.arm(ragConfigId, source.effectiveId(),
                        clock.get().plus(staleRunThreshold(source)).plus(CONTINUATION_DELAY));
            }
        }

        /**
         * Keeps the folder chain on an unchanged document's row current, so a folder
         * that later leaves the scope finds it. Written only when it differs — once per
         * document on the first listing that records chains, then on moves.
         */
        private void recordFolderChain(DocumentState known, WorkItem item) {
            String chain = item.citation() == null ? null : item.citation().folderIds();
            if (mode != Mode.INGEST || chain == null || chain.equals(known.folderChain())) {
                return;
            }
            stateStore.recordFolderChain(sourceKey, item.documentId(), runId, chain);
        }

        /**
         * Whether a version token the source reported matches what was embedded — known
         * without the content, so the document is neither fetched nor parsed.
         */
        private Optional<DocumentState> unchangedVersion(String documentId, String versionToken) {
            if (reembedAll) {
                return Optional.empty();
            }
            // A pending citation is never unchanged: no chunk carries the pending mark,
            // so the update may have landed — whether or not the source still reports a
            // citation, the document is fetched and embedded again, as knownVersion says.
            return stateStore.lookup(sourceKey, documentId)
                    // A queued deletion, persisted or still buffered, is not unchanged: the file
                    // came back, and its row must get ingest work that replaces the deletion
                    // before the drain reaches it.
                    .filter(known -> !known.tombstoned() && !known.deletionPending()
                            && !bufferedDeletes.contains(documentId)
                            && !known.hasChanged(versionToken) && !CITATION_PENDING.equals(known.citationHash()));
        }

        /**
         * Brings the citation of an unchanged document up to date.
         *
         * <p>
         * A document renamed at its source keeps its bytes — the same checksum for a
         * Drive file, the same export for a Google Doc — so its change key does not
         * move and it is not embedded again. Its chunks used to keep the old title and
         * link as their citation for good. The title and URL the chunks carry are
         * fingerprinted in the document's state; when what the source reports now
         * differs, the chunks' metadata is rewritten in place, vectors untouched, on a
         * store that can ({@link SegmentMetadataUpdates}). On one that cannot, the
         * document is embedded again — the same cost as a content change, once — but
         * only for a connector whose citation is the source's own record of the
         * document ({@link SourceConnector#reportsCitationAtDiscovery}). A crawled
         * page's title and final URL can vary between fetches of the same content, and
         * re-embedding on each variation would embed it on every run, so such a page
         * keeps the citation it was embedded with until its content changes.
         *
         * <p>
         * A row with no fingerprint, which is every row written before it was recorded,
         * adopts the current one: treating it as a change would rewrite, or on most
         * stores re-embed, every document of every source on the first run after an
         * upgrade.
         *
         * <p>
         * A preview writes nothing, but reports what a run would do: a changed citation
         * on a store that cannot update metadata in place is a re-embedding, and is
         * counted as one. It asks the factory rather than taking the write store, which
         * for an in-memory knowledge base would create or replace it. A store that
         * implements the interface and then refuses the update is only found out by
         * trying, so a preview counts that document as unchanged.
         *
         * @return whether the document can be treated as unchanged
         *         ({@link CitationCheck#CURRENT}, {@link CitationCheck#UPDATED}), is
         *         left {@link CitationCheck#PENDING} because the refresh did not land
         *         (reported as a failure, retried next run), or has to be embedded
         *         again
         */
        private CitationCheck refreshCitation(DocumentState known, String title, String url) {
            String chunkTitle = cap(title, MAX_TITLE_LENGTH);
            String current = ContentHashes.citation(chunkTitle, url, currentFolderIds);
            if (current.equals(known.citationHash())) {
                return CitationCheck.CURRENT;
            }
            String documentId = known.documentId();
            if (known.citationHash() == null) {
                if (mode == Mode.INGEST) {
                    try {
                        stateStore.recordCitation(sourceKey, documentId, runId, current);
                    } catch (RuntimeException e) {
                        // The row keeps no fingerprint and the next run records it; a failed
                        // write must not end the discovery of the rest of the run.
                        LOGGER.warnf(e, "Could not record the citation of document '%s' of source '%s'",
                                LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
                    }
                }
                return CitationCheck.CURRENT;
            }
            if (mode != Mode.INGEST) {
                if (CITATION_PENDING.equals(known.citationHash())) {
                    // No chunk carries the pending mark, so a run finds nothing to update
                    // in place and embeds the document again, whatever the store.
                    return CitationCheck.REEMBED;
                }
                return previewUpdatesMetadataInPlace() || !reembedsForCitation()
                        ? CitationCheck.CURRENT
                        : CitationCheck.REEMBED;
            }
            if (!(store() instanceof SegmentMetadataUpdates updates)) {
                if (!reembedsForCitation() && !CITATION_PENDING.equals(known.citationHash())) {
                    // A fetched citation keeps the one the chunks were embedded with. A
                    // pending row vouches for nothing and is embedded again below.
                    return CitationCheck.CURRENT;
                }
                if (currentFolderIds != null
                        && ContentHashes.citation(chunkTitle, url).equals(known.citationHash())) {
                    // Only the folder chain is new — chunks written before chains were
                    // recorded. A store that cannot rewrite metadata would re-embed the
                    // whole source for it; the chunks stay without a chain instead, which
                    // retrieval keeps until the next complete listing decides.
                    return CitationCheck.CURRENT;
                }
                // The document is embedded again, and its row keeps the old fingerprint
                // until that is recorded. A state write failing after the chunks were
                // replaced would leave the row vouching for the old title: renamed back,
                // it would match and the chunks keep the new one. Pending, it matches
                // nothing and the next run embeds afresh.
                if (!stillOwnsRun(true)) {
                    return CitationCheck.PENDING;
                }
                try {
                    stateStore.recordCitation(sourceKey, documentId, runId, CITATION_PENDING);
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Could not prepare the re-embedding of document '%s' of source '%s'; it keeps "
                            + "its previous title until the next run", LogSanitizer.sanitize(documentId),
                            LogSanitizer.sanitize(source.getName()));
                    return CitationCheck.PENDING;
                }
                return CitationCheck.REEMBED;
            }
            if (!stillOwnsRun(true)) {
                // Nothing written for a source that is no longer this run's.
                return CitationCheck.PENDING;
            }
            Map<String, String> values = new HashMap<>();
            values.put(METADATA_TITLE, chunkTitle);
            values.put(METADATA_URL, url);
            values.put(METADATA_CITATION, current);
            // A null chain clears the stored one, as a move into a folder whose ancestors
            // cannot be read must not leave the old folder's chain on the chunks:
            // retrieval keeps chunks without a chain until a complete listing decides.
            values.put(SourceMetadataKeys.FOLDER_IDS, currentFolderIds);
            // The row's citation is marked pending before the chunks change, and given
            // the new fingerprint only once they carry it. Chunks rewritten and a state
            // write that then fails would otherwise leave the row vouching for the old
            // title: were the source to return to it, the row would match and the
            // chunks keep the new one for good. Pending, the row matches nothing, and
            // the next run embeds the document afresh. Only the citation is marked: the
            // content version is left alone, so a cleanup that invalidates the source's
            // content meanwhile (invalidateContent, which is not fenced) is not undone by
            // this run putting the old hash back.
            try {
                stateStore.recordCitation(sourceKey, documentId, runId, CITATION_PENDING);
            } catch (RuntimeException e) {
                // Nothing changed yet: the next run tries again.
                LOGGER.warnf(e, "Could not prepare the citation update of document '%s' of source '%s'; it keeps "
                        + "its previous title until the next run", LogSanitizer.sanitize(documentId),
                        LogSanitizer.sanitize(source.getName()));
                return CitationCheck.PENDING;
            }
            int updated;
            try {
                // Conditional on the fingerprint this run read: the ownership check above
                // and this write are not atomic, so a run superseded in between finds
                // nothing to change while the chunks carry a newer run's other title.
                updated = updates.updateMetadata(Map.of(METADATA_SOURCE_KEY, sourceKey, METADATA_DOCUMENT_ID,
                        documentId, METADATA_CITATION, known.citationHash()), values);
            } catch (UnsupportedFeatureException e) {
                if (!reembedsForCitation() && !CITATION_PENDING.equals(known.citationHash())) {
                    // Nothing changed: the chunks keep the citation they were embedded
                    // with. Restored, the row is back to vouching for it. A restore that
                    // threw may or may not have landed, so the row is either pending or
                    // on the old fingerprint: nothing is embedded in this run, which
                    // keeps both true of the chunks, and the next run decides again.
                    // Embedding now could leave the old fingerprint over chunks with the
                    // new title, if the restore did land and the later state write failed.
                    return restoreCitation(documentId, known.citationHash()) ? CitationCheck.CURRENT : CitationCheck.PENDING;
                }
                // The row stays pending: the re-embedding records the new fingerprint, and
                // a failed write there leaves nothing that matches the old title.
                return CitationCheck.REEMBED;
            } catch (RuntimeException e) {
                // An exception does not say the chunks are unchanged: the update can be
                // applied and its acknowledgement lost. So the row stays pending and the
                // next run embeds the document again, rather than trust the old
                // fingerprint for chunks that may already carry the new title.
                LOGGER.warnf(e, "Could not confirm the citation update of document '%s' of source '%s'; it is "
                        + "embedded again on the next run", LogSanitizer.sanitize(documentId),
                        LogSanitizer.sanitize(source.getName()));
                return CitationCheck.PENDING;
            }
            if (updated == 0) {
                // No chunk carries the fingerprint read: they predate it, or another run
                // re-cited or replaced them meanwhile. Embedding again is correct for the
                // first and, for the second, fenced like every write of a run that no
                // longer owns its source.
                // The row stays pending, for the reason above.
                return CitationCheck.REEMBED;
            }
            // A failure here leaves the row pending: the next run embeds again. It must
            // not leave discovery, which would stop the rest of the run.
            try {
                stateStore.recordCitation(sourceKey, documentId, runId, current);
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not record the updated citation of document '%s' of source '%s'; it is "
                        + "embedded again on the next run", LogSanitizer.sanitize(documentId),
                        LogSanitizer.sanitize(source.getName()));
                return CitationCheck.PENDING;
            }
            LOGGER.debugf("Updated the citation of %d chunk(s) of document '%s' of source '%s' without embedding",
                    updated, LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
            return CitationCheck.UPDATED;
        }

        /**
         * Whether a changed citation of an unchanged document is worth embedding it
         * again for, on a store that cannot rewrite metadata in place. See
         * {@link SourceConnector#reportsCitationAtDiscovery}. Asked once per run.
         */
        private boolean reembedsForCitation() {
            if (reembedsForCitation == null) {
                try {
                    reembedsForCitation = connectors.forType(source.getType()).reportsCitationAtDiscovery();
                } catch (IllegalArgumentException e) {
                    // No connector to ask: the citation is re-embedded, as it always was.
                    reembedsForCitation = true;
                }
            }
            return reembedsForCitation;
        }

        /**
         * Puts back the fingerprint a row carried before it was marked pending for an
         * update the store then refused.
         *
         * @return whether the row vouches for its chunks' citation again
         */
        private boolean restoreCitation(String documentId, String citationHash) {
            try {
                stateStore.recordCitation(sourceKey, documentId, runId, citationHash);
                return true;
            } catch (RuntimeException e) {
                // Whether the write landed is unknown; the caller embeds nothing this run.
                LOGGER.warnf(e, "Could not restore the citation of document '%s' of source '%s'; it is looked at "
                        + "again on the next run", LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
                return false;
            }
        }

        /**
         * For a preview: whether a run would rewrite a changed citation in place. Asked
         * once per run, of the factory, so no write store is taken.
         */
        private boolean previewUpdatesMetadataInPlace() {
            if (previewMetadataUpdates == null) {
                try {
                    previewMetadataUpdates = embeddingStoreFactory.updatesMetadataInPlace(knowledgeBase);
                } catch (RuntimeException e) {
                    // A store that cannot be reached must not fail a dry run over this
                    // detail: the rename is counted as unchanged, as it always was.
                    LOGGER.debugf("Preview of source '%s' could not tell whether its store updates metadata in "
                            + "place: %s", LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(e.getMessage()));
                    previewMetadataUpdates = true;
                }
            }
            return previewMetadataUpdates;
        }

        /**
         * A document the connector chose not to hand over. Not seen and not failed: it
         * was never this run's to ingest.
         */
        void onSkipped() {
            skipped++;
            reportProgress(false);
        }

        /**
         * A document whose citation refresh did not land: counted as a failure, so the
         * run does not end as clean, but seen, and retried by the next run (its row is
         * pending or still holds the old fingerprint).
         */
        private void onCitationPending(String documentId) {
            // In the drain the listing that queued the document may already have moved
            // the cursor past it, and a change feed reports the rename only once. So the
            // cursors are dropped for the next run to list in full — before the row is
            // settled, or a crash in between would leave neither — and the row is also
            // retried by the work table's backoff. A run that no longer owns the source
            // releases it. In discovery the cursor is held below and the next listing
            // queues the document again.
            if (!draining) {
                workOutcome = WorkOutcome.DONE_OUTCOME;
            } else {
                workOutcome = oweListing()
                        ? WorkOutcome.retry("the new title or link could not be stored")
                        : WorkOutcome.RELEASE;
            }
            failed++;
            inconclusive++;
            // Holds the cursor: a change feed reports the rename only once, and past
            // this checkpoint the next listing would not queue the document again.
            unsettled++;
            meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
            if (mode == Mode.INGEST) {
                stateStore.recordSeen(sourceKey, documentId, runId);
            }
            reportProgress(false);
        }

        /**
         * Drops the source's cursors, fenced on this run.
         *
         * @return false when the run no longer owns the source: the cursors are its
         *         successor's, and the work must stay queued
         */
        private boolean oweListing() {
            if (listingOwed) {
                return true;
            }
            if (!stateStore.clearCursorsOwnedBy(sourceKey, runId)) {
                return false;
            }
            listingOwed = true;
            cursorReset(CURSOR_RESET_DRAIN_FAILURE);
            return true;
        }

        void onUnchanged(String documentId) {
            workOutcome = WorkOutcome.DONE_OUTCOME;
            seen++;
            unchanged++;
            if (mode == Mode.INGEST) {
                stateStore.recordSeen(sourceKey, documentId, runId);
            }
            reportProgress(false);
        }

        /**
         * A failure the connector met and moved past.
         *
         * @param documentId
         *            null when it concerns the source as a whole, which says nothing
         *            about any document's content
         */
        void onFailure(String documentId, SourceError error) {
            if (error instanceof SourceError.BudgetSpent spent) {
                // The source's own budget for its API (Drive's daily units), not a fault of
                // the document or the source: never a failure, in a listing or a drain.
                Instant now = clock.get();
                Instant resume = spent.retryAfter()
                        .filter(delay -> !delay.isNegative() && !delay.isZero())
                        .map(now::plus)
                        // The delay was measured a moment before `now`, so the sum lies just past
                        // the day's end; resumeDeferredWork looks for exactly the day's end.
                        .map(until -> until.truncatedTo(ChronoUnit.DAYS).isAfter(now) ? until.truncatedTo(ChronoUnit.DAYS) : until)
                        .orElse(IngestionBudgets.dayEnd(now));
                if (documentId != null) {
                    deferForCost(documentId, false, BUDGET_DRIVE, resume);
                } else {
                    stopForBudget(BUDGET_DRIVE, resume);
                }
                return;
            }
            if (draining && documentId != null && error.kind() == SourceError.Kind.THROTTLED) {
                deferSourceThrottled(documentId, error);
                return;
            }
            boolean contentUnknown = documentId == null || !error.isDefinitive();
            workOutcome = contentUnknown ? WorkOutcome.retry(error.reason()) : WorkOutcome.DONE_OUTCOME;
            failed++;
            reportProgress(false);
            meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
            if (contentUnknown) {
                inconclusive++;
                unsettled++;
            } else {
                definitive++;
            }

            if (mode != Mode.INGEST || documentId == null || !contentUnknown) {
                return;
            }
            // The server refused, failed, or asked us to come back later, so this run
            // learned nothing about whether the page still exists. Recording the run
            // against the document stops it counting as a miss: otherwise the same
            // tail pages of a rate-limited site are deleted after
            // tombstoneAfterMissedRuns runs, with every run reporting success.
            stateStore.recordUnreachable(sourceKey, documentId, runId);
        }

        /**
         * A queued document whose fetch the source's own API throttled — Google Drive's
         * quota, after its retries. Deferred, never failed: like an embedding
         * provider's throttle, it says nothing about the document. The drain stops,
         * because every next fetch would hear the same answer.
         */
        private void deferSourceThrottled(String documentId, SourceError error) {
            Instant until = clock.get().plus(error.retryAfter()
                    .filter(delay -> !delay.isNegative() && !delay.isZero())
                    .orElse(throttleCooldown));
            sourceThrottledUntil = until;
            if (resumeAfter == null || until.isAfter(resumeAfter)) {
                resumeAfter = until;
            }
            throttled++;
            inconclusive++;
            workOutcome = WorkOutcome.deferUntil(until);
            meterRegistry.counter("eddi.ingestion.throttled", metricTags).increment();
            LOGGER.infof("Source '%s' throttled a download (%s); the queued documents wait until %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(error.reason()), until);
            reportProgress(false);
        }

        /**
         * Keeps the drain away from a deleted document whose queued work could not be
         * withdrawn, and records the deletion as owed, which a later run applies before
         * it processes anything. Without that record a continuation, which lists
         * nothing, would index the document: the one armed is then withdrawn at once,
         * not at the end of a run that may fail first, and none is armed while a
         * document is held.
         */
        private void holdBack(String documentId) {
            notWithdrawn.add(documentId);
            removalDue.add(documentId);
            if (!oweDocuments(List.of(documentId))) {
                disarmContinuation();
            }
        }

        /** Whether a continuation could index no document this run holds back. */
        boolean mayContinue() {
            return owed.containsAll(notWithdrawn);
        }

        /** @return whether every deletion is on record */
        private boolean oweDocuments(List<String> documentIds) {
            if (documentIds.isEmpty()) {
                return true;
            }
            try {
                if (!stateStore.oweRemovals(sourceKey, runId, documentIds.stream().map(OwedRemoval::document).toList())) {
                    return false;
                }
                owed.addAll(documentIds);
                return true;
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not record %d deletion(s) of source '%s' as owed; the next listing has to report "
                        + "them again", documentIds.size(), LogSanitizer.sanitize(source.getName()));
                return false;
            }
        }

        /**
         * A held document was reported live: its deletion is out of date, on record
         * too. Dropped before the new version is queued, and a failure is thrown: left
         * on record, the next run would delete a document that is there.
         */
        private void forgetOwed(String documentId) {
            notWithdrawn.remove(documentId);
            settleOwed(List.of(documentId));
        }

        private void settleOwed(List<String> documentIds) {
            List<String> settled = documentIds.stream().filter(owed::contains).toList();
            if (!settled.isEmpty()) {
                stateStore.settleOwedRemovals(sourceKey, runId, settled.stream().map(OwedRemoval::document).toList());
                settled.forEach(owed::remove);
            }
        }

        /**
         * Finishes what earlier runs owe, before the listing and the drain of this one.
         * A document's deletion is queued, which replaces the older work it was to
         * withdraw; a listing that finds the document again replaces the deletion. A
         * run's chunks are removed by its id, which no other run writes. What fails
         * again stays owed.
         *
         * <p>
         * A read that fails is thrown: the run could otherwise index a deleted
         * document.
         */
        void applyOwedRemovals() {
            for (OwedRemoval removal : stateStore.owedRemovals(sourceKey)) {
                switch (removal.kind()) {
                    case DOCUMENT -> {
                        owed.add(removal.id());
                        if (queueRemoval(removal.id(), null)) {
                            settleOwed(List.of(removal.id()));
                        } else {
                            notWithdrawn.add(removal.id());
                            removalDue.add(removal.id());
                        }
                    }
                    case RUN -> removeRunChunks(removal);
                }
            }
        }

        private void removeRunChunks(OwedRemoval removal) {
            try {
                store().removeAll(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey)
                        .and(metadataKey(METADATA_RUN_ID).isEqualTo(removal.id())));
            } catch (UnsupportedFeatureException e) {
                replaceUnsupported = true;
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not remove what run %s left in source '%s'; it stays owed",
                        LogSanitizer.sanitize(removal.id()), LogSanitizer.sanitize(source.getName()));
                return;
            }
            stateStore.settleOwedRemovals(sourceKey, runId, List.of(removal));
        }

        /**
         * Queues the removal of a document whose chunks could not be removed. The work
         * table is the durable record: the deletion is retried with a backoff, by a
         * continuation when the source has no schedule, until it succeeds or a listing
         * finds the document again.
         *
         * @param withheld
         *            the modality the source no longer reads, when that is why: the
         *            deletion is dropped if it reads it again
         * @return whether it is queued
         */
        private boolean queueRemoval(String documentId, MediaModality withheld) {
            WorkItem deletion = new WorkItem(documentId, null, WorkItem.Action.DELETE, "",
                    withheld == null ? Map.of() : Map.of(WorkItem.HINT_MEDIA, withheld.id()), null);
            try {
                return stateStore.enqueueWork(sourceKey, runId,
                        new WorkRequest(documentId, IngestionWorkQueue.DELETE_TOKEN, WorkPayloads.encode(deletion)),
                        clock.get()) != EnqueueOutcome.FENCED;
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not queue the removal of document '%s' of source '%s'",
                        LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
                return false;
            }
        }

        /**
         * What becomes of the claimed row, if any, when its document's chunks could not
         * be removed: the queued deletion takes its place, or it is tried again.
         */
        private WorkOutcome afterFailedRemoval(String documentId, MediaModality withheld, RuntimeException failure) {
            // Owed before the deletion is queued: a process that stops in between lists
            // once too often, not never. A run that cannot owe it no longer owns the
            // source, and leaves the work as it is.
            if (draining && relistIfRemovalFails && !oweListing()) {
                return WorkOutcome.RELEASE;
            }
            return queueRemoval(documentId, withheld) ? WorkOutcome.RELEASE : WorkOutcome.retry(describe(failure));
        }

        /** {@link #removeDocumentChunks}, for this run. */
        boolean removeChunks(String documentId) {
            // Acquiring the store can wait, so it comes before the ownership check.
            EmbeddingStore<TextSegment> vectors = store();
            return removeDocumentChunks(vectors, sourceKey, documentId, runId, () -> stillOwnsRun(true));
        }

        /**
         * After a delete no run id could fence: should another run have taken over
         * while it was under way, its content is forgotten, so that whatever the delete
         * took from it is embedded again.
         */
        void forgetContentIfSuperseded() {
            if (!stillOwnsRun(true)) {
                stateStore.invalidateContent(sourceKey);
            }
        }

        /**
         * Withdraws the source's continuation, unless another run has taken the source
         * over. A continuation is named by knowledge base and source, not by run, so
         * ownership is read again right before: a worker that stalled would otherwise
         * cancel its successor's wake-up. A state store that cannot answer leaves the
         * run unsuperseded and the continuation is withdrawn, because indexing a
         * deleted document is worse than a missed wake-up.
         */
        private void disarmContinuation() {
            stillOwnsRun(true);
            if (!superseded && continuations != null) {
                continuations.disarm(ragConfigId, source.effectiveId());
                safetyNetArmed = false;
            }
        }

        /**
         * Tries again to withdraw the queued work of the documents the listing reported
         * deleted: before the drain could index them, and after it, so that one stuck
         * withdrawal does not cost the rest of the queue its continuation. The cursor
         * stays held either way, so the deletions are replayed.
         *
         * <p>
         * A document whose chunks are not removed yet has its deletion queued in place
         * of the withdrawn work. Unless that succeeds the deletion stays owed.
         */
        void retryWithdrawals() {
            notWithdrawn.removeIf(documentId -> {
                try {
                    Optional<DocumentState> row = stateStore.lookup(sourceKey, documentId);
                    if (!row.map(DocumentState::deletionPending).orElse(false)) {
                        stateStore.cancelWork(sourceKey, documentId, runId);
                        if (removalDue.contains(documentId) && !row.map(DocumentState::tombstoned).orElse(false)
                                && !queueRemoval(documentId, null)) {
                            return false;
                        }
                    }
                    settleOwed(List.of(documentId));
                    return true;
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Could not withdraw the queued work of deleted document '%s' of source '%s'; it is "
                            + "not processed until its deletion is applied",
                            LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
                    return false;
                }
            });
        }

        /**
         * The source's own API throttled discovery itself — Google Drive's change feed.
         * Not a failure of any document: the run ends throttled with the provider's
         * resume time, and the drain waits for it like every download would.
         */
        void onSourceThrottled(SourceError error) {
            if (error instanceof SourceError.BudgetSpent) {
                // Of kind THROTTLED, so a connector reports it as a throttle; it is the
                // source's own budget, and the run stops as a budget stop.
                onFailure(null, error);
                return;
            }
            Instant until = clock.get().plus(error.retryAfter()
                    .filter(delay -> !delay.isNegative() && !delay.isZero())
                    .orElse(throttleCooldown));
            sourceThrottledUntil = until;
            if (resumeAfter == null || until.isAfter(resumeAfter)) {
                resumeAfter = until;
            }
            meterRegistry.counter("eddi.ingestion.throttled", metricTags).increment();
            LOGGER.infof("Source '%s' throttled its discovery (%s); it resumes after %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(error.reason()), until);
            reportProgress(false);
        }

        /**
         * A document a change feed reports deleted: its chunks go now, without waiting
         * for missed runs. Vectors first, tombstone afterwards, as in
         * {@link #reconcileDeletions}.
         */
        void onDeleted(WorkItem item) {
            if (mode != Mode.INGEST) {
                return;
            }
            String documentId = item.documentId();
            String withdrawnModality = item.hints().get(WorkItem.HINT_MEDIA);
            if (withdrawnModality != null
                    && mediaModalities().stream().anyMatch(read -> read.id().equals(withdrawnModality))) {
                // Queued while media was off, and it is on again: the file is still at the
                // source and what it has indexed is wanted. The cursor may still say that
                // the listing for media off is done, and then switching it off again would
                // read only the feed and leave the file searchable: so the next run lists in
                // full. A run that no longer owns the source leaves the work queued.
                workOutcome = oweListing() ? WorkOutcome.DONE_OUTCOME : WorkOutcome.RELEASE;
                return;
            }
            if (!stillOwnsRun(true)) {
                // The deletion was not applied, and a change feed reports it only once:
                // the cursor must stay before it.
                unsettled++;
                return;
            }
            // An upsert listed before the deletion, still in the buffer or already
            // queued, must not run after it: the drain would fetch and index the
            // document again once the cursor has passed its deletion. Withdrawn before
            // the vectors go. A failure holds the cursor, so the next listing replays the
            // page, deletion included, and withdraws the work then; until then the
            // drain leaves the document alone. The chunks still go now rather than staying
            // retrievable until that listing, unless the row cannot be cleared (below).
            pendingWork.removeIf(request -> request.documentId().equals(documentId));
            // In the drain the row being processed is the deletion itself, queued in
            // place of any upsert, and this run holds its claim: nothing to withdraw.
            boolean withdrawn = true;
            try {
                if (!draining) {
                    stateStore.cancelWork(sourceKey, documentId, runId);
                }
            } catch (RuntimeException e) {
                withdrawn = false;
                holdBack(documentId);
                failed++;
                inconclusive++;
                unsettled++;
                meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
                LOGGER.warnf(e, "Could not withdraw the queued work of deleted document '%s' of source '%s'; the "
                        + "next listing replays the deletion",
                        LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
            }
            // Cleared before the removal, as in reconcileDeletions: should the tombstone
            // write fail after it, a hash left on the live row would vouch for vectors that
            // are gone, and the document restored unchanged would never be embedded again.
            DocumentState cleared = null;
            try {
                var existing = stateStore.lookup(sourceKey, documentId);
                if (existing.isPresent() && !existing.get().tombstoned()) {
                    stateStore.recordContentVersion(sourceKey, documentId, runId, null, null, null);
                    cleared = existing.get();
                }
            } catch (RuntimeException e) {
                // A state-store outage is not the document's fault: in the drain it is left
                // to processClaim, which releases the claim without charging an attempt.
                if (draining && e instanceof IngestionStateStoreException) {
                    throw e;
                }
                // Queued, the deletion is tried again after a backoff.
                workOutcome = WorkOutcome.retry(describe(e));
                if (withdrawn) {
                    // Counted once: a failed withdrawal already held the cursor.
                    failed++;
                    inconclusive++;
                    unsettled++;
                    meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
                }
                LOGGER.warnf(e, "Could not clear the content version of deleted document '%s' of source '%s'; its chunks "
                        + "stay live and the next listing replays the deletion",
                        LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
                return;
            }
            try {
                if (!removeChunks(documentId)) {
                    if (cleared != null) {
                        restoreContentVersion(documentId, cleared);
                    }
                    unsettled++;
                    return;
                }
            } catch (UnsupportedFeatureException e) {
                // Nothing was removed: the row goes back to describing the chunks that stay.
                replaceUnsupported = true;
                if (cleared != null) {
                    restoreContentVersion(documentId, cleared);
                }
                if (withdrawnModality != null) {
                    // Withdrawn, not deleted at the source: its entries stay retrievable, so
                    // the row stays too, as onMediaOff does for an upload.
                    workOutcome = WorkOutcome.DONE_OUTCOME;
                    return;
                }
            } catch (SecretResolver.SecretNotGrantedException e) {
                // Refused before any delete was sent: the chunks are still there.
                if (cleared != null) {
                    restoreContentVersion(documentId, cleared);
                }
                if (withdrawn) {
                    recordGrantRefusal(e);
                } else {
                    // The failed withdrawal already counted this document.
                    stopForGrantRefusal(e);
                }
                return;
            } catch (RuntimeException e) {
                if (withdrawn) {
                    // Counted once: a failed withdrawal already held the cursor.
                    failed++;
                    inconclusive++;
                    unsettled++;
                    meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
                }
                LOGGER.warnf(e, "Could not remove the chunks of deleted document '%s' of source '%s'; they stay live",
                        LogSanitizer.sanitize(documentId), LogSanitizer.sanitize(source.getName()));
                // Queued, the deletion is tried again after a backoff; never dropped.
                workOutcome = WorkOutcome.retry(describe(e));
                if (!draining) {
                    // Applied where it was found, so nothing is queued yet. It also replaces
                    // older work that could not be withdrawn.
                    queueRemoval(documentId, null);
                }
                return;
            }
            stateStore.markTombstoned(sourceKey, runId, List.of(documentId));
            workOutcome = WorkOutcome.DONE_OUTCOME;
            tombstoned++;
            reportProgress(false);
        }

        private void onPage(SourceDocument document, Content.HtmlPage page) {
            seen++;
            try {
                // Off unless the source asks: a page hides accordions and tabs that script
                // reveals, which a knowledge base wants — see IngestionSettings.
                Duration limit = extractionLimits().maxDuration();
                String markdown = offCarrier(() -> {
                    ExtractionBudget budget = ExtractionBudget.after(limit, "page");
                    String html = source.settings().visibleTextOnlyOrDefault(false)
                            ? HtmlDocumentExtractor.withoutHiddenElements(page.html(), budget)
                            : page.html();
                    return converter.convert(html, document.citationUrl(), source.settings().maxContentLengthOrDefault(), budget);
                }, limit);
                logIfTruncated(document);
                acceptDocument(document, markdown);
            } catch (ExtractionBusyException e) {
                notRead(document.documentId(), e);
            } catch (RuntimeException e) {
                recordDocumentFailure(document.documentId(), e);
            }
        }

        /**
         * A stored file: its text is extracted here, and a file that yields none is a
         * definitive failure rather than a skipped page.
         */
        private void onFile(SourceDocument document, Content.FileBytes file) {
            MediaModality modality = MediaTypes.modalityOf(file.mimeType());
            if (modality != null) {
                onMedia(document, file, modality);
                return;
            }
            ExtractionLimits limits = extractionLimits();
            try {
                String markdown = extractors.extract(file.bytes(), file.mimeType(), limits, threadWait(), this::stillWanted);
                if (markdown.isBlank()) {
                    // A scan with no text layer, or a document with nothing in it. The file
                    // is the whole of this source's evidence, so this is a definitive
                    // answer, not a page that failed to load.
                    onUnreadable(document, DocumentExtractors.emptyDocumentReason(file.mimeType()));
                    return;
                }
                if (markdown.length() >= limits.maxCharacters()) {
                    // Said once per file rather than silently embedding the first third
                    // of a manual as if it were the whole thing.
                    LOGGER.infof("File '%s' of source '%s' was truncated at %d characters (maxContentLength)",
                            LogSanitizer.sanitize(document.displayName()), LogSanitizer.sanitize(source.getName()),
                            limits.maxCharacters());
                }
                logIfTruncated(document);
                seen++;
                try {
                    acceptDocument(document, markdown);
                } catch (RuntimeException e) {
                    recordDocumentFailure(document.documentId(), e);
                }
            } catch (UnreadableDocumentException e) {
                onUnreadable(document, describe(e));
            } catch (ExtractionBusyException e) {
                notRead(document.documentId(), e);
            }
        }

        /**
         * Runs the parsing of one document on the extraction threads. This run is on a
         * virtual thread, and so are chat turns: parsing here would keep a carrier
         * until it is done, and a few slow files would take them all.
         */
        private <T> T offCarrier(Supplier<T> work, Duration limit) {
            return ExtractionPool.shared().run(work, limit, threadWait(), this::stillWanted);
        }

        /** How long to wait for an extraction thread: what is left of the run. */
        private Duration threadWait() {
            if (deadline == null) {
                return EXTRACTION_WAIT;
            }
            Duration left = Duration.between(clock.get(), deadline);
            return left.isNegative() ? Duration.ZERO : left;
        }

        /**
         * Whether the run would still use a file that is being read: its time is not
         * up, and its source has not been purged, removed or taken over.
         */
        private boolean stillWanted() {
            return (deadline == null || clock.get().isBefore(deadline)) && stillOwnsRun(false);
        }

        /**
         * Not read to its end, which says nothing about the file: the next run does.
         */
        private void notRead(String documentId, ExtractionBusyException e) {
            LOGGER.infof("Document '%s' of source '%s' was left for the next run: %s", LogSanitizer.sanitize(documentId),
                    LogSanitizer.sanitize(source.getName()), e.getMessage());
            ownershipUnverified(documentId, mode == Mode.INGEST && stateStore.lookup(sourceKey, documentId).isPresent());
        }

        private void onText(SourceDocument document, Content.Text text) {
            seen++;
            try {
                logIfTruncated(document);
                acceptDocument(document, text.text());
            } catch (RuntimeException e) {
                recordDocumentFailure(document.documentId(), e);
            }
        }

        private void logIfTruncated(SourceDocument document) {
            if (document.truncated()) {
                // The body hit its size cap, so this document is incomplete. Said
                // once per page rather than silently embedding a fragment as if it
                // were the whole thing.
                LOGGER.infof("Document '%s' of source '%s' was truncated at the page size cap",
                        LogSanitizer.sanitize(document.documentId()), LogSanitizer.sanitize(source.getName()));
            }
        }

        private ExtractionLimits extractionLimits() {
            if (extractionLimits == null) {
                // At most half the run, so that a run which starts with a slow file reaches a
                // verdict on it: one cut off by the run's own end is only tried again.
                Duration half = Duration.ofMinutes(source.settings().timeBudgetMinutesOrDefault()).dividedBy(2);
                ExtractionLimits defaults = ExtractionLimits.defaults();
                extractionLimits = defaults
                        .withMaxDuration(half.compareTo(defaults.maxDuration()) < 0 ? half : defaults.maxDuration())
                        .withMaxCharacters(source.settings().maxContentLengthOrDefault())
                        .withVisibleTextOnly(source.settings().visibleTextOnlyOrDefault(source.isUpload()));
            }
            return extractionLimits;
        }

        /**
         * Hands a document's text to the shared path.
         *
         * <p>
         * The change key is the source's version token when it supplied one — for a
         * file, the hash of the bytes rather than of the extracted text, because the
         * text is re-derived on every run and an extractor improving its output would
         * otherwise re-embed every file in the knowledge base. Otherwise it is the hash
         * of the text.
         */
        private void acceptDocument(SourceDocument document, String markdown) {
            if (document.truncated() && markdown.isBlank()) {
                // Cut at the page size cap with nothing visible before the cut: the text
                // may lie past it, so this is not evidence the page is all hidden. Skipped
                // without withdrawing its earlier chunks; reconciliation's grace period
                // applies, as for any page that converts to nothing.
                skipped++;
                reportProgress(false);
                return;
            }
            String changeKey = document.versionToken() != null
                    ? document.versionToken()
                    : ContentHashes.sha256(markdown);
            SourceDocument.ResponseValidators validators = document.validators();
            acceptDocument(document.documentId(), document.citationUrl(), document.title(),
                    new TextBody(document.documentId(), document.citationUrl(), document.title(), markdown), changeKey,
                    validators == null ? null : validators.etag(),
                    validators == null ? null : validators.lastModified(),
                    validators != null);
        }

        /**
         * A stored file that yields no text — it cannot be read, or it has none.
         *
         * <p>
         * Unlike a crawl error, this is definitive: the stored file is all there is,
         * and it has just been read. If it replaced a file that had been indexed, the
         * old version's chunks are removed now. They used to be kept — the error was
         * recorded as "could not look" — so re-uploading a document as a broken or
         * scanned copy left the previous text answering questions indefinitely while
         * the file list showed only the new one.
         */
        private void onUnreadable(SourceDocument document, String reason) {
            String documentId = document.documentId();
            // A verdict about the file, not a failure to look: retrying the same bytes
            // reads them the same way. A new version re-queues it.
            workOutcome = WorkOutcome.DONE_OUTCOME;
            seen++;
            failed++;
            definitive++;
            meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
            LOGGER.warnf("File '%s' of source '%s' was not ingested: %s",
                    LogSanitizer.sanitize(document.displayName()),
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(reason));
            if (mode != Mode.INGEST) {
                return;
            }
            var known = stateStore.lookup(sourceKey, documentId);
            if (known.isEmpty() || known.get().tombstoned()) {
                return;
            }
            if (!stillOwnsRun(true)) {
                ownershipUnverified(documentId, true);
                return;
            }
            try {
                // Cleared first, as withdrawBlanked does: a removal that succeeds under a
                // tombstone write that fails must not leave a hash that vouches for nothing.
                stateStore.recordContentVersion(sourceKey, documentId, runId, null, null, null);
                if (!removeChunks(documentId)) {
                    restoreContentVersion(documentId, known.get());
                    ownershipUnverified(documentId, true);
                    return;
                }
            } catch (UnsupportedFeatureException e) {
                replaceUnsupported = true;
            } catch (SecretResolver.SecretNotGrantedException e) {
                // Left as it was, as below, and the run ends with the refusal. The
                // document's failure is already counted above.
                restoreContentVersion(documentId, known.get());
                inconclusive++;
                workOutcome = WorkOutcome.RELEASE;
                stateStore.recordUnreachable(sourceKey, documentId, runId);
                stopForGrantRefusal(e);
                return;
            } catch (RuntimeException e) {
                // Left as it was — still live, and counted as looked-at rather than
                // missing — so the next run tries again.
                LOGGER.warnf(e, "Could not remove the superseded chunks of file '%s' of source '%s'",
                        LogSanitizer.sanitize(document.displayName()), LogSanitizer.sanitize(source.getName()));
                inconclusive++;
                unsettled++;
                stateStore.recordUnreachable(sourceKey, documentId, runId);
                workOutcome = afterFailedRemoval(documentId, null, e);
                return;
            }
            stateStore.markTombstoned(sourceKey, runId, List.of(documentId));
            tombstoned++;
        }

        /**
         * The binding a held client was built with, or a refusal when it cannot be
         * known. The factory's cache entry can be invalidated between the lookup and
         * the read-back; a fresh expansion is then no substitute, since a variable
         * repointed meanwhile would name another secret than the client uses. A client
         * whose parameters name nothing (an in-memory store, a model without
         * credentials) has nothing to check, so an empty current expansion is accepted.
         * Any non-empty one is refused, secret or not: the read-back fails only in a
         * race with a cache invalidation, and the next run starts clean.
         */
        private Map<String, String> requireBinding(Map<String, String> builtWith, Supplier<Map<String, String>> currentSupplier,
                                                   String what) {
            if (builtWith != null) {
                // Recorded when the client was built: the current parameters are not
                // expanded at all, so an edit made since cannot fail a valid run.
                return builtWith;
            }
            Map<String, String> current = currentSupplier.get();
            if (current == null || current.isEmpty()) {
                return Map.of();
            }
            throw new SecretResolver.SecretNotGrantedException("The credential the " + what + " of knowledge base '"
                    + LogSanitizer.sanitize(knowledgeBase.getName()) + "' was built with could not be verified (its cache entry "
                    + "changed while the run started). The run stops; the next run starts with a fresh one.");
        }

        /** A vault grant refusal outside a document's processing: ends the run. */
        void recordGrantRefusal(SecretResolver.SecretNotGrantedException e) {
            stopForGrantRefusal(e);
            failed++;
            meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
        }

        /**
         * Ends the run on a vault grant refusal without counting a failure, for a path
         * that has already counted the document it was handling.
         */
        private void stopForGrantRefusal(SecretResolver.SecretNotGrantedException e) {
            grantRefused = true;
            if (storeRefused == null) {
                storeRefused = e.getMessage();
                LOGGER.errorf("Ingestion of source '%s' stopped: %s", LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(storeRefused));
            }
        }

        private void recordDocumentFailure(String documentId, RuntimeException e) {
            if (e instanceof LedgerUnavailableException) {
                throw e;
            }
            // Each refusal ends the run: no later document could be stored either. A
            // vault grant that withholds the embedding or store key from knowledge-base
            // work (#1179) is one of them: the run fails with the grant's message, and,
            // stopped short, it tombstones nothing.
            if (e instanceof SecretResolver.SecretNotGrantedException) {
                grantRefused = true;
            }
            if ((e instanceof InMemoryStoreFullException || e instanceof InMemoryStoreRetiredException
                    || e instanceof SecretResolver.SecretNotGrantedException || RagFailures.endsRun(e)) && storeRefused == null) {
                // A refused vector space, rejected credentials and an unknown model fail
                // every later document the same way, and each attempt is a provider call.
                storeRefused = RagFailures.clientMessage(e);
                LOGGER.errorf("Ingestion of source '%s' stopped: %s", LogSanitizer.sanitize(source.getName()),
                        LogSanitizer.sanitize(storeRefused));
            }
            // A store that refused everything is not this document's fault: released,
            // not counted as an attempt.
            workOutcome = storeRefused != null ? WorkOutcome.RELEASE : WorkOutcome.retry(describe(e));
            failed++;
            inconclusive++;
            unsettled++;
            if (mode == Mode.INGEST && documentId != null) {
                // A document that was there but could not be stored this time keeps its
                // previous vectors; the run still saw it, so it must not count as a miss
                // at reconciliation.
                try {
                    stateStore.recordUnreachable(sourceKey, documentId, runId);
                } catch (RuntimeException markFailure) {
                    unreachableMarkLost = true;
                    LOGGER.debugf(markFailure, "Could not mark document %s unreachable",
                            LogSanitizer.sanitize(documentId));
                }
            }
            reportProgress(false);
            meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
            LOGGER.warnf(e, "Failed to ingest a document of source '%s'",
                    LogSanitizer.sanitize(source.getName()));
        }

        /**
         * Everything that is the same whatever produced the text.
         *
         * @param fromResponse
         *            the text came from an HTTP response, whose validators replace the
         *            stored ones even when the content has not changed
         */
        private void acceptDocument(String documentId, String url, String title, Body body,
                                    String changeKey, String etag, String lastModified, boolean fromResponse) {
            try {
                acceptDocumentCounted(documentId, url, title, body, changeKey, etag, lastModified, fromResponse);
            } finally {
                reportProgress(false);
            }
        }

        private void acceptDocumentCounted(String documentId, String url, String title, Body body,
                                           String changeKey, String etag, String lastModified,
                                           boolean fromResponse) {

            if (body.isEmpty()) {
                // A page of pure navigation converts to nothing; storing an empty
                // document would only pollute retrieval.
                workOutcome = WorkOutcome.DONE_OUTCOME;
                skipped++;
                // A queued document was stamped as seen when the listing queued it, so
                // reconciliation will never count it missing: what it left behind is
                // withdrawn here, as for an unreadable file.
                withdrawBlanked(documentId, draining);
                return;
            }

            var existing = stateStore.lookup(sourceKey, documentId);
            CitationCheck citation = !reembedAll && existing.isPresent() && !existing.get().hasChanged(changeKey)
                    ? refreshCitation(existing.get(), title, url)
                    : CitationCheck.REEMBED;
            if (citation == CitationCheck.PENDING) {
                // The rename did not land: the document is not unchanged, and the run says
                // so. The seen marker is kept, so reconciliation does not delete the file.
                onCitationPending(documentId);
                return;
            }
            if (citation != CitationCheck.REEMBED) {
                workOutcome = WorkOutcome.DONE_OUTCOME;
                unchanged++;
                if (mode == Mode.INGEST && fromResponse) {
                    // The page was downloaded again, so the validators the server sent
                    // this time are the ones worth sending back next time — unless the
                    // new citation did not land. For a Google Doc the validator is its
                    // version: recording the new one would let the next listing skip the
                    // export, and with it the only chance to see the new title again.
                    stateStore.recordSeen(sourceKey, documentId, runId, etag, lastModified);
                } else if (mode == Mode.INGEST) {
                    stateStore.recordSeen(sourceKey, documentId, runId);
                }
                recordInlineFolderChain(documentId, existing);
                return;
            }

            if (mode == Mode.PREVIEW) {
                ingested++;
                if (pricePerMillionTokens() != null) {
                    // What the run would pay: splitting is local and free, so a preview
                    // can price exactly what it would send.
                    tokenSpend += body.estimatedCostUsd(source.settings(), this::priceOf);
                }
                return;
            }
            if (providerUnavailable() && leaveForLater(documentId, existing.isPresent())) {
                // A changed document after the provider said no: not sent again. An
                // unchanged one was settled above, and counts as unchanged.
                return;
            }
            if (!stillOwnsRun(true)) {
                // Nothing written for a source that is no longer this run's: the
                // chunks would belong to nobody. Nothing was embedded either, so
                // nothing is charged to the segment budget.
                ownershipUnverified(documentId, existing.isPresent());
                return;
            }

            // Counted before anything is paid for — for media, before the companion call
            // too: two entries per segment under BOTH.
            int entries = body.entries();
            int budget = source.settings().maxSegmentsPerRunOrDefault();
            if (costCeiling == null && entries > budget - segments - discardedSegments) {
                // Checked before the provider is paid, not after: the budget is
                // documented as a hard ceiling, and a check after embedding let the
                // document that crossed it through whole.
                deferOverBudget(documentId, existing.isPresent(), entries, budget);
                return;
            }
            // Priced before anything is paid for; a media body's paid calls included.
            double estimate = body.estimatedCostUsd(source.settings(), this::priceOf);
            String tooBig = exceedsWholeBudget(estimate);
            if (tooBig != null) {
                neverFitsBudget(documentId, existing.isPresent(), estimate, tooBig);
                return;
            }
            if (costCeiling != null) {
                // Nothing more is paid for in this run, not even a document that would
                // still fit under what is left.
                deferForCost(documentId, existing.isPresent(), costCeiling, budgetResumeAfter);
                return;
            }
            String ceiling = ceilingCrossedBy(estimate);
            if (ceiling != null) {
                deferForCost(documentId, existing.isPresent(), ceiling);
                return;
            }

            int stored;
            try {
                stored = embed(documentId, body, existing.isPresent());
            } catch (ProviderThrottledException e) {
                // Caught here, before onPage/onFile/onText can count the document as
                // failed: the provider's quota ran out, which says nothing about it.
                onThrottled(e);
                deferThrottled(documentId, existing.isPresent());
                return;
            } catch (CompanionTextGenerator.CompanionThrottledException e) {
                deferCompanion(documentId, existing.isPresent());
                return;
            } catch (CompanionTextGenerator.CompanionTextException e) {
                if (e.kind() != CompanionTextGenerator.CompanionTextException.Kind.CONFIGURATION) {
                    throw e;
                }
                // The companion model's key, model or parameters are wrong: every image
                // would fail the same way. The run fails with the reason, as for a spent
                // embedding account, and this document keeps what it had.
                if (providerRefused == null) {
                    // What reaches run history is fixed text: the provider's own message can carry
                    // request details, so it stays in the log.
                    providerRefused = "The companion model cannot be used: its key, model or settings were refused. "
                            + "The server log has the provider's answer.";
                    LOGGER.warnf(e, "Ingestion of source '%s' stopped: the companion model cannot be used (%s)",
                            LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(e.getMessage()));
                }
                ownershipUnverified(documentId, existing.isPresent());
                return;
            } catch (ProviderBillingException e) {
                // The account is out of balance: every later document would fail the
                // same way, each costing a call. The run fails with that reason; this
                // document is not at fault and keeps whatever it had.
                if (providerRefused == null) {
                    providerRefused = e.getMessage();
                    LOGGER.warnf("Ingestion of source '%s' stopped: %s", LogSanitizer.sanitize(source.getName()),
                            LogSanitizer.sanitize(e.getMessage()));
                }
                ownershipUnverified(documentId, existing.isPresent());
                return;
            } catch (CancellationException e) {
                // Interrupted while waiting out a rate limit: the run is being stopped
                // (a shutdown, a cancel), which says nothing about this document.
                interrupted = true;
                ownershipUnverified(documentId, existing.isPresent());
                return;
            } finally {
                // Settled by `charge` the moment the provider answered; what a failed call
                // reserved is handed back, since nothing was paid.
                releaseReservations();
            }
            if (stored < 0) {
                discardedSegments += entries;
                ownershipUnverified(documentId, existing.isPresent());
                return;
            }
            segments += stored;
            workOutcome = WorkOutcome.DONE_OUTCOME;
            meterRegistry.counter("eddi.ingestion.segments.stored", metricTags).increment(stored);

            // Only now, with the vectors safely stored. Recording before this — or
            // while deciding whether to ingest, as the draft did — means one
            // provider timeout marks a page done forever. Not when the superseded chunks
            // could not be removed: the row stays cleared and the next run replaces them,
            // and the document is not counted as ingested until it has: the report says
            // another run is needed instead of a completed document.
            if (replacementIncomplete) {
                replacementIncomplete = false;
                incompleteReplacements++;
                // Not done: a change feed does not report the document again.
                workOutcome = WorkOutcome.RELEASE;
            } else {
                ingested++;
                stateStore.recordIngested(sourceKey, documentId, changeKey + body.changeKeySuffix(), etag, lastModified, runId,
                        ContentHashes.citation(cap(title, MAX_TITLE_LENGTH), url, currentFolderIds));
                recordInlineFolderChain(documentId, existing);
            }

            if (segments + discardedSegments >= source.settings().maxSegmentsPerRunOrDefault()) {
                budgetExhausted = true;
                LOGGER.warnf("Ingestion of source '%s' stopped at its segment budget (%d)",
                        LogSanitizer.sanitize(source.getName()), segments);
            }
        }

        /**
         * An item processed where it was found has no queued row that carried its
         * folder chain, so it is written with the document: a folder that later leaves
         * the scope finds it by that chain.
         */
        private void recordInlineFolderChain(String documentId, Optional<DocumentState> before) {
            if (mode == Mode.INGEST && !draining && currentFolderIds != null
                    && !currentFolderIds.equals(before.map(DocumentState::folderChain).orElse(null))) {
                stateStore.recordFolderChain(sourceKey, documentId, runId, currentFolderIds);
            }
        }

        /**
         * A document this source ingested before whose text now converts to nothing —
         * every word of it hidden, with {@code visibleTextOnly} on. Its earlier chunks,
         * hidden text and all, would stay retrievable until reconciliation tombstoned
         * it after {@code tombstoneAfterMissedRuns} complete runs. They are removed now
         * and the document tombstoned, vectors first, as for a deleted document. A
         * removal that fails leaves the row live and the run inconclusive, so the next
         * run tries again.
         * <p>
         * The row's hash and validators are cleared <em>before</em> the removal. A
         * removal that succeeds followed by a tombstone write that fails would
         * otherwise leave a live row whose hash vouches for vectors that are gone, and
         * the page's old text coming back would be reported unchanged (or earn a 304)
         * and never be embedded again. Cleared, the row makes the next run either
         * withdraw the document again or embed its text afresh.
         * <p>
         * Only under {@code visibleTextOnly}, the setting that withholds text on
         * purpose, or for a document the work table drains ({@code always}), which
         * reconciliation cannot count as missing. Otherwise an empty conversion — an
         * error page, a page whose content script draws — keeps the grace period of
         * {@code tombstoneAfterMissedRuns}.
         */
        private void withdrawBlanked(String documentId, boolean always) {
            if (mode != Mode.INGEST || (!always && !source.settings().visibleTextOnlyOrDefault(source.isUpload()))) {
                return;
            }
            var existing = stateStore.lookup(sourceKey, documentId);
            if (existing.isEmpty() || existing.get().tombstoned()) {
                return;
            }
            if (!stillOwnsRun(true)) {
                ownershipUnverified(documentId, true);
                return;
            }
            var known = existing.get();
            try {
                stateStore.recordContentVersion(sourceKey, documentId, runId, null, null, null);
            } catch (RuntimeException e) {
                // Nothing removed: the row still describes the chunks that are there. The
                // cursor holds, or a change feed would never hand the page over again.
                inconclusive++;
                unsettled++;
                workOutcome = WorkOutcome.retry(describe(e));
                LOGGER.warnf(e, "Could not withdraw a document of source '%s' that now has no text; the next run tries again",
                        LogSanitizer.sanitize(source.getName()));
                return;
            }
            try {
                if (!removeChunks(documentId)) {
                    restoreContentVersion(documentId, known);
                    ownershipUnverified(documentId, true);
                    return;
                }
            } catch (UnsupportedFeatureException e) {
                // Reported, as for a replacement: on such a store the chunks stay, so the
                // row goes back to describing them. Left cleared, the same text coming
                // back would be embedded next to the chunks that are still there.
                replaceUnsupported = true;
                restoreContentVersion(documentId, known);
                return;
            } catch (SecretResolver.SecretNotGrantedException e) {
                // The old text is still retrievable, so the run must not read as complete.
                // Counted as a failure here (the document was only counted as skipped),
                // and the run ends with the refusal. The refusal comes from the grant
                // check before any delete is sent, so the row goes back to describing the
                // chunks that are still there: left cleared, the same text coming back
                // would be embedded next to them.
                restoreContentVersion(documentId, known);
                inconclusive++;
                unsettled++;
                workOutcome = WorkOutcome.RELEASE;
                recordGrantRefusal(e);
                return;
            } catch (RuntimeException e) {
                inconclusive++;
                unsettled++;
                workOutcome = afterFailedRemoval(documentId, null, e);
                LOGGER.warnf(e, "Could not remove the chunks of a document of source '%s' that now has no text; it is tried again",
                        LogSanitizer.sanitize(source.getName()));
                return;
            }
            stateStore.markTombstoned(sourceKey, runId, List.of(documentId));
            tombstoned++;
        }

        private void restoreContentVersion(String documentId, DocumentState known) {
            try {
                stateStore.recordContentVersion(sourceKey, documentId, runId, known.contentHash(), known.etag(),
                        known.lastModified());
            } catch (RuntimeException e) {
                // The document is embedded again when its text returns: duplicates on a
                // store that cannot delete, which replaceUnsupported already reports.
                LOGGER.debugf(e, "Could not restore the content version of document %s",
                        LogSanitizer.sanitize(documentId));
            }
        }

        /**
         * A document left alone because the run could not confirm it still owns its
         * source.
         *
         * <p>
         * The run learned nothing about the document, so it must not count as missing:
         * left unmarked, the reconciliation at the end of the run bumps its miss
         * counter, and a store that stays unwell for {@code tombstoneAfterMissedRuns}
         * runs deletes pages that are still there. It is marked the way an unreachable
         * page is, and counted as inconclusive, which also keeps the orphan sweep from
         * running on an incomplete picture.
         */
        private void ownershipUnverified(String documentId, boolean known) {
            workOutcome = WorkOutcome.RELEASE;
            inconclusive++;
            unsettled++;
            unverifiedDocuments.add(documentId);
            if (known && mode == Mode.INGEST) {
                try {
                    stateStore.recordUnreachable(sourceKey, documentId, runId);
                } catch (RuntimeException e) {
                    // The same store that could not answer may not take this either; the
                    // run is inconclusive regardless, which keeps the sweep away, and
                    // reconciles nothing, since the document would count as missing.
                    unreachableMarkLost = true;
                    LOGGER.debugf(e, "Could not mark document %s unreachable", LogSanitizer.sanitize(documentId));
                }
            }
        }

        /**
         * Whether the provider may not be called again in this run: it throttled it,
         * refused the account, or a wait on it was interrupted.
         */
        private boolean providerUnavailable() {
            return throttle != null || providerRefused != null || interrupted;
        }

        /**
         * A changed document met after {@link #providerUnavailable}: counted as
         * throttled after a throttle, otherwise left unjudged — not failed, not
         * missing.
         *
         * @return always true, so a caller can return on it
         */
        private boolean leaveForLater(String documentId, boolean known) {
            if (throttle != null) {
                deferThrottled(documentId, known);
            } else {
                ownershipUnverified(documentId, known);
            }
            return true;
        }

        /**
         * The embedding provider refused this run for its quota, and the wait did not
         * fit. Recorded once; the run stops at the next {@link #isCancelled} check.
         */
        private void onThrottled(ProviderThrottledException e) {
            if (throttle != null) {
                return;
            }
            throttle = e;
            resumeAfter = resumeAfter(e, Instant.now());
            LOGGER.warnf("Ingestion of source '%s' paused: %s. The remaining documents wait for the next run%s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(e.getMessage()),
                    resumeAfter == null ? "" : " (the provider takes calls again from " + resumeAfter + ")");
        }

        /**
         * A document left for a later run because the provider is throttling.
         *
         * <p>
         * Not failed and not missing: a known document is stamped as looked at, as an
         * unreachable page is, so leaving it does not count towards deleting it. Its
         * old chunks stay; nothing about it is concluded. Counted as inconclusive too,
         * which keeps the orphan sweep away even if the run's coverage were trusted.
         */
        private void deferThrottled(String documentId, boolean known) {
            // The provider's resume time becomes the row's notBefore; with none named,
            // the same cooldown the run gate waits.
            workOutcome = WorkOutcome.deferUntil(resumeAfter != null
                    ? resumeAfter
                    : clock.get().plus(throttleCooldown));
            throttled++;
            inconclusive++;
            if (!draining) {
                // Met where it was listed, with no work row to carry it: the cursor
                // must stay before it. In the drain the deferred row carries it.
                unsettled++;
            }
            meterRegistry.counter("eddi.ingestion.throttled", metricTags).increment();
            if (known && mode == Mode.INGEST) {
                try {
                    stateStore.recordUnreachable(sourceKey, documentId, runId);
                } catch (RuntimeException e) {
                    LOGGER.debugf(e, "Could not mark document %s unreachable", LogSanitizer.sanitize(documentId));
                }
            }
            reportProgress(false);
        }

        /**
         * A document that does not fit in what is left of the segment budget.
         *
         * <p>
         * When it would fit in a fresh run it waits for the next one: the run stops
         * here, and the document is neither embedded nor recorded, so the next run
         * finds it new or changed and takes it first. A document larger than the whole
         * budget never fits; it is reported as failed with the number it needs, rather
         * than ingested in part and then recorded as done.
         *
         * <p>
         * Either way a document that already has a state row is stamped as looked at,
         * so leaving it for later does not count as a miss towards deleting it.
         */
        private void deferOverBudget(String documentId, boolean known, int needed, int budget) {
            if (known) {
                stateStore.recordUnreachable(sourceKey, documentId, runId);
            }
            // Too large for any run: settled, and queued again by the next listing like
            // every document whose content was not recorded. Otherwise it waits, due,
            // for the next run's budget.
            workOutcome = needed > budget ? WorkOutcome.DONE_OUTCOME : WorkOutcome.RELEASE;
            if (needed > budget) {
                failed++;
                // Like every other failed document: its old chunks are all it has, so a sweep
                // this
                // run must not treat them as orphans.
                inconclusive++;
                // Not unsettled: it will never fit, so holding the cursor back for it
                // would stop the source's change feed for good. Like any permanent
                // per-document failure, the next full resync retries it.
                meterRegistry.counter("eddi.ingestion.errors", metricTags).increment();
                LOGGER.warnf("Document '%s' of source '%s' was not ingested: it splits into %d segments, more than the "
                        + "source's maxSegmentsPerRun (%d)", LogSanitizer.sanitize(documentId),
                        LogSanitizer.sanitize(source.getName()), needed, budget);
                return;
            }
            budgetExhausted = true;
            // Neither embedded nor recorded: the cursor must stay before it, or a change
            // feed would never hand it over again.
            unsettled++;
            LOGGER.warnf("Ingestion of source '%s' stopped at its segment budget (%d); the remaining documents wait "
                    + "for the next run", LogSanitizer.sanitize(source.getName()), budget);
        }

        /**
         * A document's chunks, carrying the metadata every one of them is stored with.
         */
        private List<TextSegment> split(String documentId, String url, String title, String markdown) {
            var splitter = DocumentSplitters.recursive(
                    knowledgeBase.chunkSizeOrDefault(), knowledgeBase.chunkOverlapOrDefault());

            return splitter.split(Document.from(markdown, chunkMetadata(documentId, url, title)));
        }

        /**
         * The metadata every chunk of a document is stored with — text chunks and both
         * entries of a media segment alike. One builder, so a media entry cannot miss
         * the folder chain the retrieval-time scope filter reads, or the knowledge-base
         * id isolation reads.
         */
        private Metadata chunkMetadata(String documentId, String url, String title) {
            Instant ingestedAt = Instant.now();
            Metadata metadata = Metadata.from(METADATA_DOCUMENT_ID, documentId)
                    .put(METADATA_URL, url)
                    // Capped: the title comes from a third-party page and is copied onto
                    // every segment of the document.
                    .put(METADATA_TITLE, cap(title, MAX_TITLE_LENGTH))
                    .put(METADATA_SOURCE, String.valueOf(source.getName()))
                    .put(METADATA_SOURCE_KEY, sourceKey)
                    .put(METADATA_RUN_ID, runId)
                    .put(METADATA_INGESTED_AT, ingestedAt.toString())
                    .put(METADATA_INGESTED_AT_MILLIS, ingestedAt.toEpochMilli())
                    .put(METADATA_CITATION, ContentHashes.citation(cap(title, MAX_TITLE_LENGTH), url, currentFolderIds))
                    // What retrieval filters on in the per-id layout. Without it a
                    // crawled chunk would be invisible to its own knowledge base.
                    .put(KnowledgeBaseStorage.METADATA_KB_ID, chunkKbId);
            if (currentFolderIds != null) {
                // Where the document sits, so retrieval can apply the source's current
                // folder scope before the next complete listing has.
                metadata.put(SourceMetadataKeys.FOLDER_IDS, currentFolderIds);
            }
            return metadata;
        }

        /**
         * Replaces a document's chunks, and returns how many were actually written —
         * not an estimate. The draft reported {@code markdown.length() / chunkSize},
         * which its own integration test then asserted on.
         *
         * @param known
         *            the document has a state row, whose content version is cleared
         *            before anything is published (see below)
         * @return the number of segments stored, or -1 when the run lost its source
         *         while the embeddings were being computed and nothing was written
         */
        private int embed(String documentId, Body body, boolean known) {
            if (body.entries() == 0) {
                return 0;
            }
            EmbeddingStore<TextSegment> embeddingStore = store();

            // Add first, then drop what this run superseded.
            //
            // Removing first meant a provider failure between the delete and the add
            // left the document with no vectors at all, while its state row still
            // carried the old hash — so a page that changed, failed to embed, and then
            // reverted was reported "unchanged" for ever with nothing in the store. A
            // crash in that window did the same with no exception. This order costs a
            // moment of duplication instead, which the runId filter then removes.
            int answeredBefore = mediaCallsAnswered;
            Embedded embedded;
            try {
                embedded = body.embed();
            } catch (RuntimeException e) {
                // A native vector can come back before the caption is refused: what was
                // answered is paid for, though nothing of it is stored.
                int answered = mediaCallsAnswered - answeredBefore;
                if (answered > 0) {
                    charge(answered * source.settings().mediaCostPerItemUsdOrDefault(), 0);
                }
                throw e;
            }
            nativeEntries += body.nativeEntries();
            List<TextSegment> textSegments = embedded.segments();
            var embeddings = embedded.embeddings();
            // Charged the moment the provider has answered: paid for whether or not the
            // vectors are then kept, and before anything below can throw past it. A media
            // body's native and caption calls report no tokens: the calls that ran are
            // priced at mediaCostPerItemUsd each.
            long chargedTokens = 0;
            double usd = embedded.paidMediaCalls() * source.settings().mediaCostPerItemUsdOrDefault();
            if (body.estimatedTokens() > 0) {
                Integer reported = embedded.reportedTokens();
                chargedTokens = reported != null && reported > 0 ? reported : body.estimatedTokens();
                usd += priceOf(chargedTokens);
            }
            charge(usd, chargedTokens);
            try {
                // The store's grant, after the embedding call and before anything below
                // records the knowledge base's model or vector size: a grant narrowed
                // while the provider was answering must leave an empty knowledge base
                // unbound, not tied to a model whose vectors were never stored (#1179) —
                // as RagIngestionService.Embedder does. Checked again right before the
                // write below.
                embeddingStore = store();
            } catch (RuntimeException e) {
                // Paid for and discarded, like a refusal at the write.
                discardedSegments += textSegments.size();
                throw e;
            }
            if (!dimensionChecked && vectorSpaceGuard != null && !embeddings.isEmpty()) {
                try {
                    // The size is only known now. Checked before anything is written, so a
                    // model of another size is refused with a message instead of a driver
                    // error from the first INSERT.
                    // The model is recorded here, for a knowledge base with none: an
                    // embedding came back, so a failure before this point leaves no record
                    // that would refuse a corrected model. Its size is checked before that,
                    // recording nothing, so an embedding of the wrong size does not leave a
                    // model recorded either.
                    vectorSpaceGuard.verifyDimension(ragConfigId, knowledgeBase, embeddings.get(0).dimension(), false);
                    // The space the model that made these vectors was built in, not the
                    // configuration resolved again now: a ${vars:...} changed meanwhile
                    // must not be recorded over vectors of the model it used to name.
                    vectorSpaceGuard.requireCompatibleForWrite(ragConfigId, knowledgeBase, embeddingModelFactory.spaceOf(builtModel));
                    vectorSpaceGuard.verifyDimension(ragConfigId, knowledgeBase, embeddings.get(0).dimension(), true);
                    dimensionChecked = true;
                } catch (RuntimeException e) {
                    // A refusal here, after the provider answered, discards what was paid for.
                    discardedSegments += textSegments.size();
                    throw e;
                }
            }
            // Ownership is asked again after the provider answers. An embedding call
            // can stall past the claim's deadline; meanwhile the run is reaped and
            // the file deleted, vectors and all. Publishing now would make that
            // deleted text retrievable again, with nothing left to remove it.
            if (!stillOwnsRun(true)) {
                return -1;
            }
            boolean published = false;
            try {
                // The store's grant again, after the embedding call: it can take long
                // enough for a grant to be narrowed meanwhile (#1179).
                embeddingStore = store();
                if (known) {
                    // Forgotten before the new chunks are published, as before a
                    // withdrawal. Between the add and recordIngested the store holds both
                    // versions; a run that stops there (a grant refused before the
                    // superseded chunks are removed, a store error, a crash) would leave
                    // the row vouching for the old text, and that text coming back would
                    // be reported unchanged with the new chunks still answering. Cleared,
                    // the next run embeds the document again whatever it offers, and that
                    // replacement removes what this run left behind.
                    // The run is noted with it as one whose chunks the document may have.
                    stateStore.startPublishing(sourceKey, documentId, runId);
                }
                // The grant lookup and the content-version write above can outlast the
                // claim: a file deleted meanwhile must not have its text published, and
                // nothing removes it after addAll. Asked again, right before.
                if (!stillOwnsRun(true)) {
                    return -1;
                }
                // Before the call: one that fails may have stored some of them.
                runStore.writing();
                embeddingStore.addAll(embeddings, textSegments);
                published = true;
                // Here, not by the caller: a failure to remove the superseded vectors
                // below throws, and the new ones are stored all the same.
                body.onStored();

                try {
                    // And again before the delete: a large addAll takes time too.
                    embeddingStore = store();
                    if (!removeSupersededChunks(embeddingStore, documentId)) {
                        ownershipUnverified(documentId, known);
                        // The new chunks are in and the superseded ones are not removed:
                        // the caller must not record the new hash, or the next unchanged
                        // run would skip the replacement and leave both versions retrievable.
                        replacementIncomplete = true;
                        if (superseded) {
                            // The run that took over has the document, or removed it: these chunks
                            // would answer next to its own, and nothing may name them later.
                            embeddingStore.removeAll(metadataKey(METADATA_DOCUMENT_ID).isEqualTo(documentId)
                                    .and(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey))
                                    .and(metadataKey(METADATA_RUN_ID).isEqualTo(runId)));
                        }
                        return textSegments.size();
                    }
                } catch (UnsupportedFeatureException e) {
                    // Surfaced in the report rather than swallowed: on a store that cannot
                    // delete, re-ingestion accumulates, and the operator has to know.
                    replaceUnsupported = true;
                }
            } catch (RuntimeException e) {
                // A grant refusal or a store failure after the provider embedded these
                // segments: they are paid for and count against the budget and the cost,
                // as a discarded embedding does. The caller counts nothing for a document
                // that throws, so this is once.
                if (published) {
                    // Already in the store: stored and billable, though the replacement
                    // is not finished (the caller leaves the content hash uncommitted).
                    segments += textSegments.size();
                    meterRegistry.counter("eddi.ingestion.segments.stored", metricTags).increment(textSegments.size());
                } else {
                    discardedSegments += textSegments.size();
                }
                throw e;
            }
            return textSegments.size();
        }

        /**
         * Removes every chunk of a document that an earlier run wrote. Fenced as
         * {@link #removeDocumentChunks} is: by the runs its state lists, or for a
         * document without a list by excluding only this run, with the content
         * forgotten when another run turns out to have taken over.
         *
         * @return false when the run no longer owns the source, or cannot tell; nothing
         *         was removed, and the cleared row has the next run embed again
         */
        private boolean removeSupersededChunks(EmbeddingStore<TextSegment> vectors, String documentId) {
            Filter document = metadataKey(METADATA_DOCUMENT_ID).isEqualTo(documentId)
                    .and(metadataKey(METADATA_SOURCE_KEY).isEqualTo(sourceKey));
            Optional<Set<String>> writers = stateStore.chunkRuns(sourceKey, documentId);
            if (!stillOwnsRun(true)) {
                return false;
            }
            if (writers.isPresent()) {
                Set<String> earlier = new LinkedHashSet<>(writers.get());
                earlier.remove(runId);
                if (!earlier.isEmpty()) {
                    vectors.removeAll(document.and(metadataKey(METADATA_RUN_ID).isIn(earlier)));
                }
                return true;
            }
            vectors.removeAll(document.and(metadataKey(METADATA_RUN_ID).isNotEqualTo(runId)));
            forgetContentIfSuperseded();
            return true;
        }

        /** What a document is stored as, whatever produced it. */
        private interface Body {
            /** Nothing worth storing: a page of navigation, an empty file. */
            boolean isEmpty();

            /**
             * The store entries this body writes — known before anything is paid for, so
             * the segment budget is checked first.
             */
            int entries();

            /** Pays the providers and returns the entries, written by the caller. */
            Embedded embed();

            /**
             * The tokens the cost ceilings and the spend ledger price this body at, 0 for a
             * media body: its native and caption calls report no tokens and are priced per
             * call ({@link #paidMediaCalls}).
             */
            default long estimatedTokens() {
                return 0;
            }

            /**
             * The paid media calls this body makes (native embeddings and captions), priced
             * at {@code mediaCostPerItemUsd} for the ceilings, since they report no token
             * count.
             */
            default int paidMediaCalls() {
                return 0;
            }

            /** How many of the entries are native media vectors, not text embeddings. */
            default int nativeEntries() {
                return 0;
            }

            /**
             * What the cost ceilings and the ledger take this body to cost, before the
             * provider reports.
             */
            default double estimatedCostUsd(IngestionSource.IngestionSettings settings, LongToDoubleFunction price) {
                return price.applyAsDouble(estimatedTokens()) + paidMediaCalls() * settings.mediaCostPerItemUsdOrDefault();
            }

            /** Called once the entries are stored. */
            default void onStored() {
            }

            /**
             * What is embedded: {@code text}, or a media modality id. For a budget that
             * prices only text — the native media embed and the caption call are not in
             * {@code costPerThousandSegments} — and must refuse what it cannot price.
             */
            default String modality() {
                return "text";
            }

            /**
             * Appended to the change key recorded after a store, so a document stored with
             * work owed (a caption) does not read as unchanged next run.
             */
            default String changeKeySuffix() {
                return "";
            }
        }

        /** Store entries and their vectors, aligned. */
        private record Embedded(List<Embedding> embeddings, List<TextSegment> segments, Integer reportedTokens,
                int paidMediaCalls) {

            Embedded(List<Embedding> embeddings, List<TextSegment> segments, Integer reportedTokens) {
                this(embeddings, segments, reportedTokens, 0);
            }

            Embedded(List<Embedding> embeddings, List<TextSegment> segments) {
                this(embeddings, segments, null);
            }
        }

        /** A document's text, split into chunks. */
        private final class TextBody implements Body {
            private final String documentId;
            private final String url;
            private final String title;
            private final String markdown;
            private List<TextSegment> chunks;

            TextBody(String documentId, String url, String title, String markdown) {
                this.documentId = documentId;
                this.url = url;
                this.title = title;
                this.markdown = markdown;
            }

            @Override
            public boolean isEmpty() {
                return markdown.isBlank();
            }

            private List<TextSegment> chunks() {
                if (chunks == null) {
                    chunks = split(documentId, url, title, markdown);
                }
                return chunks;
            }

            @Override
            public int entries() {
                return chunks().size();
            }

            @Override
            public Embedded embed() {
                var response = model().embedAll(chunks());
                // The provider's count when it reports one; many embedding APIs do not.
                Integer reported = response.tokenUsage() == null ? null : response.tokenUsage().inputTokenCount();
                return new Embedded(response.content(), chunks(), reported);
            }

            @Override
            public long estimatedTokens() {
                return estimateTokens(chunks());
            }
        }

        /**
         * A media file's segments, stored with the vectors {@code mode} names: under
         * {@code BOTH}, a native entry and a companion-text entry per segment.
         */
        private final class MediaBody implements Body {
            private final String documentId;
            private final String url;
            private final String title;
            private final List<MediaSegment> parts;
            private final MediaVectors.Mode vectors;
            private int companionFailures;
            private int captionsPending;

            MediaBody(String documentId, String url, String title, List<MediaSegment> parts,
                    MediaVectors.Mode vectors) {
                this.documentId = documentId;
                this.url = url;
                this.title = title;
                this.parts = parts;
                this.vectors = vectors;
            }

            @Override
            public boolean isEmpty() {
                return parts.isEmpty();
            }

            @Override
            public int entries() {
                return MediaIndexer.entriesFor(parts, vectors);
            }

            @Override
            public int paidMediaCalls() {
                return entries();
            }

            @Override
            public int nativeEntries() {
                return vectors.nativeVector() ? parts.size() : 0;
            }

            @Override
            public Embedded embed() {
                // The secret grant, before any call is paid for: in caption mode the companion
                // model is asked first, and its text would be of no use to a refused run.
                model();
                int answeredBefore = mediaCallsAnswered;
                MediaIndexer.Entries entries = MediaIndexer.index(documentId, cap(title, MAX_TITLE_LENGTH), url,
                        parts, vectors, chunkMetadata(documentId, url, title), knowledgeBase.getMultimodal(),
                        companion(), countingMediaModel(), captionTextModel());
                companionFailures = entries.companionFailures();
                captionsPending = entries.captionsPending();
                // The calls that were answered, a caption the model refused to write included.
                return new Embedded(entries.embeddings(), entries.segments(), null,
                        mediaCallsAnswered - answeredBefore);
            }

            @Override
            public String modality() {
                return parts.isEmpty() ? MediaModality.IMAGE.id() : parts.getFirst().modality().id();
            }

            @Override
            public String changeKeySuffix() {
                return captionsPending > 0 ? MediaIndexer.CAPTION_PENDING : "";
            }

            @Override
            public void onStored() {
                mediaSegments += parts.size();
                if (captionsPending > 0) {
                    Collector.this.captionsPending += captionsPending;
                    LOGGER.infof("Media '%s' of source '%s' was indexed by its native vector; its caption is owed "
                            + "and is written by the next run that lists it", LogSanitizer.sanitize(title),
                            LogSanitizer.sanitize(source.getName()));
                }
                if (companionFailures > 0) {
                    companionFailed += companionFailures;
                    LOGGER.warnf("Media '%s' of source '%s' was indexed without its companion text for %d "
                            + "segment(s): the companion model could not describe it",
                            LogSanitizer.sanitize(title), LogSanitizer.sanitize(source.getName()), companionFailures);
                }
            }
        }

        /**
         * The run's embedding model as a native media embedder; see {@link #model()}.
         */
        private MultimodalEmbeddingModel mediaModel() {
            if (mediaModel == null) {
                mediaModel = MultimodalEmbeddingModel.over(model(), answered -> mediaCallsAnswered += answered);
            }
            return mediaModel;
        }

        /** The modalities this source reads; empty when media is off. */
        Set<MediaModality> mediaModalities() {
            if (mediaModalities == null) {
                mediaModalities = source.mediaModalities(knowledgeBase.getMultimodal(), requirePaidTierAck);
            }
            return mediaModalities;
        }

        /**
         * The native embedder, counting what it is asked for. What was answered, and so
         * is paid, {@link #mediaModel()} counts per request.
         */
        private MultimodalEmbeddingModel countingMediaModel() {
            MultimodalEmbeddingModel delegate = mediaModel();
            return new MultimodalEmbeddingModel() {
                @Override
                public Set<MediaModality> supportedModalities() {
                    return delegate.supportedModalities();
                }

                @Override
                public List<Embedding> embedMedia(List<MediaSegment> segments) {
                    // Rechecks the secret grant, as the text path does per document: the
                    // native client is built once a run and would go on with a withdrawn key.
                    model();
                    nativeEmbeds += segments.size();
                    return delegate.embedMedia(segments);
                }
            };
        }

        /**
         * The run's embedding model for captions, asked for only once there is a
         * caption to embed: {@link #model()} rechecks the secret grant, and the native
         * and companion calls before it can take long enough for one to be narrowed.
         */
        private EmbeddingModel captionTextModel() {
            return new EmbeddingModel() {
                @Override
                public Response<List<Embedding>> embedAll(List<TextSegment> captions) {
                    return model().embedAll(captions);
                }
            };
        }

        /**
         * The companion model, counting its calls, and paused once its provider
         * throttled: later segments of this run are not sent at all, and under
         * {@code BOTH} are stored by their native vector with the caption owed.
         */
        private CompanionTextGenerator companion() {
            if (companionText == null) {
                return null;
            }
            return (segment, settings) -> {
                if (companionPause != null && clock.get().isBefore(companionPausedUntil)) {
                    throw companionPause;
                }
                captionCalls++;
                try {
                    String caption = companionText.describe(segment, settings);
                    mediaCallsAnswered++;
                    return caption;
                } catch (CompanionTextGenerator.CompanionTextException e) {
                    if (e.kind() == CompanionTextGenerator.CompanionTextException.Kind.CONTENT && e.getCause() == null) {
                        // Answered, but not with a caption: billed. With a cause the call itself
                        // failed (a rejected request, a broken connection): not paid.
                        mediaCallsAnswered++;
                    }
                    throw e;
                } catch (ProviderThrottledException e) {
                    Instant now = clock.get();
                    Instant until = resumeAfter(e, now);
                    companionPause = e;
                    companionPausedUntil = until != null ? until : now.plus(throttleCooldown);
                    throw e;
                }
            };
        }

        /**
         * A document whose caption — all it would be stored as, under {@code CAPTION} —
         * the companion model's quota refused. It waits for the quota; the run and its
         * other documents carry on, unlike an embedding-provider throttle.
         */
        private void deferCompanion(String documentId, boolean known) {
            workOutcome = WorkOutcome.deferUntil(companionPausedUntil != null
                    ? companionPausedUntil
                    : clock.get().plus(throttleCooldown));
            throttled++;
            inconclusive++;
            if (known && mode == Mode.INGEST) {
                try {
                    stateStore.recordUnreachable(sourceKey, documentId, runId);
                } catch (RuntimeException e) {
                    LOGGER.debugf(e, "Could not mark document %s unreachable", LogSanitizer.sanitize(documentId));
                }
            }
        }

        /**
         * A media file: segmented, described by the companion model and embedded
         * natively, as the knowledge base's {@code multimodal.vectors} and the
         * embedding model's capabilities decide.
         */
        private void onMedia(SourceDocument document, Content.FileBytes file, MediaModality modality) {
            if (!mediaModalities().contains(modality)) {
                onMediaOff(document, modality);
                return;
            }
            long maxBytes = source.settings().mediaOrDefault().maxMediaBytesOrDefault();
            // Asked for each image, before anything is decoded or sent to a provider: the
            // version this run was given may be older than a withdrawn permission.
            MediaPolicy policy = mediaPolicy;
            if (policy != null && mode == Mode.INGEST) {
                MediaPermit permit;
                try {
                    permit = policy.current(ragConfigId, source.effectiveId());
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Could not read the current media settings of source '%s'; no image is sent",
                            LogSanitizer.sanitize(source.getName()));
                    onFailure(document.documentId(), new SourceError.Transient("The knowledge base's current "
                            + "configuration could not be read, so no image was sent; it is tried again"));
                    return;
                }
                if (!permit.modalities().contains(modality)) {
                    onMediaOff(document, modality);
                    return;
                }
                maxBytes = Math.min(maxBytes, permit.maxMediaBytes());
            }
            if (file.bytes().length > maxBytes) {
                workOutcome = WorkOutcome.DONE_OUTCOME;
                skipped++;
                mediaSkipped++;
                LOGGER.infof("Media '%s' of source '%s' was skipped: it is larger than settings.media.maxMediaBytes "
                        + "(%d bytes)", LogSanitizer.sanitize(document.displayName()),
                        LogSanitizer.sanitize(source.getName()), maxBytes);
                boolean lowered = mediaSettingsChanged
                        || file.bytes().length <= source.settings().mediaOrDefault().maxMediaBytesOrDefault();
                relistIfRemovalFails = queuedForMedia && lowered;
                // The picture indexed before is not this file any more: it leaves search.
                withdrawMedia(document.documentId(), document.displayName(), null);
                if (lowered) {
                    // The limit was lowered, here or in the current version of the knowledge base,
                    // after the image was queued. A listing under this limit leaves it out; under a
                    // raised one it queues it again.
                    forgetMediaWork();
                }
                return;
            }
            List<MediaSegment> parts;
            try {
                parts = offCarrier(() -> ImageSegmenter.segment(file.bytes(), file.mimeType()), extractionLimits().maxDuration());
            } catch (UnreadableDocumentException e) {
                onUnreadable(document, describe(e));
                return;
            } catch (ExtractionBusyException e) {
                notRead(document.documentId(), e);
                return;
            } catch (ImageSegmenter.DecodeBusyException e) {
                // Every decode slot was taken: says nothing about the file.
                ownershipUnverified(document.documentId(), mode == Mode.INGEST
                        && stateStore.lookup(sourceKey, document.documentId()).isPresent());
                return;
            }
            if (deadline != null && !clock.get().isBefore(deadline)) {
                // The wait for a decode slot and the decode outlasted the run: nothing paid
                // is started for it, and the next run takes the file up again.
                ownershipUnverified(document.documentId(), mode == Mode.INGEST
                        && stateStore.lookup(sourceKey, document.documentId()).isPresent());
                return;
            }
            seen++;
            try {
                // The model is the authority on what it embeds natively: a model that
                // cannot embed the modality never receives it, and the text path
                // (CAPTION) indexes the companion text instead.
                boolean nativeSupported = mediaModel().supportedModalities().contains(modality);
                MediaVectors.Mode mode = knowledgeBase.getMultimodal().effectiveMode(modality, nativeSupported);
                if (mode == null) {
                    workOutcome = WorkOutcome.DONE_OUTCOME;
                    skipped++;
                    mediaSkipped++;
                    LOGGER.warnf("Media '%s' of source '%s' was skipped: the embedding model cannot embed %s "
                            + "natively and no companionText model is configured",
                            LogSanitizer.sanitize(document.displayName()), LogSanitizer.sanitize(source.getName()),
                            modality.id());
                    return;
                }
                SourceDocument.ResponseValidators validators = document.validators();
                String version = document.versionToken() != null
                        ? document.versionToken()
                        : ContentHashes.sha256Bytes(file.bytes());
                acceptDocument(document.documentId(), document.citationUrl(), document.title(),
                        new MediaBody(document.documentId(), document.citationUrl(), document.title(), parts, mode),
                        mediaChangeKey(version, document.title(), document.citationUrl()),
                        validators == null ? null : validators.etag(),
                        validators == null ? null : validators.lastModified(), validators != null);
            } catch (RuntimeException e) {
                recordDocumentFailure(document.documentId(), e);
            }
        }

        /**
         * A media file on a source that does not read its modality — media was switched
         * off after it was stored. Skipped, not failed; vectors it had are removed,
         * since what the source is configured to index no longer includes it.
         */
        private void onMediaOff(SourceDocument document, MediaModality modality) {
            workOutcome = WorkOutcome.DONE_OUTCOME;
            skipped++;
            LOGGER.infof("Media '%s' of source '%s' was skipped: settings.media does not read %s",
                    LogSanitizer.sanitize(document.displayName()), LogSanitizer.sanitize(source.getName()),
                    modality.id());
            relistIfRemovalFails = queuedForMedia;
            withdrawMedia(document.documentId(), document.displayName(), modality);
            forgetMediaWork();
        }

        /**
         * An image queued while its settings allowed it, and drained after they no
         * longer did (a continuation lists nothing, so nothing replaced the work).
         * Settled as done it would keep the version it was queued under, and once the
         * settings allow it again the listing would find that version done and never
         * index the image. So the work is forgotten, and the source lists in full: its
         * change feed does not name an image that has not changed.
         */
        private void forgetMediaWork() {
            if (queuedForMedia) {
                forgetWork();
            }
        }

        /** See {@link #forgetMediaWork}; for a document of any kind. */
        private void forgetWork() {
            if (draining && workOutcome == WorkOutcome.DONE_OUTCOME) {
                workOutcome = oweListing() ? WorkOutcome.FORGET : WorkOutcome.RELEASE;
            }
        }

        /**
         * Removes the vectors a media document had, when what is at the source now is
         * not indexed: its modality is no longer read, or it has grown past the media
         * size limit. The row stays live, and the removal is retried, unless it is
         * confirmed.
         *
         * @param off
         *            the modality no longer read, when that is why
         */
        private void withdrawMedia(String documentId, String displayName, MediaModality off) {
            if (mode != Mode.INGEST) {
                return;
            }
            var known = stateStore.lookup(sourceKey, documentId);
            if (known.isEmpty() || known.get().tombstoned()) {
                return;
            }
            if (!stillOwnsRun(true)) {
                ownershipUnverified(documentId, true);
                return;
            }
            // The indexed version is cleared before the vectors go, as withdrawBlanked
            // does:
            // were the removal to succeed and the tombstone write fail, re-enabling media
            // would find the old version and never embed the file again.
            try {
                stateStore.recordContentVersion(sourceKey, documentId, runId, null, null, null);
            } catch (RuntimeException e) {
                LOGGER.warnf(e, "Could not clear the indexed version of media '%s' of source '%s'; its vectors stay",
                        LogSanitizer.sanitize(displayName), LogSanitizer.sanitize(source.getName()));
                inconclusive++;
                workOutcome = WorkOutcome.retry(describe(e));
                return;
            }
            try {
                if (!removeChunks(documentId)) {
                    restoreContentVersion(documentId, known.get());
                    ownershipUnverified(documentId, true);
                    return;
                }
            } catch (SecretResolver.SecretNotGrantedException e) {
                // Refused before any delete was sent: nothing was removed, so the row goes back
                // to
                // describing the vectors that stay, and the run ends with the refusal.
                restoreContentVersion(documentId, known.get());
                inconclusive++;
                recordGrantRefusal(e);
                workOutcome = WorkOutcome.RELEASE;
                return;
            } catch (UnsupportedFeatureException e) {
                // The store refuses the deletion: the vectors stay, so the row goes back to
                // describing them rather than retiring an image that is still retrievable.
                replaceUnsupported = true;
                restoreContentVersion(documentId, known.get());
                return;
            } catch (RuntimeException e) {
                // The version stays cleared: the removal may have reached the store before the
                // call
                // failed, and an image that returns must then be embedded again.
                LOGGER.warnf(e, "Could not remove the vectors of media '%s' of source '%s'",
                        LogSanitizer.sanitize(displayName), LogSanitizer.sanitize(source.getName()));
                inconclusive++;
                stateStore.recordUnreachable(sourceKey, documentId, runId);
                workOutcome = afterFailedRemoval(documentId, off, e);
                return;
            }
            stateStore.markTombstoned(sourceKey, runId, List.of(documentId));
            tombstoned++;
        }

        /**
         * Removes, at the listing, the vectors of an image this source no longer reads,
         * or one the listing reports as over {@code maxMediaBytes}. Left to the drain
         * it would wait behind a spent ceiling, although a removal costs no provider
         * call. Nothing is fetched or embedded here.
         *
         * @return whether the image is gone; false leaves the item to be queued
         */
        private boolean withdrawListedMedia(WorkItem item) {
            String media = item.hints().get(WorkItem.HINT_MEDIA);
            if (media == null || mode != Mode.INGEST || draining) {
                return false;
            }
            String documentId = item.documentId();
            var known = stateStore.lookup(sourceKey, documentId);
            if (known.isEmpty() || known.get().tombstoned()) {
                return false;
            }
            MediaModality modality;
            try {
                modality = MediaModality.fromId(media);
            } catch (IllegalArgumentException e) {
                return false;
            }
            boolean read = mediaModalities().contains(modality);
            long maxBytes = source.settings().mediaOrDefault().maxMediaBytesOrDefault();
            // The current version's permission, as onMedia asks it.
            MediaPolicy policy = mediaPolicy;
            if (read && policy != null) {
                try {
                    MediaPermit permit = policy.current(ragConfigId, source.effectiveId());
                    read = permit.modalities().contains(modality);
                    maxBytes = Math.min(maxBytes, permit.maxMediaBytes());
                } catch (RuntimeException e) {
                    // onMedia reports it, and sends nothing.
                    return false;
                }
            }
            OptionalLong bytes = mediaBytesHint(item);
            if (read && (bytes.isEmpty() || bytes.getAsLong() <= maxBytes)) {
                return false;
            }
            String name = item.citation() == null ? documentId : item.citation().title();
            LOGGER.infof("Media '%s' of source '%s' was skipped at the listing: %s", LogSanitizer.sanitize(name),
                    LogSanitizer.sanitize(source.getName()), read
                            ? "it is larger than settings.media.maxMediaBytes"
                            : "settings.media does not read " + modality.id());
            withdrawMedia(documentId, name, read ? null : modality);
            if (!stateStore.lookup(sourceKey, documentId).map(DocumentState::tombstoned).orElse(false)) {
                return false;
            }
            // Work queued before the change has nothing left to do.
            stateStore.cancelWork(sourceKey, documentId, runId);
            // Counted as onMedia and onMediaOff count the same removal.
            skipped++;
            if (read) {
                mediaSkipped++;
            }
            return true;
        }

        /**
         * A media document's change key: its version, the settings that shape its
         * entries and its citation, so changing the vectors or the companion model, or
         * renaming the file, re-embeds it, while an unchanged file under unchanged
         * settings is neither fetched nor embedded. The same key at the listing
         * ({@link #versionKey}) and after the fetch.
         */
        private String mediaChangeKey(String version, String title, String url) {
            if (mediaSignature == null) {
                mediaSignature = currentMediaSignature(knowledgeBase.getMultimodal());
            }
            // The citation too: it is part of every entry's text (the header), which
            // no store rewrites in place, so a renamed image is embedded again.
            return version + "|media:" + mediaSignature + "|" + ContentHashes.citation(title, url).substring(0, 12);
        }

        /**
         * The key a listed item's version is compared under: a media item's carries the
         * media signature, as {@link #mediaChangeKey} records it.
         */
        private String versionKey(WorkItem item) {
            String version = item.versionToken();
            String media = item.hints().get(WorkItem.HINT_MEDIA);
            if (version == null || media == null) {
                return version;
            }
            MediaModality modality;
            try {
                modality = MediaModality.fromId(media);
            } catch (IllegalArgumentException e) {
                return version;
            }
            // A modality the source no longer reads keys under the bare version, which
            // no media row was recorded under: the file is fetched once more, and
            // onMediaOff removes what it had indexed.
            if (!mediaModalities().contains(modality)) {
                return version;
            }
            // So does a file stored before the limit was lowered below its size: it is
            // fetched, found too large, and its earlier vectors removed. Keyed on the
            // stored size rather than putting the limit into the media key, which would
            // embed and caption every image again.
            OptionalLong bytes = mediaBytesHint(item);
            if (bytes.isPresent() && bytes.getAsLong() > source.settings().mediaOrDefault().maxMediaBytesOrDefault()) {
                return version;
            }
            return item.citation() == null
                    ? version
                    : mediaChangeKey(version, item.citation().title(), item.citation().url());
        }

        /**
         * @param summary
         *            the connector's description of what it listed, returned as the
         *            message of a preview that did not fail; null for a run, where the
         *            message is the error column of the run history
         */
        IngestionReport toReport(WebCrawler.StopReason stopReason, String error, Instant startedAt, String summary) {
            double cost = currentCost();
            if (error == null && superseded) {
                error = "The run stopped: its source was purged, removed or reaped while it was running";
            }
            if (error == null && sizeRefusal != null) {
                error = sizeRefusal;
            }
            if (error == null && storeRefused != null) {
                error = storeRefused;
            }
            if (error == null && providerRefused != null) {
                error = providerRefused;
            }
            // Not a failure, but not complete either: the message is what tells an operator
            // of a source with no schedule that the run has to be started again.
            String message = error;
            if (message == null && incompleteReplacements > 0) {
                message = incompleteReplacements + " document(s) were stored but their earlier version could not be removed, because the "
                        + "run could not confirm it still owns its source. Both versions stay retrievable until the source is run again.";
            }
            IngestionReport.Outcome outcome;
            if (error != null) {
                outcome = IngestionReport.Outcome.FAILED;
            } else if (mode == Mode.PREVIEW) {
                outcome = IngestionReport.Outcome.PREVIEW;
            } else if ((throttle != null || sourceThrottledUntil != null)
                    && stopReason != WebCrawler.StopReason.BUDGET_EXHAUSTED) {
                // Not FAILED, and not the error column either, which the Manager shows
                // as an alert: the stop reason and resumeAfter say it. A budget stop always
                // wins over a throttle, whichever came first, as in afterDrain: the outcome
                // and the stop reason must not disagree.
                outcome = IngestionReport.Outcome.THROTTLED;
            } else {
                outcome = IngestionReport.Outcome.COMPLETED;
            }
            return new IngestionReport(
                    runId,
                    source.effectiveId(),
                    outcome,
                    seen, ingested, unchanged, skipped, failed, tombstoned, segments, cost,
                    replaceUnsupported, tombstoningSkipped,
                    // The error says why; "budget exhausted" would name the wrong thing.
                    sizeRefusal != null ? null : stopReason,
                    Duration.between(startedAt, Instant.now()),
                    message != null ? message : summary,
                    throttled,
                    reportedResumeAfter(),
                    mediaCounts());
        }

        IIngestionStateStore.MediaCounts mediaCounts() {
            return new IIngestionStateStore.MediaCounts(mediaSegments, companionFailed, mediaSkipped, captionsPending,
                    nativeEmbeds, captionCalls);
        }

        /**
         * When the documents left over can go again. A budget stop reports its window's
         * end, and nothing for a ceiling without one — never the time a throttle named,
         * which says nothing about the budget. Any other run reports the provider's
         * resume time.
         */
        private Instant reportedResumeAfter() {
            return costCeiling != null ? budgetResumeAfter : resumeAfter;
        }
    }

    /**
     * What one ingestion run did.
     *
     * @param sourceId
     *            always {@link IngestionSource#effectiveId()}, never
     *            {@code getId()}: a source that arrived without an id is addressed,
     *            keyed and scheduled by its name everywhere else, so reporting null
     *            here left the run history, the REST answer and the fire log unable
     *            to say which source they were about
     * @param replaceUnsupported
     *            the configured vector store cannot delete by metadata, so
     *            re-ingested documents accumulate stale chunks. Reported rather
     *            than hidden: it changes what retrieval returns.
     * @param tombstoningSkipped
     *            the crawl did not cover the whole source, so nothing was concluded
     *            to be deleted
     * @param documentsThrottled
     *            documents left for a later run because the embedding provider
     *            refused calls for its quota, the source's own API throttled, or
     *            one of the source's budgets was spent — neither failed nor missing
     * @param resumeAfter
     *            when the provider said it would take calls again, for a
     *            {@link Outcome#THROTTLED} run, and for a {@code BUDGET_EXHAUSTED}
     *            run the end of the budget window that stopped it, or a throttle's
     *            resume time when it met one and the window names none; null
     *            otherwise, or when it did not say
     */
    public record IngestionReport(
            String runId,
            String sourceId,
            Outcome outcome,
            int documentsSeen,
            int documentsIngested,
            int documentsUnchanged,
            int documentsSkipped,
            int documentsFailed,
            int documentsTombstoned,
            int segmentsStored,
            double costUsd,
            boolean replaceUnsupported,
            boolean tombstoningSkipped,
            WebCrawler.StopReason stopReason,
            Duration duration,
            String message,
            int documentsThrottled,
            Instant resumeAfter,
            IIngestionStateStore.MediaCounts media) {

        public IngestionReport {
            media = media == null ? IIngestionStateStore.MediaCounts.NONE : media;
        }

        /** A report from before media was counted. */
        public IngestionReport(String runId, String sourceId, Outcome outcome, int documentsSeen,
                int documentsIngested, int documentsUnchanged, int documentsSkipped, int documentsFailed,
                int documentsTombstoned, int segmentsStored, double costUsd, boolean replaceUnsupported,
                boolean tombstoningSkipped, WebCrawler.StopReason stopReason, Duration duration, String message,
                int documentsThrottled, Instant resumeAfter) {
            this(runId, sourceId, outcome, documentsSeen, documentsIngested, documentsUnchanged, documentsSkipped,
                    documentsFailed, documentsTombstoned, segmentsStored, costUsd, replaceUnsupported,
                    tombstoningSkipped, stopReason, duration, message, documentsThrottled, resumeAfter,
                    IIngestionStateStore.MediaCounts.NONE);
        }

        /** A report from before throttled runs were told apart. */
        public IngestionReport(String runId, String sourceId, Outcome outcome, int documentsSeen,
                int documentsIngested, int documentsUnchanged, int documentsSkipped, int documentsFailed,
                int documentsTombstoned, int segmentsStored, double costUsd, boolean replaceUnsupported,
                boolean tombstoningSkipped, WebCrawler.StopReason stopReason, Duration duration, String message) {
            this(runId, sourceId, outcome, documentsSeen, documentsIngested, documentsUnchanged, documentsSkipped,
                    documentsFailed, documentsTombstoned, segmentsStored, costUsd, replaceUnsupported,
                    tombstoningSkipped, stopReason, duration, message, 0, null);
        }

        public enum Outcome {
            COMPLETED, PREVIEW, FAILED, SKIPPED, ALREADY_RUNNING,
            /**
             * A run was claimed and handed to its own worker; its outcome goes to the
             * source's run history, not to whoever started it.
             */
            STARTED,
            /**
             * The embedding provider refused calls for its quota and the wait did not fit
             * in the run: it stopped with coverage {@code PARTIAL}, no document counted as
             * failed and nothing tombstoned. The next run lists the source again and takes
             * the documents left over.
             * <p>
             * Also the outcome of a scheduled fire that did not start a run because the
             * last one was throttled and the provider is not taking calls yet: then
             * {@code runId} is null and {@code resumeAfter} says when the gate opens.
             */
            THROTTLED
        }

        /**
         * A scheduled fire held back by the throttle gate: no run was started, the
         * source was not listed and the provider was not called.
         */
        public static IngestionReport heldBackByThrottle(String sourceId, Instant until) {
            return new IngestionReport(null, sourceId, Outcome.THROTTLED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, WebCrawler.StopReason.THROTTLED, Duration.ZERO,
                    "Not run: the last run was paused by the embedding provider's rate limit, and the provider "
                            + "takes calls again from " + until,
                    0, until);
        }

        static IngestionReport failed(String runId, String sourceId, String message) {
            return new IngestionReport(runId, sourceId, Outcome.FAILED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO, message);
        }

        static IngestionReport skipped(String sourceId, String message) {
            return new IngestionReport(null, sourceId, Outcome.SKIPPED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO, message);
        }

        static IngestionReport started(String runId, String sourceId) {
            return new IngestionReport(runId, sourceId, Outcome.STARTED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO,
                    "Run " + runId + " started; its outcome is recorded in the source's run history");
        }

        static IngestionReport alreadyRunning(String sourceId) {
            return new IngestionReport(null, sourceId, Outcome.ALREADY_RUNNING, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO,
                    "A run is already in flight for this source");
        }

        public boolean isSuccess() {
            return outcome == Outcome.COMPLETED || outcome == Outcome.PREVIEW || outcome == Outcome.STARTED;
        }
    }
}
