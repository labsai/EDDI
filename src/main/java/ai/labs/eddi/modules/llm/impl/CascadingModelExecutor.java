/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.shared.CallCancelledException;
import ai.labs.eddi.configs.shared.FailureClass;
import ai.labs.eddi.configs.shared.LlmFailure;
import ai.labs.eddi.configs.shared.LlmFailureClassifier;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.shared.RetryObserver;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.health.model.HealthFailure;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.modules.llm.capability.JsonResponseFormatPolicy;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleEndpoint;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleProvider;
import ai.labs.eddi.modules.llm.impl.builder.OpenAiCompatibleProviders;
import ai.labs.eddi.modules.llm.model.CascadingStrategy;
import ai.labs.eddi.modules.llm.model.EvaluationStrategy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.pricing.UsageMaps;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.CascadeStep;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.HeuristicConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.JudgeModelConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ModelCascadeConfig;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.apicalls.impl.ConfigReferenceGuard;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.ContentFilteredException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.context.Context;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.function.BooleanSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Executes a multi-model cascade: tries a cheap/fast model first, evaluates
 * confidence, and escalates to a more powerful model only if confidence is
 * below the configured threshold.
 * <p>
 * Emits SSE events via {@link ConversationEventSink} so the frontend can
 * display real-time cascade status, records per-step token usage / cost in the
 * trace, and publishes Micrometer metrics under {@code eddi.llm.cascade.*}.
 * <p>
 * Edge-case handling:
 * <ul>
 * <li>Timeouts → treated as escalation to the next step (best response
 * kept)</li>
 * <li>Retryable errors (rate limits, 503) → retried per task config, then
 * escalates</li>
 * <li>Non-retryable errors (auth failure) → escalates immediately</li>
 * <li>All steps fail → returns best response seen so far, or throws an
 * aggregated {@link LifecycleException} if none produced a result</li>
 * <li>Duration ceiling ({@code maxTotalDurationMs}) or cost ceiling
 * ({@code maxCostPerRun}) reached → stops escalating and returns the best
 * response so far</li>
 * </ul>
 */
class CascadingModelExecutor {
    private static final Logger LOGGER = Logger.getLogger(CascadingModelExecutor.class);
    // Virtual threads — lightweight, no pool sizing, no leak risk, ideal for
    // I/O-bound model calls
    private static final ExecutorService TIMEOUT_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    // Margin added on top of StreamingLegacyChatExecutor's own bound when timing a
    // live-streamed step's future, so the streaming executor always returns its
    // (possibly partial) result before this backstop could cancel it mid-stream.
    private static final long STREAMING_STEP_TIMEOUT_MARGIN_MS = 5_000L;

    /**
     * How long a timed-out step's thread is given to unwind after its cancel, so
     * what it settles on the way out — the charge for a paid tool it was waiting on
     * ({@code ToolExecutionService} charges an interrupted wait) — is in the
     * conversation's tool cost before the failed step's spend is snapshotted. A
     * bound, not a join: a step stuck in uninterruptible code must not hold the
     * cascade, and its late charges are still counted by the conversation budget.
     */
    static final long CANCELLED_STEP_SETTLE_MS = 1_000L;

    /**
     * Parameter keys that must NOT be run through the template engine
     * (credentials).
     */
    private static final Set<String> TEMPLATE_SKIP_PARAMS = Set.of("apiKey", "signingSecret", "appPassword", "botToken");

    private final ChatModelRegistry registry;
    private final GlobalVariableResolver globalVariableResolver;
    private final ITemplatingEngine templatingEngine;
    private final LegacyChatExecutor legacyChatExecutor;
    private final StreamingLegacyChatExecutor streamingLegacyChatExecutor;
    private final MeterRegistry meterRegistry;
    private final CallerIdentityContext callerIdentityContext;
    private final FormatRetryRunner formatRetryRunner;
    /**
     * Hook for the circuit breaker (R8): whether a same-model format re-ask may
     * proceed. Defaults to always.
     */
    private volatile FormatRetryRunner.ReaskGate reaskGate = FormatRetryRunner.ReaskGate.ALWAYS;
    /**
     * The per-model circuit breakers (R8); null leaves every step unguarded. A task
     * only uses them when its {@code circuitBreaker.enabled} is true.
     */
    private volatile LlmCircuitBreakers circuitBreakers;
    /**
     * The millisecond clock the cascade measures itself with: the duration ceiling
     * ({@code maxTotalDurationMs}), the remaining budget a step's timeout is capped
     * to, and each step's traced duration. Always the wall clock in production; a
     * test replaces it so the ceiling can be driven without real waits. It does not
     * replace the real-time bound on a step's future.
     */
    private volatile LongSupplier clock = System::currentTimeMillis;

    CascadingModelExecutor(ChatModelRegistry registry, GlobalVariableResolver globalVariableResolver, ITemplatingEngine templatingEngine,
            LegacyChatExecutor legacyChatExecutor, StreamingLegacyChatExecutor streamingLegacyChatExecutor, MeterRegistry meterRegistry,
            CallerIdentityContext callerIdentityContext) {
        this(registry, globalVariableResolver, templatingEngine, legacyChatExecutor, streamingLegacyChatExecutor, meterRegistry,
                callerIdentityContext, new FormatRetryRunner(null, meterRegistry));
    }

    CascadingModelExecutor(ChatModelRegistry registry, GlobalVariableResolver globalVariableResolver, ITemplatingEngine templatingEngine,
            LegacyChatExecutor legacyChatExecutor, StreamingLegacyChatExecutor streamingLegacyChatExecutor, MeterRegistry meterRegistry,
            CallerIdentityContext callerIdentityContext, FormatRetryRunner formatRetryRunner) {
        this.formatRetryRunner = formatRetryRunner;
        this.registry = registry;
        this.globalVariableResolver = globalVariableResolver;
        this.templatingEngine = templatingEngine;
        this.legacyChatExecutor = legacyChatExecutor;
        this.streamingLegacyChatExecutor = streamingLegacyChatExecutor;
        this.meterRegistry = meterRegistry;
        this.callerIdentityContext = callerIdentityContext;
    }

    void setReaskGate(FormatRetryRunner.ReaskGate reaskGate) {
        this.reaskGate = reaskGate != null ? reaskGate : FormatRetryRunner.ReaskGate.ALWAYS;
    }

    void setCircuitBreakers(LlmCircuitBreakers circuitBreakers) {
        this.circuitBreakers = circuitBreakers;
    }

    /** Test seam: replaces the cascade's clock; null restores the wall clock. */
    void setClock(LongSupplier clock) {
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    /**
     * What one step needs to recover from an unusable reply on its own model (R5):
     * the policy, the time the step has left for another attempt, the way to
     * rebuild a smaller prompt, and where to announce a re-ask. {@code null} policy
     * means no {@code "retry"} policy applies to the step.
     */
    private record StepRecovery(FormatRetryRunner.Policy policy, FormatRetryRunner.RemainingBudget budget,
            FormatRetryRunner.ContextShrinker shrinker, FormatRetryRunner.ReaskListener listener, FormatRetryRunner.ReaskGate gate) {
        static final StepRecovery NONE = new StepRecovery(null, FormatRetryRunner.RemainingBudget.UNBOUNDED, null,
                FormatRetryRunner.ReaskListener.NONE, FormatRetryRunner.ReaskGate.ALWAYS);
    }

    /**
     * Result of a cascade execution.
     *
     * @param response
     *            the accepted response text
     * @param confidence
     *            the confidence score of the accepted response
     * @param stepUsed
     *            0-based index of the cascade step that produced the response
     * @param modelType
     *            the model provider type that produced the response
     * @param modelName
     *            the specific model name that produced the response
     * @param tokenUsage
     *            aggregate token usage across <em>all attempted steps</em>
     *            ({@code inputTokens}, {@code outputTokens}, {@code totalTokens});
     *            may be null when no step reported any. A run total rather than the
     *            accepted step's own usage, so it agrees with {@code runCostUsd} —
     *            an escalating cascade really did spend the tokens of every model
     *            it tried. Per-step usage stays available in {@code trace}.
     * @param runCostUsd
     *            aggregate dollar cost across all attempted steps (0 when no
     *            pricing is configured)
     * @param runToolCostUsd
     *            aggregate tool-execution dollar cost across all attempted steps (0
     *            when no step ran tools or none were priced). A run total for the
     *            same reason {@code runCostUsd} is one: an agent-mode step really
     *            does spend its tools' money even when the cascade escalates past
     *            it and returns a different step's answer.
     * @param trace
     *            list of per-step trace entries for audit
     * @param agentResult
     *            if agent mode was used, the agent execution result
     * @param streamedLive
     *            true if this response was already streamed to the client
     *            token-by-token (so the caller must not re-emit it)
     * @param responseMetadata
     *            the winning step's raw response metadata (finishReason, warning,
     *            streamingTimeout). Carried so the caller can apply response
     *            validation — without it, policies like {@code onTruncation} and
     *            {@code onContentFilter} are unreachable whenever the cascade runs.
     */
    record CascadeResult(String response, double confidence, int stepUsed, String modelType, String modelName, Map<String, Object> tokenUsage,
            double runCostUsd, double runToolCostUsd, List<Map<String, Object>> trace, AgentOrchestrator.ExecutionResult agentResult,
            boolean streamedLive, Map<String, Object> responseMetadata) {
    }

    /**
     * Mutable run-total accumulator threaded through the step loop: LLM token cost,
     * tool-execution cost, and token usage summed over EVERY attempted step. Local
     * to a single {@code doExecute} call — the executor itself stays stateless.
     */
    private static final class RunTotals {
        double llmCostUsd;
        double toolCostUsd;
        final Map<String, Object> tokenUsage = new LinkedHashMap<>();
        /**
         * Every agent-mode step's tool trace, in order. The tools of an escalated step
         * really ran, so the returned result's trace is the run's, not only the winning
         * step's — otherwise the audit record omits side effects that happened.
         */
        final List<Map<String, Object>> toolTrace = new ArrayList<>();
        /**
         * The tool calls and results earlier agent-mode steps executed, handed to the
         * next step (see {@code carryToolResultsOnEscalation}).
         */
        final List<ChatMessage> carriedToolExchange = new ArrayList<>();

        /**
         * What {@code maxCostPerRun} is checked against: model tokens (steps and judge)
         * AND tool spend. The ceiling used to read the token cost alone, so an
         * agent-mode cascade whose tools cost more than its models escalated freely
         * past a ceiling it had long exceeded.
         */
        double runCostUsd() {
            return llmCostUsd + toolCostUsd;
        }
    }

    /**
     * Execute the cascade. Tries each step in order until one meets its confidence
     * threshold (or the last step is reached / a ceiling is hit).
     *
     * @param cascade
     *            cascade configuration (steps, strategy, evaluation, ceilings)
     * @param messages
     *            conversation messages (without confidence instruction)
     * @param systemMessage
     *            the original system message
     * @param baseParams
     *            task-level processed parameters
     * @param task
     *            the task configuration (for retry config)
     * @param memory
     *            conversation memory (for event sink + agent mode)
     * @param agentOrchestrator
     *            agent orchestrator (for agent-mode cascade)
     * @param templateDataObjects
     *            template data for resolving step / judge parameters
     * @param jsonMode
     *            whether native JSON response format should be requested. Whether
     *            it is actually sent is decided per step against that step's own
     *            provider — a cascade routinely escalates across providers, so one
     *            step may take API-level JSON while the next may not.
     * @param convertToObject
     *            whether the task expects a raw JSON object as output (affects the
     *            effective confidence strategy)
     * @param allowLiveStreaming
     *            whether the always-accepted final step may be streamed live to the
     *            client (legacy mode, non-wrapper strategies, streaming-capable
     *            provider)
     * @return the cascade result
     * @throws LifecycleException
     *             if all steps fail without producing any usable response
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                          ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes)
            throws LifecycleException {
        return doExecute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, null,
                FormatRetryRunner.RemainingBudget.UNBOUNDED, FormatRetryRunner.ReaskSpend.NONE, task.isAgentMode(), null, null);
    }

    /**
     * As above, additionally giving a step the means to recover from an unusable
     * reply on its own model (R5).
     *
     * @param contextShrinker
     *            rebuilds the prompt with a halved history window for the
     *            {@code onContextTooLong: "retry"} policy; null disables that retry
     * @param turnBudget
     *            the time left for the whole turn, combined with each step's own
     *            timeout when deciding whether a re-ask still fits. This is the
     *            hook the turn deadline (R1) feeds; pass
     *            {@link FormatRetryRunner.RemainingBudget#UNBOUNDED} for no bound
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                          ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                          FormatRetryRunner.ContextShrinker contextShrinker, FormatRetryRunner.RemainingBudget turnBudget)
            throws LifecycleException {
        return execute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, contextShrinker, turnBudget,
                FormatRetryRunner.ReaskSpend.NONE);
    }

    /**
     * As above, with the spend check of the conversation: asked before every step
     * after the first (an escalation is another paid call) and before every
     * same-model re-ask of a step, with what the run has spent so far — none of it
     * is in {@code audit:cost} until the task finishes.
     *
     * @param spend
     *            the task's spend check; {@link FormatRetryRunner.ReaskSpend#NONE}
     *            checks nothing
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                          ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                          FormatRetryRunner.ContextShrinker contextShrinker, FormatRetryRunner.RemainingBudget turnBudget,
                          FormatRetryRunner.ReaskSpend spend)
            throws LifecycleException {
        return doExecute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, contextShrinker,
                turnBudget != null ? turnBudget : FormatRetryRunner.RemainingBudget.UNBOUNDED,
                spend != null ? spend : FormatRetryRunner.ReaskSpend.NONE, task.isAgentMode(), null, null);
    }

    /**
     * What the prompt looks like for ONE step's endpoint. The attachments a prompt
     * carries are decided by the model that receives them (an
     * {@code openai-compatible} endpoint declares vision itself), so a step on a
     * different endpoint than the task's may need a prompt other than the one built
     * for the task.
     */
    @FunctionalInterface
    interface StepMessages {
        /**
         * @return the prompt for a step running on {@code modelType} with
         *         {@code stepParams}, or null to use the task's prompt unchanged
         */
        List<ChatMessage> forStep(String modelType, Map<String, String> stepParams);
    }

    /**
     * As above, additionally letting each step have its own attachment content.
     *
     * @param stepMessages
     *            per-step prompt; null (or a null answer) keeps {@code messages}
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                          ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                          FormatRetryRunner.ContextShrinker contextShrinker, FormatRetryRunner.RemainingBudget turnBudget,
                          StepMessages stepMessages)
            throws LifecycleException {
        return doExecute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, contextShrinker,
                turnBudget != null ? turnBudget : FormatRetryRunner.RemainingBudget.UNBOUNDED, FormatRetryRunner.ReaskSpend.NONE, task.isAgentMode(),
                stepMessages, null);
    }

    /**
     * As above, with both the spend check and a per-step prompt: the spend check is
     * asked before every escalation and re-ask, and each step's attachments are
     * decided for that step's own endpoint. This is the overload {@code LlmTask}
     * calls, and the only one told whether the task has tools.
     *
     * @param taskHasTools
     *            whether the task has a tool this turn other than the reply tool,
     *            as {@link IAgentOrchestrator#offersTools} answers it — including
     *            the tools of the workflow's httpcalls and mcpcalls, which
     *            {@link LlmConfiguration.Task#isAgentMode()} cannot see. The other
     *            overloads pass {@code isAgentMode()}
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                          ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                          FormatRetryRunner.ContextShrinker contextShrinker, FormatRetryRunner.RemainingBudget turnBudget,
                          FormatRetryRunner.ReaskSpend spend, boolean taskHasTools, StepMessages stepMessages)
            throws LifecycleException {
        return execute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, contextShrinker, turnBudget, spend,
                taskHasTools, stepMessages, null);
    }

    /**
     * As above, with the task's live answer ({@code streamTextField}, a retracting
     * output guardrail): a live-streamed last step writes its tokens through
     * {@link LiveAnswerStream#liveSink()}, so only what that answer shows reaches
     * the client. Null streams the raw tokens, as before.
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                          ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                          FormatRetryRunner.ContextShrinker contextShrinker, FormatRetryRunner.RemainingBudget turnBudget,
                          FormatRetryRunner.ReaskSpend spend, boolean taskHasTools, StepMessages stepMessages, LiveAnswerStream liveAnswer)
            throws LifecycleException {
        return doExecute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, contextShrinker,
                turnBudget != null ? turnBudget : FormatRetryRunner.RemainingBudget.UNBOUNDED,
                spend != null ? spend : FormatRetryRunner.ReaskSpend.NONE, taskHasTools, stepMessages, liveAnswer);
    }

    /**
     * Backward-compatible overload without tool-level HITL: no approvals config,
     * sentinel task index, default transcript cap. An agent-mode step under this
     * overload never gates a tool call.
     */
    CascadeResult execute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                          LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                          Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming)
            throws LifecycleException {
        return doExecute(cascade, messages, systemMessage, baseParams, task, memory, agentOrchestrator, templateDataObjects, jsonMode,
                convertToObject, allowLiveStreaming, null, -1, PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT, null,
                FormatRetryRunner.RemainingBudget.UNBOUNDED, FormatRetryRunner.ReaskSpend.NONE, task.isAgentMode(), null, null);
    }

