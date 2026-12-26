/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.lifecycle.internal;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.shared.LlmFailure;
import ai.labs.eddi.configs.shared.LlmFailureClassifier;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalFailedException;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.IAnswerEditingTask;
import ai.labs.eddi.engine.lifecycle.IAnswerRevisingTask;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.ToolTraceRedaction;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationStopException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionRequest;
import ai.labs.eddi.engine.lifecycle.model.ReviewerEditRequest;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.ConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ExecutingChain;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.utils.JsonStringField;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.Counter;
import java.time.Duration;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;

import org.jboss.logging.Logger;
import java.net.UnknownHostException;
import java.net.SocketTimeoutException;
import java.net.ConnectException;
import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static ai.labs.eddi.engine.memory.MemoryKeys.TASK_ERRORS;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_CASCADE_MODEL;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_COMPILED_PROMPT;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_CONFIDENCE;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_GUARDRAIL_PREFIX;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_COST;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_MODEL_NAME;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_MODEL_RESPONSE;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_PRICING;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_TOKEN_USAGE;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_TOOL_CALLS;
import static ai.labs.eddi.engine.memory.MemoryKeys.HITL_PLAN_HASH;
import static ai.labs.eddi.engine.memory.MemoryKeys.LANGCHAIN_TRACE_PREFIX;
import static ai.labs.eddi.engine.memory.MemoryKeys.TASK_TYPE_LANGCHAIN;
import static ai.labs.eddi.utils.LifecycleUtilities.createComponentKey;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * Executes the Lifecycle Workflow - EDDI's core processing engine.
 *
 * <p>
 * The LifecycleManager is responsible for executing an agent's configured
 * sequence of {@link ILifecycleTask} components, passing conversation state
 * through each task in order.
 * </p>
 *
 * <h2>Lifecycle Workflow Concept</h2>
 * <p>
 * Instead of hard-coded Agent logic, EDDI processes conversations through a
 * configurable workflow of tasks:
 * </p>
 *
 * <pre>
 * User Input → Parser → Behavior Rules → API Calls → LLM → Output Generation
 * </pre>
 *
 * <p>
 * Each task transforms the {@link IConversationMemory} object, building up the
 * conversation state step by step.
 * </p>
 *
 * <h2>Key Features</h2>
 * <ul>
 * <li><strong>Sequential Execution</strong>: Tasks execute in order, each
 * building on previous results</li>
 * <li><strong>Stateless Design</strong>: Tasks don't maintain state; all state
 * is in the memory object</li>
 * <li><strong>Interruptible</strong>: Workflow can stop early if
 * STOP_CONVERSATION action is triggered</li>
 * <li><strong>Selective Execution</strong>: Can execute only a subset of tasks
 * starting from a specific type</li>
 * <li><strong>Component-Based</strong>: Each task has an associated component
 * (config/resource) loaded from the workflow</li>
 * </ul>
 *
 * <h2>Example Flow</h2>
 *
 * <pre>{@code
 * // 1. User sends message
 * memory.getCurrentStep().storeData("input", "What's the weather?");
 *
 * // 2. Parser task extracts entities
 * memory.getCurrentStep().storeData("expressions", ["question(what)", "entity(weather)"]);
 *
 * // 3. Behavior rules evaluate conditions and trigger actions
 * memory.getCurrentStep().storeData("actions", ["httpcall(weather-api)"]);
 *
 * // 4. HTTP Calls task executes API call
 * memory.getCurrentStep().storeData("weatherData", {temp: 75, condition: "sunny"});
 *
 * // 5. Output task generates response
 * memory.getCurrentStep().storeData("output", ["The weather is sunny with 75°F"]);
 * }</pre>
 *
 * @author ginccc
 * @see ILifecycleTask
 * @see IConversationMemory
 * @see ai.labs.eddi.engine.runtime.IConversationCoordinator
 */
public class LifecycleManager implements ILifecycleManager {

    private static final Logger LOGGER = Logger.getLogger(LifecycleManager.class);

    /** Stateless over a static thread-local: the context CDI injects elsewhere. */
    private static final ResolutionPrincipalContext PRINCIPALS = new ResolutionPrincipalContext();

    /** Maximum length for error digest message shown to the LLM. */
    private static final int MAX_ERROR_DIGEST_LENGTH = 200;
    private static final Pattern FQCN_EXCEPTION = Pattern
            .compile("(?:[a-z][a-z0-9_]*\\.)+[A-Z][A-Za-z0-9_$]*(?:Exception|Error)\\s*:?\\s*");
    private static final Pattern JSON_MESSAGE = Pattern.compile("\"message\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){1,300})\"");
    private static final Pattern JSON_ERROR_STRING = Pattern.compile("\"error\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){1,300})\"");

