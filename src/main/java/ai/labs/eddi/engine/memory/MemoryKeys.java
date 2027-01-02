/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import java.util.List;
import java.util.Map;

/**
 * Central registry of well-known memory keys used across the EDDI lifecycle
 * workflow.
 * <p>
 * Tasks should import these constants instead of declaring local string
 * constants. Keys with a dynamic suffix (e.g.
 * "langchain:trace:&lt;type&gt;:&lt;id&gt;") are registered here as plain
 * {@code String} prefixes rather than {@code MemoryKey<T>} constants, because
 * the full key is only known at runtime.
 *
 * @see MemoryKey
 * @see IConversationMemory.IConversationStep
 */
public final class MemoryKeys {

    private MemoryKeys() {
        // non-instantiable
    }

    // ---- Engine / Conversation ----

    /** User input text. Written by the engine, read by InputParserTask. */
    public static final MemoryKey<String> INPUT = MemoryKey.ofPublic("input");

    /** Original (un-normalized) user input. Written by Conversation. */
    public static final MemoryKey<String> INPUT_INITIAL = MemoryKey.of("input:initial");

    /** Normalized user input (after normalizers). Written by InputParserTask. */
    public static final MemoryKey<String> INPUT_NORMALIZED = MemoryKey.of("input:normalized");

    /**
     * What replaces user input that must not be persisted: a client-flagged secret
     * input in the echoed output, and the raw input once a {@code scope: "secret"}
     * property has vaulted it. {@code input:initial} holding exactly this value is
     * how later stages (the audit ledger) know the turn's input was a secret.
     */
    public static final String SECRET_INPUT_PLACEHOLDER = "<secret input>";

    /**
     * What replaces a context value the client marked {@code "secret": true} once
     * its turn has run — in the stored context entry, and wherever the value was
     * copied to during the turn (step data, conversation output, properties, audit
     * entries). Distinct from {@link #SECRET_INPUT_PLACEHOLDER} because that one on
     * {@code input:initial} tells the audit ledger the INPUT was a secret.
     */
    public static final String SECRET_CONTEXT_PLACEHOLDER = "<secret context>";

    // ---- Parser ----

    /**
     * Parsed expression string. Written by InputParserTask, read by
     * RulesEvaluationTask.
     */
    public static final MemoryKey<String> EXPRESSIONS_PARSED = MemoryKey.of("expressions:parsed");

    /**
     * Input-to-expression matches. Written by InputParserTask. Maps each matched
     * user input word to the expression it triggered. Useful for debugging which
     * input produced which expression.
     */
    public static final MemoryKey<List<String>> EXPRESSIONS_MATCHES = MemoryKey.of("expressions:matches");

    /**
     * How sure the parser is of {@link #EXPRESSIONS_PARSED}: the accuracy of the
     * least accurate match that contributed an expression, 0..1 (1 = every
     * contributing word matched as typed; a typo correction, a case mismatch or a
     * phrase fragment lowers it; for a semantic-fallback match it is the similarity
     * score). Absent when nothing was understood. Written by InputParserTask.
     */
    public static final MemoryKey<Double> EXPRESSIONS_CONFIDENCE = MemoryKey.of("expressions:confidence");

    /**
     * Other readings of the input, best first, each as an expression string —
     * stored only when the parser's {@code maxAlternatives} is above 0. Written by
     * InputParserTask.
     */
    public static final MemoryKey<List<String>> EXPRESSIONS_ALTERNATIVES = MemoryKey.of("expressions:alternatives");

    /**
     * {@code true} when the input had more tokens than the parser's
     * {@code maxInputTokens} and only the first ones were parsed. Absent otherwise.
     * Written by InputParserTask.
     */
    public static final MemoryKey<Boolean> EXPRESSIONS_INPUT_TRUNCATED = MemoryKey.of("expressions:inputTruncated");

    /** Extracted intent names. Written by InputParserTask. */
    public static final MemoryKey<List<String>> INTENTS = MemoryKey.ofPublic("intents");

    // ---- Behavior Rules ----