    private CascadeResult doExecute(ModelCascadeConfig cascade, List<ChatMessage> messages, String systemMessage, Map<String, String> baseParams,
                                    LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                                    Map<String, Object> templateDataObjects, boolean jsonMode, boolean convertToObject, boolean allowLiveStreaming,
                                    ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                                    FormatRetryRunner.ContextShrinker contextShrinker, FormatRetryRunner.RemainingBudget turnBudget,
                                    FormatRetryRunner.ReaskSpend spend, boolean taskHasTools, StepMessages stepMessages,
                                    LiveAnswerStream liveAnswer)
            throws LifecycleException {

        List<CascadeStep> steps = cascade.getSteps();
        if (steps == null || steps.isEmpty()) {
            throw new LifecycleException("Model cascade enabled but no steps configured");
        }

        String strategy = cascade.getStrategy();
        if (strategy != null && CascadingStrategy.fromConfig(strategy) != CascadingStrategy.CASCADE) {
            // Only sequential 'cascade' is implemented. 'parallel' is reserved.
            // A deploy-time validation warning is emitted in LlmTask.configure — keep
            // runtime quiet to avoid per-turn log spam.
            LOGGER.debugf("Cascade strategy '%s' is not implemented; running sequentially", strategy);
        }

        // answerMode "tool" answers through the reply tool, so every step needs the
        // tool loop even when the task has no other tool (taskHasTools is false then).
        // enableInAgentMode does not gate it: a task with other tools and
        // enableInAgentMode=false never reaches the cascade (LlmTask skips it).
        boolean useAgentMode = (cascade.isEnableInAgentMode() && taskHasTools) || AnswerTool.enabled(task);
        String effectiveStrategy = resolveEffectiveStrategy(cascade.getEvaluationStrategy(), convertToObject, useAgentMode, cascade);
        HeuristicConfig heuristicConfig = cascade.getHeuristic();

        // The cascade's clock starts here, before the judge is acquired: that lookup
        // can
        // wait on a vault metadata read and counts against the duration ceiling and the
        // turn's deadline like any step.
        Long maxTotalDurationMs = cascade.getMaxTotalDurationMs();
        Double maxCostPerRun = cascade.getMaxCostPerRun();
        long cascadeStart = clock.getAsLong();
        // The turn's deadline caps the cascade's own duration ceiling: time spent by
        // earlier tasks (a slow HTTP call, a previous LLM task) is already gone from
        // what remains, so the cascade is shrunk by it without being told.
        final TurnDeadline turnDeadline = memory != null ? memory.getTurnDeadline() : null;
        if (turnDeadline != null) {
            long left = Math.max(0L, turnDeadline.remainingAfterReserveMs());
            if (left < 500L) {
                // Same rule as the other deadline consumers: the first step gets what is
                // left of the turn instead of a 1 ms sliver that fails it at once.
                left = Math.max(0L, turnDeadline.remainingMs());
            }
            if (maxTotalDurationMs == null || left < maxTotalDurationMs) {
                maxTotalDurationMs = left;
            }
        }
        // Build the judge model once if the effective strategy needs it.
        ChatModel judgeModel = null;
        if (EvaluationStrategy.fromConfig(effectiveStrategy) == EvaluationStrategy.JUDGE_MODEL && cascade.getJudgeModel() != null) {
            Long judgeBudgetMs = maxTotalDurationMs == null ? null : maxTotalDurationMs - (clock.getAsLong() - cascadeStart);
            try {
                judgeModel = lookupWithin(judgeBudgetMs,
                        () -> buildJudgeModel(cascade.getJudgeModel(), heuristicConfig, templateDataObjects, memory));
            } catch (TimeoutException e) {
                // Unavailable like a judge that failed to build: the heuristic scores, and
                // no step starts on a budget the lookup spent.
                LOGGER.warnf("Cascade judge not acquired within the cascade's budget; scoring with the heuristic");
            } catch (RuntimeException | LifecycleException e) {
                // The lookup's own refusal (a restricted judge type) keeps its message.
                throw e;
            } catch (Exception e) {
                throw new LifecycleException("Cascade judge lookup failed", e);
            }
        }

        ConversationEventSink eventSink = memory.getEventSink();
        // What a live-streamed step writes its tokens to: through the live answer's
        // filter when there is one (only a streamTextField, the shown-text record).
        ConversationEventSink answerSink = liveAnswer != null && eventSink != null ? liveAnswer.liveSink() : eventSink;
        increment("eddi.llm.cascade.executions", "agentMode", String.valueOf(useAgentMode));

        List<Map<String, Object>> trace = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        CascadeResult bestSoFar = null;
        // Whether bestSoFar passed its step's retry policy. Tracked apart from its
        // confidence: a usable answer whose judge was unavailable ranks at 0.0, the
        // same as an unusable reply, and must still win over one.
        boolean bestSoFarUsable = false;

        // Run totals, accumulated across every attempted step: a 3-model escalation
        // spends three models' tokens (and three steps' tool budgets), and reporting
        // only the accepted step's usage made the ledger's tokens contradict its own
        // dollar figure.
        var totals = new RunTotals();

        for (int i = 0; i < steps.size(); i++) {
            CascadeStep step = steps.get(i);
            boolean isLastStep = (i == steps.size() - 1);

            // A cancelled turn starts no further step: escalating would pay another model
            // for an answer nobody will read.
            if (memory != null && memory.isCancelled()) {
                throw failRun(new LifecycleException.LifecycleInterruptedException("Model cascade cancelled before step " + i), totals);
            }

            // Ceiling checks before starting a step (step 0 always runs).
            if (i > 0) {
                long elapsed = clock.getAsLong() - cascadeStart;
                if (maxTotalDurationMs != null && elapsed >= maxTotalDurationMs) {
                    LOGGER.warnf("Cascade duration ceiling reached (%dms >= %dms) before step %d; returning best so far", elapsed, maxTotalDurationMs,
                            i);
                    increment("eddi.llm.cascade.ceiling.exceeded", "kind", "duration");
                    return finalizeBest(bestSoFar, totals, trace, errors);
                }
                if (turnDeadline != null && !turnDeadline.canFit(TurnDeadline.MIN_ATTEMPT_MS)) {
                    LOGGER.warnf("Turn deadline leaves %dms (after the reserve) before cascade step %d, below the %dms minimum attempt; "
                            + "returning best so far", turnDeadline.remainingAfterReserveMs(), i, TurnDeadline.MIN_ATTEMPT_MS);
                    increment("eddi.llm.turn.deadline.exceeded", "stage", "cascade");
                    return finalizeBest(bestSoFar, totals, trace, errors);
                }
                if (maxCostPerRun != null && totals.runCostUsd() >= maxCostPerRun) {
                    LOGGER.warnf("Cascade cost ceiling reached ($%.4f >= $%.4f) before step %d; returning best so far", totals.runCostUsd(),
                            maxCostPerRun, i);
                    increment("eddi.llm.cascade.ceiling.exceeded", "kind", "cost");
                    return finalizeBest(bestSoFar, totals, trace, errors);
                }
                // An escalation is another paid call: the conversation's ceiling and the
                // tenant budget, with what this run has spent (not yet in audit:cost).
                // Only checked, not held: the step's cost lands in the run totals.
                try (LlmSpendGate.Admission admission = spend.admit(totals.runCostUsd(), 0.0)) {
                    if (!admission.allowed()) {
                        LOGGER.warnf("Spend check refused cascade step %d (%s); returning best so far", i, admission.refusal().reason());
                        increment("eddi.llm.cascade.ceiling.exceeded", "kind", "spend");
                        if (bestSoFar == null) {
                            // Nothing to return (every earlier step failed): the same path as a
                            // refused primary call — LlmTask serves the task's fallback answer,
                            // whatever onError says — not "no steps produced a result".
                            throw failRun(new LlmSpendGate.SpendRefusedException(admission.refusal()), totals);
                        }
                        return finalizeBest(bestSoFar, totals, trace, errors);
                    }
                }
            }

            StepModel stepModel = mergeStepModel(step, task, baseParams, templateDataObjects, memory, "Cascade step " + i);
            String modelType = stepModel.modelType();
            Map<String, String> mergedParams = stepModel.params();
            String modelName = resolveVariables(resolveModelName(mergedParams, modelType));

            // R8: a model whose circuit is open is not called; the cascade goes straight
            // to its next step, which is what makes a systemically failing cheap model
            // cost nothing instead of a deadline per turn.
            LlmCircuitBreakers.Ticket ticket = circuitBreakers != null
                    ? circuitBreakers.acquire(new LlmCircuitBreakers.Key(memory.getAgentId(), memory.getAgentVersion(), modelType, modelName),
                            task.getCircuitBreaker())
                    : LlmCircuitBreakers.Ticket.DISABLED;
            if (!ticket.allowed()) {
                var denial = ticket.denial();
                Map<String, Object> skipped = new LinkedHashMap<>();
                skipped.put("step", i);
                skipped.put("model", modelName);
                skipped.put("modelType", modelType);
                skipped.put("status", "circuit_open");
                skipped.put("failureClass", denial.failure().label());
                trace.add(skipped);
                String denialMessage = denial.message(new LlmCircuitBreakers.Key(memory.getAgentId(), memory.getAgentVersion(), modelType,
                        modelName));
                errors.add(String.format("Step %d (%s): %s", i, modelName, denialMessage));
                increment("eddi.llm.cascade.escalations", "reason", "circuit_open");
                recordRecovery(memory, LlmRecoveryLog.CIRCUIT_SKIP, "skipped", denial.failure().label(), i + 1, 0L);
                if (!isLastStep) {
                    if (eventSink != null) {
                        eventSink.onCascadeEscalation(i, i + 1, 0.0, step.getConfidenceThreshold() != null ? step.getConfidenceThreshold() : 0.0,
                                "circuit_open", 0L);
                    }
                    continue;
                }
                if (bestSoFar != null) {
                    LOGGER.warn("All cascade steps exhausted (last circuit open), returning best response");
                    return withRun(bestSoFar, totals, trace);
                }
                throw failRun(new LlmCircuitOpenException("Model cascade failed: " + denialMessage + ". Errors: " + String.join("; ", errors),
                        denial.failure()), totals);
            }

            if (eventSink != null) {
                eventSink.onCascadeStepStart(i, modelType, modelName, steps.size());
            }

            LOGGER.debugf("Cascade step %d/%d: trying %s/%s", i, steps.size() - 1, modelType, modelName);
            long stepStart = clock.getAsLong();

            Map<String, Object> stepTrace = new LinkedHashMap<>();
            stepTrace.put("step", i);
            stepTrace.put("model", modelName);
            stepTrace.put("modelType", modelType);

            // Tracks whether THIS step engaged live token streaming — read in the catch so
            // a
            // mid-stream failure of a live-streamed final step does not trigger a duplicate
            // (garbled) re-emit of the buffered best response.
            boolean stepStreamedLive = false;
            // The live step's sink, which records whether any of its text went out: fenced
            // and read when the cascade abandons or fails the step, where no stream
            // exception may say so.
            TextObservingEventSink liveSink = null;
            // Tool cost tracked before this step, so a step whose result never arrives
            // (timeout, error) still charges its tools to the run's cost ceiling (m5).
            double toolCostBeforeStep = useAgentMode ? conversationToolCost(agentOrchestrator, memory) : 0.0;
            // What this step starts from, and what its tool loop completes while it
            // runs — read by the timeout and failure paths below, where the step's
            // own result (and with it its returned exchange) never arrives.
            List<ChatMessage> carried = List.copyOf(totals.carriedToolExchange);
            // Priced at THIS step's model, so the tool loop's mid-loop ceiling, a pause and
            // a failure price its rounds at the step's rates, not the task's.
            ModelPrices stepPrices = ModelPrices.ofCascadeStep(step, cascade);
            var stepExchange = new ToolExchangeRecorder(stepPrices);

            try {
                // Before either lookup below: a step an editor's template steers builds no
                // model, and escalates like any other refused one.
                requireNotSteered(step, task, modelType);
                // strict mode: a refused unpriced step fails like any other and escalates
                UnpricedCallPolicy.require(stepPrices.override(), modelType, modelName, memory, cascade.getMaxCostPerRun() != null, "cascade_step");
                // Live-stream a step only when it is GUARANTEED to be accepted regardless of
                // the confidence value — otherwise tokens could be sent for a step that then
                // escalates. That is: the last step (always accepted), a null-threshold step
                // (always accepted), or a 'none'-strategy step whose threshold ≤ 1.0 (its
                // confidence is always 1.0). Non-wrapper strategies only, so the raw tokens are
                // the actual answer; and only when the provider supports streaming.
                boolean guaranteedAccept = isLastStep || step.getConfidenceThreshold() == null
                        || (EvaluationStrategy.fromConfig(effectiveStrategy) == EvaluationStrategy.NONE && step.getConfidenceThreshold() <= 1.0);
                // Finding F9: "guaranteed accept" only holds while the step SUCCEEDS. A
                // non-final step that dies mid-stream has already pushed N tokens into the
                // sink, and the next step then streams its own full answer into the SAME
                // sink — the client renders step N's fragment glued to step N+1's answer.
                // The last-step failure path is handled explicitly (it marks the fallback
                // streamedLive so LlmTask does not re-emit); there is no equivalent
                // recovery for a mid-cascade step, and this executor cannot un-send tokens.
                // So only the last step streams live; every earlier step is buffered.
                // R5: a step that may re-ask its model must not stream: the tokens of an
                // attempt that is then retried cannot be taken back. It is buffered and
                // emitted once by the caller.
                FormatRetryRunner.Policy retryPolicy = FormatRetryRunner.Policy.from(task.getResponseValidation(), step.getMaxFormatRetries(),
                        convertToObject, FormatRetryRunner.resolveBaseMaxOutputTokens(mergedParams, modelType),
                        stepPrices.inputPer1M(), stepPrices.outputPer1M(),
                        // the step's merged params, so a step-level responseSchema override applies
                        mergedParams.get("responseSchema"), task.getNonBlankFields(), task.getId(), RescueOptions.of(task));
                if (retryPolicy != null) {
                    // A re-ask of this step is checked with the earlier steps' cost as well.
                    retryPolicy = retryPolicy.withSpend(spend.plus(totals.runCostUsd()));
                }
                // A streamTextField answer streams only that field, which the rescue rewrites
                // do not change: a rewriting rescue does not hold it back.
                boolean fieldStreams = liveAnswer != null && liveAnswer.fieldMode();
                boolean streamLiveCandidate = allowLiveStreaming && !useAgentMode && retryPolicy == null
                        && (fieldStreams || !RescueOptions.of(task).rewritesReply())
                        && EvaluationStrategy.fromConfig(effectiveStrategy) != EvaluationStrategy.STRUCTURED_OUTPUT
                        && guaranteedAccept && isLastStep;
                long lookupStart = clock.getAsLong();
                StreamingChatModel streamingModel = streamLiveCandidate
                        ? lookupWithin(maxTotalDurationMs == null ? null : maxTotalDurationMs - (lookupStart - cascadeStart),
                                () -> registry.getOrCreateStreaming(modelType, mergedParams, LlmTask.secretAccessOf(memory)))
                        : null;
                // stepStreamedLive stays false until the buffered model below is in hand too.
                if (streamingModel != null && liveAnswer != null) {
                    liveAnswer.startRound(false);
                }
                // Wraps the live answer's filtered sink when there is one, so the fence also
                // cuts off a provider that keeps writing after the step was given up on.
                liveSink = streamingModel != null && eventSink != null ? new TextObservingEventSink(answerSink) : null;
                ConversationEventSink stepSink = liveSink != null ? liveSink : answerSink;

                // A live stream is terminal and MUST NOT be cancelled mid-flight: cancelling
                // the awaiting virtual thread does not stop the provider's callback thread, so
                // it would keep emitting tokens to the SSE client while the cascade moves on
                // and
                // re-emits a different response. A streamed step therefore runs under the
                // streaming executor's own internal bound (plus a small backstop) and is NOT
                // subject to the per-step / remaining-duration cap. Buffered steps use the
                // configured timeout, capped by the remaining duration budget (the loop's
                // pre-step ceiling check already bails out when the budget is fully spent).
                long stepTimeout;
                // The buffered step's own deadline, absolute: what the streaming lookup above
                // took is already gone from it, and measuring the step's remainder against a
                // timeout that was itself capped by the cascade's remainder would take that
                // time off twice.
                long stepDeadline = lookupStart + (step.getTimeoutMs() != null ? step.getTimeoutMs() : 30000L);
                if (streamingModel != null) {
                    stepTimeout = resolveStreamingStepTimeoutMs(task);
                } else {
                    stepTimeout = step.getTimeoutMs() != null ? step.getTimeoutMs() : 30000L;
                    if (maxTotalDurationMs != null) {
                        long remaining = maxTotalDurationMs - (clock.getAsLong() - cascadeStart);
                        stepTimeout = Math.max(1L, Math.min(stepTimeout, remaining));
                    }
                }

                // R10: the provider call itself is bounded by the step's budget, not just
                // the future waiting on it — cancelling that future does not reliably stop
                // an HTTP request already in flight. A streamed step keeps its own bound.
                // Built after the timeout is known because the model's cache key includes
                // the (clamped) timeout.
                // Bounded by what is left of the step (buffered) or of the cascade's duration
                // (streamed): the lookup can wait on a vault metadata read, and that wait must
                // not come on top of the step's own timeout.
                Map<String, String> modelParams = streamingModel != null ? mergedParams : clampModelTimeout(mergedParams, stepTimeout, stepTrace);
                long remainingForStep = maxTotalDurationMs == null ? Long.MAX_VALUE : maxTotalDurationMs - (clock.getAsLong() - cascadeStart);
                long lookupBudgetMs = streamingModel != null
                        ? remainingForStep
                        : Math.min(stepDeadline - clock.getAsLong(), remainingForStep);
                ChatModel chatModel = lookupWithin(lookupBudgetMs == Long.MAX_VALUE ? null : lookupBudgetMs,
                        () -> registry.getOrCreate(modelType, modelParams, LlmTask.secretAccessOf(memory)));
                if (streamingModel == null) {
                    // What the lookups took is gone from the step: the call below gets the rest.
                    long afterLookups = maxTotalDurationMs == null
                            ? Long.MAX_VALUE
                            : maxTotalDurationMs - (clock.getAsLong() - cascadeStart);
                    stepTimeout = Math.max(1L, Math.min(stepDeadline - clock.getAsLong(), afterLookups));
                }
                // The two grant lookups above can wait on a metadata read: a turn that was
                // cancelled, or whose deadline passed, meanwhile starts no provider request
                // (the stream's own cancellation check runs only after it has dispatched).
                // Separate conditions, each checked here; nothing has streamed yet.
                if (memory != null && memory.isCancelled()) {
                    throw new LifecycleException.LifecycleInterruptedException("Model cascade cancelled while the model grants were checked");
                }
                // Only for the live stream, whose own bound floors an expired budget at one
                // second instead of refusing the request; a buffered step is refused by its
                // own deadline-bounded call.
                if (streamingModel != null && turnDeadline != null && turnDeadline.isExpired()) {
                    increment("eddi.llm.turn.deadline.exceeded", "stage", "cascade");
                    throw new LifecycleException.LifecycleInterruptedException("The turn deadline passed while the model grants were checked");
                }
                // Only once both models are in hand: a lookup refused between the two
                // (a grant narrowed meanwhile, #1179) has streamed nothing yet, and the
                // reply carried forward must still be emitted.
                stepStreamedLive = streamingModel != null;

                // Per-step policy: the provider is the STEP's provider, not the task
                // default, so an escalation from e.g. mistral to gemini stops sending the
                // JSON format the moment it would be paired with tools.
                // An openai-compatible step is judged by the STEP's own capability flags.
                var stepJsonPolicy = JsonResponseFormatPolicy.of(jsonMode, modelType, task.getJsonResponseFormat(),
                        mergedParams.get("responseSchema"), OpenAiCompatibleEndpoint.withResolvedFlags(modelType, mergedParams,
                                globalVariableResolver == null ? null : globalVariableResolver::resolveValue));

                // Time this step still has for another attempt: its own timeout, and the
                // turn's remaining time (R1 feeds turnBudget).
                var stepRecovery = retryPolicy == null
                        ? StepRecovery.NONE
                        : new StepRecovery(retryPolicy,
                                FormatRetryRunner.RemainingBudget.until(System.currentTimeMillis() + stepTimeout).min(turnBudget),
                                contextShrinker,
                                LlmRecoveryLog.reaskListener(memory.getConversationId(), memory.getAgentId(), (trigger, attempt) -> {
                                    if (eventSink != null) {
                                        eventSink.onLlmRetry(trigger.label(), attempt);
                                    }
                                }), trigger -> reaskGate.allowReask(trigger) && ticket.reaskAllowed(trigger));

                // The prompt for THIS step's endpoint (attachments are gated per endpoint).
                List<ChatMessage> stepPrompt = stepMessages != null ? stepMessages.forStep(modelType, mergedParams) : null;
                if (stepPrompt == null) {
                    stepPrompt = messages;
                }

                StepResult stepResult;
                try {
                    stepResult = executeStepWithTimeout(chatModel, streamingModel, new StepModel(modelType, mergedParams), stepSink, stepPrompt,
                            systemMessage, effectiveStrategy, task,
                            memory, agentOrchestrator, useAgentMode, judgeModel, heuristicConfig, stepJsonPolicy, stepTimeout,
                            effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, carried, stepExchange, stepRecovery);
                } catch (Exception carriedRejected) {
                    if (!rejectedCarriedExchange(carriedRejected, carried)) {
                        throw carriedRejected;
                    }
                    // A carried exchange was produced by an EARLIER step's provider, and a
                    // different provider can reject it outright (a Gemini 3 call without its
                    // thought signature, a gateway with its own id rules). Failing here
                    // would stop the escalation for good and return the cheap step's
                    // low-confidence answer — worse than the replay this exchange exists to
                    // avoid. So retry the step ONCE from the conversation alone, which is the
                    // pre-carry behaviour, and say so in the trace and the log.
                    LOGGER.warnf("Cascade step %d (%s) rejected the tool exchange carried from earlier steps (%s); retrying the step "
                            + "without it — its tools may run again", i, modelType, describeFailure(carriedRejected));
                    stepTrace.put("carriedToolExchangeRejected", describeFailure(carriedRejected));
                    increment("eddi.llm.cascade.step.errors", "provider", modelType, "type", "carried_exchange_rejected");
                    totals.toolCostUsd += stepToolCostSince(agentOrchestrator, memory, toolCostBeforeStep);
                    toolCostBeforeStep = conversationToolCost(agentOrchestrator, memory);
                    carried = List.of();
                    stepExchange = new ToolExchangeRecorder(stepPrices);
                    stepResult = executeStepWithTimeout(chatModel, streamingModel, new StepModel(modelType, mergedParams), stepSink, stepPrompt,
                            systemMessage, effectiveStrategy, task,
                            memory, agentOrchestrator, useAgentMode, judgeModel, heuristicConfig, stepJsonPolicy, stepTimeout,
                            effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, carried, stepExchange, stepRecovery);
                }

                long durationMs = clock.getAsLong() - stepStart;
                double stepCost = computeCost(step, cascade, stepResult.tokenUsage);
                // The judge's tokens are real spend of this step too (M-H11b).
                double judgeCost = judgeCost(cascade.getJudgeModel(), stepResult.judgeTokenUsage);
                totals.llmCostUsd += stepCost + judgeCost;
                if (stepResult.agentResult != null) {
                    totals.toolTrace.addAll(stepResult.agentResult.trace() != null ? stepResult.agentResult.trace() : List.of());
                    if (cascade.isCarryToolResultsOnEscalation()) {
                        // Replace, not append: this step started from the carried
                        // exchange, so its own exchange already contains it.
                        totals.carriedToolExchange.clear();
                        totals.carriedToolExchange.addAll(stepResult.agentResult.toolExchange());
                    }
                }
                // Tool spend of THIS step (agent mode only; AgentOrchestrator reports its own
                // per-call delta). Summed rather than taken from the winning step: an
                // escalating cascade charges the conversation for every step's tool calls.
                totals.toolCostUsd += stepToolCost(stepResult.responseMetadata);
                mergeTokenUsage(totals.tokenUsage, stepResult.tokenUsage);

                stepTrace.put("confidence", stepResult.confidence);
                stepTrace.put("durationMs", durationMs);
                if (stepResult.tokenUsage != null) {
                    stepTrace.put("tokenUsage", stepResult.tokenUsage);
                }
                stepTrace.put("costUsd", stepCost);
                if (stepResult.judgeTokenUsage != null) {
                    stepTrace.put("judgeTokenUsage", stepResult.judgeTokenUsage);
                    stepTrace.put("judgeCostUsd", judgeCost);
                }
                if (!carried.isEmpty()) {
                    // Audit: this step started from the earlier steps' executed tools.
                    stepTrace.put("carriedToolMessages", carried.size());
                }

                recordStepMetrics(modelType, durationMs, stepResult.confidence, stepResult.tokenUsage, stepCost);

                // A live-streamed step that hit its timeout is a failed step, not a
                // candidate. executeCapturing returns the (possibly empty) partial text
                // rather than throwing, so without this it competes on equal footing with
                // a real answer — and being the last step it would be accepted outright,
                // beating a good earlier response.
                boolean stepTimedOut = stepResult.responseMetadata != null
                        && Boolean.TRUE.equals(stepResult.responseMetadata.get("streamingTimeout"));

                // R5: a reply the step's retry policy rejected (and its re-asks could not
                // fix) is a candidate of last resort only: it ranks below any usable answer.
                FormatRetryRunner.Trigger unusable = stepResult.unresolved;
                double rankedConfidence = unusable != null ? 0.0 : stepResult.confidence;
                if (unusable != null) {
                    stepTrace.put("invalidOutput", unusable.label());
                    stepTrace.put("formatRetries", stepResult.reasks);
                }
                settleTicket(ticket, stepTimedOut, unusable, stepResult.response, convertToObject, mergedParams, task);

                boolean stepUsable = unusable == null;
                if (!stepTimedOut && (bestSoFar == null || rankedConfidence > bestSoFar.confidence() || (stepUsable && !bestSoFarUsable))) {
                    bestSoFar = new CascadeResult(stepResult.response, rankedConfidence, i, modelType, modelName, stepResult.tokenUsage, 0.0,
                            0.0, trace, stepResult.agentResult, stepResult.streamedLive, stepResult.responseMetadata);
                    bestSoFarUsable = stepUsable;
                }

                if (unusable != null && !stepTimedOut) {
                    if (!isLastStep) {
                        // Same model first (done inside the step), then the next model.
                        stepTrace.put("status", "escalated");
                        stepTrace.put("reason", "invalid_output");
                        trace.add(stepTrace);
                        increment("eddi.llm.cascade.escalations", "reason", "invalid_output");
                        recordRecovery(memory, LlmRecoveryLog.ESCALATE, "invalid_output", unusable.label(), i + 1, durationMs);
                        LOGGER.warnf("Cascade step %d (%s) produced an unusable reply (%s) after %d re-ask(s), escalating", i, modelName,
                                unusable.label(), stepResult.reasks);
                        if (eventSink != null) {
                            eventSink.onCascadeEscalation(i, i + 1, 0.0, step.getConfidenceThreshold() != null ? step.getConfidenceThreshold() : 0.0,
                                    "invalid_output", durationMs);
                        }
                        continue;
                    }
                    // Last step unusable: an earlier step's usable answer beats it.
                    if (bestSoFar != null && bestSoFar.stepUsed() != i && bestSoFarUsable) {
                        stepTrace.put("status", "superseded_by_best");
                        trace.add(stepTrace);
                        for (Map<String, Object> entry : trace) {
                            if (Integer.valueOf(bestSoFar.stepUsed()).equals(entry.get("step"))) {
                                entry.put("status", "accepted_as_best");
                            }
                        }
                        increment("eddi.llm.cascade.accepted.step", "step", String.valueOf(bestSoFar.stepUsed()));
                        return withRun(bestSoFar, totals, trace);
                    }
                }

                if (stepTimedOut && bestSoFar != null) {
                    stepTrace.put("status", "timeout");
                    recordFailure(stepTrace, new LlmFailure(FailureClass.TIMEOUT, null, "streaming timeout"), modelName, memory, false);
                    trace.add(stepTrace);
                    increment("eddi.llm.cascade.escalations", "reason", "timeout");
                    increment("eddi.llm.cascade.step.errors", "provider", modelType, "type", "timeout");
                    if (!isLastStep) {
                        recordRecovery(memory, LlmRecoveryLog.ESCALATE, "timeout", FailureClass.TIMEOUT.name(), i + 1, durationMs);
                    }

                    if (isLastStep) {
                        LOGGER.warnf("Cascade step %d timed out mid-stream (last step), returning best response", i);
                        // The client may already have seen partial tokens from the timed-out
                        // stream — mark the fallback streamedLive so LlmTask does not re-emit
                        // best's (different) text as a duplicate token stream.
                        return withRun(bestSoFar, totals, trace, bestSoFar.streamedLive() || stepResult.streamedLive);
                    }

                    LOGGER.warnf("Cascade step %d timed out mid-stream, escalating", i);
                    if (eventSink != null) {
                        eventSink.onCascadeEscalation(i, i + 1, 0.0, step.getConfidenceThreshold() != null ? step.getConfidenceThreshold() : 0.0,
                                "timeout", durationMs);
                    }
                    continue;
                }

                if (isLastStep || step.getConfidenceThreshold() == null || stepResult.confidence >= step.getConfidenceThreshold()) {
                    trace.add(stepTrace);
                    LOGGER.debugf("Cascade step %d accepted: confidence=%.2f, model=%s, durationMs=%d", i, stepResult.confidence, modelName,
                            durationMs);

                    // returnBestAcrossSteps: an earlier escalated step may have scored higher.
                    // Do NOT swap when the accepted step was already streamed live — the client
                    // has already received its tokens, so returning a different step's text would
                    // mismatch the stream — unless that preview is a live answer the client can
                    // take back: it is retracted and the earlier answer shown instead. Resolve
                    // the winner BEFORE recording the accepted-step status/metric, so both name
                    // the step actually returned.
                    if (cascade.isReturnBestAcrossSteps() && bestSoFar != null && bestSoFar.stepUsed() != i
                            && bestSoFar.confidence() > stepResult.confidence
                            && (!stepResult.streamedLive || withdrawLivePreview(liveAnswer))) {
                        LOGGER.infof("returnBestAcrossSteps: returning step %d (confidence=%.2f) over accepted step %d (confidence=%.2f)",
                                bestSoFar.stepUsed(), bestSoFar.confidence(), i, stepResult.confidence);
                        stepTrace.put("status", "superseded_by_best");
                        for (Map<String, Object> entry : trace) {
                            if (Integer.valueOf(bestSoFar.stepUsed()).equals(entry.get("step"))) {
                                entry.put("status", "accepted_as_best");
                            }
                        }
                        increment("eddi.llm.cascade.accepted.step", "step", String.valueOf(bestSoFar.stepUsed()));
                        return withRun(bestSoFar, totals, trace);
                    }

                    stepTrace.put("status", "accepted");
                    increment("eddi.llm.cascade.accepted.step", "step", String.valueOf(i));
                    return new CascadeResult(stepResult.response, stepResult.confidence, i, modelType, modelName, runTotal(totals.tokenUsage),
                            totals.llmCostUsd, totals.toolCostUsd, trace, withRunToolTrace(stepResult.agentResult, totals), stepResult.streamedLive,
                            stepResult.responseMetadata);
                }

                // Escalate.
                stepTrace.put("status", "escalated");
                trace.add(stepTrace);
                increment("eddi.llm.cascade.escalations", "reason", "low_confidence");
                recordRecovery(memory, LlmRecoveryLog.ESCALATE, "low_confidence", "low_confidence", i + 1, durationMs);

                if (eventSink != null) {
                    eventSink.onCascadeEscalation(i, i + 1, stepResult.confidence, step.getConfidenceThreshold(), "low_confidence", durationMs);
                }

                LOGGER.debugf("Cascade step %d escalating: confidence=%.2f < threshold=%.2f, model=%s", i, stepResult.confidence,
                        step.getConfidenceThreshold(), modelName);

            } catch (TimeoutException e) {
                ticket.release();
                // The step's tools ran and were charged even though its result is lost —
                // and so did the model rounds its tool loop completed before it was
                // abandoned: the recorder saw each one as it finished.
                totals.toolCostUsd += stepToolCostSince(agentOrchestrator, memory, toolCostBeforeStep);
                Map<String, Object> abandonedUsage = stepExchange.tokenUsage();
                totals.llmCostUsd += stepPrices.cost(abandonedUsage);
                mergeTokenUsage(totals.tokenUsage, abandonedUsage);
                carryCompletedExchange(cascade, totals, carried, stepExchange, stepTrace);
                long durationMs = clock.getAsLong() - stepStart;
                stepTrace.put("status", "timeout");
                stepTrace.put("durationMs", durationMs);
                // The live final step was abandoned after part of its answer reached the
                // client (a provider that forwarded text and then blocked): as for a stream
                // that failed after text, an earlier answer cannot replace it. The sink is
                // fenced as it is asked: a provider that ignores the cancel and sends its
                // first token only now is cut off, so the answer cannot turn true after an
                // earlier step's answer has been chosen.
                boolean textReachedClient = isLastStep && liveSink != null && shownBeforeFence(liveSink, liveAnswer);
                recordFailure(stepTrace, new LlmFailure(FailureClass.TIMEOUT, null, "cascade step timeout"), modelName, memory,
                        isLastStep && (bestSoFar == null || textReachedClient));
                trace.add(stepTrace);
                errors.add(String.format("Step %d (%s): timeout after %dms", i, modelName, durationMs));
                increment("eddi.llm.cascade.escalations", "reason", "timeout");
                increment("eddi.llm.cascade.step.errors", "provider", modelType, "type", "timeout");

                LOGGER.warnf("Cascade step %d timed out after %dms, escalating", i, durationMs);

                if (!isLastStep) {
                    recordRecovery(memory, LlmRecoveryLog.ESCALATE, "timeout", FailureClass.TIMEOUT.name(), i + 1, durationMs);
                }
                if (!isLastStep && eventSink != null) {
                    eventSink.onCascadeEscalation(i, i + 1, 0.0, step.getConfidenceThreshold() != null ? step.getConfidenceThreshold() : 0.0,
                            "timeout", durationMs);
                }

                if (isLastStep) {
                    if (textReachedClient) {
                        LOGGER.warn("The live final cascade step timed out after streaming part of its answer; failing the turn rather "
                                + "than substituting an earlier step's answer the client has not seen");
                        throw failRun(new LifecycleException("Model cascade failed: the final step timed out after part "
                                + "of its answer was streamed. Errors: " + String.join("; ", errors)), totals);
                    }
                    if (bestSoFar != null) {
                        LOGGER.warn("All cascade steps exhausted (last timed out), returning best response");
                        return withRun(bestSoFar, totals, trace);
                    }
                    throw failRun(new LifecycleException("Model cascade failed: all steps exhausted. Errors: " + String.join("; ", errors)), totals);
                }

            } catch (Exception e) {
                // HITL tool pause: the agent-mode step invoked a gated tool. This is
                // not a cascade failure to escalate/aggregate — rethrow immediately so
                // the pause signal reaches LifecycleManager (never demoted to
                // confidence 0 or swallowed into "best so far").
                if (e instanceof ToolApprovalRequiredException tare) {
                    ticket.release();
                    // The steps that ran before this one were priced and their tools
                    // charged, but this run returns no result to carry them: the pause
                    // carries them (the paused step's own segment is already on it).
                    tare.addSpend(totals.tokenUsage, totals.llmCostUsd + totals.toolCostUsd);
                    // Record WHICH step paused (M-L1): the batch is the object already
                    // set on memory, persisted at the end of this turn. Without it the
                    // resume rebuilt the task's base model and an escalated step's
                    // tool loop continued on the cheap model it had escalated away from.
                    if (tare.getBatch() != null) {
                        tare.getBatch().setCascadeStepIndex(i);
                        // Earlier steps' tools ran too; keep them in the trace the resumed
                        // turn reports, ahead of this step's own.
                        if (!totals.toolTrace.isEmpty()) {
                            List<Map<String, Object>> combined = new ArrayList<>(totals.toolTrace);
                            if (tare.getBatch().getTraceSoFar() != null) {
                                combined.addAll(tare.getBatch().getTraceSoFar());
                            }
                            tare.getBatch().setTraceSoFar(combined);
                        }
                    }
                    throw tare;
                }
                if (useAgentMode) {
                    totals.toolCostUsd += stepToolCostSince(agentOrchestrator, memory, toolCostBeforeStep);
                    carryCompletedExchange(cascade, totals, carried, stepExchange, stepTrace);
                }
                // The model rounds the failed step paid for (its tool loop attaches them to
                // the failure). Taken into the run's totals, so the next step's ceiling
                // checks and the run's cost count them; the tool part is ignored, it is
                // already in toolCostUsd above.
                UnrecordedSpend.Spend failedStep = UnrecordedSpend.drain(e);
                // The tools the failed step ran really ran: their trace joins the run's, as
                // an escalated step's does, so a write it made is not lost with the step.
                totals.toolTrace.addAll(UnrecordedToolTrace.drain(e));
                totals.llmCostUsd += failedStep.llmCostUsd();
                mergeTokenUsage(totals.tokenUsage, failedStep.tokenUsage());
                long durationMs = clock.getAsLong() - stepStart;
                // A step stopped because the turn was cancelled is not a model failure:
                // no escalation, no "best so far", no circuit-breaker strike. The text it
                // had streamed is already kept as error detail by its stream policy.
                if (e instanceof LifecycleException.LifecycleInterruptedException || CallCancelledException.isCancellation(e)
                        || (memory != null && memory.isCancelled())) {
                    ticket.release();
                    stepTrace.put("status", "cancelled");
                    stepTrace.put("durationMs", durationMs);
                    trace.add(stepTrace);
                    LOGGER.infof("Cascade step %d stopped: the turn was cancelled; no further step runs", i);
                    throw failRun(new LifecycleException.LifecycleInterruptedException("Model cascade cancelled at step " + i, e), totals);
                }
                LlmFailure failure = LlmFailureClassifier.classify(e);
                var circuitFailure = LlmCircuitBreakers.Failure.of(failure.cls());
                if (circuitFailure != null) {
                    ticket.failure(circuitFailure, failure.reason());
                } else {
                    ticket.release();
                }
                String errorType = failure.isRetryable() ? "retryable_error" : "error";
                String failureDescription = describeFailure(e);
                stepTrace.put("status", errorType);
                stepTrace.put("error", failureDescription);
                stepTrace.put("durationMs", durationMs);
                // The live final step failed after part of its answer reached the client:
                // an earlier step's answer cannot replace it there (an OpenAI-compatible
                // client has already appended those deltas and gets no snapshot), so the
                // turn fails like any stream that broke off after text.
                // The live sink is fenced here too, so nothing of the failed step reaches the
                // client after an earlier answer is chosen.
                boolean fencedAfterText = liveSink != null && shownBeforeFence(liveSink, liveAnswer);
                // With a live answer only what its filter showed counts: the raw text it
                // held back (the rest of a streamTextField's JSON) never reached the client.
                boolean textReachedClient = isLastStep && stepStreamedLive
                        && (liveAnswer != null ? fencedAfterText || liveAnswer.shown() : forwardedText(e) || fencedAfterText);
                recordFailure(stepTrace, failure, modelName, memory, isLastStep && (bestSoFar == null || textReachedClient));
                trace.add(stepTrace);
                errors.add(String.format("Step %d (%s): %s", i, modelName, failureDescription));
                increment("eddi.llm.cascade.escalations", "reason", errorType);
                increment("eddi.llm.cascade.step.errors", "provider", modelType, "type", errorType);

                LOGGER.warnf("Cascade step %d failed (%s): %s, escalating", i, errorType, e.getMessage());

                if (!isLastStep) {
                    recordRecovery(memory, LlmRecoveryLog.ESCALATE, errorType, failure.cls().name(), i + 1, durationMs);
                }
                if (!isLastStep && eventSink != null) {
                    eventSink.onCascadeEscalation(i, i + 1, 0.0, step.getConfidenceThreshold() != null ? step.getConfidenceThreshold() : 0.0,
                            errorType, durationMs);
                }

                if (isLastStep) {
                    if (textReachedClient) {
                        LOGGER.warn("The live final cascade step failed after streaming part of its answer; failing the turn rather "
                                + "than substituting an earlier step's answer the client has not seen");
                        throw failRun(new LifecycleException("Model cascade failed: the final step failed after part of "
                                + "its answer was streamed. Errors: " + String.join("; ", errors), e), totals);
                    }
                    if (bestSoFar != null) {
                        LOGGER.warn("All cascade steps exhausted (last failed), returning best response");
                        // A live last step that failed before sending any text: nothing of it
                        // reached the client. Still marked streamedLive, so LlmTask leaves the
                        // answer to the final snapshot as before.
                        return withRun(bestSoFar, totals, trace, bestSoFar.streamedLive() || stepStreamedLive);
                    }
                    throw failRun(new LifecycleException("Model cascade failed: all steps exhausted. Errors: " + String.join("; ", errors), e),
                            totals);
                }
            }
        }

        // Should be unreachable — last step always accepted or throws.
        return finalizeBest(bestSoFar, totals, trace, errors);
    }

