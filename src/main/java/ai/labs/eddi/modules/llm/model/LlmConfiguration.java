/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import ai.labs.eddi.configs.apicalls.model.PostResponse;
import ai.labs.eddi.configs.apicalls.model.PreRequest;
import ai.labs.eddi.configs.groups.model.HandoffPolicies;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.modules.llm.guardrails.ToolResultGuardrailConfig;
import ai.labs.eddi.modules.output.model.QuickReply;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified configuration for LlmTask supporting both legacy and declarative
 * agent modes.
 *
 * <p>
 * <strong>Legacy Mode (Backward Compatible):</strong>
 * </p>
 *
 * <pre>{@code
 * {
 * "tasks": [
 * {
 * "actions": ["help"],
 * "type": "openai",
 * "parameters": {
 * "systemMessage": "You are helpful",
 * "addToOutput": "true"
 * }
 * }
 * ]
 * }
 * }</pre>
 *
 * <p>
 * <strong>Declarative Agent Mode (Enhanced):</strong>
 * </p>
 *
 * <pre>{@code
 * {
 * "tasks": [
 * {
 * "actions": ["help"],
 * "type": "openai",
 * "parameters": {
 * "systemMessage": "You are helpful"
 * },
 * "enableBuiltInTools": true,
 * "builtInToolsWhitelist": ["calculator", "websearch"],
 * "maxBudgetPerConversation": 1.0
 * }
 * ]
 * }
 * }</pre>
 */
public record LlmConfiguration(@JsonProperty("tasks") List<Task> tasks) {

    /**
     * Task configuration supporting both simple chat and advanced agent features.
     * The task automatically switches to agent mode when tools are configured.
     *
     * <p>
     * Historical note: this class used to declare {@code enableParallelExecution}
     * and {@code parallelExecutionTimeoutMs}. Neither was ever read — the tool loop
     * in {@code AgentOrchestrator} dispatches through
     * {@code ToolExecutor.execute(ToolExecutionRequest, memoryId)} one call at a
     * time, and the reflection-based parallel machinery they were meant to switch
     * on took an {@code (instance, Method, Object[])} triple that no live dispatch
     * path can produce (MCP and A2A tools have no Java {@code Method} at all). Both
     * were removed along with that machinery rather than wired. Stored
     * configurations that still carry either key remain valid: every mapper that
     * deserializes an LLM configuration is built from
     * {@code SerializationCustomizer.configureObjectMapper}, which sets
     * {@code FAIL_ON_UNKNOWN_PROPERTIES=false}, so the leftover keys are ignored on
     * read and dropped on the next write.
     * </p>
     */
    public static class Task {
        /**
         * The {@code conversationHistoryLimit} a task gets when its config does not set
         * one.
         */
        public static final int DEFAULT_CONVERSATION_HISTORY_LIMIT = 10;

        // === Core Configuration (Required) ===

        /** Actions that trigger this task */
        private List<String> actions;

        /** Task identifier */
        private String id;

        /** Model type (e.g., "openai", "anthropic", "gemini") */
        private String type;

        /** Optional description */
        private String description;

        // === Legacy Parameters (Backward Compatible) ===

        /** Pre-request processing */
        private PreRequest preRequest;

        /** Task parameters (systemMessage, prompt, logSizeLimit, etc.) */
        private Map<String, String> parameters;

        /** Name for storing response object in memory */
        private String responseObjectName;

        /** Name for storing response metadata in memory */
        private String responseMetadataObjectName;

        /** Post-response processing */
        private PostResponse postResponse;

        // === Agent Mode Features (Optional - triggers agent mode when set) ===

        /**
         * Legacy. The entries are NOT resolved: HTTP call tools are discovered from the
         * workflow ({@code enableHttpCallTools}). A non-empty list only switches the
         * task into agent mode.
         */
        private List<String> tools;

        /**
         * Remote A2A agents to consume as tools. Each entry defines an A2A-compliant
         * agent whose skills become available as tool calls.
         */
        private List<A2AAgentConfig> a2aAgents;

        /**
         * Enable built-in tools (calculator, web search, datetime, etc.) Default: false
         * (opt-in for security)
         */
        private Boolean enableBuiltInTools = false;

        /**
         * Auto-discover httpcall extensions from the workflow and expose them as tools.
         * Default: true — agents automatically get tools for all httpcalls in their
         * workflow.
         */
        private Boolean enableHttpCallTools = true;

        /**
         * Auto-discover mcpcalls extensions from the workflow and expose their tools to
         * the LLM agent. Default: true — agents automatically get tools for all
         * mcpcalls configs in their workflow, filtered by whitelist/blacklist.
         */
        private Boolean enableMcpCallTools = true;

        /**
         * Whitelist of specific tools to enable. Built-in options: "calculator",
         * "datetime", "websearch", "dataformatter", "webscraper", "textsummarizer",
         * "pdfreader", "weather", "fetch_page" (alias "fetch_tool_response_page").
         * Context-bound keys: "usermemory", "conversationRecall", "artifacts",
         * "group_tasks", "evidence" and the dynamic-agent tools "create_sub_agent",
         * "converse_with_agent", "find_agents_by_capability", "recruit_agent",
         * "teardown_agent", "delegate_to_group". See docs/langchain.md.
         */
        private List<String> builtInToolsWhitelist;

        /**
         * Tool loading strategy for token efficiency with large tool sets.
         * <ul>
         * <li>{@code EAGER} (default) — all tools sent to LLM in every request</li>
         * <li>{@code LAZY} — only a discover_tools meta-tool is sent initially; the LLM
         * calls it to discover available tools, which are then injected for subsequent
         * iterations</li>
         * </ul>
         *
         * @since 6.0.0
         */
        private ToolLoadingStrategy toolLoadingStrategy = ToolLoadingStrategy.EAGER;

        /**
         * Under {@link ToolLoadingStrategy#LAZY}: the most tools one discovery call
         * returns, and the most lazily-loaded tools active on a request at once. When a
         * discovery would exceed it, the tools loaded longest ago are unloaded (never
         * the ones that discovery returned, {@code discover_tools} or tools that are
         * not lazily managed) and the discovery result names them. Default: 20; not
         * positive means 20.
         *
         * @since 6.0.0
         */
        private int maxToolsInContext = 20;

        /**
         * Which tool sources {@link ToolLoadingStrategy#LAZY} hides behind
         * {@code discover_tools}: any of {@code builtin}, {@code http}, {@code mcp},
         * {@code a2a}. A source not listed is sent in full on every request, as with
         * {@code EAGER}. Ignored unless the strategy is {@code LAZY}.
         * <p>
         * <b>A default, not a switch:</b> {@code null} or empty means
         * {@code ["builtin"]}, which is exactly the LAZY behaviour from before this
         * field existed — so a stored config is unchanged. Unknown entries are ignored
         * with a WARN.
         *
         * @since 6.7.0
         */
        private List<String> lazySources;

        /**
         * How long a tool that {@code discover_tools} activated stays in the request
         * under {@link ToolLoadingStrategy#LAZY}: {@code turn} (until the turn ends,
         * across cascade steps and approval pauses) or {@code conversation} (carried
         * into later turns of the same conversation, at most {@link #maxToolsInContext}
         * of them). The activated names are kept in conversation memory, never in the
         * task.
         * <p>
         * <b>A default, not a switch:</b> {@code null} means {@code turn}.
         *
         * @since 6.7.0
         */
        private String lazyRetention;

        /**
         * Maximum conversation turns to include in context. -1 = unlimited, 0 = none,
         * default = {@link #DEFAULT_CONVERSATION_HISTORY_LIMIT}
         */
        private Integer conversationHistoryLimit = DEFAULT_CONVERSATION_HISTORY_LIMIT;

        // === Conversation Window Management (Strategy 1: Token-Aware Window) ===

        /**
         * Maximum token budget for conversation history (excluding system prompt). When
         * set (> 0), replaces step-count-based conversationHistoryLimit with
         * token-aware packing. -1 = unlimited (use conversationHistoryLimit instead).
         * Default: -1 (backward compatible — uses step count).
         */
        private Integer maxContextTokens = -1;

        /**
         * Number of opening conversation steps to always include regardless of window
         * position. These steps typically contain the user's initial requirements and
         * goals. 0 = no anchoring. Default: 2. Only applies when maxContextTokens is
         * set (token-aware mode).
         */
        private Integer anchorFirstSteps = 2;

        // === Conversation Window Management (Strategy 2: Rolling Summary) ===

        /**
         * Rolling conversation summary configuration. When enabled, older turns are
         * compressed into a running summary and injected into the system message,
         * keeping the recent window verbatim. A built-in {@code conversationRecall}
         * tool allows the LLM to drill back into summarized turns.
         */
        private ConversationSummaryConfig conversationSummary;

        /**
         * Cross-turn tool context: a bounded digest of this task's tool calls in
         * earlier turns, added to the system message next to the rolling summary. Null
         * is off (the prompt is unchanged); see {@link ToolContextConfig}.
         */
        private ToolContextConfig toolContext;

        // === RAG Configuration (Phase 8c) ===

        /**
         * Explicit knowledge base references. Each entry names a KB from the workflow
         * and optionally overrides retrieval parameters.
         *
         * Resolution: at execution time, the RagContextProvider discovers all RAG steps
         * from the workflow (WorkflowTraversal), then matches by name.
         *
         * Example JSON: "knowledgeBases": [ { "name": "product-docs", "maxResults": 5,
         * "minScore": 0.7 }, { "name": "faq", "maxResults": 3 } ]
         */
        private List<KnowledgeBaseReference> knowledgeBases;

        /**
         * Convenience flag: auto-discover all RAG steps from the workflow. Only used
         * when knowledgeBases is null/empty. Default: false (explicit wiring
         * preferred).
         */
        private Boolean enableWorkflowRag = false;

        /**
         * Default retrieval parameters when using enableWorkflowRag=true. Ignored when
         * knowledgeBases is set (each reference has its own overrides).
         */
        private RagDefaults ragDefaults;

        /**
         * Zero-infrastructure RAG: name of an httpCall in the workflow to execute
         * before the LLM call. The httpCall's response is injected as context into the
         * system message. Needs no vector store.
         */
        private String httpCallRag;

        /**
         * Maximum number of characters of retrieved RAG context that may be appended to
         * the system prompt, per retrieval block (vector-store RAG and httpCall RAG are
         * capped independently).
         * <p>
         * {@code maxContextTokens} deliberately excludes the system prompt, so nothing
         * used to bound this: {@code enableWorkflowRag} across N knowledge bases
         * concatenated every chunk from every matched KB, and the serialized httpCall
         * RAG response was appended whole ({@code toolResponseLimits} does not apply to
         * it). The prompt then grew until the provider rejected the request.
         * <p>
         * {@code -1} (or {@code 0}) disables the cap and restores the previous
         * unbounded behavior. Default: 20000.
         */
        private Integer maxRagContextChars = 20000;

        /**
         * Whether retrieved context (vector-store and httpCall RAG) is wrapped in a
         * provenance envelope that marks it as data, not instructions, before it is
         * appended to the system prompt. Null or {@code true} = marked (default);
         * {@code false} appends the retrieved text bare, as before.
         */
        private Boolean markRagProvenance;

        /**
         * Hard ceiling on the assembled system prompt, in characters, applied after all
         * RAG context, counterweight, identity-masking and response-format blocks have
         * been appended. This is the last line of defence for a prompt that grows from
         * sources the agent designer does not directly author.
         * <p>
         * {@code -1} (default) leaves the assembled prompt untouched — the
         * designer-authored prompt is under their own control, so only opt in when the
         * deployment needs a hard bound.
         */
        private Integer maxSystemPromptChars = -1;

        /**
         * Retry configuration for LLM calls.
         *
         * @see ai.labs.eddi.configs.shared.RetryConfiguration
         */
        private RetryConfiguration retry;

        // === Budget & Cost Control ===

        /**
         * Maximum TOOL budget per conversation, in dollars. Covers per-call tool prices
         * only — LLM token spend is governed separately and per run by the model
         * cascade's {@code maxCostPerRun}. Enforced unless {@link #enforceBudget} (or
         * the deployment-wide fallback) turns enforcement off.
         */
        private Double maxBudgetPerConversation;

        /**
         * Enforce {@link #maxBudgetPerConversation}. Defaults to the deployment-wide
         * {@code eddi.tools.budget.enforce-by-default} property, itself {@code true}.
         * <p>
         * This is an opt-<em>out</em>: a configured ceiling refuses the tool call that
         * would follow the one crossing it. Set {@code false} to keep the ceiling
         * advisory — cost is still tracked and reported, nothing is refused — and the
         * engine names the task once in a WARN so an advisory ceiling is a visible
         * decision. (Before 6.6.0 this was an opt-in and the deployment key was not
         * declared, so every stored ceiling was advisory: security review 2026-10-15,
         * finding M8.)
         */
        private Boolean enforceBudget;

        /**
         * Per-call tool prices in USD, overriding
         * {@code ToolCostTracker.DEFAULT_TOOL_PRICES}. Keyed on the canonical built-in
         * slug (the same tokens as {@code builtInToolsWhitelist}), or on an individual
         * dispatch name for finer control — a dispatch-name entry wins over a slug
         * entry for the same call. Negative values are clamped to 0.0; a save above the
         * operator's maximum is refused.
         */
        private Map<String, Double> toolPricing;

        /**
         * Input price per 1M tokens in USD for this task's model calls. Null =
         * unpriced, contributing $0 to the tracked conversation cost. Applies to
         * non-cascade calls; a cascade run prices its steps via {@code modelCascade}'s
         * own {@code inputPricePer1M}/{@code outputPricePer1M} (steps may target
         * different models, so task-level prices are not inherited).
         */
        private Double inputPricePer1M;

        /**
         * Output price per 1M tokens in USD. Same semantics as
         * {@link #inputPricePer1M}.
         */
        private Double outputPricePer1M;

        /**
         * Cache and long-context prices for this task's model (docs/model-pricing.md).
         * Null = from the catalog.
         */
        private ModelPricing pricing;

        /** Enable cost tracking */
        private Boolean enableCostTracking = true;

        // === Performance Features ===

        /** Enable tool result caching */
        private Boolean enableToolCaching = true;