    /**
     * Replaces an embedded JSON error body with the text of its {@code message} (or
     * string {@code error}) field — {@code {"type":"error","error":{"type":
     * "invalid_request_error","message":"..."},"request_id":"..."}} becomes just
     * the message. A body without one is dropped rather than passed through.
     */
    static String replaceJsonErrorBody(String msg) {
        int start = msg.indexOf('{');
        int end = msg.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return msg;
        }
        String body = msg.substring(start, end + 1);
        // message first: {"error":"invalid_request_error","message":"Unsupported
        // model"}
        // carries the actionable text in message, the category in error.
        var message = JSON_MESSAGE.matcher(body);
        var error = JSON_ERROR_STRING.matcher(body);
        String replacement = message.find() ? message.group(1) : error.find() ? error.group(1) : "(details omitted)";
        return (msg.substring(0, start) + replacement + msg.substring(end + 1)).trim();
    }

    // Cached Micrometer meters keyed by "taskId|taskType" to avoid per-invocation
    // builder allocation on the hot path.
    private static final ConcurrentHashMap<String, Timer> TASK_TIMERS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Counter> TASK_ERROR_COUNTERS = new ConcurrentHashMap<>();

    /**
     * The ordered list of lifecycle tasks to execute. Tasks are added during Agent
     * initialization based on workflow configuration.
     */
    private final List<ILifecycleTask> lifecycleTasks;

    /**
     * Cache of task-specific components (configurations, resources, etc.).
     * Components are loaded once and reused across executions for performance.
     */
    private final IComponentCache componentCache;

    /**
     * Identifier of the workflow this lifecycle manager belongs to. Used for
     * component cache lookups.
     */
    private final IResourceStore.IResourceId workflowId;

    /**
     * The credentials handed to model clients, scrubbed by value from the
     * task-error digest. Set by the workflow builder; null in tests built with
     * {@code new}.
     */
    private ResolvedCredentials resolvedCredentials;

    /** See {@link #resolvedCredentials}. */
    public void useResolvedCredentials(ResolvedCredentials resolvedCredentials) {
        this.resolvedCredentials = resolvedCredentials;
    }

    /**
     * The by-value scrubber for a text describing {@code failure}: the recorded
     * credentials, plus those the failing client pinned to it.
     */
    private UnaryOperator<String> scrubberFor(Throwable failure) {
        return text -> ResolvedCredentials.scrubFailure(resolvedCredentials, failure, text);
    }

    public LifecycleManager(IComponentCache componentCache, IResourceStore.IResourceId workflowId) {
        this.componentCache = componentCache;
        this.workflowId = workflowId;

        lifecycleTasks = new LinkedList<>();
    }

    /**
     * Executes the lifecycle workflow, transforming the conversation memory.
     *
     * <p>
     * This method iterates through the configured lifecycle tasks, executing each
     * one in sequence. Each task reads from and writes to the conversation memory,
     * building up the conversation state progressively.
     * </p>
     *
     * <h3>Execution Flow</h3>
     * <ol>
     * <li>Determine which tasks to execute (all or filtered by type)</li>
     * <li>For each task:
     * <ul>
     * <li>Check if thread has been interrupted (allows graceful shutdown)</li>
     * <li>Retrieve task's component from cache</li>
     * <li>Execute task with memory and component</li>
     * <li>Check if STOP_CONVERSATION action was triggered</li>
     * </ul>
     * </li>
     * <li>If STOP_CONVERSATION action found, throw ConversationStopException</li>
     * </ol>
     *
     * <h3>Selective Execution</h3>
     * <p>
     * If {@code lifecycleTaskTypes} is provided, only tasks starting from the first
     * matching type will be executed. This allows partial workflow execution,
     * useful for debugging or specialized processing.
     * </p>
     *
     * <h3>Example</h3>
     *
     * <pre>{@code
     * // Execute full workflow
     * lifecycleManager.executeLifecycle(memory, null);
     *
     * // Execute only from behavior rules onward
     * lifecycleManager.executeLifecycle(memory, List.of("behavior_rules"));
     * }</pre>
     *
     * @param conversationMemory
     *            the conversation state to transform
     * @param lifecycleTaskTypes
     *            optional filter to execute only specific task types
     * @throws LifecycleException
     *             if any task execution fails
     * @throws ConversationStopException
     *             if STOP_CONVERSATION action is triggered, or the conversation was
     *             cancelled
     * @throws ConversationPauseException
     *             if a task pauses the conversation (PAUSE_CONVERSATION action or a
     *             gated tool call)
     */
    @SuppressWarnings("null") // Objects.requireNonNullElse guarantees non-null but Eclipse JDT doesn't track
                              // it
    public void executeLifecycle(final IConversationMemory conversationMemory, List<String> lifecycleTaskTypes)
            throws LifecycleException, ConversationStopException, ConversationPauseException {

        checkNotNull(conversationMemory, "conversationMemory");

        if (isNullOrEmpty(lifecycleTaskTypes)) {
            // Execute all tasks — loop index is already absolute (offset 0).
            executeTaskRange(conversationMemory, this.lifecycleTasks, 0, 0);
        } else {
            // Selective execution: run the suffix of the pipeline starting at the
            // first task whose type matches. A SUBLIST is passed, so the loop index
            // inside executeTaskRange is sublist-relative; the absolute offset is
            // threaded through so every index-keyed lookup there (component cache,
            // telemetry, audit, HITL bookmark) still resolves against the FULL task
            // list.
            int startAbsolute = getLifecycleStartIndex(lifecycleTaskTypes);
            if (startAbsolute < 0) {
                return; // no task matches the requested types — nothing to execute
            }
            List<ILifecycleTask> tasks = this.lifecycleTasks.subList(startAbsolute, this.lifecycleTasks.size());
            executeTaskRange(conversationMemory, tasks, 0, startAbsolute);
        }
    }

    /**
     * Reruns a failed turn from the task that failed. Starts at
     * {@code failedTaskIndex} when the task there is still of
     * {@code failedTaskType}: the tasks before it ran in the failed turn and keep
     * their results, whatever {@code lifecycleTaskTypes} would have selected. When
     * the task at that index is of another type (the workflow changed since the
     * failure), the failure position means nothing here and only
     * {@code lifecycleTaskTypes} decides, as for any rerun.
     */
    @Override
    public void rerunFromFailedTask(IConversationMemory conversationMemory, int failedTaskIndex, String failedTaskType,
                                    List<String> lifecycleTaskTypes)
            throws LifecycleException, ConversationStopException, ConversationPauseException {
        checkNotNull(conversationMemory, "conversationMemory");
        int start = isNullOrEmpty(lifecycleTaskTypes) ? -1 : getLifecycleStartIndex(lifecycleTaskTypes);
        boolean located = failedTaskIndex >= 0 && failedTaskIndex < this.lifecycleTasks.size()
                && Objects.equals(this.lifecycleTasks.get(failedTaskIndex).getType(), failedTaskType);
        if (located) {
            start = failedTaskIndex;
        }
        if (start < 0) {
            return;
        }
        executeTaskRange(conversationMemory, this.lifecycleTasks.subList(start, this.lifecycleTasks.size()), 0, start);
    }

    /**
     * Resume lifecycle execution from an absolute task index. Used by the HITL
     * framework to continue the pipeline from where it was paused.
     */
    @Override
    public void executeLifecycleFromIndex(IConversationMemory conversationMemory, int startFromAbsoluteIndex)
            throws LifecycleException, ConversationStopException, ConversationPauseException {

        checkNotNull(conversationMemory, "conversationMemory");
        // The index comes from a persisted HITL bookmark — validate it before use.
        // A negative index is a corrupt bookmark; an index STRICTLY past the end
        // means the workflow was redeployed with fewer tasks (a bookmark of exactly
        // size() is valid: it means "pause was on the last task", zero remaining).
        if (startFromAbsoluteIndex < 0) {
            throw new LifecycleException("HITL resume index cannot be negative: " + startFromAbsoluteIndex);
        }
        if (startFromAbsoluteIndex > this.lifecycleTasks.size()) {
            LOGGER.warnf("HITL resume index %d exceeds task count %d (workflow may have been redeployed) — "
                    + "skipping remaining tasks of this workflow", startFromAbsoluteIndex, this.lifecycleTasks.size());
            return;
        }
        executeTaskRange(conversationMemory, this.lifecycleTasks, startFromAbsoluteIndex, 0);
    }

    /**
     * Has the task at {@code absoluteIndex} revise the answer it gave before a RULE
     * pause ({@code hitlConfig.onRejection: REVISE}). Not a pipeline run: only that
     * task's revision, recorded in the audit ledger like a task execution. The
     * caller continues the pipeline from {@code absoluteIndex + 1} when it returns
     * {@code true}.
     *
     * @return whether a revision was stored; {@code false} also when the task at
     *         that index cannot revise (the workflow changed since the pause)
     */
    @Override
    public boolean reviseAnswerAt(IConversationMemory conversationMemory, int absoluteIndex, HitlRevisionRequest request)
            throws LifecycleException, ConversationPauseException {
        checkNotNull(conversationMemory, "conversationMemory");
        // A revision runs the task again — an LLM task with its tools — so it releases
        // from this workflow's chain exactly as a pipeline run does.
        ExecutingChain previous = CallerIdentityContext.bindExecutingChain(executingChainOf(conversationMemory));
        try {
            return reviseAnswerAtInChain(conversationMemory, absoluteIndex, request);
        } finally {
            CallerIdentityContext.bindExecutingChain(previous);
        }
    }

    private boolean reviseAnswerAtInChain(IConversationMemory conversationMemory, int absoluteIndex, HitlRevisionRequest request)
            throws LifecycleException, ConversationPauseException {
        if (request == null || absoluteIndex < 0 || absoluteIndex >= this.lifecycleTasks.size()) {
            return false;
        }
        ILifecycleTask task = this.lifecycleTasks.get(absoluteIndex);
        if (!(task instanceof IAnswerRevisingTask reviser) || task.getId() == null) {
            return false;
        }
        var components = componentCache.getComponentMap(task.getId().name());
        var component = components.getOrDefault(createComponentKey(workflowId.getId(), workflowId.getVersion(), absoluteIndex), null);
        var eventSink = conversationMemory.getEventSink();
        if (eventSink != null) {
            eventSink.onTaskStart(task.getId(), task.getType(), absoluteIndex);
        }
        long start = System.nanoTime();
        boolean revised;
        // A revision calls the model and its tools again: under the same principal as
        // the task's own run.
        ResolutionPrincipal turnPrincipal = enterDiscussion(conversationMemory);
        try {
            revised = reviser.reviseAnswer(conversationMemory, component, request);
        } catch (ToolApprovalRequiredException tare) {
            // A later task of the same configuration hit a gated tool call: the same
            // tool pause as in a pipeline run (see executeTaskRange).
            throw new ConversationPauseException(workflowId.getId(), absoluteIndex, tare.getPauseReason(),
                    ConversationPauseException.PauseOrigin.TOOL_CALL);
        } finally {
            leaveDiscussion(turnPrincipal);
        }
        long durationMs = (System.nanoTime() - start) / 1_000_000;
        if (!revised) {
            return false;
        }
        stampRevisionCandidate(conversationMemory, absoluteIndex);
        Map<String, Object> summary = buildTaskSummary(conversationMemory, task);
        if (eventSink != null) {
            eventSink.onTaskComplete(task.getId(), task.getType(), durationMs, summary);
        }
        var auditCollector = conversationMemory.getAuditCollector();
        if (auditCollector != null) {
            auditCollector.collect(buildAuditEntry(conversationMemory, task, absoluteIndex, durationMs, summary));
        }
        return true;
    }

    /**
     * Has the task at {@code absoluteIndex} replace its answer with an approver's
     * edit ({@code hitlConfig.review.allowAnswerEdits}). Not a pipeline run:
     * nothing executes again.
     */
    @Override
    public ReviewerEditRequest.Outcome replaceAnswerAt(IConversationMemory conversationMemory, int absoluteIndex, ReviewerEditRequest request)
            throws LifecycleException {
        checkNotNull(conversationMemory, "conversationMemory");
        if (request == null || absoluteIndex < 0 || absoluteIndex >= this.lifecycleTasks.size()) {
            return ReviewerEditRequest.Outcome.refused("CONFIG_DRIFT", null);
        }
        ILifecycleTask task = this.lifecycleTasks.get(absoluteIndex);
        if (!(task instanceof IAnswerEditingTask editor) || task.getId() == null) {
            return ReviewerEditRequest.Outcome.refused("CONFIG_DRIFT", null);
        }
        var components = componentCache.getComponentMap(task.getId().name());
        var component = components.getOrDefault(createComponentKey(workflowId.getId(), workflowId.getVersion(), absoluteIndex), null);
        ResolutionPrincipal turnPrincipal = enterDiscussion(conversationMemory);
        try {
            return editor.replaceAnswer(conversationMemory, component, request);
        } finally {
            leaveDiscussion(turnPrincipal);
        }
    }

    /**
     * Binds, for the work of one task, a principal that names the group discussion
     * this turn answers into ({@link DiscussionAudience}) and whether the turn
     * recorded it as read by other people. Whatever the task calls then knows it: a
     * user's own linked account is not handed to such a turn
     * ({@code ConnectionResolver}), and the discussion is asked again when the
     * credential is about to be released, for a person who joined meanwhile. Every
     * way a task's work runs goes through here: its execution, a revision of its
     * answer, a reviewer's edit.
     *
     * @return the turn's own principal to restore with {@link #leaveDiscussion}, or
     *         {@code null} when nothing was rebound (no principal, or no
     *         discussion)
     */
    private static ResolutionPrincipal enterDiscussion(IConversationMemory conversationMemory) {
        ResolutionPrincipal turnPrincipal = PRINCIPALS.current();
        String discussionId = DiscussionAudience.idOf(conversationMemory);
        boolean shared = Boolean.TRUE.equals(DiscussionAudience.markedShared(conversationMemory));
        if (turnPrincipal == null || (discussionId == null && !shared)) {
            return null;
        }
        PRINCIPALS.bind(turnPrincipal.inDiscussion(discussionId, shared));
        return turnPrincipal;
    }

    private static void leaveDiscussion(ResolutionPrincipal turnPrincipal) {
        if (turnPrincipal != null) {
            PRINCIPALS.bind(turnPrincipal);
        }
    }

    /**
     * Records where the LLM task that just answered sits, on the revision candidate
     * it left on memory (see {@code HitlRevisionCandidate}). Only an unstamped
     * candidate is stamped: one left by an earlier LLM task keeps its own position.
     */
    private void stampRevisionCandidate(IConversationMemory conversationMemory, int absoluteIndex) {
        var candidate = conversationMemory.getHitlRevisionCandidate();
        if (candidate != null && candidate.getLifecycleIndex() < 0) {
            candidate.setWorkflowId(workflowId.getId());
            candidate.setLifecycleIndex(absoluteIndex);
        }
    }

    /**
     * Shared task execution loop used by both executeLifecycle and
     * executeLifecycleFromIndex. Iterates tasks from startIndex, applying
     * cancel/interrupt checks, action snapshots, tracing, metrics, strict-write
     * discipline, and HITL pause detection for each task.
     */
    private void executeTaskRange(IConversationMemory conversationMemory,
                                  List<ILifecycleTask> tasks, int startIndex, int indexOffset)
            throws LifecycleException, ConversationStopException, ConversationPauseException {
        ExecutingChain previous = CallerIdentityContext.bindExecutingChain(executingChainOf(conversationMemory));
        try {
            executeTaskRangeInChain(conversationMemory, tasks, startIndex, indexOffset);
        } finally {
            // Restored, not cleared: a sub-agent's pipeline runs inside its parent's
            // task, and the parent's remaining tasks must see the parent's chain again.
            CallerIdentityContext.bindExecutingChain(previous);
        }
    }

    /**
     * The agent version and this workflow's version — what a
     * {@code ${caller:token}} released by one of these tasks is released from
     * ({@code CallerTokenChainPolicy}). Bound per workflow and per conversation, so
     * a nested agent's tasks are never judged by the chain of the agent that
     * started them.
     */
    private ExecutingChain executingChainOf(IConversationMemory conversationMemory) {
        return new ExecutingChain(conversationMemory.getAgentId(), conversationMemory.getAgentVersion(),
                workflowId == null ? null : workflowId.getId(), workflowId == null ? null : workflowId.getVersion());
    }

    private void executeTaskRangeInChain(IConversationMemory conversationMemory,
                                         List<ILifecycleTask> tasks, int startIndex, int indexOffset)
            throws LifecycleException, ConversationStopException, ConversationPauseException {

        var eventSink = conversationMemory.getEventSink();

        // Resolve memory policy once (null-safe)
        var memoryPolicy = conversationMemory.getMemoryPolicy();
        boolean strictWriteEnabled = memoryPolicy != null && memoryPolicy.isEffectivelyEnabled();
        // Configured at all — keep_all included. keep_all rolls nothing back, which is
        // why it is not "effectively enabled", but it still emits task_failed_<id>: the
        // documentation promises that action whenever the discipline is on, and it is
        // the only hook a fallback rule has.
        var strictWriteDiscipline = memoryPolicy != null ? memoryPolicy.getStrictWriteDiscipline() : null;
        boolean strictWriteConfigured = strictWriteDiscipline != null && strictWriteDiscipline.isEnabled();
        boolean continueOnFailure = strictWriteConfigured && strictWriteDiscipline.isContinueOnFailure();

        // Execute each task in sequence
        for (int index = startIndex; index < tasks.size(); index++) {
            ILifecycleTask task = tasks.get(index);

            // Position of this task in the workflow's FULL task list. On a selective
            // (sublist) execution the loop index is sublist-relative, but every
            // index-keyed lookup below is ABSOLUTE: WorkflowStoreClientLibrary caches
            // each task's component under its position in THIS task list (which is why
            // a workflow step that contributes no task can no longer shift the keys of
            // later ones), and the HITL bookmark / telemetry / audit rows are read back
            // against the full list.
            // Using the relative index made a rerun look up a component key that was
            // never written, so the task ran with component == null and no-opped.
            final int absoluteIndex = indexOffset + index;

            // Cancel check (Wave 0)
            if (conversationMemory.isCancelled()) {
                throw new ConversationStopException();
            }

            // Fail-fast: every task must have a non-null TaskId
            if (task.getId() == null) {
                throw new LifecycleException("Lifecycle task returned null TaskId: " + task.getClass().getName());
            }

            // Check if execution should be interrupted (graceful shutdown)
            if (Thread.currentThread().isInterrupted()) {
                throw new LifecycleException.LifecycleInterruptedException("Execution was interrupted!");
            }

            // Snapshot actions before task execution — always captured for
            // delta-based PAUSE_CONVERSATION detection (Blocker #1 fix).
            // Also used by strict-write rollback when enabled.
            var currentStep = conversationMemory.getCurrentStep();
            IData<List<String>> preActionData = currentStep.getLatestData(ACTIONS);
            List<String> actionsBefore = (preActionData != null && preActionData.getResult() != null)
                    ? List.copyOf(preActionData.getResult())
                    : List.of();

            Map<String, IData<?>> dataIdentitiesBefore = Map.of();
            Map<String, Object> outputBefore = Map.of();
            if (strictWriteEnabled && currentStep instanceof ConversationStep cs) {
                dataIdentitiesBefore = cs.snapshotDataIdentities();
                outputBefore = snapshotOutput(cs.getConversationOutput());
            }

            // === OpenTelemetry: create span per task ===
            Span taskSpan = getTracer().spanBuilder("eddi.pipeline.task")
                    .setAttribute("eddi.task.id", task.getId().name())
                    .setAttribute("eddi.task.type", Objects.requireNonNullElse(task.getType(), "unknown"))
                    .setAttribute("eddi.task.index", (long) absoluteIndex)
                    .setAttribute("eddi.conversation.id",
                            Objects.requireNonNullElse(conversationMemory.getConversationId(), "unknown"))
                    .setAttribute("eddi.agent.id",
                            Objects.requireNonNullElse(conversationMemory.getAgentId(), "unknown"))
                    .startSpan();

            long taskStartTime = System.nanoTime();

            try (Scope ignored = taskSpan.makeCurrent()) {
                // Retrieve task's component from cache
                // Component contains task-specific configuration loaded during agent
                // initialization
                var components = componentCache.getComponentMap(task.getId().name());
                var componentKey = createComponentKey(workflowId.getId(), workflowId.getVersion(), absoluteIndex);
                var component = components.getOrDefault(componentKey, null);

                // Emit task_start event if streaming
                if (eventSink != null) {
                    eventSink.onTaskStart(task.getId(), task.getType(), absoluteIndex);
                }

                // Execute the task, transforming the conversation memory. A turn that
                // answers into a group discussion runs its tasks under a principal that
                // says so (see enterDiscussion).
                ResolutionPrincipal turnPrincipal = enterDiscussion(conversationMemory);
                try {
                    task.execute(conversationMemory, component);
                } finally {
                    leaveDiscussion(turnPrincipal);
                }
                if (isLlmTask(task)) {
                    stampRevisionCandidate(conversationMemory, absoluteIndex);
                }

                // Emit task_complete event if streaming
                long durationMs = (System.nanoTime() - taskStartTime) / 1_000_000;
                Map<String, Object> summary = buildTaskSummary(conversationMemory, task);

                if (eventSink != null) {
                    eventSink.onTaskComplete(task.getId(), task.getType(), durationMs, summary);
                }

                // Emit audit entry if audit collector is set
                var auditCollector = conversationMemory.getAuditCollector();
                if (auditCollector != null) {
                    AuditEntry auditEntry = buildAuditEntry(conversationMemory, task, absoluteIndex, durationMs, summary);
                    auditCollector.collect(auditEntry);
                }

                // Check if task triggered a STOP_CONVERSATION action
                checkIfStopConversationAction(conversationMemory);
                // The pause bookmark must be ABSOLUTE so resume re-enters the full task
                // list at the right place, even when this is a selective (sublist)
                // execution where the loop index is offset-relative.
                checkIfPauseConversationAction(conversationMemory, absoluteIndex, actionsBefore);

            } catch (LifecycleException | RuntimeException | StackOverflowError caught) {
                // A StackOverflowError is an Error, so it used to escape this block: no
                // error counter, no task_failed event, no audit entry, no strict-write
                // rollback — the turn just died. The stack has unwound by the time the
                // catch runs, so handling it here is as safe as any other task failure.
                // It is wrapped so the accounting below, typed on Exception, is unchanged.
                Exception e = caught instanceof StackOverflowError soe
                        ? new IllegalStateException("Task overflowed the stack (unbounded recursion on its input)", soe)
                        : (Exception) caught;
                // HITL tool pause: a gated LLM tool call is NOT a task failure. Convert
                // it to a ConversationPauseException(TOOL_CALL) BEFORE the error counter
                // and strict-write rollback — the partially-executed step data (incl. the
                // pending batch just written to memory) must survive into the pause
                // snapshot, exactly like the rule-based PAUSE_CONVERSATION path.
                if (e instanceof ToolApprovalRequiredException tare) {
                    taskSpan.setAttribute("eddi.hitl.pause", "tool_call");
                    throw new ConversationPauseException(workflowId.getId(), absoluteIndex,
                            tare.getPauseReason(), ConversationPauseException.PauseOrigin.TOOL_CALL);
                }

                // Classify error for metrics, audit, and admin dashboards
                String errorType = classifyError(e);
                String errorSummary = summarizeForAudit(e, scrubberFor(e));
                long failDurationMs = (System.nanoTime() - taskStartTime) / 1_000_000;

                // The span carries the REDACTED summary, never the raw exception message:
                // a task exception can quote a resolved credential (e.g. an upstream API's
                // "invalid key sk-live-…" echo), and OpenTelemetry spans are exported to
                // collectors that are not part of the secret-redaction boundary.
                // recordException
                // would re-attach the raw message and stack-trace, so it is deliberately not
                // called — only the exception type is recorded alongside the redacted status.
                taskSpan.setStatus(StatusCode.ERROR, errorSummary);
                taskSpan.setAttribute("exception.type", e.getClass().getName());

                // Record error counter for dashboards & alerting (tagged by error.type)
                String errTaskId = task.getId().name();
                String errTaskType = task.getType() != null ? task.getType() : "unknown";
                String errMeterKey = errTaskId + "|" + errTaskType + "|" + errorType;
                TASK_ERROR_COUNTERS.computeIfAbsent(errMeterKey, k -> Counter.builder("eddi.pipeline.task.errors")
                        .tag("task.id", errTaskId)
                        .tag("task.type", errTaskType)
                        .tag("error.type", errorType)
                        .description("Pipeline task execution errors")
                        .register(Metrics.globalRegistry)).increment();

                // Emit the SSE task_failed event. It reaches every client of the stream, end
                // users included, so it carries what the REST error carries: the
                // classifier's failure class and the redacted digest — never the audit
                // summary above, whose audience is privileged (URLs and class names kept).
                // A cancelled turn reports its cancel, not the failure the cancel caused.
                var eventSinkRef = conversationMemory.getEventSink();
                if (eventSinkRef != null && !conversationMemory.isCancelled()) {
                    try {
                        String failureClass = LlmFailureClassifier.classify(e).cls().name();
                        RestrictedFailure restricted = restrictedFailure(e, scrubberFor(e));
                        if (restricted == null) {
                            eventSinkRef.onTaskFailed(task.getId(), task.getType(), failDurationMs, failureClass,
                                    clientFailureDigest(task, e, scrubberFor(e)));
                        } else {
                            eventSinkRef.onTaskFailed(task.getId(), task.getType(), failDurationMs, failureClass,
                                    RestrictedTaskErrors.digest(task.getId(), restricted.generic()),
                                    new RestrictedTaskErrors.Failure(conversationMemory.getAgentId(),
                                            RestrictedTaskErrors.digest(task.getId(), restricted.full())));
                        }
                    } catch (Exception sseEx) {
                        LOGGER.warnf(sseEx, "SSE task_failed emission failed for conversation '%s', task '%s'",
                                sanitize(conversationMemory.getConversationId()), errTaskId);
                    }
                }

                // Strict-write recovery runs before reporting: it is integrity-critical
                // and must not be skipped by an audit failure.
                if (strictWriteEnabled && currentStep instanceof ConversationStep cs) {
                    // === Strict Write Discipline: handle task failure ===
                    String onFailureMode = resolveOnFailureMode(memoryPolicy);
                    handleTaskFailure(cs, task, absoluteIndex, e, dataIdentitiesBefore,
                            outputBefore, actionsBefore, onFailureMode);
                } else if (strictWriteConfigured && currentStep instanceof ConversationStep cs) {
                    // keep_all: the failed task's data stays, but the failure is still
                    // announced — on top of whatever actions the task itself added.
                    IData<List<String>> currentActions = cs.getLatestData(ACTIONS);
                    injectFailureAction(cs, task, currentActions != null && currentActions.getResult() != null
                            ? List.copyOf(currentActions.getResult())
                            : actionsBefore);
                } else if (currentStep instanceof ConversationStep cs) {
                    // Without strict write the caller was told nothing: the turn came back
                    // as conversationState ERROR with an output that was simply empty — no
                    // reply, and no reason, on the plain and the streaming path alike. The
                    // failure is reported in the step's output under "taskErrors", the key
                    // strict write already uses. It reaches the client only; nothing reads
                    // it back into what the model sees, so an agent's prompts are unchanged.
                    // Strict write keeps its own semantics — "exclude_all" still means silence.
                    reportFailureToCaller(cs, task, absoluteIndex, e);
                }

                // Collect failure audit entry. Best-effort: an audit failure must not
                // replace the original task exception, so it is attached as suppressed.
                var auditCollector = conversationMemory.getAuditCollector();
                if (auditCollector != null) {
                    try {
                        var failureOutput = new LinkedHashMap<String, Object>();
                        failureOutput.put("status", "TASK_FAILED");
                        failureOutput.put("errorType", errorType);
                        failureOutput.put("errorMessage", errorSummary);
                        failureOutput.put("strictWriteApplied", strictWriteEnabled);

                        AuditEntry failureEntry = new AuditEntry(
                                UUID.randomUUID().toString(), conversationMemory.getConversationId(),
                                conversationMemory.getAgentId(), conversationMemory.getAgentVersion(),
                                conversationMemory.getUserId(), null, conversationMemory.size() - 1,
                                errTaskId, errTaskType, absoluteIndex, failDurationMs,
                                null, failureOutput, null, null, null, 0.0,
                                Instant.now(), null, null);
                        auditCollector.collect(failureEntry);
                    } catch (Exception auditEx) {
                        LOGGER.warnf(auditEx, "Failure audit collection failed for conversation '%s', task '%s'",
                                sanitize(conversationMemory.getConversationId()), errTaskId);
                        e.addSuppressed(auditEx);
                    }
                }

                // continueOnFailure: the failure is recorded (digest, task_failed action,
                // rollback) — carry on with the remaining tasks so one of them can answer
                // in this turn. An interrupt is never swallowed: shutdown must win. Nor is a
                // failed execution journal: the turn would end as if the approved tools had
                // run.
                if (continueOnFailure && !(e instanceof LifecycleException.LifecycleInterruptedException)
                        && JournalFailedException.in(e).isEmpty()) {
                    LOGGER.infof("[STRICT_WRITE] Task '%s' failed — continuing the pipeline (continueOnFailure) for conversation '%s'",
                            errTaskId, sanitize(conversationMemory.getConversationId()));
                    continue;
                }

                // The pipeline stops here: remember where, independently of how the failure
                // was reported above (the digest policy can say nothing at all).
                recordRerunPosition(currentStep, absoluteIndex, errTaskType);

                // Re-throw — pipeline stops (the default).
                // The error digest and task_failed action are stored in the
                // conversation output for the next turn's behavior rules.
                if (e instanceof LifecycleException le) {
                    throw new LifecycleException("Error while executing lifecycle!", le);
                }
                throw new LifecycleException("Error while executing lifecycle!", e);
            } finally {
                // Record Micrometer timer for dashboards & alerting — in finally so
                // both successful and failed task executions contribute to the
                // duration histogram (failing tasks with long timeouts are especially
                // important for latency monitoring during incidents).
                long durationMs = (System.nanoTime() - taskStartTime) / 1_000_000;
                String taskId = task.getId().name();
                String taskType = task.getType() != null ? task.getType() : "unknown";
                String meterKey = taskId + "|" + taskType;
                TASK_TIMERS.computeIfAbsent(meterKey, k -> Timer.builder("eddi.pipeline.task.duration")
                        .tag("task.id", taskId)
                        .tag("task.type", taskType)
                        .description("Pipeline task execution duration")
                        .publishPercentileHistogram()
                        .register(Metrics.globalRegistry)).record(Duration.ofMillis(durationMs));

                taskSpan.end();
            }
        }

        // Exit checks. The in-loop checks only guard the transition INTO a task, so an
        // abort signal that lands while the LAST task runs was never observed: the loop
        // simply ran out, the turn returned normally, and Conversation went on to
        // commit the turn's side effects (long-term property upserts) for work whose
        // outcome the runtime then discards. Re-checking here closes that window for
        // the last task of every workflow, and for an empty/exhausted range.
        //
        // Both signals are re-checked, mirroring the in-loop pair, because the two
        // abort paths are distinct: a cooperative cancel sets the memory flag, while
        // the runtime watchdog abandons a timed-out turn by interrupting this thread
        // ONLY (AbandonableFuture#cancel never touches the memory flag) and routes the
        // late completion to onFailure, so the conversation document is thrown away.
        // This is the earlier of two guards, not the durable one — an interrupt can
        // still land after this point, which is why Conversation re-checks immediately
        // before the post-conversation tasks.
        if (conversationMemory.isCancelled()) {
            throw new ConversationStopException();
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new LifecycleException.LifecycleInterruptedException("Execution was interrupted!");
        }
    }

    /**
     * Build a summary map for the task_complete event. Includes emitted actions,
     * tool execution traces, and cascade confidence for the Manager UI.
     */
    private Map<String, Object> buildTaskSummary(IConversationMemory conversationMemory, ILifecycleTask task) {
        var summary = new HashMap<String, Object>();
        // If the task produced actions, include them in the summary
        IData<List<String>> actionData = conversationMemory.getCurrentStep().getLatestData(ACTIONS);
        if (actionData != null && actionData.getResult() != null) {
            summary.put("actions", actionData.getResult());
        }
        // Tool execution trace (LLM tasks only) — enables live tool call display in UI.
        // One LlmTask execution iterates the LLM config's tasks and writes one
        // "langchain:trace:<modelType>:<configTaskId>" key PER config task, so the
        // trace has to be aggregated. getLatestData() cannot be used: it reverses the
        // element list and returns only the LAST prefix match. The task-type gate is
        // load-bearing — step data survives across tasks, so an ungated prefix scan
        // would report the LLM's trace on every task that runs after it in this step.
        if (isLlmTask(task)) {
            List<Object> toolTrace = collectToolTrace(conversationMemory.getCurrentStep());
            if (!toolTrace.isEmpty()) {
                // Redact before it leaves the process. This summary feeds the SSE
                // task_complete frame, and tool arguments/results are LLM- and
                // user-controlled, so they can carry secrets (API keys, bearer
                // tokens). The audit-ledger path already scrubs the same content via
                // AuditLedgerService; this brings the live-display path to parity.
                summary.put("toolTrace", ToolTraceRedaction.redactTrace(toolTrace));
            }
            // Cascade confidence (when model cascade is active) — written as a Double by
            // LlmTask's cascade branch. It used to write a String under a different key
            // ("audit:cascade_confidence"), so this slot was never populated at all.
            // Same gate as the trace above: it is an LLM-only signal that lingers in the
            // step, so an ungated read reports it for every later task too.
            IData<Double> confidenceData = conversationMemory.getCurrentStep().getLatestData(AUDIT_CONFIDENCE);
            if (confidenceData != null && confidenceData.getResult() != null) {
                summary.put("confidence", confidenceData.getResult());
            }
        }
        return summary;
    }

    /**
     * Whether this task is the LLM task, i.e. the only writer of the
     * {@code audit:*} and {@code langchain:trace:*} step keys.
     * <p>
     * Both {@link #buildTaskSummary} and {@link #buildAuditEntry} read those keys,
     * and {@code ConversationStep}'s data is never cleared between tasks — so an
     * ungated read attributes the LLM's evidence to every task that runs after it
     * in the same step. Kept as one shared predicate so the two readers cannot
     * drift apart again.
     */
    private boolean isLlmTask(ILifecycleTask task) {
        return TASK_TYPE_LANGCHAIN.equals(task.getType());
    }

    /**
     * Aggregates every {@code langchain:trace:*} entry of the current step, in
     * write order. {@link IConversationMemory.IConversationStep#getAllElements()}
     * returns an insertion-ordered defensive copy, so no reordering is needed.
     * <p>
     * The caller must gate on the task type — this method deliberately does not, so
     * it stays a pure read over the step.
     */
    private List<Object> collectToolTrace(IConversationMemory.IConversationStep currentStep) {
        List<Object> aggregated = new ArrayList<>();
        for (IData<?> element : currentStep.getAllElements()) {
            if (element != null && element.getKey() != null
                    && element.getKey().startsWith(LANGCHAIN_TRACE_PREFIX)
                    && element.getResult() instanceof List<?> entries) {
                aggregated.addAll(entries);
            }
        }
        return aggregated;
    }

    /**
     * Every guardrail record of the current step, in write order: the lists stored
     * under {@code audit:guardrail:} keys by the LLM task. Each record is a flat
     * map of strings and numbers, so it canonicalizes stably for the ledger HMAC.
     */
    private List<Object> collectGuardrailRecords(IConversationMemory.IConversationStep currentStep) {
        List<Object> records = new ArrayList<>();
        for (IData<?> element : currentStep.getAllElements()) {
            if (element != null && element.getKey() != null && element.getKey().startsWith(AUDIT_GUARDRAIL_PREFIX)
                    && element.getResult() instanceof List<?> entries) {
                records.addAll(entries);
            }
        }
        return records;
    }

    /**
     * Build an audit entry capturing a task's execution data. Maps memory data into
     * input/output/llmDetail/toolCalls fields.
     */
    private AuditEntry buildAuditEntry(IConversationMemory memory, ILifecycleTask task, int taskIndex, long durationMs, Map<String, Object> summary) {
        var currentStep = memory.getCurrentStep();
        int stepIndex = memory.size() - 1; // 0-based

        // Collect input data (what the task read)
        Map<String, Object> input = new LinkedHashMap<>();
        IData<String> inputData = currentStep.getLatestData("input");
        if (inputData != null && inputData.getResult() != null) {
            input.put("userInput", inputData.getResult());
        }
        // A task that runs because a human approved a plan records which plan: the
        // hash the resume was admitted against (HitlPlanHash), written to the step by
        // Conversation#resume. Every task the resume runs carries it, since all of
        // them run under that approval.
        IData<String> planHashData = currentStep.getLatestData(HITL_PLAN_HASH);
        if (planHashData != null && planHashData.getResult() != null) {
            input.put("hitlPlanHash", planHashData.getResult());
        }

        // Collect output data (what the task wrote)
        Map<String, Object> output = new LinkedHashMap<>();
        IData<List<String>> outputData = currentStep.getLatestData("output");
        if (outputData != null && outputData.getResult() != null) {
            output.put("output", outputData.getResult());
        }

        // Everything below is written by LlmTask (executeTask and executeResume) and
        // only when an audit collector is attached. It is gated on the task type for
        // the same reason buildTaskSummary gates the tool trace: the step's data
        // survives across tasks, so an ungated read makes every task running after the
        // LLM task in this step append a ledger row carrying the LLM's prompt, tokens,
        // tool calls and — worst of all — its dollar cost. The ledger is append-only,
        // so an auditor summing cost over the turn would read a multiple of the truth
        // with no way to correct it after the fact.
        boolean llmTask = isLlmTask(task);

        // Guardrail evidence (WS4): one record per guardrail that fired this turn,
        // across every audit:guardrail:<phase>:<type> key. Absent when none fired —
        // an agent without guardrails gets no "guardrails" member at all.
        if (llmTask) {
            List<Object> guardrails = collectGuardrailRecords(currentStep);
            if (!guardrails.isEmpty()) {
                output.put("guardrails", guardrails);
            }
        }

        // Collect LLM details (if present).
        Map<String, Object> llmDetail = null;
        IData<String> promptData = llmTask ? currentStep.getLatestData(AUDIT_COMPILED_PROMPT) : null;
        if (promptData != null && promptData.getResult() != null) {
            llmDetail = new LinkedHashMap<>();
            llmDetail.put("compiledPrompt", promptData.getResult());
            IData<String> responseData = currentStep.getLatestData(AUDIT_MODEL_RESPONSE);
            if (responseData != null)
                llmDetail.put("modelResponse", responseData.getResult());
            IData<String> modelData = currentStep.getLatestData(AUDIT_MODEL_NAME);
            if (modelData != null)
                llmDetail.put("modelName", modelData.getResult());
            // Stricter than the two above on purpose: those have always produced values
            // and their looser guard is grandfathered, whereas the keys below never had
            // a writer at all, so nothing depends on a null result reaching llmDetail.
            IData<Map<String, Object>> tokenData = currentStep.getLatestData(AUDIT_TOKEN_USAGE);
            if (tokenData != null && tokenData.getResult() != null)
                llmDetail.put("tokenUsage", tokenData.getResult());
            IData<Map<String, Object>> pricingData = currentStep.getLatestData(AUDIT_PRICING);
            if (pricingData != null && pricingData.getResult() != null)
                llmDetail.put("pricing", pricingData.getResult());
            IData<String> cascadeModelData = currentStep.getLatestData(AUDIT_CASCADE_MODEL);
            if (cascadeModelData != null && cascadeModelData.getResult() != null)
                llmDetail.put("cascadeModel", cascadeModelData.getResult());
            IData<Double> confidenceData = currentStep.getLatestData(AUDIT_CONFIDENCE);
            if (confidenceData != null && confidenceData.getResult() != null)
                llmDetail.put("confidence", confidenceData.getResult());
        }

        // Tool execution evidence, accumulated by LlmTask across the whole turn.
        Map<String, Object> toolCalls = null;
        IData<Map<String, Object>> toolCallData = llmTask ? currentStep.getLatestData(AUDIT_TOOL_CALLS) : null;
        if (toolCallData != null && toolCallData.getResult() != null && !toolCallData.getResult().isEmpty()) {
            toolCalls = toolCallData.getResult();
        }

        // Dollar cost of this task: configured cascade LLM pricing plus tracked tool
        // cost. Absent means nothing priced ran, which is a genuine 0.0.
        double cost = 0.0;
        IData<Double> costData = llmTask ? currentStep.getLatestData(AUDIT_COST) : null;
        if (costData != null && costData.getResult() != null) {
            cost = costData.getResult();
        }

        // Actions
        @SuppressWarnings("unchecked")
        List<String> actions = summary.containsKey("actions") ? (List<String>) summary.get("actions") : null;

        return new AuditEntry(UUID.randomUUID().toString(), memory.getConversationId(), memory.getAgentId(),
                memory.getAgentVersion(),
                memory.getUserId(), null, // environment is set by ConversationService
                stepIndex, task.getId().name(), task.getType(), taskIndex, durationMs, input.isEmpty() ? null : input,
                output.isEmpty() ? null : output,
                llmDetail, toolCalls,
                actions, cost,
                Instant.now(), null // HMAC computed by AuditLedgerService
                , null);
    }

    /**
     * Returns the ABSOLUTE index of the first task whose type matches any of the
     * requested types (prefix match); selective execution runs that task and all
     * subsequent ones. Returns -1 when no task matches.
     */
    private int getLifecycleStartIndex(List<String> lifecycleTaskTypes) {
        for (int i = 0; i < this.lifecycleTasks.size(); i++) {
            ILifecycleTask task = this.lifecycleTasks.get(i);
            if (lifecycleTaskTypes.stream().anyMatch(type -> task.getType().startsWith(type))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Checks if the current step contains a STOP_CONVERSATION action.
     *
     * <p>
     * STOP_CONVERSATION is a special action that can be triggered by behavior rules
     * to immediately halt the lifecycle workflow and end the conversation. This is
     * useful for scenarios like:
     * </p>
     * <ul>
     * <li>User explicitly says "goodbye" or "end conversation"</li>
     * <li>Maximum conversation turns reached</li>
     * <li>Error conditions that should terminate the conversation</li>
     * <li>Business logic determines conversation should end</li>
     * </ul>
     *
     * @param conversationMemory
     *            the conversation memory to check
     * @throws ConversationStopException
     *             if STOP_CONVERSATION action is found
     */
    private void checkIfStopConversationAction(IConversationMemory conversationMemory) throws ConversationStopException {
        // Retrieve actions from current step
        IData<List<String>> actionData = conversationMemory.getCurrentStep().getLatestData(ACTIONS);
        if (actionData != null) {
            var result = actionData.getResult();

            // Check if STOP_CONVERSATION is in the actions list
            if (result != null && result.contains(IConversation.STOP_CONVERSATION)) {
                throw new ConversationStopException();
            }
        }
    }

    /**
     * Checks if the current step contains a PAUSE_CONVERSATION action that was
     * <em>newly added</em> by the just-executed task. This delta-based check
     * prevents the re-pause loop (Blocker #1): on resume, the stale
     * PAUSE_CONVERSATION action from the prior turn is already in the step's
     * ACTIONS data, but it must not re-trigger the pause.
     *
     * @param actionsBeforeTask
     *            actions snapshot taken before the task executed; if
     *            PAUSE_CONVERSATION was already present, the task did not add it
     *            and no pause is thrown.
     */
    private void checkIfPauseConversationAction(IConversationMemory conversationMemory,
                                                int absoluteTaskIndex,
                                                List<String> actionsBeforeTask)
            throws ConversationPauseException {
        IData<List<String>> actionData = conversationMemory.getCurrentStep().getLatestData(ACTIONS);
        if (actionData == null)
            return;
        List<String> actions = actionData.getResult();
        if (actions != null
                && actions.contains(IConversation.PAUSE_CONVERSATION)
                && !actionsBeforeTask.contains(IConversation.PAUSE_CONVERSATION)) {
            throw new ConversationPauseException(workflowId.getId(), absoluteTaskIndex, "PAUSE_CONVERSATION action");
        }
    }

    /**
     * Adds a lifecycle task to this manager's execution workflow.
     *
     * <p>
     * Tasks are executed in the order they are added. This method is typically
     * called during Agent initialization, when the agent's workflow configuration
     * is being loaded.
     * </p>
     *
     * <p>
     * <strong>Important:</strong> Tasks should be added in the correct order to
     * ensure proper workflow flow. A typical order is:
     * </p>
     * <ol>
     * <li>Input normalization/parsing</li>
     * <li>Semantic parsing (dictionaries)</li>
     * <li>Behavior rules</li>
     * <li>Property extraction</li>
     * <li>HTTP calls / LLM</li>
     * <li>Output generation</li>
     * </ol>
     *
     * @param lifecycleTask
     *            the task to add to the workflow
     * @throws IllegalArgumentException
     *             if lifecycleTask is null
     */
    @Override
    public void addLifecycleTask(ILifecycleTask lifecycleTask) {
        checkNotNull(lifecycleTask, "lifecycleTask");
        lifecycleTasks.add(lifecycleTask);
    }

    // === Strict Write Discipline: failure handling ===

    /** Valid onFailure modes. */
    private static final Set<String> VALID_ON_FAILURE_MODES = Set.of("digest", "exclude_all", "keep_all");

    /**
     * Resolve and validate the onFailure mode from the memory policy. Logs a
     * warning and defaults to "digest" for unknown values.
     */
    private String resolveOnFailureMode(AgentConfiguration.MemoryPolicy memoryPolicy) {
        var swd = memoryPolicy != null ? memoryPolicy.getStrictWriteDiscipline() : null;
        String mode = swd != null ? swd.getOnFailure() : "digest";
        if (mode == null || !VALID_ON_FAILURE_MODES.contains(mode)) {
            LOGGER.warnf("[STRICT_WRITE] Unknown onFailure mode '%s', defaulting to 'digest'", mode);
            return "digest";
        }
        return mode;
    }

    /**
     * Handle a task failure under strict write discipline. Performs three
     * operations:
     * <ol>
     * <li>Marks all IData entries added or overwritten by the failed task as
     * uncommitted (using identity comparison against pre-execution snapshot)</li>
     * <li>Rolls back the ConversationOutput to its pre-task state: entries the
     * failed task added are removed, entries it changed get their previous value
     * back — otherwise, under {@code continueOnFailure}, the failed task's output
     * would become part of the reply</li>
     * <li>Injects an error digest (if mode is "digest") under a separate
     * "taskErrors" key, and a {@code task_failed_<taskId>} action rebuilt from the
     * pre-failure action state</li>
     * </ol>
     */
    private void handleTaskFailure(ConversationStep step, ILifecycleTask task, int absoluteIndex, Exception exception,
                                   Map<String, IData<?>> dataIdentitiesBefore,
                                   Map<String, Object> outputBefore, List<String> actionsBefore,
                                   String onFailureMode) {

        // The summary the audit and digest carry, not the raw message: a provider can
        // quote the credential it rejected.
        LOGGER.warnf("[STRICT_WRITE] Task '%s' (type=%s) failed — applying write discipline (mode=%s): %s",
                task.getId(), task.getType(), onFailureMode, summarizeForAudit(exception, scrubberFor(exception)));

        // 1. Mark new or overwritten IData entries as uncommitted.
        // An entry is "dirty" if its key didn't exist before OR if the
        // IData reference changed (task overwrote an existing key).
        for (var entry : step.getAllElements()) {
            IData<?> before = dataIdentitiesBefore.get(entry.getKey());
            if (before == null || before != entry) {
                // New key or different IData instance → written by failed task
                entry.setCommitted(false);
            }
        }

        // 2. Roll the ConversationOutput back to its pre-task state
        restoreOutput(step.getConversationOutput(), outputBefore);

        // 3. Inject error digest and task_failed action
        if ("digest".equals(onFailureMode)) {
            injectErrorDigest(step, task, absoluteIndex, exception);
        }
        injectFailureAction(step, task, actionsBefore);
    }

    /**
     * The ConversationOutput values, for {@link #restoreOutput}. Lists and maps are
     * copied one level deep: {@code addConversationOutputList} and
     * {@code addConversationOutputMap} append to the existing container in place,
     * so a snapshot holding the same instance would change along with it.
     */
    static Map<String, Object> snapshotOutput(Map<String, Object> output) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        output.forEach((key, value) -> snapshot.put(key, shallowCopy(value)));
        return snapshot;
    }

    /**
     * Puts the ConversationOutput back to a {@link #snapshotOutput} state: keys
     * added since are removed, keys changed since get their snapshot value back.
     */
    static void restoreOutput(Map<String, Object> output, Map<String, Object> snapshot) {
        output.keySet().removeIf(key -> !snapshot.containsKey(key));
        snapshot.forEach((key, value) -> {
            if (!Objects.equals(output.get(key), value)) {
                output.put(key, shallowCopy(value));
            }
        });
    }

    private static Object shallowCopy(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        if (value instanceof Map<?, ?> map) {
            return new LinkedHashMap<>(map);
        }
        return value;
    }

    /**
     * Injects a compact error digest into the conversation output under the
     * dedicated "taskErrors" key (NOT mixed into "output"). This ensures
     * {@link ConversationLogGenerator} doesn't concatenate error text with regular
     * assistant output. The UI can render taskErrors with distinct styling (warning
     * icon, different color).
     */
    private void injectErrorDigest(ConversationStep step, ILifecycleTask task, int absoluteIndex, Exception exception) {
        String digestText = reportFailureToCaller(step, task, absoluteIndex, exception);

        // Also store as committed IData so it's visible in memory
        Data<String> digestData = new Data<>("taskError:" + task.getId(), digestText);
        digestData.setPublic(true);
        digestData.setCommitted(true);
        step.storeData(digestData);
    }

    /**
     * Injects a {@code task_failed_<taskId>} action into the conversation step.
     * Rebuilds the actions list from the pre-failure snapshot to avoid including
     * actions that the failed task may have added.
     *
     * @param actionsBefore
     *            the actions list captured before the failed task ran
     */
    private void injectFailureAction(ConversationStep step, ILifecycleTask task,
                                     List<String> actionsBefore) {
        String failureAction = "task_failed_" + task.getId().name();

        // Rebuild from pre-failure state + failure action
        List<String> actions = new ArrayList<>(actionsBefore);
        actions.add(failureAction);

        // Store as fresh committed IData (replaces any uncommitted actions data)
        step.set(ACTIONS, actions);
        step.addConversationOutputList(ACTIONS.key(), List.of(failureAction));
    }

    /**
     * Records a failed task in the step's output under the dedicated
     * {@code taskErrors} key — never mixed into {@code output}, so
     * {@link ConversationLogGenerator} does not concatenate it with the reply. A
     * client renders it as a failure rather than as something the agent said.
     * <p>
     * The entry also records where the task sits ({@code workflowId},
     * {@code taskIndex}): a task's id and type name its kind, not its position, and
     * a rerun restarts at the position ({@link #rerunFromFailedTask}).
     *
     * @return the digest text
     */
    private String reportFailureToCaller(ConversationStep step, ILifecycleTask task, int absoluteIndex, Exception exception) {
        try {
            return reportFailureToCallerUnguarded(step, task, absoluteIndex, exception);
        } catch (StackOverflowError overflow) {
            // The handler itself must not throw out of the turn's failure path: report
            // the bare failure type rather than nothing (security review L14).
            String digestText = String.format("Task '%s' failed: %s", task.getId(), exception.getClass().getSimpleName());
            var errorOutput = new LinkedHashMap<String, Object>();
            errorOutput.put("type", "errorDigest");
            errorOutput.put("taskId", task.getId().name());
            errorOutput.put("taskType", task.getType());
            putTaskPosition(errorOutput, absoluteIndex);
            errorOutput.put("errorType", "stack_overflow");
            errorOutput.put("text", digestText);
            step.addConversationOutputList(TASK_ERRORS, List.of(errorOutput));
            return digestText;
        }
    }

    /**
     * The sentence a client is told about a failed task — on the stream's
     * {@code task_failed} event and in the turn's {@code error.message} alike.
     */
    static String clientFailureDigest(ILifecycleTask task, Throwable exception) {
        return clientFailureDigest(task, exception, UnaryOperator.identity());
    }

    /**
     * {@link #clientFailureDigest(ILifecycleTask, Throwable)} with the by-value
     * credential {@code scrubber} applied to the summary.
     */
    static String clientFailureDigest(ILifecycleTask task, Throwable exception, UnaryOperator<String> scrubber) {
        return RestrictedTaskErrors.digest(task.getId(), summarizeException(exception, scrubber));
    }

    /**
     * Records, as internal step data, the position of the task that stopped the
     * turn, so a rerun can restart there. Kept apart from the {@code taskErrors}
     * digest, which {@code onFailure: exclude_all} and {@code keep_all} leave out
     * and which a caller-facing policy may shape.
     */
    private void recordRerunPosition(IConversationMemory.IWritableConversationStep step, int absoluteIndex, String taskType) {
        if (step == null || workflowId == null || workflowId.getId() == null) {
            return;
        }
        try {
            List<Map<String, Object>> positions = new ArrayList<>();
            IData<List<Map<String, Object>>> existing = step.getLatestData(MemoryKeys.RERUN_FAILED_TASKS);
            if (existing != null && existing.getResult() != null) {
                positions.addAll(existing.getResult());
            }
            var position = new LinkedHashMap<String, Object>();
            position.put(KEY_FAILED_WORKFLOW_ID, workflowId.getId());
            position.put(KEY_FAILED_TASK_INDEX, absoluteIndex);
            position.put("taskType", taskType);
            positions.add(position);
            step.set(MemoryKeys.RERUN_FAILED_TASKS, positions);
        } catch (RuntimeException e) {
            // Best-effort, like the audit entry: it must not replace the task's failure.
            LOGGER.warnf(e, "Recording the rerun position failed for workflow '%s'", sanitize(workflowId.getId()));
        }
    }

    private void putTaskPosition(Map<String, Object> errorOutput, int absoluteIndex) {
        if (workflowId != null && workflowId.getId() != null) {
            errorOutput.put(KEY_FAILED_WORKFLOW_ID, workflowId.getId());
            errorOutput.put(KEY_FAILED_TASK_INDEX, absoluteIndex);
        }
    }

    private String reportFailureToCallerUnguarded(ConversationStep step, ILifecycleTask task, int absoluteIndex, Exception exception) {
        UnaryOperator<String> scrubber = scrubberFor(exception);
        // A refusal that names a vault reference: the entry, which every caller of the
        // conversation reads, gets a generic sentence; the full text is kept beside it
        // for a caller who may read the agent's configuration, and goes to the log.
        RestrictedFailure restricted = restrictedFailure(exception, scrubber);
        String message = restricted == null ? summarizeException(exception, scrubber) : restricted.generic();
        String digestText = RestrictedTaskErrors.digest(task.getId(), message);
        var errorOutput = new LinkedHashMap<String, Object>();
        errorOutput.put("type", "errorDigest");
        errorOutput.put("taskId", task.getId().name());
        errorOutput.put("taskType", task.getType());
        putTaskPosition(errorOutput, absoluteIndex);
        // The classification the streaming task_failed event and the error metric
        // carry, so the non-streaming response can report the same thing.
        errorOutput.put("errorType", classifyError(exception));
        errorOutput.put("text", digestText);
        // The machine-readable half, for the caller's `error` object. The message is
        // the same redacted digest the text carries, never the raw exception.
        LlmFailure failure = LlmFailureClassifier.classify(exception);
        TurnError turnError = TurnError.of(failure, message);
        errorOutput.put(TurnError.KEY_CODE, turnError.code());
        errorOutput.put(TurnError.KEY_RETRYABLE, turnError.retryable());
        if (turnError.retryAfterMs() != null) {
            errorOutput.put(TurnError.KEY_RETRY_AFTER_MS, turnError.retryAfterMs());
        }
        errorOutput.put(TurnError.KEY_MESSAGE, turnError.message());
        int entry = step.getConversationOutput().get(TASK_ERRORS) instanceof List<?> earlier ? earlier.size() : 0;
        if (restricted == null) {
            keepJudgement(step, RestrictedTaskErrors.judged(entry, task.getId()));
        } else {
            String fullText = RestrictedTaskErrors.digest(task.getId(), restricted.full());
            LOGGER.warnf("The agent's configuration stopped a task; its caller is told only that it cannot run. %s", sanitize(fullText));
            keepJudgement(step, RestrictedTaskErrors.stored(entry, fullText, restricted.full()));
        }
        step.addConversationOutputList(TASK_ERRORS, List.of(errorOutput));
        return digestText;
    }

    /** A refused configuration: what every caller reads, and why. */
    private record RestrictedFailure(String generic, String full) {
    }

    /** The full text is for whoever repairs the configuration; it may be longer. */
    private static final int MAX_RESTRICTED_TEXT_LENGTH = 1000;

    /**
     * {@code exception} as a {@link RestrictedFailure}, or {@code null} when its
     * summary may go to every caller. Judged on the raw text:
     * {@link #summarizeException} cuts everything between braces, the reference
     * included, and so leaves neither a readable sentence for a chat user nor the
     * reason for an administrator. The full text is still redacted; only the braces
     * stay.
     */
    private static RestrictedFailure restrictedFailure(Throwable exception, UnaryOperator<String> scrubber) {
        String raw;
        try {
            raw = scrubber.apply(describeFailure(exception));
        } catch (StackOverflowError | RuntimeException failure) {
            raw = exception.getClass().getSimpleName();
        }
        String generic = RestrictedTaskErrors.genericMessage(exception, raw);
        if (generic == null) {
            return null;
        }
        String full = SecretRedactionFilter.redact(FQCN_EXCEPTION.matcher(raw).replaceAll("")).trim();
        return new RestrictedFailure(generic,
                full.length() > MAX_RESTRICTED_TEXT_LENGTH ? full.substring(0, MAX_RESTRICTED_TEXT_LENGTH) + "..." : full);
    }

    /**
     * Keeps what was decided about the {@code taskErrors} entry about to be added:
     * its full text when the entry says only that the configuration cannot run, or
     * that its text is for everyone. See {@link RestrictedTaskErrors}.
     */
    private static void keepJudgement(ConversationStep step, Map<String, Object> judgement) {
        List<Map<String, Object>> kept = new ArrayList<>();
        IData<List<Map<String, Object>>> existing = step.getLatestData(MemoryKeys.RESTRICTED_TASK_ERRORS);
        if (existing != null && existing.getResult() != null) {
            kept.addAll(existing.getResult());
        }
        kept.add(judgement);
        step.set(MemoryKeys.RESTRICTED_TASK_ERRORS, kept);
    }

    /**
     * Creates a concise, sanitized error summary suitable for a client and for LLM
     * consumption. Strips stack traces and URLs, and redacts credentials: this text
     * leaves the server.
     */
    static String summarizeException(Throwable e) {
        return summarizeException(e, UnaryOperator.identity());
    }

    /**
     * {@link #summarizeException(Throwable)} with {@code scrubber} applied before
     * the pattern redaction and the truncation: it removes, by value, the
     * credentials handed to model clients (see {@link ResolvedCredentials}), which
     * a provider may echo in its error and which pattern redaction misses when they
     * carry no recognisable prefix.
     */
    static String summarizeException(Throwable e, UnaryOperator<String> scrubber) {
        try {
            return summarizeUnguarded(e, scrubber);
        } catch (StackOverflowError | RuntimeException failure) {
            // This runs inside the failure handler: whatever the summary trips over
            // must not replace the failure being reported (security review L14).
            return e.getClass().getSimpleName();
        }
    }

    private static String summarizeUnguarded(Throwable e, UnaryOperator<String> scrubber) {
        String msg = scrubber.apply(describeFailure(e));

        // Strip common noise patterns
        msg = msg.replaceAll("https?://[^\\s]+", "[url]");
        msg = msg.replaceAll("at [a-zA-Z0-9.$]+\\([^)]+\\)", "");
        // Fully-qualified exception class names ("dev.langchain4j.exception.
        // ModelNotFoundException: ") — the digest reached the model with these, the
        // very noise it exists to keep out of the context.
        msg = FQCN_EXCEPTION.matcher(msg).replaceAll("");
        // A provider's raw JSON error body: keep only its message.
        msg = replaceJsonErrorBody(msg);
        // Redact before truncating — cutting first can split a secret so the
        // pattern no longer matches, leaving a fragment behind. This text leaves the
        // server: it is in every response and streaming event of a failed turn.
        msg = SecretRedactionFilter.redact(msg).trim();

        if (msg.length() > MAX_ERROR_DIGEST_LENGTH) {
            msg = msg.substring(0, MAX_ERROR_DIGEST_LENGTH) + "...";
        }
        return msg;
    }

    /**
     * The {@code "message":"..."} member of a provider's JSON error body, found by
     * {@link JsonStringField}'s linear scan. It was the regex
     * {@code "message"\s*:\s*"((?:[^"\\]|\\.)*)"}, which recursed once per
     * character: a provider echoing a 2 kB user string into {@code message}
     * overflowed the stack inside this failure handler (security review L14).
     */
    private static final String PROVIDER_ERROR_MESSAGE_KEY = "message";

    /**
     * What actually went wrong, rather than what the outermost wrapper says.
     * <p>
     * A provider rejection reaches this point wrapped — "Streaming chat failed",
     * with the reason three causes down as the provider's raw JSON error body. The
     * summary used to be the wrapper alone, so the one sentence that said why
     * ("`temperature` is deprecated for this model") appeared in no response, event
     * or audit entry, only in the server log. This keeps the outermost message for
     * context and appends the most specific one, pulling {@code message} out of a
     * JSON error body when there is one.
     */
    static String describeFailure(Throwable e) {
        String outer = e.getMessage();
        if (outer == null || outer.isBlank()) {
            outer = e.getClass().getSimpleName();
        }
        String innermost = null;
        Throwable cause = e.getCause();
        for (int depth = 0; cause != null && cause != e && depth < 16; depth++) {
            if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                innermost = cause.getMessage();
            }
            cause = cause.getCause();
        }
        String specific = innermost == null ? null : providerMessage(innermost);
        if (innermost != null && !innermost.equals(specific) && outer.contains(innermost)) {
            // The wrapper already quotes the raw body ("Chat model execution failed:
            // {json}") — swap the body for the message inside it.
            return outer.replace(innermost, specific);
        }
        if (specific == null || outer.contains(specific)) {
            return providerMessage(outer);
        }
        return outer + ": " + specific;
    }

    private static String providerMessage(String message) {
        if (!message.trim().startsWith("{")) {
            return message;
        }
        String raw = JsonStringField.firstRawValue(message, PROVIDER_ERROR_MESSAGE_KEY);
        return raw != null ? raw.replace("\\\"", "\"").replace("\\\\", "\\") : message;
    }

    // ==================== OpenTelemetry ====================

    /**
     * Lazy-initialized OTel tracer. Returns a no-op tracer when OTel SDK is
     * disabled ({@code quarkus.otel.sdk.disabled=true}), ensuring zero overhead in
     * dev/test.
     *
     * <p>
     * Uses {@link GlobalOpenTelemetry} because {@code LifecycleManager} is not
     * CDI-managed — it is instantiated via {@code new} in
     * {@link ai.labs.eddi.engine.runtime.client.workflows.WorkflowStoreClientLibrary}.
     * </p>
     */
    private static volatile Tracer tracer;

    private static Tracer getTracer() {
        if (tracer == null) {
            tracer = GlobalOpenTelemetry.getTracer("eddi.pipeline");
        }
        return tracer;
    }

    // ========================== Error Classification ==========================

    /**
     * Classifies the root cause of an error for metrics, audit, and dashboards.
     * Typed causes are matched across the whole chain first — they are
     * authoritative, so a wrapper's message can never outrank them. Message
     * heuristics are only consulted when no typed cause matches.
     *
     * @return one of: "timeout", "transport", "stack_overflow", "rate_limit",
     *         "content_filter", "unknown"
     */
    static String classifyError(Throwable e) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) {
                return "timeout";
            }
            if (current instanceof ConnectException
                    || current instanceof UnknownHostException) {
                return "transport";
            }
            if (current instanceof StackOverflowError) {
                return "stack_overflow";
            }
        }
        // Substring matching is easily fooled (e.g. "failed after 429ms"), so it only
        // runs once the chain is known to hold no typed cause.
        for (Throwable current = e; current != null; current = current.getCause()) {
            String msg = current.getMessage();
            if (msg == null) {
                continue;
            }
            String lower = msg.toLowerCase();
            if (lower.contains("rate limit") || lower.contains("429") || lower.contains("too many")) {
                return "rate_limit";
            }
            if (lower.contains("content_filter") || lower.contains("content filter")) {
                return "content_filter";
            }
        }
        return "unknown";
    }

    /**
     * Creates a redacted, truncated summary of an exception for audit and SSE
     * events. Unlike {@link #summarizeException(Throwable)} (which sanitizes for
     * LLM consumption at 200 chars), this preserves full detail at 500 chars for
     * admin visibility — URLs and class names are deliberately kept, since the
     * audience is privileged and needs them to diagnose. Credentials are not: they
     * are scrubbed via {@link SecretRedactionFilter}.
     */
    static String summarizeForAudit(Throwable e) {
        return summarizeForAudit(e, UnaryOperator.identity());
    }

    /**
     * {@link #summarizeForAudit(Throwable)} with {@code scrubber} — the by-value
     * removal of the credentials handed to model clients — applied first.
     */
    public static String summarizeForAudit(Throwable e, UnaryOperator<String> scrubber) {
        String msg = scrubber.apply(describeFailure(e));
        // Redact before truncating — cutting first can split a secret so the
        // pattern no longer matches, leaving a fragment behind.
        msg = SecretRedactionFilter.redact(msg);
        // Truncate to 500 chars for safe embedding in JSON/SSE payloads
        return msg.length() > 500 ? msg.substring(0, 500) + "..." : msg;
    }
}