    /**
     * Settles a step's circuit ticket (R8) with how the step's reply turned out. A
     * reply the R5 runner rejected for good counts as invalid output; with no
     * re-ask policy the reply is looked at directly when the task converts it to an
     * object, so a model that never produces valid JSON is seen whatever the
     * {@code responseValidation} settings are. A timed-out or otherwise uncounted
     * step settles nothing.
     */
    private void settleTicket(LlmCircuitBreakers.Ticket ticket, boolean stepTimedOut, FormatRetryRunner.Trigger unusable, String response,
                              boolean convertToObject, Map<String, String> params, LlmConfiguration.Task task) {
        if (ticket == LlmCircuitBreakers.Ticket.DISABLED) {
            return;
        }
        if (stepTimedOut) {
            ticket.release();
        } else if (unusable == FormatRetryRunner.Trigger.INVALID_JSON || unusable == FormatRetryRunner.Trigger.SCHEMA_MISMATCH) {
            ticket.failure(LlmCircuitBreakers.Failure.INVALID_OUTPUT, unusable.label());
        } else if (unusable != null) {
            ticket.release();
        } else {
            var detection = convertToObject
                    ? formatRetryRunner.classifyJsonReply(response, params.get("responseSchema"), task.getNonBlankFields(), task.getId(),
                            RescueOptions.of(task))
                    : null;
            if (detection != null) {
                ticket.failure(LlmCircuitBreakers.Failure.INVALID_OUTPUT, detection.trigger().label() + ": " + detection.reason());
            } else {
                ticket.success();
            }
        }
    }