        /** Enable rate limiting for tools */
        private Boolean enableRateLimiting = true;

        /** Default rate limit (calls per minute) */
        private Integer defaultRateLimit = 100;

        /** Per-tool rate limits */
        private Map<String, Integer> toolRateLimits;

        /**
         * Per-subject, per-window caps on tool calls, counted across conversations —
         * see {@link ToolQuotaConfig}. Absent means no quota.
         *
         * @since 6.5.0
         */
        private ToolQuotaConfig toolQuotas;

        /**
         * What a streaming client may be told about a call of each tool, keyed by tool
         * name (like {@code toolQuotas}, the name the model invoked wins over the
         * built-in slug): a static label and the values of a few allow-listed top-level
         * arguments - see {@link ToolDisplayConfig}. Absent means a streamed tool call
         * carries the tool name and call id only.
         *
         * @since 6.5.0
         */
        private Map<String, ToolDisplayConfig> toolDisplay;

        /**
         * Cross-team handoff: the teams this agent may file tasks into through the
         * {@code handoff_to_team} tool. Absent means the tool is never assembled. A
         * target only receives when its own {@code handoffConfig.accept} lists this
         * agent (two-sided consent) — see {@code docs/team-handoff.md}.
         *
         * @since 6.7.0
         */
        private HandoffPolicies.TeamHandoffConfig teamHandoff;

        /**
         * Limits for the agent-operations tools ({@code read_team_scorecard},
         * {@code propose_team_budget_raise}, {@code propose_team_budget_transfer},
         * {@code schedule_followup}). The tools themselves are off unless their keys
         * ({@code team_scorecard}, {@code propose_team_budget},
         * {@code schedule_followup}) are named in {@code builtInToolsWhitelist}; this
         * only tunes their caps. See {@link AgentOpsConfig}.
         *
         * @since 6.7.0
         */
        private AgentOpsConfig agentOps;

        /**
         * How this task treats PDF documents: structure, splitting into units, sharing
         * with other agents, the library, large documents. Absent means today's
         * behaviour. Every key is nullable (unset = the deployment default
         * {@code eddi.documents.defaults.<path>}); a key that is not available in this
         * version is refused at save. See {@link DocumentsConfig} and
         * {@code docs/langchain.md} for which keys are available.
         *
         * @since 6.8.0
         */
        private DocumentsConfig documents;

        /**
         * Wall-clock ceiling, in milliseconds, on a single tool execution. Default:
         * 120000 (two minutes).
         * <p>
         * Every tool call the model makes — built-in, http, MCP, A2A, dynamic, memory
         * and recall alike — runs through the same
         * {@code ToolExecutionService.executeToolWrapped} pipeline, whose execution
         * step had no time bound at all: a tool that never returns held the
         * conversation turn open forever. This is that bound.
         * <p>
         * When it expires the call is abandoned (its worker is cancelled and
         * interrupted) and the MODEL is handed an error result, exactly as it is for a
         * rate-limited call, so it can apologise, try a different tool or answer
         * without one. The turn itself does not fail, nothing is cached and nothing is
         * charged for the abandoned call.
         * <p>
         * The default sits deliberately far above the transport timeouts the tool
         * sources set for themselves ({@code mcp.timeoutMs} and {@code a2a.timeoutMs}
         * default to 30000 each), so those keep reporting their own, more specific
         * errors and this only ever fires on a genuine hang.
         * <p>
         * Set {@code -1} (or {@code 0}) to disable the bound entirely and restore the
         * unbounded behaviour this field replaced; the call then runs inline on the
         * pipeline thread, as it did before this field existed.
         * <p>
         * A human-approval pause is never on this clock. A gated tool call does not
         * enter the execution pipeline at all — {@code ToolLoopRunner} throws
         * {@code ToolApprovalRequiredException} before it — and the resumed call is
         * timed from the moment it actually starts running, not from when it was
         * requested.
         *
         * @since 6.4.1
         */
        private Integer defaultToolTimeoutMs = 120_000;

        /**
         * Per-tool execution timeouts in milliseconds, overriding
         * {@link #defaultToolTimeoutMs} for individual tools.
         * <p>
         * Keyed exactly like {@link #toolRateLimits}: an entry under the dispatch name
         * the model invoked ({@code searchNews}) wins over one under the canonical
         * built-in slug ({@code websearch}), which in turn wins over the task default.
         * A slug entry therefore covers every {@code @Tool} method of that built-in.
         * <p>
         * As with {@link #defaultToolTimeoutMs}, {@code -1} (or {@code 0}) means no
         * bound — the way to exempt one deliberately long-running tool without
         * unbounding every other tool on the task.
         *
         * @since 6.4.1
         */
        private Map<String, Integer> toolTimeoutsMs;

        /**
         * Per-tool cache partitioning, keyed by tool name. Recognized values are
         * {@code "user"} (default), {@code "conversation"} and {@code "global"} — see
         * the {@code ToolCacheScope} enum for the authoritative list.
         * <p>
         * A cached tool result is only ever served back inside its own partition, so
         * the default keeps one authenticated user's result away from every other user.
         * Set a tool to {@code "global"} ONLY when its result depends purely on its
         * arguments and never on who is asking — that is the explicit, per-tool opt-in
         * to cross-user reuse.
         *
         * @since 6.1.0
         */
        private Map<String, String> toolCacheScopes;

        /**
         * Default cache partition for tools without a {@link #toolCacheScopes} entry.
         * Unset, blank or unrecognized values mean {@code "user"}.
         *
         * @since 6.1.0
         */
        private String defaultToolCacheScope;

        /**
         * Maximum number of tool-calling loop iterations before forcing a final answer
         * (default 10, engine ceiling 100 — a larger value is clamped and logged).
         * <p>
         * Bounds <em>rounds</em> only: one model response can request any number of
         * calls. {@link #maxToolCallsPerIteration} and {@link #maxToolCallsPerTurn}
         * bound the calls themselves.
         */
        private Integer maxToolIterations;

        /**
         * Most tool calls executed from a single model response (default 20). Calls
         * beyond the cap are not executed: each is answered with a {@code NOT_EXECUTED}
         * result telling the model the limit was reached, so the provider's
         * one-result-per-call rule still holds and the model can answer with what it
         * has. {@code -1} (or {@code 0}) removes the cap.
         * <p>
         * Without it, {@code maxToolIterations} was the only bound and a model that
         * answered with fifty parallel calls in one response had all fifty executed.
         */
        private Integer maxToolCallsPerIteration;

        /**
         * Most tool calls executed across a whole turn — every iteration of the tool
         * loop, including the iterations a HITL resume continues (default 100). Refused
         * calls are answered as for {@link #maxToolCallsPerIteration}. {@code -1} (or
         * {@code 0}) removes the cap.
         */
        private Integer maxToolCallsPerTurn;

        /**
         * What the tool loop does when the model re-sends a tool call that already
         * failed identically. Null means the guard is <strong>enabled with its
         * defaults</strong>; see {@link ToolRepeatGuardConfig}. Set {@code {"enabled":
         * false}} to turn it off.
         *
         * @since 6.5.0
         */
        private ToolRepeatGuardConfig toolRepeatGuard;

        /**
         * Aggregate token ceiling for the <em>in-turn tool-call context</em>: every
         * {@code AiMessage} that carries tool-execution requests together with its
         * {@code ToolExecutionResultMessage}s, accumulated across all iterations of the
         * tool-calling loop (and across a HITL pause, which replays the same
         * transcript).
         * <p>
         * Conversation history is deliberately NOT counted here — it is already
         * governed by {@link #maxContextTokens} / {@link #conversationHistoryLimit},
         * and nothing in this guard may ever drop a system, user or assistant-prose
         * message.
         * <p>
         * When the accumulated tool traffic exceeds this ceiling, the OLDEST complete
         * tool exchange — the requesting {@code AiMessage} <em>together with all of its
         * results</em> — is dropped before the next model call, repeatedly, until the
         * traffic fits or only the most recent exchange remains. The most recent
         * exchange is never dropped, so a single oversized tool result still reaches
         * the model exactly as it does today; use {@link #toolResponseLimits} for that
         * case.
         * <p>
         * Default: 60000 — high enough that no ordinary tool-using turn is touched, low
         * enough to keep a runaway loop inside a 128k context window once the system
         * prompt, the conversation history and the model's own completion are added.
         * Set {@code -1} (or {@code 0}) to disable the guard entirely and restore the
         * pre-6.1 unbounded behaviour.
         *
         * @since 6.1.0
         */
        private Integer maxToolContextTokens = 60_000;

        /**
         * Whether an outgoing chat request may carry an API-level JSON response format
         * when {@code convertToObject=true}. One of {@code "auto"} (default),
         * {@code "on"} or {@code "off"}.
         * <p>
         * {@code auto} defers to the built-in provider matrix in
         * {@link ai.labs.eddi.modules.llm.capability.JsonResponseFormatPolicy}, which
         * also knows which providers reject JSON mode when the same request carries
         * tool specifications. {@code on} forces the format onto every request of this
         * task — the escape hatch for a provider or OpenAI-compatible gateway the
         * built-in table does not know yet, and it bypasses the with-tools guard.
         * {@code off} keeps enforcement prompt-only.
         * <p>
         * This never changes the model instance, only the request, so two tasks that
         * differ only here still share one cached model.
         *
         * @since 6.1.0
         */
        private String jsonResponseFormat;

        /**
         * Fields of the parsed {@code convertToObject} reply that must hold a non-blank
         * string — top-level ({@code htmlResponseText}) or dotted
         * ({@code answer.text}). A missing, non-string or blank ({@code ""}) value is a
         * shape violation (outcome {@code schema_mismatch}), the shortcut for "an empty
         * bubble is not an answer" without writing a {@code responseSchema}. Null or
         * empty (default) checks nothing; it is independent of
         * {@code responseValidation.enabled}.
         *
         * @since 6.6.0
         */
        private List<String> nonBlankFields;

        /**
         * The top-level property of a {@code convertToObject} reply whose string value
         * streams to the client while the model writes it — e.g. {@code "answer"} of
         * <code>{"answer": "...", "analysis": {...}}</code>. Only that value's decoded
         * text is sent as tokens; everything else is held back, and the complete reply
         * goes through the usual parse, validation and {@code postResponse} unchanged.
         * One exception: a tool round without an API-level JSON format still streams
         * its interim commentary (the prose around its JSON), as it does without this
         * setting — it does not suppress that prose — except on a task with
         * {@code addToOutput: "false"}, where that commentary never streamed and still
         * does not. With it, {@code addToOutput: "false"} no longer suppresses the
         * field (the streamed text is a live preview the final snapshot reconciles),
         * and the reply is never streamed as raw JSON. Requires
         * {@code convertToObject: "true"}; not with {@code answerMode: "tool"}.
         * <p>
         * Kind of absence: a <b>switch</b> — null (every stored config) streams exactly
         * as before.
         *
         * @since 6.7.0
         */
        private String streamTextField;

        // === Structured answers through a terminal reply tool (answerMode) ===

        /**
         * How a {@code convertToObject} task's answer reaches EDDI. {@code "text"}
         * (also what null means — every stored config) keeps today's behaviour: the
         * model writes the JSON object as its reply text. {@code "tool"} adds one
         * synthetic tool ({@link #answerToolName}, default {@code reply}) whose
         * parameters are the {@code responseSchema}; the model answers by calling it,
         * so the answer is enforced by the provider's function-calling machinery — the
         * path that works with tools on Gemini, Anthropic and Bedrock, where JSON mode
         * does not.
         * <p>
         * Valid only with {@code convertToObject: "true"} and a {@code responseSchema}
         * whose root is an {@code object} that native schema enforcement can convert;
         * other combinations are refused at save time. A plain-text answer in this mode
         * goes through the same invalid-JSON handling ({@code onInvalidJson}) as in
         * {@code "text"} mode.
         * <p>
         * Kind of absence: a <b>default</b> — null is {@code "text"}.
         *
         * @since 6.7.0
         */
        private String answerMode;

        /**
         * Name of the terminal reply tool when {@code answerMode} is {@code "tool"}.
         * Null means {@code reply}. Must match {@code [A-Za-z0-9_-]{1,64}} and must not
         * be the name of any other tool of the task; a collision is refused at save
         * time and, for a tool only discovered at runtime, the colliding tool is
         * dropped at assembly. Ignored in {@code "text"} mode.
         * <p>
         * Kind of absence: a <b>default</b> — null is {@code reply}.
         *
         * @since 6.7.0
         */
        private String answerToolName;

        /**
         * Whether a request in {@code answerMode: "tool"} forces a tool call:
         * {@code "required"} (also what null means) sets the provider's "must call a
         * tool" mode (OpenAI/Azure {@code tool_choice: required}, Anthropic
         * {@code any}, Gemini function-calling mode {@code ANY}, Mistral {@code any}),
         * so the model cannot answer in plain text; {@code "auto"} lets it choose. A
         * provider without such a mode gets {@code auto} (logged once at deploy).
         * Ignored in {@code "text"} mode.
         * <p>
         * Kind of absence: a <b>default</b> — null is {@code "required"}.
         *
         * @since 6.7.0
         */
        private String answerToolChoice;

        /**
         * Gemini only: the largest tool surface, measured as the characters of its
         * function names, property names (nested) and enum values, that a request sends
         * with a forced tool call ({@code answerToolChoice: "required"}). Gemini
         * compiles every declared function into one constrained-decoding grammar in
         * that mode and refuses one that is too large ("too many states"); above the
         * budget the request is sent with {@code auto} instead. Descriptions do not
         * count. Ignored for other providers and in {@code "text"} mode.
         * <p>
         * The estimate is a heuristic. {@code 0} or a negative value disables only this
         * proactive downgrade: a Gemini "too many states" refusal is still retried once
         * with {@code auto}, which beats failing the turn.
         *
         * @since 6.7.0
         */
        private Integer toolChoiceGrammarBudget;

        /**
         * Renames applied to the top-level keys of a parsed {@code convertToObject}
         * reply before the shape is validated: <code>{"htmlResponseStr":
         * "htmlResponseText"}</code> renames {@code htmlResponseStr} to
         * {@code htmlResponseText} when the target key is absent (when both exist the
         * target wins and nothing is renamed). Explicit and designer-controlled; there
         * is no fuzzy matching. Null or empty (default) renames nothing; it is
         * independent of {@code responseValidation.enabled}. Names must be plain
         * top-level property names (checked at save time).
         *
         * @since 6.7.0
         */
        private Map<String, String> fieldAliases;