    /** Action strings emitted by behavior rules. Read by most downstream tasks. */
    public static final MemoryKey<List<String>> ACTIONS = MemoryKey.ofPublic("actions");

    // ---- HITL ----

    /**
     * The plan hash a HITL resume was admitted against ({@code HitlPlanHash}).
     * Written by {@code Conversation#resume}; read by {@code LifecycleManager} into
     * the audit entries of the tasks the resume runs. A colon key: not visible to
     * templates.
     *
     * @since 6.8.0
     */
    public static final MemoryKey<String> HITL_PLAN_HASH = MemoryKey.of("hitl:plan_hash");

    // ---- Langchain ----

    /** LLM response text. Written by LlmTask. */
    public static final MemoryKey<String> LANGCHAIN = MemoryKey.ofPublic("langchain");

    /**
     * Prefix for LLM tool-execution trace keys. The full key shape is
     * {@code langchain:trace:<modelType>:<configTaskId>} — LlmTask writes one such
     * key <em>per LLM config task</em> it executes, so consumers must aggregate
     * over all matching keys rather than taking the latest one.
     * <p>
     * Written by LlmTask (executeTask / executeResume); read by LifecycleManager
     * (the {@code task_complete} SSE summary) and by RestToolHistory (replay of
     * persisted conversation snapshots). The literal value is part of the persisted
     * snapshot format and must not be changed.
     * <p>
     * Deliberately does <em>not</em> match the sibling keys
     * {@code langchain:cascade:trace:}, {@code rag:trace:} and
     * {@code rag:httpcall:trace:}.
     *
     * @since 6.1.0
     */
    public static final String LANGCHAIN_TRACE_PREFIX = "langchain:trace:";

    /**
     * Lifecycle task type reported by LlmTask. Used to gate reads of
     * {@link #LANGCHAIN_TRACE_PREFIX} keys, which linger in the conversation step
     * and would otherwise be attributed to every task that runs after the LLM task
     * in the same step.
     *
     * @since 6.1.0
     */
    public static final String TASK_TYPE_LANGCHAIN = "langchain";

    // ---- Audit ledger ----

    /**
     * Fully rendered system message + prompt of the last LLM call in this step.
     * Written by LlmTask (executeTask and executeResume) only when an audit
     * collector is attached; read by LifecycleManager, which gates the ENTIRE
     * {@code llmDetail} block of the audit entry on its presence — a path that
     * calls the model without writing this key produces an audit entry with no LLM
     * evidence at all.
     *
     * @since 6.1.0
     */
    public static final String AUDIT_COMPILED_PROMPT = "audit:compiled_prompt";

    /** Final LLM response text for the audit ledger. Written by LlmTask. */
    public static final String AUDIT_MODEL_RESPONSE = "audit:model_response";

    /**
     * Model that produced the response (the cascade winner when a cascade ran).
     * Written by LlmTask.
     */
    public static final String AUDIT_MODEL_NAME = "audit:model_name";

    /**
     * Turn-total token usage as {@code {inputTokens, outputTokens, totalTokens}}.
     * Accumulated by LlmTask across every LLM call of the step (sub-tasks, cascade
     * steps, tool-loop iterations) — {@code getLatestData} is last-write-wins, so
     * every contributor must read-modify-write. Read by LifecycleManager into
     * {@code llmDetail.tokenUsage}.
     *
     * @since 6.1.0
     */
    public static final String AUDIT_TOKEN_USAGE = "audit:token_usage";

    /**
     * Why the model stopped, when it stopped abnormally: {@code "length"} (cut off
     * at the output-token limit) or {@code "content_filter"} (withheld by the
     * provider). Written by LlmTask only in those two cases; read by the
     * OpenAI-compatible adapter as the response's {@code finish_reason}. Not an
     * {@code audit:} key on purpose — those are withheld from the detailed snapshot
     * the adapter reads.
     */
    public static final String LLM_FINISH_REASON = "llm:finish_reason";

