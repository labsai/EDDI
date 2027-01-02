/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.engine.net.BoundedHostResolver;
import ai.labs.eddi.engine.agenttests.ToolMockRegistry;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.configs.apicalls.model.*;
import ai.labs.eddi.configs.apicalls.model.HttpPostResponse;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.EscalationGuard;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.oversight.AgentCallMarker;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.SecretEncodings;
import ai.labs.eddi.engine.memory.SecretValueScrubber;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.BoundedFanOut;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.secrets.LiteralCredentialGuard;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.ConfiguredBodyMask;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

import java.io.IOException;
import static ai.labs.eddi.utils.MatchingUtilities.executeValuePath;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;
import static jakarta.ws.rs.core.MediaType.TEXT_PLAIN;
import static java.lang.String.format;
import static java.lang.System.currentTimeMillis;

/**
 * Reusable HTTP call executor that can be used by different lifecycle tasks.
 * Extracted from ApiCallsTask to enable reuse in AI agent tools.
 */
@ApplicationScoped
public class ApiCallExecutor implements IApiCallExecutor {
    private static final String UTF_8 = "utf-8";
    private static final String CONTENT_TYPE_APPLICATION_JSON = "application/json";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String KEY_HTTP_CALLS = "httpCalls";
    private static final String SLASH_CHAR = "/";

    private static final Logger LOGGER = Logger.getLogger(ApiCallExecutor.class);

    /**
     * Hard ceiling for a single retry backoff delay. A retry sleeps on the
     * conversation thread, so the delay must stay well inside the turn budget — a
     * per-call {@code maxBackoffDelayInMillis} may lower this, never raise it.
     */
    static final int MAX_BACKOFF_MILLIS = 30_000;

    /**
     * Hard transport ceiling for a response body, matching the http client's own
     * historical default. It is deliberately kept <em>above</em> the memory cap
     * ({@code maxResponseSizeInBytes}): the client rejects anything larger outright
     * — there is no way to keep a partial body — while everything between the
     * memory cap and this ceiling is truncated by
     * {@link #truncateResponseBody(String, int, String)} before it reaches
     * conversation memory. Handing the client the memory cap instead would make
     * that truncation unreachable and turn an oversize response into a failed turn.
     */
    static final int MAX_TRANSPORT_RESPONSE_SIZE_BYTES = 8 * 1024 * 1024;

    /**
     * Requests a fire-and-forget batch may expand into when its config sets no
     * {@code maxBatchSize}. The target array usually comes from an upstream
     * response or LLM output, so without a cap one turn could fan out into as many
     * outbound requests as that data has elements. Operator override:
     * {@value #BATCH_DEFAULT_MAX_SIZE_PROPERTY}.
     */
    public static final int DEFAULT_MAX_BATCH_SIZE = 100;

    /**
     * Below this much budget after the reserve, a call gets the whole of what is
     * left of the turn rather than a sliver.
     */
    private static final long MIN_DEADLINE_CALL_BUDGET_MS = 500L;

    /**
     * Ceiling for {@code maxBatchSize}: a config may lower the default or raise it
     * up to this, never beyond — a save above it is refused. Operator override:
     * {@value #BATCH_MAX_SIZE_CEILING_PROPERTY}.
     */
    public static final int MAX_BATCH_SIZE_CEILING = 1_000;

    public static final String BATCH_DEFAULT_MAX_SIZE_PROPERTY = "eddi.httpcalls.batch.default-max-size";
    public static final String BATCH_MAX_SIZE_CEILING_PROPERTY = "eddi.httpcalls.batch.max-size-ceiling";

    // Field-injected rather than constructor parameters so that the many direct
    // constructions of this class in tests keep compiling; the initializers are the
    // same defaults the properties declare, so a directly built instance behaves
    // like a default deployment.
    @ConfigProperty(name = BATCH_DEFAULT_MAX_SIZE_PROPERTY, defaultValue = "100")
    int defaultMaxBatchSize = DEFAULT_MAX_BATCH_SIZE;

    @ConfigProperty(name = BATCH_MAX_SIZE_CEILING_PROPERTY, defaultValue = "1000")
    int maxBatchSizeCeiling = MAX_BATCH_SIZE_CEILING;

    /**
     * Response headers that are credentials, and are dropped before the header map
     * reaches conversation memory, the template data or an LLM tool result.
     * <p>
     * Choosing which headers to BIND is not the same control as choosing which to
     * STORE, and only the second one closes this. An operation can qualify for
     * header capture on its documented 201 and still answer some other call with a
     * {@code Set-Cookie} — the error path especially — so gating on the declared
     * status alone leaves the live session cookie flowing into persisted memory and
     * the model's context.
     * <p>
     * {@code Set-Cookie} is the case that matters: it is a session credential, and
     * {@code HttpOnly} exists precisely to keep such values out of scriptable —
     * here, prompt-injectable — context. (The shared outbound client no longer
     * keeps a cookie jar, so the value is not replayed on later calls either; see
     * {@code HttpClientModule}. Dropping it from memory remains defense in depth.)
     * The authenticate headers carry challenge material with the same property.
     * <p>
     * A deny-list rather than an allow-list, deliberately: the useful header on any
     * given API is not knowable here ({@code Location}, {@code ETag}, a pagination
     * cursor, a rate-limit budget, some vendor {@code X-*}), and an allow-list
     * would silently break every hand-authored config templating one of those. What
     * IS knowable is the small closed set that is never data.
     */
    private static final Set<String> CREDENTIAL_RESPONSE_HEADERS = Set.of(
            "set-cookie", "set-cookie2", "authorization", "proxy-authorization",
            "www-authenticate", "proxy-authenticate",
            // RFC 7615: server-authentication material (rspauth, nextnonce) —
            // challenge-response state, never data.
            "authentication-info", "proxy-authentication-info");

    private final IHttpClient httpClient;
    private final IJsonSerialization jsonSerialization;
    private final IRuntime runtime;
    private final PrePostUtils prePostUtils;
    private final GlobalVariableResolver globalVariableResolver;
    private final SecretResolver secretResolver;
    private final CallerIdentityResolver callerIdentityResolver;
    private final CallerIdentityContext callerIdentityContext;
    private final RequestRedactor requestRedactor;

    /**
     * Enforces a secret's {@code allowedHosts} against the call's target once every
     * reference in the request is known. Field-injected to keep the constructor
     * signature, which another change owns; null only in tests that construct the
     * executor directly, where there is no vault to consult.
     */
    @Inject
    VaultHostAllowlist vaultHostAllowlist;

    /**
     * Refuses a literal credential whose target an editor can re-point through a
     * global variable. Field-injected like the allow-list above; null in
     * direct-construction tests.
     */
    @Inject
    LiteralCredentialGuard literalCredentialGuard;

    /**
     * Which variables an agent with a personal knowledge base names. Field-injected
     * like the allow-list above; null in direct-construction tests, where no agent
     * has one.
     */
    @Inject
    KnowledgeBaseApprovals knowledgeBaseApprovals;

    /**
     * Marks a call to this deployment as agent-originated (HITL oversight).
     * Field-injected like the allow-list above; null in direct-construction tests,
     * where only loopback targets are marked.
     */
    @Inject
    AgentCallMarker agentCallMarker;

    /**
     * Deadline of one DNS lookup made to check a target (deploy and per call).
     * Field-injected for the same reason as above; the default applies in
     * direct-construction tests.
     */
    @Inject
    @ConfigProperty(name = "eddi.security.ssrf-protection.dns-timeout", defaultValue = "5s")
    Duration dnsTimeout = Duration.ofMillis(BoundedHostResolver.DEFAULT_TIMEOUT_MILLIS);

    /**
     * The JDK resolver, bounded so a black-holed name server cannot hold a thread.
     */
    private UrlValidationUtils.HostResolver boundedResolver() {
        return BoundedHostResolver.jdk(dnsTimeout != null ? dnsTimeout.toMillis() : BoundedHostResolver.DEFAULT_TIMEOUT_MILLIS);
    }
    private final ConnectionResolver connectionResolver;
    private final boolean ssrfProtectionEnabled;
    private final Set<String> ssrfAllowedHosts;
    private final long defaultTimeoutInMillis;
    private final int defaultMaxResponseSizeInBytes;

    @Inject
    public ApiCallExecutor(IHttpClient httpClient, IJsonSerialization jsonSerialization, IRuntime runtime, PrePostUtils prePostUtils,
            GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, CallerIdentityResolver callerIdentityResolver,
            CallerIdentityContext callerIdentityContext, RequestRedactor requestRedactor, ConnectionResolver connectionResolver,
            @ConfigProperty(name = "eddi.security.ssrf-protection.enabled", defaultValue = "false") boolean ssrfProtectionEnabled,
            @ConfigProperty(name = "eddi.security.ssrf-protection.allowed-hosts") Optional<String> ssrfAllowedHosts,
            @ConfigProperty(name = "eddi.httpcalls.default-timeout-millis", defaultValue = "30000") long defaultTimeoutInMillis,
            @ConfigProperty(name = "eddi.httpcalls.default-max-response-size-bytes", defaultValue = "2000000") int defaultMaxResponseSizeInBytes) {
        this(httpClient, jsonSerialization, runtime, prePostUtils, globalVariableResolver, secretResolver, callerIdentityResolver,
                callerIdentityContext, requestRedactor, connectionResolver, ssrfProtectionEnabled, defaultTimeoutInMillis,
                defaultMaxResponseSizeInBytes);
        this.ssrfAllowedHosts.addAll(parseAllowedHosts(ssrfAllowedHosts.orElse("")));
    }

    /**
     * Without an SSRF allow-list: every target is checked when protection is on.
     */
    public ApiCallExecutor(IHttpClient httpClient, IJsonSerialization jsonSerialization, IRuntime runtime, PrePostUtils prePostUtils,
            GlobalVariableResolver globalVariableResolver, SecretResolver secretResolver, CallerIdentityResolver callerIdentityResolver,
            CallerIdentityContext callerIdentityContext, RequestRedactor requestRedactor, ConnectionResolver connectionResolver,
            boolean ssrfProtectionEnabled, long defaultTimeoutInMillis, int defaultMaxResponseSizeInBytes) {
        this.httpClient = httpClient;
        this.jsonSerialization = jsonSerialization;
        this.runtime = runtime;
        this.prePostUtils = prePostUtils;
        this.globalVariableResolver = globalVariableResolver;
        this.secretResolver = secretResolver;
        this.callerIdentityResolver = callerIdentityResolver;
        this.callerIdentityContext = callerIdentityContext;
        this.requestRedactor = requestRedactor;
        this.connectionResolver = connectionResolver;
        this.ssrfProtectionEnabled = ssrfProtectionEnabled;
        this.ssrfAllowedHosts = new HashSet<>();
        this.defaultTimeoutInMillis = defaultTimeoutInMillis;
        this.defaultMaxResponseSizeInBytes = defaultMaxResponseSizeInBytes;
    }

    /**
     * The response headers, minus {@link #CREDENTIAL_RESPONSE_HEADERS}.
     * <p>
     * Case-insensitive, because {@code HttpClientWrapper.convertHeaderToMap}
     * preserves whatever casing the wire used and HTTP/2 mandates lowercase — a
     * filter keyed on {@code "Set-Cookie"} would miss {@code set-cookie} and defend
     * nothing over h2.
     */
    static Map<String, String> withoutCredentialHeaders(Map<String, String> headers) {
        var filtered = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        if (headers == null) {
            return filtered;
        }
        headers.forEach((name, value) -> {
            if (name != null && !CREDENTIAL_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                filtered.put(name, value);
            }
        });
        return filtered;
    }

    @Override
    public Map<String, Object> execute(ApiCall call, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl)
            throws LifecycleException {
        return execute(call, memory, templateDataObjects, targetServerUrl, null);
    }