        // === Multi-Model Cascade ===

        /**
         * Multi-model cascading configuration. When enabled, tries a cheap/fast model
         * first and escalates to a better model only if confidence is low.
         */
        private ModelCascadeConfig modelCascade;

        /**
         * Tool response truncation limits. When set, tool responses exceeding the
         * character limit are truncated before re-injection into the LLM context
         * window. Reduces context bloat from verbose tool outputs.
         */
        private ToolResponseLimits toolResponseLimits;

        /**
         * What happens to a tool result on its way back to the model: whether it is
         * wrapped in a provenance delimiter, and what to do when it carries
         * directive-shaped content. Null means the defaults — provenance marking on,
         * directives redacted — which is what an existing config gets.
         *
         * @since 6.7.0
         */
        private ToolResultGuardrailConfig toolResultGuardrails;

        /**
         * Guardrails on the ARGUMENTS of the tool calls the model asks for, run before
         * the tool-approval gate and again, block-only, on an approved call. Null or
         * empty: nothing runs. See {@link ToolCallGuardrailConfig}.
         *
         * @since 6.7.0
         */
        private List<ToolCallGuardrailConfig> toolCallGuardrails;

        // === Behavioral Counterweight & Identity Masking (Wave 1) ===

        /**
         * Behavioral counterweight configuration. When enabled, safety instructions are
         * injected into the system prompt to temper agent behavior. See
         * {@link CounterweightConfig}.
         *
         * @since 6.0.0
         */
        private CounterweightConfig counterweight;

        /**
         * Identity masking configuration. When enabled, masking rules are prepended to
         * the system prompt to prevent the agent from revealing its nature, model
         * names, or internal infrastructure. See {@link IdentityMaskingConfig}.
         *
         * @since 6.0.0
         */
        private IdentityMaskingConfig identityMasking;

        // === Response Validation ===

        /**
         * Response validation configuration. When enabled, validates LLM responses
         * against configurable policies (empty, truncation, content filter, refusal,
         * streaming timeout) and applies the configured remediation action.
         *
         * @since 6.0.0
         */
        private ResponseValidation responseValidation;

        /**
         * What the task does when the model phase fails outright (provider error after
         * its retries and cascade, an unusable model configuration, a validation policy
         * of {@code "error"}). Absent means {@code {"action": "error"}}: the failure
         * ends the turn, as it always did.
         */
        private OnError onError;

        /**
         * Per-model circuit breaker for systemic failures (R8). Absent or
         * {@code enabled: false} (the default) means no breaker: behaviour is exactly
         * what it was. See {@link CircuitBreakerConfig}.
         */
        private CircuitBreakerConfig circuitBreaker;

        /**
         * Overall wall-clock backstop, in seconds, for a streaming chat completion.
         * Only applies when streaming is active.
         * <p>
         * This is <em>not</em> a duplicate of the {@code timeout} model parameter, and
         * the two are deliberately kept separate. {@code timeout} (milliseconds) is
         * handed to the provider's HTTP client and bounds the time to the provider's
         * first response; this field bounds the entire stream, covering providers whose
         * native timeout does not fire.
         * <p>
         * When unset, the backstop is 120s, raised to cover a longer explicitly
         * configured {@code timeout} so the backstop never truncates a stream before
         * the timeout the operator asked for.
         */
        private Integer streamingTimeoutSeconds;

        /**
         * How a streamed model call is judged complete, how long it may go silent, and
         * what a failure after text reached the client does. Absent means the
         * deployment defaults ({@code eddi.llm.streaming.*}) and the default contract:
         * a stream succeeds only when the provider names a finish reason, and a stream
         * that fails after forwarding text fails the turn. See {@link StreamingConfig}.
         */
        private StreamingConfig streaming;

        /**
         * Per-task multimodal capability overrides. Each of {@code vision},
         * {@code documents}, {@code audio} may be {@code "auto"} (defer to
         * deployment/built-in defaults), {@code "on"} (force enabled) or {@code "off"}
         * (force disabled). {@code null} means all defer.
         *
         * @since 6.1.0
         */
        private MultimodalOverride multimodal;

        /**
         * Per-task tool-approval gating override (tool-level HITL). When present, it
         * FULLY REPLACES the agent-level {@code hitlConfig.toolApprovals} for this task
         * (no list merging). Absent = inherit the agent-level default.
         */
        private ToolApprovalsConfig toolApprovals;

        /**
         * Guardrails that screen the user's message before the model is called, run in
         * declaration order. {@code null} or empty = no input screening, and no
         * guardrail code runs at all. See {@link GuardrailConfig}.
         *
         * @since 6.6.0
         */
        private List<GuardrailConfig> inputGuardrails;

        /**
         * Guardrails that screen the model's final answer before it is stored or
         * delivered, run in declaration order. {@code null} or empty = no output
         * screening. A guardrail whose action can change the answer ({@code block},
         * {@code redact}, {@code reprompt}) makes the task buffer its answer instead of
         * streaming it, because streamed tokens cannot be taken back.
         *
         * @since 6.6.0
         */
        private List<GuardrailConfig> outputGuardrails;

        // === Helper Methods ===

        /**
         * Whether the task configures tools of its own: {@code tools},
         * {@code enableBuiltInTools} or {@code a2aAgents}. It does not say whether the
         * task runs the tool loop: the tools a workflow's httpcalls and mcpcalls
         * contribute (unless {@code enableHttpCallTools} / {@code enableMcpCallTools}
         * is {@code false}) and an attachment-reading tool are offered too, and only
         * the tool assembly of the turn sees them — at runtime ask
         * {@code IAgentOrchestrator#offersTools}, at configuration time
         * {@link #usesTools(boolean, boolean)}.
         * <p>
         * {@code @JsonIgnore} because this is derived state, not stored state: it is a
         * pure function of {@code tools}, {@code enableBuiltInTools} and
         * {@code a2aAgents}. Without it Jackson wrote an {@code agentMode} key that no
         * setter or field could read back, so every LLM configuration document EDDI
         * serializes became unreadable by EDDI once
         * {@code StrictConfigurationBodyInterceptor} began rejecting unknown keys —
         * breaking the agent setup wizard on its own generated config, any EDDI-Manager
         * GET → edit → PUT, and export → ZIP import. Ignoring it also stops persisting
         * a value that is recomputed on every read anyway, and lets documents already
         * carrying {@code agentMode} load without complaint.
         */
        @JsonIgnore
        public boolean isAgentMode() {
            return (tools != null && !tools.isEmpty()) || (enableBuiltInTools != null && enableBuiltInTools)
                    || (a2aAgents != null && !a2aAgents.isEmpty());
        }

        /**
         * Whether the task is offered tools in a workflow that has, or has not, an
         * httpcalls and an mcpcalls step: its own tools ({@link #isAgentMode()}), or
         * the workflow's, which {@code enableHttpCallTools} /
         * {@code enableMcpCallTools} {@code false} switch off. The configuration-time
         * approximation, for checks that run without a conversation, not the runtime
         * assembly's answer ({@code IAgentOrchestrator.offersTools}): it may be true
         * when discovery produces no usable tools, and it cannot see an
         * attachment-reading tool, which depends on the turn.
         */
        @JsonIgnore
        public boolean usesTools(boolean workflowHasHttpCalls, boolean workflowHasMcpCalls) {
            return isAgentMode() || (workflowHasHttpCalls && !Boolean.FALSE.equals(enableHttpCallTools))
                    || (workflowHasMcpCalls && !Boolean.FALSE.equals(enableMcpCallTools));
        }

        /**
         * Gets the system message from parameters (legacy support).
         * <p>
         * {@code @JsonIgnore} for the same reason as {@link #isAgentMode()}: this is a
         * read-through of {@code parameters.systemMessage}, not a field. Serializing it
         * duplicated the prompt at the top level of every stored task and, once unknown
         * keys became a 400, made EDDI's own serialized LLM configs unreadable by EDDI.
         */
        @JsonIgnore
        public String getSystemMessage() {
            return parameters != null ? parameters.get("systemMessage") : null;
        }

        public List<String> getActions() {
            return actions;
        }