    /**
     * Turn-total tool-execution evidence, shaped {@code {"calls": [ … ]}} where
     * each entry is a tool-trace record augmented with its originating
     * {@code llmTaskId}. Accumulated by LlmTask, read by LifecycleManager into
     * {@code AuditEntry.toolCalls}.
     *
     * @since 6.1.0
     */
    public static final String AUDIT_TOOL_CALLS = "audit:tool_calls";

    /**
     * Turn-total dollar cost ({@code Double}) — configured cascade LLM pricing plus
     * tracked tool cost. Accumulated by LlmTask, read by LifecycleManager into
     * {@code AuditEntry.cost}. Absent when nothing priced ran, which the reader
     * treats as {@code 0.0}.
     *
     * @since 6.1.0
     */
    public static final String AUDIT_COST = "audit:cost";

    /**
     * How much of this step's {@link #AUDIT_COST} has already been charged to the
     * tenant's monthly cost counter ({@code Double}). Written by
     * {@code TurnCostMeter} at every turn-settle point, so a step that settles more
     * than once — a HITL pause settles it part-way, the resume continues
     * accumulating into the same step — is charged only the part not yet metered.
     * <p>
     * Deliberately NOT {@code "audit:cost:..."}: step lookups by key are prefix
     * matches, so a key starting with {@code audit:cost} would be returned by
     * {@code getLatestData(AUDIT_COST)} and read back as the step's cost.
     *
     * @since 6.6.0
     */
    public static final String AUDIT_METERED_COST = "audit:metered_cost";

    /**
     * A tenant cost charge ({@code Double}) that could not be recorded because the
     * quota store was unavailable when the step settled, carried forward until a
     * later settle records it ({@code 0.0} afterwards). Written by
     * {@code TurnCostMeter} on the newest step only — say turns are persisted as
     * appends, so an earlier step would never be rewritten. Undo and redo copy the
     * value of the step they move aside onto the step that becomes current
     * ({@code ConversationMemory.carryPendingCost}), so neither can lose it or
     * revive an older one.
     *
     * @since 6.6.0
     */
    public static final String AUDIT_PENDING_COST = "audit:pending_cost";

    /**
     * Priced spend ({@code Double}) of steps that an undo moved to the redo cache
     * and a new turn then discarded, carried onto that new turn's step by
     * {@code ConversationMemory.startNextStep()}. The money was spent, so the
     * conversation's total — what {@code maxCostPerConversationUsd} is compared
     * against — counts it with the steps' {@link #AUDIT_COST}; without it, say →
     * undo → say reset the conversation's spend.
     * <p>
     * Deliberately NOT {@code "audit:cost:..."}: step lookups by key are prefix
     * matches (see {@link #AUDIT_METERED_COST}).
     *
     * @since 6.7.0
     */
    public static final String AUDIT_DISCARDED_COST = "audit:discarded_cost";

    /**
     * Priced spend ({@code Double}) of the conversations this step delegated to —
     * {@code converse_with_agent} and a {@code create_sub_agent} initial message —
     * charged back onto the delegating step once the callee's turn is over. The
     * callee's own turn already charged the tenant's monthly counter, so this is
     * never metered again ({@code TurnCostMeter} reads {@link #AUDIT_COST} only);
     * it counts towards the delegating conversation's
     * {@code maxCostPerConversationUsd} and a schedule's {@code maxCostPerFire},
     * like {@link #AUDIT_DISCARDED_COST}. Without it a delegation's spend escaped
     * every ceiling of the caller.
     * <p>
     * Deliberately NOT {@code "audit:cost:..."}: step lookups by key are prefix
     * matches (see {@link #AUDIT_METERED_COST}).
     *
     * @since 6.7.0
     */
    public static final String AUDIT_DELEGATED_COST = "audit:delegated_cost";

    /**
     * What of this step's {@link #AUDIT_DELEGATED_COST} was charged for which
     * stored delegation: allowance id to dollars ({@code DelegationCharges}). The
     * delegation's record is kept until a stored conversation carries its entry.
     *
     * @since 6.8.0
     */
    public static final String AUDIT_DELEGATION_CHARGES = "audit:delegation_charges";

