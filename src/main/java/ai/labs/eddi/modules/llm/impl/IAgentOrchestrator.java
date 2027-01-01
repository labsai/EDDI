/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.modules.llm.capability.JsonResponseFormatPolicy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;

import java.util.List;

/**
 * The tool-calling agent loop, as a contract (R2 step 6): run a turn's tools,
 * or resume one that paused for human approval.
 * <p>
 * Two abstract methods, because there are exactly two ways into the loop; the
 * defaults around them are what a caller asks of the loop without entering it
 * (whether this turn has tools, a format re-ask, the tool cost so far).
 * Everything else {@code AgentOrchestrator} exposes — {@code buildToolSetup},
 * the assorted gate/budget/reflection helpers — is either internal or reached
 * by tests, and putting it here would turn a seam into a second copy of the
 * class's surface.
 * <p>
 * Lives in {@code ai.labs.eddi.modules.llm.impl} rather than an {@code api}
 * package on purpose: {@link AgentOrchestrator.ExecutionResult} is
 * package-private, and promoting it purely to satisfy an interface's placement
 * would widen a genuinely internal type. Every consumer ({@code LlmTask},
 * {@code CascadingModelExecutor}) already lives here.
 * <p>
 * Package-private, like {@code AgentOrchestrator} itself — a public interface
 * whose methods return a package-private record would compile but could not be
 * called from outside anyway, which is a worse kind of false advertising than
 * simply matching the visibility that already exists.
 * <p>
 * The point of the interface is substitutability at the call sites — a test or
 * a future decorator (tracing, a recording harness, a per-tenant policy
 * wrapper) can stand in for the orchestrator without subclassing a 30-parameter
 * constructor. The 13 orchestrator test classes are unaffected: they construct
 * the concrete class and keep reaching its package-private internals, which is
 * why this is a pure-move commit and not a migration.
 */
interface IAgentOrchestrator {

    /**
     * Runs the tool-calling loop for a turn — discovers and registers every tool
     * source, then drives the model until it stops requesting tools, the iteration
     * budget runs out, or a gated call pauses the turn for human approval.
     *
     * @param effectiveToolApprovals
     *            the task-scoped tool-approval config if the task set one, else the
     *            agent-level default; the exact config a pause records
     * @param transcriptMaxBytes
     *            cap for freezing the transcript into a
     *            {@link PendingToolCallBatch} should this turn re-pause
     * @param jsonPolicy
     *            decides per request whether {@code ResponseFormat.JSON} is set
     */
    AgentOrchestrator.ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage,
                                                            List<ChatMessage> chatMessages, LlmConfiguration.Task task, IConversationMemory memory,
                                                            ToolApprovalsConfig effectiveToolApprovals, int llmTaskIndex, int transcriptMaxBytes,
                                                            JsonResponseFormatPolicy jsonPolicy)
            throws LifecycleException;

    /**
     * As above, additionally recording each completed tool call and its result into
     * {@code exchangeRecorder} while the loop runs, so a caller that abandons the
     * run — a cascade step that timed out or failed — still knows which tools
     * already executed. The default ignores the recorder, which leaves such a
     * caller exactly where it was before recording existed: nothing to carry.
     */
    default AgentOrchestrator.ExecutionResult executeIfToolsEnabled(ChatModel chatModel, String systemMessage,
                                                                    List<ChatMessage> chatMessages, LlmConfiguration.Task task,
                                                                    IConversationMemory memory, ToolApprovalsConfig effectiveToolApprovals,
                                                                    int llmTaskIndex, int transcriptMaxBytes, JsonResponseFormatPolicy jsonPolicy,
                                                                    ToolExchangeRecorder exchangeRecorder)
            throws LifecycleException {
        return executeIfToolsEnabled(chatModel, systemMessage, chatMessages, task, memory, effectiveToolApprovals, llmTaskIndex,
                transcriptMaxBytes, jsonPolicy);
    }

    /**
     * Whether {@link #executeIfToolsEnabled} would run the tool loop for this task
     * this turn on a tool other than the reply tool of {@code answerMode: "tool"}.
     * It is answered from the same tool assembly the loop runs on, so the tools a
     * workflow's {@code httpcalls} and {@code mcpcalls} contribute, attachments and
     * lazy placeholders count exactly as they do there;
     * {@link LlmConfiguration.Task#isAgentMode()} sees only the task's own
     * {@code tools}, {@code enableBuiltInTools} and {@code a2aAgents}.
     * <p>
     * A caller that has to know before the model phase starts — the model cascade's
     * tool decision, {@code enableInAgentMode}, the cost reservation's round count
     * — asks this once per turn. The default answers {@code false}: an
     * implementation that cannot tell offers no tools beyond what the task's own
     * configuration says.
     */
    default boolean offersTools(LlmConfiguration.Task task, IConversationMemory memory) {
        return false;
    }

    /**
     * A short paragraph for the system prompt of a turn that answers into a group
     * discussion other people take part in, when that keeps something of the user's
     * own from the agent (their document library, their personal memories): what is
     * unavailable, why, and what to suggest instead, so the agent can say so
     * instead of looking for a tool it does not have. Empty for every other turn.
     */
    default String sharedDiscussionNotice(LlmConfiguration.Task task, IConversationMemory memory) {
        return "";
    }

    /**
     * Asks the model for its final answer once more over a transcript that already
     * holds the tool results (system, history, the loop's tool exchange, and
     * usually a corrective user message) — the format re-ask of
     * {@code responseValidation} in tool mode. <b>It is a single model call: no
     * tool is executed, and a tool request in the answer is ignored.</b> The tool
     * specifications are sent only so the transcript stays valid for providers that
     * require them next to tool-call messages.
     * <p>
     * The default returns {@code null} ("cannot re-ask"); the caller then keeps the
     * reply it has.
     *
     * @param maxOutputTokens
     *            overrides the output-token cap for this request, or null
     * @return the reply text and metadata (token usage), or null when unsupported
     */
    default AgentOrchestrator.ExecutionResult reaskFinalAnswer(ChatModel chatModel, List<ChatMessage> transcript, Integer maxOutputTokens,
                                                               LlmConfiguration.Task task, IConversationMemory memory,
                                                               JsonResponseFormatPolicy jsonPolicy)
            throws LifecycleException {
        return null;
    }

    /**
     * Resumes a turn that paused on a gated tool call, applying the human's
     * verdicts and continuing the same loop from the iteration that paused.
     *
     * @param batch
     *            the durable snapshot taken at pause time — transcript, gated
     *            calls, iteration index, and the tool-approval config that gated it
     * @param decision
     *            the human's verdict, either one blanket outcome or per-call
     */
    AgentOrchestrator.ExecutionResult resumeToolLoop(ChatModel chatModel, LlmConfiguration.Task task,
                                                     IConversationMemory memory, PendingToolCallBatch batch, HitlDecision decision,
                                                     boolean toolHitlEnabled,
                                                     JsonResponseFormatPolicy jsonPolicy)
            throws LifecycleException;

    /**
     * The tool cost tracked for a conversation so far, in USD — what a caller
     * snapshots around a run whose own result may never arrive (a cascade step that
     * times out still spent its tools' money). {@code 0.0} when nothing is tracked,
     * or when the implementation does not track tool cost at all.
     */
    default double conversationToolCost(String conversationId) {
        return 0.0;
    }
}
