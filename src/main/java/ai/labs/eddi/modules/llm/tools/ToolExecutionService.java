/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.EscalationGuard;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.modules.llm.impl.LlmTelemetryListener;
import ai.labs.eddi.modules.llm.impl.ToolOutcomeClassifier;
import ai.labs.eddi.modules.llm.tools.quota.ToolQuotaGate;
import ai.labs.eddi.modules.llm.tools.quota.ToolQuotaService;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.mcp.client.McpApplicationErrorException;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Wrapper for tool execution with caching, rate limiting, per-call timeouts and
 * cost tracking.
 *
 * <p>
 * The single entry point is {@link #executeToolWrapped}, called from
 * {@code ToolLoopRunner} once per tool call the model requests. It is
 * name-based on purpose: agent-mode tools are dispatched by langchain4j through
 * {@code ToolExecutor.execute(ToolExecutionRequest, memoryId)}, which yields a
 * {@code (name, jsonArguments)} pair — MCP, A2A and dynamic tools have no Java
 * {@code Method} behind them at all.
 * </p>
 *
 * <p>
 * Historical note: this class used to carry a second, reflection-based path
 * ({@code executeTool(Object, Method, Object[], …)} plus
 * {@code executeToolsParallel}/{@code executeToolsParallelAndWait} over a
 * ten-thread pool), switched on by the {@code enableParallelExecution} /
 * {@code parallelExecutionTimeoutMs} task config. Nothing in production ever
 * called it — the triple it needed cannot be produced from a
 * {@code ToolExecutionRequest} — so it was deleted rather than wired, together
 * with its {@code eddi.tool.execution.parallel*} meters, which could only ever
 * report zero. Re-introducing concurrent tool calls means batching at the
 * {@code ToolLoopRunner} dispatch loop, not resurrecting reflection.
 * </p>
 *
 * <p>
 * The per-call execution timeout added later does <em>not</em> reopen that
 * door. It bounds the one supplier this class already runs, on the live
 * dispatch path, and it is still one call at a time: the pipeline thread simply
 * waits on a worker instead of running the tool itself, so it can stop waiting.
 * No {@code Method}, no instance, no argument array — nothing reflective is
 * involved, and the calls of a batch are no more concurrent than before.
 * </p>
 *
 * <p>
 * What a timeout does <em>not</em> do is stop the tool. The future is cancelled
 * with {@code mayInterruptIfRunning}, so a worker blocked in interruptible I/O
 * unwinds at once — but one stuck in a native call, a non-interruptible driver
 * or a tight loop keeps running, and it still holds the same
 * {@code IConversationMemory} the turn does. It can therefore still write to
 * conversation memory, minutes after the model was told the call failed, and
 * still fire whatever external side effect it had begun. That is the honest
 * cost of bounding a call in a language with no safe kill: the alternative on
 * offer is not "stop it cleanly", it is "wait forever". Tools whose side
 * effects must not be doubled belong behind the HITL tool-approval gate or a
 * per-tool {@code toolTimeoutsMs} entry of {@code -1}, not behind a shorter
 * timeout.
 * </p>
 *
 * <p>
 * Such workers are counted rather than assumed away. The gauge
 * {@code eddi.tool.execution.abandoned} reports how many are running that
 * nobody is waiting for; a number that climbs and does not come back down is a
 * tool leaking workers, and it is alertable before it is an outage. There is
 * deliberately no admission bound on {@link #timeoutExecutor}: refusing a
 * healthy tool call because unrelated calls are stuck would turn one tool's
 * hang into a conversation-wide failure, which is a strictly worse blast radius
 * than the one this class already accepts. If a deployment wants that trade,
 * the lever is {@code toolTimeoutsMs} on the offending tool.
 * </p>
 */
@ApplicationScoped
public class ToolExecutionService {
    private static final Logger LOGGER = Logger.getLogger(ToolExecutionService.class);

    /**
     * {@code timeoutMs} value meaning "no bound": run the tool inline on the
     * calling thread, exactly as this class did before timeouts existed.
     * <p>
     * Zero is treated identically — an operator writing {@code 0} means "off", not
     * "expire immediately", and the same convention already governs
     * {@code maxToolContextTokens}.
     */
    public static final int TIMEOUT_DISABLED = -1;

    /**
     * Where a time-bounded tool call runs.
     * <p>
     * One executor for the whole application, not one per call, and virtual threads
     * rather than a pool so that the abandoned worker of a timed-out call that is
     * <em>blocked</em> — waiting on a socket, a lock, a sleep — costs (almost)
     * nothing while it stays stuck: a parked virtual thread holds no platform
     * thread and no megabyte-sized stack.
     * <p>
     * That is true of blocked work only. A tool that is <em>computing</em> — a
     * regex backtracking, a parser walking a huge document — keeps its carrier
     * thread for as long as it runs, abandoned or not, and the virtual-thread
     * scheduler has only as many carriers as there are cores. A handful of such
     * runaways would starve every virtual thread in the JVM, the pipeline's
     * included. So a tool that does unbounded CPU work on model-controlled input
     * must contain it itself, on a bounded pool of platform threads with its own
     * deadline — {@code WebScraperTool}'s parse pool is the example — rather than
     * rely on this executor. A field initializer rather than {@code @PostConstruct}
     * because unit tests construct this service directly.
     */
    private final ExecutorService timeoutExecutor = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Workers currently inside {@code toolExecution.get()}, and the subset of those
     * whose submitter is still waiting on them.
     *
     * <p>
     * The difference is the number of abandoned workers: tools that outlived their
     * bound, were interrupted, did not take the hint, and are still holding the
     * {@code IConversationMemory} of a turn that has long since moved on. That
     * number is the honest cost of bounding a call in a language with no safe kill,
     * and leaving it invisible is what would make it dangerous — an operator who
     * cannot see a leak cannot act on one. It is exported as
     * {@code eddi.tool.execution.abandoned} so they can.
     * </p>
     *
     * <p>
     * Both are incremented and decremented in {@code finally} blocks on the thread
     * that owns them, so neither can drift: a worker that is cancelled before it
     * ever runs counts in neither. The gauge can read a transient {@code 0} while a
     * just-submitted worker has not entered its body yet, which is why it clamps
     * rather than reporting a negative.
     * </p>
     */
    private final AtomicInteger runningWorkers = new AtomicInteger();

    private final AtomicInteger awaitedWorkers = new AtomicInteger();

    /** Instrumentation scope of the {@code execute_tool} spans. */
    static final String TRACER_NAME = "eddi.tools";

    /** Span name prefix; the tool's dispatch name follows, per GenAI semconv. */
    static final String SPAN_NAME_PREFIX = "execute_tool ";

    static final String OPERATION_EXECUTE_TOOL = "execute_tool";

    /** Whether the result came from the tool-result cache rather than the tool. */
    static final String ATTR_CACHE_HIT = "eddi.tool.cache_hit";

    static final String ATTR_ERROR_TYPE = "error.type";

    /**
     * Resolved on first use by {@link #tracer()}. Package-private so a test can
     * install an SDK tracer directly instead of replacing the JVM-wide
     * {@link GlobalOpenTelemetry}, which other test classes share.
     */
    volatile Tracer tracer;

    @Inject
    ToolCacheService cacheService;

    @Inject
    ToolRateLimiter rateLimiter;

    @Inject
    ToolCostTracker costTracker;

    @Inject
    MeterRegistry meterRegistry;

    /**
     * Per-subject tool quotas ({@code toolQuotas}). Null-tolerant: unit tests build
     * this service by hand, and a task without {@code toolQuotas} never asks for
     * it.
     */
    @Inject
    ToolQuotaService quotaService;

    /**
     * Carries the turn's caller (and resolution principal) onto the timeout worker.
     * <p>
     * Without it a time-bounded tool call would lose both bindings the moment it
     * left the pipeline thread, and a {@code ${caller:token}} header or a
     * {@code PER_USER} connection would fail closed for no reason an agent designer
     * could see — the exact drift {@link CallerIdentityContext#propagate} exists to
     * prevent. Null-tolerant: unit tests build this service by hand.
     */
    @Inject
    CallerIdentityContext callerIdentityContext;

    /**
     * The per-subject quota service, for building a call's {@link ToolQuotaGate}.
     */
    public ToolQuotaService getQuotaService() {
        return quotaService;
    }

    /**
     * Thrown by the execution a caller hands to {@link #executeToolWrapped} when
     * the tool refused the call before doing anything (an httpcall whose arguments
     * cannot be placed in its request). The call is then accounted as what it was,
     * a call that never ran: not charged, not cached, its quota reservation given
     * back, and counted as a failure rather than a success. The model receives the
     * message verbatim, so it must hold only what the model may see.
     */
    public static final class RefusedBeforeRunning extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RefusedBeforeRunning(String modelMessage) {
            super(modelMessage, null, false, false);
        }
    }

    /**
     * Thrown by the execution a caller hands to {@link #executeToolWrapped} when
     * the tool ran but its result is not the final one: part of its work failed (an
     * httpcall repeated by {@code forEach} with failed items), or the work is not
     * finished (an A2A peer's task that is still running or waits for input), or it
     * failed after its request had reached the other side. The result goes to the
     * model and is charged like a returned one, and its text decides whether it is
     * counted as a success or a failure. The result cache does not keep it, so the
     * next call runs again, and its quota reservation is never given back: what the
     * call did on the other side cannot be ruled out.
     */
    public static final class RanIncompletely extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RanIncompletely(String result) {
            super(result, null, false, false);
        }
    }

    /**
     * The text of a call whose request reached a remote tool (an A2A peer, an MCP
     * server). The other side writes that text, so it must not decide whether the
     * call took place: one that reads as a failure is signalled as
     * {@link RanIncompletely}, and one that reads as EDDI's own "not executed" gets
     * an introduction, so no later reader takes it for that.
     */
    public static String answerOfRemote(String text) {
        ToolOutcomeClassifier.Outcome outcome = ToolOutcomeClassifier.classify(text);
        if (outcome == ToolOutcomeClassifier.Outcome.SUCCESS) {
            return text;
        }
        throw new RanIncompletely(outcome == ToolOutcomeClassifier.Outcome.NOT_EXECUTED ? "The remote tool answered: " + text : text);
    }

    /**
     * Returns the cost tracker for budget checking.
     */
    public ToolCostTracker getCostTracker() {
        return costTracker;
    }

    @PostConstruct
    public void init() {
        // Every counter/timer below is per-tool (tagged "tool") and created lazily
        // on first use, so there is nothing to pre-register for those. The one
        // exception is the abandoned-worker gauge: a gauge has to be registered
        // before it can be sampled, and it is deployment-wide rather than per-tool
        // because what an operator needs to know is whether workers are piling up
        // at all, not which tool leaked the most of them — the per-tool
        // eddi.tool.execution.timeout counter already answers that.
        meterRegistry.gauge("eddi.tool.execution.abandoned", this, ToolExecutionService::abandonedWorkers);
        LOGGER.info("Tool execution service initialized");
    }

    /**
     * Workers still running that nobody is waiting for any more.
     *
     * <p>
     * Clamped at zero: the two counters are read one after the other rather than
     * under a lock, so a worker submitted between the two reads would otherwise
     * show up as {@code -1}. A gauge that dips negative is a gauge operators learn
     * to distrust.
     * </p>
     */
    double abandonedWorkers() {
        return Math.max(0, runningWorkers.get() - awaitedWorkers.get());
    }

    /**
     * Execute a tool with optional rate limiting, caching, and cost tracking. This
     * method wraps a tool execution supplier with the configured controls.
     *
     * @param toolName
     *            name of the tool being executed
     * @param arguments
     *            serialized arguments (part of the cache key)
     * @param cacheScopeTag
     *            identity partition for the cache key, from
     *            {@link ToolCacheService#resolveScopeTag}. {@code null} means no
     *            usable identity was available and the cache is bypassed entirely —
     *            never substitute a placeholder, that would collapse every
     *            anonymous caller back into one shared partition
     * @param conversationId
     *            conversation ID for cost tracking
     * @param toolExecution
     *            the actual tool execution logic
     * @param enableRateLimiting
     *            whether to check rate limits
     * @param enableCaching
     *            whether to check/store cache
     * @param enableCostTracking
     *            whether to track costs
     * @param rateLimit
     *            rate limit (calls per minute)
     * @return the tool execution result
     */
    public String executeToolWrapped(String toolName, String arguments, String cacheScopeTag, String conversationId,
                                     Supplier<String> toolExecution, boolean enableRateLimiting, boolean enableCaching,
                                     boolean enableCostTracking, int rateLimit) {
        // No execution timeout on this overload, and deliberately so: its one caller
        // is McpCallsTask, whose tools are bounded by the transport timeout in their
        // own configuration (McpCallsConfiguration#timeoutMs, 30s by default). The
        // per-tool timeout resolved below belongs to LlmConfiguration.Task, which a
        // mcpcalls.json workflow step never has.
        return executeToolWrapped(ToolInvocation.of(toolName), arguments, cacheScopeTag, conversationId, toolExecution,
                enableRateLimiting, enableCaching, enableCostTracking, rateLimit, TIMEOUT_DISABLED);
    }

    /**
     * Execute a tool with optional rate limiting, caching, and cost tracking.
     *
     * <p>
     * Identical to the overload above except that the call carries both of its
     * names (see {@link ToolInvocation}). Everything that identifies the
     * <em>call</em> — the rate limit bucket, the cache key, the metric tags, the
     * failure log — stays on the dispatch name; only the price and the cache TTL
     * are resolved from the canonical slug. Notably the rate-limit BUCKET is
     * per-dispatch-name even when the configured limit came from a slug, so
     * {@code {"websearch": 30}} yields three independent 30/min buckets for
     * {@code searchWeb}, {@code searchNews} and {@code searchWikipedia} rather than
     * one shared allowance. Those buckets are additionally scoped to
     * {@code conversationId}, so the configured limit is per conversation rather
     * than deployment-wide.
     * </p>
     *
     * @param invocation
     *            the tool call, carrying dispatch name, canonical slug and any
     *            operator price override
     * @param timeoutMs
     *            wall-clock ceiling on the execution step, resolved from
     *            {@code toolTimeoutsMs}/{@code defaultToolTimeoutMs}.
     *            {@link #TIMEOUT_DISABLED} (or {@code 0}) runs the tool inline with
     *            no bound
     * @see #executeToolWrapped(String, String, String, String, Supplier, boolean,
     *      boolean, boolean, int)
     */
    public String executeToolWrapped(ToolInvocation invocation, String arguments, String cacheScopeTag, String conversationId,
                                     Supplier<String> toolExecution, boolean enableRateLimiting, boolean enableCaching,
                                     boolean enableCostTracking, int rateLimit, int timeoutMs) {
        return executeToolWrapped(invocation, arguments, cacheScopeTag, conversationId, toolExecution, enableRateLimiting, enableCaching,
                enableCostTracking, rateLimit, timeoutMs, null);
    }

    /**
     * As above, additionally subject to a per-subject {@code toolQuotas} rule.
     *
     * <p>
     * The quota is reserved at exactly one point: after the rate limit and the
     * cache have been consulted, immediately before the tool runs. That is what
     * makes "count real executions only" true by construction — a rate-limited
     * call, a cache hit and a call refused by an earlier gate never reach it. A
     * refused reservation returns the gate's refusal as the result, uncached and
     * uncharged. After the run the reservation is settled: a failed call gives it
     * back. A timed-out call keeps its count, because the abandoned worker may
     * still complete the tool's side effect, and so does a call that failed after
     * its request reached the other side ({@link RanIncompletely}, an MCP server's
     * error result).
     * </p>
     *
     * @param quotaGate
     *            the call's quota gate, or {@code null} when no quota applies
     */
    public String executeToolWrapped(ToolInvocation invocation, String arguments, String cacheScopeTag, String conversationId,
                                     Supplier<String> toolExecution, boolean enableRateLimiting, boolean enableCaching,
                                     boolean enableCostTracking, int rateLimit, int timeoutMs, ToolQuotaGate quotaGate) {

        String toolName = invocation.dispatchName();
        long startTime = System.currentTimeMillis();

        // The escalation guard (email plan v3 §5.3), first and unconditionally: a turn
        // a mail started never changes a channel integration or its senders, and never
        // decides an approval. Every tool source passes through here — the LLM tool
        // loop, the HITL resume loop, mcpcalls — so this is the boundary; the
        // save-time check in EmailAgentToolsInspector is best effort on top of it.
        // A configuration tool passes only as the approved execution of a gated call
        // of this very conversation (ToolLoopResumer binds ApprovedCallScope).
        Optional<String> escalation = EscalationGuard.refuseTool(toolName, ApprovedCallScope.isActiveFor(conversationId));
        if (escalation.isPresent()) {
            meterRegistry.counter("eddi.tool.execution.escalation_refused", "tool", toolName).increment();
            LOGGER.warnf("Refused tool %s in conversation %s: the turn was started by an email", sanitize(toolName),
                    sanitize(conversationId));
            return "Error: " + escalation.get();
        }
        // The tool ceiling of an email sender role (email plan v3 §9): a turn runs only
        // the tools the sender's role names, whatever the agent has. Checked by the
        // dispatch name the model called; a role names tools as the model sees them.
        Optional<String> outsideRole = TurnToolCeiling.refuseTool(toolName);
        if (outsideRole.isPresent()) {
            meterRegistry.counter("eddi.tool.execution.sender_role_refused", "tool", toolName).increment();
            LOGGER.warnf("Refused tool %s in conversation %s: the email sender role does not allow it", sanitize(toolName),
                    sanitize(conversationId));
            return "Error: " + outsideRole.get();
        }

        // Caching additionally requires a scope tag to partition the entry by. When
        // one cannot be resolved the cache is skipped on both the read and the write
        // side, so an unattributable result is neither served nor stored.
        // Conversation-bound tools (attachments, artifacts, group tasks, dynamic
        // agents, memory) never reach this point with caching on: the dispatch loop
        // switches it off for them. See ToolCacheService#isConversationBound.
        boolean cacheable = enableCaching && cacheScopeTag != null;
        if (enableCaching && cacheScopeTag == null) {
            meterRegistry.counter("eddi.tool.cache.bypassed", "tool", toolName).increment();
        }

        // One execute_tool span per call, CURRENT for the whole call: an outbound
        // request the tool makes (httpcalls, OutboundHttp, A2A, MCP) becomes its
        // child, and the traceparent it propagates names this span. carryContext
        // below picks it up from Context.current() for a time-bounded call, so the
        // worker thread sees the same parent.
        Span span = startToolSpan(toolName);
        try (Scope ignored = span.makeCurrent()) {
            // 1. Check rate limit — per conversation, so one conversation exhausting
            // its allowance cannot starve the same tool for every other user. A task
            // with rate limiting off skips only its own limit: the operator's
            // deployment-wide ceiling (eddi.tools.ratelimit.global.*) still applies.
            boolean admitted = enableRateLimiting
                    ? rateLimiter.tryAcquire(conversationId, toolName, rateLimit)
                    : !rateLimiter.refusedByGlobalLimit(toolName);
            if (!admitted) {
                meterRegistry.counter("eddi.tool.execution.failure", "tool", toolName).increment();
                meterRegistry.counter("eddi.tool.execution.ratelimited", "tool", toolName).increment();
                markFailed(span, "rate_limited");
                return "Error: Rate limit exceeded for tool: " + toolName;
            }

            // 2. Check cache
            if (cacheable) {
                String cachedResult = cacheService.get(cacheScopeTag, toolName, arguments);
                if (cachedResult != null) {
                    meterRegistry.counter("eddi.tool.execution.success", "tool", toolName).increment();
                    meterRegistry.counter("eddi.tool.execution.cached", "tool", toolName).increment();
                    span.setAttribute(ATTR_CACHE_HIT, true);
                    return cachedResult;
                }
            }

            // 3. Execute tool, under the configured wall-clock ceiling.
            //
            // This is the step that had no bound at all: a tool that never returned
            // held the conversation turn open for as long as it felt like. The wait
            // is bounded here rather than in each of the tool sources because
            // this is the one place all of them pass through.
            span.setAttribute(ATTR_CACHE_HIT, false);
            if (quotaGate != null) {
                Optional<String> refusal = quotaGate.reserve();
                if (refusal.isPresent()) {
                    markFailed(span, "quota_exceeded");
                    return refusal.get();
                }
            }
            String result;
            boolean complete = true;
            try {
                // Bound on the thread the tool runs on (executeBounded may hand it to a
                // worker): what tells an approved call's own requests from those of a
                // conversation it runs inline (ApprovedCallScope#approvesHere).
                result = executeBounded(() -> ApprovedCallScope.inConversation(conversationId, toolExecution), timeoutMs);
            } catch (ToolTimedOut | InterruptedException unknownOutcome) {
                // Outcome unknown: the worker may still finish the side effect (an interrupt
                // abandons it exactly as a timeout does). Keep the count.
                throw unknownOutcome;
            } catch (RanIncompletely partial) {
                result = partial.getMessage();
                complete = false;
            } catch (Exception | Error failed) {
                // An MCP server's error result is its answer: the call reached it.
                if (quotaGate != null && causeOfType(failed, McpApplicationErrorException.class) == null) {
                    quotaGate.settle(null, failed);
                }
                throw failed;
            }
            if (quotaGate != null && complete) {
                quotaGate.settle(result, null);
            }
            // The one reading of the result the cache, the counters and the span share;
            // the tool_result event and the trace read it the same way.
            ToolOutcomeClassifier.Outcome outcome = ToolOutcomeClassifier.classify(result);

            // 4. Cache result (TTL from the canonical slug, key from the dispatch name)
            // A failure is not an answer: a tool that reports one in-band (an "Error:"
            // string, an HTTP call's {"error": …} or a status other than 2xx) must not
            // have it replayed for the whole TTL. The text of an HTTP call's failure can
            // also come from a response template, which reads the conversation.
            // ToolFailureException is the explicit signal and never reaches this line.
            if (cacheable && complete && outcome == ToolOutcomeClassifier.Outcome.SUCCESS) {
                cacheService.put(cacheScopeTag, invocation, arguments, result);
            }

            // 5. Track cost (price from the canonical slug or the operator override).
            // Its own try: the tool has ALREADY run and its side effects are done, so
            // a tracking failure must not replace the result with an error — that
            // discarded real work and, since the result was already cached, a retry
            // was served from the cache without ever being charged.
            chargeQuietly(invocation, conversationId, enableCostTracking);

            long executionTime = System.currentTimeMillis() - startTime;
            if (outcome.isFailure()) {
                meterRegistry.counter("eddi.tool.execution.failure", "tool", toolName).increment();
                markFailed(span, "tool_error");
            } else if (outcome == ToolOutcomeClassifier.Outcome.SUCCESS) {
                meterRegistry.counter("eddi.tool.execution.success", "tool", toolName).increment();
            }
            meterRegistry.timer("eddi.tool.execution.duration", "tool", toolName).record(executionTime, TimeUnit.MILLISECONDS);

            return result;

        } catch (ToolTimedOut timedOut) {
            // Deliberately NOT rethrown, and deliberately not a TimeoutException.
            //
            // RetryConfiguration.isRetryableError treats a TimeoutException anywhere
            // in the cause chain as retryable, so letting one escape this method would
            // put a hanging tool on a retry loop — three more full waits, and three
            // more chances to fire whatever side effect the tool had already started.
            // The model is told instead, in the same shape as the rate-limit branch
            // above, and gets to recover: apologise, try a different tool, or answer
            // without one.
            //
            // Nothing is cached. The call IS charged: an abandoned tool keeps running
            // on its worker and its upstream request (the paid search, the scrape)
            // is normally already under way, so leaving it unpriced made a timeout a
            // way around maxBudgetPerConversation. A failure that came back from the
            // tool (below) is not charged — the tool reported that it did no work.
            chargeQuietly(invocation, conversationId, enableCostTracking);
            meterRegistry.counter("eddi.tool.execution.failure", "tool", toolName).increment();
            meterRegistry.counter("eddi.tool.execution.timeout", "tool", toolName).increment();
            LOGGER.warnf("Tool '%s' exceeded its %dms execution timeout and was abandoned; the model was told so.",
                    toolName, timedOut.timeoutMs);
            markFailed(span, "timeout");
            return "Error: Execution timed out after " + timedOut.timeoutMs + "ms for tool: " + toolName;

        } catch (InterruptedException interrupted) {
            // The pipeline thread was cancelled while it waited on the tool — a cascade
            // step timeout, the agent watchdog. Charged for the reason a timeout is:
            // the tool was already handed to its worker, executeBounded has just
            // cancelled that worker, and its upstream request (the paid search, the
            // scrape) is normally under way. This branch used to fall through to the
            // uncharged one below, so a cascade step abandoned mid-tool lost the tool's
            // price from its failed-phase spend and from maxCostPerRun.
            //
            // The charge lands on this thread before the method returns, so a caller
            // that waits for the cancelled step to unwind (CascadingModelExecutor does,
            // briefly) sees it in the conversation's tool cost. The interrupt flag stays
            // set — executeBounded re-armed it — so the dispatch loop still stops.
            chargeQuietly(invocation, conversationId, enableCostTracking);
            long executionTime = System.currentTimeMillis() - startTime;
            meterRegistry.counter("eddi.tool.execution.failure", "tool", toolName).increment();
            markFailed(span, interrupted.getClass().getName());
            return describeFailure(toolName, executionTime, interrupted);
        } catch (Exception e) {
            // Nothing below the execution step ran: a failure is neither cached nor
            // charged, whatever kind it is.
            long executionTime = System.currentTimeMillis() - startTime;
            meterRegistry.counter("eddi.tool.execution.failure", "tool", toolName).increment();
            markFailed(span, e.getClass().getName());
            return describeFailure(toolName, executionTime, e);
        } finally {
            span.end();
        }
    }

    /**
     * Opens the {@code execute_tool} span for one call, per the OpenTelemetry GenAI
     * semantic conventions (the revision pinned by
     * {@link LlmTelemetryListener#SEMCONV_SCHEMA_VERSION}).
     *
     * <p>
     * Every call gets one — including a rate-limited call and a cache hit, which
     * never reach the tool. Both are a span start and end on a no-op tracer when
     * OTel is off, and when it is on they are exactly what an operator looking at a
     * slow or odd turn needs to see: the model asked for this tool, and it was
     * refused ({@code error.type=rate_limited}) or answered from the cache
     * ({@code eddi.tool.cache_hit=true}) rather than not asked at all.
     * </p>
     *
     * <p>
     * {@code INTERNAL}, not {@code CLIENT}: the tool is EDDI code. The outbound
     * request a tool makes is the client span, and it is this span's child.
     * </p>
     */
    private Span startToolSpan(String toolName) {
        var builder = tracer().spanBuilder(SPAN_NAME_PREFIX + toolName)
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute("gen_ai.operation.name", OPERATION_EXECUTE_TOOL)
                .setAttribute("gen_ai.tool.name", toolName)
                .setAttribute("eddi.semconv.schema_version", LlmTelemetryListener.SEMCONV_SCHEMA_VERSION);
        ToolCallTrace call = ToolCallTrace.current();
        if (call != null) {
            if (call.callId() != null && !call.callId().isBlank()) {
                builder.setAttribute("gen_ai.tool.call.id", call.callId());
            }
            if (call.source() != null) {
                builder.setAttribute("eddi.tool.source", call.source());
            }
        }
        return builder.startSpan();
    }

    /**
     * Charges one call, never letting a tracking failure replace the tool's result:
     * by the time this runs the tool has already done its work.
     */
    private void chargeQuietly(ToolInvocation invocation, String conversationId, boolean enableCostTracking) {
        if (!enableCostTracking || conversationId == null) {
            return;
        }
        try {
            costTracker.trackToolCall(invocation, conversationId);
        } catch (RuntimeException trackingFailure) {
            LOGGER.errorf("Cost tracking failed for tool '%s'; the tool result is returned unchanged: %s", invocation.dispatchName(),
                    trackingFailure.getMessage());
        }
    }

    private static void markFailed(Span span, String errorType) {
        span.setAttribute(ATTR_ERROR_TYPE, errorType);
        span.setStatus(StatusCode.ERROR);
    }

    /**
     * Resolved lazily, for the reason {@code LlmTelemetryListener} gives:
     * {@link GlobalOpenTelemetry} is a no-op until Quarkus installs the SDK, and a
     * tracer fetched before that would stay a no-op for the life of the bean.
     */
    private Tracer tracer() {
        Tracer current = tracer;
        if (current == null) {
            current = GlobalOpenTelemetry.getTracer(TRACER_NAME);
            tracer = current;
        }
        return current;
    }

    /**
     * What the model is told about a failed call.
     *
     * <ul>
     * <li>A {@link ToolFailureException} carries text its tool wrote for the model,
     * and that text is passed on unchanged.</li>
     * <li>A {@link ToolArgumentsException} means the model's own arguments did not
     * parse; it is told so (sanitized and capped), because that is the one thing it
     * can fix by retrying.</li>
     * <li>A {@link McpApplicationErrorException} is an MCP server's
     * {@code isError: true} result: its text is passed on, cleaned and capped,
     * because it is the server's answer to the model (it was dropped into the
     * generic branch below, so the model could not correct its arguments).</li>
     * <li>A {@link ConnectionException} with reason {@code NOT_PERMITTED} is a
     * connection that was not used on purpose; its plain sentence is passed
     * on.</li>
     * <li>Anything else is reported generically with a reference the log line
     * carries. The raw message used to go to the model verbatim — a driver's
     * connection string, an internal host name, a stack-derived class name — which
     * put deployment internals into the transcript, the trace and every provider
     * the transcript is sent to.</li>
     * </ul>
     */
    static String describeFailure(String toolName, long executionTime, Throwable failure) {
        RefusedBeforeRunning refused = causeOfType(failure, RefusedBeforeRunning.class);
        if (refused != null) {
            return refused.getMessage();
        }
        ToolFailureException toolFailure = causeOfType(failure, ToolFailureException.class);
        if (toolFailure != null) {
            LOGGER.debugf("Tool '%s' reported a failure (%dms): %s", sanitize(toolName), executionTime, sanitize(toolFailure.getMessage()));
            String message = toolFailure.getMessage() != null ? toolFailure.getMessage() : "Error: the tool failed.";
            return message.startsWith("Error") ? message : "Error: " + message;
        }
        ConnectionException notPermitted = causeOfType(failure, ConnectionException.class);
        if (notPermitted != null && notPermitted.getReason() == ConnectionException.Reason.NOT_PERMITTED) {
            // A connection that was deliberately not used (a person's own account in an
            // agent nobody approved). Its message is written for the person: it names the
            // connection but no setting, and it says who can change that — "the tool failed
            // (reference …)" would send them looking for a fault.
            LOGGER.debugf("Tool '%s' was refused a connection (%dms): %s", sanitize(toolName), executionTime,
                    sanitize(notPermitted.getMessage()));
            return "Error: " + capped(sanitize(notPermitted.getMessage()));
        }
        ToolArgumentsException badArguments = causeOfType(failure, ToolArgumentsException.class);
        if (badArguments != null) {
            LOGGER.debugf("Tool '%s' rejected its arguments: %s", sanitize(toolName), sanitize(badArguments.getMessage()));
            return "Error: invalid arguments for tool '" + toolName + "': " + capped(sanitize(badArguments.getMessage()));
        }
        McpApplicationErrorException remoteError = causeOfType(failure, McpApplicationErrorException.class);
        if (remoteError != null) {
            // The MCP server answered the call with isError: true. Its text is the
            // server's own answer to the model, exactly as a successful result's is —
            // "No conversation found", a validation message — not a deployment
            // internal of EDDI's: the caller goes on to redact, screen and wrap it in
            // the provenance envelope like any other tool result. Bounded, because an
            // error is not a place for a bulk payload.
            LOGGER.debugf("MCP tool '%s' answered with an error (%dms): %s", sanitize(toolName), executionTime,
                    sanitize(remoteError.getMessage()));
            return "Error: the MCP tool '" + toolName + "' reported: " + remoteErrorText(remoteError.getMessage());
        }
        String reference = UUID.randomUUID().toString().substring(0, 8);
        LOGGER.errorf(failure, "Tool '%s' failed (%dms, reference %s)", sanitize(toolName), executionTime, reference);
        return internalFailurePrefix(toolName) + " (reference " + reference + "). Do not retry it with the same arguments.";
    }

    /** Longest text of an MCP server's own error result handed to the model. */
    public static final int MAX_REMOTE_ERROR_CHARS = 2_000;

    /**
     * An MCP server's error text for the model: credentials redacted, control
     * characters other than line breaks and tabs removed, and capped at
     * {@value #MAX_REMOTE_ERROR_CHARS}.
     * <p>
     * Redacted <em>before</em> the cut, on the whole text: the tool loop redacts
     * the result again, but a key the cap had cut through can be too short for the
     * shape rules to recognise there, and its first part would reach the provider.
     */
    static String remoteErrorText(String text) {
        if (text == null || text.isBlank()) {
            return "the server gave no reason.";
        }
        text = SecretRedactionFilter.redact(text);
        StringBuilder cleaned = new StringBuilder(Math.min(text.length(), MAX_REMOTE_ERROR_CHARS + 1));
        for (int i = 0; i < text.length() && cleaned.length() <= MAX_REMOTE_ERROR_CHARS; i++) {
            char c = text.charAt(i);
            if (!Character.isISOControl(c) || c == '\n' || c == '\t') {
                cleaned.append(c);
            }
        }
        return cleaned.length() > MAX_REMOTE_ERROR_CHARS ? cleaned.substring(0, MAX_REMOTE_ERROR_CHARS) + "…" : cleaned.toString();
    }

    private static String internalFailurePrefix(String toolName) {
        return "Error: tool '" + toolName + "' failed with an internal error";
    }

    /**
     * Whether {@code result} is the generic message {@link #describeFailure}
     * returns for an unexpected exception — for callers (the {@code mcpcalls} task)
     * that have to tell such a failure apart from a tool's own answer.
     */
    public static boolean isInternalFailure(String result, String toolName) {
        return result != null && result.startsWith(internalFailurePrefix(toolName));
    }

    /** What every guard refusal of {@link #executeToolWrapped} starts with. */
    public static final String GUARD_REFUSAL_PREFIX = "Error: Refused";

    /**
     * Whether {@code result} is a refusal of the escalation guard or of an email
     * sender role's tool ceiling — the call never ran, so a caller that stores the
     * result (the {@code mcpcalls} task) must treat it as a failure.
     */
    public static boolean isGuardRefusal(String result) {
        return result != null && result.startsWith(GUARD_REFUSAL_PREFIX);
    }

    /** Longest argument-error detail handed back to the model. */
    private static final int MAX_ARGUMENT_ERROR_CHARS = 300;

    private static String capped(String text) {
        if (text == null) {
            return "unparseable arguments";
        }
        return text.length() > MAX_ARGUMENT_ERROR_CHARS ? text.substring(0, MAX_ARGUMENT_ERROR_CHARS) + "…" : text;
    }

    private static <T extends Throwable> T causeOfType(Throwable failure, Class<T> type) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return null;
    }

    /**
     * Runs {@code toolExecution}, giving up after {@code timeoutMs}.
     *
     * <p>
     * With no bound configured the supplier runs inline on the calling thread,
     * byte-identical to what this class did before timeouts existed — no worker, no
     * context hand-off, nothing to get wrong on the path operators leave alone.
     * </p>
     *
     * <p>
     * With a bound, the supplier runs on {@link #timeoutExecutor} and the pipeline
     * thread waits on the future. On expiry the future is cancelled with
     * {@code mayInterruptIfRunning}, which interrupts the worker: a tool blocked in
     * interruptible I/O or a {@code sleep} unwinds immediately, and one spinning in
     * an uninterruptible call keeps running until it finishes on its own. See the
     * class-level note on why that residual case is survivable.
     * </p>
     *
     * <p>
     * Same shape as {@code CascadingModelExecutor#executeStepWithTimeout}, which
     * bounds a model cascade step: one virtual-thread executor, the caller bindings
     * carried across, {@code cancel(true)} on expiry, and the
     * {@code ExecutionException} unwrapped so the cause reaches its own handler.
     * Deliberately so — a second, differently-shaped way of timing work in the same
     * package is how one of them ends up missing a binding.
     * </p>
     *
     * @throws ToolTimedOut
     *             when the bound expires — caught by the caller and turned into a
     *             result for the model
     */
    private String executeBounded(Supplier<String> toolExecution, int timeoutMs) throws Exception {
        if (timeoutMs <= 0) {
            return toolExecution.get();
        }

        // Counted as awaited BEFORE the submit: a virtual thread can start and enter
        // the tool before this thread runs another line, and the other order would
        // report a call that still has a waiter as abandoned. This order can only
        // under-report transiently, which the gauge's clamp already absorbs.
        awaitedWorkers.incrementAndGet();
        Future<String> future;
        try {
            future = timeoutExecutor.submit(countRunning(carryContext(toolExecution)));
        } catch (RuntimeException rejected) {
            awaitedWorkers.decrementAndGet();
            throw rejected;
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException expired) {
            future.cancel(true);
            // Constructed with no cause on purpose: a TimeoutException reachable
            // through getCause() would make this retryable again by the back door.
            throw new ToolTimedOut(timeoutMs);
        } catch (InterruptedException interrupted) {
            // The pipeline thread itself was cancelled (agent watchdog, abandoned
            // cascade step). Take the tool down with it and re-arm the flag so the
            // dispatch loop's own Thread.interrupted() check still sees it.
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (ExecutionException failed) {
            // Unwrap, so a tool's own failure reaches the generic handler with the
            // message it actually threw rather than "java.lang.RuntimeException: …"
            // wrapped one layer deeper than before this method existed.
            Throwable cause = failed.getCause();
            if (cause instanceof Exception e) {
                throw e;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw failed;
        } finally {
            // Whatever the outcome, this thread has stopped waiting. A worker still
            // inside its body from here on is an abandoned one, which is exactly
            // what the gauge reports.
            awaitedWorkers.decrementAndGet();
        }
    }

    /**
     * Counts the worker while it is inside the tool, so {@link #abandonedWorkers()}
     * can tell a worker that is still running from one that has finished.
     *
     * <p>
     * The increment is inside the task body rather than at the submit site on
     * purpose: a task cancelled before it ever started would never reach its
     * {@code finally} and would leak a permanent {@code +1} into a gauge whose
     * whole point is to make a leak visible.
     * </p>
     */
    private Callable<String> countRunning(Callable<String> work) {
        return () -> {
            runningWorkers.incrementAndGet();
            try {
                return work.call();
            } finally {
                runningWorkers.decrementAndGet();
            }
        };
    }

    /**
     * Wraps the supplier so the worker thread keeps the bindings the turn has set
     * on the pipeline thread.
     *
     * <p>
     * Two of them travel:
     * </p>
     * <ul>
     * <li>the caller identity and the resolution principal, together, via
     * {@link CallerIdentityContext#propagate} — the single place that pairing is
     * maintained, so a {@code ${caller:token}} header and a {@code PER_USER}
     * connection resolve on the worker exactly as they would inline;</li>
     * <li>the OpenTelemetry context, so spans a tool opens — and the
     * {@code traceparent} its outbound requests carry — stay children of this
     * call's {@code execute_tool} span instead of becoming roots.</li>
     * </ul>
     */
    private Callable<String> carryContext(Supplier<String> toolExecution) {
        Callable<String> work = toolExecution::get;
        if (callerIdentityContext != null) {
            work = callerIdentityContext.propagate(work);
        }
        // An approved call's dispatch-time self-ungating check must follow it onto
        // the timeout executor's thread, or it silently stops applying there.
        work = ApprovedCallScope.propagate(work);
        // The threads PDFs are read on are shared out by user.
        work = ExtractionPool.carryUser(work);
        return Context.current().wrap(work);
    }

    /**
     * Stop the executor when the application does, so a shutdown is not held open
     * by a tool that was already hanging.
     */
    @PreDestroy
    void shutdown() {
        timeoutExecutor.shutdownNow();
    }

    /**
     * Internal signal that a tool call outlived its bound.
     *
     * <p>
     * Private, unchecked, stackless and <em>not</em> a
     * {@link java.util.concurrent.TimeoutException} — see the catch block that
     * consumes it. It never leaves this class.
     * </p>
     */
    private static final class ToolTimedOut extends RuntimeException {
        private final int timeoutMs;

        private ToolTimedOut(int timeoutMs) {
            super("tool execution exceeded " + timeoutMs + "ms", null, false, false);
            this.timeoutMs = timeoutMs;
        }
    }
}