    /**
     * On a callee's step, after undo and a new message discarded delegated turns:
     * what those turns spent, allowance id to dollars. Already part of the step's
     * {@link #AUDIT_DISCARDED_COST}; this only says whose it was.
     *
     * @since 6.8.0
     */
    public static final String AUDIT_DISCARDED_DELEGATION_SPEND = "audit:discarded_delegation_spend";

    /**
     * The {@code Idempotency-Key} a settled turn recorded on its step
     * ({@code TurnIdempotencyService.STEP_KEY}).
     */
    public static final String IDEMPOTENCY_KEY = "idempotency:key";

    /**
     * The prefix of a scheduled occurrence's {@code Idempotency-Key}
     * ({@code ScheduleFireExecutor},
     * {@code TurnIdempotencyService.SCHEDULE_KEY_PREFIX}). Such a key names one
     * unit of work for good and is never reused.
     */
    public static final String OCCURRENCE_KEY_PREFIX = "schedule:";

    /**
     * The occurrence keys ({@code List<String>}, see
     * {@link #OCCURRENCE_KEY_PREFIX}) of turns an undo moved off the history, kept
     * on the step that became current
     * ({@code ConversationMemory.carrySettledOccurrences}). An undo edits the
     * transcript, not the world: the turn's tool calls happened, so a retry of the
     * occurrence must still find it done — also after a new message discards the
     * redo cache that holds the undone step. Read by
     * {@code TurnIdempotencyService#isRecordedAtAnyTime}.
     * <p>
     * Deliberately NOT {@code "idempotency:key:..."}: step lookups by key are
     * prefix matches (see {@link #AUDIT_METERED_COST}).
     */
    public static final String SETTLED_OCCURRENCE_KEYS = "idempotency:settled";

    /**
     * How the step's model spend was priced: {@code {calls, unpricedCalls, sources,
     * cacheReadTokens, cacheWriteTokens}}. Deliberately not prefixed
     * {@code audit:cost} — step lookups prefix-match. Copied into the audit entry's
     * {@code llmDetail.pricing}.
     */
    public static final String AUDIT_PRICING = "audit:pricing";

    /**
     * What the step's spend events already reported of the step's accumulated
     * unpriced-call and token totals ({@code unpricedCalls}, {@code inputTokens},
     * {@code outputTokens}), so a pause-and-resume settles only the difference.
     * Exact-key reads only, like {@link #AUDIT_METERED_COST}.
     */
    public static final String AUDIT_SPEND_REPORTED = "audit:spend_reported";

    /**
     * The unpriced-call and token attribution ({@code unpricedCalls},
     * {@code inputTokens}, {@code outputTokens}) of a charge that
     * {@link #AUDIT_PENDING_COST} carries, so the spend event of the settle that
     * finally records it reports the whole amount's attribution. Newest value wins,
     * like the pending cost; an all-zero map is how a recovered charge is recorded.
     */
    public static final String AUDIT_PENDING_SPEND = "audit:pending_spend";

    /**
     * Prefix of the guardrail evidence keys,
     * {@code audit:guardrail:<phase>:<type>}: a {@code List} of {@code {phase,
     * type, action, reason, retryCount, taskId}} records, one per time that
     * guardrail fired this turn. Written by LlmTask, collected by LifecycleManager
     * into {@code AuditEntry.output.guardrails}. Absent when no guardrail is
     * configured or none fired.
     *
     * @since 6.6.0
     */
    public static final String AUDIT_GUARDRAIL_PREFIX = "audit:guardrail:";

    /**
     * Confidence of the accepted cascade step, as a {@code Double}. Written by
     * LlmTask when a model cascade ran; read by LifecycleManager for both the
     * {@code task_complete} SSE summary and {@code llmDetail.confidence}.
     *
     * @since 6.1.0
     */
    public static final String AUDIT_CONFIDENCE = "audit:confidence";