    /**
     * Hands the next step the tools a timed-out or failed step had completed before
     * it was abandoned, by the same rule the success path applies: the step's
     * exchange replaces the carried one, and since the step started FROM
     * {@code carried}, its exchange is {@code carried} plus what it completed. A
     * step that completed nothing leaves the carried exchange as it was — there is
     * nothing new to hand on, and dropping an exchange the next provider might
     * accept would only invite a replay.
     * <p>
     * The recorder holds complete call/result pairs only, so the next step never
     * receives a call without its result. A tool still executing when the step was
     * cancelled is not in it: its outcome is unknown, and the next step may run it
     * again — the one replay this cannot prevent.
     */
    private static void carryCompletedExchange(ModelCascadeConfig cascade, RunTotals totals, List<ChatMessage> carried,
                                               ToolExchangeRecorder stepExchange, Map<String, Object> stepTrace) {
        if (!cascade.isCarryToolResultsOnEscalation()) {
            return;
        }
        List<ChatMessage> completed = stepExchange.completedExchange();
        if (completed.isEmpty()) {
            return;
        }
        totals.carriedToolExchange.clear();
        totals.carriedToolExchange.addAll(carried);
        totals.carriedToolExchange.addAll(completed);
        // Audit: the step's result is lost, but these tools of it did run.
        stepTrace.put("completedToolMessages", completed.size());
    }