    @Override
    public Map<String, Object> execute(ApiCall call, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl,
                                       ToolArgumentBodyEscaper.Guard guard)
            throws LifecycleException {
        if (call == null) {
            throw new IllegalArgumentException("call cannot be null");
        }
        if (memory == null) {
            throw new IllegalArgumentException("memory cannot be null");
        }
        if (templateDataObjects == null) {
            throw new IllegalArgumentException("templateDataObjects cannot be null");
        }
        if (targetServerUrl == null || targetServerUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("targetServerUrl cannot be null or empty");
        }

        // Every plaintext any attempt substituted, so a failure message that quotes the
        // request (a URI, a header) is redacted before it is logged or becomes the
        // task error the turn records.
        Set<String> substitutedSecrets = new HashSet<>();
        // A call reached through the LLM tool path was already intercepted (and
        // recorded) by ToolLoopRunner; only a rule-triggered call is intercepted here.
        //
        // The mock the LLM tool path already chose travels as a MockResult. Anything
        // else under that key is not a decision of ToolLoopRunner's, so the call is
        // treated as undecided and intercepted here: mocked or refused in a test
        // conversation, sent as usual in any other.
        Object chosenMock = templateDataObjects.get(ToolMockRegistry.TOOL_PATH_MOCK);
        final boolean forgedMock = chosenMock != null && !(chosenMock instanceof ToolMockRegistry.MockResult);
        final boolean ruleTriggered = !templateDataObjects.containsKey(ToolMockRegistry.TOOL_PATH_MARKER) || forgedMock;
        final ToolMockRegistry.MockResult toolPathMock = !ruleTriggered && chosenMock instanceof ToolMockRegistry.MockResult chosen ? chosen : null;
        try {
            IWritableConversationStep currentStep = memory.getCurrentStep();

            var preRequest = call.getPreRequest();
            templateDataObjects = prePostUtils.executePreRequestPropertyInstructions(memory, templateDataObjects, preRequest);

            if (call.getForEach() != null) {
                return executeForEach(call, memory, templateDataObjects, targetServerUrl, ruleTriggered, toolPathMock, substitutedSecrets,
                        guard);
            }

            // Agent test harness: a test conversation gets its suite's mock (or a 501
            // NOT_EXECUTED) instead of a request — decided, and recorded, once per call,
            // not once per retry: a live call that is retried is one tool call too.
            final ToolMockRegistry.MockResult mocked = ruleTriggered
                    ? ToolMockRegistry.interceptRuleCall(memory, call.getName(), null, "httpcall")
                    : toolPathMock;

            if (Boolean.TRUE.equals(call.getFireAndForget())) {
                // A test conversation's fire-and-forget call is never sent unless its
                // suite runs calls live.
                if (mocked != null) {
                    return Collections.emptyMap();
                }
                executeFireAndForgetCalls(targetServerUrl, call, templateDataObjects, memory, conversationPropertiesOf(memory),
                        secretContextOf(memory),
                        guard);
                return Collections.emptyMap();
            } else {
                IRequest request;
                IResponse response = null;
                boolean retryCall = false;
                int amountOfExecutions = 0;
                // LinkedHashMap, not HashMap: this map is serialized verbatim as the
                // LLM tool result and truncated from the front, so key order decides
                // what survives a cap. See the ordered "headers" insert below.
                Map<String, Object> result = new LinkedHashMap<>();

                // saveResponse without a responseObjectName stored the body under a null
                // key, which the memory serializer refuses — so EVERY turn running the
                // call failed. The store refuses that config at save time now; one stored
                // before the check skips the save and says so, instead of failing the turn.
                boolean saveResponse = effectiveSaveResponse(call);
                // A failed attempt's {name}Error / {name}HttpCode. The template data holds
                // the CURRENT attempt's, so a responseValuePathMatcher judges the response
                // it is deciding about; memory gets the FINAL attempt's, once, after the loop.
                String errorObjectName = call.getResponseObjectName() + "Error";
                String httpCodeObjectName = call.getResponseObjectName() + "HttpCode";
                boolean failureInTemplateData = false;
                String failureBody = null;

                do {
                    // What a retry refused by the argument guard falls back to: the attempt
                    // that WAS sent (see the catch around buildRequest below).
                    Map<String, Object> sentResult = amountOfExecutions > 0 ? new LinkedHashMap<>(result) : null;
                    boolean sentFailureInTemplateData = failureInTemplateData;
                    Object sentError = templateDataObjects.get(errorObjectName);
                    Object sentHttpCode = templateDataObjects.get(httpCodeObjectName);
                    String sentFailureBody = failureBody;
                    // Final attempt wins, entirely: a retried failure populated
                    // "body"/"httpCode" on its pass through the loop, and a
                    // succeeding retry that does NOT save its response would
                    // otherwise inherit the failed attempt's error body next to
                    // its own 2xx code — a self-contradictory tool result.
                    result.clear();
                    // The same for the failure keys: a retry that succeeds, or fails with
                    // a blank body, must not leave the previous attempt's code or error
                    // body next to its own result.
                    if (failureInTemplateData) {
                        templateDataObjects.remove(errorObjectName);
                        templateDataObjects.remove(httpCodeObjectName);
                        failureInTemplateData = false;
                    }
                    failureBody = null;
                    // Agent test harness: with a mock (chosen above, BEFORE the request is
                    // built) everything below — saveResponse, postResponse property
                    // instructions, retries — runs on it unchanged. Building resolves ${vault:},
                    // ${connection:} and ${caller:} references, and a mocked call must neither
                    // fetch a live credential nor fail for want of one.
                    Set<String> resolvedSecrets;
                    if (mocked != null) {
                        resolvedSecrets = Set.of();
                        response = new MockedResponse(mocked);
                    } else {
                        // Re-read per attempt rather than hoisted: a post-response property
                        // instruction can write a property between attempts, and the guard has to
                        // judge the request it is actually about to send.
                        BuiltRequest built;
                        try {
                            built = buildRequest(targetServerUrl, call, templateDataObjects, memory, conversationPropertiesOf(memory),
                                    secretContextOf(memory), guard);
                        } catch (ToolArgumentBodyEscaper.ArgumentRefusedException refused) {
                            if (sentResult == null) {
                                // The first attempt: nothing was sent, and the refusal is the answer.
                                throw refused;
                            }
                            // A retry, after an attempt that was sent and may have taken effect
                            // (its response is in the template data the retry renders). That
                            // attempt's outcome stands; the retry is reported as not sent.
                            ToolArgumentBodyEscaper.countRefusal(refused);
                            LOGGER.warnf("ApiCall (%s): retry %d not sent, its arguments were refused: %s", LogSanitizer.sanitize(call.getName()),
                                    amountOfExecutions, LogSanitizer.sanitize(refused.getMessage()));
                            result.putAll(sentResult);
                            result.put("retryNotSent", "Attempt " + (amountOfExecutions + 1) + " (a retry) was NOT sent; this result is "
                                    + "from attempt " + amountOfExecutions + ", which was sent. " + refused.getMessage());
                            if (sentFailureInTemplateData) {
                                if (sentError != null) {
                                    templateDataObjects.put(errorObjectName, sentError);
                                }
                                templateDataObjects.put(httpCodeObjectName, sentHttpCode);
                                failureInTemplateData = true;
                                failureBody = sentFailureBody;
                            }
                            break;
                        }
                        resolvedSecrets = built.resolvedSecrets();
                        substitutedSecrets.addAll(resolvedSecrets);
                        request = built.request();
                        // Inside a turn deadline the call may not outlive what is left of the
                        // turn. The first call is never skipped while any time remains.
                        TurnDeadline turnDeadline = memory.getTurnDeadline();
                        if (turnDeadline != null) {
                            if (turnDeadline.isExpired()) {
                                Metrics.globalRegistry.counter("eddi.llm.turn.deadline.exceeded", "stage", "httpcall").increment();
                                throw new LifecycleException("ApiCall (" + call.getName() + ") not sent: the turn deadline has already passed");
                            }
                            request.setTimeout(deadlineBoundedTimeout(resolveTimeout(call), turnDeadline), TimeUnit.MILLISECONDS);
                        }
                        var objectName = call.getName() + "Request";
                        var requestMap = built.shownBody().in(request.toMap());
                        // Scrub resolved secrets — headers, query parameters and body — from
                        // the request map before it is persisted to conversation memory. The
                        // actual request was already built and still carries them; each entry
                        // here is REPLACED with a redacted copy, so this only affects the debug
                        // record. Shares RequestRedactor with the approval preview so the two
                        // cannot disagree about what counts as a credential — including which
                        // headers a connection filled, which no name or value heuristic can
                        // recognise on its own.
                        requestRedactor.redactRequestMap(requestMap, built.connectionOwnedHeaders());
                        // By value as well: a vault secret need not look like one, and the
                        // executor knows exactly which plaintexts it substituted.
                        RequestRedactor.redactResolvedSecrets(requestMap, resolvedSecrets);
                        prePostUtils.createMemoryEntry(currentStep, requestMap, objectName, KEY_HTTP_CALLS);
                        response = executeAndMeasureRequest(call, built, retryCall, amountOfExecutions);
                    }

                    var isResponseSuccessful = response.getHttpCode() >= 200 && response.getHttpCode() < 300;
                    if (!isResponseSuccessful) {
                        String message = "ApiCall (%s) didn't return http code 2xx, instead %s.";
                        LOGGER.warn(format(message, call.getName(), response.getHttpCode()));
                        String httpCodeMessage = RequestRedactor.redactResolvedSecrets(response.getHttpCodeMessage(),
                                SecretEncodings.withEncodedForms(resolvedSecrets, MIN_SUCCESS_BODY_REDACTION_LENGTH));
                        LOGGER.warn("Error Msg:" + httpCodeMessage);

                        // A server that rejects a credential routinely echoes it ("invalid
                        // api key sk-…"). The executor knows exactly which plaintexts it
                        // sent, so those are removed by value before the body goes
                        // anywhere — memory, template data, the tool result or a log.
                        String errorBody = redactErrorBody(response.getContentAsString(), resolvedSecrets);
                        String truncatedError = errorBody != null && errorBody.length() > 2000
                                ? errorBody.substring(0, 2000)
                                : errorBody;

                        // The returned map is what an LLM tool call receives as its result
                        // (HttpCallToolsProvider serializes it verbatim). It used to stay
                        // EMPTY on a non-2xx, so the model was handed "{}" for a failed
                        // call — with no httpCode and no error it could neither report the
                        // failure nor tell it apart from success, and a human-approved
                        // setupAgent that 400'd looked exactly like one that worked. Same
                        // keys as the success path ("body"/"httpCode"), not a new "error"
                        // namespace: ApiCallsTask merges this map into template data,
                        // where that vocabulary is already established.
                        result.put("httpCode", response.getHttpCode());
                        // REDACTED before it reaches the model: an error body is
                        // server-authored text, and a 401/403 routinely echoes the
                        // credential that failed ("invalid api key sk-…"). The
                        // success path stays untouched — response bodies are the
                        // data the call exists to fetch — but an error body's
                        // value to the model is the failure REASON, which survives
                        // redaction. The memory-side {name}Error entry keeps the
                        // text minus the plaintexts this request substituted (removed
                        // above), for operators debugging via the store.
                        // The status-message fallback is server-authored text of the
                        // same trust class as the body — redacted for the same reason.
                        String toolErrorBody = truncatedError != null && !truncatedError.isBlank()
                                ? SecretRedactionFilter.redact(truncatedError)
                                : SecretRedactionFilter.redact(httpCodeMessage);
                        result.put("body", toolErrorBody);

                        // Keep the error body so downstream templates / rules can inspect it
                        if (saveResponse) {
                            if (truncatedError != null && !truncatedError.isBlank()) {
                                templateDataObjects.put(errorObjectName, truncatedError);
                                failureBody = truncatedError;
                            }
                            templateDataObjects.put(httpCodeObjectName, response.getHttpCode());
                            failureInTemplateData = true;
                        }
                    }

                    var responseHeaderObjectName = call.getResponseHeaderObjectName();
                    Object responseObjectHeader = null;
                    if (!isNullOrEmpty(responseHeaderObjectName)) {
                        responseObjectHeader = redactHeaderValues(withoutCredentialHeaders(response.getHttpHeader()), resolvedSecrets);
                        templateDataObjects.put(responseHeaderObjectName, responseObjectHeader);
                        prePostUtils.createMemoryEntry(currentStep, responseObjectHeader, responseHeaderObjectName, KEY_HTTP_CALLS);
                        // NOT put into `result` here — see the ordered insert below.
                    }

                    if (isResponseSuccessful && saveResponse) {
                        // Success bodies land in conversation memory, which is persisted as a
                        // single document — cap them just like the error bodies above.
                        // A response echoing a credential this request sent must not carry it
                        // into memory, template data or the tool result — but a success body
                        // is the data the call exists to fetch, so the redaction must not
                        // mangle it. See redactSuccessBody.
                        final String rawBody = response.getContentAsString();
                        String actualContentType = response.getHttpHeader().get(CONTENT_TYPE);
                        if (actualContentType != null) {
                            actualContentType = actualContentType.split(";")[0];
                        } else {
                            actualContentType = "<not-present>";
                        }

                        Object responseObject;
                        if (CONTENT_TYPE_APPLICATION_JSON.equals(actualContentType)) {
                            responseObject = redactedJsonResponse(rawBody, resolvedSecrets, resolveMaxResponseSize(call), call.getName());
                        } else {
                            if (!actualContentType.startsWith("<not-present>") && !actualContentType.startsWith("text")) {
                                var message = "ApiCall (%s) didn't return application/json, text/plain nor text/html "
                                        + "as content-type, instead was (%s)";
                                LOGGER.warn(format(message, call.getName(), actualContentType));
                            }
                            // Redacted BEFORE truncation, so a cut cannot leave half a secret
                            // that no longer matches.
                            responseObject = truncateResponseBody(redactSuccessText(rawBody, resolvedSecrets), resolveMaxResponseSize(call),
                                    call.getName());
                        }

                        var responseObjectName = call.getResponseObjectName();
                        templateDataObjects.put(responseObjectName, responseObject);
                        prePostUtils.createMemoryEntry(currentStep, responseObject, responseObjectName, KEY_HTTP_CALLS);
                        result.put("body", responseObject);
                        result.put("httpCode", response.getHttpCode());
                    } else if (isResponseSuccessful) {
                        // saveResponse=false keeps the BODY out of memory and out of the
                        // tool result on purpose, but the status code still travels: a
                        // model whose tool returned "{}" cannot tell a 204 from a crash,
                        // and honestly reporting "it worked" requires knowing that it did.
                        result.put("httpCode", response.getHttpCode());
                    }

                    // Headers go in LAST, on purpose, and `result` is a LinkedHashMap
                    // so that ordering survives serialization.
                    //
                    // The tool result is kept from the FRONT (ToolResponseTruncator's
                    // `truncate` strategy cuts `result.substring(0, maxChars)`; the
                    // default `headTail` keeps the start and the end and drops the
                    // middle), so whatever serializes first is what survives. With a plain
                    // HashMap "headers" hashed ahead of "body" on both the success and
                    // the error path regardless of insertion order — so a per-tool
                    // limit, or the always-on tool-context budget, would spend the
                    // allowance on a header block and cut away the response body the
                    // model actually asked for. Headers are the disposable half of
                    // this map; the body is not.
                    if (responseObjectHeader != null) {
                        result.put("headers", responseObjectHeader);
                    }

                    amountOfExecutions++;
                    // A failed attempt reaches memory only after the loop, so a matcher on
                    // memory.current.httpCalls.{name}HttpCode / …Error is given this
                    // attempt's values in a view of its own.
                    Map<String, Object> retryDecisionData = failureInTemplateData
                            ? withAttemptFailure(templateDataObjects, errorObjectName, failureBody, httpCodeObjectName, response.getHttpCode())
                            : templateDataObjects;
                    retryCall = retryCall(call.getPostResponse(), retryDecisionData, amountOfExecutions, response.getHttpCode(),
                            response.getContentAsString());
                    if (retryCall && memory.getTurnDeadline() != null
                            && !retryFitsDeadline(call, amountOfExecutions, memory.getTurnDeadline())) {
                        Metrics.globalRegistry.counter("eddi.llm.turn.deadline.exceeded", "stage", "httpcall_retry").increment();
                        LOGGER.warn(format("ApiCall (%s) not retried: %sms left in the turn is not enough for the backoff plus another attempt",
                                call.getName(), memory.getTurnDeadline().remainingMs()));
                        retryCall = false;
                    }
                } while (retryCall);

                if (failureInTemplateData) {
                    recordFailure(currentStep, errorObjectName, failureBody, httpCodeObjectName, response.getHttpCode());
                }

                // This executor has no response-validation stage, so a post-response
                // property instruction never sees a validation error. Passing the flag
                // explicitly keeps the (unused) `runOnValidationError` semantics visible
                // should validation ever be added.
                //
                // `response` is non-null here, and the `!= null` ternary that used to guard
                // this call was removed rather than reinforced: the do-while assigns it
                // unconditionally with no continue/break, executeAndMeasureRequest
                // dereferences it before returning (so it cannot hand back null), and the
                // loop condition itself reads response.getHttpCode(). Anything that fails
                // earlier lands in the catch below instead of reaching this line. The dead
                // branch was actively harmful: it was the sole reason static analysis
                // inferred the variable nullable and reported the loop body as an NPE risk,
                // and a fabricated 500 would have masked a real defect instead of surfacing it.
                Set<String> vaulted = prePostUtils.runPostResponse(memory, call.getPostResponse(), templateDataObjects, response.getHttpCode(),
                        false);
                // A token a post-response scope:secret instruction just vaulted was
                // scrubbed from conversation memory, but this map was built from the
                // response before that and is what an LLM tool call hands the model.
                if (vaulted != null && !vaulted.isEmpty()) {
                    result.replaceAll((key, value) -> {
                        Object cleaned = SecretValueScrubber.scrubDeep(value, vaulted, MemoryKeys.SECRET_INPUT_PLACEHOLDER);
                        return cleaned != null ? cleaned : value;
                    });
                }

                return result;
            }
        } catch (ToolArgumentBodyEscaper.ArgumentRefusedException refused) {
            if (ruleTriggered && guard == null) {
                // No model to answer: the step fails like any request that cannot be built.
                // Everyone in the conversation can read its error, so the reason, which names
                // configured placeholders, is only logged.
                LOGGER.errorf("ApiCall (%s) not sent: %s", LogSanitizer.sanitize(call.getName()), LogSanitizer.sanitize(refused.getMessage()));
                throw new LifecycleException("An API call of this agent was not sent: a value cannot be used in its request path. "
                        + "The server log has the details.");
            }
            // Not a failure of the call: the model's arguments were refused before
            // anything was sent, and the message (value-free) is the tool's answer.
            throw refused;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                // The wait (a delay or backoff on this thread) was cancelled; the step
                // fails, but whoever interrupted the turn must still see the flag.
                Thread.currentThread().interrupt();
            }
            RuntimeException safe = withoutSecrets(e, substitutedSecrets);
            if (safe != null) {
                LOGGER.error(safe.getMessage(), safe);
                throw new LifecycleException(safe.getMessage(), safe);
            }
            LOGGER.error(e.getLocalizedMessage(), e);
            throw new LifecycleException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * Stores the final attempt's failure in conversation memory: its error body
     * (when it had one) and its code. Once per call, however many attempts it took,
     * as the forEach path does.
     */
    private void recordFailure(IWritableConversationStep currentStep, String errorObjectName, String errorBody, String httpCodeObjectName,
                               int httpCode) {
        if (errorBody != null) {
            prePostUtils.createMemoryEntry(currentStep, errorBody, errorObjectName, KEY_HTTP_CALLS);
        }
        prePostUtils.createMemoryEntry(currentStep, httpCode, httpCodeObjectName, KEY_HTTP_CALLS);
    }

    /**
     * The template data a retry condition judges a failed attempt by: the same map,
     * except that {@code memory.current.httpCalls} also holds this attempt's
     * {@code {name}Error} (when it had a body) and {@code {name}HttpCode}. Every
     * attempt used to write those to memory, and {@code memory.current} is the live
     * step output, so a matcher on that path saw the current attempt; now only the
     * final attempt is stored, after the loop. The maps on the way are copied, so
     * neither the step nor the shared template data changes.
     */
    static Map<String, Object> withAttemptFailure(Map<String, Object> templateData, String errorObjectName, String errorBody,
                                                  String httpCodeObjectName, int httpCode) {
        Map<String, Object> httpCalls = copyOfMap(nestedMap(nestedMap(templateData.get("memory"), "current"), KEY_HTTP_CALLS));
        if (errorBody != null) {
            httpCalls.put(errorObjectName, errorBody);
        }
        httpCalls.put(httpCodeObjectName, httpCode);
        Map<String, Object> current = copyOfMap(nestedMap(templateData.get("memory"), "current"));
        current.put(KEY_HTTP_CALLS, httpCalls);
        Map<String, Object> memoryView = copyOfMap(templateData.get("memory"));
        memoryView.put("current", current);
        Map<String, Object> view = new LinkedHashMap<>(templateData);
        view.put("memory", memoryView);
        return view;
    }

    private static Object nestedMap(Object map, String key) {
        return map instanceof Map<?, ?> m ? m.get(key) : null;
    }

    private static Map<String, Object> copyOfMap(Object map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (map instanceof Map<?, ?> m) {
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
        }
        return copy;
    }

    /**
     * Whether the response is stored. saveResponse without a responseObjectName
     * stored the body under a null key, which the memory serializer refuses — so
     * EVERY turn running the call failed. The store refuses that config at save
     * time now; one stored before the check skips the save and says so, instead of
     * failing the turn.
     */
    private static boolean effectiveSaveResponse(ApiCall call) {
        boolean saveResponse = Boolean.TRUE.equals(call.getSaveResponse());
        if (saveResponse && (call.getResponseObjectName() == null || call.getResponseObjectName().isBlank())) {
            LOGGER.warnf("ApiCall (%s) has saveResponse=true but no responseObjectName; its response is not stored", call.getName());
            return false;
        }
        return saveResponse;
    }

    // === forEach ===

    /**
     * How much longer than the turn's remaining time the step waits for its items.
     * Every item's timeout is already clamped to the deadline, so this only covers
     * the client's own slack; past it an item still running is recorded as
     * unfinished rather than waited for.
     */
    static final long FOR_EACH_WAIT_GRACE_MS = 5_000L;

    /** Most characters of an exception message an item's error keeps. */
    private static final int MAX_ITEM_ERROR_CHARS = 500;

    /** Most characters of an error body an item keeps, like the single call. */
    private static final int MAX_ITEM_ERROR_BODY_CHARS = 2_000;

    /**
     * One request per element of {@code forEach.pathToTargetArray}, collected into
     * one array.
     * <p>
     * Every request is <b>built on the turn's own thread</b>, one after another, so
     * template rendering, vault, connection and caller resolution, the SSRF check
     * and the approval scope see exactly what a single call sees — and only the
     * sending goes to the virtual threads. Each element is bound into its own copy
     * of the template data as DATA under {@code iterationObjectName}; it is never
     * part of a template's source.
     * <p>
     * Memory is written only here, on the turn's thread, after every item has
     * finished: the items themselves share nothing.
     */
    private Map<String, Object> executeForEach(ApiCall call, IConversationMemory memory, Map<String, Object> templateDataObjects,
                                               String targetServerUrl, boolean ruleTriggered, ToolMockRegistry.MockResult toolPathMock,
                                               Set<String> substitutedSecrets, ToolArgumentBodyEscaper.Guard guard)
            throws LifecycleException, ITemplatingEngine.TemplateEngineException, IOException {
        ForEachInstruction forEach = call.getForEach();
        String callName = call.getName();
        if (Boolean.TRUE.equals(call.getFireAndForget())) {
            // Refused at save time; a config stored before the check fails loudly
            // instead of silently picking one of the two meanings.
            throw new IllegalArgumentException("http call '" + LogSanitizer.sanitize(callName) + "' sets both forEach and fireAndForget. "
                    + "forEach collects every item's result; for fire-and-forget fan-out use preRequest.batchRequests instead.");
        }
        HttpPreRequest preRequest = call.getPreRequest();
        if (preRequest != null && preRequest.getBatchRequests() != null) {
            throw new IllegalArgumentException("http call '" + LogSanitizer.sanitize(callName) + "' sets both forEach and "
                    + "preRequest.batchRequests. Remove batchRequests: forEach already sends one request per element.");
        }
        TurnDeadline deadline = memory.getTurnDeadline();
        if (deadline != null && deadline.isExpired()) {
            Metrics.globalRegistry.counter("eddi.llm.turn.deadline.exceeded", "stage", "httpcall").increment();
            throw new LifecycleException("ApiCall (" + callName + ") not sent: the turn deadline has already passed");
        }

        List<ForEachItems.Element> elements = ForEachItems.select(forEach, templateDataObjects, prePostUtils);
        int maxItems = resolveMaxBatchSize(forEach.getMaxItems(), defaultMaxBatchSize, maxBatchSizeCeiling);
        if (elements.size() > maxItems) {
            // Refused as a whole, before anything is built or sent: a truncated loop
            // would report success while quietly dropping the tail.
            throw new IllegalArgumentException("forEach of http call '" + LogSanitizer.sanitize(callName) + "' would send " + elements.size()
                    + " requests, more than its limit of " + maxItems + ". Narrow 'forEach.pathToTargetArray' or "
                    + "'forEach.templateFilterExpression', or raise 'forEach.maxItems' (at most " + maxBatchSizeCeiling + ", set by "
                    + BATCH_MAX_SIZE_CEILING_PROPERTY + ").");
        }

        boolean saveResponse = effectiveSaveResponse(call);
        Map<String, Property> conversationProperties = conversationPropertiesOf(memory);
        Function<String, Context> secretContext = secretContextOf(memory);
        String iterationName = ForEachItems.iterationName(forEach);
        // An element of an array the model supplied is model text like the array.
        ToolArgumentBodyEscaper.Guard itemGuard = guard == null ? null : guard.forIteration(forEach.getPathToTargetArray(), iterationName);

        // Built here, in order, on the turn's thread — see the method comment.
        List<Callable<ForEachItemResult>> work = new ArrayList<>(elements.size());
        // The first configuration refusal behind an item whose request was not built:
        // a "fail" step carries it, so a conversation start answers 422, not 500.
        Exception itemRefusal = null;
        for (ForEachItems.Element element : elements) {
            Map<String, Object> itemData = new LinkedHashMap<>(templateDataObjects);
            itemData.put(iterationName, element.value());
            var mocked = ruleTriggered ? ToolMockRegistry.interceptRuleCall(memory, callName, null, "httpcall") : toolPathMock;
            if (mocked != null) {
                work.add(() -> forEachItemFromResponse(call, element.index(), new MockedResponse(mocked), Set.of(), 1, saveResponse));
                continue;
            }
            BuiltRequest built;
            try {
                built = buildRequest(targetServerUrl, call, itemData, memory, conversationProperties, secretContext, itemGuard);
            } catch (RuntimeException | ITemplatingEngine.TemplateEngineException e) {
                if (e instanceof ToolArgumentBodyEscaper.ArgumentRefusedException && !(ruleTriggered && guard == null)) {
                    // The model's arguments are refused as a whole, here, while every item is
                    // still only built and none is sent: the answer names what to correct, and
                    // no partial fan-out runs that the model could not tell apart.
                    throw (ToolArgumentBodyEscaper.ArgumentRefusedException) e;
                }
                // This item's request cannot be built (a refused reference, a template
                // that does not render): nothing of it is sent, and the others still are.
                String details = "request not built: " + ForEachItems.describe(e, Set.of(), MAX_ITEM_ERROR_CHARS);
                LOGGER.warnf("forEach of http call '%s': item %d — %s", LogSanitizer.sanitize(callName), element.index(), details);
                String reason = e instanceof ToolArgumentBodyEscaper.ArgumentRefusedException
                        ? "request not built: a value cannot be used in the request path"
                        : details;
                if (itemRefusal == null && AgentConfigurationRefusal.find(e) instanceof Exception refusal) {
                    itemRefusal = refusal;
                }
                work.add(() -> ForEachItemResult.notSent(element.index(), reason));
                continue;
            }
            substitutedSecrets.addAll(built.resolvedSecrets());
            work.add(() -> sendForEachItem(call, element.index(), built, itemData, deadline, saveResponse));
        }

        // The turn deadline admits each item as its turn comes; an item that would
        // start after it is recorded as not sent. This is also where a future cost
        // reservation plugs in (BoundedFanOut.Admission).
        BoundedFanOut.Admission admission = deadline == null ? BoundedFanOut.Admission.ALWAYS : index -> {
            if (deadline.isExpired()) {
                Metrics.globalRegistry.counter("eddi.llm.turn.deadline.exceeded", "stage", "httpcall_foreach").increment();
                return "not sent: the turn deadline had passed before this item's turn came";
            }
            return null;
        };
        long waitBudget = deadline != null ? deadline.remainingMs() + FOR_EACH_WAIT_GRACE_MS : 0L;
        List<ForEachItemResult> results = BoundedFanOut.run(work, forEach.effectiveMaxConcurrency(), admission,
                new BoundedFanOut.Outcomes<>() {
                    @Override
                    public ForEachItemResult notStarted(int position, String reason) {
                        return ForEachItemResult.notSent(elements.get(position).index(), reason);
                    }

                    @Override
                    public ForEachItemResult failed(int position, Throwable failure) {
                        return new ForEachItemResult(elements.get(position).index(), null, null, null,
                                "item failed: " + ForEachItems.describe(failure, substitutedSecrets, MAX_ITEM_ERROR_CHARS), false, true, 1, false);
                    }

                    @Override
                    public ForEachItemResult unfinished(int position, boolean started) {
                        return started
                                ? new ForEachItemResult(elements.get(position).index(), null, null, null,
                                        "still running when the step stopped waiting; its result is unknown and it is not retried", true, true, 1,
                                        false)
                                : ForEachItemResult.notSent(elements.get(position).index(),
                                        "not sent: the step stopped waiting before this item could start");
                    }
                }, callerIdentityContext::propagate, waitBudget, "eddi-httpcall-foreach");

        results = ForEachItems.capTotalSize(results, resolveForEachTotalBudget(call), jsonSerialization, callName);
        List<Map<String, Object>> stored = new ArrayList<>(results.size());
        int failed = 0;
        for (ForEachItemResult itemResult : results) {
            stored.add(itemResult.toMap());
            if (!itemResult.ok()) {
                failed++;
            }
        }
        int stepCode = failed == 0 ? 200 : FOR_EACH_PARTIAL_HTTP_CODE;
        LOGGER.infof("forEach of http call '%s': %d items, %d failed", LogSanitizer.sanitize(callName), results.size(), failed);

        IWritableConversationStep currentStep = memory.getCurrentStep();
        Map<String, Object> result = new LinkedHashMap<>();
        String failureSummary = failed == 0 ? null : failed + " of " + results.size() + " forEach items failed";
        if (saveResponse) {
            String responseObjectName = call.getResponseObjectName();
            templateDataObjects.put(responseObjectName, stored);
            prePostUtils.createMemoryEntry(currentStep, stored, responseObjectName, KEY_HTTP_CALLS);
            if (failureSummary != null) {
                prePostUtils.createMemoryEntry(currentStep, failureSummary, responseObjectName + "Error", KEY_HTTP_CALLS);
                templateDataObjects.put(responseObjectName + "Error", failureSummary);
                prePostUtils.createMemoryEntry(currentStep, stepCode, responseObjectName + "HttpCode", KEY_HTTP_CALLS);
                templateDataObjects.put(responseObjectName + "HttpCode", stepCode);
            }
            result.put("body", stored);
        }
        result.put("httpCode", stepCode);

        if (failureSummary != null && forEach.failsStepOnItemFailure()) {
            // After the results are stored: the work that succeeded (and was paid
            // for) stays readable; only the step reports failure.
            throw new LifecycleException("http call '" + LogSanitizer.sanitize(callName) + "': " + failureSummary
                    + " and forEach.onItemFailure is '" + LogSanitizer.sanitize(forEach.getOnItemFailure()) + "'", itemRefusal);
        }

        Set<String> vaulted = prePostUtils.runPostResponse(memory, call.getPostResponse(), templateDataObjects, stepCode, false);
        if (vaulted != null && !vaulted.isEmpty()) {
            result.replaceAll((key, value) -> {
                Object cleaned = SecretValueScrubber.scrubDeep(value, vaulted, MemoryKeys.SECRET_INPUT_PLACEHOLDER);
                return cleaned != null ? cleaned : value;
            });
        }
        return result;
    }

    /** The budget for all items' bodies together. */
    private int resolveForEachTotalBudget(ApiCall call) {
        Integer configured = call.getForEach().getMaxTotalResponseSizeInBytes();
        return configured != null && configured > 0 ? configured : resolveMaxResponseSize(call);
    }

    /**
     * Sends one item's request, with the call's retry policy — on its own virtual
     * thread. Touches nothing shared: no memory, no template data but its own copy.
     * <p>
     * <b>An exception is never retried</b>, a timeout above all: the request may
     * have reached the API and been processed (and billed) even though no response
     * came back. The retry policy applies to responses only, as it does to a single
     * call.
     */
    private ForEachItemResult sendForEachItem(ApiCall call, int index, BuiltRequest built, Map<String, Object> itemData, TurnDeadline deadline,
                                              boolean saveResponse)
            throws InterruptedException {
        IRequest request = built.request();
        Set<String> secrets = built.resolvedSecrets();
        int attempts = 0;
        while (true) {
            if (deadline != null) {
                request.setTimeout(deadlineBoundedTimeout(resolveTimeout(call), deadline), TimeUnit.MILLISECONDS);
            }
            int delay = getDelayInMillis(call, attempts > 0, attempts);
            if (delay > 0) {
                Thread.sleep(delay);
            }
            LOGGER.debug(call.getName() + " forEach item " + index + " Request: " + (attempts > 0 ? attempts + ". retry - " : "")
                    + RequestRedactor.safeRequestLog(request, secrets, built.shownBody()));
            attempts++;
            IResponse response;
            try {
                response = request.send();
            } catch (IRequest.HttpRequestException | RuntimeException e) {
                boolean timedOut = ForEachItems.isTimeout(e);
                String reason = timedOut
                        ? "the request timed out; the API may still have processed it, so it is not retried"
                        : "the request failed: " + ForEachItems.describe(e, secrets, MAX_ITEM_ERROR_CHARS);
                LOGGER.warnf("forEach of http call '%s': item %d — %s", LogSanitizer.sanitize(call.getName()), index, reason);
                return new ForEachItemResult(index, null, null, null, reason, timedOut, true, attempts, false);
            }
            LOGGER.debug(call.getName() + " forEach item " + index + " Response: " + RequestRedactor.safeResponseLog(response, secrets));
            ForEachItemResult result = forEachItemFromResponse(call, index, response, secrets, attempts, saveResponse);
            Map<String, Object> retryData = itemData;
            if (call.getResponseObjectName() != null && result.body() != null) {
                retryData = new LinkedHashMap<>(itemData);
                retryData.put(call.getResponseObjectName(), result.body());
            }
            boolean retry = retryCall(call.getPostResponse(), retryData, attempts, response.getHttpCode(), response.getContentAsString());
            if (retry && deadline != null && !retryFitsDeadline(call, attempts, deadline)) {
                Metrics.globalRegistry.counter("eddi.llm.turn.deadline.exceeded", "stage", "httpcall_retry").increment();
                retry = false;
            }
            if (!retry) {
                return result;
            }
        }
    }

    /** One item's response, redacted and capped exactly as a single call's. */
    private ForEachItemResult forEachItemFromResponse(ApiCall call, int index, IResponse response, Set<String> secrets, int attempts,
                                                      boolean saveResponse) {
        int code = response.getHttpCode();
        boolean success = code >= 200 && code < 300;
        Map<String, String> headers = null;
        if (!isNullOrEmpty(call.getResponseHeaderObjectName())) {
            headers = redactHeaderValues(withoutCredentialHeaders(response.getHttpHeader()), secrets);
        }
        Object body = null;
        String error = null;
        if (success) {
            if (saveResponse) {
                body = successBody(call, response, secrets);
            }
        } else {
            error = "the call returned http " + code;
            if (saveResponse) {
                String errorBody = redactErrorBody(response.getContentAsString(), secrets);
                if (errorBody != null && !errorBody.isBlank()) {
                    body = SecretRedactionFilter.redact(errorBody.length() > MAX_ITEM_ERROR_BODY_CHARS
                            ? errorBody.substring(0, MAX_ITEM_ERROR_BODY_CHARS)
                            : errorBody);
                }
            }
        }
        return new ForEachItemResult(index, code, body, headers, error, false, true, attempts, false);
    }

    /**
     * A 2xx body as a single call stores it: parsed and scrubbed when it is JSON,
     * redacted text otherwise, capped at {@code maxResponseSizeInBytes}.
     */
    private Object successBody(ApiCall call, IResponse response, Set<String> secrets) {
        String rawBody = response.getContentAsString();
        Map<String, String> responseHeaders = response.getHttpHeader();
        String contentType = responseHeaders != null ? responseHeaders.get(CONTENT_TYPE) : null;
        contentType = contentType != null ? contentType.split(";")[0] : "<not-present>";
        if (CONTENT_TYPE_APPLICATION_JSON.equals(contentType)) {
            return redactedJsonResponse(rawBody, secrets, resolveMaxResponseSize(call), call.getName());
        }
        return truncateResponseBody(redactSuccessText(rawBody, secrets), resolveMaxResponseSize(call), call.getName());
    }

    @Override
    public ResolvedRequest resolve(ApiCall call, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl)
            throws LifecycleException {
        return resolve(call, memory, templateDataObjects, targetServerUrl, null);
    }

    @Override
    @SuppressWarnings("unchecked")
    public ResolvedRequest resolve(ApiCall call, IConversationMemory memory, Map<String, Object> templateDataObjects, String targetServerUrl,
                                   ToolArgumentBodyEscaper.Guard guard)
            throws LifecycleException {
        if (call == null) {
            throw new IllegalArgumentException("call cannot be null");
        }
        if (memory == null) {
            throw new IllegalArgumentException("memory cannot be null");
        }
        if (templateDataObjects == null) {
            throw new IllegalArgumentException("templateDataObjects cannot be null");
        }
        if (targetServerUrl == null || targetServerUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("targetServerUrl cannot be null or empty");
        }

        try {
            // Note the absence of executePreRequestPropertyInstructions: it writes
            // to conversation memory, and previewing a call must not change the
            // conversation. See IApiCallExecutor#resolve for what that costs.
            // A preview: built as the approved execution would build it, so a gated
            // configuration write by a mail-started turn resolves and is pinned rather
            // than approved on its tool name alone (see buildRequest).
            BuiltRequest built = buildRequest(targetServerUrl, call, templateDataObjects, memory, conversationPropertiesOf(memory),
                    secretContextOf(memory), guard, true);
            var requestMap = built.request().toMap();
            var headers = withCallerReferencesUnresolved(
                    requestMap.get(IRequest.KEY_HEADERS) instanceof Map<?, ?> h ? (Map<String, ?>) h : Map.<String, Object>of(),
                    built.callerResolvedHeaders());
            // Not part of what an approval is pinned to: the engine adds this header only
            // while somebody other than the owner approved, which is known at the resume
            // and not when the call was previewed. With it in the fingerprint, exactly
            // those approvals were refused as "the request changed". It still goes out
            // on the wire, and a configured header of that name is never sent at all.
            headers.keySet().removeIf(name -> CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER.equalsIgnoreCase(name));
            var queryParams = normalizeQueryParams(requestMap.get(IRequest.KEY_QUERY_PARAMS));
            built.callerResolvedQueryParams().forEach((name, unresolved) -> {
                if (queryParams.containsKey(name)) {
                    queryParams.put(name, List.of(unresolved));
                }
            });
            Object body = requestMap.get(IRequest.KEY_BODY);

            // The RAW body goes in: ResolvedRequest redacts it for display itself,
            // while fingerprinting what was actually resolved. Redacting here
            // instead would fingerprint the redacted form and make two different
            // credentials hash identically — see ResolvedRequest#of.
            return ResolvedRequest.of(
                    String.valueOf(requestMap.get(IRequest.KEY_METHOD)),
                    String.valueOf(requestMap.get(IRequest.KEY_URI)),
                    queryParams,
                    requestRedactor.redactHeaders(headers, built.connectionOwnedHeaders()),
                    body == null ? null : body.toString(),
                    !canExecuteDivergeFromResolve(call),
                    built.request().getDefaultUserAgent())
                    .showingBody(built.shownBody().toApprover())
                    .withoutConfiguredLiterals(configuredLiterals(targetServerUrl, call.getRequest()))
                    .withoutResolvedSecrets(built.resolvedSecrets());
        } catch (ConfigReferenceRefusedException refused) {
            // Passed through as itself, unlike every other failure here, because it is
            // the one resolve() failure that is both deterministic and safe to read:
            // execute() would refuse the very same request, and the message names a
            // reference and a field, never a resolved value. The gate refuses the call
            // on it BEFORE a human is asked to approve something that cannot run.
            //
            // Only for a call whose resolution IS what execute() builds. One that can
            // diverge (pre-request property instructions, batching, retries) may render
            // differently at execution, so its refusal here would be a guess — it falls
            // through to the generic failure below and is approved unpinned, as before.
            if (canExecuteDivergeFromResolve(call)) {
                throw new LifecycleException(
                        "could not resolve the request for ApiCall '" + LogSanitizer.sanitize(call.getName()) + "'", refused);
            }
            throw refused;
        } catch (SecretResolver.SecretChangingException changing) {
            // Transient, unlike the refusal below: the secret was being changed while its
            // grant was to be bound to the value, and a retry once it settles succeeds.
            // execute() may well run against the settled state, so this is no answer to
            // refuse the call on; it takes the generic failure and the call is approved
            // unpinned, as any other failure to preview it is.
            throw new LifecycleException(
                    "could not resolve the request for ApiCall '" + LogSanitizer.sanitize(call.getName()) + "'", changing);
        } catch (SecretResolver.SecretNotGrantedException refused) {
            // A vault grant that leaves the agent out (#1179): as deterministic as a
            // refused reference — execute() resolves with the same agent's access and
            // would refuse it again — and its message names the secret and the agent,
            // never a value. Refused at the gate, before a human approves a call that
            // cannot run; a call that can diverge falls back as above.
            if (canExecuteDivergeFromResolve(call)) {
                throw new LifecycleException(
                        "could not resolve the request for ApiCall '" + LogSanitizer.sanitize(call.getName()) + "'", refused);
            }
            throw new ConfigReferenceRefusedException(refused.getMessage());
        } catch (LiteralCredentialGuard.SteeredDestinationException refused) {
            // Deterministic too: the configuration is refused until somebody changes it,
            // so no human is asked to approve the call. The message names a field only.
            if (canExecuteDivergeFromResolve(call)) {
                throw new LifecycleException(
                        "could not resolve the request for ApiCall '" + LogSanitizer.sanitize(call.getName()) + "'", refused);
            }
            throw new ConfigReferenceRefusedException(refused.getMessage());
        } catch (ToolArgumentBodyEscaper.ArgumentRefusedException refused) {
            // The same reasoning as above: deterministic, value-free, and what
            // execute() would answer — unless execution may render differently.
            if (canExecuteDivergeFromResolve(call)) {
                throw new LifecycleException(
                        "could not resolve the request for ApiCall '" + LogSanitizer.sanitize(call.getName()) + "'", refused);
            }
            throw refused;
        } catch (Exception e) {
            // Deliberately NOT logged here — throw only. Unlike execute(), the sole
            // caller of resolve() is the gate-time/pre-execution pinning path, which
            // catches this and logs it with the severity the situation actually has:
            // a WARN saying the call will be approved unpinned (a documented, benign
            // degrade) or that execution is refused. An ERROR here would double every
            // one of those lines and label a normal degrade as breakage.
            //
            // The message is generic and the cause is attached rather than unwrapped:
            // a failure here comes out of template rendering or request building,
            // whose messages quote the material being rendered — Jackson appends the
            // offending source verbatim — so putting it in a log or an exception
            // message would leak the credential from the very operation whose job is
            // to show the approver a REDACTED request.
            throw new LifecycleException(
                    "could not resolve the request for ApiCall '" + LogSanitizer.sanitize(call.getName()) + "'", e);
        }
    }

    /**
     * The headers with every value a ${caller:...} reference was resolved into put
     * back in its unresolved form, for the HITL pin: whose token or user id a call
     * carries is authentication's business, not part of what an approval binds to.
     * The approver is routinely not the user whose turn raised the pause, and an
     * approved call runs with the approver's identity, so a header resolved from
     * ${caller:userId} differed on every cross-user approval and the call was
     * refused as changed. Everything else in such a header is still pinned.
     */
    private static Map<String, Object> withCallerReferencesUnresolved(Map<String, ?> headers, Map<String, String> callerResolved) {
        var result = new LinkedHashMap<String, Object>(headers);
        if (callerResolved == null || callerResolved.isEmpty()) {
            return result;
        }
        for (var entry : callerResolved.entrySet()) {
            for (String name : headers.keySet()) {
                if (name != null && name.equalsIgnoreCase(entry.getKey())) {
                    result.put(name, entry.getValue());
                }
            }
        }
        return result;
    }

    /**
     * Read the query parameters out of {@link IRequest#toMap()} without assuming
     * their shape.
     * <p>
     * {@code HttpClientWrapper} accumulates repeats, so the values are lists —
     * casting the map to {@code Map<String, String>} compiles, erases cleanly, and
     * then throws a {@link ClassCastException} deep in the fingerprint
     * canonicaliser. The gate-time caller catches that and approves the call
     * <em>unpinned</em>, so the failure is silent and pinning simply stops applying
     * to every endpoint that carries a query parameter. A single-valued map is
     * still accepted, because this interface has other implementations and the
     * contract has been ambiguous.
     */
    private static Map<String, List<String>> normalizeQueryParams(Object rawQueryParams) {
        if (!(rawQueryParams instanceof Map<?, ?> params)) {
            return Map.of();
        }
        var normalized = new LinkedHashMap<String, List<String>>();
        for (var entry : params.entrySet()) {
            String name = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            if (value instanceof List<?> values) {
                normalized.put(name, values.stream().map(v -> v == null ? "" : v.toString()).toList());
            } else {
                normalized.put(name, List.of(value == null ? "" : value.toString()));
            }
        }
        return normalized;
    }

    /**
     * Whether {@link #execute} can build a request this method's caller did not
     * resolve — the question a fingerprint's soundness actually turns on.
     * <p>
     * It used to ask something narrower ("does this call have pre-request property
     * instructions"), and the gap between the two questions was the fail-open in
     * the pinning design. Each miss below produces a call that is PINNED, whose
     * gate-time and pre-execution resolutions agree with each other — because both
     * skip the divergence — while {@code execute} sends something else entirely.
     * The guard then passes on a comparison that was never sound:
     * <ul>
     * <li><b>An empty-but-present {@code propertyInstructions} list.</b>
     * {@code isNullOrEmpty} treated it as absent, but
     * {@code PrePostUtils#executePreRequestPropertyInstructions} guards on
     * {@code != null}, so the pre-request step runs in {@code execute} and never in
     * {@code resolve}. Its instructions exist to change the properties the request
     * templates, so the request sent can differ from the one previewed. (It also
     * used to rebuild the template data from memory, dropping the model arguments,
     * which made even an empty list diverge.) Hence {@code != null}, the predicate
     * of the code that actually runs.</li>
     * <li><b>{@code fireAndForget} with {@code preRequest.batchRequests}.</b>
     * {@code execute} routes to {@code executeFireAndForgetCalls}, which calls
     * {@code buildRequest} once PER iteration object — N distinct requests, none of
     * them the single one {@code resolve} builds (the iteration variable renders
     * empty there). {@code batchRequests} is a different field from
     * {@code propertyInstructions}, so this was pinned, and an approver shown one
     * request authorised N unreviewed ones.</li>
     * </ul>
     * Returning true here means unpinnable, not refused: the call still needs its
     * approval, it is previewed best-effort, and only the fingerprint enforcement
     * is skipped — which is the honest state for a request we genuinely cannot pin,
     * rather than a pin we cannot honour.
     */
    private static boolean canExecuteDivergeFromResolve(ApiCall call) {
        // forEach builds one request per element; the iteration variable renders
        // empty in the single request resolve() builds.
        if (call.getForEach() != null) {
            return true;
        }
        var preRequest = call.getPreRequest();
        if (preRequest != null && preRequest.getPropertyInstructions() != null) {
            return true;
        }
        // One resolved request cannot stand for N. Guarded on fireAndForget too
        // because that is what selects the batching branch in execute().
        if (Boolean.TRUE.equals(call.getFireAndForget()) && preRequest != null && preRequest.getBatchRequests() != null) {
            return true;
        }
        // Same argument, different loop: buildRequest sits INSIDE execute()'s
        // retry do-while, and between attempts the shared templateDataObjects
        // map gains {responseObjectName} and the response headers (a failed
        // attempt's …Error and …HttpCode are removed again before the next
        // attempt is built). A call whose path, body or headers template any of those
        // sends attempts 2..N as requests that were never resolved, never
        // previewed and never fingerprinted — while the approver saw only
        // attempt 1. Keyed on the instruction being present and actually able
        // to fire (maxRetries >= 1), which is exactly what retryCall() tests.
        var postResponse = call.getPostResponse();
        if (postResponse instanceof HttpPostResponse httpPostResponse) {
            var retry = httpPostResponse.getRetryApiCallInstruction();
            return retry != null && retry.getMaxRetries() >= 1;
        }
        return false;
    }

    private IResponse executeAndMeasureRequest(ApiCall call, BuiltRequest built, boolean retryCall, int amountOfExecutions)
            throws IRequest.HttpRequestException, ExecutionException, InterruptedException {

        IRequest request = built.request();
        Set<String> resolvedSecrets = built.resolvedSecrets();
        LOGGER.debug(call.getName() + " Request: " + (amountOfExecutions > 0 ? amountOfExecutions + ". retry - " : "")
                + RequestRedactor.safeRequestLog(request, resolvedSecrets, built.shownBody()));
        int delayInMillis = getDelayInMillis(call, retryCall, amountOfExecutions);

        long executionStart = currentTimeMillis();
        IResponse response = executeRequest(request, delayInMillis);
        long executionEnd = currentTimeMillis();
        long duration = executionEnd - executionStart;

        LOGGER.debug(call.getName() + " Response: " + RequestRedactor.safeResponseLog(response, resolvedSecrets));
        LOGGER.info(call.getName()
                + format(" Execution time: Duration: %sms Delay: %sms Total: %sms\n", duration, delayInMillis, duration + delayInMillis));

        return response;
    }

    private void executeFireAndForgetCalls(String targetServerUrl, ApiCall call, Map<String, Object> templateDataObjects, IConversationMemory memory,
                                           Map<String, Property> conversationProperties, Function<String, Context> secretContext,
                                           ToolArgumentBodyEscaper.Guard guard)
            throws ITemplatingEngine.TemplateEngineException, IRequest.HttpRequestException {

        var preRequest = call.getPreRequest();
        var callName = call.getName();

        if (preRequest != null && preRequest.getBatchRequests() != null) {
            BatchRequestBuildingInstruction batchRequest = preRequest.getBatchRequests();
            // Read, not defaulted in place: the instruction is part of the cached
            // configuration every conversation of the agent shares.
            boolean executeCallsSequentially = Boolean.TRUE.equals(batchRequest.getExecuteCallsSequentially());

            // Every request is built here, on the turn's own thread, and only the sending
            // goes to the background. A request that cannot be built — an unsatisfiable
            // ${caller:...} or ${connection:...} reference, an expired secret context
            // value — then fails the turn exactly as a single fire-and-forget call does,
            // instead of being logged by a worker nobody reads while the turn reports
            // success. It also means the request sees the turn's template data as it is
            // now, not as it is when a worker gets to it. Each request gets its own copy of
            // the template data, so the iteration variable never leaks into the calls that
            // run after this one.
            List<Object> batchIterationList = prePostUtils.buildIterationValues(batchRequest.getIterationObjectName(),
                    batchRequest.getPathToTargetArray(), batchRequest.getTemplateFilterExpression(), templateDataObjects);
            int maxBatchSize = resolveMaxBatchSize(batchRequest.getMaxBatchSize(), defaultMaxBatchSize, maxBatchSizeCeiling);
            if (batchRequest.getMaxBatchSize() != null && batchRequest.getMaxBatchSize() > maxBatchSize) {
                // Saving such a config is refused; one stored before the ceiling was
                // lowered still runs, at the ceiling, and says so.
                LOGGER.warnf("http call '%s' sets maxBatchSize %d, above the deployment ceiling %d (%s) — using %d",
                        LogSanitizer.sanitize(callName), batchRequest.getMaxBatchSize(), maxBatchSizeCeiling, BATCH_MAX_SIZE_CEILING_PROPERTY,
                        maxBatchSize);
            }
            if (batchIterationList.size() > maxBatchSize) {
                // Refused as a whole, before anything is built or sent: a truncated batch
                // would report success while quietly dropping the tail.
                throw new IllegalArgumentException("Batch of http call '" + callName + "' would send " + batchIterationList.size()
                        + " requests, more than its limit of " + maxBatchSize + ". Narrow 'pathToTargetArray' or "
                        + "'templateFilterExpression', or raise 'preRequest.batchRequests.maxBatchSize' (at most "
                        + maxBatchSizeCeiling + ", set by " + BATCH_MAX_SIZE_CEILING_PROPERTY + ").");
            }
            // Each request is kept as the BuiltRequest it came back as, not just its
            // IRequest: the plaintexts the build resolved are what the log line below has
            // to be redacted by, and only the build knows them.
            List<BuiltRequest> requests = new ArrayList<>(batchIterationList.size());
            ToolArgumentBodyEscaper.Guard itemGuard = guard == null
                    ? null
                    : guard.forIteration(batchRequest.getPathToTargetArray(), batchRequest.getIterationObjectName());
            for (Object iterationObject : batchIterationList) {
                Map<String, Object> iterationData = new LinkedHashMap<>(templateDataObjects);
                iterationData.put(batchRequest.getIterationObjectName(), iterationObject);
                requests.add(buildRequest(targetServerUrl, call, iterationData, memory, conversationProperties, secretContext, itemGuard));
            }

            // The sending runs on a thread of its own; propagate() keeps the turn's
            // bindings available there for anything the send itself resolves.
            runtime.submitCallable(callerIdentityContext.propagate(() -> {
                sendBatch(requests, callName, executeCallsSequentially);
                return null;
            }), null);
        } else {
            executeFireAndForgetCall(buildRequest(targetServerUrl, call, templateDataObjects, memory, conversationProperties, secretContext, guard),
                    callName);
        }
    }

    /**
     * Sends a fire-and-forget batch on the batch's own thread, in order: each
     * request in turn, or, concurrently, each dispatched in turn without waiting
     * for its response. A request that fails — a timeout, a refused connection — is
     * logged with its position and the rest are still sent: the batch used to be
     * one task that a single exception ended, dropping every later request without
     * a word while the turn had long reported success. A concurrent request that
     * fails asynchronously never stopped the others; now one whose dispatch throws
     * does not either. An interrupted thread stops sending: the runtime is shutting
     * the task down.
     */
    private static void sendBatch(List<BuiltRequest> requests, String callName, boolean sequentially) {
        int total = requests.size();
        int failed = 0;
        for (int i = 0; i < total; i++) {
            if (Thread.currentThread().isInterrupted()) {
                LOGGER.warnf("fire-and-forget batch of http call '%s' interrupted: %d of %d requests not sent", LogSanitizer.sanitize(callName),
                        total - i, total);
                break;
            }
            BuiltRequest built = requests.get(i);
            try {
                if (sequentially) {
                    IRequest request = built.request();
                    long executionStart = currentTimeMillis();
                    LOGGER.debug(callName + " Batch Request: " + RequestRedactor.safeRequestLog(request, built.resolvedSecrets(), built.shownBody()));
                    IResponse response = request.send();
                    logExecutionResponse(response, built.resolvedSecrets(), callName, executionStart, currentTimeMillis(), false);
                } else {
                    executeFireAndForgetCall(built, callName);
                }
            } catch (IRequest.HttpRequestException | RuntimeException e) {
                failed++;
                LOGGER.warnf("fire-and-forget batch of http call '%s': request %d of %d failed, continuing with the rest: %s",
                        LogSanitizer.sanitize(callName), i + 1, total, ForEachItems.describe(e, built.resolvedSecrets(), MAX_ITEM_ERROR_CHARS));
            }
        }
        if (failed > 0) {
            LOGGER.warnf("fire-and-forget batch of http call '%s': %d of %d requests failed", LogSanitizer.sanitize(callName), failed, total);
        }
    }

    /**
     * The batch size limit in force: the deployment default when the config sets
     * none (or a non-positive value), otherwise the configured value — both capped
     * at the deployment ceiling.
     */
    static int resolveMaxBatchSize(Integer configured, int defaultSize, int ceiling) {
        int effective = configured == null || configured <= 0 ? defaultSize : configured;
        return Math.max(1, Math.min(effective, ceiling));
    }

    private static void executeFireAndForgetCall(BuiltRequest built, String httpCallsName) throws IRequest.HttpRequestException {

        IRequest request = built.request();
        LOGGER.debug(httpCallsName + " Request (f'n'f): " + RequestRedactor.safeRequestLog(request, built.resolvedSecrets(), built.shownBody()));
        long executionStart = currentTimeMillis();
        request.send(res -> logExecutionResponse(res, built.resolvedSecrets(), httpCallsName, executionStart, currentTimeMillis(), true));
    }

    private static void logExecutionResponse(IResponse response, Set<String> resolvedSecrets, String httpCallsName, long executionStart,
                                             long executionEnd, boolean fireAndForget) {

        long duration = executionEnd - executionStart;
        LOGGER.debug(
                httpCallsName + " Response " + (fireAndForget ? "(f'n'f)" : "") + ": " + RequestRedactor.safeResponseLog(response, resolvedSecrets));
        // No trailing "\n": the console pattern ends in %n, and a newline in a log
        // MESSAGE is now escaped rather than printed (CWE-117), so this one would
        // render as a literal "\n" at the end of the line.
        LOGGER.info(httpCallsName + format(" Execution time: %sms", duration));
    }

    /**
     * Sets {@link TurnOrigin#HEADER} on {@code request} when the turn on this
     * thread is tainted, replacing whatever a configuration put there.
     */
    static void applyTurnOrigin(IRequest request) {
        applyTurnOrigin(request, false);
    }

    /**
     * As {@link #applyTurnOrigin(IRequest)}, and on a tainted request also
     * {@link TurnOrigin#APPROVED_HEADER}: {@code true} when this request is the
     * approved execution of a gated call, {@code false} otherwise — replacing any
     * configured value either way, so no configuration can claim an approval.
     */
    static void applyTurnOrigin(IRequest request, boolean approved) {
        String origin = TurnOrigin.current();
        if (request != null && origin != null) {
            request.setHttpHeader(TurnOrigin.HEADER, origin);
            request.setHttpHeader(TurnOrigin.APPROVED_HEADER, String.valueOf(approved));
        }
        applyStartedTurnsCallerless(request);
    }

    /**
     * Sets {@link CallerIdentityContext#STARTED_TURNS_CALLERLESS_HEADER} on
     * {@code request} while an approver is bound to this thread: an EDDI the
     * request reaches then starts turns with no caller, whatever token the request
     * carries.
     */
    static void applyStartedTurnsCallerless(IRequest request) {
        if (request != null && CallerIdentityContext.approverBoundHere()) {
            request.setHttpHeader(CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER, "true");
        }
    }

    /**
     * The conversation a request is built for, from the template data's
     * {@code conversationInfo}, or {@code null}.
     */
    static String conversationIdOf(Map<String, Object> templateDataObjects) {
        return templateDataObjects != null && templateDataObjects.get("conversationInfo") instanceof Map<?, ?> info
                && info.get("conversationId") != null ? String.valueOf(info.get("conversationId")) : null;
    }

    // Package-private for unit testing of the backoff curve.
    static int getDelayInMillis(ApiCall call, boolean retryCall, int amountOfExecutions) {
        int delayInMillis = 0;

        if (retryCall) {
            var retryInstruction = call.getPostResponse().getRetryApiCallInstruction();
            Integer baseDelay = retryInstruction.getExponentialBackoffDelayInMillis();
            if (baseDelay != null && baseDelay > 0) {
                // True exponential backoff: base * 2^(attempt-1), capped to avoid
                // overflow and unbounded waits. (Previously linear: base * attempt.)
                int exponent = Math.max(0, amountOfExecutions - 1);
                long computed = (long) baseDelay << Math.min(exponent, 20);
                delayInMillis = (int) Math.min(computed, resolveMaxBackoffInMillis(retryInstruction));
            }
        }

        if (delayInMillis == 0) {
            var preRequest = call.getPreRequest();
            delayInMillis = preRequest == null ? 0 : preRequest.getDelayBeforeExecutingInMillis();
        }

        return delayInMillis;
    }

    /**
     * Backoff ceiling for one retry: the configured value if it is lower than
     * {@link #MAX_BACKOFF_MILLIS}, otherwise the hard ceiling. A configuration can
     * only shorten the wait, never push it past the turn budget.
     */
    private static int resolveMaxBackoffInMillis(RetryApiCallInstruction retryInstruction) {
        Integer configuredMaxBackoff = retryInstruction.getMaxBackoffDelayInMillis();
        if (configuredMaxBackoff == null || configuredMaxBackoff <= 0) {
            return MAX_BACKOFF_MILLIS;
        }

        return Math.min(configuredMaxBackoff, MAX_BACKOFF_MILLIS);
    }

    /**
     * The call's timeout, shortened to what the turn can still spare: what is left
     * after the reserve, or all of what is left when that is almost nothing (the
     * call is still attempted, with the time there is).
     */
    static long deadlineBoundedTimeout(long configuredMs, TurnDeadline deadline) {
        long budget = deadline.remainingAfterReserveMs();
        if (budget < MIN_DEADLINE_CALL_BUDGET_MS) {
            budget = deadline.remainingMs();
        }
        return Math.max(1L, Math.min(configuredMs, budget));
    }

    /**
     * Whether another attempt of {@code call} fits: the retry backoff plus a call
     * of at least {@code min(timeout, 3 s)} must remain after the reserve.
     * {@code amountOfExecutions} is how many attempts have been made.
     */
    boolean retryFitsDeadline(ApiCall call, int amountOfExecutions, TurnDeadline deadline) {
        long delay = getDelayInMillis(call, true, amountOfExecutions);
        long attempt = Math.min(resolveTimeout(call), TurnDeadline.MIN_ATTEMPT_MS);
        return deadline.remainingAfterReserveMs() >= delay + attempt;
    }

    /**
     * Request timeout for this call: the per-call value if configured, otherwise
     * the deployment-wide default.
     */
    private long resolveTimeout(ApiCall call) {
        Integer configuredTimeout = call.getTimeoutInMillis();
        return configuredTimeout != null && configuredTimeout > 0 ? configuredTimeout : defaultTimeoutInMillis;
    }

    /**
     * How much of the response body is kept in conversation memory: the per-call
     * value if configured, otherwise the deployment-wide default. Anything beyond
     * this is truncated, not rejected.
     */
    private int resolveMaxResponseSize(ApiCall call) {
        Integer configuredMaxResponseSize = call.getMaxResponseSizeInBytes();
        return configuredMaxResponseSize != null && configuredMaxResponseSize > 0 ? configuredMaxResponseSize : defaultMaxResponseSizeInBytes;
    }

    /**
     * How much the http client is allowed to buffer before it fails the call
     * outright. Always at least {@link #MAX_TRANSPORT_RESPONSE_SIZE_BYTES}, and
     * never below the memory cap — a call that legitimately configures a very large
     * {@code maxResponseSizeInBytes} must not be rejected by the transport before
     * its own cap applies.
     */
    private int resolveTransportResponseSize(ApiCall call) {
        return Math.max(resolveMaxResponseSize(call), MAX_TRANSPORT_RESPONSE_SIZE_BYTES);
    }

    /**
     * An application/json success body, redacted and capped.
     * <p>
     * The whole body is parsed and scrubbed as a tree FIRST — from the unredacted
     * text, so a secret is removed from string values and replaces a number only
     * when it IS the number, the JSON stays valid and no digit run inside an
     * unrelated number is rewritten. Only then is the size limit applied: a body
     * over it is serialized from the scrubbed tree and cut. Cutting first made an
     * oversize body invalid JSON, and the text fallback it then took removes only
     * secrets of {@link #MIN_SUCCESS_BODY_REDACTION_LENGTH} characters or more, so
     * a short credential echoed as a JSON value survived. A body that is not valid
     * JSON at all is redacted as text, before it is cut.
     */
    Object redactedJsonResponse(String rawBody, Set<String> resolvedSecrets, int maxResponseSize, String callName) {
        Object tree;
        try {
            tree = jsonSerialization.deserialize(rawBody, Object.class);
        } catch (IOException jsonEx) {
            // Jackson quotes the offending token, which may be a resolved credential the
            // server echoed back; remove every substituted value before logging.
            LOGGER.warnf("ApiCall (%s) returned application/json but body is not valid JSON, falling back to raw string: %s", callName,
                    RequestRedactor.redactResolvedSecrets(jsonEx.getMessage(), resolvedSecrets));
            return truncateResponseBody(redactSuccessText(rawBody, resolvedSecrets), maxResponseSize, callName);
        }
        Object redacted = redactSuccessTree(tree, resolvedSecrets);
        if (rawBody == null || rawBody.length() <= maxResponseSize) {
            return redacted;
        }
        try {
            return truncateResponseBody(jsonSerialization.serialize(redacted), maxResponseSize, callName);
        } catch (IOException serializeEx) {
            // The tree came out of the same serializer, so this is not expected. The raw
            // text is redacted of every substituted secret, whatever its length.
            LOGGER.warnf("ApiCall (%s) response could not be re-serialized after redaction: %s", callName, serializeEx.getMessage());
            return truncateResponseBody(RequestRedactor.redactResolvedSecrets(rawBody, resolvedSecrets), maxResponseSize, callName);
        }
    }

    /**
     * Cut an over-long response body down to the configured cap before it is
     * written to conversation memory. The cap is a byte budget applied to the
     * character count, which is a conservative approximation for multi-byte
     * content.
     */
    // Package-private for unit testing.
    static String truncateResponseBody(String responseBody, int maxResponseSize, String callName) {
        if (responseBody == null || responseBody.length() <= maxResponseSize) {
            return responseBody;
        }

        LOGGER.warnf("ApiCall (%s) response of %s chars exceeds the configured maximum of %s — truncating before storing it in memory.", callName,
                responseBody.length(), maxResponseSize);

        return responseBody.substring(0, maxResponseSize);
    }

    private IResponse executeRequest(IRequest request, int delay) throws IRequest.HttpRequestException, ExecutionException, InterruptedException {

        // The caller is a turn (or retry) thread that would block on the result
        // anyway, so the delay is spent right here. Handing the send to the single
        // shared "eddi-scheduler" thread made every delayed call in the node queue
        // behind one blocking HTTP round trip, and a cancelled wait left the queued
        // send to fire later. An interrupt during the sleep now ends the wait
        // before anything is sent.
        if (delay > 0) {
            Thread.sleep(delay);
        }
        return request.send();
    }

    private boolean retryCall(HttpPostResponse postResponse, Map<String, Object> conversationValues, int amountOfExecutions, int httpCode,
                              String contentAsString) {

        if (isNullOrEmpty(postResponse)) {
            return false;
        }

        var retryApiCallInstruction = postResponse.getRetryApiCallInstruction();
        if (isNullOrEmpty(retryApiCallInstruction)) {
            return false;
        }

        int maxRetries = retryApiCallInstruction.getMaxRetries();
        if (maxRetries >= 1 && maxRetries >= amountOfExecutions) {

            var retryOnHttpCodes = retryApiCallInstruction.getRetryOnHttpCodes();
            if (!isNullOrEmpty(retryOnHttpCodes) && retryOnHttpCodes.contains(httpCode)) {
                return true;
            }

            var valuePathMatchers = retryApiCallInstruction.getResponseValuePathMatchers();
            if (!isNullOrEmpty(contentAsString) && !isNullOrEmpty(valuePathMatchers)) {
                for (var valuePathMatcher : valuePathMatchers) {
                    boolean success = executeValuePath(conversationValues, valuePathMatcher.getValuePath(), valuePathMatcher.getEquals(),
                            valuePathMatcher.getContains());

                    if (valuePathMatcher.getTrueIfNoMatch() != success) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    /**
     * The plaintexts substituted into one request (the set every redaction reads)
     * plus the references they came from, which the destination check needs after
     * the target URL is known.
     */
    static final class ResolvedSecrets extends HashSet<String> {
        private final Set<String> vaultReferences = new LinkedHashSet<>();
        /** On whose behalf every reference in this request is resolved. */
        private final transient SecretAccess access;
        /** The ones the configuration holds as literals, and no reference resolved. */
        private final Set<String> configured = new HashSet<>();

        ResolvedSecrets(SecretAccess access) {
            this.access = access;
        }

        @Override
        public boolean add(String plaintext) {
            configured.remove(plaintext);
            return super.add(plaintext);
        }

        void addConfigured(Set<String> literals) {
            for (String literal : literals) {
                if (super.add(literal)) {
                    configured.add(literal);
                }
            }
        }

        /**
         * Replaced in the values of a response only: a literal is often a word the
         * response also uses as a field name, and an agent reads its data by name.
         */
        Set<String> configured() {
            return configured;
        }

        SecretAccess access() {
            return access;
        }

        Set<String> vaultReferences() {
            return vaultReferences;
        }
    }

    /**
     * A request ready to send, together with the names of the headers a connection
     * filled.
     * <p>
     * The names travel with the request because the request itself cannot say: by
     * the time {@link IRequest#toMap()} is read back, a connection-supplied
     * {@code X-Amp-Id} is indistinguishable from a plain one, and neither its name
     * nor its value need match any credential heuristic. Both consumers of the
     * built request — the debug record persisted to memory and the HITL approval
     * preview — hand this set to {@link RequestRedactor}, so a credential is
     * redacted because the executor <em>knows</em> it is one rather than because it
     * happens to look like one.
     *
     * @param request
     *            the request, still carrying every live credential
     * @param connectionOwnedHeaders
     *            header names written from a {@code ${connection:…}} reference;
     *            never null, empty when none was
     * @param resolvedSecrets
     *            the secret plaintexts substituted into this request, which every
     *            redaction of its debug record, errors and response masks
     * @param shownBody
     *            the body for whatever is recorded, logged or shown
     */
    record BuiltRequest(IRequest request, Set<String> connectionOwnedHeaders, Set<String> resolvedSecrets,
            Map<String, String> callerResolvedHeaders, Map<String, String> callerResolvedQueryParams, ShownBody shownBody) {
    }

    /**
     * The rendered body without the credentials the configuration holds in it.
     *
     * @param text
     *            for the record and the log; {@code null} when there is nothing to
     *            hide: the body is shown as it is sent
     * @param toApprover
     *            the same for the approval preview, which shows what the call takes
     *            from its arguments under a credential name
     * @param literalsHidden
     *            see {@link ConfiguredBodyMask#located()}
     */
    record ShownBody(String text, String toApprover, boolean literalsHidden) {

        /** Puts this body in place of the sent one in {@link IRequest#toMap()}. */
        Map<String, Object> in(Map<String, Object> requestMap) {
            Map<String, Object> shown = new HashMap<>(requestMap);
            if (text != null && shown.get(IRequest.KEY_BODY) != null) {
                shown.put(IRequest.KEY_BODY, text);
            }
            if (literalsHidden) {
                shown.put(ConfigSecretRedactor.LITERALS_HIDDEN, true);
            }
            return shown;
        }
    }

    private static String stringOf(Object value) {
        return value == null ? null : value.toString();
    }

    /**
     * Build the request, making sure no failure on the way carries a plaintext the
     * build already substituted.
     * <p>
     * {@code URI.create} quotes the whole string it rejects, and the path is
     * resolved before it is parsed — so a secret in a URL path (a webhook token, a
     * Segment write key) used to reach the ERROR log and the task-error digest
     * through "Illegal character in path at index 42: https://…/&lt;secret&gt;/…".
     * The same holds for any other exception whose message quotes the request.
     */
    private BuiltRequest buildRequest(String targetServerUrl, ApiCall call, Map<String, Object> templateDataObjects, IConversationMemory memory,
                                      Map<String, Property> conversationProperties, Function<String, Context> secretContext,
                                      ToolArgumentBodyEscaper.Guard guard)
            throws ITemplatingEngine.TemplateEngineException {
        return buildRequest(targetServerUrl, call, templateDataObjects, memory, conversationProperties, secretContext, guard, false);
    }

    /**
     * As the seven-argument form; {@code preview} is {@code true} only for
     * {@link #resolve}, which builds a gated call's request for its approval card
     * and its pin, and never sends it.
     */
    private BuiltRequest buildRequest(String targetServerUrl, ApiCall call, Map<String, Object> templateDataObjects, IConversationMemory memory,
                                      Map<String, Property> conversationProperties, Function<String, Context> secretContext,
                                      ToolArgumentBodyEscaper.Guard guard, boolean preview)
            throws ITemplatingEngine.TemplateEngineException {
        var resolvedSecrets = new ResolvedSecrets(secretAccessOf(memory));
        try {
            BuiltRequest built = buildRequest(targetServerUrl, call, templateDataObjects, memory, conversationProperties, secretContext,
                    resolvedSecrets,
                    guard, preview);
            if (ApprovedCallScope.isActive()) {
                // A human-approved tool call: judge the request exactly as it will be
                // sent, after preRequest.propertyInstructions ran — the preview the
                // resumer checked before execution is built without them.
                Map<String, Object> outgoing = built.request().toMap();
                ApprovedCallScope.checkOutgoing(stringOf(outgoing.get(IRequest.KEY_METHOD)), stringOf(outgoing.get(IRequest.KEY_URI)),
                        stringOf(outgoing.get(IRequest.KEY_BODY)));
            }
            return built;
        } catch (SecretResolver.MisconfiguredVaultReferenceException e) {
            // Shown to the caller of a refused conversation start: say which call it is.
            // Built from reference names only, so there is no plaintext to redact.
            throw new SecretResolver.MisconfiguredVaultReferenceException("API call '" + call.getName() + "': " + e.getMessage(), e);
        } catch (RuntimeException | ITemplatingEngine.TemplateEngineException e) {
            // A template failure after an earlier part of the request resolved a secret
            // is checked, and would otherwise reach the caller's log before these
            // plaintexts join its redaction set.
            RuntimeException safe = withoutSecrets(e, resolvedSecrets);
            if (safe != null) {
                throw safe;
            }
            throw e;
        }
    }

    /**
     * A copy of {@code failure} with every {@code secrets} plaintext removed from
     * its message, or {@code null} when neither it nor any cause mentions one. The
     * copy deliberately has no cause: the original chain quotes the same text.
     */
    static RuntimeException withoutSecrets(Throwable failure, Set<String> secrets) {
        // The encoded forms too: a timeout message quotes the request URI, where a
        // secret in the query is percent-encoded.
        Set<String> needles = SecretEncodings.withEncodedForms(secrets, MIN_SUCCESS_BODY_REDACTION_LENGTH);
        boolean mentioned = false;
        for (Throwable t = failure; t != null && !mentioned; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            // A failed render quotes the template, in which configured literals are marked.
            if (message != null && !RequestRedactor.redactResolvedSecrets(ConfiguredBodyMask.clean(message), needles).equals(message)) {
                mentioned = true;
            }
        }
        if (!mentioned) {
            return null;
        }
        String redacted = RequestRedactor.redactResolvedSecrets(ConfiguredBodyMask.clean(String.valueOf(failure.getMessage())), needles);
        String message = failure.getClass().getSimpleName() + ": " + redacted
                + " (a resolved secret was removed from this message; the original exception is not kept because it quotes it)";
        // The cause chain is dropped, so a configuration refusal in it must be
        // re-marked on the copy or a conversation start would answer 500, not 422.
        return AgentConfigurationRefusal.find(failure) != null ? new RedactedRefusalException(message) : new IllegalArgumentException(message);
    }

    /**
     * The secret-free copy of an exception that carried an
     * {@link AgentConfigurationRefusal}: same marker, no cause, redacted message.
     */
    static final class RedactedRefusalException extends IllegalArgumentException implements AgentConfigurationRefusal {
        private static final long serialVersionUID = 1L;

        RedactedRefusalException(String message) {
            super(message);
        }
    }

    /**
     * Below this length a substituted secret is not searched for inside the text of
     * a SUCCESS body — a vaulted Basic-auth username such as {@code alice} or a
     * short account id would otherwise be rewritten inside ordinary data. It is
     * still replaced where a JSON value IS the secret. Error bodies and logs redact
     * every length: there the value is the failure reason, not data.
     */
    static final int MIN_SUCCESS_BODY_REDACTION_LENGTH = 8;

    /**
     * A non-2xx body, redacted the same way for a single call and for every forEach
     * item: each resolved secret verbatim, plus the encoded forms of those long
     * enough to be unambiguous (a Basic-auth header echoed as base64, a key echoed
     * URL-encoded). Both paths call this so they cannot diverge again.
     */
    static String redactErrorBody(String body, Set<String> resolvedSecrets) {
        return RequestRedactor.redactResolvedSecrets(body, SecretEncodings.withEncodedForms(resolvedSecrets, MIN_SUCCESS_BODY_REDACTION_LENGTH));
    }

    /**
     * A success body treated as text: only secrets long enough to be unambiguous.
     */
    static String redactSuccessText(String body, Set<String> resolvedSecrets) {
        return RequestRedactor.redactResolvedSecrets(body, longSecrets(resolvedSecrets));
    }

    /**
     * A parsed JSON success body: long secrets removed from string values, short
     * ones only where a value equals them, numbers only when they are the secret.
     */
    static Object redactSuccessTree(Object tree, Set<String> resolvedSecrets) {
        if (tree == null || resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return tree;
        }
        Set<String> literals = resolvedSecrets instanceof ResolvedSecrets own ? longSecrets(own.configured()) : Set.of();
        Set<String> longOnes = longSecrets(resolvedSecrets);
        Set<String> shortOnes = new HashSet<>(resolvedSecrets);
        shortOnes.removeAll(longOnes);
        longOnes.removeAll(literals);
        Object cleaned = longOnes.isEmpty() ? null : SecretValueScrubber.scrubDeep(tree, longOnes, RequestRedactor.REDACTED);
        Object current = cleaned != null ? cleaned : tree;
        cleaned = literals.isEmpty() ? null : SecretValueScrubber.scrubDeepKeepingReferences(current, literals, RequestRedactor.REDACTED);
        current = cleaned != null ? cleaned : current;
        Object exactCleaned = shortOnes.isEmpty()
                ? null
                : SecretValueScrubber.scrubDeepExact(current,
                        SecretEncodings.withEncodedForms(shortOnes, SecretValueScrubber.MIN_SEARCHED_SECRET_INPUT_LENGTH), RequestRedactor.REDACTED);
        return exactCleaned != null ? exactCleaned : current;
    }

    private static Set<String> longSecrets(Set<String> resolvedSecrets) {
        if (resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return Set.of();
        }
        Set<String> longOnes = new HashSet<>();
        for (String secret : resolvedSecrets) {
            if (secret != null && secret.length() >= MIN_SUCCESS_BODY_REDACTION_LENGTH) {
                longOnes.add(secret);
            }
        }
        return SecretEncodings.withEncodedForms(longOnes, MIN_SUCCESS_BODY_REDACTION_LENGTH);
    }

    /**
     * The caller-token reference, whose resolved value is added to the redaction
     * set.
     */
    private static final String CALLER_TOKEN_REFERENCE = "${caller:token}";

    /**
     * Record a credential the request carries so a response echoing it is redacted
     * like a vault plaintext. A header value such as {@code Bearer <token>} is also
     * recorded without its scheme, because an echo quotes the token, not the
     * header.
     */
    private static void addCredential(Set<String> resolvedSecrets, String credential) {
        if (credential == null || credential.isBlank()) {
            return;
        }
        resolvedSecrets.add(credential);
        int space = credential.lastIndexOf(' ');
        if (space > 0 && credential.length() - space - 1 >= MIN_SCHEMELESS_CREDENTIAL_LENGTH) {
            resolvedSecrets.add(credential.substring(space + 1));
        }
    }

    /**
     * Shorter scheme-less remainders are not recorded: they would redact ordinary
     * text.
     */
    private static final int MIN_SCHEMELESS_CREDENTIAL_LENGTH = 8;

    /**
     * Response headers with the plaintexts this request substituted removed from
     * their values — a server may echo a credential back in a header as easily as
     * in a body.
     */
    private static Map<String, String> redactHeaderValues(Map<String, String> headers, Set<String> resolvedSecrets) {
        if (headers == null || resolvedSecrets == null || resolvedSecrets.isEmpty()) {
            return headers;
        }
        var redacted = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        Set<String> needles = SecretEncodings.withEncodedForms(resolvedSecrets, MIN_SUCCESS_BODY_REDACTION_LENGTH);
        headers.forEach((name, value) -> redacted.put(name, RequestRedactor.redactResolvedSecrets(value, needles)));
        return redacted;
    }

    /**
     * The request URL before templating: an absolute {@code http...} path as is,
     * otherwise the path joined to {@code targetServerUrl} with one slash. Shared
     * with the save-time reference check of approved-result actions, so both read
     * the same URL.
     */
    public static String targetDestination(String targetServerUrl, String rawPath) {
        String path = rawPath == null ? "" : rawPath.trim();
        if (!path.startsWith(SLASH_CHAR) && !path.isEmpty() && !path.startsWith("http")) {
            path = SLASH_CHAR + path;
        }
        return path.startsWith("http") ? path : (targetServerUrl == null ? "" : targetServerUrl) + path;
    }

    private static ConfigSecretRedactor.RequestLiterals configuredLiterals(String targetServerUrl, Request request) {
        return ConfigSecretRedactor.requestLiterals(targetDestination(targetServerUrl, request.getPath()), request.getHeaders(),
                request.getQueryParams(), request.getBody());
    }

    private BuiltRequest buildRequest(String targetServerUrl, ApiCall call, Map<String, Object> templateDataObjects, IConversationMemory memory,
                                      Map<String, Property> conversationProperties, Function<String, Context> secretContext,
                                      ResolvedSecrets resolvedSecrets, ToolArgumentBodyEscaper.Guard guard, boolean preview)
            throws ITemplatingEngine.TemplateEngineException {

        Request requestConfig = call.getRequest();
        var targetDestination = targetDestination(targetServerUrl, requestConfig.getPath().trim());
        // A literal the configuration read hides is redacted wherever the request is
        // recorded, and from a response that echoes it, like a resolved secret.
        // Before anything that can fail with a message quoting the request.
        var configuredLiterals = configuredLiterals(targetServerUrl, requestConfig);
        resolvedSecrets.addConfigured(configuredLiterals.values());
        rejectTemplatedAuthority(targetDestination);
        if (literalCredentialGuard != null && configuredLiterals.holdsCredential()) {
            literalCredentialGuard.requireFixedTarget(targetDestination, "API call '" + call.getName() + "'");
        }
        // The only host a ${context:…} header may go to: the configuration's own
        // target, with deployment-wide variables (never conversation data) applied.
        String configuredTarget = targetServerUrl.contains("${vars:") ? globalVariableResolver.resolveValue(targetServerUrl) : targetServerUrl;
        var targetUriStr = templateTargetUri(targetDestination, templateDataObjects);
        // Resolve global variable references, then vault references in URL
        targetUriStr = resolveGuardedVariables(targetDestination, targetUriStr, "the request path", templateDataObjects, conversationProperties,
                memory);
        targetUriStr = resolveSecrets(targetUriStr, resolvedSecrets, "the request path");
        // The path is not caller-resolved either, and a surviving reference would
        // reach URI.create() to fail as "Illegal character in path" — an error that
        // names the symptom and not the cause.
        callerIdentityResolver.rejectAnyReference(targetUriStr, "the request path");
        SecretContextReferences.rejectOutsideHeader(targetUriStr, "the request path");
        rejectConnectionReference(targetUriStr, "the request path");
        rejectExpiredSecretContext(targetUriStr, "the request path");
        var targetUri = URI.create(targetUriStr);
        // On the LLM tool path the model's arguments are rendered through the call's
        // guard (ToolArgumentBodyEscaper), so an argument cannot change the JSON around
        // it. Null on every other path: the configured body, rendered as always.
        // Either way with the configured credentials marked before anything a user
        // wrote is substituted, so the record need not look for them afterwards.
        var bodyMask = ConfiguredBodyMask.of(requestConfig.getBody());
        var requestBody = guard != null && guard.guardsBody()
                ? guard.renderBody(templateDataObjects, prePostUtils::templateValues)
                : prePostUtils.templateValues(bodyMask.template(), templateDataObjects);
        // Resolve global variable references, then vault references in request body
        requestBody = resolveGuardedVariables(requestConfig.getBody(), requestBody, "a request body", templateDataObjects, conversationProperties,
                memory);
        requestBody = resolveSecrets(requestBody, resolvedSecrets, "a request body");
        var shownBody = bodyMask.holdsCredential()
                ? new ShownBody(bodyMask.shown(requestBody), bodyMask.shownToApprover(requestBody), bodyMask.located())
                : new ShownBody(null, null, bodyMask.located());
        requestBody = bodyMask.sent(requestBody, "API call '" + call.getName() + "'");

        // SSRF protection (opt-in): validate the fully-resolved target and disable
        // redirect-following so a 3xx cannot bounce the request to an internal host.
        // Off by default to preserve calls to internal/private APIs. The decision
        // itself is checkOutboundTarget, which the deploy-time check shares.
        checkOutboundTarget(targetUri, boundedResolver());

        // Locale.ROOT is defensive rather than a live fix: no current Method
        // constant contains an 'i', so no locale changes the result today. It would
        // the moment one did — "options" uppercases to "OPTİONS" under tr-TR.
        var method = IHttpClient.Method.valueOf(requestConfig.getMethod().toUpperCase(Locale.ROOT));
        // The escalation guard (email plan v3 §5.3): a turn a mail started never
        // writes to EDDI's own channel or approval endpoints, whatever the tool or
        // rule that sends the request is called. A configuration write passes only as
        // the approved execution of a gated call of this very conversation.
        //
        // A preview judges the configuration write as that approved execution would:
        // it sends nothing, and it is what the approver sees and what the approval is
        // pinned to. Refusing it here (no approval exists yet at gate time, and the
        // resume re-check runs outside the approved scope too) left every such call
        // approved unpinned — on its tool name and arguments, not on the request that
        // runs. The guarded endpoints are refused in a preview as anywhere else, and
        // the real build at execution still needs ApprovedCallScope.
        Optional<String> escalation = EscalationGuard.refuseRequest(method.name(), targetUri,
                preview || ApprovedCallScope.isActiveFor(conversationIdOf(templateDataObjects)));
        if (escalation.isPresent()) {
            throw new IllegalArgumentException(escalation.get());
        }
        // A sender role's tool ceiling does not cross an HTTP hop (only the origin
        // does):
        // a request that starts or runs another conversation would run it with none.
        // The resolved request is judged, not the name of the call that sends it.
        Optional<String> ceilingRefusal = TurnToolCeiling.refuseRequest(method.name(), targetUri);
        if (ceilingRefusal.isPresent()) {
            throw new IllegalArgumentException(ceilingRefusal.get());
        }
        IRequest request = httpClient.newRequest(targetUri, method);
        // Bound the call in time and in size. Without these an httpcall can occupy the
        // conversation thread until the client's own fallback expires, and can pull an
        // arbitrarily large body into conversation memory. The transport ceiling is
        // deliberately above the memory cap so an over-long body is truncated on the
        // way into memory rather than failing the whole turn.
        request.setTimeout(resolveTimeout(call), TimeUnit.MILLISECONDS);
        request.setMaxResponseSize(resolveTransportResponseSize(call));
        if (ssrfProtectionEnabled || TurnOrigin.currentIsEmail() && EscalationGuard.isWrite(method.name())) {
            // A tainted turn's writes are not followed through a redirect either: a 307
            // keeps the method and the body, and the hop could name a guarded endpoint
            // the check above never saw.
            request.setFollowRedirects(false);
        }
        if (!isNullOrEmpty(requestBody)) {
            String contentType = requestConfig.getContentType();
            request.setBodyEntity(requestBody, UTF_8, !isNullOrEmpty(contentType) ? contentType : TEXT_PLAIN);
        }

        // The body is never caller-resolved, so ANY reference there would be sent as
        // a literal placeholder — not just a token one. Reject the lot instead of
        // shipping nonsense to the API.
        callerIdentityResolver.rejectAnyReference(requestBody, "a request body");
        SecretContextReferences.rejectOutsideHeader(requestBody, "a request body");
        rejectConnectionReference(requestBody, "a request body");
        rejectExpiredSecretContext(requestBody, "a request body");

        Map<String, String> headers = requestConfig.getHeaders();
        // Header names already written to this request, lower-cased because HTTP
        // header names are case-insensitive and setHttpHeader REPLACES rather than
        // appends — two entries differing only in case displace each other, and
        // whichever iterates last wins with no signal. The flag records whether a
        // CONNECTION owns the name: that is the collision iteration order must
        // never decide, because one side of it is a credential.
        var claimedHeaders = new HashMap<String, Boolean>();
        var connectionOwnedHeaders = new HashSet<String>();
        // Header and query values a ${caller:...} reference was resolved into, as they
        // read before that resolution: the HITL pin (resolve) fingerprints these, so
        // WHOSE identity a call carries never changes what an approval binds to.
        var callerResolvedHeaders = new HashMap<String, String>();
        var callerResolvedQueryParams = new HashMap<String, String>();
        // Whether ANY header carries a RESOLVED credential — a connection reference, a
        // vault secret, or a caller token/identity. These are the highest-value
        // secrets (a live vault value, the end user's own token), so for them we do
        // not merely rely on the cross-origin header stripping the shared client now
        // applies to every redirect hop
        // (HttpClientModule.strippingCrossOriginCredentials,
        // which also covers a static/literal credential written in the config): we
        // disable redirect-following outright, so the request can only ever reach the
        // origin the caller vouched for.
        boolean headerCarriesCredential = false;
        boolean callerTokenReleased = false;
        for (String headerName : headers.keySet()) {
            if (CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER.equalsIgnoreCase(headerName)) {
                // The engine's own header (applyStartedTurnsCallerless): a configured
                // one of that name is never sent, so nothing a config writes under it
                // reaches the target, and an approval's pin has nothing of it to bind.
                continue;
            }
            String headerValue = prePostUtils.templateValues(headers.get(headerName), templateDataObjects);
            // Resolve global variable references, then vault references in headers
            headerValue = resolveGuardedVariables(headers.get(headerName), headerValue, "header '" + headerName + "'", templateDataObjects,
                    conversationProperties, memory);
            // What the configuration wrote, variables included. A vault value is data: it
            // can be what a chat user entered as their own key.
            boolean connectionWritten = ConnectionResolver.containsReference(headerValue);
            if (guard != null) {
                // After ${vars:...} expansion: an argument may name a variable, and the
                // value it expands to is what the header carries.
                guard.checkHeader(headerName, headerValue);
            }
            // Judged by the reference, not by the resolved set growing: a secret the
            // URL or body already resolved is in the set before this header is
            // reached, so a header reusing it added nothing and went unflagged.
            boolean headerReferencesVault = SecretReference.scanner().containsReference(headerValue);
            headerValue = resolveSecrets(headerValue, resolvedSecrets, "header '" + headerName + "'");
            if (headerReferencesVault) {
                // A vault ${secret} was substituted into this header.
                headerCarriesCredential = true;
            }
            // Caller identity resolves last and needs the target URI: the token is
            // only released when the call goes back to the caller's own origin.
            boolean callerTokenReferenced = headerValue != null && headerValue.contains(CALLER_TOKEN_REFERENCE);
            if (callerTokenReferenced && !CallerIdentityResolver.containsTokenReference(headers.get(headerName))) {
                // Only an author role may save ${caller:token} (CallerTokenAuthorPolicy),
                // and that check reads the configuration as written. A reference that
                // arrives through a ${vars:...} or ${vault:...} value bypasses it, and a
                // variable can be changed after the config was saved — so the token is
                // released only to a reference written in the header itself.
                throw new CallerIdentityResolver.CallerIdentityException("Header '" + headerName + "' receives ${caller:token} from a "
                        + "${vars:...} or ${vault:...} value. Write ${caller:token} in the header itself, where saving it is "
                        + "restricted to eddi.caller-identity.author-roles.");
            }
            String beforeCallerResolution = headerValue;
            headerValue = callerIdentityResolver.resolveValue(headerValue, targetUri);
            if (callerTokenReferenced) {
                // Echo redaction covers the caller's token too, not only vault plaintexts.
                addCredential(resolvedSecrets, callerIdentityResolver.currentCallerToken());
                // resolveValue returned, so the token was released into this request.
                callerTokenReleased = true;
            }
            if (!Objects.equals(beforeCallerResolution, headerValue)) {
                // A ${caller:token}/${caller:userId} was resolved into this header.
                headerCarriesCredential = true;
                callerResolvedHeaders.put(headerName, beforeCallerResolution);
            }
            // Connections resolve last, and only in a header. A ${connection:name}
            // resolves to a credential bound to THIS caller and THIS moment, so
            // unlike a vault reference it cannot be substituted into a cached
            // string — which is also why it replaces the whole header rather than
            // being interpolated into one.
            if (ConnectionResolver.containsReference(headerValue)) {
                if (!connectionWritten) {
                    throw new StoredReferenceRefusedException(headerName);
                }
                ConnectionReference.requireSole(headerValue, "Header '" + headerName + "'");
                var credential = connectionResolver.resolve(headerValue, targetUri, principalFrom(templateDataObjects),
                        resolvedSecrets.access().configuredAs(headers.get(headerName)));
                // The connection owns the header NAME — that is the point of storing
                // one, since Authorization and X-Api-Key are the same connection model
                // — but a silent displacement is not acceptable in either direction.
                // Two references resolving to one header name used to overwrite each
                // other with no signal, and the request went out carrying whichever
                // won.
                if (!headerName.equalsIgnoreCase(credential.headerName())) {
                    throw new IllegalArgumentException("Header '" + headerName + "' references a connection whose header is '"
                            + credential.headerName() + "'. Name the header the same as the connection's, so what the config says and what "
                            + "is sent cannot disagree.");
                }
                Boolean claimedByConnection = claimedHeaders.putIfAbsent(credential.headerName().toLowerCase(Locale.ROOT), Boolean.TRUE);
                if (Boolean.TRUE.equals(claimedByConnection)) {
                    throw new IllegalArgumentException("More than one header resolves to '" + credential.headerName()
                            + "' through a connection. Only one credential can occupy a header; the others would be silently dropped.");
                }
                if (claimedByConnection != null) {
                    throw connectionHeaderCollision(credential.headerName());
                }
                request.setHttpHeader(credential.headerName(), credential.headerValue());
                addCredential(resolvedSecrets, credential.headerValue());
                connectionOwnedHeaders.add(credential.headerName());
                headerCarriesCredential = true;
                continue;
            }
            // The same map, read from the other side. A plain header sharing a name
            // with a connection-owned one used to slip past every guard here, because
            // the collision set was only ever consulted inside the branch above — and
            // then the two silently overwrote each other by iteration order. Two
            // genuinely different names, and even two plain headers differing only in
            // case, keep behaving exactly as before.
            if (Boolean.TRUE.equals(claimedHeaders.putIfAbsent(headerName.toLowerCase(Locale.ROOT), Boolean.FALSE))) {
                throw connectionHeaderCollision(headerName);
            }
            rejectExpiredSecretContext(headerValue, "header '" + headerName + "'");
            // ${context:key} resolves LAST, after caller and connection references, so
            // the plaintext a client supplied is never itself scanned for a reference
            // to resolve. See SecretContextReferences for the rules.
            var contextResolution = SecretContextReferences.resolveHeader(headerName, headerValue, headers.get(headerName), targetUri,
                    configuredTarget, secretContext);
            if (contextResolution.plaintext() != null) {
                headerValue = contextResolution.value();
                // Echo redaction and the stored request record cover the value by value,
                // whatever the header is called.
                addCredential(resolvedSecrets, contextResolution.plaintext());
                addCredential(resolvedSecrets, headerValue);
                headerCarriesCredential = true;
            }
            request.setHttpHeader(headerName, headerValue);
        }
        // Engine-owned, set after the configured headers so no config can drop it — and
        // only on a call to this deployment, so no EDDI header reaches a third-party
        // API. A request carrying the released caller token is one by construction
        // (the token is only released to this deployment), so it is always marked.
        AgentCallMarker.apply(agentCallMarker, request, targetUri, callerTokenReleased);
        // The origin taint (email plan v3 §5.3), engine-owned the same way: set last,
        // so no configured header replaces it. Unlike the marker it goes to every
        // target, not only those recognised as this deployment — EDDI reached under a
        // name the self-check does not know would otherwise start an untainted
        // conversation. The value says only that a mail started the turn, and only a
        // tainted turn sends it (as A2A already does to any peer). With it goes whether
        // a person approved this very call, which lets EDDI's own API take a
        // configuration write from a tainted turn (EscalationGuard.CONFIG_PATHS) —
        // engine-set, so no configuration can claim it.
        applyTurnOrigin(request, ApprovedCallScope.isActiveFor(conversationIdOf(templateDataObjects)));

        // A resolved credential in any header must never be replayed to another
        // origin by a redirect. When ssrf-protection is on, redirects are already
        // disabled above; when it is off (redirects followed), disable them for this
        // request alone so a cross-origin 3xx cannot carry a connection/vault/caller
        // credential anywhere. The shared client also strips credential headers on
        // cross-origin hops for literal credentials; this is the stronger measure for
        // the resolved ones.
        if (headerCarriesCredential) {
            request.setFollowRedirects(false);
        }
        Map<String, String> queryParams = requestConfig.getQueryParams();
        List<String> optionalQueryParams = requestConfig.getOptionalQueryParams() != null ? requestConfig.getOptionalQueryParams() : List.of();
        for (String queryParam : queryParams.keySet()) {
            var qpValue = prePostUtils.templateValues(queryParams.get(queryParam), templateDataObjects);
            // An optional parameter the caller left out: send nothing, so the server
            // applies its own default (see Request#getOptionalQueryParams). Judged on
            // the rendered template, before any reference resolution, so a value that
            // is a reference is never dropped.
            if (optionalQueryParams.contains(queryParam) && (qpValue == null || qpValue.isEmpty())) {
                continue;
            }
            // Resolve global variable references, then vault references in query params
            qpValue = resolveGuardedVariables(queryParams.get(queryParam), qpValue, "query parameter '" + queryParam + "'",
                    templateDataObjects, conversationProperties, memory);
            qpValue = resolveSecrets(qpValue, resolvedSecrets, "query parameter '" + queryParam + "'");
            // A token in a query string leaks via access logs and proxies.
            callerIdentityResolver.rejectTokenReference(qpValue, "a query parameter");
            SecretContextReferences.rejectOutsideHeader(qpValue, "a query parameter");
            rejectConnectionReference(qpValue, "a query parameter");
            String beforeCallerResolution = qpValue;
            qpValue = callerIdentityResolver.resolveValue(qpValue, targetUri);
            if (!Objects.equals(beforeCallerResolution, qpValue)) {
                callerResolvedQueryParams.put(queryParam, beforeCallerResolution);
            }
            rejectExpiredSecretContext(qpValue, "query parameter '" + queryParam + "'");
            request.setQueryParam(queryParam, qpValue);
        }
        // A vault secret resolved into the URL, the body or a query value is just as
        // replayable: the redirect handler re-sends the body on a 307/308, and the
        // secret's allowedHosts policy below only judged the FIRST destination.
        if (!headerCarriesCredential && !resolvedSecrets.vaultReferences().isEmpty()) {
            request.setFollowRedirects(false);
        }
        // Last, with every reference the request carries collected and the target
        // fully resolved: a secret whose allowedHosts does not name this host is
        // refused here, before anything is sent.
        if (vaultHostAllowlist != null) {
            vaultHostAllowlist.requireAllowed(resolvedSecrets.vaultReferences(), targetUri.toString(), "API call '" + call.getName() + "'");
        }
        return new BuiltRequest(request, Set.copyOf(connectionOwnedHeaders), resolvedSecrets, Map.copyOf(callerResolvedHeaders),
                Map.copyOf(callerResolvedQueryParams), shownBody);
    }

    /**
     * Guard the rendered value, resolve its {@code ${vars:…}} references, and guard
     * it again.
     * <p>
     * Twice, because a global variable is an indirection to a credential reference:
     * {@code ${vars:credential}} is allowed to hold {@code ${vault:…}} or
     * {@code ${connection:…}}. The first pass stops a credential reference
     * conversation data wrote directly. It cannot stop one data wrote as
     * {@code ${vars:…}} — that is not a credential reference yet, and looks exactly
     * like a configured one until the variable expands. So the second pass runs
     * after expansion, against the configured template expanded the same way: a
     * reference a CONFIGURED variable produced is in the allowed set, and one a
     * data-supplied variable produced is not.
     *
     * @param template
     *            the configured value of the field, before templating
     * @param rendered
     *            the same value after templating
     * @param location
     *            human-readable field name for the error, e.g. "a request body"
     * @param templateData
     *            the data the template was rendered with
     * @param conversationProperties
     *            the live properties, which carry the auto-vault provenance marker
     *            {@code templateData} has flattened away
     * @param memory
     *            the conversation, for the agent version that runs
     * @return {@code rendered} with its global variable references resolved
     */
    private String resolveGuardedVariables(String template, String rendered, String location, Map<String, Object> templateData,
                                           Map<String, Property> conversationProperties, IConversationMemory memory) {
        ConfigReferenceGuard.requireConfiguredReferences(template, rendered, location, templateData, conversationProperties);
        // A full-form ${vars:tenant/key} names its own workspace; one that only
        // conversation data supplied would read another workspace's variable.
        Set<String> configuredTenantReferences = GlobalVariableResolver.explicitTenantReferences(template);
        for (String reference : GlobalVariableResolver.explicitTenantReferences(rendered)) {
            if (!configuredTenantReferences.contains(reference)) {
                throw new ConfigReferenceRefusedException(ConfigReferenceGuard.refusal(location, reference));
            }
        }
        requireNamedVariables(template, rendered, location, memory);
        String resolved = globalVariableResolver.resolveValue(rendered);
        if (resolved != null && !resolved.equals(rendered)) {
            ConfigReferenceGuard.requireConfiguredReferences(globalVariableResolver.resolveValue(template), resolved, location, templateData,
                    conversationProperties);
        }
        return resolved;
    }

    /**
     * An agent version that searches a personal knowledge base was approved with
     * the variables its configuration names. One that only the conversation
     * supplies is resolved for it when it is among them.
     */
    private void requireNamedVariables(String template, String rendered, String location, IConversationMemory memory) {
        if (knowledgeBaseApprovals == null || memory == null || !GlobalVariableResolver.containsReference(rendered)) {
            return;
        }
        Set<String> supplied = GlobalVariableResolver.variableReferences(rendered);
        supplied.removeAll(GlobalVariableResolver.variableReferences(template));
        if (supplied.isEmpty()) {
            return;
        }
        Optional<String> unnamed;
        try {
            unnamed = knowledgeBaseApprovals.variableNotNamed(memory.getAgentId(), memory.getAgentVersion(), memory.getUserId(), supplied);
        } catch (RuntimeException e) {
            LOGGER.warnf("Which variables agent %s version %s names could not be checked: %s", LogSanitizer.sanitize(memory.getAgentId()),
                    memory.getAgentVersion(), LogSanitizer.sanitize(e.getMessage()));
            throw new ConfigReferenceRefusedException(location + " contains the variable reference " + supplied.iterator().next()
                    + ", which came from the conversation, and whether this agent's configuration names that variable could not be checked just now,"
                    + " so the call is not sent. Try again in a moment, or leave the reference out.");
        }
        if (unnamed.isPresent()) {
            throw new ConfigReferenceRefusedException(location + " contains the variable reference " + unnamed.get()
                    + ", which came from the conversation (user input, a model reply, a property or an API response). This agent uses a personal"
                    + " knowledge base, so only variables that its configuration names are resolved, and the call is not sent. Leave the reference"
                    + " out, or write it in the agent's configuration and have the owner of the knowledge base approve the new version.");
        }
    }

    /**
     * The conversation's live properties, for the one question
     * {@code templateDataObjects} cannot answer.
     * <p>
     * {@code ConversationProperties.toMap()} flattens each {@link Property} to its
     * raw value, which is all a template needs and exactly what loses the
     * auto-vault provenance marker {@link ConfigReferenceGuard} depends on. So the
     * guard gets the {@code Property} objects themselves, read from memory at build
     * time rather than captured earlier — a pre-request property instruction runs
     * between {@code execute} being called and the request being built, and writes
     * through to this same map.
     * <p>
     * Empty rather than null when memory carries no properties: the guard then has
     * no auto-vault allowance to grant, which is the correct answer and not a
     * reason to skip the guard.
     */
    private static Map<String, Property> conversationPropertiesOf(IConversationMemory memory) {
        var properties = memory.getConversationProperties();
        return properties != null ? properties : Map.of();
    }

    /**
     * The current turn's context entries, by key, for {@code ${context:…}}.
     * <p>
     * Read from the step datum rather than from the template data, which flattens
     * each entry to its value and so loses the {@code secret} flag the reference
     * depends on. The datum holds the live value while the turn runs — including on
     * a HITL resume that re-supplied it ({@code Conversation}) — and the
     * placeholder once the turn that carried it has ended.
     */
    /**
     * The agent an API call's vault references are resolved for: the
     * conversation's. A memory without an agent id fails closed — only secrets
     * granted to every agent resolve (see {@link SecretAccess#agent}).
     */
    static SecretAccess secretAccessOf(IConversationMemory memory) {
        return SecretAccess.agent(memory != null ? memory.getAgentId() : null);
    }

    static Function<String, Context> secretContextOf(IConversationMemory memory) {
        var step = memory.getCurrentStep();
        if (step == null) {
            return key -> null;
        }
        return key -> {
            IData<Object> datum = step.getData(MemoryKeys.CONTEXT_PREFIX + ":" + key);
            return datum != null && datum.getResult() instanceof Context context ? context : null;
        };
    }

    /**
     * Resolve the vault references in {@code value}, recording each plaintext that
     * was substituted so the request can be redacted by value wherever it is
     * recorded — a vault secret need not look like a credential, so name and shape
     * heuristics alone would miss it.
     * <p>
     * Every reference is resolved exactly ONCE, and the string this returns is
     * built from those same resolutions. Resolving a second time to produce the
     * value would open a window: a secret rotated (and the resolver cache
     * invalidated) between the two passes puts the NEW plaintext in the request
     * while only the old one is in the redaction set, so the value actually sent is
     * the one that survives into memory, previews and logs.
     * <p>
     * A reference that cannot be resolved is left in place by
     * {@link SecretResolver#resolveValue} — the vault is disabled, the provider
     * failed, or the secret does not exist. This method then refuses the call
     * instead of sending the literal {@code ${vault:name}} as the credential, the
     * same fail-closed rule {@link SecretResolver#requireResolved} applies to the
     * parameters of an outbound LLM client. The message names the reference, which
     * is a name and not a secret.
     *
     * @param location
     *            human-readable field name for the error, e.g. "a request body"
     */
    private String resolveSecrets(String value, ResolvedSecrets resolvedSecrets, String location) {
        if (value == null) {
            return null;
        }
        // The linear scanner, not the regex: a body carrying many unterminated
        // openers would make find() rescan the remaining text at every one.
        StringBuilder resolved = new StringBuilder();
        String unresolved = null;
        int copied = 0;
        for (ReferenceScanner.Match match : SecretReference.scanner().findAll(value)) {
            String reference = match.text();
            resolvedSecrets.vaultReferences().add(reference);
            String plaintext = secretResolver.resolveValue(reference, resolvedSecrets.access());
            if (plaintext == null || plaintext.equals(reference)) {
                unresolved = reference;
            } else if (!plaintext.isEmpty()) {
                // An empty plaintext resolved fine, but redacting "" would replace
                // every character boundary in the request with the marker.
                resolvedSecrets.add(plaintext);
            }
            resolved.append(value, copied, match.start()).append(plaintext == null ? reference : plaintext);
            copied = match.end();
        }
        resolved.append(value, copied, value.length());
        if (unresolved != null) {
            // Diagnosed only now, on the failure path: it names the tenant looked up and
            // tells a configuration error (answered 422 at conversation start) from a
            // vault outage (still a 500).
            throw SecretResolver.unresolvedReferenceFailure(location, unresolved,
                    secretResolver.diagnoseUnresolved(SecretReference.parse(unresolved)));
        }
        return resolved.toString();
    }

    /**
     * Refuse a request that would carry
     * {@link MemoryKeys#SECRET_CONTEXT_PLACEHOLDER}.
     * <p>
     * A context value the client marked {@code "secret": true} is replaced by the
     * placeholder when its turn stops, so a template that reads it afterwards — a
     * call that runs after a HITL approval resumed the turn, or one in a later turn
     * — resolves to the placeholder. Sending that would authenticate as nobody and
     * surface as a 401 from the API with nothing naming the cause; failing here
     * names it.
     */
    static void rejectExpiredSecretContext(String value, String location) {
        if (value == null) {
            return;
        }
        if (value.contains(MemoryKeys.SECRET_CONTEXT_PLACEHOLDER) || urlDecodedContainsSecretContextPlaceholder(value)) {
            throw new IllegalArgumentException("This API call would send " + MemoryKeys.SECRET_CONTEXT_PLACEHOLDER + " in " + location
                    + ": it references a context value marked secret, and those only exist during the request that carried "
                    + "them. This turn no longer has it — it resumed after a human approval, or a later turn referenced it. "
                    + "Send the value again in the context of the request that makes this call.");
        }
    }

    /**
     * The path is templated URL-encoded, so the placeholder arrives encoded there.
     */
    private static boolean urlDecodedContainsSecretContextPlaceholder(String value) {
        if (value.indexOf('%') < 0) {
            return false;
        }
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8).contains(MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
        } catch (IllegalArgumentException malformedEscape) {
            return false;
        }
    }

    /**
     * The conversation's user id, from the same template data every other value in
     * this method is built from.
     * <p>
     * A cross-check, not a source. {@code ConnectionResolver} takes its authority
     * from the {@code ResolutionPrincipal} bound to the turn, which carries a
     * provenance a bare id cannot — whether anything actually authenticated that
     * user. Passing the id here only lets the resolver refuse when the call was
     * built for one user while the turn is running as another; it can never grant
     * anything on its own.
     */
    private static String principalFrom(Map<String, Object> templateDataObjects) {
        if (templateDataObjects != null && templateDataObjects.get("userInfo") instanceof Map<?, ?> userInfo) {
            Object userId = userInfo.get("userId");
            return userId == null ? null : userId.toString();
        }
        return null;
    }

    /**
     * Refuses a {@code ${connection:…}} anywhere other than a header.
     * <p>
     * Same restriction set as {@code ${caller:token}}, for the same reasons. A
     * credential in a URL or a query string is written to ingress logs, proxy logs
     * and browser history before it reaches the provider; a credential in a body is
     * not a credential the provider will read. Rejecting at build time turns all
     * three into an actionable configuration error rather than a placeholder sent
     * as literal text and a 401 with no explanation.
     */
    private static void rejectConnectionReference(String value, String where) {
        if (ConnectionResolver.containsReference(value)) {
            // A ConnectionException, not an IllegalArgumentException: UNSUPPORTED_PLACEMENT
            // is the reason ConnectionExceptionMapper maps to 400, and it was the one
            // reason nothing ever threw. execute() and resolve() wrap it in a
            // LifecycleException either way, so the pipeline reports it as the same
            // configuration error; only the type — and with it the REST status when it
            // escapes a resource — changes.
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "A ${connection:…} reference may only appear in a header, not in " + where
                            + ". A credential in a URL or query string is recorded by every hop before the provider sees it.");
        }
    }

    /**
     * The refusal for a header that a connection owns and a plain entry also sets.
     */
    private static IllegalArgumentException connectionHeaderCollision(String headerName) {
        return new IllegalArgumentException("Header '" + headerName + "' is set both directly and by a connection. HTTP header names are "
                + "case-insensitive and the last write wins, so which of the two is sent would depend on config order alone. Remove the "
                + "plain header, or give it a name the connection does not claim.");
    }

    /**
     * Renders the path and query of a URL template, and refuses it when a
     * substituted value makes a path segment read {@code .} or {@code ..}, alone or
     * together with other text (see {@link RenderedPathSegments}). The one place
     * {@link #resolve} and every attempt, batch request and forEach item of
     * {@link #execute} render it. The message names the configured placeholders,
     * never a value.
     */
    private String templatePath(String template, Map<String, Object> templateDataObjects) throws ITemplatingEngine.TemplateEngineException {
        String rendered;
        try {
            rendered = prePostUtils.templateValues(RenderedPathSegments.mark(template), pathSafeView(templateDataObjects));
        } catch (ITemplatingEngine.TemplateEngineException e) {
            // Its message can quote the template: the same error, about the text as
            // written. When that renders, the marks alone were over a limit of the
            // engine, and without them every dot counts as a value's.
            rendered = prePostUtils.templateValues(template, pathSafeView(templateDataObjects));
        }
        if (rendered == null) {
            return null;
        }
        rendered = RenderedPathSegments.marksIn(rendered);
        String segment = RenderedPathSegments.substitutedDotSegment(rendered);
        if (segment != null) {
            Set<String> placeholders = RenderedPathSegments.placeholders(template);
            ToolArgumentBodyEscaper
                    .refusePath("A value in the request path" + (placeholders.isEmpty() ? "" : " (" + String.join(", ", placeholders) + ")")
                            + " makes a path segment read '" + segment
                            + "', which is not possible in a path: servers take it as a step to another path. "
                            + "Use the name or id of the resource instead.");
        }
        return RenderedPathSegments.unmark(rendered);
    }

    /** What a substituted value may keep when it lands in a URL's host:port. */
    private static final String HOST_UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.:";

    /**
     * Bytes that may appear un-encoded in a substituted path value: RFC 3986
     * "unreserved", minus {@code .} — everything else is percent-encoded, including
     * {@code /}, {@code ?} and {@code #}, which is the point.
     * <p>
     * The dot is encoded too, so a value stays distinguishable from the author's
     * own text, and an identifier such as {@code 6.2.0} reaches the server
     * unchanged. Encoding alone does not make {@code ..} a plain value: a server
     * may decode unreserved characters before it removes dot segments (RFC 3986
     * §6.2.2.2). {@link #templatePath} therefore refuses such a segment.
     */
    private static final String PATH_SEGMENT_UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_~";

    /**
     * A view of the template data whose top-level String values are percent-encoded
     * as single path segments. Used for rendering the request PATH only — never the
     * body or query.
     * <p>
     * <b>Why:</b> LLM tool arguments are merged into the template data as top-level
     * entries ({@code HttpCallToolsProvider#safeTemplateMerge}) and are substituted
     * into path templates like {@code /agentstore/agents/{id}} as raw text. A
     * model- or prompt-injection-supplied value of
     * {@code ../../secretstore/secrets/default/key} therefore rewrites which
     * endpoint the call hits — and because read patterns are commonly exempt from
     * the HITL gate (gate classification uses the CONFIGURED endpoint, not the
     * resolved one), a GET tool could be steered to any same-host GET endpoint with
     * no human in the loop, carrying whatever Authorization the config resolves.
     * {@code ?} and {@code #} similarly let a value rewrite the query or truncate
     * the URL. Percent-encoding the substituted value makes it one literal path
     * segment, whatever it contains.
     * <p>
     * <b>Nested values are encoded too.</b> An earlier version of this stopped at
     * the top level, reasoning that tool arguments are the model-controlled surface
     * while conversation state under {@code properties} / {@code memory} /
     * {@code context} belongs to the agent author. That was wrong: a property is
     * routinely captured FROM user input — {@code PropertySetterTask} with
     * {@code valueString: "{memory.current.input}"} is the documented slot-filling
     * pattern — so {@code /agentstore/agents/{properties.agentId}} substitutes
     * whatever the user typed. The same injection, one indirection further out. Who
     * <em>authored</em> the template is not who <em>controls</em> the value.
     * <p>
     * Recursion is depth-bounded ({@link #MAX_PATH_VIEW_DEPTH}). Template data is
     * rebuilt per turn from conversation memory and is not expected to nest deeply;
     * the bound exists so a pathological or self-referential structure cannot turn
     * a request into a stack overflow. Past it a map or list is replaced by an
     * empty one — fail closed. It used to be passed through unencoded, so a string
     * nested more than ten levels deep (an upstream response saved in memory is
     * enough) reached the request path with its {@code /}, {@code ?} and {@code #}
     * intact. A string at any depth is still encoded.
     * <p>
     * Non-String scalars (numbers, booleans) are left alone — Qute renders them via
     * {@code toString()} and none can yield a {@code /}, {@code ?} or {@code #}.
     * Lists are walked because {@code {items.0}} is a valid expression.
     * <p>
     * Applied inside {@code buildRequest}, which serves both {@code resolve()} and
     * {@code execute()} — the gate-time fingerprint and the executed request see
     * identical encoding, so request pinning is unaffected.
     */
    private static Map<String, Object> pathSafeView(Map<String, Object> templateDataObjects) {
        return encodedView(templateDataObjects, PATH_SEGMENT_UNRESERVED);
    }

    /**
     * Renders the target URL template. The authority ({@code scheme://host:port})
     * is rendered against a host-safe view and everything after it against the
     * path-safe view.
     * <p>
     * A 5.x configuration such as {@code https://{properties.apiHost}} templates
     * the host. The path-safe view percent-encodes every dot, which is right for a
     * path segment and wrong for a host: {@code api.example.com} became
     * {@code api%2Eexample%2Ecom} and the call failed with an unknown host. A
     * host-safe value keeps letters, digits, {@code . - _} and {@code :}; anything
     * else in a substituted value ({@code / @ ? #}, spaces, {@code %}) is still
     * percent-encoded, so a value cannot add a path, a userinfo part or a query to
     * the authority. The result is validated as before
     * ({@link UrlValidationUtils}), so a host that resolves to a private or
     * metadata address is refused all the same.
     */
    String templateTargetUri(String targetDestination, Map<String, Object> templateDataObjects)
            throws ITemplatingEngine.TemplateEngineException {
        int authorityEnd = authorityEnd(targetDestination);
        if (authorityEnd < 0) {
            return templatePath(targetDestination, templateDataObjects);
        }
        String authority = prePostUtils.templateValues(targetDestination.substring(0, authorityEnd),
                encodedView(templateDataObjects, HOST_UNRESERVED));
        String rest = templatePath(targetDestination.substring(authorityEnd), templateDataObjects);
        return authority + rest;
    }

    /**
     * Refuses a target whose host or port is a template while SSRF protection is
     * off.
     * <p>
     * <b>Why:</b> with protection off, loopback and private addresses are
     * reachable. That is fine for a host the agent author wrote down, and not for
     * one rendered from conversation data: a property is routinely captured from
     * user input ({@code PropertySetterTask} slot-filling), so
     * {@code https://{properties.apiHost}} lets whoever is chatting pick the host,
     * {@code 127.0.0.1:7070} included, i.e. EDDI's own admin API. Who
     * <em>authored</em> the template is not who <em>controls</em> the value. With
     * protection on, the rendered host is validated like any other and the template
     * is allowed.
     * <p>
     * A {@code ${vars:...}} or {@code ${vault:...}} reference is not a template:
     * its value is set by an operator, not by a conversation.
     *
     * @throws IllegalArgumentException
     *             naming the flag that allows it
     */
    @Override
    public void rejectTemplatedAuthority(String targetDestination) {
        if (ssrfProtectionEnabled || targetDestination == null || !hasTemplatedAuthority(targetDestination)) {
            return;
        }
        throw new IllegalArgumentException("The host of '" + LogSanitizer.sanitize(targetDestination)
                + "' is a template. With eddi.security.ssrf-protection.enabled=false a templated host or port could be steered by "
                + "conversation input to loopback or private addresses, so it is refused. Write the host literally (or as a "
                + "${vars:...} reference), or set eddi.security.ssrf-protection.enabled=true and list internal hosts in "
                + "eddi.security.ssrf-protection.allowed-hosts.");
    }

    /**
     * The SSRF decision for one target, and the only definition of it: applied to
     * the fully resolved URL of every request ({@code buildRequest}) and to the
     * literal targets of a configuration at deploy
     * ({@link #rejectRefusedLiteralTarget}), so the two cannot drift.
     * <p>
     * With protection on, a host on the operator's allow-list skips the address
     * check (it is an internal API the operator named on purpose) but never the
     * metadata check; any other host must resolve, and to public addresses only.
     * There is deliberately <b>no exception for EDDI's own address</b>, unlike
     * {@code OutboundTargetPolicy}: an httpcall to EDDI itself (the Platform
     * Operator's self calls, for one) must be on the allow-list.
     * <p>
     * With protection off, private and loopback targets stay reachable (configured
     * internal APIs), but never the cloud instance-metadata service: that is a
     * credential endpoint, not an API anyone configures on purpose. Redirects stay
     * followed then; the client itself refuses any hop onto the metadata service
     * ({@code HttpClientModule}).
     *
     * @throws IllegalArgumentException
     *             when the target is refused
     */
    void checkOutboundTarget(URI targetUri, UrlValidationUtils.HostResolver resolver) {
        String target = targetUri.toString();
        if (ssrfProtectionEnabled) {
            if (isAllowListed(targetUri)) {
                UrlValidationUtils.validateUrlSyntax(target);
                UrlValidationUtils.rejectCloudMetadataTarget(target, resolver);
            } else {
                UrlValidationUtils.validateUrl(target, resolver);
            }
        } else {
            UrlValidationUtils.rejectCloudMetadataTarget(target, resolver);
        }
    }

    @Override
    public ResultAudience resultAudience(ApiCall httpCall, String targetServerUrl, IConversationMemory memory) {
        try {
            // The names whose values are the arguments' or the deployment's own.
            Set<String> known = declaredArguments(httpCall);
            if (memory != null) {
                // An argument the model leaves out renders the context entry of its name.
                memory.getCurrentStep().getAllData(CONTEXT_DATA_PREFIX)
                        .forEach(entry -> known.remove(entry.getKey().substring(CONTEXT_DATA_PREFIX.length())));
            }
            known.add("vars");
            if (repeatsForConversationData(httpCall, known)) {
                return ResultAudience.NOBODY;
            }
            List<String> parts = new ArrayList<>();
            parts.add(targetServerUrl);
            Request request = httpCall.getRequest();
            if (request != null) {
                // Rendered as one text with the server.
                parts.add(targetDestination(targetServerUrl, request.getPath()));
                parts.add(request.getBody());
                if (request.getHeaders() != null) {
                    parts.addAll(request.getHeaders().values());
                }
                if (request.getQueryParams() != null) {
                    parts.addAll(request.getQueryParams().values());
                }
            }
            Map<String, Property> properties = memory != null ? memory.getConversationProperties() : null;
            return parts.stream().anyMatch(value -> prePostUtils.readsOtherThan(value, known)
                    || ConfigReferenceGuard.namesAutoVaulted(value, properties) || namesPersonalCredential(value, memory))
                            ? ResultAudience.NOBODY
                            : ResultAudience.AS_SCOPED;
        } catch (RuntimeException e) {
            LOGGER.debugf("ApiCall (%s): cannot tell whose credential it carries: %s", LogSanitizer.sanitize(httpCall.getName()),
                    LogSanitizer.sanitize(e.getMessage()));
            return ResultAudience.NOBODY;
        }
    }

    /**
     * The conversation data keys the context entries of a turn are stored under.
     */
    private static final String CONTEXT_DATA_PREFIX = "context:";

    /**
     * A path that names one array and computes nothing. {@link PathNavigator} reads
     * a hyphen as a minus where the whole name leads nowhere, so only the root,
     * which is looked up among the known names, may hold one.
     */
    private static final Pattern PLAIN_ARRAY_PATH = Pattern.compile("[\\w\\-]+(?:\\[\\d+])?(?:\\.\\w+(?:\\[\\d+])?)*");

    /**
     * Whether the call runs once per element of something in the conversation, or
     * picks its elements by it.
     */
    private boolean repeatsForConversationData(ApiCall httpCall, Set<String> known) {
        ForEachInstruction forEach = httpCall.getForEach();
        if (forEach != null && elementsFromConversation(forEach.getPathToTargetArray(), ForEachItems.iterationName(forEach),
                forEach.getTemplateFilterExpression(), known)) {
            return true;
        }
        BatchRequestBuildingInstruction batch = httpCall.getPreRequest() != null ? httpCall.getPreRequest().getBatchRequests() : null;
        return batch != null && elementsFromConversation(batch.getPathToTargetArray(), batch.getIterationObjectName(),
                batch.getTemplateFilterExpression(), known);
    }

    private boolean elementsFromConversation(String path, String elementName, String filter, Set<String> known) {
        if (path == null || !PLAIN_ARRAY_PATH.matcher(path.trim()).matches() || !known.contains(ToolArgumentBodyEscaper.rootKey(path))) {
            return true;
        }
        if (filter == null || filter.isBlank()) {
            return false;
        }
        Set<String> withElement = new HashSet<>(known);
        withElement.add(elementName != null ? elementName.trim() : "");
        return prePostUtils.readsOtherThan("{#if " + filter.trim() + "}true{/if}", withElement);
    }

    /**
     * The arguments the model writes, by the names the templates read them under.
     */
    private static Set<String> declaredArguments(ApiCall httpCall) {
        Set<String> names = new HashSet<>();
        if (httpCall.getParameters() != null) {
            names.addAll(httpCall.getParameters().keySet());
        }
        if (httpCall.getArgumentSchema() != null && httpCall.getArgumentSchema().get("properties") instanceof Map<?, ?> declared) {
            declared.keySet().forEach(name -> names.add(String.valueOf(name)));
        }
        // An argument never replaces these (HttpCallToolsProvider).
        names.removeAll(CONVERSATION_TEMPLATE_KEYS);
        return names;
    }

    /**
     * The configured value is enough: a reference that only conversation data put
     * into the rendered one is refused ({@link ConfigReferenceGuard}).
     */
    private boolean namesPersonalCredential(String configured, IConversationMemory memory) {
        if (configured == null || !configured.contains("${")) {
            return false;
        }
        // A variable can hold any of the references below.
        String value = GlobalVariableResolver.expandFully(globalVariableResolver, configured);
        if (GlobalVariableResolver.containsReference(value) || holdsPersonalReference(value)) {
            return true;
        }
        if (SecretReference.isVaultReference(value)) {
            // A ${caller:…} inside a secret's value is resolved after it.
            String resolved = secretResolver.resolveValue(value, secretAccessOf(memory));
            if (resolved == null || SecretReference.isVaultReference(resolved) || holdsPersonalReference(resolved)) {
                return true;
            }
        }
        return ConnectionResolver.containsReference(value)
                && connectionResolver.bindingOf(value.trim()).filter(binding -> binding == Binding.SERVICE).isEmpty();
    }

    private static boolean holdsPersonalReference(String value) {
        return CallerIdentityResolver.containsReference(value) || CallerIdentityResolver.containsTokenReference(value)
                || SecretContextReferences.containsReference(value);
    }

    @Override
    public void rejectRefusedLiteralTarget(String targetDestination) {
        rejectRefusedLiteralTarget(targetDestination, boundedResolver());
    }

    /**
     * {@link #rejectRefusedLiteralTarget(String)} with an injectable resolver.
     * <p>
     * Only the scheme and authority are judged — the part
     * {@link #checkOutboundTarget} decides on — so a templated path does not get in
     * the way. A host that is a template, or a {@code ${vars:...}} /
     * {@code ${vault:...}} reference, is skipped: its value is only known per call,
     * where the same check runs on it ({@link #rejectTemplatedAuthority} covers the
     * template case at deploy).
     * <p>
     * <b>A host that does not resolve is not refused here.</b> The execution path
     * refuses it with protection on, and still will; but a failed lookup at deploy
     * is as likely a transient DNS problem (a resolver not yet up when agents are
     * auto-deployed at startup) as a wrong name, and failing the deployment for it
     * would take down an agent that would have worked a minute later. A name that
     * does not resolve cannot be reached either, so deferring exposes nothing; it
     * is logged instead.
     */
    void rejectRefusedLiteralTarget(String targetDestination, UrlValidationUtils.HostResolver resolver) {
        if (targetDestination == null) {
            return;
        }
        String target = targetDestination.trim();
        int end = authorityEnd(target);
        if (end < 0) {
            return;
        }
        String origin = target.substring(0, end);
        if (origin.indexOf('{') >= 0) {
            return;
        }
        URI originUri;
        try {
            originUri = new URI(origin);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("The httpcall target '" + LogSanitizer.sanitize(origin) + "' is not a valid URL: " + e.getMessage(),
                    e);
        }
        // Metadata first, on its own: it is refused whatever the flag and the
        // allow-list say, so the advice below would be wrong for it.
        UrlValidationUtils.rejectCloudMetadataTarget(origin, resolver);
        var lookup = new FailureRecordingResolver(resolver);
        try {
            checkOutboundTarget(originUri, lookup);
        } catch (IllegalArgumentException e) {
            if (!ssrfProtectionEnabled) {
                throw e;
            }
            String host = originUri.getHost() != null ? originUri.getHost().toLowerCase(Locale.ROOT) : origin;
            if (lookup.failed) {
                LOGGER.warnf("httpcall target host '%s' does not resolve at deploy; with eddi.security.ssrf-protection.enabled=true "
                        + "each call to it is refused until it does.", LogSanitizer.sanitize(host));
                return;
            }
            String entry = originUri.getPort() >= 0 ? host + ":" + originUri.getPort() : host;
            throw new IllegalArgumentException("The httpcall target host '" + LogSanitizer.sanitize(host)
                    + "' is refused by the SSRF check (eddi.security.ssrf-protection.enabled=true): " + e.getMessage()
                    + ". If it is an internal API you mean to call, add '" + LogSanitizer.sanitize(entry)
                    + "' to eddi.security.ssrf-protection.allowed-hosts; otherwise use a public address.", e);
        }
    }

    /** Remembers whether a lookup failed, so a DNS failure can be told apart. */
    private static final class FailureRecordingResolver implements UrlValidationUtils.HostResolver {
        private final UrlValidationUtils.HostResolver delegate;
        private boolean failed;

        FailureRecordingResolver(UrlValidationUtils.HostResolver delegate) {
            this.delegate = delegate;
        }

        @Override
        public InetAddress[] resolveAll(String host) throws UnknownHostException {
            try {
                return delegate.resolveAll(host);
            } catch (UnknownHostException e) {
                failed = true;
                throw e;
            }
        }
    }

    /**
     * Whether the scheme, host or port of {@code url} contains a template
     * expression ({@code {...}} not preceded by {@code $}). A URL that does not
     * start with a literal {@code http://} or {@code https://} is checked up to its
     * first {@code /}, {@code ?} or {@code #} outside braces, so a template
     * standing in for the scheme counts too.
     */
    static boolean hasTemplatedAuthority(String url) {
        int end = authorityEnd(url);
        if (end < 0) {
            end = url.length();
            int depth = 0;
            for (int i = 0; i < url.length(); i++) {
                char c = url.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}' && depth > 0) {
                    depth--;
                } else if (depth == 0 && (c == '/' || c == '?' || c == '#')) {
                    end = i;
                    break;
                }
            }
        }
        for (int i = 0; i < end; i++) {
            if (url.charAt(i) == '{' && (i == 0 || url.charAt(i - 1) != '$')) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses {@code eddi.security.ssrf-protection.allowed-hosts}: comma-separated
     * {@code host} or {@code host:port} entries, compared case-insensitively. An
     * entry without a port matches that host on any port.
     */
    static Set<String> parseAllowedHosts(String raw) {
        var hosts = new HashSet<String>();
        if (raw == null) {
            return hosts;
        }
        for (String entry : raw.split(",")) {
            String trimmed = entry.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                hosts.add(trimmed);
            }
        }
        return hosts;
    }

    /** Whether the target's host, or host:port, is on the SSRF allow-list. */
    boolean isAllowListed(URI target) {
        if (ssrfAllowedHosts.isEmpty() || target.getHost() == null) {
            return false;
        }
        String host = target.getHost().toLowerCase(Locale.ROOT);
        // A URL without a port uses its scheme's default, so "host:443" matches
        // https://host as well as https://host:443.
        int port = target.getPort() >= 0
                ? target.getPort()
                : "https".equalsIgnoreCase(target.getScheme()) ? 443 : "http".equalsIgnoreCase(target.getScheme()) ? 80 : -1;
        return ssrfAllowedHosts.contains(host) || (port >= 0 && ssrfAllowedHosts.contains(host + ":" + port));
    }

    /**
     * Index just past the authority of {@code scheme://authority/...}, or -1 when
     * the value carries no http(s) scheme. Braces are tracked so a {@code /} inside
     * a template expression does not end the authority early.
     */
    public static int authorityEnd(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int start = lower.startsWith("https://") ? 8 : lower.startsWith("http://") ? 7 : -1;
        if (start < 0) {
            return -1;
        }
        int depth = 0;
        for (int i = start; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else if (depth == 0 && (c == '/' || c == '?' || c == '#')) {
                return i;
            }
        }
        return url.length();
    }

    private static Map<String, Object> encodedView(Map<String, Object> templateDataObjects, String unreserved) {
        var view = new HashMap<String, Object>(templateDataObjects.size());
        templateDataObjects.forEach((key, value) -> view.put(key, encodePathValue(value, 0, unreserved)));
        return view;
    }

    /**
     * Depth ceiling for {@link #pathSafeView}'s recursion — see its javadoc for why
     * the bound exists and why a map or list past it is replaced by an empty one.
     */
    static final int MAX_PATH_VIEW_DEPTH = 10;

    static Object encodePathValue(Object value, int depth) {
        return encodePathValue(value, depth, PATH_SEGMENT_UNRESERVED);
    }

    private static Object encodePathValue(Object value, int depth, String unreserved) {
        if (value instanceof CharSequence || value instanceof Character) {
            return encodeSegment(value.toString(), unreserved);
        }
        if (depth >= MAX_PATH_VIEW_DEPTH) {
            if (value instanceof Map<?, ?>) {
                return Map.of();
            }
            if (value instanceof Collection<?>) {
                return List.of();
            }
            return value instanceof Object[] ? List.of() : value;
        }
        if (value instanceof Object[] array) {
            return encodePathValue(Arrays.asList(array), depth, unreserved);
        }
        if (value instanceof Map<?, ?> nested) {
            var copy = new EncodedKeysMap(unreserved);
            nested.forEach((nestedKey, nestedValue) -> copy.put(nestedKey, encodePathValue(nestedValue, depth + 1, unreserved)));
            return copy;
        }
        if (value instanceof Collection<?> items) {
            var copy = new ArrayList<>(items.size());
            for (Object item : items) {
                copy.add(encodePathValue(item, depth + 1, unreserved));
            }
            return copy;
        }
        return value;
    }

    /**
     * A map that is read by its own keys, while iterating over it (or printing it)
     * gives the keys encoded like the values. A key it gave reads its value too.
     */
    private static final class EncodedKeysMap extends LinkedHashMap<Object, Object> {

        private final transient String unreserved;
        private transient Map<Object, Object> encoded;

        EncodedKeysMap(String unreserved) {
            this.unreserved = unreserved;
        }

        private Map<Object, Object> encoded() {
            if (encoded == null) {
                var copy = new LinkedHashMap<Object, Object>();
                forEach((key, value) -> copy.put(key instanceof String text ? encodeSegment(text, unreserved) : key, value));
                encoded = copy;
            }
            return encoded;
        }

        @Override
        public Object put(Object key, Object value) {
            encoded = null;
            return super.put(key, value);
        }

        @Override
        public Object get(Object key) {
            return super.containsKey(key) ? super.get(key) : encoded().get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            return super.containsKey(key) || encoded().containsKey(key);
        }

        @Override
        public Set<Object> keySet() {
            return encoded().keySet();
        }

        @Override
        public Set<Map.Entry<Object, Object>> entrySet() {
            return encoded().entrySet();
        }
    }

    /** Percent-encodes every byte outside RFC 3986 unreserved, UTF-8. */
    static String encodePathSegment(String value) {
        return encodeSegment(value, PATH_SEGMENT_UNRESERVED);
    }

    private static String encodeSegment(String value, String unreserved) {
        var out = new StringBuilder(value.length());
        for (byte b : value.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if (unreserved.indexOf(c) >= 0) {
                out.append(c);
            } else {
                out.append('%').append(String.format("%02X", b & 0xFF));
            }
        }
        return out.toString();
    }

    /** An agent-test mock in the shape of an HTTP response. */
    private record MockedResponse(ToolMockRegistry.MockResult result) implements IResponse {
        @Override
        public String getContentAsString() {
            return result.bodyAsText();
        }

        @Override
        public int getHttpCode() {
            return result.httpCode();
        }

        @Override
        public String getHttpCodeMessage() {
            return "Agent test " + result.outcome().name().toLowerCase(Locale.ROOT);
        }

        @Override
        public Map<String, String> getHttpHeader() {
            boolean json = result.isJsonBody() || result.outcome() != ToolMockRegistry.Outcome.MOCKED;
            return Map.of(CONTENT_TYPE, json ? CONTENT_TYPE_APPLICATION_JSON : "text/plain");
        }
    }
}