    /**
     * Human-readable description of the winning cascade step
     * ({@code provider/model (step N)}). Written by LlmTask, read by
     * LifecycleManager into {@code llmDetail.cascadeModel}.
     *
     * @since 6.1.0
     */
    public static final String AUDIT_CASCADE_MODEL = "audit:cascade_model";

    // ---- LLM task failure handling ----

    /**
     * Prefix of the step flag {@code llm:fallback:<taskId>} = {@code true}, set
     * when the LLM task served its configured fallback instead of a model answer.
     * The conversation history built for the model skips the assistant turn of a
     * step carrying it, so the model never learns from its own apology.
     */
    public static final String LLM_FALLBACK_PREFIX = "llm:fallback:";

    /**
     * Prefix of the step flag {@code llm:input_withheld:<taskId>} = {@code true},
     * set when an input guardrail of the LLM task blocked the turn's message, or
     * redacted it with a guardrail that does not re-screen history (a
     * {@code classifier}). Every history the engine builds for a model — the
     * message window, the rolling summary's input and the recall tool — replaces
     * that turn's user message (text, attachment extracts and input files) with a
     * placeholder, so a refused message never reaches a model on a later turn.
     * Conversation memory itself keeps the message as the user sent it.
     *
     * @since 6.6.0
     */
    public static final String LLM_INPUT_WITHHELD_PREFIX = "llm:input_withheld:";

    /**
     * Prefix of {@code llm:spend_refused:<taskId>} = {@code {reason, detail}},
     * recorded when the LLM task skipped its model call because a spend limit was
     * already reached ({@code LlmSpendGate}) and served its fallback answer
     * instead. {@code reason} is {@code tenant_budget},
     * {@code tenant_accounting_unavailable}, {@code conversation_ceiling} or
     * {@code delegation_accounting_unavailable}.
     *
     * @since 6.6.0
     */
    public static final String LLM_SPEND_REFUSED_PREFIX = "llm:spend_refused:";

    /**
     * Prefix of {@code llm:error:<taskId>} = {@code {class, message}} (redacted,
     * truncated), recorded when {@code onError: fallback} absorbed a failure.
     */
    public static final String LLM_ERROR_PREFIX = "llm:error:";

    /**
     * Prefix of {@code llm:partial_output:<taskId>}: the text a streamed model call
     * had already sent to the client when it failed. Error detail only — it is in
     * the detailed conversation, never in the outputs the history builder replays
     * to the model.
     *
     * @since 6.7.0
     */
    public static final String LLM_PARTIAL_OUTPUT_PREFIX = "llm:partial_output:";

    // ---- Output ----

    /**
     * Output prefix key. Used for dynamic output keys like "output:text:action".
     */
    public static final String OUTPUT_PREFIX = "output";

    /**
     * Conversation-output key: the positions in the step's {@code output} list that
     * hold what the model said ahead of a gated tool call. It can name the tool and
     * its arguments, so a channel that writes to outsiders leaves it out
     * ({@code EmailReplyThread#textOf}), and so does a group discussion a mail
     * started, whose answer can be mailed; chat clients show it.
     */
    public static final String HITL_NARRATION_OUTPUT_KEY = "hitl:narration";

    /**
     * Quick replies prefix key. Used for dynamic keys like "quickReplies:action".
     */
    public static final String QUICK_REPLIES_PREFIX = "quickReplies";

    /**
     * Output key under which a failed task is reported to the caller —
     * {@code [{type: "errorDigest", taskId, taskType, text}]}. Written by
     * {@code LifecycleManager}; one of the keys a non-detailed response keeps.
     */
    public static final String TASK_ERRORS = "taskErrors";

    /**
     * Step data naming where a stopped turn failed, per failed task:
     * {@code [{workflowId, taskIndex, taskType}]}. Written by
     * {@code LifecycleManager} for every failure that stops a turn, whatever the
     * {@code onFailure} policy or strict-write setting says about the caller-facing
     * {@code taskErrors} digest, so a rerun can restart at the failed task.
     * Internal retry metadata: never part of a response's output.
     */
    public static final MemoryKey<List<Map<String, Object>>> RERUN_FAILED_TASKS = MemoryKey.of("rerun:failedTasks");

