/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyOverlayService;
import ai.labs.eddi.engine.hitl.HitlPlanBinding;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.HitlToolCallPreview;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovals;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.ClearedToolCalls;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalEntry;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalFailedException;
import ai.labs.eddi.engine.hitl.tools.SelfUngatingGuard;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.org.OrgSecurityException;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.modules.llm.tools.ToolNameResolver;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.capability.JsonResponseFormatPolicy;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolContextBudget;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.ToolExecutor;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Resumes a turn that paused on a gated tool call (R2 step 5): replay the
 * transcript, apply the human's verdicts call by call, then hand back to the
 * same loop the live path uses. Extracted from {@code AgentOrchestrator} as a
 * pure move — no behavior change.
 * <p>
 * <b>Shares one pipeline with the live path, deliberately.</b> Every approved
 * call goes through {@link ToolLoopRunner#executeSingleToolCallResult} and the
 * continuation through {@link ToolLoopRunner#runToolCallLoop}, so rate limits,
 * cache hits, cost charges, tenant budgets and LAZY activation behave
 * identically whether a call was requested by the model or approved by a
 * person. Reimplementing any of that here is the single most likely way to make
 * post-approval execution quietly diverge from normal execution, which is
 * exactly the kind of drift nobody notices until an audit.
 * <p>
 * Holds a reference back to {@link AgentOrchestrator} for what the
 * history-rebuild fallback needs from the facade ({@code collectEnabledTools}
 * and the shared {@code conversationHistoryBuilder}). Same pattern and same
 * safety argument as {@code MemberTurnExecutor}'s self-reference in R1 — the
 * constructor only stores it.
 * <p>
 * The {@code ToolSetup} is <em>passed in</em> rather than resolved through that
 * back-reference. The reference is captured at construction, so calling
 * {@code buildToolSetup} on it would bypass an override of that method on the
 * instance actually invoked — and since the setup carries the
 * {@code toolRequestResolvers} map that enforces request pinning, the seam that
 * detaches is precisely the one a test injects a resolver through.
 * <p>
 * The cost baseline is snapshotted before the verdict loop, not after: that
 * loop charges the conversation's cost tracker for every approved call, so a
 * later baseline would exclude from {@code toolCostUsd} precisely the calls a
 * human signed off on.
 */
class ToolLoopResumer {

    private static final Logger LOGGER = Logger.getLogger(ToolLoopResumer.class);

    /**
     * Serializes the rejection / amended-result envelopes handed back to the model.
     * Moved here with its only two callers; nothing else ever used it.
     */
    private static final ObjectMapper ENVELOPE_MAPPER = new ObjectMapper();

    /**
     * Reads the approver binding the resume path set. Safe to share: the bindings
     * {@code CallerIdentityContext} manages live in static {@code ThreadLocal}s, so
     * every instance sees the same state (the pattern
     * {@code McpToolProviderManager} uses for its unbound context).
     */
    private static final CallerIdentityContext CALLER_CONTEXT = new CallerIdentityContext(null, null);

    private final AgentOrchestrator orchestrator;
    private final ToolLoopRunner toolLoopRunner;
    private final ToolApprovalGateSupport gateSupport;
    private final ChatTranscriptCodec chatTranscriptCodec;
    private final IHitlToolJournalStore journalStore;

    ToolLoopResumer(AgentOrchestrator orchestrator, ToolLoopRunner toolLoopRunner,
            ToolApprovalGateSupport gateSupport, ChatTranscriptCodec chatTranscriptCodec,
            IHitlToolJournalStore journalStore) {
        this.orchestrator = orchestrator;
        this.toolLoopRunner = toolLoopRunner;
        this.gateSupport = gateSupport;
        this.chatTranscriptCodec = chatTranscriptCodec;
        this.journalStore = journalStore;
    }

    private Optional<JournalEntry> findAttempt(String conversationId, String pauseEpoch, PendingToolCallBatch.PendingToolCall c) {
        return journal("look up", c, () -> journalStore.find(conversationId, pauseEpoch, c.getCallId()));
    }

    /**
     * Every use of the journal goes through here, so its failure keeps its type and
     * is never taken for one of the model phase that follows.
     */
    private static <T> T journal(String step, PendingToolCallBatch.PendingToolCall c, Supplier<T> access) {
        try {
            return access.get();
        } catch (RuntimeException e) {
            throw new JournalFailedException("The execution journal failed to " + step + " call '" + c.getCallId() + "' of tool '" + c.getToolName()
                    + "' — the resume stops here", e);
        }
    }

    /** The pauses between the attempts to record a result. */
    static long[] recordRetryPausesMillis = {200L, 800L, 2_000L};
    /**
     * No further attempt starts once the earlier ones and the pauses took this
     * long: against a store that does not answer, one attempt alone can take the
     * driver's full timeout, and the client is waiting.
     */
    static final long RECORD_RETRY_BUDGET_MILLIS = 5_000L;

    /**
     * Records the result of a call that has just run. Unlike a claim this may be
     * repeated: it writes the same entry again, and the tool is not involved. Worth
     * a few attempts, because without the entry the call's outcome counts as
     * unknown for good.
     */
    private void recordExecuted(String conversationId, String pauseEpoch, PendingToolCallBatch.PendingToolCall c, String result) {
        String capped = ToolApprovalGateSupport.capUtf8(result, AgentOrchestrator.JOURNAL_RESULT_MAX_BYTES);
        journal("record the result of", c, () -> {
            long started = System.nanoTime();
            for (int attempt = 0;; attempt++) {
                try {
                    journalStore.markExecuted(conversationId, pauseEpoch, c.getCallId(), capped);
                    return null;
                } catch (OrgSecurityException refused) {
                    throw refused; // another org's entry goes on holding the key
                } catch (RuntimeException e) {
                    if (attempt >= recordRetryPausesMillis.length) {
                        throw e;
                    }
                    long pauseMillis = recordRetryPausesMillis[attempt];
                    long spentMillis = (System.nanoTime() - started) / 1_000_000L;
                    if (spentMillis + pauseMillis > RECORD_RETRY_BUDGET_MILLIS || !sleep(pauseMillis)) {
                        throw e;
                    }
                    LOGGER.warnf("Recording the result of call '%s' of tool '%s' failed (%s), trying again", sanitize(c.getCallId()),
                            sanitize(c.getToolName()), sanitize(e.getMessage()));
                }
            }
        });
    }

    /**
     * A claim that cannot be given up stays {@code EXECUTING}: a later resume then
     * reports the call as "outcome unknown" and does not run it.
     */
    private void releaseRefusedClaim(String conversationId, String pauseEpoch, PendingToolCallBatch.PendingToolCall c) {
        try {
            journalStore.releaseClaim(conversationId, pauseEpoch, c.getCallId());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not release the claim of refused call '%s' of tool '%s': %s", sanitize(c.getCallId()), sanitize(c.getToolName()),
                    sanitize(e.getMessage()));
        }
    }

    /** @return false when the thread is interrupted, which stays set */
    private static boolean sleep(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * What became of the calls of a batch whose tool loop is not entered.
     *
     * @param trace
     *            one entry per call, for the turn's tool trace
     * @param alreadyRan
     *            the tools an earlier attempt at this pause executed
     * @param outcomeUnknown
     *            the tools an earlier attempt started without recording a result
     * @param approvedNotRun
     *            the tools that were approved now and are not executed
     */
    record CallsWithoutLoop(List<Map<String, Object>> trace, List<String> alreadyRan, List<String> outcomeUnknown,
            List<String> approvedNotRun) {

        /** Whether an earlier attempt executed, or may have executed, a call. */
        boolean anyRan() {
            return !alreadyRan.isEmpty() || !outcomeUnknown.isEmpty();
        }

        /** For the conversation; empty when every call was rejected and none ran. */
        String notice() {
            var sentences = new ArrayList<String>();
            if (!alreadyRan.isEmpty()) {
                sentences.add("Already carried out: " + String.join(", ", alreadyRan) + ".");
            }
            if (!outcomeUnknown.isEmpty()) {
                sentences.add("Started earlier with an unknown outcome, please check: " + String.join(", ", outcomeUnknown) + ".");
            }
            if (!approvedNotRun.isEmpty()) {
                sentences.add("Approved but not carried out: " + String.join(", ", approvedNotRun) + ".");
            }
            return String.join(" ", sentences);
        }
    }

    /**
     * Asked before anything else of the resume. A database that does not answer can
     * hold each read for the driver's full timeout (30 s with MongoDB), and what is
     * read on the way to the tool loop would add up to the turn's time limit: the
     * resume would then end as interrupted instead of giving the approval back.
     *
     * @throws JournalFailedException
     *             when the journal cannot be asked
     */
    static void requireJournal(IHitlToolJournalStore journalStore, String conversationId, PendingToolCallBatch batch) {
        if (journalStore != null && batch.getCalls() != null && !batch.getCalls().isEmpty()) {
            var first = batch.getCalls().getFirst();
            journal("look up", first, () -> journalStore.find(conversationId, batch.getPauseEpoch(), first.getCallId()));
        }
    }

    /**
     * For a resume that ends before the tool loop (a spending limit, a changed
     * configuration): accounts for every call of the batch, so that one an earlier
     * attempt at this pause already ran is not reported as never executed, and an
     * approved one does not vanish without a word. Reads the journal and claims
     * nothing.
     *
     * @throws JournalFailedException
     *             when the journal cannot be asked
     */
    static CallsWithoutLoop withoutLoop(IHitlToolJournalStore journalStore, String conversationId, PendingToolCallBatch batch,
                                        HitlDecision decision, String reason) {
        var trace = new ArrayList<Map<String, Object>>();
        var alreadyRan = new ArrayList<String>();
        var outcomeUnknown = new ArrayList<String>();
        var approvedNotRun = new ArrayList<String>();
        for (PendingToolCallBatch.PendingToolCall c : batch.getCalls() != null ? batch.getCalls() : List.<PendingToolCallBatch.PendingToolCall>of()) {
            ToolCallDecision perCall = decision != null && decision.getToolDecisions() != null
                    ? decision.getToolDecisions().get(c.getCallId())
                    : null;
            HitlDecision.HitlVerdict verdict = perCall != null && perCall.getVerdict() != null
                    ? perCall.getVerdict()
                    : decision != null ? decision.getVerdict() : null;
            Optional<JournalEntry> prior = journalStore == null
                    ? Optional.empty()
                    : journal("look up", c, () -> journalStore.find(conversationId, batch.getPauseEpoch(), c.getCallId()));
            if (prior.isPresent()) {
                boolean executed = prior.get().status() == IHitlToolJournalStore.Status.EXECUTED;
                (executed ? alreadyRan : outcomeUnknown).add(c.getToolName());
                trace.add(Map.of("type", executed ? "hitl_replayed" : "hitl_outcome_unknown", "tool", c.getToolName(), "callId", c.getCallId()));
            } else if (verdict == HitlDecision.HitlVerdict.APPROVED) {
                approvedNotRun.add(c.getToolName());
                trace.add(Map.of("type", "hitl_not_executed", "tool", c.getToolName(), "callId", c.getCallId(), "reason", reason));
            } else {
                trace.add(rejectedEntry(c, perCall));
            }
        }
        return new CallsWithoutLoop(trace, alreadyRan, outcomeUnknown, approvedNotRun);
    }

    /**
     * The stored trace entry for a call a human declined: the call's identity, the
     * reviewer's own note for it when they gave one, and the arguments that were
     * declined - redacted exactly as the {@code tool_call} step redacts them, so a
     * receipt rebuilt after a reload can say what was refused.
     */
    static Map<String, Object> rejectedEntry(PendingToolCallBatch.PendingToolCall c, ToolCallDecision perCallDecision) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("type", "hitl_rejected");
        entry.put("tool", c.getToolName());
        entry.put("callId", c.getCallId());
        String callNote = perCallDecision != null ? perCallDecision.getNote() : null;
        if (callNote != null && !callNote.isBlank()) {
            entry.put("note", SecretRedactionFilter.redact(callNote));
        }
        if (c.getArgumentsRaw() != null) {
            entry.put("arguments", HitlToolCallPreview.recordedCopyOf(c.getArgumentsRaw()));
        }
        return entry;
    }

    /**
     * Reports a call the journal already holds an attempt of: an {@code EXECUTED}
     * entry's stored result is replayed (never re-executed); anything else — a
     * claim left {@code EXECUTING} by a crash inside the tool, or no entry where
     * one was expected — is the honest at-most-once outcome: unknown.
     */
    private void reportPriorAttempt(Optional<IHitlToolJournalStore.JournalEntry> prior, PendingToolCallBatch.PendingToolCall c,
                                    String amended, IConversationMemory memory, LlmConfiguration.Task task,
                                    Map<String, String> toolCanonicalNames, List<ChatMessage> currentMessages,
                                    List<Map<String, Object>> trace, ClearedToolCalls clearedCalls) {
        if (prior.isPresent() && prior.get().status() == IHitlToolJournalStore.Status.EXECUTED) {
            // Replay the stored result — NEVER re-execute (no checkpoint re-fire).
            currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c), prior.get().resultCapped()));
            trace.add(Map.of("type", "hitl_replayed", "tool", c.getToolName(), "callId", c.getCallId()));
            emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_OK);
        } else {
            // EXECUTING (crash inside the tool) — honest at-most-once outcome.
            currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                    "{\"status\":\"EXECUTION_OUTCOME_UNKNOWN\",\"message\":\"a previous execution attempt was interrupted; "
                            + "it may or may not have taken effect — verify externally before retrying\"}"));
            auditOutcomeUnknown(memory, c);
            trace.add(Map.of("type", "hitl_outcome_unknown", "tool", c.getToolName(), "callId", c.getCallId()));
            emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_ERROR);
        }
        clearedCalls.clear(c.getCallId(), c.getToolName(), amended != null ? amended : c.getArgumentsRaw());
    }

    /**
     * Closes a gated call that was settled without the tool loop running it, for a
     * client watching the resume. Status only.
     */
    private static void emitToolResult(IConversationMemory memory, LlmConfiguration.Task task, Map<String, String> toolCanonicalNames,
                                       PendingToolCallBatch.PendingToolCall c, String status) {
        ConversationEventSink sink = memory != null ? memory.getEventSink() : null;
        if (sink == null) {
            return;
        }
        try {
            // A tool_result always follows its tool_call in the same stream. A call
            // settled here never reached the loop's own announcement (any tool_call
            // was on the stream of the turn that paused), so announce it first, with
            // the display resolved exactly as the loop resolves it.
            ToolDisplay display = task != null
                    ? ToolDisplayResolver.resolve(task.getToolDisplay(), c.getToolName(),
                            ToolNameResolver.canonical(c.getToolName(), toolCanonicalNames), c.getArgumentsRaw())
                    : null;
            sink.onToolCall(c.getToolName(), c.getCallId(), display);
            sink.onToolResult(c.getToolName(), c.getCallId(), status, 0L);
        } catch (RuntimeException e) {
            LOGGER.debug("Event sink failed on tool_result; ignoring", e);
        }
    }

    /**
     * The resume path itself. Reached through
     * {@code AgentOrchestrator#resumeToolLoop}, which supplies {@code setup} and
     * the JSON response-format policy so the continuation's requests match what the
     * live loop would have sent.
     */
    AgentOrchestrator.ExecutionResult resumeToolLoop(ChatModel chatModel, LlmConfiguration.Task task, IConversationMemory memory,
                                                     PendingToolCallBatch batch,
                                                     HitlDecision decision, boolean toolHitlEnabled,
                                                     JsonResponseFormatPolicy jsonPolicy,
                                                     AgentOrchestrator.ToolSetup setup)
            throws LifecycleException {
        String conversationId = memory.getConversationId();
        double toolCostAtStart = toolLoopRunner.conversationToolCost(conversationId);
        try {
            return applyVerdictsAndContinue(chatModel, task, memory, batch, decision, toolHitlEnabled, jsonPolicy, setup);
        } catch (JournalFailedException journalFailed) {
            // Nothing of this resume is stored, but the approved calls before the failure
            // ran and a later resume does not run them again: their cost rides on the
            // failure, the one place it can still be recorded from.
            throw UnrecordedSpend.attach(journalFailed, Map.of(), 0.0, toolLoopRunner.toolCostDelta(conversationId, toolCostAtStart));
        }
    }

    private AgentOrchestrator.ExecutionResult applyVerdictsAndContinue(ChatModel chatModel, LlmConfiguration.Task task,
                                                                       IConversationMemory memory, PendingToolCallBatch batch,
                                                                       HitlDecision decision, boolean toolHitlEnabled,
                                                                       JsonResponseFormatPolicy jsonPolicy, AgentOrchestrator.ToolSetup setup)
            throws LifecycleException {

        String conversationId = memory.getConversationId();
        String pauseEpoch = batch.getPauseEpoch();
        // Seeded with what the turn already did before the pause, so one list is the
        // turn's trace for everything downstream: the per-turn tool-call cap counts
        // the calls made before the pause (it used to restart from zero here), and a
        // continuation that pauses again freezes the whole turn, not just its own
        // part, into the next batch.
        List<Map<String, Object>> trace = new ArrayList<>();
        if (batch.getTraceSoFar() != null) {
            trace.addAll(batch.getTraceSoFar());
        }

        // Tool-cost baseline, snapshotted BEFORE the verdict loop below — that loop
        // runs every human-approved gated call through executeToolWrapped, which
        // charges the conversation's cost tracker. A baseline taken after it would
        // already contain those charges, so the delta reported as toolCostUsd (and
        // hence the audit ledger's dollar figure) would exclude exactly the calls a
        // human explicitly approved. The live path (executeWithTools) snapshots
        // before any tool runs; this is the same contract.
        double toolCostBefore = toolLoopRunner.conversationToolCost(conversationId);

        // What this batch's approved calls may not write to (L13): the agent, its
        // workflows and their extension resources, read from the stores once here.
        // A mocked orchestrator answers null; the agent id alone is then the gate.
        SelfUngatingGuard.Protection protection = orchestrator.protectionFor(memory);
        if (protection == null) {
            protection = SelfUngatingGuard.Protection.ofAgent(memory.getAgentId());
        }

        // Step 2 (tooling rebuilt via the shared setup, SAME as the live path) is the
        // caller's job: AgentOrchestrator#resumeToolLoop calls buildToolSetup and
        // hands the result down. Resolving it here through the back-reference instead
        // would bind the call to the orchestrator captured at construction, which
        // silently detaches the seam a test spies on — and the resolver map this
        // method reads to enforce request pinning is exactly what such a test injects.
        boolean isLazy = task.getToolLoadingStrategy() == LlmConfiguration.ToolLoadingStrategy.LAZY;

        // Restore the active-spec surface. For LAZY, reactivate exactly the specs that
        // were active at pause time (activatedToolNames); otherwise the full set.
        List<ToolSpecification> activeSpecs = restoreActiveSpecs(setup, isLazy, batch.getActivatedToolNames());
        if (isLazy) {
            // Plus whatever this turn recorded after the batch was frozen (or before,
            // for a batch that predates the record). The approved calls below run by
            // name either way: every executor is registered whether or not its spec
            // is active, and they never pass the not-activated refusal.
            // restoreActiveSpecs returns a fresh mutable list for LAZY.
            LazyToolCatalog.reactivate(memory, task, setup.builtInSpecs(), activeSpecs);
        }

        // ── Step 1: reconstitute the transcript (primary) or fall back to rebuild ──
        List<ChatMessage> currentMessages = new ArrayList<>();
        boolean transcriptRestored = false;
        if (!batch.isTranscriptOmitted() && batch.getChatTranscriptJson() != null) {
            try {
                currentMessages.addAll(chatTranscriptCodec.deserialize(batch.getChatTranscriptJson()));
                transcriptRestored = true;
            } catch (ChatTranscriptCodec.TranscriptCodecException e) {
                LOGGER.warnf("HITL resume: transcript restore failed (%s) — falling back to history rebuild for conversation '%s'",
                        e.getMessage(), sanitize(conversationId));
            }
        }
        if (!transcriptRestored) {
            currentMessages.addAll(fallbackRebuildMessages(task, memory, batch));
        }
        trace.add(Map.of("type", "hitl_resume", "transcriptRestored", transcriptRestored));

        // ── Step 3: apply verdicts in batch order ──
        ClearedToolCalls clearedCalls = ClearedToolCalls.none();
        Map<String, ToolExecutor> toolExecutors = setup.toolExecutors();
        HitlDecision.HitlVerdict topVerdict = decision.getVerdict();
        Map<String, ToolCallDecision> perCall = decision.getToolDecisions() != null ? decision.getToolDecisions() : Map.of();

        // Per-request execution controls (mirrors the live loop).
        boolean enableRateLimiting = task.getEnableRateLimiting() != null ? task.getEnableRateLimiting() : true;
        boolean enableCaching = task.getEnableToolCaching() != null ? task.getEnableToolCaching() : true;
        boolean enableCostTracking = task.getEnableCostTracking() != null ? task.getEnableCostTracking() : true;
        int defaultRateLimit = task.getDefaultRateLimit() != null ? task.getDefaultRateLimit() : 100;
        Map<String, Integer> toolRateLimits = task.getToolRateLimits();
        Map<String, String> toolCanonicalNames = setup.toolCanonicalNames();
        // Provenance for the tool-result guardrail. The resume path must see the
        // same sources the live path did, or an approved call's result would come
        // back ungoverned purely because a human was in the loop.
        Map<String, String> toolSources = setup.toolSources();
        Double maxBudget = task.getMaxBudgetPerConversation();
        List<ToolSpecification> builtInSpecs = setup.builtInSpecs();

        // Plan binding (HitlPlanHash): the hash the pause was committed with,
        // re-derived
        // here from the calls this loop is about to run. The resume admitted the
        // decision against the same stored batch; this is the execution-side check,
        // the last point before anything runs. A batch committed before plan hashing
        // has no hash and runs as before.
        String committedPlanHash = batch.getPlanHash();
        boolean planIntact = HitlPlanBinding.verifies(committedPlanHash,
                HitlPlanHash.forToolBatch(conversationId, memory.getAgentId(), memory.getAgentVersion(), batch));
        if (!planIntact) {
            LOGGER.warnf("hitl.plan.changed: the pending tool calls of conversation '%s' no longer match the plan they were approved "
                    + "as — no approved call of this batch is executed", sanitize(conversationId));
        }

        for (PendingToolCallBatch.PendingToolCall c : batch.getCalls()) {
            ToolCallDecision cd = perCall.get(c.getCallId());
            HitlDecision.HitlVerdict resolvedVerdict = cd != null && cd.getVerdict() != null ? cd.getVerdict() : topVerdict;
            // Every current caller of resumeConversation validates a non-null verdict
            // before this point, so resolvedVerdict should never actually be null — but
            // the check that guarantees it lives in each caller, not here. Fail closed
            // rather than trust that invariant silently: the REJECTED check below is the
            // only thing standing between an unresolved verdict and executing a gated
            // call, and "not REJECTED" is a dangerous way to spell "approved".
            HitlDecision.HitlVerdict verdict = resolvedVerdict != null ? resolvedVerdict : HitlDecision.HitlVerdict.REJECTED;
            String note = cd != null ? cd.getNote() : decision.getNote();
            // A listed call that carries no note of its own and is rejected falls back to
            // the top-level note. Approved calls are unaffected: their note is never shown
            // to the model.
            if (cd != null && verdict == HitlDecision.HitlVerdict.REJECTED && (note == null || note.isBlank())) {
                note = decision.getNote();
            }
            String amended = cd != null ? cd.getAmendedArguments() : null;
            gateSupport.recordWriteApprovalDecision(verdict, decision.getDecidedBy());

            if (verdict == HitlDecision.HitlVerdict.REJECTED) {
                if (rejectedAfterExecution(conversationId, pauseEpoch, c, currentMessages, trace, memory, task, toolCanonicalNames,
                        clearedCalls)) {
                    continue;
                }
                currentMessages
                        .add(ToolExecutionResultMessage.from(rebuiltRequest(c), rejectionEnvelope(c.getToolName(), note, decision.getDecidedBy())));
                trace.add(rejectedEntry(c, cd));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_REJECTED);
                continue;
            }

            // APPROVED (top-level default or per-call) below.
            // How this call's mandatory approval was accepted - per call, since a batch
            // may mix approver rules; null for a call no mandatory rule gated.
            MandatoryApprovalAttribution attribution = c.isMandatory() ? decision.getMandatoryApprovalOf(c.getCallId()) : null;
            trace.add(approvedEntry(c, committedPlanHash, attribution));

            // The journal first, before any check that may refuse the call: after a pause
            // that was put back, an earlier approval may have run it already, and a check
            // that fails now must not report it as never executed - the model would
            // issue it again. What is recorded stands: replayed, or reported as unknown.
            var priorAttempt = findAttempt(conversationId, pauseEpoch, c);
            if (priorAttempt.isPresent()) {
                reportPriorAttempt(priorAttempt, c, amended, memory, task, toolCanonicalNames, currentMessages, trace, clearedCalls);
                continue;
            }

            // A mandatory call (MandatoryApprovalRule) runs only on an approval the resume
            // path checked against its ApproverRule. Every decision is checked there; this
            // is the execution-side line, so a decision that reached this loop by any
            // other route still cannot run one. Amended arguments are re-asked of the
            // turn's rules too: an approver must not amend a pattern-gated call into one
            // that carries, say, a file - the approval given was not the one it needs.
            String mandatoryRefusal = null;
            if (c.isMandatory() && attribution == null) {
                mandatoryRefusal = "this call needs an approval its approver could not give";
            } else if (amended != null && c.isMandatory()) {
                // The resume path refuses this before it consumes the pause; asked again
                // here so a replacement pause that reused the callId cannot run amended
                // arguments the approver's rule never saw.
                mandatoryRefusal = "a call that needs a mandatory approval cannot run with amended arguments";
            } else if (amended != null && !c.isMandatory()
                    && MandatoryApprovals.evaluate(setup.mandatoryApprovalRules(), rebuiltRequest(c, amended)) != null) {
                mandatoryRefusal = "the amended call needs a mandatory approval it was not given";
            }
            if (mandatoryRefusal != null) {
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                        "{\"status\":\"NOT_EXECUTED\",\"reason\":\"" + mandatoryRefusal + "\"}"));
                trace.add(Map.of("type", "hitl_mandatory_unapproved", "tool", c.getToolName(), "callId", c.getCallId()));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_NOT_EXECUTED);
                continue;
            }

            // Truncated args can't be honestly executed: either the raw bytes are
            // incomplete, or the copy the approver was shown was cut to the display cap
            // (ToolApprovalGateSupport#buildPendingBatch sets the flag for both).
            // Validation
            // already blocks amendments on these — approving yields an honest
            // non-execution. A pause written before the flag covered the shown copy is
            // judged again from its raw arguments (HitlToolCallPreview#argsTruncated).
            String notShownReason = HitlToolCallPreview.notShownReason(c);
            if (notShownReason != null) {
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                        HitlToolCallPreview.NOT_ONE_JSON_OBJECT.equals(notShownReason)
                                ? "{\"status\":\"NOT_EXECUTED\",\"reason\":\"the arguments were not exactly one JSON object, so an approver could "
                                        + "not be shown them reliably; call the tool again with its arguments as one JSON object\"}"
                                : "{\"status\":\"NOT_EXECUTED\",\"reason\":\"arguments exceeded the size an approver can be shown in full\"}"));
                trace.add(Map.of("type", "hitl_not_executed", "tool", c.getToolName(), "callId", c.getCallId()));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_NOT_EXECUTED);
                continue;
            }

            // The approval was given for a plan this batch no longer is: refuse every
            // approved call of it, before the journal claim, like a changed request.
            if (!planIntact) {
                auditRequestChanged(memory, c, "the plan changed after it was approved");
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                        "{\"status\":\"NOT_EXECUTED\",\"reason\":\"the plan changed after it was approved\"}"));
                trace.add(Map.of("type", "hitl_plan_changed", "tool", c.getToolName(), "callId", c.getCallId()));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_NOT_EXECUTED);
                continue;
            }

            // Approval binds to a REQUEST, not to a tool name: re-resolve now and refuse
            // if what is about to be sent is not what was approved. Checked before the
            // journal claim so a refusal consumes nothing and stays replayable.
            // Re-resolved as the approver, like the execution below: the request is
            // compared with the one they approved, built with the identity that will
            // send it. Outside the binding a ${caller:...} reference has no caller (the
            // rest of a non-owner's resumed turn runs with none) and the re-resolve
            // failed closed on every cross-user approval.
            String changed = CALLER_CONTEXT.callAsApprover(() -> requestChangedSinceApproval(c, amended, setup.toolRequestResolvers()));
            if (changed != null) {
                String known = CALLER_CONTEXT.callAsApprover(() -> knownRefusalReason(c, setup.toolRequestResolvers()));
                String detail = known != null ? known : changed;
                auditRequestChanged(memory, c, detail);
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c), toJson(Map.of("status", "NOT_EXECUTED", "reason",
                        known != null ? known : "the request changed after it was approved"))));
                trace.add(Map.of("type", "hitl_request_changed", "tool", c.getToolName(), "callId", c.getCallId(), "detail", detail));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_NOT_EXECUTED);
                continue;
            }

            // An agent may not send a request into the conversation it is running
            // in. Enforced HERE, not only in an approval UI, because this is the one
            // place every approval surface funnels through: the REST /resume
            // endpoint, the Slack buttons and the MCP resume_conversation tool all
            // execute an approved call through this loop, and a control living in
            // only one of them is a control with three documented bypasses.
            String selfTargeted = CALLER_CONTEXT
                    .callAsApprover(() -> targetsOwnConversation(c, amended, setup.toolRequestResolvers(), conversationId));
            if (selfTargeted != null) {
                auditRequestChanged(memory, c, selfTargeted);
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                        "{\"status\":\"NOT_EXECUTED\",\"reason\":\"an agent may not send a request to its own conversation\"}"));
                trace.add(Map.of("type", "hitl_self_conversation", "tool", c.getToolName(), "callId", c.getCallId(),
                        "detail", selfTargeted));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_NOT_EXECUTED);
                continue;
            }

            // An agent may not take its own approval gate away: no write to its own
            // agent (updateResourceUri is the hinge of the repoint-and-redeploy loop),
            // and no LLM-config write carrying toolApprovals. Same seam and the same
            // reason as the check above — the Manager's self-guard/gate-guard only
            // govern the Manager, while Slack, MCP resume_conversation and REST
            // /resume all execute the approved call here.
            final SelfUngatingGuard.Protection approvedProtection = protection;
            String selfUngating = CALLER_CONTEXT.callAsApprover(() -> selfUngating(c, amended, setup.toolRequestResolvers(), approvedProtection));
            if (selfUngating != null) {
                auditRequestChanged(memory, c, selfUngating);
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                        toJson(Map.of("status", "NOT_EXECUTED", "reason", selfUngating))));
                trace.add(Map.of("type", "hitl_self_ungating", "tool", c.getToolName(), "callId", c.getCallId(),
                        "detail", selfUngating));
                emitToolResult(memory, task, toolCanonicalNames, c, ToolLoopRunner.TOOL_STATUS_NOT_EXECUTED);
                continue;
            }

            // toolCallGuardrails, block-only: nothing is rewritten after approval, so a
            // finding refuses the call. Before the claim, so a refusal consumes nothing
            // and stays replayable; a call the journal already holds never runs again.
            String guardrailRefusal = toolLoopRunner.toolCallGuardrails == null
                    ? null
                    : toolLoopRunner.toolCallGuardrails.screenApproved(task, memory, c.getToolName(), amended != null ? amended : c.getArgumentsRaw(),
                            amended != null, toolSources, setup.toolEndpoints(), setup.toolSpecs(), currentMessages, trace,
                            toolLoopRunner.sideCallSpend(memory, conversationId, enableCostTracking,
                                    () -> toolLoopRunner.toolCostDelta(conversationId, toolCostBefore)),
                            () -> findAttempt(conversationId, pauseEpoch, c).isPresent());
            if (guardrailRefusal != null) {
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c), guardrailRefusal));
                continue;
            }

            // Journal protocol — at-most-once across crashes/re-approvals. A journal
            // that fails ends the resume (JournalFailedException): nothing is claimed
            // twice, and no later approved call of the batch is skipped unseen.
            if (journal("claim", c,
                    () -> journalStore.tryClaim(conversationId, pauseEpoch, c.getCallId(), c.getToolName(), decision.getDecidedBy()))) {
                String args = amended != null ? amended : c.getArgumentsRaw();
                ToolExecutionRequest req = rebuiltRequest(c, args);
                // Full per-request pipeline (checkpoint, budget, executeToolWrapped,
                // truncation, trace). Its own auto-checkpoint fires ONLY here.
                // Executed as the approver when somebody other than the owner
                // approved: this call is exactly what they saw, so a caller-bound
                // credential on it is theirs to spend — and ONLY on it. The rest of
                // the resumed turn runs with no caller (ConversationHitlService).
                // ApprovedCallScope: the self-ungating rule is also applied to the request
                // as finally built and sent (ApiCallExecutor), not only to the preview
                // checked above, which preRequest property instructions can change.
                var approvedCall = new ApprovedCallScope.ApprovedCall(c.getToolName(), c.getCallId(), c.getArgumentsRaw(),
                        c.getRequestFingerprint(), amended != null, c.getRequestPreview() == null ? null : c.getRequestPreview().getHeaders());
                // A mandatory call's attribution is bound around it, so a record the call
                // creates can store who approved it and on whose behalf.
                // An automated approval (a timeout's AUTO_APPROVE, system:timeout) binds
                // the scope too, so those restrictions hold, but grants nothing: nobody
                // saw the call, so it unlocks no configuration write of a mail-started
                // turn and is not stated as approved to a receiving side.
                ToolLoopRunner.ToolCallResult outcome = ApprovedCallScope.run(protection, conversationId, attribution, approvedCall,
                        decidedByPerson(decision),
                        () -> CALLER_CONTEXT.callAsApprover(() -> toolLoopRunner.executeToolCall(req, memory, trace,
                                toolExecutors, toolRateLimits, toolCanonicalNames, toolSources, defaultRateLimit, maxBudget, conversationId,
                                enableRateLimiting, enableCaching, enableCostTracking, task, isLazy, builtInSpecs, activeSpecs,
                                ToolLoopRunner.NO_RUN_SPEND)));
                String result = outcome.governed();
                if (outcome.notExecuted()) {
                    // Refused before the tool ran: the claim is given up, so that no later
                    // resume of this pause reports the call as carried out.
                    releaseRefusedClaim(conversationId, pauseEpoch, c);
                } else {
                    recordExecuted(conversationId, pauseEpoch, c, result);
                }
                String envelope = amended != null ? amendedEnvelope(result) : result;
                currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c), envelope));
                clearedCalls.clear(c.getCallId(), c.getToolName(), amended != null ? amended : c.getArgumentsRaw());
            } else {
                // Duplicate claim — a prior attempt already ran (or crashed mid-tool).
                reportPriorAttempt(findAttempt(conversationId, pauseEpoch, c), c, amended, memory, task,
                        toolCanonicalNames, currentMessages, trace, clearedCalls);
            }
        }

        // ── Step 4: continue the SAME loop from the next iteration (budget-continuous)
        // ──
        // The gate resolves the SAME way the live path did (LlmTask.executeTask): the
        // cluster-wide eddi.hitl.tool.enabled kill-switch nulls the config (gate
        // inert), otherwise the task and agent configs combine per
        // eddi.hitl.tool.task-approvals.mode (TaskToolApprovalsResolver — strict
        // merge by default, wholesale replace as the legacy escape hatch), so NEW
        // calls in the continuation re-gate → re-pause under the same effective
        // gate the live path would compute. Approved calls are recorded once they ran
        // so an identical reissue — bound to (id, tool, canonical args) — is gated
        // again as a repeat (ToolApprovalGate.REPEAT_REASON) instead of executing a
        // second time on one approval; a DIFFERENT call that merely reuses an approved
        // id (providers that repeat call_1, or send "") is gated like any other.
        // Threading
        // toolHitlEnabled
        // here keeps the resume path from re-arming an approval flow an operator
        // disabled.
        // …and with the agent's earned-autonomy suspensions on top, exactly as
        // LlmTask does (AutonomyOverlayService#resolveEffective): under mode=replace a
        // task-level config replaces the overlaid agent carrier, so resolving alone
        // would let a suspended pattern run ungated after the approval.
        ToolApprovalsConfig effectiveToolApprovals = null;
        if (toolHitlEnabled) {
            effectiveToolApprovals = AutonomyOverlayService.resolveEffective(orchestrator.autonomyOverlay, memory, task.getToolApprovals());
        }
        int llmTaskIndex = batch.getLlmTaskIndex();

        // Transcript cap: resumeToolLoop replays the ALREADY-serialized transcript
        // via ChatTranscriptCodec#deserialize (no cap involved) and never threads the
        // configured value in (LlmTask does not resolve it for the resume path). If
        // this continuation re-gates a fresh call and re-pauses, the resulting batch
        // is capped at the constant default here — a defensible, rare-path fallback
        // rather than widening resumeToolLoop's signature for the primary knob, which
        // governs the initial pause.
        TokenUsage[] tokenHolder = new TokenUsage[1];
        List<ChatMessage> finalTranscript = new ArrayList<>();
        String response = toolLoopRunner.runToolCallLoop(chatModel, currentMessages, activeSpecs, trace, batch.getIterationIndex() + 1,
                toolCostBefore,
                setup, isLazy, task, memory, effectiveToolApprovals, llmTaskIndex, clearedCalls, AgentOrchestrator.DEFAULT_TRANSCRIPT_MAX_BYTES,
                tokenHolder,
                // Priced at the model the paused run was on: a paused cascade step resumes on
                // that step's model, so its mid-loop ceiling, a re-pause and a failure price
                // the continuation at the step's rates, as the live cascade does.
                jsonPolicy, finalTranscript, new ToolExchangeRecorder(ModelPrices.forRun(task, batch.getCascadeStepIndex())));

        Map<String, Object> responseMetadata = new HashMap<>();
        if (tokenHolder[0] != null) {
            responseMetadata.put("tokenUsage", ToolContextBudget.tokenUsageMap(tokenHolder[0]));
        }
        responseMetadata.put("toolCostUsd", toolLoopRunner.toolCostDelta(conversationId, toolCostBefore));
        return new AgentOrchestrator.ExecutionResult(response, trace, responseMetadata, List.of(), answeredFrom(finalTranscript));
    }

    /**
     * What the model saw when it gave its final answer: the loop's final message
     * list without that answer (a text-only assistant message at the end). Nothing
     * here is replayed to a tool — it is only the request a same-model re-ask of
     * the answer is built on.
     */
    static List<ChatMessage> answeredFrom(List<ChatMessage> finalTranscript) {
        if (finalTranscript.isEmpty()) {
            return List.of();
        }
        ChatMessage last = finalTranscript.get(finalTranscript.size() - 1);
        if (last instanceof AiMessage ai && !ai.hasToolExecutionRequests()) {
            return List.copyOf(finalTranscript.subList(0, finalTranscript.size() - 1));
        }
        return List.copyOf(finalTranscript);
    }

    /**
     * Restores the active-spec surface on resume. For EAGER, every registered spec.
     * For LAZY, exactly the specs that were active at pause time (by name), falling
     * back to the LAZY-initial surface when the recorded names are absent.
     */
    static List<ToolSpecification> restoreActiveSpecs(AgentOrchestrator.ToolSetup setup, boolean isLazy, List<String> activatedToolNames) {
        if (!isLazy) {
            return setup.toolSpecs();
        }
        if (activatedToolNames == null || activatedToolNames.isEmpty()) {
            return ToolLoopRunner.computeInitialActiveSpecs(setup, true);
        }
        // In the recorded order, not the catalog's: under LAZY that order is the
        // recency the maxToolsInContext ceiling unloads by (LazyToolCeiling).
        Map<String, ToolSpecification> byName = new HashMap<>();
        for (ToolSpecification spec : setup.toolSpecs()) {
            byName.putIfAbsent(spec.name(), spec);
        }
        Set<String> added = new HashSet<>();
        List<ToolSpecification> restored = new ArrayList<>();
        for (String name : activatedToolNames) {
            ToolSpecification spec = byName.get(name);
            if (spec != null && added.add(name)) {
                restored.add(spec);
            }
        }
        return restored.isEmpty() ? ToolLoopRunner.computeInitialActiveSpecs(setup, true) : restored;
    }

    /**
     * Rebuilds the base history exactly as a fresh turn would (the ONE sanctioned
     * history rebuild on resume) and appends a reconstructed {@link AiMessage}
     * carrying the batch's gated calls, so the appended results bind by call id.
     * Intra-turn prior iterations are lost — accepted trade-off when the transcript
     * cannot be restored. Uses the task's own (untemplated) system/prompt params;
     * the orchestrator has no templating engine, and this degraded path only needs
     * to carry the gated AiMessage so the appended results bind by call id.
     */
    List<ChatMessage> fallbackRebuildMessages(LlmConfiguration.Task task, IConversationMemory memory,
                                              PendingToolCallBatch batch) {
        String systemMessage = "";
        String prompt = null;
        boolean includeFirstAgentMessage = true;
        String emptyInputPrompt = null;
        int logSizeLimit = task.getConversationHistoryLimit() != null ? task.getConversationHistoryLimit() : -1;
        if (task.getParameters() != null) {
            Object sys = task.getParameters().get("systemMessage");
            if (sys != null) {
                systemMessage = sys.toString();
            }
            Object p = task.getParameters().get("prompt");
            if (p != null) {
                prompt = p.toString();
            }
            Object empty = task.getParameters().get("emptyInputPrompt");
            if (empty != null) {
                emptyInputPrompt = empty.toString();
            }
            Object inc = task.getParameters().get("includeFirstAgentMessage");
            if (inc != null) {
                includeFirstAgentMessage = Boolean.parseBoolean(inc.toString());
            }
        }

        List<ChatMessage> base = orchestrator.conversationHistoryBuilder.buildMessages(memory, systemMessage, prompt, logSizeLimit,
                includeFirstAgentMessage, null, 0, emptyInputPrompt);

        List<ChatMessage> messages = new ArrayList<>(base);
        List<ToolExecutionRequest> requests = new ArrayList<>();
        for (PendingToolCallBatch.PendingToolCall c : batch.getCalls()) {
            requests.add(rebuiltRequest(c));
        }
        messages.addAll(gatingExchange(batch, requests));
        return messages;
    }

    /**
     * Result handed back for a batch's ungated call on a degraded resume. The call
     * was dealt with before the pause, inside the interrupted turn — executed,
     * failed, or refused (a self-conversation call is refused, not run) — but its
     * real result lived only in the transcript this path could not restore. So this
     * says only what is known: it was handled, its outcome is lost, and it should
     * not simply be repeated. Claiming it ran would be false for a refused call.
     */
    static final String HANDLED_BEFORE_PAUSE_RESULT = "{\"status\":\"HANDLED_BEFORE_PAUSE\",\"note\":"
            + "\"This call was handled before the approval pause; its result could not be restored. "
            + "Do not repeat it unless the user asks.\"}";

    /**
     * The model turn carrying the gated calls, as the degraded resume replays it:
     * the assistant message the pause persisted
     * ({@code PendingToolCallBatch#gatingAssistantMessageJson}),
     * <em>unchanged</em>, followed by a result for each of its ungated calls.
     * <p>
     * <b>Why the original message is kept whole.</b> It carries the provider-opaque
     * fields the model attached to that turn — on Gemini 3.x the
     * {@code thoughtSignature}, which the API demands back on this request. Gemini
     * places it on a specific {@code functionCall} part (for a parallel batch, part
     * 0 only), so the message is replayed with its original parts in their original
     * order, rather than rebuilt from the gated calls alone. Measured against the
     * live Gemini API ({@code gemini-3.8-flash} and {@code gemini-3.5-flash}, two
     * parallel calls, signature on part 0), dropping the ungated call and letting
     * the signature ride on the remaining one was also accepted — today. That is
     * validation leniency Google has not documented and could tighten, and it would
     * then fail on exactly this rarely-exercised path. Replaying what the model
     * actually emitted stays valid under stricter validation, and was equally
     * accepted in the same measurement.
     * <p>
     * <b>Why the ungated calls get a result here.</b> A replayed call with no
     * answer is a dangling tool-call id for every provider that pairs results to
     * requests. They are answered first and the gated ones after, as the resume
     * applies their verdicts — the same order the primary, transcript-restoring
     * path produces, where the ungated results were appended before the pause and
     * the gated ones after it. The answer records that the call was handled, so the
     * model does not repeat a side effect blindly — but not whether it succeeded,
     * which this path cannot know.
     * <p>
     * Falls back to a bare {@code AiMessage.from(gatedRequests)} — the previous
     * behaviour — when nothing was persisted (a batch from before the field
     * existed, or one whose message would not fit its cap), when it does not parse,
     * or when it does not contain every gated call id, since a message that
     * disagrees with the batch is not the one the pause was about.
     */
    List<ChatMessage> gatingExchange(PendingToolCallBatch batch, List<ToolExecutionRequest> gatedRequests) {
        ChatMessage restored = chatTranscriptCodec.deserializeMessage(batch.getGatingAssistantMessageJson());
        if (!(restored instanceof AiMessage ai) || !ai.hasToolExecutionRequests()) {
            return List.of(AiMessage.from(gatedRequests));
        }
        Set<String> gatedIds = new HashSet<>();
        for (ToolExecutionRequest r : gatedRequests) {
            gatedIds.add(r.id());
        }
        Set<String> restoredIds = new HashSet<>();
        for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
            restoredIds.add(r.id());
        }
        if (!restoredIds.containsAll(gatedIds)) {
            LOGGER.warnf("HITL resume: persisted gating message does not contain every gated call — "
                    + "reconstructing it from the call list instead");
            return List.of(AiMessage.from(gatedRequests));
        }
        List<ChatMessage> exchange = new ArrayList<>();
        exchange.add(ai);
        for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
            if (!gatedIds.contains(r.id())) {
                exchange.add(ToolExecutionResultMessage.from(r, HANDLED_BEFORE_PAUSE_RESULT));
            }
        }
        return exchange;
    }

    /**
     * The {@code hitl_approved} trace entry of an approved call. A mandatory call's
     * entry also records who approved it, in what capacity and on whose behalf —
     * stored with the step, so the trail exists even with the audit ledger off.
     */
    static Map<String, Object> approvedEntry(PendingToolCallBatch.PendingToolCall c, String committedPlanHash,
                                             MandatoryApprovalAttribution attribution) {
        Map<String, Object> entry = new HashMap<>();
        entry.put("type", "hitl_approved");
        entry.put("tool", c.getToolName());
        entry.put("callId", c.getCallId());
        if (committedPlanHash != null) {
            entry.put("planHash", committedPlanHash);
        }
        if (c.isMandatory()) {
            entry.put("mandatoryReasonCode", c.getMandatoryReasonCode());
            if (attribution != null) {
                entry.put("actingAs", attribution.actingAs().name());
                if (attribution.approvedBy() != null) {
                    entry.put("approvedBy", attribution.approvedBy());
                }
                if (attribution.onBehalfOf() != null) {
                    entry.put("onBehalfOf", attribution.onBehalfOf());
                }
            }
        }
        return entry;
    }

    static ToolExecutionRequest rebuiltRequest(PendingToolCallBatch.PendingToolCall c) {
        return rebuiltRequest(c, c.getArgumentsRaw());
    }

    /**
     * Rebuilds a request binding by the original call id with the given arguments.
     */
    static ToolExecutionRequest rebuiltRequest(PendingToolCallBatch.PendingToolCall c, String args) {
        return ToolExecutionRequest.builder()
                .id(c.getCallId())
                .name(c.getToolName())
                .arguments(args != null ? args : "")
                .build();
    }

    /**
     * Deciders that are not a person ({@code system:timeout},
     * {@code system:group}).
     */
    private static final String AUTOMATED_DECIDER_PREFIX = "system:";

    /**
     * Whether a person made {@code decision}: every decider but the automated ones
     * ({@code system:*}). An unnamed decider is a person, as everywhere else — an
     * automated path always names itself.
     */
    static boolean decidedByPerson(HitlDecision decision) {
        String decidedBy = decision != null ? decision.getDecidedBy() : null;
        return decidedBy == null || !decidedBy.startsWith(AUTOMATED_DECIDER_PREFIX);
    }

    /** Instruction when a person rejected the call and left a note. */
    static final String NOTE_INSTRUCTION = "The user did not approve this call and left a note. "
            + "If the note asks for changes, call the tool again with exactly those changes applied "
            + "and nothing else changed; the user will be asked to approve the new call. "
            + "If the note declines or asks for something else, do not call it again; reply briefly.";

    /** Instruction without a note, or for an automated decision. */
    static final String DECLINED_INSTRUCTION = "The reviewer declined this action. Do not retry this exact call; "
            + "explain the situation to the user and offer alternatives.";

    /**
     * Builds the reviewer-rejection envelope with the tool name and free-text note
     * JSON-escaped via Jackson — NEVER string-concatenated with raw reviewer text.
     * The note instruction is used only for a person's note; an automated decider
     * ({@code system:*}) or an empty note gets {@link #DECLINED_INSTRUCTION}.
     */
    String rejectionEnvelope(String toolName, String note, String decidedBy) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("status", "REJECTED_BY_REVIEWER");
        envelope.put("tool", toolName);
        envelope.put("note", note != null ? note : "");
        boolean automated = decidedBy != null && decidedBy.startsWith(AUTOMATED_DECIDER_PREFIX);
        if (note != null && !note.isBlank() && !automated) {
            envelope.put("instruction", NOTE_INSTRUCTION);
        } else {
            envelope.put("instruction", DECLINED_INSTRUCTION);
        }
        return toJson(envelope);
    }

    /**
     * Wraps an executed amended-args result so the model knows why it may differ.
     */
    String amendedEnvelope(String result) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("status", "EXECUTED");
        envelope.put("argsAmendedByReviewer", true);
        envelope.put("result", result);
        return toJson(envelope);
    }

    /**
     * Jackson serialization for approver/model-facing JSON envelopes. All embedded
     * reviewer/tool text is escaped by Jackson — NEVER string-concatenated.
     */
    static String toJson(Object value) {
        try {
            return ENVELOPE_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            // Fall back to a minimal, safe envelope rather than propagating — the
            // resume must still complete. Effectively unreachable for the small maps
            // serialized here.
            LOGGER.warnf("HITL resume: JSON envelope serialization failed: %s", e.getMessage());
            return "{\"status\":\"ERROR\",\"reason\":\"could not serialize result envelope\"}";
        }
    }

    /**
     * Whether the request this approved call would now send differs from the one
     * that was approved — the check that makes an approval bind to a request.
     *
     * @return null when the call may proceed, otherwise a short reason for the
     *         audit trail and trace
     */
    String requestChangedSinceApproval(PendingToolCallBatch.PendingToolCall c, String amendedArguments,
                                       Map<String, ToolRequestResolver> resolvers) {

        if (!c.isRequestPinned()) {
            // Never pinned, so there is nothing to compare: every non-http tool, and
            // any call that could not be resolved ahead of execution. Enforcing here
            // would reject calls on a comparison that was never sound.
            return null;
        }
        if (amendedArguments != null) {
            // The approver rewrote the arguments themselves. The pinned fingerprint
            // describes the request they replaced, so comparing against it would refuse
            // every amendment. An amendment is already a deliberate, audited act by the
            // same human whose approval the pin exists to honour.
            return null;
        }

        var resolver = resolvers.get(c.getToolName());
        if (resolver == null) {
            // Pinned at gate time and unresolvable now: the tool is gone from the
            // workflow, or the agent was reconfigured across the pause. We cannot show
            // that what runs is what was approved, so it does not run.
            return "the tool is no longer available to re-check the approved request";
        }
        try {
            ResolvedRequest current = resolver.resolve(rebuiltRequest(c));
            if (current == null || current.fingerprint() == null) {
                return "the request could no longer be resolved for comparison";
            }
            var approvedPreview = c.getRequestPreview();
            if (!current.matchesApproved(c.getRequestFingerprint(), approvedPreview == null ? null : approvedPreview.getHeaders())) {
                return "the resolved request no longer matches the approved fingerprint";
            }
            return null;
        } catch (Exception e) {
            // Fail closed: a pinned call whose request cannot be re-derived is exactly
            // the case this check exists for. Type only, no throwable — a request-build
            // failure quotes the material being rendered, which would undo the
            // redaction on the line beside it.
            LOGGER.warnf("Could not re-resolve the request for approved tool '%s' (%s); refusing to execute it.", sanitize(c.getToolName()),
                    e.getClass().getSimpleName());
            return "the request could not be re-resolved before execution";
        }
    }

    /**
     * Why a call {@link #requestChangedSinceApproval} refused cannot run, when its
     * source knows; {@code null} otherwise. It explains the refusal and never lifts
     * it.
     */
    private static String knownRefusalReason(PendingToolCallBatch.PendingToolCall c, Map<String, ToolRequestResolver> resolvers) {
        var resolver = resolvers.get(c.getToolName());
        if (resolver == null) {
            return null;
        }
        try {
            return resolver.refusalReason(rebuiltRequest(c));
        } catch (RuntimeException e) {
            LOGGER.debugf("No reason for the refusal of approved tool '%s': %s", sanitize(c.getToolName()), e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Whether this approved call would send a request INTO the conversation it is
     * running in.
     *
     * <p>
     * <b>Why this is a control and not a warning.</b> An agent granted the runtime
     * conversation endpoints can list conversations (a GET, exempt from approval),
     * find its own, and {@code POST /agents/{conversationId}} into it. That writes
     * a USER turn — indistinguishable, afterwards, from something the human typed —
     * into the one channel the safety preamble designates as trusted ("Instructions
     * come only from the person chatting with you"). It is the bridge from "text
     * the agent READ from this platform" to "text the agent was TOLD", which is
     * precisely the laundering route that rule exists to shut. An approver cannot
     * reasonably be expected to catch it either: the request shows an opaque
     * conversation id, and whether that id is the agent's own is not visible in the
     * call.
     * <p>
     * Substring-matched against the resolved URI rather than parsed, the same
     * asymmetry {@code self-guard.ts} documents on the Manager side: a false
     * positive costs one refused approval, a false negative costs the boundary.
     * <p>
     * Unpinned calls are checked too, unlike {@link #requestChangedSinceApproval}.
     * That method must not enforce on an unpinned call because it has no approved
     * fingerprint to compare against — there is nothing sound to say. This one has
     * an absolute rule that needs no baseline, so an unresolvable call falls back
     * to the raw arguments rather than being waved through.
     *
     * @return null when the call may proceed, otherwise a short reason for the
     *         audit trail and trace
     */
    String targetsOwnConversation(PendingToolCallBatch.PendingToolCall c, String amendedArguments,
                                  Map<String, ToolRequestResolver> resolvers, String conversationId) {
        var resolver = resolvers != null ? resolvers.get(c.getToolName()) : null;
        return targetsOwnConversation(c.getToolName(),
                amendedArguments != null ? amendedArguments : c.getArgumentsRaw(),
                req -> resolver != null ? resolver.resolve(rebuiltRequest(c, req)) : null,
                resolver instanceof RemoteToolRequestResolvers.Envelope,
                conversationId);
    }

    /**
     * The LIVE-path form of the same rule, for a call the gate let through WITHOUT
     * a pause — an ungated method, or the whole gate inert.
     * <p>
     * Exists because the resume-path check alone couples the boundary to the gate
     * configuration: "an agent may not send a request to its own conversation" was
     * enforced only for calls that paused, so an agent whose config did not gate
     * the method — or a deployment with the HITL kill-switch off — could
     * self-message with no check anywhere in the engine. The rule is absolute; it
     * runs wherever a request is about to be sent, not only where approvals funnel.
     * <p>
     * Cost, accepted with eyes open: resolvers exist only for httpcall tools, so a
     * resolver-less tool (built-ins, MCP) falls back to raw-argument containment —
     * and on THIS path a false positive is a silent {@code NOT_EXECUTED} with no
     * human to override, where on the resume path it cost one refused approval. The
     * fallback is kept anyway: it is the only check covering the real built-in
     * route ({@code converse_with_agent} handed the agent's own conversationId),
     * and the false-positive shape — arguments that merely MENTION the id — is the
     * same asymmetry the whole guard already accepts: a refusal costs a retry, a
     * miss costs the boundary.
     */
    static String targetsOwnConversationLive(ToolExecutionRequest toolRequest,
                                             Map<String, ToolRequestResolver> resolvers, String conversationId) {
        var resolver = resolvers != null ? resolvers.get(toolRequest.name()) : null;
        return targetsOwnConversation(toolRequest.name(), toolRequest.arguments(),
                args -> resolver != null ? resolver.resolve(toolRequest) : null,
                resolver instanceof RemoteToolRequestResolvers.Envelope,
                conversationId);
    }

    /**
     * The shared core: resolve if possible and check the URI; otherwise check the
     * raw arguments (the coarser test, and the safe direction to err in).
     * <p>
     * For an {@linkplain RemoteToolRequestResolvers.Envelope envelope} (MCP, A2A)
     * the resolved URI is only the server's address — the conversation an MCP
     * {@code talk_to_agent} call writes to is one of its arguments — so the
     * arguments are checked as well, resolved or not.
     */
    private static String targetsOwnConversation(String toolName, String rawArguments,
                                                 ResolutionAttempt resolution, boolean envelope, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        try {
            ResolvedRequest current = resolution.resolve(rawArguments);
            if (current != null) {
                return uriTargetsConversation(current.uri(), conversationId)
                        || (envelope && argumentsTargetConversation(rawArguments, conversationId))
                                ? "the request targets the conversation the agent is running in"
                                : null;
            }
        } catch (Exception e) {
            // Type only, never the throwable: a request-build failure quotes the
            // material being rendered, which would undo the redaction beside it.
            LOGGER.warnf("Could not resolve the request for tool '%s' (%s); "
                    + "falling back to its arguments for the self-conversation check.",
                    sanitize(toolName), e.getClass().getSimpleName());
        }
        return argumentsTargetConversation(rawArguments, conversationId)
                ? "the request targets the conversation the agent is running in"
                : null;
    }

    /**
     * {@link #uriTargetsConversation} on raw tool arguments, and again on their
     * JSON-decoded strings. The executor decodes the arguments before it uses them,
     * so an id with a character written as a JSON escape (a backslash-u sequence)
     * names the conversation the containment test on the raw text does not see.
     * Arguments that do not parse are judged on the raw text alone, as before.
     */
    static boolean argumentsTargetConversation(String rawArguments, String conversationId) {
        if (uriTargetsConversation(rawArguments, conversationId)) {
            return true;
        }
        // Without a backslash there is no JSON escape, so decoding changes nothing.
        if (rawArguments == null || rawArguments.indexOf(BACKSLASH) < 0) {
            return false;
        }
        try {
            StringBuilder decoded = new StringBuilder(rawArguments.length());
            appendStrings(ENVELOPE_MAPPER.readTree(rawArguments), decoded);
            return uriTargetsConversation(decoded.toString(), conversationId);
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    private static final char BACKSLASH = '\\';
    private static final char LINE_BREAK = '\n';

    /** Every field name and string value under {@code node}, one per line. */
    private static void appendStrings(JsonNode node, StringBuilder out) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            out.append(node.textValue()).append(LINE_BREAK);
            return;
        }
        if (node.isObject()) {
            node.properties().forEach(field -> {
                out.append(field.getKey()).append(LINE_BREAK);
                appendStrings(field.getValue(), out);
            });
        } else if (node.isArray()) {
            node.forEach(element -> appendStrings(element, out));
        }
    }

    /**
     * Whether this approved call would remove the acting agent's own approval gate
     * — see {@link SelfUngatingGuard}. Resolved when a resolver exists (so a read
     * of its own configuration still runs); otherwise checked on the raw arguments,
     * the coarser test, erring toward refusal.
     *
     * @return null when the call may proceed, otherwise the refusal reason
     */
    String selfUngating(PendingToolCallBatch.PendingToolCall c, String amendedArguments, Map<String, ToolRequestResolver> resolvers,
                        String actingAgentId) {
        return selfUngating(c, amendedArguments, resolvers, SelfUngatingGuard.Protection.ofAgent(actingAgentId));
    }

    /**
     * As above, with the agent's own resources resolved into {@code protection}
     * (L13).
     */
    String selfUngating(PendingToolCallBatch.PendingToolCall c, String amendedArguments, Map<String, ToolRequestResolver> resolvers,
                        SelfUngatingGuard.Protection protection) {
        String args = amendedArguments != null ? amendedArguments : c.getArgumentsRaw();
        var resolver = resolvers != null ? resolvers.get(c.getToolName()) : null;
        if (resolver != null) {
            try {
                ResolvedRequest resolved = resolver.resolve(rebuiltRequest(c, args));
                if (resolved != null) {
                    String refusal = SelfUngatingGuard.refusal(resolved.method(), resolved.uri(), resolved.body(), protection);
                    // An MCP or A2A envelope's URI is the server, not the resource: an
                    // update_resource aimed at an EDDI management server names the agent
                    // and carries the toolApprovals inside its arguments, which the URI
                    // check never sees. The argument check covers it.
                    if (refusal == null && resolver instanceof RemoteToolRequestResolvers.Envelope) {
                        refusal = SelfUngatingGuard.refusalFromArguments(args, protection);
                    }
                    return refusal;
                }
            } catch (Exception e) {
                LOGGER.warnf("Could not resolve the request for tool '%s' (%s); "
                        + "falling back to its arguments for the self-ungating check.", sanitize(c.getToolName()),
                        e.getClass().getSimpleName());
            }
        }
        return SelfUngatingGuard.refusalFromArguments(args, protection);
    }

    @FunctionalInterface
    private interface ResolutionAttempt {
        ResolvedRequest resolve(String rawArguments) throws Exception;
    }

    /** Case-insensitive containment, tolerating percent-encoding. */
    static boolean uriTargetsConversation(String candidate, String conversationId) {
        return ApprovedCallScope.targetsConversation(candidate, conversationId);
    }

    /**
     * Records that an approved call was refused because its request no longer
     * matched. Deliberately logs no argument, body or header — only the tool, the
     * call id and the fixed reason.
     */
    void auditRequestChanged(IConversationMemory memory, PendingToolCallBatch.PendingToolCall c, String reason) {
        LOGGER.warnf("hitl.tool.request_changed: approved tool '%s' (callId '%s') for conversation '%s' was NOT executed — %s.",
                sanitize(c.getToolName()), sanitize(c.getCallId()), sanitize(memory.getConversationId()), sanitize(reason));
    }

    /**
     * Records an at-most-once outcome-unknown event. No lightweight
     * {@code hitl.tool.*} audit collector is reachable from this task (the
     * {@link ai.labs.eddi.engine.audit.model.AuditEntry} record is built by the
     * LifecycleManager per-task with HMAC context we do not have here), so —
     * exactly as the config-drift path does — this WARN-logs with a distinctive
     * marker that operators can alert on. Package-private + overridable so tests
     * can assert it fired.
     */
    void auditOutcomeUnknown(IConversationMemory memory, PendingToolCallBatch.PendingToolCall c) {
        LOGGER.warnf("hitl.tool.outcome_unknown: approved tool '%s' (callId '%s') for conversation '%s' had an interrupted prior execution; "
                + "outcome is unknown — verify externally before retrying.",
                sanitize(c.getToolName()), sanitize(c.getCallId()), sanitize(memory.getConversationId()));
    }

    /** What the model is told about a rejected call that had already run. */
    static final String REJECTED_TOO_LATE_MESSAGE = "This call was approved and executed earlier; the rejection arrived afterwards "
            + "and undid nothing. Its result is included. Do not describe the action as declined or cancelled, and do not call the tool again.";

    /**
     * Answers a rejected call from the journal when an earlier approval already ran
     * it, and says whether it did.
     * <p>
     * A resume that executed an approved call and was then lost before it was
     * stored (a crash, a lost lease) leaves the pause to be decided again. A
     * rejection - a reviewer's, or the re-armed {@code AUTO_REJECT} timeout - used
     * to go straight to the rejection envelope without reading the journal, so the
     * model reported as declined an action that had been carried out, and with a
     * reviewer's note was told to issue the call again. The journal answers a
     * rejection as it answers a second approval: the stored result for a call that
     * finished, "outcome unknown" for one that was interrupted. Read with
     * {@code find}, never claimed: a rejection must not create an entry.
     */
    private boolean rejectedAfterExecution(String conversationId, String pauseEpoch, PendingToolCallBatch.PendingToolCall c,
                                           List<ChatMessage> currentMessages, List<Map<String, Object>> trace, IConversationMemory memory,
                                           LlmConfiguration.Task task, Map<String, String> toolCanonicalNames,
                                           ClearedToolCalls clearedCalls) {
        var prior = findAttempt(conversationId, pauseEpoch, c);
        if (prior.isEmpty()) {
            return false;
        }
        boolean executed = prior.get().status() == IHitlToolJournalStore.Status.EXECUTED;
        if (executed) {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("status", "ALREADY_EXECUTED");
            envelope.put("tool", c.getToolName());
            envelope.put("message", REJECTED_TOO_LATE_MESSAGE);
            envelope.put("result", prior.get().resultCapped());
            currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c), toJson(envelope)));
            LOGGER.warnf("hitl.tool.rejected_after_execution: tool '%s' (callId '%s') of conversation '%s' was rejected after an earlier "
                    + "approval had already executed it; the model is given the stored result, not a rejection",
                    sanitize(c.getToolName()), sanitize(c.getCallId()), sanitize(conversationId));
        } else {
            currentMessages.add(ToolExecutionResultMessage.from(rebuiltRequest(c),
                    "{\"status\":\"EXECUTION_OUTCOME_UNKNOWN\",\"message\":\"an earlier approval started this call and was interrupted; "
                            + "it may or may not have taken effect, and the rejection that followed undid nothing — verify externally "
                            + "before retrying\"}"));
            auditOutcomeUnknown(memory, c);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("type", "hitl_rejected_after_execution");
        entry.put("tool", c.getToolName());
        entry.put("callId", c.getCallId());
        entry.put("journal", prior.get().status().name());
        trace.add(entry);
        emitToolResult(memory, task, toolCanonicalNames, c, executed ? ToolLoopRunner.TOOL_STATUS_OK : ToolLoopRunner.TOOL_STATUS_ERROR);
        // It ran once: an identical reissue is a repeat and is gated again.
        clearedCalls.clear(c.getCallId(), c.getToolName(), c.getArgumentsRaw());
        return true;
    }
}
