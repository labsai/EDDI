/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.ConfigurationReferenceAccess;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.SummaryCacheKey;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJobService;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.DaySpend;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Kind;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Node;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Plan;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.PlanException;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Unit;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.llm.pricing.MeteredTokenUsage;
import ai.labs.eddi.modules.llm.pricing.ModelPriceResolver;
import ai.labs.eddi.modules.llm.pricing.PricedSpend;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The background summary of a document (WP 4b.2) as the tool and the job share
 * it: the job a request names, the model, the plan, the cache, the estimate and
 * the summary assembled from what is cached.
 * <p>
 * <b>Jobs.</b> A summary job runs {@code OUTLINE}, {@code STRUCTURE} (skipping
 * the windows a reading job stored) and {@code SUMMARY}, under the reading
 * job's hash followed by {@code ;summary-v1:req=<hash>} — the hash of the
 * {@link SummaryRequest} stored on the document. The same request is the same
 * job.
 * <p>
 * <b>Cache.</b> Every call's result is a {@code SUMMARY} file on the document
 * under {@link SummaryCacheKey#forService}: split hash, pages, a hash of the
 * call's exact instructions (and, for a reduce, its inputs' pages), the LLM
 * configuration and its model. A call whose entry exists is never made again,
 * so a stopped job resumes where it stopped and a repeated request is free.
 * Entries belong to the document, so one owner's summary is never found on
 * another owner's root (I4).
 * <p>
 * <b>Partial summaries.</b> When the document's summary is not cached, the
 * largest cached summaries that together cover what was asked are put in page
 * order, with the pages they cover and the pages they do not.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentSummaryService {

    private static final Logger LOGGER = Logger.getLogger(DocumentSummaryService.class);

    /** The stages of a summary job. */
    public static final List<Stage> STAGES = List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY);

    /** What follows the reading job's hash in a summary job's hash. */
    static final String MARKER = ";summary-v1:req=";

    /** Counter of model dollars spent on document summaries. */
    public static final String METER_COST = "eddi.document.summary.cost";

    /** Counter of summary runs that stopped with a partial summary. */
    public static final String METER_PARTIAL = "eddi.document.summary.partial";

    static final String SUMMARY_MIME = "text/plain";
    static final String SUMMARY_FILE = "summary.txt";

    /** What a summary job's request may cost, estimated before it starts. */
    public record Estimate(double usd, boolean priced, long inputTokens, long outputTokens, int calls, boolean rough) {

        /** {@code "$1.23"}; under a cent keeps four places. */
        public String formatted() {
            return formatUsd(usd);
        }
    }

    /**
     * A summary assembled from the cache.
     *
     * @param text
     *            the summary: the document's when {@code complete}, else the cached
     *            parts in page order, each headed by its pages; empty when nothing
     *            is cached
     * @param complete
     *            whether it is the summary of everything asked
     * @param covered
     *            the page ranges the text covers, in order
     * @param missing
     *            the page ranges it does not cover, in order
     */
    public record Assembled(String text, boolean complete, List<String> covered, List<String> missing) {

        public Assembled {
            covered = List.copyOf(covered);
            missing = List.copyOf(missing);
        }

        /** Whether anything is cached. */
        public boolean any() {
            return text != null && !text.isBlank();
        }
    }

    /**
     * The answer to {@link #request}: the job, or why there is none.
     *
     * @param job
     *            the summary job (new, existing or re-opened); null when refused
     * @param refusal
     *            one sentence naming the limit; null when accepted
     */
    public record Requested(DocumentJob job, String refusal) {
    }

    private final Supplier<IAttachmentStore> attachments;
    private final Supplier<DocumentJobService> jobs;
    private final Supplier<IDocumentSpendStore> spendStore;
    private final DocumentProcessing processing;
    private final Function<SummaryModel.Reference, SummaryModel.Found> llmLookup;
    private final DocumentSettings settings;
    private final MeterRegistry meters;
    private final Clock clock;
    private final GlobalVariableResolver variables;

    @Inject
    public DocumentSummaryService(Instance<IAttachmentStore> attachments, Instance<DocumentJobService> jobs,
            Instance<IDocumentSpendStore> spendStore, DocumentProcessing processing, Instance<ILlmStore> llmStore, DocumentSettings settings,
            Instance<MeterRegistry> meters, Instance<GlobalVariableResolver> variables) {
        this(() -> attachments.isResolvable() ? attachments.get() : null, () -> jobs.isResolvable() ? jobs.get() : null,
                () -> spendStore.isResolvable() ? spendStore.get() : null, processing,
                llmStore.isResolvable() ? SummaryModel.lookup(llmStore.get()) : reference -> null, settings,
                meters.isResolvable() ? meters.get() : null, Clock.systemUTC(), variables.isResolvable() ? variables.get() : null);
    }

    /** Explicit collaborators (tests); suppliers may return {@code null}. */
    public DocumentSummaryService(Supplier<IAttachmentStore> attachments, Supplier<DocumentJobService> jobs,
            Supplier<IDocumentSpendStore> spendStore, DocumentProcessing processing, Function<SummaryModel.Reference, SummaryModel.Found> llmLookup,
            DocumentSettings settings, MeterRegistry meters, Clock clock) {
        this(attachments, jobs, spendStore, processing, llmLookup, settings, meters, clock, null);
    }

    /**
     * As the eight-argument constructor, with the global variables a summary
     * model's {@code type} and model name may refer to.
     */
    public DocumentSummaryService(Supplier<IAttachmentStore> attachments, Supplier<DocumentJobService> jobs,
            Supplier<IDocumentSpendStore> spendStore, DocumentProcessing processing, Function<SummaryModel.Reference, SummaryModel.Found> llmLookup,
            DocumentSettings settings, MeterRegistry meters, Clock clock, GlobalVariableResolver variables) {
        this.variables = variables;
        this.attachments = attachments;
        this.jobs = jobs;
        this.spendStore = spendStore;
        this.processing = processing;
        this.llmLookup = llmLookup;
        this.settings = settings != null ? settings : DocumentSettings.none();
        this.meters = meters;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ jobs

    /** The hash of the job that carries {@code request}. */
    public String configHash(SummaryRequest request) {
        return processing.configHash() + MARKER + request.hash();
    }

    /** The request hash a summary job's hash names, if it names one. */
    public static Optional<String> requestHashOf(String configHash) {
        if (configHash == null) {
            return Optional.empty();
        }
        int at = configHash.indexOf(MARKER);
        if (at < 0) {
            return Optional.empty();
        }
        String hash = configHash.substring(at + MARKER.length());
        return hash.isBlank() ? Optional.empty() : Optional.of(hash);
    }

    /** Whether {@code job} makes a summary. */
    public static boolean isSummaryJob(DocumentJob job) {
        return job != null && job.stages().contains(Stage.SUMMARY);
    }

    /** The job that carries {@code request} on {@code rootRef}, if one exists. */
    public Optional<DocumentJob> job(String rootRef, SummaryRequest request) {
        DocumentJobService service = jobs.get();
        if (service == null || rootRef == null) {
            return Optional.empty();
        }
        String hash = configHash(request);
        try {
            return service.statusOfRoot(rootRef).stream().filter(job -> isSummaryJob(job) && hash.equals(job.configHash())).findFirst();
        } catch (RuntimeException e) {
            LOGGER.debugf("The summary jobs of a document could not be read: %s", sanitize(e.getMessage()));
            return Optional.empty();
        }
    }

    /**
     * Stores {@code request} on the document and asks for its job, as the user of
     * {@code conversationId}: a new job, the existing one, or the existing one
     * re-opened after it failed or stopped. Counts against
     * {@code eddi.documents.summary.max-calls-per-document-per-day} unless the job
     * is already queued or running; such a job is answered as read, so that no job
     * is re-opened without a slot. Never throws.
     */
    public Requested request(String rootRef, String conversationId, String userId, SummaryRequest request) {
        DocumentJobService service = jobs.get();
        IAttachmentStore store = attachments.get();
        if (service == null || store == null) {
            return new Requested(null, "background processing is not available on this server.");
        }
        try {
            OwnerRef owner = store.ownerOf(rootRef, conversationId);
            if (owner == null || owner.ownerKey() == null) {
                return new Requested(null, "the document could not be found.");
            }
            if (owner.scope() != null && owner.scope() != OwnerScope.CONVERSATION) {
                return new Requested(null, "summaries of a library document are not available in this version.");
            }
            Optional<DocumentJob> existing = job(rootRef, request);
            boolean running = existing.isPresent() && !existing.get().state().terminal();
            // READY and PARTIAL jobs are answered as they are: nothing is queued.
            boolean queues = existing.map(job -> job.state() != DocumentJob.State.READY && job.state() != DocumentJob.State.PARTIAL)
                    .orElse(true);
            if (!running) {
                String limit = dailyLimitReached(rootRef);
                if (limit != null) {
                    return new Requested(null, limit);
                }
            }
            request.store(store, rootRef, conversationId);
            if (running) {
                // Not asked of the job service: it reads the job again, and would re-open
                // one that failed meanwhile, for which no slot was taken.
                return new Requested(existing.get(), null);
            }
            // The slot is taken before the job is queued, and given back when no job
            // comes of it.
            long day = today();
            if (queues) {
                String limit = reserveCall(rootRef, day);
                if (limit != null) {
                    return new Requested(null, limit);
                }
            }
            boolean started = false;
            try {
                var result = service.request(new DocumentJobService.Request(owner.scope(), owner.ownerKey(), rootRef, STAGES, configHash(request),
                        new ActingAs(userId, List.of(), null), userId));
                if (!result.accepted()) {
                    return new Requested(null, result.message() != null ? result.message() : "the summary could not be started.");
                }
                started = result.job().state() == DocumentJob.State.QUEUED || result.job().state() == DocumentJob.State.RUNNING;
                return new Requested(result.job(), null);
            } finally {
                if (queues && !started) {
                    giveBackCall(rootRef, day);
                }
            }
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A document summary could not be requested: %s", sanitize(e.getMessage()));
            return new Requested(null, "the summary could not be started.");
        }
    }

    /**
     * The refusal when the document has had
     * {@code eddi.documents.summary.max-calls-per-document-per-day} summary jobs
     * started today (UTC), else {@code null}. Fails closed when the count cannot be
     * read. Without a spend store (direct construction) there is no count.
     */
    String dailyLimitReached(String rootRef) {
        IDocumentSpendStore store = spendStore.get();
        if (store == null) {
            return null;
        }
        int max = settings.summaryMaxCallsPerDocumentPerDay();
        long today = today();
        try {
            List<DaySpend> days = store.findBySubject(SubjectKind.DOCUMENT, rootRef, 1);
            long calls = days.isEmpty() || days.getFirst().epochDay() != today ? 0 : days.getFirst().calls();
            return calls >= max ? limitReached(calls, max) : null;
        } catch (RuntimeException e) {
            LOGGER.debugf("The summary count of a document could not be read: %s", sanitize(e.getMessage()));
            return "the number of summaries made of this document today could not be checked.";
        }
    }

    private static String limitReached(long calls, int max) {
        return "this document has already been summarized " + calls + " time(s) today, the most allowed per day "
                + "(eddi.documents.summary.max-calls-per-document-per-day = " + max + "). Use what was summarized, or ask again tomorrow.";
    }

    /**
     * Takes one of the document's summary slots of {@code day} with one atomic
     * increment, so two requests cannot both take the last one; else the refusal. A
     * count that cannot be written refuses.
     */
    private String reserveCall(String rootRef, long day) {
        IDocumentSpendStore store = spendStore.get();
        if (store == null) {
            return null;
        }
        int max = settings.summaryMaxCallsPerDocumentPerDay();
        try {
            long calls = store.add(SubjectKind.DOCUMENT, rootRef, day, 0.0, day - Math.max(1, settings.spendLimits().retentionDays()) + 1)
                    .calls();
            if (calls <= max) {
                return null;
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("The summary count of a document could not be updated: %s", sanitize(e.getMessage()));
            return "the summary could not be counted against the document's daily limit.";
        }
        giveBackCall(rootRef, day);
        return limitReached(max, max);
    }

    private void giveBackCall(String rootRef, long day) {
        IDocumentSpendStore store = spendStore.get();
        if (store == null) {
            return;
        }
        try {
            store.removeCall(SubjectKind.DOCUMENT, rootRef, day);
        } catch (RuntimeException e) {
            // Counts one too many, never one too few.
            LOGGER.warnf("A summary slot of a document could not be given back: %s", sanitize(e.getMessage()));
        }
    }

    private long today() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toEpochDay();
    }

    // ------------------------------------------------------------------ model

    /**
     * Whether the agent a summary is made for may use the LLM configuration its
     * task names. Field-injected so the constructors keep their shape; null in
     * tests built by hand, which skips the check.
     */
    @Inject
    ConfigurationReferenceAccess referenceAccess;

    /**
     * The model {@code request} names. A configuration the requesting agent may not
     * use (now, whatever was checked when it was saved) is answered like one that
     * does not exist.
     *
     * @throws SummaryModel.Unusable
     *             naming why there is none
     */
    public SummaryModel model(SummaryRequest request) throws SummaryModel.Unusable {
        return SummaryModel.resolve(request.llm(),
                reference -> referenceAccess == null || referenceAccess.agentMayUse(request.agentId(), reference.id())
                        ? llmLookup.apply(reference)
                        : null,
                variables);
    }

    // ------------------------------------------------------------------ plan

    /** The planner's view of a manifest's units. */
    public static List<Unit> units(DocumentManifest manifest) {
        List<Unit> units = new ArrayList<>();
        for (DocumentUnit unit : manifest.units()) {
            units.add(new Unit(unit.id(), unit.parentId(), unit.firstPage(), unit.lastPage(), Math.max(0, unit.estimatedTokens())));
        }
        return units;
    }

    /** The plan of {@code request} over {@code manifest}. */
    public static Plan plan(DocumentManifest manifest, SummaryRequest request) throws PlanException {
        return SummaryTreePlanner.plan(units(manifest), request.units(), request.reduceFanIn(), request.maxLevels(), request.leafOutputTokens());
    }

    /** The instructions of {@code node}'s call. */
    public static String instructions(SummaryRequest request, Node node) {
        return node.kind() == Kind.LEAF
                ? SummaryPrompts.leafInstructions(request.leafOutputTokens(), request.instruction())
                : SummaryPrompts.reduceInstructions(request.leafOutputTokens(), request.instruction());
    }

    /** The cache key of {@code node}'s result. */
    public static SummaryCacheKey key(SummaryRequest request, SummaryModel model, Plan plan, Node node) {
        List<String> inputPages = node.inputs().stream().map(id -> plan.node(id).orElseThrow().pages()).toList();
        String instruction = SummaryPrompts.cacheInstruction(instructions(request, node), inputPages);
        if (node.kind() == Kind.REDUCE) {
            // The inputs' page ranges do not say what is under them: a run over selected
            // units can have the same ranges as the whole document. The key names every
            // leaf the reduce covers.
            List<String> leaves = new ArrayList<>();
            coveredLeaves(plan, node, leaves);
            instruction = instruction + "\n\u0000leaves:" + String.join(",", leaves);
        }
        return SummaryCacheKey.forService(request.split().hash(), node.pages(), instruction, model.llmConfigId(), model.cacheModel());
    }

    private static void coveredLeaves(Plan plan, Node node, List<String> leaves) {
        if (node.kind() == Kind.LEAF) {
            leaves.add(node.id());
            return;
        }
        for (String input : node.inputs()) {
            coveredLeaves(plan, plan.node(input).orElseThrow(), leaves);
        }
    }

    // ------------------------------------------------------------------ cache

    /** The cached result under {@code key}, or empty. A failed lookup is a miss. */
    public static Optional<String> cached(IAttachmentStore store, String rootRef, String conversationId, SummaryCacheKey key) {
        try {
            Optional<IAttachmentStore.Attachment> hit = store.findDerived(rootRef, Derivation.Kind.SUMMARY, key.unitId(), conversationId);
            if (hit.isEmpty()) {
                return Optional.empty();
            }
            String text = new String(store.load(hit.get().storageRef(), conversationId), StandardCharsets.UTF_8);
            String header = key.unitId() + "\n";
            if (!text.startsWith(header)) {
                return Optional.empty();
            }
            text = text.substring(header.length());
            return text.isBlank() ? Optional.empty() : Optional.of(text);
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("A cached document summary could not be read (%s); treated as a miss", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** Whether a result is cached under {@code key}, without loading it. */
    public static boolean isCached(IAttachmentStore store, String rootRef, String conversationId, SummaryCacheKey key) {
        try {
            return store.findDerived(rootRef, Derivation.Kind.SUMMARY, key.unitId(), conversationId).isPresent();
        } catch (AttachmentStoreException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Stores {@code text} under {@code key}. The file starts with a line naming the
     * key: the attachment stores keep identical bytes on one root once, under the
     * unit that was written first, so two keys with the same text (every leaf
     * without text) would otherwise leave the second one unfindable.
     */
    public static void store(IAttachmentStore store, String rootRef, String conversationId, SummaryCacheKey key, String text)
            throws AttachmentStoreException {
        store.storeDerived((key.unitId() + "\n" + text).getBytes(StandardCharsets.UTF_8), SUMMARY_MIME, SUMMARY_FILE,
                Derivation.of(rootRef, Derivation.Kind.SUMMARY,
                        key.unitId()),
                conversationId);
    }

    /**
     * The summary of what {@code plan} covers, from the cache: the root's when it
     * is cached, else the largest cached parts in page order.
     */
    public static Assembled assemble(IAttachmentStore store, String rootRef, String conversationId, SummaryRequest request, SummaryModel model,
                                     Plan plan) {
        Map<String, String> found = new HashMap<>();
        List<Node> covering = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        collect(plan.root(), plan, store, rootRef, conversationId, request, model, found, covering, missing);
        if (covering.size() == 1 && covering.getFirst().id().equals(plan.rootId())) {
            return new Assembled(found.get(plan.rootId()), true, List.of(plan.root().pages()), List.of());
        }
        StringBuilder text = new StringBuilder();
        for (Node node : covering) {
            if (!text.isEmpty()) {
                text.append("\n\n");
            }
            text.append("Pages ").append(node.pages()).append(":\n").append(found.get(node.id()));
        }
        return new Assembled(text.toString(), false, merge(covering.stream().map(Node::pages).toList()), merge(missing));
    }

    private static void collect(Node node, Plan plan, IAttachmentStore store, String rootRef, String conversationId, SummaryRequest request,
                                SummaryModel model, Map<String, String> found, List<Node> covering, List<String> missing) {
        Optional<String> text = cached(store, rootRef, conversationId, key(request, model, plan, node));
        if (text.isPresent()) {
            found.put(node.id(), text.get());
            covering.add(node);
            return;
        }
        if (node.kind() == Kind.LEAF) {
            missing.add(node.pages());
            return;
        }
        for (String input : node.inputs()) {
            collect(plan.node(input).orElseThrow(), plan, store, rootRef, conversationId, request, model, found, covering, missing);
        }
    }

    /** Adjacent page ranges joined: {@code 1-4, 5-9} is {@code 1-9}. */
    static List<String> merge(List<String> ranges) {
        List<int[]> spans = new ArrayList<>();
        for (String range : ranges) {
            String[] ends = range.split("-");
            int from = Integer.parseInt(ends[0]);
            int to = Integer.parseInt(ends[1]);
            if (!spans.isEmpty() && spans.getLast()[1] + 1 >= from) {
                spans.getLast()[1] = Math.max(spans.getLast()[1], to);
            } else {
                spans.add(new int[]{from, to});
            }
        }
        return spans.stream().map(span -> span[0] + "-" + span[1]).toList();
    }

    // ------------------------------------------------------------------ cost

    /**
     * What the calls of {@code plan} that {@code pending} accepts cost with
     * {@code model}, at the model's prices. An unpriced model estimates $0 and says
     * so ({@link Estimate#priced()} false): no price is invented.
     */
    public static Estimate estimate(Plan plan, SummaryModel model, int outputTokens, Predicate<Node> pending, boolean rough) {
        long in = 0;
        long out = 0;
        int calls = 0;
        for (Node node : plan.nodes()) {
            if (!pending.test(node)) {
                continue;
            }
            in += node.inputTokens() + SummaryTreePlanner.PROMPT_OVERHEAD_TOKENS;
            out += Math.max(0, outputTokens);
            calls++;
        }
        PricedSpend priced = ModelPriceResolver.price(null, usage(model, in, out));
        boolean known = priced.source() != PricedSpend.Source.UNPRICED && Double.isFinite(priced.usd());
        return new Estimate(known ? priced.usd() : 0.0, known, in, out, calls, rough);
    }

    /**
     * A rough estimate before the document's structure exists: {@code pageCount} ×
     * {@code eddi.documents.estimate.tokens-per-page}, cut into the fewest units
     * the split allows, summarized as a flat tree.
     */
    public Estimate roughEstimate(int pageCount, SummaryRequest request, SummaryModel model) {
        long total = (long) Math.max(1, pageCount) * Math.max(1, settings.estimateTokensPerPage());
        int maxUnitTokens = Math.max(1, request.split().maxUnitTokens());
        int leaves = (int) Math.max(1, Math.min(request.split().maxUnits(), (total + maxUnitTokens - 1) / maxUnitTokens));
        List<Unit> units = new ArrayList<>();
        int pagesEach = Math.max(1, pageCount / leaves);
        for (int i = 0; i < leaves; i++) {
            int first = i * pagesEach + 1;
            int last = i == leaves - 1 ? Math.max(first, pageCount) : first + pagesEach - 1;
            units.add(new Unit("r" + (i + 1), null, first, last, total / leaves));
        }
        Plan plan;
        try {
            plan = SummaryTreePlanner.plan(units, null, request.reduceFanIn(), Integer.MAX_VALUE, request.leafOutputTokens());
        } catch (PlanException e) {
            return new Estimate(0.0, false, total, 0, 0, true);
        }
        return estimate(plan, model, request.leafOutputTokens(), node -> true, true);
    }

    /** The usage map a summary call is priced and charged with. */
    public static Map<String, Object> usage(SummaryModel model, long inputTokens, long outputTokens) {
        Map<String, Object> usage = new HashMap<>();
        usage.put("inputTokens", inputTokens);
        usage.put("outputTokens", outputTokens);
        usage.put(MeteredTokenUsage.PRICING_MODEL, model.pricingModel());
        return usage;
    }

    /** {@code "1 model call"}, {@code "5 model calls"}. */
    public static String modelCalls(int calls) {
        return calls + (calls == 1 ? " model call" : " model calls");
    }

    /** {@code "$1.23"}; under a cent keeps four places. */
    public static String formatUsd(double usd) {
        return usd > 0 && usd < 0.01 ? String.format(Locale.ROOT, "$%.4f", usd) : String.format(Locale.ROOT, "$%.2f", usd);
    }

    // ------------------------------------------------------------------ metrics

    /** Records dollars spent on a summary call. */
    public void spent(double usd) {
        if (meters != null && Double.isFinite(usd) && usd > 0) {
            meters.counter(METER_COST).increment(usd);
        }
    }

    /** Records a run that stopped with a partial summary. */
    public void partial() {
        if (meters != null) {
            meters.counter(METER_PARTIAL).increment();
        }
    }

    /** The settings in force. */
    public DocumentSettings settings() {
        return settings;
    }
}
