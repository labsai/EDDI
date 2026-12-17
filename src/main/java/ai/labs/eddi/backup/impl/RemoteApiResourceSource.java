/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.RestUtilities;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads agent resource data from a remote EDDI instance's REST API. Produces
 * the same {@link IResourceSource} data records as {@link ZipResourceSource},
 * enabling the same {@link StructuralMatcher} and {@link UpgradeExecutor}
 * pipeline to work for live instance-to-instance sync.
 * <p>
 * This class is NOT a CDI bean — it's constructed per-sync-request with the
 * remote instance's base URL, agent ID, and authentication credentials.
 * <p>
 * <b>Security:</b> The bearer token is passed in each HTTP request's
 * {@code Authorization} header and is never persisted. The token comes from the
 * calling endpoint's {@code X-Source-Authorization} header.
 * <p>
 * <b>Every document is scrubbed as it is read.</b> The store endpoints answer
 * with the raw configuration, credentials included — unlike the export, which
 * runs everything through the secret scrubber on the way out. Reading them
 * as-is put the source's plaintext secrets into the preview (shown in the
 * operator's browser) and then wrote them into the target, replacing its own.
 * The scrubber is applied here, before anything else sees the content, so a
 * live sync hands the matcher exactly what an export archive would: a
 * placeholder the target's own value is put back into.
 *
 * <h3>Remote API endpoints used</h3>
 *
 * <pre>
 * GET  {baseUrl}/agentstore/agents/descriptors         → list agents
 * GET  {baseUrl}/agentstore/agents/{id}?version=N      → read agent config
 * GET  {baseUrl}/workflowstore/workflows/{id}?version=N → read workflow config
 * GET  {baseUrl}/llmstore/llms/{id}?version=N           → read LLM config
 * GET  {baseUrl}/rulestore/rulesets/{id}?version=N      → read behavior config
 * GET  {baseUrl}/apicallstore/apicalls/{id}?version=N   → read API calls config
 * etc. for all extension types
 * GET  {baseUrl}/snippetstore/snippets/descriptors      → list snippets
 * GET  {baseUrl}/snippetstore/snippets/{id}?version=N   → read snippet
 * </pre>
 *
 * @since 6.0.0
 */
public class RemoteApiResourceSource implements IResourceSource {

    private static final Logger LOGGER = Logger.getLogger(RemoteApiResourceSource.class);

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /**
     * Downloading an archive is a bulk transfer, not a config read, so it gets its
     * own budget: a large agent over a slow link must not fail on the per-request
     * timeout that a single JSON document is sized for.
     */
    private static final Duration ARCHIVE_DOWNLOAD_TIMEOUT = Duration.ofMinutes(5);

    /**
     * The largest export archive a first-time sync will take from a remote.
     * <p>
     * The body is read into memory before it is imported, so without a bound a
     * source that is compromised — or simply wrong about what it is serving —
     * decides how much heap this instance allocates. 256 MB is far above any real
     * agent archive (a large one is single-digit MB) and far below a heap.
     */
    private static final long MAX_ARCHIVE_BYTES = 256L * 1024 * 1024;

    /**
     * Cap on every JSON document a live sync reads from the source (descriptor
     * listings, agent/workflow/extension configs). See {@link #sendJson}.
     */
    static final String MAX_RESPONSE_BYTES_PROPERTY = "eddi.backup.sync.max-response-bytes";
    static final long DEFAULT_MAX_RESPONSE_BYTES = 16L * 1024 * 1024;

    /** The {@code "resource": "eddi://…"} field of a descriptor listing entry. */
    private static final Pattern RESOURCE_FIELD = Pattern.compile("\"resource\"\s*:\s*\"([^\"]+)\"");

    private final String baseUrl;
    private final String agentId;
    private final Integer agentVersion;
    private final String authToken;
    private final IJsonSerialization jsonSerialization;
    private final OutboundHttp http;
    /**
     * Applied by the facade to every request — see
     * {@link SourceUrlValidator#connectPolicy}.
     */
    private final SsrfPolicy peerSsrf;
    /** Applied to every configuration document read — see the class comment. */
    private final UnaryOperator<String> secretScrubber;
    /** What the operator should know about this source; see {@link #warnings()}. */
    private final List<String> warnings = new ArrayList<>();

    // Lazily loaded and cached
    private AgentSourceData agentData;
    private List<WorkflowSourceData> workflowDataList;
    private List<SnippetSourceData> snippetDataList;

    /**
     * Descriptor listings already fetched from the remote instance, keyed by
     * descriptors path. A listing is unpaged ({@code limit=0}) and returns every
     * descriptor of that type in the whole remote deployment, so fetching it once
     * per workflow and once per extension — purely to fill a display name — turned
     * a single preview into dozens of full downloads.
     * <p>
     * An instance of this class serves exactly one sync request on one thread, so a
     * plain HashMap is enough.
     */
    private final Map<String, Map<String, String>> descriptorNamesByPath = new HashMap<>();

    /**
     * @param secretScrubber
     *            applied to every configuration document before it leaves this
     *            class — normally {@code SecretScrubber::scrubJson}. Required: a
     *            live sync that does not scrub hands the source's credentials to
     *            the preview and the target.
     */
    public RemoteApiResourceSource(String baseUrl, String agentId, Integer agentVersion,
            String authToken, IJsonSerialization jsonSerialization, UnaryOperator<String> secretScrubber, OutboundHttp http) {
        this(baseUrl, agentId, agentVersion, authToken, jsonSerialization, secretScrubber, http, SsrfPolicy.NONE);
    }

    /**
     * @param peerSsrf
     *            what {@link SourceUrlValidator#connectPolicy} answered for this
     *            source; the facade applies it to every request. The constructor
     *            without it uses {@link SsrfPolicy#NONE} and is for tests against a
     *            loopback server
     */
    public RemoteApiResourceSource(String baseUrl, String agentId, Integer agentVersion,
            String authToken, IJsonSerialization jsonSerialization, UnaryOperator<String> secretScrubber, OutboundHttp http,
            SsrfPolicy peerSsrf) {
        this.peerSsrf = Objects.requireNonNull(peerSsrf, "peerSsrf");
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.agentId = agentId;
        this.agentVersion = agentVersion;
        this.authToken = authToken;
        this.jsonSerialization = jsonSerialization;
        this.secretScrubber = Objects.requireNonNull(secretScrubber, "secretScrubber");
        this.http = Objects.requireNonNull(http, "http");
    }