    /**
     * Compute the effective confidence strategy. The {@code structured_output}
     * wrapper cannot be used when the task expects a raw JSON object
     * ({@code convertToObject}) or when running in agent mode (the wrapper cannot
     * be injected around the tool-calling loop). In those cases the strategy is
     * downgraded to {@code judge_model} (if a judge is configured) or
     * {@code heuristic}. A single deploy-time warning is emitted in
     * {@code LlmTask.configure}; runtime logs at debug to avoid per-turn spam.
     */
    private String resolveEffectiveStrategy(String configured, boolean convertToObject, boolean useAgentMode, ModelCascadeConfig cascade) {
        // Normalize an unknown/absent strategy to the default — matches the deploy-time
        // validator warning and the evaluator's own fallback, so streaming/wrapper
        // gating and confidence evaluation stay consistent.
        EvaluationStrategy strategy = EvaluationStrategy.fromConfigOrDefault(configured);
        boolean wrapperUnusable = convertToObject || useAgentMode;
        if (strategy == EvaluationStrategy.STRUCTURED_OUTPUT && wrapperUnusable) {
            // To the judge only when one can be built: a judge without a type yields no
            // judge, which now scores 0.0 and would escalate every turn.
            EvaluationStrategy downgraded = cascade.getJudgeModel() != null && !isBlank(cascade.getJudgeModel().getType())
                    ? EvaluationStrategy.JUDGE_MODEL
                    : EvaluationStrategy.HEURISTIC;
            LOGGER.debugf("structured_output confidence not usable with %s; using '%s'", convertToObject ? "convertToObject" : "agent mode",
                    downgraded.configValue());
            return downgraded.configValue();
        }
        return strategy.configValue();
    }

    /**
     * A cascade step's model type and parameters.
     *
     * @param modelType
     *            the provider type, resolved through global variables
     * @param params
     *            the task's processed parameters with the step's templated
     *            parameters merged over them
     */
    record StepModel(String modelType, Map<String, String> params) {
    }

    /**
     * Resolve one step's model exactly as the cascade does, for the cascade itself
     * and for the HITL resume of a pause raised inside that step — two copies of
     * this would drift, and the resume is the one nobody tests by hand. Refuses a
     * restricted provider an editor's template points; the cascade does that inside
     * its step, so that a refused step escalates.
     */
    StepModel resolveStepModel(CascadeStep step, LlmConfiguration.Task task, Map<String, String> baseParams,
                               Map<String, Object> templateDataObjects, IConversationMemory memory, String what)
            throws ChatModelRegistry.UnsupportedLlmTaskException {
        StepModel stepModel = mergeStepModel(step, task, baseParams, templateDataObjects, memory, what);
        requireNotSteered(step, task, stepModel.modelType());
        return stepModel;
    }

    // On the configured text: the rendered one no longer shows a variable.
    private void requireNotSteered(CascadeStep step, LlmConfiguration.Task task, String modelType)
            throws ChatModelRegistry.UnsupportedLlmTaskException {
        registry.requireNotSteeredByTemplate(modelType, mergeParams(task.getParameters(), step.getParameters(),
                task.getType() != null ? globalVariableResolver.resolveValue(task.getType()) : null, modelType));
    }

    StepModel mergeStepModel(CascadeStep step, LlmConfiguration.Task task, Map<String, String> baseParams,
                             Map<String, Object> templateDataObjects, IConversationMemory memory, String what) {
        // #8: resolve step type through global variables (parity with the standard
        // path).
        String rawType = step.getType() != null ? step.getType() : task.getType();
        String modelType = ProviderTypes.resolve(globalVariableResolver, rawType);
        // #8: template step param values (parity with task params), then merge.
        // Credentials and endpoints are inherited only from a task of the same
        // provider whose endpoint the step does not replace.
        Map<String, String> mergedParams = mergeParams(baseParams, templateParams(step.getParameters(), templateDataObjects, memory, what),
                task.getType() != null ? globalVariableResolver.resolveValue(task.getType()) : null, modelType);
        return new StepModel(modelType, mergedParams);
    }

