/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.DocumentParts.TextPartRef;
import ai.labs.eddi.engine.documents.DocumentStructureService;
import ai.labs.eddi.engine.documents.SummaryCacheKey;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate.Admission;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService;
import ai.labs.eddi.engine.documents.summary.DocumentSummaryService.Estimate;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.engine.documents.summary.SummaryPrompts;
import ai.labs.eddi.engine.documents.summary.SummaryRequest;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Kind;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Node;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.Plan;
import ai.labs.eddi.engine.documents.summary.SummaryTreePlanner.PlanException;
import ai.labs.eddi.engine.memory.TenantCostHolds;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.pricing.SpendOwner;
import ai.labs.eddi.engine.pricing.SystemSpendMeter;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentManifest;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.llm.impl.SummarizationService;
import ai.labs.eddi.modules.llm.impl.SummarizationService.SummarizationResult;
import ai.labs.eddi.modules.llm.pricing.MeteredTokenUsage;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.utils.StringUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Stage 3 of a document job, {@code SUMMARY}: the map-reduce summary of the
 * document, or of the units its request names (WP 4b.2), from the text the
 * {@code STRUCTURE} stage stored — the PDF is never opened here.
 * <p>
 * <b>Calls.</b> Exactly the calls of the {@code SummaryTreePlanner} plan: one
 * per leaf unit, then the reduce calls level by level. Each goes through the
 * existing {@link SummarizationService} with the LLM configuration that
 * {@code documents.large.summary.llm} names, whose secrets resolve with the
 * requesting agent's grants. Not a new orchestrator, and not a task force.
 * <p>
 * <b>Cache and resume.</b> Every result is stored as a {@code SUMMARY} file on
 * the document under its {@link SummaryCacheKey} before the next level starts.
 * A call whose result is stored is never made again: a run that stops and is
 * asked for again repeats no finished call.
 * <p>
 * <b>Cost.</b> Before the first call, the calls still to make are estimated at
 * the model's prices: above {@code maxCostPerDocument} together with what
 * earlier runs of the job spent, or refused by the spend gate (tenant budget,
 * daily user and team ceilings), the run makes no call at all and fails with
 * both numbers. During the run each call is admitted and charged on its own
 * (owner-keyed, {@link SystemSpendMeter}); when the next call would pass the
 * per-document ceiling, the gate refuses it, the job runs out of time or a call
 * fails, the run stops: what is stored stays, and the job fails with a sentence
 * saying how far it got. The tool then shows the finished parts as a partial
 * summary with the pages they cover.
 * <p>
 * <b>Threads.</b> Up to {@code maxParallelUnits} model calls of one level run
 * at once on virtual threads that carry the org binding. They only call the
 * model and need no PDF budget; reading text, admitting, charging, storing and
 * heartbeating stay on the job's own thread, which renews the claim while it
 * waits: slow calls must not let the sweeper take the job for dead and have
 * another node pay for the same calls again.
 * <p>
 * <b>Owner and erasure.</b> The run asks {@link Context#mayPublish()} before it
 * hands text to a model and before every write. Calls that were already made
 * when the claim was lost (the document moved, the user was erased) are charged
 * without the user id, so an erased user gets no new daily counter.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class SummaryStage implements DocumentJobStage {

    private static final Logger LOGGER = Logger.getLogger(SummaryStage.class);

    /** Characters per token, for how much text one leaf call reads at most. */
    static final int CHARS_PER_TOKEN = 4;

    /** What a leaf of pages without extractable text is summarized as, free. */
    static final String NO_TEXT = "(These pages have no extractable text.)";

    /** How often the claim is renewed while model calls run; tests shorten it. */
    Duration heartbeatEvery = Duration.ofSeconds(30);

    /** Makes one summary call. */
    @FunctionalInterface
    public interface Caller {
        SummarizationResult call(String content, String instructions, SummaryModel model, String agentId);
    }

    /** Finds the stored structure of a root under a split. */
    @FunctionalInterface
    public interface Manifests {
        Optional<DocumentManifest> find(String rootRef, String conversationId, SplitConfig split);
    }

    private final DocumentSummaryService summaries;
    private final Manifests manifests;
    private final Caller caller;
    private final Supplier<DocumentSpendGate> spendGate;
    private final Executor executor;

    @Inject
    public SummaryStage(DocumentSummaryService summaries, DocumentStructureService structure, SummarizationService summarizer,
            Instance<DocumentSpendGate> spendGate) {
        this(summaries, structure::availableManifest,
                (content, instructions, model, agentId) -> summarizer.summarizeWithUsage(content, instructions, model.provider(), null,
                        model.parameters(), SecretAccess.agent(agentId)),
                () -> spendGate.isResolvable() ? spendGate.get() : null,
                task -> Thread.ofVirtual().name("document-summary").start(task));
    }

    /**
     * Explicit collaborators (tests).
     *
     * @param executor
     *            runs a model call; {@code Runnable::run} runs it on the caller's
     *            thread. Wrapped to carry the org binding
     */
    public SummaryStage(DocumentSummaryService summaries, Manifests manifests, Caller caller, Supplier<DocumentSpendGate> spendGate,
            Executor executor) {
        this.summaries = summaries;
        this.manifests = manifests;
        this.caller = caller;
        this.spendGate = spendGate;
        this.executor = OrgPropagation.wrap(executor);
    }

    @Override
    public Stage stage() {
        return Stage.SUMMARY;
    }

    @Override
    public Progress run(Context context) throws Exception {
        DocumentJob job = context.job();
        String conversation = context.readingConversation();
        IAttachmentStore store = context.attachments();
        String root = job.rootRef();
        String hash = DocumentSummaryService.requestHashOf(job.configHash()).orElseThrow(() -> new Refused("The job names no summary request."));
        SummaryRequest request = SummaryRequest.find(store, root, hash, conversation)
                .orElseThrow(() -> new Refused("Its summary request is no longer stored; ask for the summary again."));
        SummaryModel model;
        try {
            model = summaries.model(request);
        } catch (SummaryModel.Unusable e) {
            throw new Refused("Summaries are not available: " + StringUtilities.endSentence(e.getMessage()));
        }
        DocumentManifest manifest = manifests.find(root, conversation, request.split())
                .orElseThrow(() -> new Refused("The document's structure is not stored, so it cannot be summarized."));
        Plan plan;
        try {
            plan = DocumentSummaryService.plan(manifest, request);
        } catch (PlanException e) {
            throw new Refused("The summary was not started: " + StringUtilities.endSentence(e.getMessage()));
        }
        Map<String, SummaryCacheKey> keys = new HashMap<>();
        List<Node> pending = new ArrayList<>();
        for (Node node : plan.nodes()) {
            SummaryCacheKey key = DocumentSummaryService.key(request, model, plan, node);
            keys.put(node.id(), key);
            if (!DocumentSummaryService.isCached(store, root, conversation, key)) {
                pending.add(node);
            }
        }
        if (pending.isEmpty()) {
            return context.progress();
        }
        // Not known is not "none": a window that could not be read would be cached as
        // having no text. So a part that cannot be read ends the run.
        List<int[]> unread = DocumentParts.readUnreadWindows(store, root, conversation);
        int outputTokens = request.leafOutputTokens();
        double ceiling = request.maxCostPerDocument();
        Estimate estimate = DocumentSummaryService.estimate(plan, model, outputTokens, pending::contains, false);
        // What earlier runs of this job spent counts against the same ceiling.
        double prior = context.progress().costUsd();
        // The guard the acceptance names: over the ceiling, not one model call.
        if (prior + estimate.usd() > ceiling) {
            throw new Refused("The summary was not started: its " + DocumentSummaryService.modelCalls(pending.size()) + " would cost about "
                    + estimate.formatted()
                    + (prior > 0 ? " on top of " + DocumentSummaryService.formatUsd(prior) + " already spent" : "")
                    + ", above the per-document ceiling of " + DocumentSummaryService.formatUsd(ceiling)
                    + " (documents.large.summary.maxCostPerDocument). Summarize fewer units, or raise the ceiling.");
        }
        SpendOwner owner = new SpendOwner(job.ownerKey(), job.actingAs().userId(), null, job.actingAs().tenantId());
        Admission admitted = admit(owner, estimate.usd());
        if (admitted != null && !admitted.admitted()) {
            throw new Refused("The summary was not started: " + message(admitted) + ".");
        }

        Progress progress = context.progress();
        Map<String, String> results = new HashMap<>();
        double spent = prior;
        int done = 0;
        String stop = null;
        int parallel = Math.max(1, request.maxParallelUnits());
        levels : for (int level = 0; level <= plan.levels(); level++) {
            List<Node> atLevel = new ArrayList<>();
            for (Node node : pending) {
                if (node.level() == level) {
                    atLevel.add(node);
                }
            }
            for (int from = 0; from < atLevel.size(); from += parallel) {
                if (context.stopped()) {
                    return context.progress();
                }
                try {
                    context.checkTime();
                } catch (Refused late) {
                    // Its own reason, which says whether a later run continues.
                    summaries.partial();
                    throw late;
                }
                // Held against the tenant's hard ceiling until the batch is charged.
                TenantCostHolds holds = new TenantCostHolds();
                try {
                    Map<Node, String> contents = new LinkedHashMap<>();
                    double batchEstimate = 0.0;
                    for (Node node : atLevel.subList(from, Math.min(atLevel.size(), from + parallel))) {
                        String content = content(store, root, conversation, request, plan, keys, results, unread, node);
                        if (content == null) {
                            // pages without text, or not read: stored as such, without a call
                            contents.put(node, null);
                            continue;
                        }
                        double callEstimate = DocumentSummaryService.estimate(plan, model, outputTokens, node::equals, false).usd();
                        if (spent + batchEstimate + callEstimate > ceiling) {
                            stop = "the next call would pass the per-document ceiling of " + DocumentSummaryService.formatUsd(ceiling)
                                    + " (documents.large.summary.maxCostPerDocument)";
                            break;
                        }
                        Admission call = admit(owner, callEstimate, holds);
                        if (call != null && !call.admitted()) {
                            stop = message(call);
                            break;
                        }
                        batchEstimate += callEstimate;
                        contents.put(node, content);
                    }
                    // The document may have moved to a library or been deleted since the last
                    // batch: its text then goes to no model.
                    if (!context.mayPublish()) {
                        return context.progress();
                    }
                    Map<Node, CompletableFuture<SummarizationResult>> calls = new LinkedHashMap<>();
                    for (Map.Entry<Node, String> entry : contents.entrySet()) {
                        Node node = entry.getKey();
                        if (entry.getValue() == null) {
                            String notRead = DocumentParts.unreadPages(unread, node.firstPage(), node.lastPage());
                            calls.put(node, CompletableFuture
                                    .completedFuture(new SummarizationResult(notRead != null ? notReadText(notRead) : NO_TEXT, 0, 0)));
                            continue;
                        }
                        String instructions = DocumentSummaryService.instructions(request, node);
                        calls.put(node,
                                CompletableFuture.supplyAsync(() -> caller.call(entry.getValue(), instructions, model, request.agentId()), executor));
                    }
                    boolean failed = false;
                    double batchSpent = 0.0;
                    await(context, progress, calls.values());
                    // Every call that was made is paid for, also when the run may no longer
                    // publish; then without the user, who may just have been erased. A run
                    // stopped because a check could not be made charges the user only when
                    // the claim can be read now and is still held.
                    boolean publish = context.mayPublish();
                    SpendOwner payer = publish || context.unchecked()
                            ? owner
                            : new SpendOwner(owner.ownerKey(), null, owner.teamSpaceId(), owner.tenantId());
                    Map<Node, String> texts = new LinkedHashMap<>();
                    for (Map.Entry<Node, CompletableFuture<SummarizationResult>> call : calls.entrySet()) {
                        Node node = call.getKey();
                        SummarizationResult result;
                        try {
                            result = call.getValue().get();
                        } catch (ExecutionException | CancellationException e) {
                            LOGGER.warnf("A summary call of document job %s failed: %s", sanitize(job.id()),
                                    sanitize(String
                                            .valueOf(e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName())));
                            failed = true;
                            continue;
                        }
                        if (contents.get(node) != null) {
                            double usd = SystemSpendMeter.charge(payer, "document summary " + node.pages(), null, usage(result, model),
                                    "document summary");
                            batchSpent += usd;
                            summaries.spent(usd);
                        }
                        String text = result.summary();
                        if (text == null || text.isBlank()) {
                            failed = true;
                            continue;
                        }
                        texts.put(node, text);
                    }
                    // On the job before any result can be seen: a run that dies from here on
                    // leaves what it paid counted against the ceiling.
                    spent += batchSpent;
                    progress = new Progress(progress.windowsDone(), progress.failedWindows(), progress.pagesDone(), progress.pagesTotal(),
                            progress.costUsd() + batchSpent);
                    if (!context.heartbeat(progress)) {
                        return context.progress();
                    }
                    AttachmentStoreException mayPass = null;
                    boolean refused = false;
                    for (Map.Entry<Node, String> made : texts.entrySet()) {
                        Node node = made.getKey();
                        if (!context.mayPublish()) {
                            return context.progress();
                        }
                        try {
                            DocumentSummaryService.store(store, root, conversation, keys.get(node.id()), made.getValue());
                        } catch (AttachmentStoreException e) {
                            LOGGER.warnf("A summary part of document job %s could not be stored: %s", sanitize(job.id()),
                                    e.getClass().getSimpleName());
                            if (StoreFailure.of(e, false).filter(StoreFailure::mayPass).isPresent()) {
                                mayPass = e;
                            } else {
                                refused = true;
                            }
                            continue;
                        }
                        results.put(node.id(), made.getValue());
                        context.windowStored(); // a later run continues after it
                        done++;
                    }
                    if (refused) {
                        // Before what may pass: another run would pay for the refused part again.
                        stop = "the store refused a part of it";
                    } else if (mayPass != null) {
                        throw mayPass; // the store's trouble, not the model's: the job waits
                    }
                    if (failed && stop == null) {
                        stop = "a model call failed or returned nothing";
                    }
                } finally {
                    release(owner, holds);
                }
                if (stop != null) {
                    break levels;
                }
            }
        }
        if (stop != null) {
            summaries.partial();
            throw new Refused("The summary stopped after " + done + " of " + DocumentSummaryService.modelCalls(pending.size()) + ": " + stop
                    + ". The finished parts are kept and reused when the summary is asked for again.");
        }
        return progress;
    }

    /**
     * Waits until every call has ended, however it ended, renewing the claim every
     * {@link #heartbeatEvery}. A lost claim does not cut the wait short: the calls
     * run on and have to be paid for.
     */
    private void await(Context context, Progress progress, Collection<CompletableFuture<SummarizationResult>> calls) throws InterruptedException {
        CompletableFuture<Void> all = CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new));
        while (!all.isDone()) {
            try {
                all.get(heartbeatEvery.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                context.heartbeat(progress);
            } catch (ExecutionException | CancellationException e) {
                return; // each call's own outcome is read by the caller
            }
        }
    }

    /** What a leaf whose pages could not be read is summarized as. */
    static String notReadText(String pages) {
        return "(Pages " + pages + " could not be read from the PDF.)";
    }

    /**
     * What one call reads: a leaf's page text between the markers, with a line
     * naming the pages a job could not read ({@code null} when the pages have no
     * text at all), or a reduce's inputs' summaries.
     */
    private static String content(IAttachmentStore store, String root, String conversation, SummaryRequest request, Plan plan,
                                  Map<String, SummaryCacheKey> keys, Map<String, String> results, List<int[]> unread, Node node)
            throws Exception {
        if (node.kind() == Kind.LEAF) {
            long maxChars = (long) request.split().maxUnitTokens() * CHARS_PER_TOKEN * 2;
            String text = pageText(store, root, conversation, node.firstPage(), node.lastPage(), maxChars);
            if (text.isBlank()) {
                return null;
            }
            String notRead = DocumentParts.unreadPages(unread, node.firstPage(), node.lastPage());
            return SummaryPrompts.leafContent(notRead == null ? text : text + "\n" + notReadText(notRead));
        }
        List<SummaryPrompts.Part> parts = new ArrayList<>();
        for (String input : node.inputs()) {
            Node in = plan.node(input).orElseThrow();
            String text = results.get(input);
            if (text == null) {
                text = DocumentSummaryService.cached(store, root, conversation, keys.get(input))
                        .orElseThrow(() -> new Refused("A finished summary part could not be read back."));
            }
            parts.add(new SummaryPrompts.Part(in.pages(), text));
        }
        return SummaryPrompts.reduceContent(parts);
    }

    /**
     * The stored text of pages {@code first..last}, read part by part from the
     * stream, at most {@code maxChars} characters.
     */
    static String pageText(IAttachmentStore store, String root, String conversation, int first, int last, long maxChars) throws Exception {
        StringBuilder text = new StringBuilder();
        for (TextPartRef part : DocumentParts.textParts(store, root, conversation)) {
            if (part.lastPage() < first || part.firstPage() > last || text.length() >= maxChars) {
                continue;
            }
            try (InputStream in = store.open(part.storageRef(), conversation)) {
                DocumentParts.readText(in, part, (page, block) -> {
                    if (page < first || page > last || text.length() >= maxChars || block == null || block.isBlank()) {
                        return;
                    }
                    if (!text.isEmpty()) {
                        text.append('\n');
                    }
                    text.append(block, 0, (int) Math.min(block.length(), maxChars - text.length()));
                });
            }
        }
        return text.toString();
    }

    /** Admits an estimate through the spend gate; {@code null} without a gate. */
    private Admission admit(SpendOwner owner, double estimateUsd) {
        DocumentSpendGate gate = spendGate.get();
        return gate == null ? null : gate.admit(owner, estimateUsd);
    }

    /** As {@link #admit}, holding the estimate until {@link #release}. */
    private Admission admit(SpendOwner owner, double estimateUsd, TenantCostHolds holds) {
        DocumentSpendGate gate = spendGate.get();
        return gate == null ? null : gate.admit(owner, estimateUsd, holds);
    }

    private void release(SpendOwner owner, TenantCostHolds holds) {
        DocumentSpendGate gate = spendGate.get();
        if (gate != null) {
            gate.releaseHolds(owner, holds);
        }
    }

    private static String message(Admission admission) {
        String text = admission.message() != null ? admission.message().strip() : "its spend was not admitted";
        return text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
    }

    /** What a call is charged with: its reported usage, priced as its model. */
    static Map<String, Object> usage(SummarizationResult result, SummaryModel model) {
        Map<String, Object> usage = new HashMap<>(result.tokenUsage());
        usage.putIfAbsent(MeteredTokenUsage.PRICING_MODEL, model.pricingModel());
        return usage;
    }
}