    /**
     * Step data with the full text of the {@link #TASK_ERRORS} entries whose
     * caller-facing text is a generic sentence, because the agent's configuration
     * was refused: {@code [{entry, text, message}]}. An entry whose text every
     * caller may read is only marked as judged: {@code [{entry, taskId}]}. Never
     * part of a response; see {@link RestrictedTaskErrors}.
     * <p>
     * Named {@code audit:*} on purpose: a node on an older release, which does not
     * know this key, already withholds that prefix from its detailed view and, for
     * a caller without VIEW on the agent, from its raw read.
     */
    public static final MemoryKey<List<Map<String, Object>>> RESTRICTED_TASK_ERRORS = MemoryKey.of("audit:restricted_task_errors");

    /**
     * Output key saying why a turn's model answer is not a plain complete answer:
     * {@code length} (cut off at the token limit), {@code content_filter} (filtered
     * by the provider) or {@code empty} (the model returned no text). Absent for a
     * normal answer. Written by {@code LlmTask}; one of the keys a non-detailed
     * response keeps, and the {@code finishReason} of the streamed {@code done}
     * event.
     *
     * @since 6.7.0
     */
    public static final String TURN_FINISH_REASON = "finishReason";

    /**
     * {@link #TURN_FINISH_REASON} of a turn whose LLM task, configured to add its
     * answer to the output, got no text from the model.
     *
     * @since 6.7.0
     */
    public static final String TURN_FINISH_REASON_EMPTY = "empty";

    // ---- ApiCalls ----

    /** ApiCalls prefix key. Used for dynamic keys like "httpCalls:callName". */
    public static final String HTTP_CALLS_PREFIX = "httpCalls";

    // ---- Agent version ----

    /**
     * The agent version that ran this step. Written by {@code Conversation} at the
     * end of every step, so a conversation that followed its agent across versions
     * can say which version produced each answer — with or without the audit
     * ledger. At the end, not the start: detailed snapshots list a step's data in
     * insertion order and clients read it by position.
     *
     * @since 6.5.0
     */
    public static final MemoryKey<Integer> AGENT_VERSION = MemoryKey.of("agent:version");

    /**
     * {@code {"from": n, "to": m}} on the first step a conversation ran after
     * moving to another, compatible version of its agent. Absent on every other
     * step.
     * <p>
     * Deliberately not {@code agent:version…}: step lookups match keys by PREFIX
     * ({@code ConversationStep#getLatestData}), so a key starting with
     * {@link #AGENT_VERSION}'s would be returned — and removed — in its place.
     *
     * @since 6.5.0
     */
    public static final MemoryKey<Map<String, Integer>> AGENT_VERSION_CHANGE = MemoryKey.of("agent:switch");

    /**
     * The other versions a step ran on before a rerun on a different one. Absent
     * unless that happened.
     * <p>
     * A rerun overwrites {@link #AGENT_VERSION} but keeps the user's message, which
     * was written to the earlier version. Conversation review shows a step only
     * when every version it ran on had review enabled, so the earlier ones must not
     * be lost. Holds {@link #UNKNOWN_AGENT_VERSION} when the earlier run recorded
     * none. Not {@code agent:version…}, for the reason
     * {@link #AGENT_VERSION_CHANGE} gives.
     *
     * @since 6.8.0
     */
    public static final MemoryKey<List<Integer>> AGENT_VERSIONS_BEFORE_RERUN = MemoryKey.of("agent:rerunOf");

    /**
     * Stands for "ran on a version nobody recorded" in
     * {@link #AGENT_VERSIONS_BEFORE_RERUN}. Versions start at 1, so no
     * configuration ever answers for it.
     *
     * @since 6.8.0
     */
    public static final int UNKNOWN_AGENT_VERSION = 0;

    // ---- Properties ----

    /** Context prefix key. Used for dynamic keys like "context:output". */
    public static final String CONTEXT_PREFIX = "context";