    /**
     * Re-throws a size-cap refusal from a catch block that otherwise tolerates a
     * failed read. Those blocks skip what they cannot read — a workflow, an
     * extension, a snippet, a display name — and the upgrade then works from
     * incomplete source data, where a missing workflow reads as one the source
     * removed. A response this instance refused for its size is not "unreadable",
     * it is a source this instance will not sync from: the whole sync fails (502).
     * The same holds for a sync that ran out of requests
     * ({@link RequestBudgetExceededException}).
     */
    static void rethrowIfTooLarge(Exception e) {
        if (e instanceof RequestBudgetExceededException exhausted) {
            throw exhausted;
        }
        if (isTooLarge(e)) {
            throw e instanceof RemoteReadException remote ? remote : new RemoteReadException(e.getMessage(), e);
        }
    }

    /** Whether a failed read was the response-size cap, wherever in the chain. */
    static boolean isTooLarge(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof BodyTooLargeException) {
                return true;
            }
            if (cause.getCause() == cause) {
                return false;
            }
        }
        return false;
    }

    /*
     * Every JSON document is read from the source as text and refused once it
     * passes the cap: a declared Content-Length over it before anything is read,
     * otherwise the moment it is crossed. A compromised source, or one simply wrong
     * about what it serves, must not decide how much of this instance's heap one
     * sync request takes. See sendJson.
     */

    /** What a size-cap refusal says, naming the property that sets the cap. */
    static String tooLargeMessage(long maxBytes) {
        return "the response is larger than this instance accepts from a sync source (" + maxBytes + " bytes, "
                + MAX_RESPONSE_BYTES_PROPERTY + ")";
    }

    /**
     * Reads one JSON document. A size-cap refusal is re-thrown with a message that
     * names {@value #MAX_RESPONSE_BYTES_PROPERTY}, the knob an operator would turn;
     * the facade's own exception stays in the chain, which is what
     * {@link #isTooLarge} looks for.
     */
    static OutboundResponse<String> sendJson(OutboundHttp http, OutboundRequest request) throws IOException, InterruptedException {
        long cap = maxResponseBytes();
        try {
            // codeql[java/ssrf] False Positive: the base URL was approved by
            // SourceUrlValidator; connecting to a user-provided remote EDDI instance is
            // the feature
            return http.send(request, BodyMode.string(cap, BodyMode.OnOverflow.FAIL));
        } catch (BodyTooLargeException e) {
            throw new IOException(tooLargeMessage(cap), e);
        }
    }

    /**
     * A request to the source instance. {@link Profile#INTERNAL_PEER}:
     * {@link SourceUrlValidator} already approved the base URL, so the facade adds
     * no SSRF check, and no redirect is ever followed — a source answering 3xx can
     * never bounce the caller's bearer at an address of its choosing; the hop
     * surfaces as a non-200 status and the read fails.
     */
    static OutboundRequest.Builder peerRequest(URI uri, Duration timeout, String authToken) {
        return peerRequest(uri, timeout, authToken, SsrfPolicy.NONE);
    }

    /**
     * As above, with the SSRF policy the facade re-checks the target with right
     * before sending — see {@link SourceUrlValidator#connectPolicy}.
     */
    static OutboundRequest.Builder peerRequest(URI uri, Duration timeout, String authToken, SsrfPolicy ssrf) {
        OutboundRequest.Builder builder = OutboundRequest.builder(Profile.INTERNAL_PEER, uri)
                .ssrf(ssrf)
                .redirects(RedirectPolicy.NEVER)
                .timeout(timeout);
        if (authToken != null && !authToken.isBlank()) {
            builder.header("Authorization", authToken);
        }
        return builder;
    }

    /**
     * {@value #MAX_RESPONSE_BYTES_PROPERTY}, read per sync: this class is
     * constructed per request, not injected. Falls back to the default outside a
     * configured runtime (plain unit tests) or on a value that is not a positive
     * number.
     */
    static long maxResponseBytes() {
        try {
            long configured = ConfigProvider.getConfig().getOptionalValue(MAX_RESPONSE_BYTES_PROPERTY, Long.class)
                    .orElse(DEFAULT_MAX_RESPONSE_BYTES);
            return configured > 0 ? configured : DEFAULT_MAX_RESPONSE_BYTES;
        } catch (RuntimeException e) {
            return DEFAULT_MAX_RESPONSE_BYTES;
        }
    }

    /** Visible for testing — no scrubbing. */
    RemoteApiResourceSource(String baseUrl, String agentId, Integer agentVersion,
            String authToken, IJsonSerialization jsonSerialization, OutboundHttp http) {
        this(baseUrl, agentId, agentVersion, authToken, jsonSerialization, UnaryOperator.identity(), http);
    }

    /**
     * Reads a configuration document and scrubs it before anything else sees it.
     * Everything this class hands out goes through here, not {@link #httpGet}.
     */
    private String readDocument(String path) throws IOException {
        String cached = documentsByPath.get(path);
        if (cached != null) {
            return cached;
        }
        RuntimeException failed = failuresByPath.get(path);
        if (failed != null) {
            throw failed;
        }
        String json;
        try {
            json = httpGet(path);
        } catch (RemoteReadException e) {
            // Remembered like a success: the callers skip a document they cannot read
            // and carry on, so a source repeating one failing reference — across
            // workflows, steps or snippet descriptors — would otherwise be asked for
            // it again every time.
            failuresByPath.put(path, e);
            throw e;
        }
        String scrubbed;
        try {
            scrubbed = json == null ? null : secretScrubber.apply(json);
        } catch (RuntimeException e) {
            // A document the scrubber refuses (one it cannot parse) is a failed read
            // too, and remembered as one for the same reason.
            failuresByPath.put(path, e);
            throw e;
        }
        if (scrubbed != null) {
            documentsByPath.put(path, scrubbed);
        }
        return scrubbed;
    }

    /** The reads that failed, by path, so a repeated reference is not retried. */
    private final Map<String, RuntimeException> failuresByPath = new HashMap<>();

    /**
     * The most requests one sync sends to its source:
     * {@value #MAX_REQUESTS_PROPERTY}, default {@value #DEFAULT_MAX_REQUESTS}. Each
     * read is cached, but the number of distinct documents is the source's to
     * decide — a snippet listing of nameless descriptors, or workflows naming
     * thousands of distinct resources, each of which the sync would fetch in turn
     * while holding a request worker. A real agent needs a few hundred.
     */
    static final String MAX_REQUESTS_PROPERTY = "eddi.backup.sync.max-requests";
    static final int DEFAULT_MAX_REQUESTS = 10_000;

    private final int maxRequests = maxRequests();
    private int requestsSent;

    /**
     * The most UTF-8 response-body bytes one sync reads from its source, all
     * requests together, error bodies included:
     * {@value #MAX_TOTAL_RESPONSE_BYTES_PROPERTY}. Every document read is kept for
     * the rest of the sync ({@link #documentsByPath}), so the per-response cap
     * times the request budget — 16 MiB times 10,000 — was the only bound on the
     * heap one sync could take, and a source serving many large documents decided
     * it. Counted as the UTF-8 length of each body, so a non-ASCII character costs
     * up to three bytes of it, not one.
     * <p>
     * Unset, the budget follows the heap ({@link #defaultMaxTotalResponseBytes}):
     * {@value #DEFAULT_MAX_TOTAL_RESPONSE_BYTES} at most, and no more than one
     * thirty-second of the JVM's maximum heap. A fixed 256 MiB times the four
     * operations a node admits at once was more than a small heap holds, and the
     * documents are held decoded and parsed, which takes several times their size
     * on the wire.
     */
    static final String MAX_TOTAL_RESPONSE_BYTES_PROPERTY = "eddi.backup.sync.max-total-response-bytes";
    static final long DEFAULT_MAX_TOTAL_RESPONSE_BYTES = 256L * 1024 * 1024;
    /** The share of the maximum heap the default budget may take: 1/32. */
    static final int DEFAULT_BUDGET_HEAP_DIVISOR = 32;

    /**
     * How long one sync, or one batch of sync previews, may go on reading its
     * source, from its first read to its last: {@value #MAX_DURATION_PROPERTY},
     * default 10 minutes. How long a sync runs was the source's to decide — up to
     * {@value #MAX_REQUESTS_PROPERTY} requests of up to 30 seconds each — and it
     * holds one of the node's few import slots ({@code BackupConcurrencyGate}) all
     * the while, so four sources answering just under the timeout kept every
     * import, preview and remote listing on the node refused for days. Past the
     * deadline no further request is sent, and a request in flight is cut off at
     * it.
     */
    static final String MAX_DURATION_PROPERTY = "eddi.backup.sync.max-duration";
    static final Duration DEFAULT_MAX_DURATION = Duration.ofMinutes(10);

    private ResponseBudget responseBudget = ResponseBudget.configured();

    /** For tests: the total budget, so it can be crossed without megabytes. */
    RemoteApiResourceSource withMaxTotalResponseBytes(long maxBytes) {
        this.responseBudget = new ResponseBudget(maxBytes);
        return this;
    }

    /** For tests: the deadline on a clock the test moves. */
    RemoteApiResourceSource withMaxDuration(Duration maxDuration, LongSupplier nanoClock) {
        this.responseBudget = new ResponseBudget(responseBudget.maxBytes(), maxDuration, nanoClock);
        return this;
    }

    /**
     * Draws this source's reads from {@code budget} instead of a budget of its own.
     * A batch preview opens one source per mapping and keeps every preview, with
     * the source documents in it, until the batch ends, so a budget per source
     * bounded each mapping but not what the batch holds.
     */
    RemoteApiResourceSource sharing(ResponseBudget budget) {
        this.responseBudget = Objects.requireNonNull(budget, "budget");
        return this;
    }

    /**
     * What one sync, or one batch of sync previews, may read from its source: the
     * response bytes, and the time it may spend reading them, counted from when the
     * budget was created. Not thread-safe: the sources sharing one read one after
     * another.
     */
    static final class ResponseBudget {
        private final long maxBytes;
        private long bytesRead;
        private final Duration maxDuration;
        private final LongSupplier nanoClock;
        private final long startedNanos;

        ResponseBudget(long maxBytes) {
            this(maxBytes, configuredMaxDuration(), System::nanoTime);
        }

        ResponseBudget(long maxBytes, Duration maxDuration, LongSupplier nanoClock) {
            this.maxBytes = maxBytes;
            this.maxDuration = maxDuration;
            this.nanoClock = nanoClock;
            this.startedNanos = nanoClock.getAsLong();
        }

        Duration maxDuration() {
            return maxDuration;
        }

        /**
         * The timeout for the next request to {@code source}: {@code perRequest}, or
         * what is left until the deadline when that is less.
         *
         * @throws RequestBudgetExceededException
         *             the deadline has passed — the whole sync fails, as for the
         *             request and byte budgets: skipping one document would let an
         *             upgrade read the rest as removed
         */
        Duration timeoutFor(Duration perRequest, Object source) {
            long left = maxDuration.toNanos() - (nanoClock.getAsLong() - startedNanos);
            if (left <= 0) {
                throw new RequestBudgetExceededException("The sync stopped after reading from " + source + " for " + maxDuration.toSeconds()
                        + " seconds (" + MAX_DURATION_PROPERTY + "): the source answers more slowly than this instance waits for one sync");
            }
            return left < perRequest.toNanos() ? Duration.ofNanos(left) : perRequest;
        }

        /** A budget of {@code eddi.backup.sync.max-total-response-bytes}. */
        static ResponseBudget configured() {
            return new ResponseBudget(maxTotalResponseBytes());
        }

        /** Whether every byte of it has been read. */
        boolean exhausted() {
            return bytesRead >= maxBytes;
        }

        long maxBytes() {
            return maxBytes;
        }

        long bytesRead() {
            return bytesRead;
        }

        /** What may still be read, never negative. */
        long remaining() {
            return Math.max(0L, maxBytes - bytesRead);
        }

        /** Counts {@code bytes} as read; whether the budget is now exceeded. */
        boolean charge(long bytes) {
            bytesRead += bytes;
            return bytesRead > maxBytes;
        }
    }

    static long maxTotalResponseBytes() {
        long byHeap = defaultMaxTotalResponseBytes(Runtime.getRuntime().maxMemory());
        try {
            long configured = ConfigProvider.getConfig().getOptionalValue(MAX_TOTAL_RESPONSE_BYTES_PROPERTY, Long.class).orElse(byHeap);
            return configured > 0 ? configured : byHeap;
        } catch (RuntimeException e) {
            return byHeap;
        }
    }

    /**
     * The total budget when {@value #MAX_TOTAL_RESPONSE_BYTES_PROPERTY} is not set:
     * {@value #DEFAULT_MAX_TOTAL_RESPONSE_BYTES} bytes, or one
     * {@value #DEFAULT_BUDGET_HEAP_DIVISOR}th of {@code maxHeapBytes} when that is
     * less — never below the cap on one response, so a document that may be read at
     * all can still be. A heap of unknown size ({@code Long.MAX_VALUE}, as the JVM
     * reports "no limit") counts as large.
     */
    static long defaultMaxTotalResponseBytes(long maxHeapBytes) {
        if (maxHeapBytes <= 0 || maxHeapBytes == Long.MAX_VALUE) {
            return DEFAULT_MAX_TOTAL_RESPONSE_BYTES;
        }
        long byHeap = Math.min(DEFAULT_MAX_TOTAL_RESPONSE_BYTES, maxHeapBytes / DEFAULT_BUDGET_HEAP_DIVISOR);
        return Math.max(byHeap, DEFAULT_MAX_RESPONSE_BYTES);
    }

    static Duration configuredMaxDuration() {
        try {
            Duration configured = ConfigProvider.getConfig().getOptionalValue(MAX_DURATION_PROPERTY, Duration.class)
                    .orElse(DEFAULT_MAX_DURATION);
            return configured.isZero() || configured.isNegative() ? DEFAULT_MAX_DURATION : configured;
        } catch (RuntimeException e) {
            return DEFAULT_MAX_DURATION;
        }
    }

    static int maxRequests() {
        try {
            int configured = ConfigProvider.getConfig().getOptionalValue(MAX_REQUESTS_PROPERTY, Integer.class)
                    .orElse(DEFAULT_MAX_REQUESTS);
            return configured > 0 ? configured : DEFAULT_MAX_REQUESTS;
        } catch (RuntimeException e) {
            return DEFAULT_MAX_REQUESTS;
        }
    }

    /**
     * Every document this source has read, by path — and every path carries its
     * version, so an entry never goes stale. A workflow or a resource the source
     * agent names more than once used to be fetched again for every occurrence,
     * which let a small remote document multiply one preview into thousands of
     * sequential requests.
     */
    private final Map<String, String> documentsByPath = new HashMap<>();

    @Override
    public List<String> warnings() {
        readSnippets();
        return List.copyOf(warnings);
    }

    @Override
    public AgentSourceData readAgent() {
        if (agentData != null)
            return agentData;

        try {
            // Resolve version if not specified
            int version = agentVersion != null ? agentVersion : resolveLatestAgentVersion();

            // One path segment, encoded as exportAgentArchive encodes it: concatenated
            // raw, an id with "../" in it resolved to another path on the source.
            String agentJson = readDocument("/agentstore/agents/" + encodePathSegment(agentId) + "?version=" + version);
            AgentConfiguration config = jsonSerialization.deserialize(agentJson, AgentConfiguration.class);

            String agentName = readRemoteDescriptorName("/agentstore/agents/descriptors", agentId);

            agentData = new AgentSourceData(agentId, agentName, config);
            return agentData;
        } catch (Exception e) {
            throw new RemoteReadException("Failed to read agent from remote instance " + baseUrl + ": " + e.getMessage(), e);
        }
    }

    @Override
    public List<WorkflowSourceData> readWorkflows() {
        if (workflowDataList != null)
            return workflowDataList;

        AgentSourceData agent = readAgent();
        workflowDataList = new ArrayList<>();

        List<URI> workflowUris = agent.config().getWorkflows();
        IResourceSource.requireWorkflowCountWithinLimit(workflowUris);
        // One parsed copy per workflow the agent names, however often it names it.
        Map<String, WorkflowSourceData> readByIdentity = new HashMap<>();
        for (int i = 0; i < workflowUris.size(); i++) {
            if (Thread.currentThread().isInterrupted()) {
                // Per-workflow failures are tolerated, a cancellation is not: carrying on
                // would keep hitting the remote instance after the thread was asked to stop
                // and report a truncated read as a complete one.
                throw new RemoteReadException("Interrupted while reading workflows from remote " + baseUrl);
            }
            try {
                WorkflowSourceData wfData = IResourceSource.atPosition(readByIdentity, workflowUris.get(i), i, this::readSingleWorkflow);
                if (wfData != null) {
                    workflowDataList.add(wfData);
                }
            } catch (Exception e) {
                rethrowIfTooLarge(e);
                LOGGER.warnf(e, "Failed to read workflow %d from remote %s", i, LogSanitizer.sanitize(baseUrl));
            }
        }

        return workflowDataList;
    }

    /**
     * The snippets <em>this agent</em> references, as {@link IResourceSource}
     * specifies — not every snippet the remote instance holds.
     * <p>
     * The remote store has no per-agent snippet listing, so the names come from the
     * agent's own configuration documents, exactly as {@code RestExportService}
     * decides what to put in an archive. Reading the whole store instead offered
     * the operator every snippet on the source as a CREATE, so promoting one agent
     * proposed copying a staging instance's entire snippet library — unreleased
     * drafts and other teams' snippets included — into production.
     */
    @Override
    public List<SnippetSourceData> readSnippets() {
        if (snippetDataList != null)
            return snippetDataList;
        snippetDataList = new ArrayList<>();

        Set<String> referencedNames = SnippetReferences.namesIn(configDocumentsForSnippetScan());
        if (referencedNames.isEmpty()) {
            return snippetDataList;
        }

        try {
            // The store is listed in full because that is the only listing there is;
            // what is downloaded and offered is then narrowed to the referenced names.
            String descriptorsJson = httpGet("/snippetstore/snippets/descriptors?index=0&limit=0");
            DocumentDescriptor[] descriptors = jsonSerialization.deserialize(descriptorsJson, DocumentDescriptor[].class);
            if (descriptors == null)
                return snippetDataList;

            // Keyed by name, and a later entry replaces an earlier one: the listing is
            // in the same order PromptSnippetService reads it, and that is its rule
            // too, so the snippet offered is the one the source's templates render.
            // Offering every snippet that shares a name wrote each of them, in turn,
            // over the target's single copy — the last write won by accident and the
            // version history churned on every sync.
            Map<String, SnippetSourceData> byName = new LinkedHashMap<>();
            Map<String, Integer> sharing = new LinkedHashMap<>();
            for (DocumentDescriptor desc : descriptors) {
                try {
                    IResourceId resId = RestUtilities.extractResourceId(desc.getResource());
                    if (resId == null)
                        continue;

                    // Skip the download when the descriptor already proves it is not one
                    // of ours. A descriptor with no name still has to be read, because
                    // the name that matters lives on the snippet itself.
                    String descriptorName = desc.getName();
                    if (descriptorName != null && !descriptorName.isBlank() && !referencedNames.contains(descriptorName)) {
                        continue;
                    }

                    String snippetJson = readDocument("/snippetstore/snippets/" + resId.getId() + "?version=" + resId.getVersion());
                    PromptSnippet snippet = jsonSerialization.deserialize(snippetJson, PromptSnippet.class);

                    if (snippet != null && snippet.getName() != null && referencedNames.contains(snippet.getName())) {
                        byName.put(snippet.getName(), new SnippetSourceData(resId.getId(), snippet.getName(), snippet));
                        sharing.merge(snippet.getName(), 1, Integer::sum);
                    }
                } catch (Exception e) {
                    rethrowIfTooLarge(e);
                    LOGGER.debugf("Could not read remote snippet %s: %s",
                            LogSanitizer.sanitize(desc.getName()), LogSanitizer.sanitize(e.getMessage()));
                }
            }
            snippetDataList.addAll(byName.values());
            sharing.forEach((name, count) -> {
                if (count > 1) {
                    warnings.add(count + " snippets on the source are named '" + name + "'. Only the one its templates"
                            + " render (" + byName.get(name).sourceId() + ") is synced — give each snippet a unique name.");
                }
            });
        } catch (Exception e) {
            rethrowIfTooLarge(e);
            LOGGER.warnf("Failed to read snippets from remote %s: %s",
                    LogSanitizer.sanitize(baseUrl), LogSanitizer.sanitize(e.getMessage()));
        }

        return snippetDataList;
    }

    /**
     * Everything a snippet reference could be written in: the agent document and,
     * for every workflow, the workflow document and each of its extension configs.
     */
    private List<String> configDocumentsForSnippetScan() {
        List<String> documents = new ArrayList<>();
        try {
            AgentSourceData agent = readAgent();
            if (agent != null) {
                documents.add(serializeQuietly(agent.config()));
            }
            for (WorkflowSourceData workflow : readWorkflows()) {
                documents.add(serializeQuietly(workflow.config()));
                for (ExtensionSourceData extension : workflow.extensions().values()) {
                    documents.add(extension.contentJson());
                }
            }
        } catch (Exception e) {
            rethrowIfTooLarge(e);
            // A source that cannot be read at all fails loudly elsewhere; here it just
            // means no snippet can be attributed to this agent.
            LOGGER.warnf("Could not scan agent %s for snippet references: %s",
                    LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(e.getMessage()));
        }
        return documents;
    }

    private String serializeQuietly(Object config) {
        if (config == null) {
            return null;
        }
        try {
            return jsonSerialization.serialize(config);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== Static Utility ====================

    /**
     * Lists agents on a remote EDDI instance. This is a static utility used by the
     * {@code listRemoteAgents} endpoint — it doesn't require a full
     * {@link RemoteApiResourceSource} instance since it doesn't target a specific
     * agent.
     *
     * @param baseUrl
     *            remote instance URL
     * @param authToken
     *            bearer token for the remote instance
     * @param jsonSerialization
     *            serialization service
     * @return list of agent descriptors from the remote instance
     */
    public static List<DocumentDescriptor> listRemoteAgentDescriptors(OutboundHttp http,
                                                                      String baseUrl, String authToken, IJsonSerialization jsonSerialization) {
        return listRemoteAgentDescriptors(http, baseUrl, authToken, jsonSerialization, SsrfPolicy.NONE);
    }

    /**
     * As above, with the per-request SSRF policy (see
     * {@link SourceUrlValidator#connectPolicy}).
     */
    public static List<DocumentDescriptor> listRemoteAgentDescriptors(OutboundHttp http, String baseUrl, String authToken,
                                                                      IJsonSerialization jsonSerialization, SsrfPolicy peerSsrf) {
        String normalized = normalizeBaseUrl(baseUrl);
        if (!normalized.endsWith("/")) {
            normalized += "/";
        }
        URI baseUri = URI.create(normalized);

        try {
            OutboundRequest request = peerRequest(baseUri.resolve("agentstore/agents/descriptors?index=0&limit=0"), REQUEST_TIMEOUT,
                    authToken, peerSsrf).header("Accept", "application/json").build();

            OutboundResponse<String> response = sendJson(http, request);
            if (response.status() != 200) {
                throw new RemoteReadException("Remote instance returned status " + response.status());
            }

            DocumentDescriptor[] descriptors = jsonSerialization.deserialize(
                    response.body(), DocumentDescriptor[].class);
            return descriptors != null ? List.of(descriptors) : List.of();
        } catch (InterruptedException e) {
            // Never swallow an interrupt: the caller (or the container shutting down)
            // asked this thread to stop, and a lost flag means the next blocking call
            // simply carries on.
            Thread.currentThread().interrupt();
            throw new RemoteReadException("Interrupted while listing agents from remote instance " + baseUrl, e);
        } catch (Exception e) {
            throw new RemoteReadException("Failed to list agents from remote instance " + baseUrl + ": " + e.getMessage(), e);
        }
    }

    /**
     * Asks the remote instance to export an agent and downloads the archive.
     * <p>
     * This is how a live sync creates an agent the target does not have yet. The
     * alternative — writing every resource from {@link #readAgent()} and friends
     * with a second set of create calls — would have been a parallel implementation
     * of {@code RestImportService}'s create path that quietly did less: no
     * schedules, no connections, no capability registration, no rollback. Fetching
     * the source's own archive and handing it to the importer that already exists
     * means a first promotion over the wire lands exactly what the same archive
     * would have landed by hand.
     * <p>
     * <b>The {@code Location} the export answers with is deliberately not
     * followed.</b> Only its last path segment — the archive's file name — is
     * taken, and the download is issued against the base URL that
     * {@link SourceUrlValidator} already approved. A source instance that answered
     * with an absolute URL of its choosing would otherwise decide where this
     * deployment sends the caller's bearer token, which is the SSRF the validator
     * exists to prevent.
     *
     * @return the archive bytes
     */
    public static byte[] exportAgentArchive(OutboundHttp http, String baseUrl, String agentId, Integer agentVersion,
                                            String authToken) {
        return exportAgentArchive(http, baseUrl, agentId, agentVersion, authToken, SsrfPolicy.NONE);
    }

    /**
     * As above, with the per-request SSRF policy (see
     * {@link SourceUrlValidator#connectPolicy}).
     */
    public static byte[] exportAgentArchive(OutboundHttp http, String baseUrl, String agentId, Integer agentVersion,
                                            String authToken, SsrfPolicy peerSsrf) {
        return exportAgentArchive(http, baseUrl, agentId, agentVersion, authToken, peerSsrf, ResponseBudget.configured());
    }

    /**
     * As above, reading at most {@code budget}: one budget for everything a
     * first-time sync reads, the version lookup's descriptor listing and the
     * archive.
     */
    static byte[] exportAgentArchive(OutboundHttp http, String baseUrl, String agentId, Integer agentVersion, String authToken,
                                     SsrfPolicy peerSsrf, ResponseBudget budget) {
        String normalized = normalizeBaseUrl(baseUrl);
        URI baseUri = URI.create(normalized.endsWith("/") ? normalized : normalized + "/");

        try {
            // The version is always stated. The remote's export defaults it to 1
            // (@DefaultValue("1") on IRestExportService.exportAgent), so omitting it
            // for "latest" — which is what the API documents a null version as, and
            // what the preview resolves it to — would quietly promote the agent's
            // OLDEST configuration while the preview showed its newest.
            int version = agentVersion != null
                    ? agentVersion
                    : latestAgentVersion(http, baseUri, agentId, authToken, peerSsrf, budget);
            String exportPath = "backup/export/" + encodePathSegment(agentId) + "?agentVersion=" + version;

            // Not REQUEST_TIMEOUT: that budget is sized for reading one JSON
            // document, and this POST makes the remote read every workflow and
            // extension, scrub secrets, gather snippets and schedules and zip
            // the lot before it answers. A large agent legitimately takes
            // longer than a config read.
            OutboundRequest exportRequest = peerRequest(baseUri.resolve(exportPath), budget.timeoutFor(ARCHIVE_DOWNLOAD_TIMEOUT, baseUri),
                    authToken, peerSsrf).method("POST").build();
            // codeql[java/ssrf] False Positive: connecting to the operator-approved
            // remote EDDI instance is the feature
            OutboundResponse<Void> exportResponse = http.send(exportRequest, BodyMode.discard());

            if (exportResponse.status() < 200 || exportResponse.status() >= 300) {
                throw new RemoteReadException("Remote instance refused to export agent " + agentId
                        + " (status " + exportResponse.status() + ")");
            }

            String archiveName = archiveNameFrom(exportResponse.firstHeader("Location").orElse(null));
            if (archiveName == null) {
                throw new RemoteReadException("Remote instance exported agent " + agentId
                        + " but named no archive to download");
            }

            OutboundRequest downloadRequest = peerRequest(baseUri.resolve("backup/export/" + encodePathSegment(archiveName)),
                    budget.timeoutFor(ARCHIVE_DOWNLOAD_TIMEOUT, baseUri), authToken, peerSsrf).build();
            // The archive is capped as it is read: a declared Content-Length over the
            // cap is refused before anything is read, and a body without one, or
            // longer than it claimed, stops one byte past the cap.
            // The archive is held to what is left of the sync's total response budget
            // (after the version lookup, if there was one) as well as to the archive
            // cap: an operator who lowered the budget to bound the heap one sync takes
            // gets that bound here too.
            long archiveCap = Math.min(MAX_ARCHIVE_BYTES, budget.remaining());
            if (archiveCap <= 0) {
                throw new RequestBudgetExceededException("The sync read its whole " + MAX_TOTAL_RESPONSE_BYTES_PROPERTY + " ("
                        + budget.maxBytes() + " bytes) from " + baseUri + " before downloading the archive of agent " + agentId);
            }
            OutboundResponse<byte[]> download;
            try {
                // codeql[java/ssrf] False Positive: same approved base URL as above
                download = http.send(downloadRequest, BodyMode.bytes(archiveCap, BodyMode.OnOverflow.FAIL));
            } catch (BodyTooLargeException e) {
                throw new RemoteReadException("The exported archive for agent " + agentId + " is more than this instance will import ("
                        + archiveCap + " bytes: the archive cap of " + MAX_ARCHIVE_BYTES + " or what is left of "
                        + MAX_TOTAL_RESPONSE_BYTES_PROPERTY + ", whichever is lower)", e);
            }

            if (download.status() != 200) {
                throw new RemoteReadException("Could not download the exported archive for agent " + agentId
                        + " (status " + download.status() + ")");
            }
            byte[] body = download.body();
            if (body.length == 0) {
                throw new RemoteReadException("The exported archive for agent " + agentId + " came back empty");
            }
            return body;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RemoteReadException("Interrupted while exporting agent " + agentId + " from " + baseUrl, e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RemoteReadException("Failed to export agent " + agentId + " from " + baseUrl + ": " + e.getMessage(), e);
        }
    }

    /**
     * The version the remote instance's descriptor says an agent is currently at.
     * <p>
     * The static export path cannot use the instance method
     * {@code resolveLatestAgentVersion}, and must not guess: see the call site for
     * what guessing cost.
     */
    private static int latestAgentVersion(OutboundHttp http, URI baseUri, String agentId, String authToken, SsrfPolicy peerSsrf,
                                          ResponseBudget budget) {
        try {
            OutboundRequest request = peerRequest(baseUri.resolve("agentstore/agents/descriptors?index=0&limit=0"),
                    budget.timeoutFor(REQUEST_TIMEOUT, baseUri), authToken, peerSsrf).header("Accept", "application/json").build();
            OutboundResponse<String> response = sendJson(http, request);
            // Charged before the status, like every other sync read: an error body
            // was read just the same.
            if (budget.charge(utf8Length(response.body()))) {
                throw new RequestBudgetExceededException("The sync stopped after reading more than " + budget.maxBytes() + " bytes from "
                        + baseUri + " (" + MAX_TOTAL_RESPONSE_BYTES_PROPERTY + ") while looking up the latest version of " + agentId);
            }
            if (response.status() != 200) {
                throw new RemoteReadException("Could not list agents on " + baseUri
                        + " to find the latest version of " + agentId + " (status " + response.status() + ")");
            }
            for (String resource : agentResourceUris(response.body())) {
                IResourceId resourceId = RestUtilities.extractResourceId(URI.create(resource));
                if (resourceId != null && agentId.equals(resourceId.getId())) {
                    return resourceId.getVersion();
                }
            }
            throw new RemoteReadException("Remote instance " + baseUri + " has no agent " + agentId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RemoteReadException("Interrupted while resolving the latest version of agent " + agentId, e);
        } catch (RemoteReadException e) {
            throw e;
        } catch (Exception e) {
            throw new RemoteReadException("Could not determine the latest version of agent " + agentId
                    + " on " + baseUri + ": " + e.getMessage(), e);
        }
    }

    /**
     * The {@code resource} URI of every descriptor in a listing.
     * <p>
     * Read with a regex rather than the serializer because this path is static and
     * has no {@link IJsonSerialization} to hand — and because all it needs is the
     * one field.
     */
    private static List<String> agentResourceUris(String descriptorsJson) {
        List<String> uris = new ArrayList<>();
        if (descriptorsJson == null) {
            return uris;
        }
        Matcher matcher = RESOURCE_FIELD.matcher(descriptorsJson);
        while (matcher.find()) {
            uris.add(matcher.group(1));
        }
        return uris;
    }

    /**
     * The archive's file name from the export's {@code Location}, and nothing else
     * from it.
     * <p>
     * Any path traversal the remote might put there ({@code ../../etc/passwd}, an
     * absolute path, a nested directory) is discarded with the rest of the path:
     * only a plain final segment is accepted.
     *
     * @return the file name, or null when the header names none that is usable
     */
    static String archiveNameFrom(String locationHeader) {
        if (locationHeader == null || locationHeader.isBlank()) {
            return null;
        }
        String path = locationHeader;
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int lastSlash = path.lastIndexOf('/');
        String name = lastSlash >= 0 ? path.substring(lastSlash + 1) : path;
        name = name.trim();
        // A segment that is not a plain file name is a remote trying to steer this
        // request somewhere else.
        if (name.isEmpty() || name.contains("..") || name.contains("\\") || !name.endsWith(".zip")) {
            return null;
        }
        return name;
    }

    private static String encodePathSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ==================== Internal Helpers ====================

    private WorkflowSourceData readSingleWorkflow(URI workflowUri, int positionIndex) throws IOException {
        IResourceId wfResId = RestUtilities.extractResourceId(workflowUri);
        // extractResourceId answers with an id of null for a URI that carries no
        // resource segment, so the null check has to be on the id: without it the
        // read went out as /workflowstore/workflows/null?version=0.
        if (wfResId == null || wfResId.getId() == null) {
            LOGGER.warnf("Agent %s on %s references a workflow URI with no resource id: %s",
                    LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(baseUrl),
                    LogSanitizer.sanitize(String.valueOf(workflowUri)));
            return null;
        }

        String workflowId = wfResId.getId();
        int version = wfResId.getVersion();

        String workflowJson = readDocument("/workflowstore/workflows/" + workflowId + "?version=" + version);
        WorkflowConfiguration config = jsonSerialization.deserialize(workflowJson, WorkflowConfiguration.class);

        String workflowName = readRemoteDescriptorName("/workflowstore/workflows/descriptors", workflowId);

        // Read extensions from the workflow configuration
        Map<String, ExtensionSourceData> extensions = readExtensionsFromWorkflow(config);

        return new WorkflowSourceData(workflowId, workflowName, positionIndex, config, extensions);
    }

    /**
     * Reads all extension configs referenced by a workflow configuration, keyed by
     * the canonical {@link WorkflowExtensions} key so the map joins with the one
     * {@link StructuralMatcher} builds from the local target workflow.
     */
    private Map<String, ExtensionSourceData> readExtensionsFromWorkflow(WorkflowConfiguration config) {
        Map<String, ExtensionSourceData> extensions = new LinkedHashMap<>();

        List<WorkflowExtensions.ExtensionRef> refs = WorkflowExtensions.scan(config);
        for (WorkflowExtensions.ExtensionRef ref : refs) {
            readRemoteExtension(ref, extensions);
        }

        // The dictionaries a parser document names itself. One the workflow already
        // references is read once, under the workflow's key.
        Set<String> read = new HashSet<>();
        extensions.values().forEach(extension -> read.add(extension.sourceId()));
        // A parser document several steps name is parsed and scanned once — the
        // cached read hands every one of them the same string.
        Set<String> scanned = Collections.newSetFromMap(new IdentityHashMap<>());
        for (WorkflowExtensions.ExtensionRef ref : refs) {
            ExtensionSourceData document = extensions.get(ref.key());
            if (document == null || !AbstractBackupService.PARSER_EXT.equals(document.type())
                    || !scanned.add(document.contentJson())) {
                continue;
            }
            try {
                for (WorkflowExtensions.ExtensionRef inner : WorkflowExtensions.scanDocument(ref,
                        jsonSerialization.deserialize(document.contentJson()))) {
                    if (read.add(inner.resourceId().getId())) {
                        readRemoteExtension(inner, extensions);
                    }
                }
            } catch (Exception e) {
                rethrowIfTooLarge(e);
                LOGGER.debugf("Could not scan remote parser %s for its dictionaries: %s",
                        LogSanitizer.sanitize(String.valueOf(ref.extensionUri())), LogSanitizer.sanitize(e.getMessage()));
            }
        }

        return extensions;
    }

    private void readRemoteExtension(WorkflowExtensions.ExtensionRef ref, Map<String, ExtensionSourceData> into) {
        String restPath = ref.type().restPath();
        String extId = ref.resourceId().getId();
        try {
            String contentJson = readDocument(restPath + extId + "?version=" + ref.resourceId().getVersion());
            String name = readRemoteDescriptorName(descriptorsPathOf(restPath), extId);

            into.put(ref.key(), new ExtensionSourceData(
                    extId, name, ref.fileExtension(), ref.stepType(), contentJson));
        } catch (Exception e) {
            rethrowIfTooLarge(e);
            LOGGER.debugf("Could not read remote extension %s: %s",
                    LogSanitizer.sanitize(String.valueOf(ref.extensionUri())), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Resolves the latest version of the agent when no explicit version was
     * provided. Reads the agent descriptor list and finds the matching entry.
     * <p>
     * Failing to resolve is an error, not a reason to guess: falling back to
     * version 1 silently synced an arbitrarily old configuration into the target
     * whenever the descriptor listing was paginated, access-scoped, or briefly
     * unavailable.
     */
    private int resolveLatestAgentVersion() {
        DocumentDescriptor[] descriptors;
        try {
            String json = httpGet("/agentstore/agents/descriptors?index=0&limit=0");
            descriptors = jsonSerialization.deserialize(json, DocumentDescriptor[].class);
        } catch (Exception e) {
            throw new RemoteReadException("Could not determine the latest version of agent " + agentId
                    + " on " + baseUrl + ": " + e.getMessage(), e);
        }

        if (descriptors != null) {
            for (DocumentDescriptor desc : descriptors) {
                IResourceId resId = RestUtilities.extractResourceId(desc.getResource());
                if (resId != null && agentId.equals(resId.getId())) {
                    return resId.getVersion();
                }
            }
        }

        throw new RemoteReadException("Agent " + agentId + " is not listed on " + baseUrl
                + " — cannot determine its latest version. Pass an explicit sourceAgentVersion.");
    }

    /**
     * Name of a resource, taken from its store's descriptor listing. The listing is
     * fetched at most once per store per request — see
     * {@link #descriptorNamesByPath}.
     */
    private String readRemoteDescriptorName(String descriptorsPath, String resourceId) {
        return descriptorNamesByPath
                .computeIfAbsent(descriptorsPath, this::loadDescriptorNames)
                .get(resourceId);
    }

    private Map<String, String> loadDescriptorNames(String descriptorsPath) {
        Map<String, String> names = new HashMap<>();
        try {
            String json = httpGet(descriptorsPath + "?index=0&limit=0");
            DocumentDescriptor[] descriptors = jsonSerialization.deserialize(json, DocumentDescriptor[].class);
            if (descriptors != null) {
                for (DocumentDescriptor desc : descriptors) {
                    IResourceId resId = RestUtilities.extractResourceId(desc.getResource());
                    if (resId != null && resId.getId() != null && desc.getName() != null) {
                        names.putIfAbsent(resId.getId(), desc.getName());
                    }
                }
            }
        } catch (Exception e) {
            rethrowIfTooLarge(e);
            LOGGER.debugf("Could not read remote descriptors from %s: %s",
                    LogSanitizer.sanitize(descriptorsPath), LogSanitizer.sanitize(e.getMessage()));
        }
        return names;
    }

    /**
     * The UTF-8 encoded length of {@code text}, counted without encoding it: a body
     * can be megabytes, and a copy of it per response only to measure it is waste.
     * A lone surrogate is counted as three bytes, an upper bound.
     */
    static long utf8Length(String text) {
        if (text == null) {
            return 0;
        }
        long bytes = 0;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /** e.g. {@code /llmstore/llms/} → {@code /llmstore/llms/descriptors}. */
    private static String descriptorsPathOf(String storePath) {
        String path = storePath.endsWith("/") ? storePath.substring(0, storePath.length() - 1) : storePath;
        return path + "/descriptors";
    }

    /**
     * Executes an authenticated HTTP GET against the remote EDDI instance.
     *
     * @param path
     *            relative path (e.g., "/agentstore/agents/abc123?version=1")
     * @return response body as string
     * @throws RuntimeException
     *             on HTTP errors or connection failures
     */
    private String httpGet(String path) {
        if (path == null || !path.startsWith("/")) {
            throw new IllegalArgumentException("Path must start with '/'.");
        }
        String normalized = this.baseUrl;
        if (!normalized.endsWith("/")) {
            normalized += "/";
        }
        URI requestUri = URI.create(normalized).resolve(path.substring(1));
        if (++requestsSent > maxRequests) {
            throw new RequestBudgetExceededException("The sync stopped after " + maxRequests + " requests to " + baseUrl
                    + " (" + MAX_REQUESTS_PROPERTY + "): the source names more documents than this instance reads for one sync");
        }
        // Before the request, and its timeout held to what is left: a source that
        // answers each read just under the per-request timeout would otherwise keep
        // this sync, and the import slot it holds, for as long as it likes.
        Duration timeout = responseBudget.timeoutFor(REQUEST_TIMEOUT, baseUrl);
        try {
            OutboundRequest request = peerRequest(requestUri, timeout, authToken, peerSsrf).header("Accept", "application/json").build();
            OutboundResponse<String> response = sendJson(http, request);

            // Counted before the status: an error body was read just the same, and
            // the callers skip a failed document and go on to the next one, so a
            // source answering every reference with a large error page would
            // otherwise never reach the budget.
            // Bytes as they came over the wire, not decoded characters: a body of
            // non-ASCII text is up to three times its length in UTF-8.
            String body = response.body();
            boolean overBudget = responseBudget.charge(utf8Length(body));
            if (response.status() != 200) {
                if (overBudget) {
                    throw totalBudgetExceeded();
                }
                throw new RemoteReadException("Remote " + baseUrl + path + " returned status " + response.status());
            }
            if (overBudget) {
                // Fails the whole sync like the request budget: skipping this one
                // document would let the upgrade read the rest as removed.
                throw totalBudgetExceeded();
            }
            return body;
        } catch (InterruptedException e) {
            // Restore the flag before unwinding: readWorkflows catches per-workflow
            // failures and carries on, so a swallowed interrupt meant a cancelled or
            // shutting-down batch sync kept issuing HTTP calls to the remote instance.
            Thread.currentThread().interrupt();
            throw new RemoteReadException("Interrupted while reading " + baseUrl + path, e);
        } catch (IOException e) {
            // A read cut off at the deadline is the deadline, not one unreadable
            // document: the callers skip a failed document and go on, and the upgrade
            // would then read it as removed. Throws when the time is up.
            responseBudget.timeoutFor(REQUEST_TIMEOUT, baseUrl);
            if (isTooLarge(e)) {
                throw new RemoteReadException("Remote " + baseUrl + path + " was refused: " + e.getMessage(), e);
            }
            throw new RemoteReadException("Failed to connect to remote " + baseUrl + path + ": " + e.getMessage(), e);
        }
    }

    /** The total read budget ran out; see {@link #maxTotalResponseBytes}. */
    private RequestBudgetExceededException totalBudgetExceeded() {
        return new RequestBudgetExceededException("The sync stopped after reading more than " + responseBudget.maxBytes() + " bytes from "
                + baseUrl + " (" + MAX_TOTAL_RESPONSE_BYTES_PROPERTY + "): the source serves more than this instance reads for one sync");
    }

    private static String normalizeBaseUrl(String url) {
        if (url == null)
            return "";
        // Remove trailing slash
        String normalized = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;

        // Validate URL to mitigate SSRF concerns by ensuring a valid network scheme and
        // host. Note: Connecting to a user-provided instance is an intended feature.
        // URI.create and the guards below can only produce IllegalArgumentException,
        // so there is nothing else to catch and re-wrap here.
        URI uri = URI.create(normalized);
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Only HTTP or HTTPS schemes are allowed: " + url);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Invalid base URL host: " + url);
        }

        return normalized;
    }

    /**
     * A failure to read the <em>other</em> instance.
     * <p>
     * Almost every failure to read the source that this class raises is one:
     * unreachable, refusing the token, answering a status or a body that cannot be
     * used, or no resolvable latest agent version. (Not a malformed base URL, which
     * is an {@code IllegalArgumentException}.) Naming the category lets the
     * endpoints answer {@code 502 Bad Gateway} for it and keep {@code 500} for what
     * this deployment itself got wrong — a distinction an operator needs and a
     * single {@code RuntimeException} could not carry.
     */
    public static class RemoteReadException extends RuntimeException {

        public RemoteReadException(String message) {
            super(message);
        }

        public RemoteReadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The sync used up one of its budgets: {@value #MAX_REQUESTS_PROPERTY},
     * {@value #MAX_TOTAL_RESPONSE_BYTES_PROPERTY} or
     * {@value #MAX_DURATION_PROPERTY}. Never skipped like one unreadable document:
     * the whole sync fails, as for an over-sized response.
     */
    static final class RequestBudgetExceededException extends RemoteReadException {

        RequestBudgetExceededException(String message) {
            super(message);
        }
    }
}