        public void setActions(List<String> actions) {
            this.actions = actions;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public ToolApprovalsConfig getToolApprovals() {
            return toolApprovals;
        }

        public void setToolApprovals(ToolApprovalsConfig toolApprovals) {
            this.toolApprovals = toolApprovals;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public PreRequest getPreRequest() {
            return preRequest;
        }

        public void setPreRequest(PreRequest preRequest) {
            this.preRequest = preRequest;
        }

        public Map<String, String> getParameters() {
            return parameters;
        }

        public void setParameters(Map<String, String> parameters) {
            this.parameters = parameters;
        }

        public String getResponseObjectName() {
            return responseObjectName;
        }

        public void setResponseObjectName(String responseObjectName) {
            this.responseObjectName = responseObjectName;
        }

        public String getResponseMetadataObjectName() {
            return responseMetadataObjectName;
        }

        public void setResponseMetadataObjectName(String responseMetadataObjectName) {
            this.responseMetadataObjectName = responseMetadataObjectName;
        }

        public PostResponse getPostResponse() {
            return postResponse;
        }

        public void setPostResponse(PostResponse postResponse) {
            this.postResponse = postResponse;
        }

        public List<String> getTools() {
            return tools;
        }

        public void setTools(List<String> tools) {
            this.tools = tools;
        }

        public List<A2AAgentConfig> getA2aAgents() {
            return a2aAgents;
        }

        public void setA2aAgents(List<A2AAgentConfig> a2aAgents) {
            this.a2aAgents = a2aAgents;
        }

        public Boolean getEnableBuiltInTools() {
            return enableBuiltInTools;
        }

        public void setEnableBuiltInTools(Boolean enableBuiltInTools) {
            this.enableBuiltInTools = enableBuiltInTools;
        }

        public Boolean getEnableHttpCallTools() {
            return enableHttpCallTools;
        }

        public void setEnableHttpCallTools(Boolean enableHttpCallTools) {
            this.enableHttpCallTools = enableHttpCallTools;
        }

        public Boolean getEnableMcpCallTools() {
            return enableMcpCallTools;
        }

        public void setEnableMcpCallTools(Boolean enableMcpCallTools) {
            this.enableMcpCallTools = enableMcpCallTools;
        }

        public List<String> getBuiltInToolsWhitelist() {
            return builtInToolsWhitelist;
        }

        public void setBuiltInToolsWhitelist(List<String> builtInToolsWhitelist) {
            this.builtInToolsWhitelist = builtInToolsWhitelist;
        }

        public ToolLoadingStrategy getToolLoadingStrategy() {
            return toolLoadingStrategy;
        }

        public void setToolLoadingStrategy(ToolLoadingStrategy toolLoadingStrategy) {
            this.toolLoadingStrategy = toolLoadingStrategy;
        }

        public int getMaxToolsInContext() {
            return maxToolsInContext;
        }

        public void setMaxToolsInContext(int maxToolsInContext) {
            this.maxToolsInContext = maxToolsInContext;
        }

        public List<String> getLazySources() {
            return lazySources;
        }

        public void setLazySources(List<String> lazySources) {
            this.lazySources = lazySources;
        }

        public String getLazyRetention() {
            return lazyRetention;
        }

        public void setLazyRetention(String lazyRetention) {
            this.lazyRetention = lazyRetention;
        }

        public Integer getConversationHistoryLimit() {
            return conversationHistoryLimit;
        }

        public void setConversationHistoryLimit(Integer conversationHistoryLimit) {
            this.conversationHistoryLimit = conversationHistoryLimit;
        }

        public Integer getMaxContextTokens() {
            return maxContextTokens;
        }

        public void setMaxContextTokens(Integer maxContextTokens) {
            this.maxContextTokens = maxContextTokens;
        }

        public Integer getAnchorFirstSteps() {
            return anchorFirstSteps;
        }

        public void setAnchorFirstSteps(Integer anchorFirstSteps) {
            this.anchorFirstSteps = anchorFirstSteps;
        }

        public List<KnowledgeBaseReference> getKnowledgeBases() {
            return knowledgeBases;
        }

        public void setKnowledgeBases(List<KnowledgeBaseReference> knowledgeBases) {
            this.knowledgeBases = knowledgeBases;
        }

        public Boolean getEnableWorkflowRag() {
            return enableWorkflowRag;
        }

        public void setEnableWorkflowRag(Boolean enableWorkflowRag) {
            this.enableWorkflowRag = enableWorkflowRag;
        }

        public RagDefaults getRagDefaults() {
            return ragDefaults;
        }

        public void setRagDefaults(RagDefaults ragDefaults) {
            this.ragDefaults = ragDefaults;
        }

        public String getHttpCallRag() {
            return httpCallRag;
        }

        public void setHttpCallRag(String httpCallRag) {
            this.httpCallRag = httpCallRag;
        }

        public Boolean getMarkRagProvenance() {
            return markRagProvenance;
        }

        public void setMarkRagProvenance(Boolean markRagProvenance) {
            this.markRagProvenance = markRagProvenance;
        }

        public Integer getMaxRagContextChars() {
            return maxRagContextChars;
        }

        public void setMaxRagContextChars(Integer maxRagContextChars) {
            this.maxRagContextChars = maxRagContextChars;
        }

        public Integer getMaxSystemPromptChars() {
            return maxSystemPromptChars;
        }

        public void setMaxSystemPromptChars(Integer maxSystemPromptChars) {
            this.maxSystemPromptChars = maxSystemPromptChars;
        }

        public RetryConfiguration getRetry() {
            return retry;
        }

        public void setRetry(RetryConfiguration retry) {
            this.retry = retry;
        }

        public Double getMaxBudgetPerConversation() {
            return maxBudgetPerConversation;
        }

        public void setMaxBudgetPerConversation(Double maxBudgetPerConversation) {
            this.maxBudgetPerConversation = maxBudgetPerConversation;
        }

        public Boolean getEnforceBudget() {
            return enforceBudget;
        }

        public void setEnforceBudget(Boolean enforceBudget) {
            this.enforceBudget = enforceBudget;
        }

        public Map<String, Double> getToolPricing() {
            return toolPricing;
        }

        public void setToolPricing(Map<String, Double> toolPricing) {
            this.toolPricing = toolPricing;
        }

        public Double getInputPricePer1M() {
            return inputPricePer1M;
        }

        public void setInputPricePer1M(Double inputPricePer1M) {
            this.inputPricePer1M = inputPricePer1M;
        }

        public Double getOutputPricePer1M() {
            return outputPricePer1M;
        }

        public void setOutputPricePer1M(Double outputPricePer1M) {
            this.outputPricePer1M = outputPricePer1M;
        }

        public ModelPricing getPricing() {
            return pricing;
        }

        public void setPricing(ModelPricing pricing) {
            this.pricing = pricing;
        }

        public Boolean getEnableCostTracking() {
            return enableCostTracking;
        }

        public void setEnableCostTracking(Boolean enableCostTracking) {
            this.enableCostTracking = enableCostTracking;
        }

        public Boolean getEnableToolCaching() {
            return enableToolCaching;
        }

        public void setEnableToolCaching(Boolean enableToolCaching) {
            this.enableToolCaching = enableToolCaching;
        }

        public Boolean getEnableRateLimiting() {
            return enableRateLimiting;
        }

        public void setEnableRateLimiting(Boolean enableRateLimiting) {
            this.enableRateLimiting = enableRateLimiting;
        }

        public Integer getDefaultRateLimit() {
            return defaultRateLimit;
        }

        public void setDefaultRateLimit(Integer defaultRateLimit) {
            this.defaultRateLimit = defaultRateLimit;
        }

        public Map<String, Integer> getToolRateLimits() {
            return toolRateLimits;
        }

        public void setToolRateLimits(Map<String, Integer> toolRateLimits) {
            this.toolRateLimits = toolRateLimits;
        }

        public ToolQuotaConfig getToolQuotas() {
            return toolQuotas;
        }

        public void setToolQuotas(ToolQuotaConfig toolQuotas) {
            this.toolQuotas = toolQuotas;
        }

        public Map<String, ToolDisplayConfig> getToolDisplay() {
            return toolDisplay;
        }

        public void setToolDisplay(Map<String, ToolDisplayConfig> toolDisplay) {
            this.toolDisplay = toolDisplay;
        }

        public AgentOpsConfig getAgentOps() {
            return agentOps;
        }

        public DocumentsConfig getDocuments() {
            return documents;
        }

        public void setDocuments(DocumentsConfig documents) {
            this.documents = documents;
        }

        public void setAgentOps(AgentOpsConfig agentOps) {
            this.agentOps = agentOps;
        }

        public HandoffPolicies.TeamHandoffConfig getTeamHandoff() {
            return teamHandoff;
        }

        public void setTeamHandoff(HandoffPolicies.TeamHandoffConfig teamHandoff) {
            this.teamHandoff = teamHandoff;
        }

        public Integer getDefaultToolTimeoutMs() {
            return defaultToolTimeoutMs;
        }

        public void setDefaultToolTimeoutMs(Integer defaultToolTimeoutMs) {
            this.defaultToolTimeoutMs = defaultToolTimeoutMs;
        }

        public Map<String, Integer> getToolTimeoutsMs() {
            return toolTimeoutsMs;
        }

        public void setToolTimeoutsMs(Map<String, Integer> toolTimeoutsMs) {
            this.toolTimeoutsMs = toolTimeoutsMs;
        }

        public Map<String, String> getToolCacheScopes() {
            return toolCacheScopes;
        }

        public void setToolCacheScopes(Map<String, String> toolCacheScopes) {
            this.toolCacheScopes = toolCacheScopes;
        }

        public String getDefaultToolCacheScope() {
            return defaultToolCacheScope;
        }

        public void setDefaultToolCacheScope(String defaultToolCacheScope) {
            this.defaultToolCacheScope = defaultToolCacheScope;
        }

        public Integer getMaxToolIterations() {
            return maxToolIterations;
        }

        public void setMaxToolIterations(Integer maxToolIterations) {
            this.maxToolIterations = maxToolIterations;
        }

        public Integer getMaxToolCallsPerIteration() {
            return maxToolCallsPerIteration;
        }

        public void setMaxToolCallsPerIteration(Integer maxToolCallsPerIteration) {
            this.maxToolCallsPerIteration = maxToolCallsPerIteration;
        }

        public Integer getMaxToolCallsPerTurn() {
            return maxToolCallsPerTurn;
        }

        public void setMaxToolCallsPerTurn(Integer maxToolCallsPerTurn) {
            this.maxToolCallsPerTurn = maxToolCallsPerTurn;
        }

        public ToolRepeatGuardConfig getToolRepeatGuard() {
            return toolRepeatGuard;
        }

        public void setToolRepeatGuard(ToolRepeatGuardConfig toolRepeatGuard) {
            this.toolRepeatGuard = toolRepeatGuard;
        }

        public Integer getMaxToolContextTokens() {
            return maxToolContextTokens;
        }

        public void setMaxToolContextTokens(Integer maxToolContextTokens) {
            this.maxToolContextTokens = maxToolContextTokens;
        }

        public String getJsonResponseFormat() {
            return jsonResponseFormat;
        }

        public void setJsonResponseFormat(String jsonResponseFormat) {
            this.jsonResponseFormat = jsonResponseFormat;
        }

        public List<String> getNonBlankFields() {
            return nonBlankFields;
        }

        public void setNonBlankFields(List<String> nonBlankFields) {
            this.nonBlankFields = nonBlankFields != null ? new ArrayList<>(nonBlankFields) : null;
        }

        public String getStreamTextField() {
            return streamTextField;
        }

        public void setStreamTextField(String streamTextField) {
            this.streamTextField = streamTextField;
        }

        // --- answerMode (terminal reply tool) accessors ---

        public String getAnswerMode() {
            return answerMode;
        }

        public void setAnswerMode(String answerMode) {
            this.answerMode = answerMode;
        }

        public String getAnswerToolName() {
            return answerToolName;
        }

        public void setAnswerToolName(String answerToolName) {
            this.answerToolName = answerToolName;
        }

        public String getAnswerToolChoice() {
            return answerToolChoice;
        }

        public void setAnswerToolChoice(String answerToolChoice) {
            this.answerToolChoice = answerToolChoice;
        }

        public Integer getToolChoiceGrammarBudget() {
            return toolChoiceGrammarBudget;
        }

        public void setToolChoiceGrammarBudget(Integer toolChoiceGrammarBudget) {
            this.toolChoiceGrammarBudget = toolChoiceGrammarBudget;
        }

        public Map<String, String> getFieldAliases() {
            return fieldAliases;
        }

        public void setFieldAliases(Map<String, String> fieldAliases) {
            this.fieldAliases = fieldAliases != null ? new LinkedHashMap<>(fieldAliases) : null;
        }

        public ModelCascadeConfig getModelCascade() {
            return modelCascade;
        }

        public void setModelCascade(ModelCascadeConfig modelCascade) {
            this.modelCascade = modelCascade;
        }

        public ToolResponseLimits getToolResponseLimits() {
            return toolResponseLimits;
        }

        public ToolResultGuardrailConfig getToolResultGuardrails() {
            return toolResultGuardrails;
        }

        public void setToolResultGuardrails(ToolResultGuardrailConfig toolResultGuardrails) {
            this.toolResultGuardrails = toolResultGuardrails;
        }

        public List<ToolCallGuardrailConfig> getToolCallGuardrails() {
            return toolCallGuardrails;
        }

        public void setToolCallGuardrails(List<ToolCallGuardrailConfig> toolCallGuardrails) {
            this.toolCallGuardrails = toolCallGuardrails;
        }

        public void setToolResponseLimits(ToolResponseLimits toolResponseLimits) {
            this.toolResponseLimits = toolResponseLimits;
        }

        public ConversationSummaryConfig getConversationSummary() {
            return conversationSummary;
        }

        public void setConversationSummary(ConversationSummaryConfig conversationSummary) {
            this.conversationSummary = conversationSummary;
        }

        public ToolContextConfig getToolContext() {
            return toolContext;
        }

        public void setToolContext(ToolContextConfig toolContext) {
            this.toolContext = toolContext;
        }

        public CounterweightConfig getCounterweight() {
            return counterweight;
        }

        public void setCounterweight(CounterweightConfig counterweight) {
            this.counterweight = counterweight;
        }

        public IdentityMaskingConfig getIdentityMasking() {
            return identityMasking;
        }

        public void setIdentityMasking(IdentityMaskingConfig identityMasking) {
            this.identityMasking = identityMasking;
        }

        public ResponseValidation getResponseValidation() {
            return responseValidation;
        }

        public void setResponseValidation(ResponseValidation responseValidation) {
            this.responseValidation = responseValidation;
        }

        public OnError getOnError() {
            return onError;
        }

        public void setOnError(OnError onError) {
            this.onError = onError;
        }

        public CircuitBreakerConfig getCircuitBreaker() {
            return circuitBreaker;
        }

        public void setCircuitBreaker(CircuitBreakerConfig circuitBreaker) {
            this.circuitBreaker = circuitBreaker;
        }

        public Integer getStreamingTimeoutSeconds() {
            return streamingTimeoutSeconds;
        }

        public void setStreamingTimeoutSeconds(Integer streamingTimeoutSeconds) {
            this.streamingTimeoutSeconds = streamingTimeoutSeconds;
        }

        public StreamingConfig getStreaming() {
            return streaming;
        }

        public void setStreaming(StreamingConfig streaming) {
            this.streaming = streaming;
        }

        public MultimodalOverride getMultimodal() {
            return multimodal;
        }

        public void setMultimodal(MultimodalOverride multimodal) {
            this.multimodal = multimodal;
        }

        public List<GuardrailConfig> getInputGuardrails() {
            return inputGuardrails;
        }

        public void setInputGuardrails(List<GuardrailConfig> inputGuardrails) {
            this.inputGuardrails = inputGuardrails;
        }

        public List<GuardrailConfig> getOutputGuardrails() {
            return outputGuardrails;
        }

        public void setOutputGuardrails(List<GuardrailConfig> outputGuardrails) {
            this.outputGuardrails = outputGuardrails;
        }

    }

    /**
     * One input or output guardrail of a task.
     * <p>
     * {@code type} names a guardrail implementation ({@code prompt-injection},
     * {@code pii-redaction}, {@code regex-filter}, {@code max-length},
     * {@code json-object}, {@code classifier}, {@code judge}, {@code expression});
     * an unknown type is skipped with a WARN at run time, never rejected, so a
     * config written for a newer EDDI still loads on an older one. {@code action}
     * decides what a finding does: {@code block} (the default), {@code redact},
     * {@code reprompt} (output only — the same model is asked again, at most
     * {@code maxRetries} times, then the answer is blocked, or with
     * {@code onExhausted: deliver-best} the best attempt is delivered) or
     * {@code warn}. An unknown action is treated as {@code block}.
     * {@code parameters} reach the guardrail as plain strings and are never run
     * through the template engine.
     *
     * @since 6.6.0
     */
    public static class GuardrailConfig {
        /**
         * Upper bound of {@link #getMaxRetries()}: every reprompt is a billed model
         * call.
         */
        public static final int MAX_RETRIES_CEILING = 5;
        /** Default of {@link #getMaxRetries()}. */
        public static final int DEFAULT_MAX_RETRIES = 2;
        /** {@link #getOnExhausted()}: block the answer (the default). */
        public static final String ON_EXHAUSTED_BLOCK = "block";
        /** {@link #getOnExhausted()}: deliver the attempt this guardrail rated best. */
        public static final String ON_EXHAUSTED_DELIVER_BEST = "deliver-best";

        private String type;
        private String action = "block";
        private Integer maxRetries;
        private String onExhausted;
        private String blockMessage;
        private Map<String, String> parameters;
        private String streaming;

        /**
         * {@link #getStreaming()}: hold the answer back until this guardrail passed it.
         */
        public static final String STREAMING_BUFFER = "buffer";
        /**
         * {@link #getStreaming()}: stream the answer, and take it back if this
         * guardrail changes or blocks it.
         */
        public static final String STREAMING_RETRACT = "retract";

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getAction() {
            return action;
        }

        public void setAction(String action) {
            this.action = action;
        }

        /**
         * The stored reprompt budget, or null when unset; see
         * {@link #effectiveMaxRetries()} for the value that applies.
         */
        public Integer getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(Integer maxRetries) {
            this.maxRetries = maxRetries;
        }

        /**
         * The reprompt budget that applies: {@link #DEFAULT_MAX_RETRIES} when unset,
         * clamped to {@code [0, MAX_RETRIES_CEILING]}.
         */
        public int effectiveMaxRetries() {
            int value = maxRetries != null ? maxRetries : DEFAULT_MAX_RETRIES;
            return Math.max(0, Math.min(MAX_RETRIES_CEILING, value));
        }

        /**
         * What a {@code reprompt} guardrail does once its retries are spent:
         * {@code block} (the default, also when unset) or {@code deliver-best} —
         * deliver the attempt it rated best, recorded as a {@code warn} and still
         * screened by the guardrails after it. Null when unset; meaningless for any
         * other action (refused at deploy time). See {@link #deliversBest()}.
         *
         * @since 6.7.0
         */
        public String getOnExhausted() {
            return onExhausted;
        }

        public void setOnExhausted(String onExhausted) {
            this.onExhausted = onExhausted;
        }

        /**
         * True for a {@code reprompt} guardrail whose {@code onExhausted} is
         * {@code deliver-best}. Any other value, or another action, blocks — an unknown
         * value fails safe.
         */
        public boolean deliversBest() {
            return onExhausted != null && ON_EXHAUSTED_DELIVER_BEST.equalsIgnoreCase(onExhausted.trim())
                    && "reprompt".equalsIgnoreCase(action != null ? action.trim() : "");
        }

        public String getBlockMessage() {
            return blockMessage;
        }

        public void setBlockMessage(String blockMessage) {
            this.blockMessage = blockMessage;
        }

        public Map<String, String> getParameters() {
            return parameters;
        }

        public void setParameters(Map<String, String> parameters) {
            this.parameters = parameters;
        }

        /**
         * How an <em>output</em> guardrail that can change the answer (block, redact,
         * reprompt, or warn failing closed) treats a streaming client: {@code buffer}
         * (also what null means) holds the answer back until the guardrail passed it;
         * {@code retract} lets it stream and, when the guardrail then changes or blocks
         * it, sends {@code stream_retracted} so the client clears it before the
         * replacement arrives — the user will have seen the text. For quality, tone and
         * format checks only, never for safety, compliance or PII. A client that cannot
         * take text back gets the answer buffered. Refused on an input guardrail.
         * <p>
         * Kind of absence: a <b>default</b> — null is {@code buffer}.
         *
         * @since 6.7.0
         */
        public String getStreaming() {
            return streaming;
        }

        public void setStreaming(String streaming) {
            this.streaming = streaming;
        }

        /** Whether {@link #getStreaming()} is {@code retract}. */
        public boolean retractsWhenStreamed() {
            return streaming != null && STREAMING_RETRACT.equalsIgnoreCase(streaming.trim());
        }
    }

    /**
     * Response validation policies for LLM outputs. Each policy field controls how
     * the engine reacts to a specific anomaly in the LLM response.
     * <p>
     * Supported actions per policy:
     * <ul>
     * <li>{@code "ignore"} — do nothing (the default of {@link #onRefusal},
     * {@link #onInvalidJson} and {@link #onSchemaMismatch})</li>
     * <li>{@code "warn"} — log a warning, store metadata, continue</li>
     * <li>{@code "fallback"} — substitute a static fallback message</li>
     * <li>{@code "error"} — throw a LifecycleException (triggers strict-write +
     * error digest)</li>
     * <li>{@code "retry"} — only for {@link #onEmpty}, {@link #onTruncation},
     * {@link #onContentFilter}, {@link #onInvalidJson}, {@link #onSchemaMismatch}
     * and {@link #onContextTooLong}: re-ask the same model (see
     * {@link #maxRetries}), then, once the re-asks are spent, escalate to the next
     * cascade step and finally apply {@link #fallbackAction}</li>
     * </ul>
     *
     * @since 6.0.0
     */
    public static class ResponseValidation {

        /** Upper bound of {@link #maxRetries}: a retry is a billed model call. */
        public static final int MAX_RETRIES_CEILING = 3;
        /** Default of {@link #maxRetries}. */
        public static final int DEFAULT_MAX_RETRIES = 1;
        /** Default of {@link #truncationRetryFactor}. */
        public static final double DEFAULT_TRUNCATION_RETRY_FACTOR = 2.0;
        /** Upper bound of {@link #truncationRetryFactor}. */
        public static final double MAX_TRUNCATION_RETRY_FACTOR = 4.0;
        /** Default of {@link #minAttemptMs}. */
        public static final long DEFAULT_MIN_ATTEMPT_MS = 3000L;
        /** Default of {@link #correctiveMessage} for a {@code convertToObject} task. */
        public static final String DEFAULT_CORRECTIVE_MESSAGE = "Your previous reply could not be used: {reason}. "
                + "Reply again with only the JSON object described in the instructions.";
        /**
         * Default of {@link #correctiveMessage} for a task that does not return JSON.
         */
        public static final String DEFAULT_CORRECTIVE_MESSAGE_TEXT = "Your previous reply could not be used: {reason}. Please answer again.";

        /**
         * Action when a {@code convertToObject} reply is not valid JSON even after the
         * local repair ({@code ModelOutputParser}: fence stripping, extraction).
         * {@code "retry"} re-asks the same model with a corrective message.
         * {@code "wrap"} (needs {@link #wrapField}) wraps a plain-text reply into an
         * object instead, with no second model call; a reply that cannot be wrapped
         * (broken JSON that {@link #recoverFields} did not rescue, over
         * {@link #wrapMaxChars}) gets {@link #fallbackAction}, after one corrective
         * re-ask when {@link #onUnwrappable} is {@code "retry"}. Default: "ignore" —
         * the raw reply is stored as a string, as before.
         */
        private String onInvalidJson = "ignore";

        /** Default of {@link #wrapMaxChars}. */
        public static final int DEFAULT_WRAP_MAX_CHARS = 20_000;

        /**
         * Used with {@code onInvalidJson: "wrap"} (required then): the top-level
         * property a non-JSON reply is wrapped into, for example
         * {@code htmlResponseText}, giving <code>{ "htmlResponseText": "&lt;the
         * text&gt;" }</code>. The wrapped object is validated like any parsed reply (so
         * {@code nonBlankFields} still applies) and recorded as outcome
         * {@code wrapped}. Text that starts with <code>{</code> or <code>[</code> is
         * broken JSON, not prose, and is never wrapped ({@link #fallbackAction}
         * applies). Null (default) = no wrapping, today's behaviour.
         *
         * @since 6.7.0
         */
        private String wrapField;

        /**
         * Optional object merged into a wrapped reply for the other fields, for example
         * <code>{"quickReplies": []}</code>, so the client still gets a valid shape.
         * Never overrides {@link #wrapField}. Null (default) merges nothing.
         *
         * @since 6.7.0
         */
        private Map<String, Object> wrapDefaults;

        /**
         * Longest reply, in characters, that {@code onInvalidJson: "wrap"} wraps; a
         * longer one counts as not wrappable. Default 20000.
         *
         * @since 6.7.0
         */
        private int wrapMaxChars = DEFAULT_WRAP_MAX_CHARS;

        /**
         * Top-level <em>string</em> fields to lift out of a reply that starts with
         * <code>{</code> but is not valid JSON (an unescaped quote inside a value, a
         * reply cut off mid-string), for example {@code ["htmlResponseText"]}. Runs
         * after every other local repair and before {@code wrap}: each listed field is
         * found as {@code "name": "} and its value read leniently (standard escapes
         * decoded; it ends at the first unescaped quote followed by {@code ,} and the
         * next key, a closing brace or the end of the reply; a reply cut off mid-string
         * yields the rest of it, up to {@link #wrapMaxChars}). The recovered fields,
         * merged over {@link #wrapDefaults}, are checked like any parsed reply and
         * recorded as outcome {@code recovered}. Only string fields can be recovered:
         * an array or object field (such as {@code quickReplies}) is not read, give it
         * a default in {@link #wrapDefaults}. Never applied to text that does not start
         * with <code>{</code> (that is {@code wrap}'s job) or to a reply that parsed.
         * Null or empty (default) = off, today's behaviour. At most 10 plain names.
         *
         * @since 6.7.0
         */
        private List<String> recoverFields;

        /**
         * With {@code onInvalidJson: "wrap"}: what happens to a reply that can be
         * neither wrapped nor recovered (broken JSON that {@link #recoverFields} did
         * not rescue, or text over {@link #wrapMaxChars}). {@code "fallback"} (default)
         * applies {@link #fallbackAction} at once, as before. {@code "retry"} first
         * re-asks the same model with the corrective message (shares
         * {@link #maxRetries}, the turn deadline, {@link #minAttemptMs} and
         * {@link #maxRetryCostUsd} with every other re-ask), then applies
         * {@link #fallbackAction}. Only valid together with {@code wrap}: with
         * {@code onInvalidJson: "retry"} every invalid reply is already re-asked.
         *
         * @since 6.7.0
         */
        private String onUnwrappable = "fallback";

        /**
         * Action when a reply parses as JSON but breaks the response shape
         * ({@code responseSchema} or {@code nonBlankFields}). {@code "retry"} re-asks
         * the same model with the corrective message, whose {@code {reason}} is the
         * violation ({@code schema: $.x required}). {@code "ignore"} / {@code "warn"}
         * keep the parsed object. Default: "ignore".
         */
        private String onSchemaMismatch = "ignore";

        /**
         * Action when the provider rejects the request because the prompt exceeds the
         * context window. {@code "retry"} sends the request once more with the history
         * window halved (anchored first steps are kept). Anything else lets the failure
         * propagate as before. Not available once tools have run in the turn (a retry
         * would have to replay them). Default: "error".
         */
        private String onContextTooLong = "error";

        /**
         * How many corrective re-asks one model (one cascade step) gets in total,
         * shared by every {@code "retry"} policy. 0 disables the re-asks (a cascade
         * still escalates on invalid output). Clamped to 0..3; default 1. A cascade
         * step can override it with {@code maxFormatRetries}.
         */
        private int maxRetries = DEFAULT_MAX_RETRIES;

        /**
         * Factor applied to the output-token cap for the one truncation re-ask
         * ({@code onTruncation: "retry"}). Clamped to 1..4 and, whatever the factor,
         * the new cap never exceeds a fixed ceiling. Default 2.
         */
        private double truncationRetryFactor = DEFAULT_TRUNCATION_RETRY_FACTOR;

        /**
         * Text of the corrective user message sent with a re-ask after an invalid JSON
         * reply. {@code {reason}} is replaced literally with EDDI's own reason ("not
         * JSON", "truncated JSON", ...), never with model output or user input. The
         * text is not run through the template engine. Null uses
         * {@link #DEFAULT_CORRECTIVE_MESSAGE} (or the text variant when the task does
         * not return JSON).
         */
        private String correctiveMessage;

        /**
         * Optional dollar cap on what the re-asks of one model may cost in total. A
         * re-ask that would start at or above the cap is skipped (the cascade
         * escalates, otherwise the fallback applies). Priced from the step's / task's
         * configured per-1M-token prices; with no prices configured the cap cannot
         * fire. Null = no cap beyond {@link #maxRetries}.
         */
        private Double maxRetryCostUsd;

        /**
         * A re-ask only starts if the model's remaining time (cascade step timeout, and
         * the turn deadline once there is one) is at least this many milliseconds;
         * otherwise the cascade escalates at once. Default 3000.
         */
        private long minAttemptMs = DEFAULT_MIN_ATTEMPT_MS;

        /**
         * What happens when every re-ask and every cascade step ended in a reply the
         * policy rejected: {@code "fallback"} (default) serves the configured fallback,
         * {@code "error"} fails the turn, {@code "warn"} keeps the reply and logs.
         */
        private String fallbackAction = "fallback";

        public String getOnInvalidJson() {
            return onInvalidJson;
        }

        public void setOnInvalidJson(String onInvalidJson) {
            this.onInvalidJson = onInvalidJson;
        }

        public String getWrapField() {
            return wrapField;
        }

        public void setWrapField(String wrapField) {
            this.wrapField = wrapField;
        }

        public Map<String, Object> getWrapDefaults() {
            return wrapDefaults;
        }

        public void setWrapDefaults(Map<String, Object> wrapDefaults) {
            this.wrapDefaults = wrapDefaults != null ? new LinkedHashMap<>(wrapDefaults) : null;
        }

        public List<String> getRecoverFields() {
            return recoverFields;
        }

        public void setRecoverFields(List<String> recoverFields) {
            this.recoverFields = recoverFields != null ? new ArrayList<>(recoverFields) : null;
        }

        public String getOnUnwrappable() {
            return onUnwrappable;
        }

        public void setOnUnwrappable(String onUnwrappable) {
            this.onUnwrappable = onUnwrappable;
        }

        public int getWrapMaxChars() {
            return wrapMaxChars;
        }

        public void setWrapMaxChars(int wrapMaxChars) {
            this.wrapMaxChars = wrapMaxChars;
        }

        public String getOnSchemaMismatch() {
            return onSchemaMismatch;
        }

        public void setOnSchemaMismatch(String onSchemaMismatch) {
            this.onSchemaMismatch = onSchemaMismatch;
        }

        public String getOnContextTooLong() {
            return onContextTooLong;
        }

        public void setOnContextTooLong(String onContextTooLong) {
            this.onContextTooLong = onContextTooLong;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = Math.max(0, Math.min(MAX_RETRIES_CEILING, maxRetries));
        }

        public double getTruncationRetryFactor() {
            return truncationRetryFactor;
        }

        public void setTruncationRetryFactor(double truncationRetryFactor) {
            this.truncationRetryFactor = Double.isNaN(truncationRetryFactor)
                    ? DEFAULT_TRUNCATION_RETRY_FACTOR
                    : Math.max(1.0, Math.min(MAX_TRUNCATION_RETRY_FACTOR, truncationRetryFactor));
        }

        public String getCorrectiveMessage() {
            return correctiveMessage;
        }

        public void setCorrectiveMessage(String correctiveMessage) {
            this.correctiveMessage = correctiveMessage;
        }

        public Double getMaxRetryCostUsd() {
            return maxRetryCostUsd;
        }

        public void setMaxRetryCostUsd(Double maxRetryCostUsd) {
            this.maxRetryCostUsd = maxRetryCostUsd;
        }

        public long getMinAttemptMs() {
            return minAttemptMs;
        }

        public void setMinAttemptMs(long minAttemptMs) {
            this.minAttemptMs = Math.max(0L, minAttemptMs);
        }

        public String getFallbackAction() {
            return fallbackAction;
        }

        public void setFallbackAction(String fallbackAction) {
            this.fallbackAction = fallbackAction;
        }

        /**
         * The prefixes refusal detection used before it was configurable. Kept as the
         * default so behaviour is unchanged for a config that does not set
         * {@link #refusalPatterns}.
         */
        public static final List<String> DEFAULT_REFUSAL_PATTERNS = List.of("i'm sorry, i can't", "i cannot", "i'm not able to", "as an ai");

        /** Master switch — validation is only applied when enabled. */
        private boolean enabled = false;

        /** Action when the LLM returns an empty or null response. Default: "warn". */
        private String onEmpty = "warn";

        /**
         * Action when the response was truncated (finishReason=LENGTH). Default:
         * "warn".
         */
        private String onTruncation = "warn";

        /** Action when the response was blocked by content filter. Default: "warn". */
        private String onContentFilter = "warn";

        /**
         * Action when the LLM refused to respond (detected by heuristic). Default:
         * "ignore".
         */
        private String onRefusal = "ignore";

        /** Action when a streaming response timed out. Default: "warn". */
        private String onStreamingTimeout = "warn";

        /**
         * Case-insensitive prefixes that mark a completion as a refusal, matched
         * against the trimmed response.
         * <p>
         * The other four triggers are provider-signalled or structural — empty text,
         * {@code finishReason=LENGTH}, a content-filter flag, a streaming timeout — so
         * they work for any language and any provider. This one is a language guess,
         * and it used to be a guess in English only, hard-coded. A German- or
         * Japanese-language agent that set {@code onRefusal} got a guardrail that could
         * never fire: no retry, no warning, no metric. In the other direction the
         * prefixes over-match, so a legitimate answer opening "I cannot confirm that
         * from the data provided" was classified as a refusal and, under
         * {@code onRefusal: "error"}, failed the turn.
         * <p>
         * Defaults to the four prefixes that were hard-coded, so existing configs are
         * unaffected. Set it to an empty list to disable refusal detection outright.
         */
        private List<String> refusalPatterns = new ArrayList<>(DEFAULT_REFUSAL_PATTERNS);

        /**
         * The fixed sentence served when no {@link #fallbackMessage} is configured —
         * what the {@code "fallback"} action always substituted.
         */
        public static final String DEFAULT_FALLBACK_MESSAGE = "I'm sorry, I wasn't able to generate a complete response. Please try again.";

        /**
         * The default when the model call was refused because a budget is used up
         * (conversation cost ceiling or tenant budget): trying again cannot help. It
         * names no amount and no setting.
         */
        public static final String DEFAULT_USAGE_LIMIT_MESSAGE = "I'm sorry, I can't answer this because a usage limit has been reached.";

        /**
         * The text served when a {@code "fallback"} action fires or the task's
         * {@link OnError} is {@code fallback}. A Qute template rendered with the task's
         * template data — it is author-written config, so {@code {#if
         * properties.language == 'de'}}, {@code {snippets.fallback_text}} and
         * {@code {properties.name}} all work. Null or blank means
         * {@link #DEFAULT_FALLBACK_MESSAGE}; so does a template that fails to render.
         * The rendered text is shown and stored, but never fed back to the model (see
         * the {@code llm:fallback:<taskId>} step flag).
         */
        private String fallbackMessage;

        /**
         * Under {@code convertToObject}, the field the fallback is wrapped in:
         * {@code {"<fallbackField>": "<message>"}} is stored under the task's response
         * object name, so a {@code postResponse} output template that reads
         * {@code {properties.aiOutputObject.htmlResponseText}} renders the fallback
         * unchanged. Null leaves the fallback a plain string, as before.
         */
        private String fallbackField;

        /**
         * Quick replies added to the step next to the fallback text, e.g.
         * {@code [{"value":"Try again","expressions":"retry_last"}]}. Their
         * {@code value} and {@code expressions} are templates like
         * {@link #fallbackMessage}.
         */
        private List<QuickReply> fallbackQuickReplies;

        public String getFallbackMessage() {
            return fallbackMessage;
        }

        public void setFallbackMessage(String fallbackMessage) {
            this.fallbackMessage = fallbackMessage;
        }

        public String getFallbackField() {
            return fallbackField;
        }

        public void setFallbackField(String fallbackField) {
            this.fallbackField = fallbackField;
        }

        public List<QuickReply> getFallbackQuickReplies() {
            return fallbackQuickReplies;
        }

        public void setFallbackQuickReplies(List<QuickReply> fallbackQuickReplies) {
            this.fallbackQuickReplies = fallbackQuickReplies;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getOnEmpty() {
            return onEmpty;
        }

        public void setOnEmpty(String onEmpty) {
            this.onEmpty = onEmpty;
        }

        public String getOnTruncation() {
            return onTruncation;
        }

        public void setOnTruncation(String onTruncation) {
            this.onTruncation = onTruncation;
        }

        public String getOnContentFilter() {
            return onContentFilter;
        }

        public void setOnContentFilter(String onContentFilter) {
            this.onContentFilter = onContentFilter;
        }

        public String getOnRefusal() {
            return onRefusal;
        }

        public void setOnRefusal(String onRefusal) {
            this.onRefusal = onRefusal;
        }

        public String getOnStreamingTimeout() {
            return onStreamingTimeout;
        }

        public void setOnStreamingTimeout(String onStreamingTimeout) {
            this.onStreamingTimeout = onStreamingTimeout;
        }

        public List<String> getRefusalPatterns() {
            return refusalPatterns;
        }

        public void setRefusalPatterns(List<String> refusalPatterns) {
            // An explicit empty list means "do not detect refusals" and must survive;
            // only null falls back to the defaults.
            this.refusalPatterns = refusalPatterns != null ? new ArrayList<>(refusalPatterns) : new ArrayList<>(DEFAULT_REFUSAL_PATTERNS);
        }
    }

    /**
     * Task-level failure policy. {@code "error"} (the default) lets a failed model
     * phase fail the turn; {@code "fallback"} serves the configured fallback
     * ({@link ResponseValidation#getFallbackMessage()} and friends, or their
     * defaults) instead, so the turn completes and the conversation stays
     * {@code READY}. The failure is recorded under {@code llm:error:<taskId>}.
     */
    public static class OnError {
        public static final String ACTION_ERROR = "error";
        public static final String ACTION_FALLBACK = "fallback";

        private String action = ACTION_ERROR;

        public String getAction() {
            return action;
        }

        public void setAction(String action) {
            this.action = action;
        }

        /** True only for an explicit {@code "fallback"}; anything else is today's. */
        @JsonIgnore
        public boolean isFallback() {
            return ACTION_FALLBACK.equalsIgnoreCase(action);
        }
    }

    /**
     * Circuit breaker for a model that keeps failing the same <em>permanent</em>
     * way (R8). The breaker is keyed by (agent, agent version, provider, model),
     * lives in memory on each node and is shared by every conversation of that
     * agent version.
     * <p>
     * It trips when {@code threshold} of the last {@code window} counted turns
     * failed with the same class — {@code INVALID_OUTPUT} (a reply that is still
     * not valid JSON, or still breaks the response shape, after its re-asks),
     * {@code BAD_REQUEST} or {@code MODEL_NOT_FOUND} — or at once on {@code AUTH} /
     * {@code QUOTA_EXHAUSTED}. Transient, timeout and rate-limit failures are never
     * counted: they are the retry layer's job. While open, the model is skipped for
     * {@code coolDownMs}: a cascade goes straight to its next step, a task without
     * one takes its {@code onError} path. After the cool-down one probe turn is let
     * through; success closes the breaker, failure re-opens it.
     * <p>
     * Disabled by default so a stored configuration behaves as it always did.
     *
     * @since 6.6.0
     */
    public static class CircuitBreakerConfig {
        public static final int DEFAULT_WINDOW = 10;
        public static final int DEFAULT_THRESHOLD = 8;
        public static final long DEFAULT_COOL_DOWN_MS = 60_000L;
        /** Upper bound of {@code window}: the breaker keeps this many outcomes. */
        public static final int MAX_WINDOW = 1_000;
        /** Upper bound of {@code coolDownMs}: one hour. */
        public static final long MAX_COOL_DOWN_MS = 3_600_000L;

        private boolean enabled = false;
        private int window = DEFAULT_WINDOW;
        private int threshold = DEFAULT_THRESHOLD;
        private long coolDownMs = DEFAULT_COOL_DOWN_MS;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getWindow() {
            return window;
        }

        public void setWindow(int window) {
            this.window = window;
        }

        public int getThreshold() {
            return threshold;
        }

        public void setThreshold(int threshold) {
            this.threshold = threshold;
        }

        public long getCoolDownMs() {
            return coolDownMs;
        }

        public void setCoolDownMs(long coolDownMs) {
            this.coolDownMs = coolDownMs;
        }

        /** The window, clamped to 1..{@link #MAX_WINDOW}. */
        @JsonIgnore
        public int effectiveWindow() {
            return Math.max(1, Math.min(MAX_WINDOW, window));
        }

        /** The threshold, clamped to 1..{@link #effectiveWindow()}. */
        @JsonIgnore
        public int effectiveThreshold() {
            return Math.max(1, Math.min(effectiveWindow(), threshold));
        }

        /** The cool-down, clamped to 0..{@link #MAX_COOL_DOWN_MS}. */
        @JsonIgnore
        public long effectiveCoolDownMs() {
            return Math.max(0L, Math.min(MAX_COOL_DOWN_MS, coolDownMs));
        }
    }

    /**
     * Per-task multimodal capability overrides. Each field is a tri-state token
     * {@code "auto"|"on"|"off"} parsed by
     * {@link ai.labs.eddi.modules.llm.capability.ModelCapabilityService.Support#parse}.
     * Unset fields default to {@code "auto"}.
     *
     * @since 6.1.0
     */
    public static class MultimodalOverride {
        private String vision = "auto";
        private String documents = "auto";
        private String audio = "auto";

        public String getVision() {
            return vision;
        }

        public void setVision(String vision) {
            this.vision = vision;
        }

        public String getDocuments() {
            return documents;
        }

        public void setDocuments(String documents) {
            this.documents = documents;
        }

        public String getAudio() {
            return audio;
        }

        public void setAudio(String audio) {
            this.audio = audio;
        }
    }

    /**
     * Configuration for tool response truncation. Limits the character count of
     * individual tool results before they are fed back into the LLM context.
     */
    public static class ToolResponseLimits {
        /**
         * Default maximum characters per tool response (default: 50000 = ~12k tokens)
         */
        private int defaultMaxChars = 50000;
        /** Per-tool overrides: tool name → max chars */
        private Map<String, Integer> perToolLimits;

        /**
         * Truncation strategy: "headTail" (default), "truncate", "paginate", or
         * "summarize". Matched case-insensitively.
         * <ul>
         * <li>{@code headTail} — keep the start and the end, drop the middle; the
         * default when unset, because errors and exit codes sit at the end</li>
         * <li>{@code truncate} — hard cut at limit with note, keeping the start only
         * (the default before 6.7)</li>
         * <li>{@code paginate} — split into pages, return first page + responseId</li>
         * <li>{@code summarize} — route through cheap model, fallback to truncate</li>
         * </ul>
         *
         * @since 6.0.0
         */
        private String truncationStrategy;

        /**
         * Model to use for the "summarize" truncation strategy. When null, the
         * summarize strategy falls back to simple truncation.
         *
         * @since 6.0.0
         */
        private String summarizerModel;

        public int getDefaultMaxChars() {
            return defaultMaxChars;
        }

        public void setDefaultMaxChars(int defaultMaxChars) {
            this.defaultMaxChars = defaultMaxChars;
        }

        public Map<String, Integer> getPerToolLimits() {
            return perToolLimits;
        }

        public void setPerToolLimits(Map<String, Integer> perToolLimits) {
            this.perToolLimits = perToolLimits;
        }

        public String getTruncationStrategy() {
            return truncationStrategy;
        }

        public void setTruncationStrategy(String truncationStrategy) {
            this.truncationStrategy = truncationStrategy;
        }

        public String getSummarizerModel() {
            return summarizerModel;
        }

        public void setSummarizerModel(String summarizerModel) {
            this.summarizerModel = summarizerModel;
        }
    }

    /**
     * Configuration for an external MCP server that provides tools to the agent.
     */
    public static class McpServerConfig {
        /** URL of the MCP server (required). Example: "http://localhost:7070/mcp" */
        private String url;

        /** Optional display name for this MCP server */
        private String name;

        /**
         * Transport type. Only StreamableHTTP is implemented, so the accepted values
         * are {@code "http"} (default), {@code "https"}, {@code "streamable-http"} and
         * {@code "streamablehttp"}. {@code "sse"} was previously documented here but
         * was never implemented — it is still accepted as a deprecated alias for
         * StreamableHTTP so existing configs keep working, with a warning. Anything
         * else is rejected by {@code McpToolProviderManager.validateTransport}.
         */
        private String transport = "http";

        /** Optional API key or vault reference (e.g., "${vault:my-api-key}") */
        private String apiKey;

        /** Timeout for MCP operations in milliseconds (default: 30000) */
        private Long timeoutMs = 30000L;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getTransport() {
            return transport;
        }

        public void setTransport(String transport) {
            this.transport = transport;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public Long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(Long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }
    }

    /**
     * Configuration for a remote A2A agent to use as a tool provider. Mirrors
     * McpServerConfig in structure.
     */
    public static class A2AAgentConfig {
        /**
         * Base URL of the remote A2A agent (e.g.,
         * "https://remote-agent.example.com/a2a/agents/xyz")
         */
        private String url;

        /** Display name for the agent (used in tool naming) */
        private String name;

        /** Optional filter — only expose specific skills (by id or name) */
        private List<String> skillsFilter;

        /**
         * API key as a vault reference (e.g., {@code ${vault:my-a2a-key}}). Raw keys
         * are strongly discouraged — always use vault references to prevent secret
         * leakage in configuration exports.
         */
        private String apiKey;

        /** Timeout for A2A operations in milliseconds (default: 30000) */
        private Long timeoutMs = 30000L;

        /**
         * Whether, and which, files of the conversation may be sent to this peer.
         * {@code null} (the default) is {@code allow: false}: the peer's tools take no
         * {@code attachments} argument. See {@link A2AFilesConfig}.
         */
        private A2AFilesConfig files;

        public A2AFilesConfig getFiles() {
            return files;
        }

        public void setFiles(A2AFilesConfig files) {
            this.files = files;
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public List<String> getSkillsFilter() {
            return skillsFilter;
        }

        public void setSkillsFilter(List<String> skillsFilter) {
            this.skillsFilter = skillsFilter;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public Long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(Long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }
    }

    /**
     * Files leaving the deployment to one A2A peer — an egress decision.
     * <p>
     * Even with {@code allow: true} the peer's tools gain their {@code attachments}
     * argument only when the agent's <em>effective</em> tool-approval config has an
     * active gate, and every call that carries a file then waits for a human
     * approval that {@code exempt} cannot switch off ({@code EgressGate}). Files
     * are sent as inline bytes, never as a URL.
     */
    public static class A2AFilesConfig {

        /** Whether files may be sent to this peer at all. Default {@code false}. */
        private Boolean allow = false;

        /**
         * The media types that may be sent; empty or absent means any type the
         * attachment store accepted.
         */
        private List<String> mimeTypes;

        /**
         * Most bytes one call may carry, all its files together; {@code null} means
         * {@code eddi.a2a.files.outbound.max-bytes-per-call}. May only lower that
         * bound: a higher value is refused at save and clamped when an older stored
         * config carries one.
         */
        private Long maxBytesPerCall;

        public Boolean getAllow() {
            return allow;
        }

        public void setAllow(Boolean allow) {
            this.allow = allow;
        }

        public List<String> getMimeTypes() {
            return mimeTypes;
        }

        public void setMimeTypes(List<String> mimeTypes) {
            this.mimeTypes = mimeTypes;
        }

        public Long getMaxBytesPerCall() {
            return maxBytesPerCall;
        }

        public void setMaxBytesPerCall(Long maxBytesPerCall) {
            this.maxBytesPerCall = maxBytesPerCall;
        }

        /** Whether this config lets files go to the peer. */
        @JsonIgnore
        public boolean allowed() {
            return Boolean.TRUE.equals(allow);
        }
    }

    /**
     * Reference from an LLM task to a specific knowledge base in the workflow. The
     * name must match a RagConfiguration.name in the workflow.
     *
     * <p>
     * Historical note: this class used to declare {@code injectionStrategy} and
     * {@code contextTemplate}. Neither was ever read by
     * {@code RagContextProvider.retrieveContext} or {@code LlmTask} — retrieved RAG
     * context has always been appended to the system message unconditionally — so
     * both were removed rather than wired (removing a knob nothing honoured is
     * cheaper than inventing the semantics it implied). Stored configurations that
     * still carry either key remain valid: every mapper that deserializes an LLM
     * configuration is built from
     * {@code SerializationCustomizer.configureObjectMapper}, which sets
     * {@code FAIL_ON_UNKNOWN_PROPERTIES=false}, so the leftover keys are ignored on
     * read and dropped on the next write.
     * </p>
     */
    public static class KnowledgeBaseReference {
        /** Name of the RagConfiguration resource in the workflow */
        private String name;

        /** Override: max results (null = use KB default) */
        private Integer maxResults;

        /** Override: min similarity score (null = use KB default) */
        private Double minScore;

        /**
         * Conditions on chunk metadata, all of which a chunk must meet (AND) to be
         * retrieved. Applied by the vector store while it searches. Null or empty: no
         * filtering.
         */
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private List<RetrievalFilterCondition> filters;

        /**
         * What happens when a templated filter value renders empty: {@code noResults}
         * (default) — this knowledge base returns nothing for the turn;
         * {@code skipCondition} — only that condition is left out, with a warning,
         * which widens the search.
         */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String onEmptyFilterValue;

        public List<RetrievalFilterCondition> getFilters() {
            return filters;
        }

        public void setFilters(List<RetrievalFilterCondition> filters) {
            this.filters = filters;
        }

        public String getOnEmptyFilterValue() {
            return onEmptyFilterValue;
        }

        public void setOnEmptyFilterValue(String onEmptyFilterValue) {
            this.onEmptyFilterValue = onEmptyFilterValue;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public Integer getMaxResults() {
            return maxResults;
        }

        public void setMaxResults(Integer maxResults) {
            this.maxResults = maxResults;
        }

        public Double getMinScore() {
            return minScore;
        }

        public void setMinScore(Double minScore) {
            this.minScore = minScore;
        }
    }

    /**
     * One condition of a knowledge base reference's {@code filters}: a metadata key
     * and exactly one operator. Text values may be templates, rendered from the
     * turn's data as values.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RetrievalFilterCondition {
        /** The metadata key: {@code sourceName}, {@code ingestedAt}, … */
        private String key;

        /** Text keys: the value the chunk must have. */
        private String equals;

        /** Text keys: the chunk must have one of these values. */
        private List<String> oneOf;

        /** Date keys: on or after this date or instant. */
        private String since;

        /** Date keys: after this date (from the next day) or instant. */
        private String after;

        /** Date keys: before this date or instant. */
        private String before;

        /** Date keys: not older than this many days (of 24 hours) before now. */
        private Integer maxAgeDays;

        public String getKey() {
            return key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public String getEquals() {
            return equals;
        }

        public void setEquals(String equals) {
            this.equals = equals;
        }

        public List<String> getOneOf() {
            return oneOf;
        }

        public void setOneOf(List<String> oneOf) {
            this.oneOf = oneOf;
        }

        public String getSince() {
            return since;
        }

        public void setSince(String since) {
            this.since = since;
        }

        public String getAfter() {
            return after;
        }

        public void setAfter(String after) {
            this.after = after;
        }

        public String getBefore() {
            return before;
        }

        public void setBefore(String before) {
            this.before = before;
        }

        public Integer getMaxAgeDays() {
            return maxAgeDays;
        }

        public void setMaxAgeDays(Integer maxAgeDays) {
            this.maxAgeDays = maxAgeDays;
        }
    }

    /**
     * Default retrieval parameters for enableWorkflowRag=true mode.
     *
     * <p>
     * Historical note: this class used to declare {@code injectionStrategy}. It was
     * never read — see the note on {@link KnowledgeBaseReference} — and stored
     * configurations that still carry the key deserialize unchanged.
     * </p>
     */
    public static class RagDefaults {
        private Integer maxResults = 5;
        private Double minScore = 0.6;

        public Integer getMaxResults() {
            return maxResults;
        }

        public void setMaxResults(Integer maxResults) {
            this.maxResults = maxResults;
        }

        public Double getMinScore() {
            return minScore;
        }

        public void setMinScore(Double minScore) {
            this.minScore = minScore;
        }
    }

    /**
     * Configuration for multi-model cascading — sequential escalation from
     * cheap/fast models to expensive/powerful models based on confidence.
     */
    public static class ModelCascadeConfig {
        /** Master switch — cascade is only used when enabled */
        private boolean enabled = false;

        /**
         * Cascade strategy: "cascade" (sequential escalation, default) or "parallel"
         * (reserved: currently runs sequentially, with a deploy-time warning)
         */
        private String strategy = "cascade";

        /**
         * How to evaluate confidence: "structured_output" (default), "heuristic",
         * "judge_model", or "none"
         */
        private String evaluationStrategy = "structured_output";

        /**
         * Whether cascade also applies in agent mode (with tools). When false, agent
         * mode uses the task-level model directly.
         */
        private boolean enableInAgentMode = true;

        /** Ordered list of cascade steps (cheap → expensive) */
        private List<CascadeStep> steps;

        /**
         * Optional judge model for the {@code judge_model} evaluation strategy. Built
         * lazily via {@code ChatModelRegistry} (with vault + global-variable
         * resolution). Required when {@code evaluationStrategy = "judge_model"}.
         */
        private JudgeModelConfig judgeModel;

        /**
         * Optional sentence telling the judge model what an acceptable answer must do,
         * e.g. "The answer gives concrete steps and does not tell the user to contact
         * support". Added to the judge's instructions; the judge then rates the
         * probability that the answer addresses the user's request <em>and</em> meets
         * it. Only the judge reads it, so it has no effect on the {@code heuristic},
         * {@code structured_output} or {@code none} strategies. Null = no criterion.
         */
        private String acceptanceCriterion;

        /**
         * Optional overrides for the {@code heuristic} evaluation strategy. When null,
         * the built-in English defaults are used. Enables per-deployment localization
         * of hedging/refusal phrases and thresholds.
         */
        private HeuristicConfig heuristic;

        /**
         * Optional wall-clock ceiling (milliseconds) across the whole cascade. When the
         * accumulated duration reaches this ceiling, the cascade stops escalating and
         * returns the best response seen so far. Null = unlimited.
         */
        private Long maxTotalDurationMs;

        /**
         * Optional dollar ceiling for a single cascade run: the steps' token cost
         * (per-step pricing), plus the judge model's token cost
         * ({@link JudgeModelConfig} pricing), plus the tracked cost of the tools
         * agent-mode steps executed. When the accumulated cost reaches this ceiling,
         * the cascade stops escalating and returns the best response so far. Null =
         * unlimited. Anything without configured pricing contributes $0.
         */
        private Double maxCostPerRun;

        /**
         * Agent mode only: when a step that already executed tools escalates, hand the
         * next step that step's tool calls and results, so the stronger model continues
         * from what was done instead of re-running the whole tool loop — which
         * re-executed every side-effecting tool (a second POST, a second created agent)
         * once per escalation. Default {@code true}. Set {@code false} to start every
         * step from the conversation alone (the previous behaviour), e.g. when a
         * cross-provider escalation rejects the earlier provider's tool-call
         * transcript.
         */
        private boolean carryToolResultsOnEscalation = true;

        /** Cascade-level default input price per 1M tokens (steps may override). */
        private Double inputPricePer1M;

        /** Cascade-level default output price per 1M tokens (steps may override). */
        private Double outputPricePer1M;

        /**
         * When true, if an earlier (escalated) step scored strictly higher than the
         * finally-accepted step, the earlier step's response is returned instead.
         * Default false preserves the last-step-wins behavior.
         */
        private boolean returnBestAcrossSteps = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getStrategy() {
            return strategy;
        }

        public void setStrategy(String strategy) {
            this.strategy = strategy;
        }

        public String getEvaluationStrategy() {
            return evaluationStrategy;
        }

        public void setEvaluationStrategy(String evaluationStrategy) {
            this.evaluationStrategy = evaluationStrategy;
        }

        public boolean isEnableInAgentMode() {
            return enableInAgentMode;
        }

        public void setEnableInAgentMode(boolean enableInAgentMode) {
            this.enableInAgentMode = enableInAgentMode;
        }

        public List<CascadeStep> getSteps() {
            return steps;
        }

        public void setSteps(List<CascadeStep> steps) {
            this.steps = steps;
        }

        public JudgeModelConfig getJudgeModel() {
            return judgeModel;
        }

        public void setJudgeModel(JudgeModelConfig judgeModel) {
            this.judgeModel = judgeModel;
        }

        public String getAcceptanceCriterion() {
            return acceptanceCriterion;
        }

        public void setAcceptanceCriterion(String acceptanceCriterion) {
            this.acceptanceCriterion = acceptanceCriterion;
        }

        public HeuristicConfig getHeuristic() {
            return heuristic;
        }

        public void setHeuristic(HeuristicConfig heuristic) {
            this.heuristic = heuristic;
        }

        public Long getMaxTotalDurationMs() {
            return maxTotalDurationMs;
        }

        public void setMaxTotalDurationMs(Long maxTotalDurationMs) {
            this.maxTotalDurationMs = maxTotalDurationMs;
        }

        public boolean isCarryToolResultsOnEscalation() {
            return carryToolResultsOnEscalation;
        }

        public void setCarryToolResultsOnEscalation(boolean carryToolResultsOnEscalation) {
            this.carryToolResultsOnEscalation = carryToolResultsOnEscalation;
        }

        public Double getMaxCostPerRun() {
            return maxCostPerRun;
        }

        public void setMaxCostPerRun(Double maxCostPerRun) {
            this.maxCostPerRun = maxCostPerRun;
        }

        public Double getInputPricePer1M() {
            return inputPricePer1M;
        }

        public void setInputPricePer1M(Double inputPricePer1M) {
            this.inputPricePer1M = inputPricePer1M;
        }

        public Double getOutputPricePer1M() {
            return outputPricePer1M;
        }

        public void setOutputPricePer1M(Double outputPricePer1M) {
            this.outputPricePer1M = outputPricePer1M;
        }

        public boolean isReturnBestAcrossSteps() {
            return returnBestAcrossSteps;
        }

        public void setReturnBestAcrossSteps(boolean returnBestAcrossSteps) {
            this.returnBestAcrossSteps = returnBestAcrossSteps;
        }
    }

    /**
     * A single step in the model cascade — defines a model to try and the
     * confidence threshold required to accept its response.
     */
    public static class CascadeStep {
        /**
         * Model provider type (e.g. "openai", "anthropic"). Overrides task-level type
         * if set.
         */
        private String type;

        /**
         * Model-specific parameters. Merged with task-level params (step params win).
         */
        private Map<String, String> parameters;

        /**
         * Minimum confidence required to accept this step's response (0.0–1.0). If
         * confidence is below this threshold, escalate to the next step. Omit (null) on
         * the last step — it is always accepted.
         */
        private Double confidenceThreshold;

        /** Per-step timeout in milliseconds. Default: 30000 */
        private Long timeoutMs = 30000L;

        /**
         * Input price per 1M tokens for this step's model. Overrides the cascade-level
         * default. Used only for the cost ceiling / cost reporting. Null = no price
         * (contributes $0 to the run cost).
         */
        private Double inputPricePer1M;

        /**
         * Output price per 1M tokens for this step's model. Overrides the cascade-level
         * default. Null = no price (contributes $0 to the run cost).
         */
        private Double outputPricePer1M;

        /**
         * Cache and long-context prices for this step's model. Null = from the catalog.
         */
        private ModelPricing pricing;

        /**
         * Overrides {@code responseValidation.maxRetries} for this step: how many
         * corrective same-model re-asks it gets before the cascade escalates. 0 for an
         * expensive last-resort model. Null inherits the task's value. Clamped to 0..3.
         */
        private Integer maxFormatRetries;

        public Integer getMaxFormatRetries() {
            return maxFormatRetries;
        }

        public void setMaxFormatRetries(Integer maxFormatRetries) {
            this.maxFormatRetries = maxFormatRetries != null
                    ? Math.max(0, Math.min(ResponseValidation.MAX_RETRIES_CEILING, maxFormatRetries))
                    : null;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public Map<String, String> getParameters() {
            return parameters;
        }

        public void setParameters(Map<String, String> parameters) {
            this.parameters = parameters;
        }

        public Double getConfidenceThreshold() {
            return confidenceThreshold;
        }

        public void setConfidenceThreshold(Double confidenceThreshold) {
            this.confidenceThreshold = confidenceThreshold;
        }

        public Long getTimeoutMs() {
            return timeoutMs;
        }

        public void setTimeoutMs(Long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        public Double getInputPricePer1M() {
            return inputPricePer1M;
        }

        public void setInputPricePer1M(Double inputPricePer1M) {
            this.inputPricePer1M = inputPricePer1M;
        }

        public Double getOutputPricePer1M() {
            return outputPricePer1M;
        }

        public ModelPricing getPricing() {
            return pricing;
        }

        public void setPricing(ModelPricing pricing) {
            this.pricing = pricing;
        }

        public void setOutputPricePer1M(Double outputPricePer1M) {
            this.outputPricePer1M = outputPricePer1M;
        }
    }

    /**
     * Judge model for the {@code judge_model} confidence evaluation strategy. A
     * separate (typically cheap) model rates the confidence of a step's response.
     */
    public static class JudgeModelConfig {
        /** Provider type (e.g. "openai", "anthropic"). */
        private String type;

        /** Model-specific parameters (model name, apiKey, etc.). */
        private Map<String, String> parameters;

        /**
         * Input price per 1M tokens of the judge model. The judge runs once per
         * evaluated step, so its spend counts toward the cascade's
         * {@code maxCostPerRun} and reported cost. Null = $0 (unpriced).
         */
        private Double inputPricePer1M;

        /** Output price per 1M tokens of the judge model. Null = $0 (unpriced). */
        private Double outputPricePer1M;

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public Map<String, String> getParameters() {
            return parameters;
        }

        public void setParameters(Map<String, String> parameters) {
            this.parameters = parameters;
        }

        public Double getInputPricePer1M() {
            return inputPricePer1M;
        }

        public void setInputPricePer1M(Double inputPricePer1M) {
            this.inputPricePer1M = inputPricePer1M;
        }

        public Double getOutputPricePer1M() {
            return outputPricePer1M;
        }

        public void setOutputPricePer1M(Double outputPricePer1M) {
            this.outputPricePer1M = outputPricePer1M;
        }
    }

    /**
     * Optional overrides for the {@code heuristic} confidence evaluation strategy.
     * Any null field falls back to the built-in English default. Phrase matching is
     * case-insensitive. When no configured phrase matches a response, the evaluator
     * falls back to language-agnostic scoring (length + JSON-structure signals).
     */
    public static class HeuristicConfig {
        /** Phrases indicating hedging/uncertainty (scored {@code hedgingScore}). */
        private List<String> lowConfidencePhrases;

        /** Phrases indicating refusal (scored {@code refusalScore}). */
        private List<String> refusalPhrases;

        /**
         * Responses shorter than this many characters score {@code shortScore}. Default
         * 20.
         */
        private Integer shortLengthThreshold;

        /** Score assigned to very short responses. Default 0.3. */
        private Double shortScore;

        /** Score assigned when a refusal phrase matches. Default 0.2. */
        private Double refusalScore;

        /** Score assigned when a hedging phrase matches. Default 0.4. */
        private Double hedgingScore;

        /**
         * Score assigned to a decent-length response with no red flags. Default 0.8.
         */
        private Double defaultScore;

        public List<String> getLowConfidencePhrases() {
            return lowConfidencePhrases;
        }

        public void setLowConfidencePhrases(List<String> lowConfidencePhrases) {
            this.lowConfidencePhrases = lowConfidencePhrases;
        }

        public List<String> getRefusalPhrases() {
            return refusalPhrases;
        }

        public void setRefusalPhrases(List<String> refusalPhrases) {
            this.refusalPhrases = refusalPhrases;
        }

        public Integer getShortLengthThreshold() {
            return shortLengthThreshold;
        }

        public void setShortLengthThreshold(Integer shortLengthThreshold) {
            this.shortLengthThreshold = shortLengthThreshold;
        }

        public Double getShortScore() {
            return shortScore;
        }

        public void setShortScore(Double shortScore) {
            this.shortScore = shortScore;
        }

        public Double getRefusalScore() {
            return refusalScore;
        }

        public void setRefusalScore(Double refusalScore) {
            this.refusalScore = refusalScore;
        }

        public Double getHedgingScore() {
            return hedgingScore;
        }

        public void setHedgingScore(Double hedgingScore) {
            this.hedgingScore = hedgingScore;
        }

        public Double getDefaultScore() {
            return defaultScore;
        }

        public void setDefaultScore(Double defaultScore) {
            this.defaultScore = defaultScore;
        }

        /**
         * What the cascade does when it gets <b>no usable confidence</b>. Despite the
         * name, this covers every such case, not only a missing judge: a
         * {@code judge_model} cascade with no judge (none configured, no {@code type},
         * it failed to build), a judge call that fails, a judge reply without a usable
         * confidence, and a {@code structured_output} wrapper whose {@code confidence}
         * is present but unusable ({@code null}, {@code "high"}, {@code 7.5}). Default
         * {@code false}: the answer scores 0.0, so the step escalates — the heuristic's
         * default score accepts, and falling back to it would let every such answer
         * through unjudged. {@code true} scores it with this heuristic instead. A
         * structured-output reply with no wrapper at all (the model ignored the format)
         * is scored by the heuristic either way. Each case is counted in
         * {@code eddi.llm.confidence.unusable}.
         */
        private Boolean fallbackWhenJudgeUnavailable;

        public Boolean getFallbackWhenJudgeUnavailable() {
            return fallbackWhenJudgeUnavailable;
        }

        public void setFallbackWhenJudgeUnavailable(Boolean fallbackWhenJudgeUnavailable) {
            this.fallbackWhenJudgeUnavailable = fallbackWhenJudgeUnavailable;
        }
    }

    /**
     * Configuration for rolling conversation summary (Strategy 2).
     * <p>
     * When enabled, older conversation turns are incrementally compressed into a
     * running summary. The LLM sees: {@code [system prompt + summary] +
     * [recent N turns verbatim]}. A built-in {@code conversationRecall} tool allows
     * the agent to drill back into summarized turns on demand.
     */
    public static class ConversationSummaryConfig {

        /** Master switch — summary is only generated when enabled. */
        private boolean enabled = false;

        /**
         * LLM provider for summarization (should be cheap/fast). When unset, the parent
         * LLM task's provider is inherited.
         * <p>
         * Finding F13: this used to default to a hardcoded {@code "anthropic"}, so
         * enabling {@code conversationSummary} on, say, an OpenAI agent silently tried
         * to call a vendor the deployment may hold no credentials for — and the failure
         * was swallowed as a WARN, leaving the rolling summary permanently empty.
         */
        private String llmProvider;

        /**
         * Model for summarization. When unset, the parent LLM task's model is inherited
         * (previously hardcoded to a specific Anthropic model — see
         * {@link #llmProvider}).
         */
        private String llmModel;

        /** Maximum tokens for the generated summary. */
        private int maxSummaryTokens = 800;

        /**
         * When true, the summarization prompt tells the LLM to skip facts already
         * captured as persistent properties — focusing only on reasoning, sequence, and
         * implicit context.
         */
        private boolean excludePropertiesFromSummary = true;

        /**
         * Number of recent conversation steps to keep verbatim alongside the summary.
         * Everything older is covered by the rolling summary.
         */
        /**
         * What a window below 1 becomes ({@link #validate()}, and the history limit).
         */
        public static final int DEFAULT_RECENT_WINDOW_STEPS = 5;

        private int recentWindowSteps = DEFAULT_RECENT_WINDOW_STEPS;

        /**
         * Maximum number of verbatim turns returned per
         * {@code recallConversationDetail} tool invocation. Prevents flooding context
         * with recalled history.
         */
        private int maxRecallTurns = 20;

        /**
         * Most conversation turns folded into the summary by a single update. A
         * conversation that enabled summarization late (or whose summarizer failed for
         * a while) catches up over several turns instead of sending its whole backlog
         * in one request — which, once it outgrew the summarizer's context window,
         * failed on every turn from then on and was paid for every time.
         */
        private int maxTurnsPerUpdate = 20;

        /**
         * Character ceiling on the complete content sent in a single update: the
         * previous summary, its section headings and the new turns. The previous
         * summary's share is reserved first and the batch of new turns is shortened
         * turn by turn to fit the rest; a single turn larger than the rest is cut. The
         * previous summary itself is never cut — when it leaves the new turns less than
         * a quarter of this budget, the update is skipped with a WARN and the
         * unsummarized turns keep reaching the model verbatim until this ceiling is
         * raised. Lowering {@code maxSummaryTokens} does not release that state: the
         * stored summary is not rewritten while updates are skipped. It only keeps the
         * summaries written after updates resume small enough not to get there again.
         */
        private int maxCharsPerUpdate = 60_000;

        /**
         * Custom summarization prompt override. When null, a default structured prompt
         * is used that preserves goals, decisions, reasoning, and tone.
         */
        private String summarizationPrompt;

        /**
         * When true, the summarizer is told to end every point with the conversation
         * steps it came from ({@code [turns 4-7]}, numbered as
         * {@code conversationRecall} reads them), to copy numbers verbatim and to write
         * "unclear in source" rather than guess — and its answer is checked, without a
         * model, before it is stored: every citation must lie in the summarized range
         * and every number must appear verbatim in the turns it cites. Off by default;
         * while off, the check never runs and the prompt is unchanged.
         */
        private boolean citeSources = false;

        /**
         * What happens to a summary that fails the {@link #citeSources} check:
         * {@code keep} (store it anyway — the default), {@code retry_once} (one more
         * summarizer call with the problems listed, screened and spend-checked like the
         * first; if that fails too, as {@code fallback_to_previous}) or
         * {@code fallback_to_previous} (discard it; the previous summary and its
         * boundary stay, and the next turn tries again). Unknown values log a WARN and
         * act as {@code keep}. Ignored while {@code citeSources} is false.
         */
        private String onValidationFailure = "keep";

        /**
         * Validate and sanitize configuration values. Enforces sensible floor values to
         * prevent IndexOutOfBoundsException (negative window), wasteful LLM calls (zero
         * window triggers every turn), and NPE (null provider).
         */
        public void validate() {
            if (recentWindowSteps < 1) {
                recentWindowSteps = DEFAULT_RECENT_WINDOW_STEPS;
            }
            if (maxRecallTurns < 1) {
                maxRecallTurns = 20;
            }
            if (maxSummaryTokens < 100) {
                maxSummaryTokens = 800;
            }
            if (maxTurnsPerUpdate < 1) {
                maxTurnsPerUpdate = 20;
            }
            if (maxCharsPerUpdate < 1000) {
                maxCharsPerUpdate = 60_000;
            }
            // llmProvider/llmModel are deliberately NOT defaulted here any more: a blank
            // value means "inherit the parent LLM task", which only the caller can
            // resolve (see LlmTask.resolveEffectiveSummaryConfig). Defaulting them to a
            // vendor here is what made the summary unauthenticatable (finding F13).
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getLlmProvider() {
            return llmProvider;
        }

        public void setLlmProvider(String llmProvider) {
            this.llmProvider = llmProvider;
        }

        public String getLlmModel() {
            return llmModel;
        }

        public void setLlmModel(String llmModel) {
            this.llmModel = llmModel;
        }

        public int getMaxSummaryTokens() {
            return maxSummaryTokens;
        }

        public void setMaxSummaryTokens(int maxSummaryTokens) {
            this.maxSummaryTokens = maxSummaryTokens;
        }

        public int getMaxTurnsPerUpdate() {
            return maxTurnsPerUpdate;
        }

        public void setMaxTurnsPerUpdate(int maxTurnsPerUpdate) {
            this.maxTurnsPerUpdate = maxTurnsPerUpdate;
        }

        public int getMaxCharsPerUpdate() {
            return maxCharsPerUpdate;
        }

        public void setMaxCharsPerUpdate(int maxCharsPerUpdate) {
            this.maxCharsPerUpdate = maxCharsPerUpdate;
        }

        public boolean isExcludePropertiesFromSummary() {
            return excludePropertiesFromSummary;
        }

        public void setExcludePropertiesFromSummary(boolean excludePropertiesFromSummary) {
            this.excludePropertiesFromSummary = excludePropertiesFromSummary;
        }

        public int getRecentWindowSteps() {
            return recentWindowSteps;
        }

        public void setRecentWindowSteps(int recentWindowSteps) {
            this.recentWindowSteps = recentWindowSteps;
        }

        public int getMaxRecallTurns() {
            return maxRecallTurns;
        }

        public void setMaxRecallTurns(int maxRecallTurns) {
            this.maxRecallTurns = maxRecallTurns;
        }

        public String getSummarizationPrompt() {
            return summarizationPrompt;
        }

        public void setSummarizationPrompt(String summarizationPrompt) {
            this.summarizationPrompt = summarizationPrompt;
        }

        public boolean isCiteSources() {
            return citeSources;
        }

        public void setCiteSources(boolean citeSources) {
            this.citeSources = citeSources;
        }

        public String getOnValidationFailure() {
            return onValidationFailure;
        }

        public void setOnValidationFailure(String onValidationFailure) {
            this.onValidationFailure = onValidationFailure;
        }
    }

    /**
     * Behavioral counterweight configuration. Controls engine-level safety
     * injection into LLM system prompts.
     * <p>
     * Level presets:
     * <ul>
     * <li>{@code normal} — no injection (default when absent)</li>
     * <li>{@code cautious} — declare intent, prefer clarification, verify
     * assumptions</li>
     * <li>{@code strict} — all of cautious plus one-step-at-a-time, flag state
     * changes</li>
     * </ul>
     *
     * @since 6.0.0
     */
    public static class CounterweightConfig {
        private boolean enabled = false;
        private String level = "normal";
        private String placement = "suffix";
        private List<String> customInstructions;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getLevel() {
            return level;
        }

        public void setLevel(String level) {
            this.level = level;
        }

        public String getPlacement() {
            return placement;
        }

        public void setPlacement(String placement) {
            this.placement = placement;
        }

        public List<String> getCustomInstructions() {
            return customInstructions;
        }

        public void setCustomInstructions(List<String> customInstructions) {
            this.customInstructions = customInstructions;
        }
    }

    /**
     * Identity masking rules. Prepended to the system prompt to prevent the agent
     * from revealing its nature, model names, or internal infrastructure.
     *
     * @since 6.0.0
     */
    public static class IdentityMaskingConfig {
        private boolean enabled = false;
        private List<String> rules = new ArrayList<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public List<String> getRules() {
            return rules;
        }

        public void setRules(List<String> rules) {
            this.rules = rules;
        }
    }

    /**
     * Controls how tool specifications are presented to the LLM.
     *
     * @since 6.0.0
     */
    public enum ToolLoadingStrategy {
        /** All tool specs sent in every request (default, backward compatible) */
        EAGER,
        /**
         * Only a {@code discover_tools} meta-tool is sent initially. The LLM calls it
         * to search available tools, and matching specs are injected for subsequent
         * iterations. Saves tokens for agents with many tools.
         */
        LAZY
    }
}