    /**
     * Whether a step failure is the next provider rejecting the carried tool
     * exchange, which is the only failure the one-time retry without it may answer.
     * All three must hold:
     * <ol>
     * <li>there WAS a carried exchange;</li>
     * <li>the step's FIRST model request failed, so no tool of this attempt ran —
     * the carried exchange is in every request of the step, so a provider that
     * rejects it rejects the first one, and a failure after tools executed must
     * never lead to a retry that could run those side effects again;</li>
     * <li>the failure is a request rejection (HTTP 400/422, langchain4j's
     * {@link InvalidRequestException}) — not an authentication failure, an unknown
     * model, a content filter, a timeout or a transient error, which a retry
     * without the exchange cannot fix and would only mask.</li>
     * </ol>
     */
    static boolean rejectedCarriedExchange(Exception failure, List<ChatMessage> carried) {
        return !carried.isEmpty() && failedBeforeAnyTool(failure) && isTranscriptRejection(failure);
    }

    private static boolean failedBeforeAnyTool(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ToolLoopRunner.FailedBeforeToolsException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static final Set<Integer> TRANSCRIPT_REJECTION_STATUS = Set.of(400, 422);
    private static final Set<Integer> NOT_A_TRANSCRIPT_STATUS = Set.of(401, 403, 404, 408, 429);
    private static final Pattern TRANSCRIPT_REJECTION_MESSAGE = Pattern
            .compile("\\b(400|422)\\b|bad request|invalid[ _]request|unprocessable", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_A_TRANSCRIPT_MESSAGE = Pattern
            .compile("\\b(401|403|404)\\b|unauthori[sz]ed|forbidden|api[ _-]?key|model[ _]not[ _]found|does not exist",
                    Pattern.CASE_INSENSITIVE);

    /**
     * A client-side rejection of the request's content, as opposed to of the caller
     * (credentials), the target (model) or the moment (rate limit, timeout, 5xx).
     * Exclusions are checked over the whole cause chain first, so a wrapped
     * authentication failure is never read as a rejected transcript.
     */
    static boolean isTranscriptRejection(Exception failure) {
        if (failure instanceof TimeoutException || failure instanceof ToolApprovalRequiredException || isRetryableError(failure)) {
            return false;
        }
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof AuthenticationException || current instanceof ModelNotFoundException
                    || current instanceof ContentFilteredException) {
                return false;
            }
            if (current instanceof HttpException http && NOT_A_TRANSCRIPT_STATUS.contains(http.statusCode())) {
                return false;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof InvalidRequestException) {
                return true;
            }
            if (current instanceof HttpException http && TRANSCRIPT_REJECTION_STATUS.contains(http.statusCode())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        // Untyped provider clients only surface the status in the message.
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && NOT_A_TRANSCRIPT_MESSAGE.matcher(message).find()) {
                return false;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && TRANSCRIPT_REJECTION_MESSAGE.matcher(message).find()) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static double conversationToolCost(IAgentOrchestrator orchestrator, IConversationMemory memory) {
        return orchestrator != null && memory != null ? orchestrator.conversationToolCost(memory.getConversationId()) : 0.0;
    }

    /**
     * Tool cost tracked since {@code before}; clamped at 0 (a tracker reset can
     * intervene).
     */
    private static double stepToolCostSince(IAgentOrchestrator orchestrator, IConversationMemory memory, double before) {
        return Math.max(0.0, conversationToolCost(orchestrator, memory) - before);
    }

    /**
     * Dollar cost of one judge call; $0 without judge pricing or reported usage.
     */
    static double judgeCost(JudgeModelConfig judge, Map<String, Object> judgeTokenUsage) {
        if (judge == null) {
            return 0.0;
        }
        return TokenPricing.cost(judge.getInputPricePer1M(), judge.getOutputPricePer1M(), judgeTokenUsage);
    }

    /**
     * Build the judge model from its config, resolving type + templated params.
     *
     * @throws LifecycleException
     *             when the judge's {@code type} reaches a restricted provider only
     *             through {@code ${vars:…}} ({@link ProviderTypes}) and the
     *             heuristic is not set to stand in: a configured judge refused for
     *             that reason would otherwise leave every answer unjudged while the
     *             cascade went on — a judge stored before the refusal existed
     *             included, so an upgrade must not turn it off quietly. The same
     *             holds for a judge {@link RestrictedProviderPointing} refuses
     */
    private ChatModel buildJudgeModel(JudgeModelConfig judgeConfig, HeuristicConfig heuristicConfig, Map<String, Object> templateDataObjects,
                                      IConversationMemory memory)
            throws LifecycleException {
        if (isBlank(judgeConfig.getType())) {
            LOGGER.warn("judge_model configured without a type; no judge, so the answer scores 0.0 unless fallbackWhenJudgeUnavailable");
            return null;
        }
        // Resolved once: the refusal decision and the build below use the same value,
        // so a variable written in between cannot pass the check and then fail the
        // build into a heuristic fallback the author did not opt into.
        ProviderTypes.Resolution judgeType = ProviderTypes.resolveChecked(globalVariableResolver, judgeConfig.getType());
        if (judgeType.refused() && !(heuristicConfig != null && Boolean.TRUE.equals(heuristicConfig.getFallbackWhenJudgeUnavailable()))) {
            throw new LifecycleException("The cascade judge's type '" + sanitize(judgeConfig.getType())
                    + "' reaches a restricted provider only through a global variable and is refused, so no answer could be judged. "
                    + "Write the judge's provider type literally, or set heuristic.fallbackWhenJudgeUnavailable=true.");
        }
        // Outside the try below on purpose: a credential reference conversation data
        // put into a judge parameter must fail the turn, not quietly fall back to the
        // heuristic and hide the attempt.
        Map<String, String> params = templateParams(judgeConfig.getParameters(), templateDataObjects, memory, "Cascade judge");
        try {
            registry.requireNotSteeredByTemplate(judgeType.type(), judgeConfig.getParameters());
            // The type resolved once, above, for the refusal decision and the build alike.
            return registry.getOrCreate(judgeType.type(), params != null ? params : new HashMap<>(), LlmTask.secretAccessOf(memory));
        } catch (SecretResolver.SecretNotGrantedException e) {
            // Loud, like the credential reference above: a judge whose key the agent is
            // not granted is a configuration error, not a reason to judge differently —
            // unless the author opted into the heuristic for an unavailable judge. The
            // judge is not built either way and no secret is read; the opt-in only
            // chooses what scores the answer instead.
            if (heuristicConfig != null && Boolean.TRUE.equals(heuristicConfig.getFallbackWhenJudgeUnavailable())) {
                LOGGER.warnf("Cascade judge not built: %s; scoring with the heuristic (fallbackWhenJudgeUnavailable)", e.getMessage());
                return null;
            }
            throw e;
        } catch (RestrictedProviderPointing.SteerableException e) {
            // As the refused type above: not a quiet loss of the judge.
            if (heuristicConfig != null && Boolean.TRUE.equals(heuristicConfig.getFallbackWhenJudgeUnavailable())) {
                LOGGER.warnf("Cascade judge not built: %s; scoring with the heuristic (fallbackWhenJudgeUnavailable)", e.getMessage());
                return null;
            }
            throw new LifecycleException("The cascade judge was not built, so no answer could be judged: " + e.getMessage()
                    + " Or set heuristic.fallbackWhenJudgeUnavailable=true.", e);
        } catch (Exception e) {
            LOGGER.warnf("Failed to build judge model: %s; no judge, so the answer scores 0.0 unless fallbackWhenJudgeUnavailable", e.getMessage());
            return null;
        }
    }

    /**
     * Backstop for a live-streamed step's future.
     * <p>
     * A live stream must never be cancelled mid-flight, so this bound has to sit
     * <em>above</em> the bound {@link StreamingLegacyChatExecutor} applies to the
     * stream itself — otherwise the future is cancelled while the provider keeps
     * emitting tokens to the SSE client. It is therefore derived from the same
     * resolution the streaming executor uses (which honours both
     * {@code streamingTimeoutSeconds} and the {@code timeout} parameter) plus a
     * margin, rather than assuming the 120s default.
     */
    static long resolveStreamingStepTimeoutMs(LlmConfiguration.Task task) {
        return TimeUnit.SECONDS.toMillis(StreamingLegacyChatExecutor.resolveTimeoutSeconds(task)) + STREAMING_STEP_TIMEOUT_MARGIN_MS;
    }

    /**
     * The step's model with its request {@code timeout} no longer than the step
     * itself.
     * <p>
     * A model configured with {@code timeout: 120000} inside a step with
     * {@code timeoutMs: 25000} used to keep its HTTP request open for up to two
     * minutes after the cascade had given up on it and escalated — the wasted call
     * was billed and held a thread. The clamped value is part of the model cache
     * key, so it is rounded <em>up</em> into coarse buckets (whole seconds up to 10
     * s, 5 s steps above) to keep a deadline that shrinks every turn from minting a
     * model per millisecond; the future's own timeout still fires on time. A
     * timeout already at or below the bucket is left untouched.
     *
     * @return {@code params} itself when no clamp is needed, else a copy
     */
    static Map<String, String> clampModelTimeout(Map<String, String> params, long stepTimeoutMs, Map<String, Object> stepTrace) {
        long clampMs = timeoutBucketMs(stepTimeoutMs);
        String raw = params.get("timeout");
        Long configured = null;
        if (raw != null) {
            try {
                configured = Long.parseLong(raw.trim());
            } catch (NumberFormatException e) {
                // not a plain millisecond count: the registry would drop it; replace it
            }
        }
        if (configured != null && configured > 0 && configured <= clampMs) {
            return params;
        }
        Map<String, String> clamped = new HashMap<>(params);
        clamped.put("timeout", String.valueOf(clampMs));
        if (stepTrace != null) {
            stepTrace.put("modelTimeoutClampedMs", clampMs);
        }
        return clamped;
    }

    /** Rounds a timeout up: whole seconds to 10 s, multiples of 5 s beyond. */
    static long timeoutBucketMs(long ms) {
        long positive = Math.max(1L, ms);
        long unit = positive <= 10_000L ? 1_000L : 5_000L;
        return ((positive + unit - 1) / unit) * unit;
    }

    /**
     * Execute a single cascade step with timeout.
     */
    private StepResult executeStepWithTimeout(ChatModel chatModel, StreamingChatModel streamingModel, StepModel stepModel,
                                              ConversationEventSink eventSink,
                                              List<ChatMessage> messages, String systemMessage, String evaluationStrategy,
                                              LlmConfiguration.Task task, IConversationMemory memory,
                                              IAgentOrchestrator agentOrchestrator, boolean useAgentMode, ChatModel judgeModel,
                                              HeuristicConfig heuristicConfig, JsonResponseFormatPolicy jsonPolicy, long timeoutMs,
                                              ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                                              List<ChatMessage> carriedToolExchange, ToolExchangeRecorder stepExchange,
                                              StepRecovery recovery)
            throws Exception {

        // A cascade step runs on a virtual thread, so the caller binding on the
        // pipeline thread does not reach the tools this step invokes — an apicall
        // tool using ${caller:token} would fail closed for no reason the agent
        // designer could see, and only when a cascade is configured. The
        // OpenTelemetry context is carried for the same reason: without it every
        // model call and tool span of the step became a new root trace instead of a
        // child of the eddi.pipeline.task span (ToolExecutionService does the same).
        // The org binding is carried too (OrgPropagation), so a vault or grant lookup
        // inside the step sees the turn's org rather than failing closed.
        var started = new AtomicBoolean();
        var unwound = new CountDownLatch(1);
        Future<StepResult> future = TIMEOUT_EXECUTOR
                .submit(OrgPropagation
                        .wrap(Context.current().wrap(callerIdentityContext.propagate(RetryObserver.propagate(ExtractionPool.carryUser(() -> {
                            started.set(true);
                            try {
                                if (useAgentMode) {
                                    return executeAgentModeStep(chatModel, messages, systemMessage, evaluationStrategy, task, memory,
                                            agentOrchestrator,
                                            judgeModel,
                                            heuristicConfig, jsonPolicy, effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes,
                                            carriedToolExchange,
                                            stepExchange,
                                            recovery);
                                } else {
                                    return executeLegacyModeStep(chatModel, streamingModel, stepModel, eventSink, messages, systemMessage,
                                            evaluationStrategy,
                                            task,
                                            judgeModel,
                                            heuristicConfig, jsonPolicy, recovery, memory != null ? memory.getTurnDeadline() : null, memory);
                                }
                            } finally {
                                unwound.countDown();
                            }
                        }))))));

        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            awaitCancelledStep(started, unwound);
            increment("eddi.llm.cancelled", "scope", "cascade_step");
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof LifecycleException le) {
                throw le;
            }
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new LifecycleException("Cascade step execution failed", cause instanceof Exception ex ? ex : new RuntimeException(cause));
        }
    }