    /** Extracted properties. Written by PropertySetterTask. */
    public static final MemoryKey<List<?>> PROPERTIES_EXTRACTED = MemoryKey.ofPublic("properties:extracted");

    // ---- Attachments (Multimodal) ----

    /**
     * Binary attachment references for the current step. Stored as
     * {@code List<Attachment>} metadata references — never inline base64. Written
     * by the REST layer on multipart upload, read by LlmTask for multimodal LLM
     * forwarding and by ContentTypeMatcher for routing.
     *
     * @since 6.0.0
     */
    public static final MemoryKey<List<?>> ATTACHMENTS = MemoryKey.ofPublic("attachments");

    /**
     * Human-readable notes for attachments that were dropped, skipped, or failed to
     * resolve/forward this turn (unresolvable stored ref, per-turn cap reached,
     * capability gate, oversize). Non-public — surfaced to the LLM as a note and
     * available for audit, never silently discarded.
     *
     * @since 6.1.0
     */
    public static final MemoryKey<List<String>> ATTACHMENT_ERRORS = MemoryKey.of("attachments:errors");

    /**
     * Text extracted from attachments this turn (PDF text-fallback, inlined text
     * documents), one entry per attachment as {@code "fileName: <text>"}.
     * Non-public — stitched into that turn's user message when history is rebuilt
     * so later turns retain the content, while the visible transcript stays clean.
     *
     * @since 6.1.0
     */
    public static final MemoryKey<List<String>> ATTACHMENT_EXTRACTS = MemoryKey.of("attachments:extracts");

    /**
     * Files this conversation shared with another conversation this turn, one row
     * per file: {@code fileName}, {@code targetAgentId} and {@code reason}
     * ({@code ShareResult.toStepRecords}). Never a storage reference. Non-public —
     * written by the tool that shared, for audit and the detailed view.
     *
     * @since 6.7.0
     */
    public static final MemoryKey<List<Map<String, String>>> ATTACHMENTS_SHARED = MemoryKey.of("attachments:shared");

    /**
     * What the numbers of the conversation's attachment list stand for, in order
     * ({@code ConversationListing.Entry#key}), as {@link AttachmentListings} keeps
     * it: on every step that added a number; blank for a number two files got.
     * Internal bookkeeping: non-public, never sent to a model, and left out of
     * every conversation read.
     *
     * @since 6.8.0
     */
    public static final MemoryKey<List<String>> ATTACHMENTS_NUMBERING = MemoryKey.of("attachments:numbering");

    /**
     * Documents too large to send whole that this turn sent as a card, or whose
     * background processing changed state since the last turn: one row per
     * document, with {@code storageRef} (the root, which the conversation's
     * {@link #ATTACHMENTS} already names), {@code fileName}, {@code state}
     * ({@code not_started}, {@code queued}, {@code running}, {@code ready},
     * {@code partial}, {@code failed}, {@code cancelled} or {@code unavailable}),
     * {@code pagesDone} and {@code pagesTotal} (absent while unknown). Written by
     * {@code AttachmentForwarder}; a later turn reads the newest row per document
     * to tell when processing finished ({@code large.onReady: NOTE}). Non-public.
     *
     * @since 6.8.0
     */
    public static final MemoryKey<List<Map<String, Object>>> ATTACHMENTS_PROCESSING = MemoryKey.of("attachments:processing");

    /**
     * Conversations {@code converseWithAgent} started from this conversation on
     * this step, by id. Server-written, so it is what proves a model-supplied
     * {@code conversationId} is one this conversation created: only such a
     * conversation may receive this conversation's files. Written only when the
     * agent's {@code documents.sharing.delegation} is on. Non-public.
     *
     * @since 6.7.0
     */
    public static final MemoryKey<List<String>> DELEGATIONS_STARTED = MemoryKey.of("delegation:started");

    // ---- Dynamic agents ----