    /**
     * Runs a model lookup — which can read the vault's grant metadata — for at most
     * {@code budgetMs}; {@code null} means no bound. A lookup that outlasts the
     * budget is cancelled and {@link TimeoutException} is thrown, so the caller
     * starts no provider request on a budget the lookup spent, and one that
     * completes late starts none either.
     */
    private static <T> T lookupWithin(Long budgetMs, Callable<T> lookup) throws Exception {
        if (budgetMs == null) {
            return lookup.call();
        }
        if (budgetMs <= 0) {
            throw new TimeoutException("the cascade's budget was spent before the model lookup");
        }
        Future<T> future = TIMEOUT_EXECUTOR.submit(OrgPropagation.wrap(lookup));
        try {
            return future.get(budgetMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new LifecycleException("Cascade model lookup failed", new RuntimeException(cause));
        }
    }

    /**
     * Waits, at most {@link #CANCELLED_STEP_SETTLE_MS}, for a cancelled step's body
     * to leave. A step cancelled before it started has nothing to settle and never
     * reaches its {@code finally}, so it is not waited for.
     */
    private static void awaitCancelledStep(AtomicBoolean started, CountDownLatch unwound) {
        if (!started.get()) {
            return;
        }
        try {
            if (!unwound.await(CANCELLED_STEP_SETTLE_MS, TimeUnit.MILLISECONDS)) {
                LOGGER.debugf("A timed-out cascade step was still running %dms after its cancel; anything it settles later is not in "
                        + "this step's spend", CANCELLED_STEP_SETTLE_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Execute a step in legacy (non-agent) mode.
     */
    private StepResult executeLegacyModeStep(ChatModel chatModel, StreamingChatModel streamingModel, StepModel stepModel,
                                             ConversationEventSink eventSink,
                                             List<ChatMessage> originalMessages, String systemMessage, String evaluationStrategy,
                                             LlmConfiguration.Task task, ChatModel judgeModel, HeuristicConfig heuristicConfig,
                                             JsonResponseFormatPolicy jsonPolicy, StepRecovery recovery, TurnDeadline turnDeadline,
                                             IConversationMemory memory)
            throws LifecycleException {

        // The structured_output wrapper only applies in legacy mode; it never co-occurs
        // with jsonMode (resolveEffectiveStrategy downgrades it away in that case).
        List<ChatMessage> messages;
        if ("structured_output".equals(evaluationStrategy)) {
            messages = augmentMessagesForStructuredOutput(originalMessages, systemMessage);
        } else {
            messages = new ArrayList<>(originalMessages);
        }

        String responseText;
        Map<String, Object> tokenUsage;
        Map<String, Object> responseMetadata;
        boolean streamedLive = false;
        // The turn's cancel reaches the buffered calls too: no further attempt, and no
        // JSON-format fallback request, once the turn is cancelled.
        BooleanSupplier cancelled = memory != null ? memory::isCancelled : null;
        FormatRetryRunner.Trigger unresolved = null;
        int reasks = 0;
        if (recovery.policy() != null && streamingModel == null) {
            // R5: the model gets to fix its own reply before the cascade moves on.
            FormatRetryRunner.ContextShrinker shrinker = recovery.shrinker() == null ? null : () -> {
                List<ChatMessage> smaller = recovery.shrinker().shrink();
                return smaller != null && "structured_output".equals(evaluationStrategy)
                        ? augmentMessagesForStructuredOutput(smaller, systemMessage)
                        : smaller;
            };
            var outcome = formatRetryRunner.run(recovery.policy(), messages, (msgs, maxTokens) -> {
                var r = legacyChatExecutor.execute(chatModel, msgs, task, jsonPolicy, maxTokens, turnDeadline, cancelled);
                return new FormatRetryRunner.Attempt(r.response() != null ? r.response() : "", r.responseMetadata());
            }, shrinker, recovery.budget(), recovery.gate(), recovery.listener());
            responseText = outcome.attempt().text();
            responseMetadata = outcome.attempt().metadata();
            tokenUsage = extractTokenUsage(responseMetadata);
            unresolved = outcome.unresolved();
            reasks = outcome.reasks();
        } else if (streamingModel != null && eventSink != null) {
            // Stream the always-accepted final step live — tokens emitted via the sink.
            var streamResult = streamingLegacyChatExecutor.executeCapturing(streamingModel, messages, eventSink, task, jsonPolicy, memory,
                    stepModel != null ? stepModel.modelType() : null, stepModel != null ? stepModel.params() : null);
            responseText = streamResult.response() != null ? streamResult.response() : "";
            responseMetadata = streamResult.responseMetadata();
            tokenUsage = extractTokenUsage(responseMetadata);
            streamedLive = true;
        } else {
            var chatResult = legacyChatExecutor.execute(chatModel, messages, task, jsonPolicy, null, turnDeadline, cancelled);
            responseText = chatResult.response() != null ? chatResult.response() : "";
            responseMetadata = chatResult.responseMetadata();
            tokenUsage = extractTokenUsage(responseMetadata);
        }

        var evalResult = ConfidenceEvaluator.evaluate(evaluationStrategy, responseText, judgeModel, heuristicConfig,
                judgeRequest(originalMessages, task));
        return new StepResult(evalResult.response(), evalResult.confidence(), null, tokenUsage, streamedLive, responseMetadata,
                evalResult.judgeTokenUsage(), unresolved, reasks);
    }

    /**
     * What a {@code judge_model} grades a step's answer against: the user's latest
     * request as the step's model saw it, and the cascade's acceptance criterion.
     */
    private static ConfidenceEvaluator.JudgeRequest judgeRequest(List<ChatMessage> messages, LlmConfiguration.Task task) {
        ModelCascadeConfig cascade = task != null ? task.getModelCascade() : null;
        return ConfidenceEvaluator.JudgeRequest.of(messages, cascade != null ? cascade.getAcceptanceCriterion() : null);
    }

    /**
     * Execute a step in agent mode (with tool-calling loop). The structured_output
     * wrapper is never used here — {@code evaluationStrategy} has already been
     * downgraded to judge/heuristic by {@link #resolveEffectiveStrategy}.
     */
    private StepResult executeAgentModeStep(ChatModel chatModel, List<ChatMessage> originalMessages, String systemMessage, String evaluationStrategy,
                                            LlmConfiguration.Task task, IConversationMemory memory, IAgentOrchestrator agentOrchestrator,
                                            ChatModel judgeModel, HeuristicConfig heuristicConfig, JsonResponseFormatPolicy jsonPolicy,
                                            ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                                            List<ChatMessage> carriedToolExchange, ToolExchangeRecorder stepExchange,
                                            StepRecovery recovery)
            throws LifecycleException {

        // Strip only the leading system message (the orchestrator re-adds
        // systemMessage, which the caller composed with the rolling summary); the
        // gap marker and system-role history entries stay, as they do in legacy mode.
        List<ChatMessage> chatMessagesWithoutSystem = ConversationHistoryBuilder.withoutLeadingSystemMessage(originalMessages, systemMessage);
        // H11b: continue from the tools earlier steps already executed. The loop
        // re-sends this transcript, so the model sees every call and its result and
        // has no reason to repeat a side effect — the previous behaviour re-ran the
        // whole tool loop from the conversation alone, once per escalation.
        // The history alone, before the carried exchange joins it: a format re-ask
        // rebuilds the transcript from this plus the loop's complete tool exchange
        // (which already contains the carried part).
        List<ChatMessage> historyOnly = recovery.policy() != null ? List.copyOf(chatMessagesWithoutSystem) : List.of();
        chatMessagesWithoutSystem.addAll(carriedToolExchange);

        var agentResult = agentOrchestrator.executeIfToolsEnabled(chatModel, systemMessage, chatMessagesWithoutSystem, task, memory,
                effectiveToolApprovals, llmTaskIndex, transcriptMaxBytes, jsonPolicy, stepExchange);

        if (agentResult != null) {
            FormatRetryRunner.Trigger unresolved = null;
            int reasks = 0;
            if (recovery.policy() != null) {
                // Only the FINAL model call is re-asked, over a transcript that already
                // holds the tool results: the loop (and so every tool) is never re-run.
                var outcome = reaskToolModeFinalAnswer(chatModel, agentOrchestrator, systemMessage, historyOnly, agentResult, task, memory,
                        jsonPolicy, recovery);
                unresolved = outcome.unresolved();
                reasks = outcome.reasks();
                if (outcome.reasks() > 0) {
                    // Keep the loop's own metadata (tool cost); only the token usage now
                    // includes the re-asks.
                    Map<String, Object> metadata = new LinkedHashMap<>(agentResult.responseMetadata());
                    Object usage = outcome.attempt().metadata() != null ? outcome.attempt().metadata().get("tokenUsage") : null;
                    if (usage != null) {
                        metadata.put("tokenUsage", usage);
                    }
                    agentResult = new AgentOrchestrator.ExecutionResult(outcome.attempt().text(), agentResult.trace(), metadata,
                            agentResult.toolExchange());
                }
            }
            String responseText = agentResult.response();
            Map<String, Object> tokenUsage = extractTokenUsage(agentResult.responseMetadata());
            var evalResult = ConfidenceEvaluator.evaluate(evaluationStrategy, responseText, judgeModel, heuristicConfig,
                    judgeRequest(originalMessages, task));
            return new StepResult(evalResult.response(), evalResult.confidence(), agentResult, tokenUsage, false, agentResult.responseMetadata(),
                    evalResult.judgeTokenUsage(), unresolved, reasks);
        }

        // Agent mode returned null (no tools enabled) — fall back to legacy (no live
        // stream).
        return executeLegacyModeStep(chatModel, null, null, null, originalMessages, systemMessage, evaluationStrategy, task, judgeModel,
                heuristicConfig,
                jsonPolicy, recovery, memory != null ? memory.getTurnDeadline() : null, memory);
    }

    /**
     * The R5 recovery for a finished tool loop: re-asks the model once more over
     * system + history + the loop's tool exchange (+ corrective), through
     * {@link IAgentOrchestrator#reaskFinalAnswer} — a single model call that
     * ignores any tool request in the answer, so no tool ever runs twice.
     */
    private FormatRetryRunner.Outcome reaskToolModeFinalAnswer(ChatModel chatModel, IAgentOrchestrator orchestrator, String systemMessage,
                                                               List<ChatMessage> historyOnly, AgentOrchestrator.ExecutionResult agentResult,
                                                               LlmConfiguration.Task task, IConversationMemory memory,
                                                               JsonResponseFormatPolicy jsonPolicy, StepRecovery recovery)
            throws LifecycleException {
        return formatRetryRunner.resolve(recovery.policy(), new FormatRetryRunner.Attempt(agentResult.response(), agentResult.responseMetadata()),
                toolTranscript(systemMessage, historyOnly, agentResult.toolExchange()),
                (msgs, maxTokens) -> {
                    var reply = orchestrator.reaskFinalAnswer(chatModel, msgs, maxTokens, task, memory, jsonPolicy);
                    if (reply == null) {
                        throw new LifecycleException("The tool loop cannot re-ask its final answer");
                    }
                    return new FormatRetryRunner.Attempt(reply.response() != null ? reply.response() : "", reply.responseMetadata());
                }, recovery.budget(), recovery.gate(), recovery.listener());
    }

    /**
     * The message list a tool-mode re-ask starts from: system, history, tool
     * exchange.
     */
    static List<ChatMessage> toolTranscript(String systemMessage, List<ChatMessage> historyOnly, List<ChatMessage> toolExchange) {
        List<ChatMessage> transcript = new ArrayList<>();
        if (systemMessage != null && !systemMessage.isEmpty()) {
            transcript.add(SystemMessage.from(systemMessage));
        }
        transcript.addAll(historyOnly);
        transcript.addAll(toolExchange);
        return transcript;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractTokenUsage(Map<String, Object> responseMetadata) {
        if (responseMetadata == null) {
            return null;
        }
        Object tu = responseMetadata.get("tokenUsage");
        return tu instanceof Map ? (Map<String, Object>) tu : null;
    }

    /**
     * The tool-execution dollar cost an agent-mode step reported, or 0 for a legacy
     * step (which runs no tools) and for any step whose tools were unpriced.
     * {@link AgentOrchestrator} writes it as {@code toolCostUsd}, measured as its
     * own delta of the conversation's tracked tool cost, so the per-step values
     * partition the run's spend and are safe to sum.
     */
    static double stepToolCost(Map<String, Object> responseMetadata) {
        if (responseMetadata == null) {
            return 0.0;
        }
        return responseMetadata.get("toolCostUsd") instanceof Number n ? n.doubleValue() : 0.0;
    }

    /**
     * Compute the dollar cost of a step from its token usage and configured pricing
     * (step price overrides cascade-level default). Returns 0 when no price is set.
     */
    static double computeCost(CascadeStep step, ModelCascadeConfig cascade, Map<String, Object> tokenUsage) {
        return ModelPrices.ofCascadeStep(step, cascade).cost(tokenUsage);
    }

    private static long asLong(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    /**
     * Augment messages with confidence instruction for structured_output strategy.
     * Appends the instruction to the system message, or adds a new system message
     * if none exists.
     */
    private static List<ChatMessage> augmentMessagesForStructuredOutput(List<ChatMessage> originalMessages, String systemMessage) {

        List<ChatMessage> messages = new ArrayList<>();
        boolean systemFound = false;

        for (ChatMessage msg : originalMessages) {
            if (msg instanceof SystemMessage sm && !systemFound) {
                messages.add(SystemMessage.from(sm.text() + ConfidenceEvaluator.buildConfidenceInstruction()));
                systemFound = true;
            } else {
                messages.add(msg);
            }
        }

        if (!systemFound && systemMessage != null) {
            messages.add(0, SystemMessage.from(systemMessage + ConfidenceEvaluator.buildConfidenceInstruction()));
        }

        return messages;
    }

    /**
     * Merge step parameters with task-level base params. Step params win.
     */
    static Map<String, String> mergeParams(Map<String, String> baseParams, Map<String, String> stepParams) {
        return mergeParams(baseParams, stepParams, null, null);
    }

    /**
     * Merge step parameters over the task's. When the step runs on a different
     * provider type than the task, only the task's vendor-neutral parameters are
     * inherited — an allow-list, {@link CascadeCredentialPolicy#mayCrossProviders};
     * credentials, endpoints, headers and every account-bound or vendor-specific
     * key stay behind: a secret restricted to one vendor's host must not be
     * released to another vendor's. The step then has to bring its own
     * ({@link CascadeConfigValidator} refuses it otherwise). A step of the task's
     * type that sets its own endpoint ({@code baseUrl}, {@code endpoint}, …) to a
     * value other than the task's is treated the same way
     * ({@link CascadeCredentialPolicy#inheritsEverything}): the type does not say
     * where an {@code openai-compatible} or {@code azure-openai} request goes, the
     * endpoint does. That applies to the two-argument form too.
     *
     * @param taskType
     *            the task's provider type; null together with a null
     *            {@code stepType} means "same provider"
     * @param stepType
     *            the step's provider type; null or blank means the task's
     */
    static Map<String, String> mergeParams(Map<String, String> baseParams, Map<String, String> stepParams, String taskType, String stepType) {
        Map<String, String> merged = new HashMap<>();
        if (baseParams != null) {
            boolean inherit = CascadeCredentialPolicy.inheritsEverything(taskType, baseParams, stepType, stepParams);
            baseParams.forEach((key, value) -> {
                if (inherit || CascadeCredentialPolicy.mayCrossProviders(key)) {
                    merged.put(key, value);
                }
            });
        }
        if (stepParams != null) {
            merged.putAll(stepParams);
        }
        return merged;
    }

    /**
     * Run the template engine over parameter values (parity with task params).
     * Credential keys are skipped; template failures fall back to the raw value.
     * <p>
     * The result is resolved against the vault by {@code ChatModelRegistry}, so it
     * goes through the same guard as the task parameters: a credential reference
     * conversation data put into a step or judge parameter is refused
     * ({@link ConfigReferenceGuard#requireConfiguredParameters}).
     *
     * @throws IllegalArgumentException
     *             when a rendered parameter carries a reference its template does
     *             not
     */
    private Map<String, String> templateParams(Map<String, String> params, Map<String, Object> templateDataObjects, IConversationMemory memory,
                                               String what) {
        if (params == null || params.isEmpty() || templatingEngine == null || templateDataObjects == null) {
            return params;
        }
        Map<String, String> result = new HashMap<>(params);
        result.replaceAll((key, value) -> {
            if (isBlank(value) || TEMPLATE_SKIP_PARAMS.contains(key)) {
                return value;
            }
            try {
                return templatingEngine.processTemplate(value, templateDataObjects);
            } catch (ITemplatingEngine.TemplateEngineException e) {
                LOGGER.errorf(e, "Template processing failed for cascade step parameter '%s': %s", key, e.getLocalizedMessage());
                return value;
            }
        });
        Map<String, Property> conversationProperties = memory != null && memory.getConversationProperties() != null
                ? memory.getConversationProperties()
                : Map.of();
        ConfigReferenceGuard.requireConfiguredParameters(params, result, LlmTask.PROMPT_PARAMS, what, templateDataObjects, conversationProperties);
        return result;
    }

    /**
     * Resolve the specific model name from provider-specific parameter keys. Falls
     * back to the preset default model for a named OpenAI-compatible provider, and
     * to the provider type otherwise, when no explicit model key is present.
     */
    private static String resolveModelName(Map<String, String> params, String fallbackType) {
        for (String key : List.of("modelName", "model", "modelId", "deploymentName")) {
            String v = params.get(key);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        // A named OpenAI-compatible provider's builder falls back to its preset's
        // default model; report that one rather than the bare provider type.
        return OpenAiCompatibleProviders.find(fallbackType).map(OpenAiCompatibleProvider::defaultModel).orElse(fallbackType);
    }

    /**
     * The model name with its ${vars:...} references resolved — what the registry
     * builds the model with — so the trace, the audit and the circuit key carry the
     * real model instead of the template. An unresolvable reference leaves the raw
     * text.
     */
    private String resolveVariables(String name) {
        if (globalVariableResolver == null || !GlobalVariableResolver.containsReference(name)) {
            return name;
        }
        try {
            String resolved = globalVariableResolver.resolveValue(name);
            return resolved != null ? resolved : name;
        } catch (RuntimeException e) {
            return name;
        }
    }

    /**
     * Describe a step failure so it can actually be diagnosed.
     * <p>
     * The retry wrapper reports a generic "… failed after N attempts", which reads
     * identically for a rate limit, an auth failure and a network outage — the
     * provider's own message survives only on the cause chain. Both the audit trace
     * and the aggregated cascade error use this, so append the root cause whenever
     * it says something the wrapper message does not.
     */
    private static String describeFailure(Throwable e) {
        String message = e.getMessage();
        Throwable root = e;
        // Bounded walk — a self-referential or cyclic cause chain must not hang the
        // error path that exists to report a failure.
        for (int depth = 0; depth < 10 && root.getCause() != null && root.getCause() != root; depth++) {
            root = root.getCause();
        }
        String rootMessage = root.getMessage();
        if (rootMessage != null && !rootMessage.equals(message)) {
            return message == null ? rootMessage : message + " (cause: " + rootMessage + ")";
        }
        return message;
    }

    /** Rebuild the best-so-far result with the final aggregate run cost + trace. */
    private static CascadeResult withRun(CascadeResult best, RunTotals totals, List<Map<String, Object>> trace) {
        return withRun(best, totals, trace, best.streamedLive());
    }

    private static CascadeResult withRun(CascadeResult best, RunTotals totals, List<Map<String, Object>> trace, boolean streamedLive) {
        return new CascadeResult(best.response(), best.confidence(), best.stepUsed(), best.modelType(), best.modelName(),
                runTotal(totals.tokenUsage), totals.llmCostUsd, totals.toolCostUsd, trace, withRunToolTrace(best.agentResult(), totals),
                streamedLive, best.responseMetadata());
    }

    /**
     * The returned agent result, carrying the tool trace of every attempted step
     * rather than only its own (see {@link RunTotals#toolTrace}). Null stays null
     * (legacy mode).
     */
    private static AgentOrchestrator.ExecutionResult withRunToolTrace(AgentOrchestrator.ExecutionResult agentResult, RunTotals totals) {
        if (agentResult == null || totals.toolTrace.equals(agentResult.trace())) {
            return agentResult;
        }
        return new AgentOrchestrator.ExecutionResult(agentResult.response(), new ArrayList<>(totals.toolTrace), agentResult.responseMetadata(),
                agentResult.toolExchange());
    }

    /**
     * Accumulate one step's token usage into the run total. Each of the three
     * counts is added null-safely and only when the step actually reported it (or
     * the total already carries it), so a provider that omits {@code totalTokens}
     * never zeroes what earlier steps contributed.
     */
    static void mergeTokenUsage(Map<String, Object> runTokenUsage, Map<String, Object> stepTokenUsage) {
        if (stepTokenUsage == null || stepTokenUsage.isEmpty()) {
            return;
        }
        UsageMaps.merge(runTokenUsage, stepTokenUsage, AgentOrchestrator.TOKEN_USAGE_FIELDS);
    }

    /**
     * Null when no attempted step reported any token usage, the total otherwise.
     */
    private static Map<String, Object> runTotal(Map<String, Object> runTokenUsage) {
        return runTokenUsage.isEmpty() ? null : runTokenUsage;
    }

    private static CascadeResult finalizeBest(CascadeResult bestSoFar, RunTotals totals, List<Map<String, Object>> trace, List<String> errors)
            throws LifecycleException {
        if (bestSoFar != null) {
            return withRun(bestSoFar, totals, trace);
        }
        // Every step tried so far failed, but they were paid for: a run ceiling
        // (duration, deadline, maxCostPerRun) reached after them must not lose that.
        throw failRun(new LifecycleException("Model cascade failed: no steps produced a result. Errors: " + String.join("; ", errors)), totals);
    }

    /**
     * The failure a run ends with, carrying what the run spent
     * ({@link UnrecordedSpend}) and the tool calls its steps made
     * ({@link UnrecordedToolTrace}): nothing returns them otherwise.
     */
    private static <T extends Throwable> T failRun(T failure, RunTotals totals) {
        return UnrecordedToolTrace.attach(UnrecordedSpend.attach(failure, totals.tokenUsage, totals.llmCostUsd, totals.toolCostUsd),
                totals.toolTrace);
    }

    private void recordStepMetrics(String modelType, long durationMs, double confidence, Map<String, Object> tokenUsage, double stepCost) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.timer("eddi.llm.cascade.step.latency", "provider", modelType).record(Duration.ofMillis(durationMs));
        meterRegistry.summary("eddi.llm.cascade.confidence").record(confidence);
        if (tokenUsage != null) {
            meterRegistry.counter("eddi.llm.cascade.tokens", "provider", modelType).increment(asLong(tokenUsage.get("totalTokens")));
        }
        if (stepCost > 0) {
            meterRegistry.counter("eddi.llm.cascade.cost", "provider", modelType).increment(stepCost);
        }
    }

    /**
     * Fences the live step's sink and reports whether text of the step reached the
     * client. With a {@link LiveAnswerStream} the observed sink sits in front of
     * its filter and sees the raw tokens, so what counts is what the filter showed
     * — and the filter is fenced too: a raw token admitted before the sink's fence
     * may still be on its way to it, and must not show text after an earlier answer
     * was chosen. Neither fence waits on the client.
     */
    private static boolean shownBeforeFence(TextObservingEventSink liveSink, LiveAnswerStream liveAnswer) {
        boolean forwarded = liveSink.fence();
        return liveAnswer != null ? liveAnswer.fence() : forwarded;
    }

    /**
     * Whether a live-streamed accepted step may still give way to an earlier step's
     * better answer ({@code returnBestAcrossSteps}): only when its preview can be
     * withdrawn — a {@link LiveAnswerStream} on a client that takes text back. What
     * it showed is retracted; the earlier answer is then shown in its place, once.
     */
    private static boolean withdrawLivePreview(LiveAnswerStream liveAnswer) {
        if (liveAnswer == null || !liveAnswer.live()) {
            return false;
        }
        if (liveAnswer.shown()) {
            return liveAnswer.retract(LiveAnswerStream.RETRACT_REPLACED, "best_across_steps");
        }
        return true;
    }

    /**
     * Records why a step failed: the failure class and (when the provider gave one)
     * its retry delay go into the step's trace entry as additive fields, and the
     * class is counted as {@code eddi.llm.failure{class,model}}. The trace's
     * existing {@code status}/{@code error} fields are unchanged.
     */
    /**
     * Whether a streamed step's failure came after some of its text was forwarded
     * to the client (the bridge reports that as a
     * {@link ToolLoopStreamingChatModel.PartiallyStreamedRoundException}).
     */
    static boolean forwardedText(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof ToolLoopStreamingChatModel.PartiallyStreamedRoundException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private void recordFailure(Map<String, Object> stepTrace, LlmFailure failure, String modelName, IConversationMemory memory,
                               boolean endsCascade) {
        // Agent Health: escalated (or an earlier answer served) is recovered by the
        // cascade; a failure that ends it is settled by the task (fallback or none).
        LlmFailureRecords.record(memory != null ? memory.getCurrentStep() : null, failure.cls(), modelName,
                endsCascade ? LlmFailureRecords.PENDING : HealthFailure.CASCADE);
        stepTrace.put("failureClass", failure.cls().name());
        if (failure.retryAfterMs() != null) {
            stepTrace.put("retryAfterMs", failure.retryAfterMs());
        }
        increment("eddi.llm.failure", "class", failure.cls().name(), "model", isBlank(modelName) ? "unknown" : modelName);
    }

    /**
     * One recovery action of the cascade:
     * {@code eddi.llm.recovery{action,outcome,trigger}} and the single structured
     * INFO line (R11).
     */
    private void recordRecovery(IConversationMemory memory, String action, String outcome, String failureClass, int attempt, long durationMs) {
        increment("eddi.llm.recovery", "action", action, "outcome", outcome, "trigger", failureClass);
        LlmRecoveryLog.log(memory.getConversationId(), memory.getAgentId(), failureClass, action, outcome, attempt, durationMs);
    }

    private void increment(String metric, String... tags) {
        if (meterRegistry != null) {
            meterRegistry.counter(metric, tags).increment();
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * Check if an error is retryable (transient network / throttling errors).
     *
     * <p>
     * Delegates to {@link RetryConfiguration#isRetryableError} instead of keeping a
     * second copy. The two had drifted: this one matched bare
     * {@code 429}/{@code 50x} in a message but ignored
     * {@code WebApplicationException} status codes, while the other did the
     * opposite — and neither knew langchain4j's typed {@code RetriableException} /
     * {@code NonRetriableException}, which is what {@code chatModel.chat()}
     * actually throws. The same provider failure was therefore retried on one path
     * and not the other, decided by the wording of a message.
     * </p>
     */
    private static boolean isRetryableError(Exception e) {
        return RetryConfiguration.isRetryableError(e);
    }

    /**
     * Internal result of a single cascade step execution.
     */
    private record StepResult(String response, double confidence, AgentOrchestrator.ExecutionResult agentResult, Map<String, Object> tokenUsage,
            boolean streamedLive, Map<String, Object> responseMetadata, Map<String, Object> judgeTokenUsage,
            FormatRetryRunner.Trigger unresolved, int reasks) {
    }
}