    /**
     * Agent ids created by {@code create_sub_agent} during this conversation,
     * cumulative across turns. Written by {@code DynamicAgentToolsProvider}, read
     * back by its own seeding pass (so {@code maxCreatedAgentsPerDiscussion} bounds
     * the conversation rather than a single turn) and by
     * {@code GroupLifecycleOps#propagateDynamicAgentTracking}, which folds it into
     * the group's tracking for ephemeral cleanup.
     */
    public static final String DYNAMIC_CREATED_AGENT_IDS = "dynamic:created_agent_ids";

    /**
     * Agent ids the creating model asked to keep past the discussion
     * ({@code retain=true}). Exempt from ephemeral cleanup under the
     * {@code AGENT_DECIDES} lifecycle policy.
     */
    public static final String DYNAMIC_RETAINED_AGENT_IDS = "dynamic:retained_agent_ids";

    /**
     * Agent ids torn down by {@code teardown_agent} during this conversation.
     * Subtracted from {@link #DYNAMIC_CREATED_AGENT_IDS} when seeding, so a
     * teardown frees a {@code maxCreatedAgentsPerDiscussion} slot instead of the id
     * reappearing on the next turn's seed, and applied to the group's tracking by
     * {@code GroupLifecycleOps#propagateDynamicAgentTracking}.
     * <p>
     * A plain {@code String} rather than a {@code MemoryKey}: these three are read
     * positionally out of a serialized snapshot's step data by the group layer,
     * which sees keys as strings and never resolves a typed {@code MemoryKey}.
     */
    public static final String DYNAMIC_TORN_DOWN_AGENT_IDS = "dynamic:torn_down_agent_ids";

    // ---- Agent Health ----

    /**
     * The id of the turn execution that ran this step ({@code String}, a UUID) —
     * part of the Agent Health turn row's key. Written by {@code Conversation} at
     * the end of the step's first execution, only when absent: a HITL resume and a
     * rerun continue the same step and keep it, so their row replaces the earlier
     * one, while a say after an undo runs on a new step and gets a new id. At the
     * end, not the start, for the reason {@link #AGENT_VERSION} gives. Internal:
     * not in the simple conversation snapshot.
     *
     * @since 6.7.0
     */
    public static final String HEALTH_EXECUTION_ID = "health:execution_id";

    /**
     * The execution ids ({@code List<String>}) of the steps an undo moved to the
     * redo cache and this step's turn then discarded — the Agent Health rows the
     * recorder marks {@code discarded}. Written by {@code Conversation} on the new
     * step, at its end; the counterpart of {@link #AUDIT_DISCARDED_COST}. Absent on
     * every other step.
     *
     * @since 6.7.0
     */
    public static final String HEALTH_DISCARDED_EXECUTIONS = "health:discarded_executions";

    /**
     * Every failed LLM attempt of this step, recovered or not ({@code List<Map>} of
     * {@code {class, model, recovery}}): {@code class} a {@code FailureClass} name,
     * {@code model} the model when known, and {@code recovery} what the engine did
     * next — {@code retry} (same model again), {@code cascade} (escalated, or an
     * earlier step's answer served), {@code fallback} ({@code onError: fallback})
     * or {@code none}. Written by the LLM task's recovery path
     * ({@code LlmFailureRecords}), at most {@code LlmFailureRecords.MAX_RECORDS}
     * entries; read by Agent Health. Without it a retried or cascaded failure left
     * no trace on the step — only untagged counters. Holds no message text.
     *
     * @since 6.7.0
     */
    public static final String HEALTH_LLM_FAILURES = "health:llm_failures";

    /**
     * The outcome the agent's model claimed for its session on this step
     * ({@code String}: {@code RESOLVED}, {@code ESCALATED}, {@code DEFLECTED} or
     * {@code FAILED}) — written by the {@code report_conversation_outcome} tool,
     * the last call of the turn winning; read by Agent Health into the turn row,
     * where the session's last claim counts as weak, {@code self_reported}
     * evidence. Holds no text. Internal: not in the simple conversation snapshot.
     *
     * @since 6.7.0
     */
    public static final String HEALTH_SELF_REPORTED_OUTCOME = "health:self_reported_outcome";
}
