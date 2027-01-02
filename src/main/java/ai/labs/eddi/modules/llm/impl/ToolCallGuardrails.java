/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproval;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRule;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalPatterns;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.modules.llm.guardrails.ArgumentFields;
import ai.labs.eddi.modules.llm.guardrails.GuardrailAction;
import ai.labs.eddi.modules.llm.guardrails.GuardrailContext;
import ai.labs.eddi.modules.llm.guardrails.GuardrailOutcome;
import ai.labs.eddi.modules.llm.guardrails.GuardrailPhase;
import ai.labs.eddi.modules.llm.guardrails.GuardrailService;
import ai.labs.eddi.modules.llm.guardrails.PaidCallGate;
import ai.labs.eddi.modules.llm.guardrails.ToolCallGuardrailScreener;
import ai.labs.eddi.modules.llm.guardrails.ToolCallGuardrailScreener.Decision;
import ai.labs.eddi.modules.llm.guardrails.ToolCallGuardrailScreener.Mode;
import ai.labs.eddi.modules.llm.guardrails.impl.RegexFilterGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.ToolCallGuardrailConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Runs a task's {@code toolCallGuardrails} over the tool calls the model asks
 * for — the orchestration around {@link ToolCallGuardrailScreener}: which
 * entries match a call, which of its fields they screen, what a refusal tells
 * the model, and what is recorded.
 * <h3>Where it runs</h3>
 * <ul>
 * <li><b>Live</b> ({@link #screenBatch}), in the tool loop, after the call caps
 * and <em>before</em> the tool-approval gate: a call certain to be refused is
 * never put in front of a human, and the approver sees the arguments as
 * redacted. A {@code redact} rewrites the call in the model's own message, so
 * the transcript, the trace, the pending approval and the tool all see the same
 * request. A {@code require_approval} finding makes that gate pause the call
 * whatever the agent's patterns say, through the {@link MandatoryApproval}
 * hook.</li>
 * <li><b>After approval</b> ({@link #screenApproved}), block-only, before the
 * journal claim: nothing is rewritten after a human approved a request, so any
 * finding that would change or stop it refuses it — and a refusal consumes
 * nothing and stays replayable. A call the human did not amend already passed
 * the live screen, so only the cheap, deterministic types run on it again; an
 * amended call is new text and gets every type.</li>
 * </ul>
 * <h3>What a refused call returns</h3> A {@code NOT_EXECUTED} result built only
 * from configuration and EDDI vocabulary — the author's block message or fix
 * text, author-declared issue codes, EDDI reason codes passed through a
 * token-shape filter. The screened arguments are never echoed: not to the
 * model, the audit ledger, the SSE stream or the log.
 * <h3>What is recorded</h3> Per finding: an audit record under
 * {@code audit:guardrail:tool_call:<type>} (with {@code tool}, {@code field}
 * and {@code stage}), a {@code guardrail_triggered} SSE event, the
 * {@code eddi.guardrail.triggered} counter, and a {@code tool_call_guardrail}
 * trace step. Per screened call: {@code eddi.guardrail.toolcall.decisions}
 * tagged {@code stage} and {@code outcome} (no tool tag — tool names are
 * unbounded).
 * <p>
 * Stateless: every per-run figure is on the caller's stack. Inert — never
 * called past its first check — for a task without the field.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class ToolCallGuardrails {

    private static final Logger LOGGER = Logger.getLogger(ToolCallGuardrails.class);

    /**
     * The dispatch name a model-backed argument check is charged under in the tool
     * cost tracker.
     */
    static final String DISPATCH_NAME = "toolCallGuardrail";

    /** The per-call decision counter; tags {@code stage, outcome}. */
    static final String METRIC_DECISIONS = "eddi.guardrail.toolcall.decisions";

    /** The trace step type of every recorded finding. */
    static final String TRACE_TYPE = "tool_call_guardrail";

    /** The {@code reason} of every refusal envelope. */
    static final String REFUSAL_REASON = "tool_call_guardrail";

    /**
     * {@code MandatoryApproval.reasonCode} of a call a guardrail sent to a human.
     */
    static final String REASON_APPROVAL = "tool-call-guardrail";

    static final String STAGE_LIVE = "live";
    static final String STAGE_RESUME = "resume";

    /** At most this many model-backed checks per tool-loop run. */
    static final int MAX_MODEL_CHECKS_PER_RUN = 20;

    /** Bound on the compiled-pattern cache. */
    private static final int MAX_CACHED_PATTERNS = 2000;

    /**
     * The reasons a refused call names: what was wrong is the arguments' own shape,
     * which only the model can change.
     */
    private static final Set<String> TOLD_REASONS = Set.of(RegexFilterGuardrail.REASON_TIMEOUT, ToolCallGuardrailScreener.REASON_TOO_LARGE,
            ToolCallGuardrailScreener.REASON_UNPARSEABLE, ToolCallGuardrailScreener.REASON_REWRITE_NOT_APPLICABLE);

    private static final Pattern SAFE_TOOL_NAME = Pattern.compile("[A-Za-z0-9_.:/{}\\-]{1,120}");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ToolCallGuardrailScreener screener;
    private final MeterRegistry meterRegistry;
    private final Map<String, Pattern> patterns = new ConcurrentHashMap<>();

    /**
     * The turn's source texts for {@code near-copy}; field-injected, so a task
     * without one never reaches it.
     */
    @Inject
    TurnSourceCollector sourceCollector = new TurnSourceCollector(List.of());

    @Inject
    public ToolCallGuardrails(GuardrailService guardrailService, MeterRegistry meterRegistry) {
        this.screener = new ToolCallGuardrailScreener(guardrailService);
        this.meterRegistry = meterRegistry;
    }

    /** The model-backed checks one tool-loop run may still make. */
    static final class RunBudget implements ToolCallGuardrailScreener.ModelCheckBudget {
        private int used;

        @Override
        public boolean tryAcquire() {
            if (used >= MAX_MODEL_CHECKS_PER_RUN) {
                return false;
            }
            used++;
            return true;
        }
    }

    /** A fresh budget for one tool-loop run. */
    static RunBudget newRunBudget() {
        return new RunBudget();
    }

    /** A refused call and the {@code NOT_EXECUTED} result it is answered with. */
    record Refusal(ToolExecutionRequest request, String result) {
    }

    /**
     * The batch after screening.
     *
     * @param message
     *            the model's message with every rewritten call replaced (the same
     *            instance when nothing changed); already put in place of the
     *            original in the transcript
     * @param admitted
     *            the calls that go on to the approval gate, rewritten where a
     *            {@code redact} applied, in the model's order
     * @param refused
     *            the calls that do not run, each with its result
     * @param approvals
     *            the admitted calls a {@code require_approval} entry sends to a
     *            human, by call id
     * @param unannounced
     *            the {@code require_approval} findings of every call, by call id,
     *            not yet sent to the client: see {@link #announceApprovals}
     */
    record BatchResult(AiMessage message, List<ToolExecutionRequest> admitted, List<Refusal> refused, Map<String, MandatoryApproval> approvals,
            Map<String, List<GuardrailOutcome>> unannounced) {
        BatchResult {
            approvals = Map.copyOf(approvals);
            unannounced = Map.copyOf(unannounced);
        }

        /**
         * The rules that make the approval gate pause the {@link #approvals}, whatever
         * the agent's patterns say; empty when there are none.
         */
        List<MandatoryApprovalRule> approvalRules() {
            return approvals.isEmpty()
                    ? List.of()
                    : List.of(request -> Optional.ofNullable(request.id() != null ? approvals.get(request.id()) : null));
        }
    }

    /**
     * One call after screening: its arguments, the refusal or null, and the
     * approval a finding demands or null.
     */
    private record CallOutcome(String arguments, boolean changed, String refusal, MandatoryApproval approval, List<GuardrailOutcome> unannounced) {
    }

    /**
     * Whether a finding on this task can send a call to a human: its calls then
     * need ids, by which an approval is recorded.
     */
    static boolean mayRequireApproval(LlmConfiguration.Task task) {
        List<ToolCallGuardrailConfig> entries = task.getToolCallGuardrails();
        return entries != null && entries.stream()
                .anyMatch(e -> e != null && GuardrailAction.parseToolCall(e.getAction()) == GuardrailAction.REQUIRE_APPROVAL);
    }

    /**
     * Screens the admitted calls of one model response (the live path). Returns
     * null when the task has no {@code toolCallGuardrails} — the loop then runs
     * exactly as without this feature.
     */
    BatchResult screenBatch(LlmConfiguration.Task task, IConversationMemory memory, AiMessage aiMessage, List<ToolExecutionRequest> admitted,
                            Map<String, String> toolSources, Map<String, String> toolEndpoints, List<ToolSpecification> toolSpecs,
                            List<ChatMessage> currentMessages,
                            List<Map<String, Object>> trace, RunBudget budget, PaidCallGate spend) {
        List<ToolCallGuardrailConfig> entries = task.getToolCallGuardrails();
        if (entries == null || entries.isEmpty() || admitted.isEmpty()) {
            return null;
        }
        GuardrailContext context = context(task, memory, currentMessages, spend)
                .withSources(sourceCollector.collect(memory, task, trace, currentMessages));
        Map<ToolExecutionRequest, ToolExecutionRequest> rewritten = new IdentityHashMap<>();
        List<ToolExecutionRequest> stillAdmitted = new ArrayList<>();
        List<Refusal> refused = new ArrayList<>();
        Map<String, MandatoryApproval> approvals = new HashMap<>();
        Map<String, List<GuardrailOutcome>> unannounced = new HashMap<>();
        for (ToolExecutionRequest request : admitted) {
            CallOutcome outcome = screenCall(task, entries, memory, request.name(), request.arguments(), toolSources, toolEndpoints, toolSpecs,
                    context, trace,
                    budget, Mode.LIVE, false, STAGE_LIVE);
            ToolExecutionRequest effective = request;
            if (outcome.changed()) {
                effective = ToolExecutionRequest.builder().id(request.id()).name(request.name()).arguments(outcome.arguments()).build();
                rewritten.put(request, effective);
            }
            if (outcome.refusal() != null) {
                refused.add(new Refusal(effective, outcome.refusal()));
            } else {
                stillAdmitted.add(effective);
                if (outcome.approval() != null) {
                    approvals.put(effective.id(), outcome.approval());
                }
            }
            if (!outcome.unannounced().isEmpty()) {
                unannounced.put(effective.id(), outcome.unannounced());
            }
        }
        AiMessage message = aiMessage;
        if (!rewritten.isEmpty()) {
            List<ToolExecutionRequest> requests = new ArrayList<>();
            for (ToolExecutionRequest request : aiMessage.toolExecutionRequests()) {
                requests.add(rewritten.getOrDefault(request, request));
            }
            message = aiMessage.toBuilder().toolExecutionRequests(requests).build();
            replaceInTranscript(currentMessages, aiMessage, message);
        }
        return new BatchResult(message, stillAdmitted, refused, approvals, unannounced);
    }

    /**
     * Tells the client what became of the calls a {@code require_approval} finding
     * flagged, once the gate has decided: {@code require_approval} for a call in
     * {@code paused}, which now waits for a human, and {@code block} for one that
     * was refused instead (a later entry, no active gate, a group member's turn,
     * the pause limit) and that no approver will ever see. Sent at screening time,
     * the notice claimed "sent for approval" for both.
     */
    void announceApprovals(LlmConfiguration.Task task, IConversationMemory memory, BatchResult result, Set<String> paused) {
        var sink = memory.getEventSink();
        if (sink == null || Thread.currentThread().isInterrupted()) {
            return;
        }
        String taskId = task.getId() != null ? task.getId() : "";
        result.unannounced().forEach((callId, outcomes) -> {
            for (GuardrailOutcome outcome : outcomes) {
                GuardrailAction action = paused.contains(callId) ? outcome.action() : GuardrailAction.BLOCK;
                sink.onGuardrailTriggered(outcome.type(), outcome.phase().label(), action.label(), taskId);
            }
        });
    }

    /**
     * Screens a call a human approved, before it is claimed and executed:
     * block-only. Returns the {@code NOT_EXECUTED} result when it may not run, or
     * null.
     *
     * @param amended
     *            whether the human changed the arguments; an unchanged call is
     *            re-screened with the deterministic types only
     * @param alreadyClaimed
     *            whether the journal already holds this call (executed, or
     *            interrupted mid-tool): it never executes again, so it is not
     *            screened. Asked only when the task has entries
     */
    String screenApproved(LlmConfiguration.Task task, IConversationMemory memory, String toolName, String arguments, boolean amended,
                          Map<String, String> toolSources, Map<String, String> toolEndpoints, List<ToolSpecification> toolSpecs,
                          List<ChatMessage> messages,
                          List<Map<String, Object>> trace, PaidCallGate spend, BooleanSupplier alreadyClaimed) {
        List<ToolCallGuardrailConfig> entries = task.getToolCallGuardrails();
        if (entries == null || entries.isEmpty() || alreadyClaimed.getAsBoolean()) {
            return null;
        }
        GuardrailContext context = context(task, memory, messages, spend)
                .withSources(sourceCollector.collect(memory, task, trace, messages));
        CallOutcome outcome = screenCall(task, entries, memory, toolName, arguments, toolSources, toolEndpoints, toolSpecs, context, trace,
                newRunBudget(),
                Mode.BLOCK_ONLY, !amended, STAGE_RESUME);
        return outcome.refusal();
    }

    private static GuardrailContext context(LlmConfiguration.Task task, IConversationMemory memory, List<ChatMessage> messages, PaidCallGate spend) {
        return new GuardrailContext(GuardrailPhase.TOOL_CALL, task.getId(), memory.getConversationId(), memory.getAgentId(), null, messages, null,
                memory.getTurnDeadline(), spend);
    }

    private CallOutcome screenCall(LlmConfiguration.Task task, List<ToolCallGuardrailConfig> entries, IConversationMemory memory, String toolName,
                                   String arguments, Map<String, String> toolSources, Map<String, String> toolEndpoints,
                                   List<ToolSpecification> toolSpecs, GuardrailContext context,
                                   List<Map<String, Object>> trace, RunBudget budget, Mode mode, boolean deterministicOnly, String stage) {
        List<String> addresses = ToolApprovalGate.addressesOf(toolName, toolSources != null ? toolSources : Map.of(),
                toolEndpoints != null ? toolEndpoints : Map.of());
        List<Integer> matching = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            ToolCallGuardrailConfig entry = entries.get(i);
            if (entry != null && matches(entry.getTools(), addresses)) {
                matching.add(i);
            }
        }
        if (matching.isEmpty()) {
            return new CallOutcome(arguments, false, null, null, List.of());
        }
        MandatoryApproval approval = null;
        List<GuardrailOutcome> unannounced = new ArrayList<>();
        String shownTool = toolName != null && SAFE_TOOL_NAME.matcher(toolName).matches() ? toolName : "unknown";
        ArgumentFields.Document document;
        try {
            document = ArgumentFields.parse(arguments);
        } catch (ArgumentFields.UnparseableException e) {
            for (int index : matching) {
                ToolCallGuardrailConfig entry = entries.get(index);
                var result = screener.undecided(entry, ToolCallGuardrailScreener.REASON_UNPARSEABLE, mode,
                        recorder(task, memory, trace, shownTool, fieldLabel(entry, null), index, stage, unannounced, 1));
                if (result.refuses()) {
                    return refused(arguments, false, entry, result, null, stage, unannounced);
                }
                approval = firstApproval(approval, entry, result, null);
            }
            count(stage, approval != null ? "approval_required" : "allowed");
            return new CallOutcome(arguments, false, null, approval, unannounced);
        }
        for (int index : matching) {
            ToolCallGuardrailConfig entry = entries.get(index);
            if (deterministicOnly && screener.isModelBacked(entry)) {
                continue;
            }
            List<ArgumentFields.Field> fields;
            try {
                fields = document.select(entry.getFields(), screener.screensDecodedText(entry));
            } catch (ArgumentFields.TooLargeException e) {
                var result = screener.undecided(entry, ToolCallGuardrailScreener.REASON_TOO_LARGE, mode,
                        recorder(task, memory, trace, shownTool, fieldLabel(entry, null), index, stage, unannounced, 1));
                if (result.refuses()) {
                    return refused(document.arguments(), document.changed(), entry, result, null, stage, unannounced);
                }
                approval = firstApproval(approval, entry, result, null);
                continue;
            } catch (ArgumentFields.UnparseableException e) {
                var result = screener.undecided(entry, ToolCallGuardrailScreener.REASON_UNPARSEABLE, mode,
                        recorder(task, memory, trace, shownTool, fieldLabel(entry, null), index, stage, unannounced, 1));
                if (result.refuses()) {
                    return refused(document.arguments(), document.changed(), entry, result, null, stage, unannounced);
                }
                approval = firstApproval(approval, entry, result, null);
                continue;
            }
            int reprompts = mode == Mode.LIVE ? repromptsSoFar(trace, index) : 0;
            var texts = new EntryScreen(entry, document, context, reprompts, mode, budget, stage, unannounced, approval,
                    (label, count) -> recorder(task, memory, trace, shownTool, label, index, stage, unannounced, count));
            if (screener.screensDecodedText(entry)) {
                texts.screenAsSent(fields, toolSpecs, toolName);
            } else {
                for (ArgumentFields.Field field : fields) {
                    boolean goesOn = texts.visit(field);
                    texts.recordFindings();
                    if (!goesOn) {
                        break;
                    }
                }
            }
            if (texts.refusal != null) {
                return texts.refusal;
            }
            approval = texts.approval;
        }
        count(stage, approval != null ? "approval_required" : document.changed() ? "rewritten" : "allowed");
        return new CallOutcome(document.arguments(), document.changed(), null, approval, unannounced);
    }

    /** Makes the recorder of a finding in a field, found in {@code count} texts. */
    @FunctionalInterface
    private interface Recorders {
        Consumer<GuardrailOutcome> of(String label, int count);
    }

    /** What was found in {@code count} texts of one field. */
    private record Finding(GuardrailOutcome outcome, String label, int count) {
        Finding plus(Finding other) {
            return new Finding(outcome, label, count + other.count);
        }
    }

    /**
     * The parameter names a tool declares; none when it has no specification, so
     * that every name the model wrote counts as content.
     */
    private static Set<String> declaredParameters(List<ToolSpecification> toolSpecs, String toolName) {
        if (toolSpecs != null) {
            for (ToolSpecification spec : toolSpecs) {
                if (spec.name().equals(toolName)) {
                    return spec.parameters() == null || spec.parameters().properties() == null
                            ? Set.of()
                            : spec.parameters().properties().keySet();
                }
            }
        }
        return Set.of();
    }

    /**
     * One entry's pass over the texts of one call: the refusal that ended it, or
     * the approval the call needs so far.
     */
    private final class EntryScreen implements ArgumentFields.Visitor {
        private final ToolCallGuardrailConfig entry;
        private final ArgumentFields.Document document;
        private final GuardrailContext context;
        private final int reprompts;
        private final Mode mode;
        private final RunBudget budget;
        private final String stage;
        private final List<GuardrailOutcome> unannounced;
        private final Recorders recorders;
        /**
         * The findings the call goes on with, by field, action and reason.
         */
        private final Map<String, Finding> findings = new LinkedHashMap<>();
        private MandatoryApproval approval;
        private CallOutcome refusal;

        EntryScreen(ToolCallGuardrailConfig entry, ArgumentFields.Document document, GuardrailContext context, int reprompts, Mode mode,
                RunBudget budget, String stage, List<GuardrailOutcome> unannounced, MandatoryApproval approval,
                Recorders recorders) {
            this.entry = entry;
            this.document = document;
            this.context = context;
            this.reprompts = reprompts;
            this.mode = mode;
            this.budget = budget;
            this.stage = stage;
            this.unannounced = unannounced;
            this.approval = approval;
            this.recorders = recorders;
        }

        /**
         * Screens each field and what the JSON in it decodes to. The same reading
         * before and after an approval, so both see the same texts.
         */
        void screenAsSent(List<ArgumentFields.Field> fields, List<ToolSpecification> toolSpecs, String toolName) {
            ArgumentFields.Screening screening = document.screening(this);
            for (ArgumentFields.Field field : fields) {
                if (!screening.screen(field)) {
                    return;
                }
            }
            if ((entry.getFields() == null || entry.getFields().isEmpty())
                    && !screening.screenMemberNames(declaredParameters(toolSpecs, toolName))) {
                return;
            }
            recordFindings();
            if (screening.incomplete()) {
                String label = fieldLabel(entry, null);
                var result = screener.undecided(entry, ToolCallGuardrailScreener.REASON_TOO_LARGE, mode, recorders.of(label, 1));
                if (result.refuses()) {
                    refusal = refused(document.arguments(), document.changed(), entry, result, label, stage, unannounced);
                } else {
                    approval = firstApproval(approval, entry, result, label);
                }
            }
        }

        void recordFindings() {
            findings.values().forEach(finding -> recorders.of(finding.label(), finding.count()).accept(finding.outcome()));
            findings.clear();
        }

        /** Screens one text; false when the call is refused. */
        @Override
        public boolean visit(ArgumentFields.Field field) {
            String label = fieldLabel(entry, field);
            Consumer<GuardrailOutcome> record = outcome -> {
                if (outcome.action() == GuardrailAction.WARN || outcome.action() == GuardrailAction.REQUIRE_APPROVAL
                        || outcome.action() == GuardrailAction.REDACT) {
                    // A call can hold thousands of texts: one record per field (as it is
                    // labelled) and reason, written when the entry is done.
                    findings.merge(label + ":" + outcome.action() + ":" + outcome.reason(), new Finding(outcome, label, 1), Finding::plus);
                } else {
                    recordFindings();
                    recorders.of(label, 1).accept(outcome);
                }
            };
            var result = screener.screen(entry, field.text(), context, reprompts, mode, budget, record);
            if (result.decision() == Decision.REWRITE) {
                if (!field.replace(result.text())) {
                    field.withhold();
                    var refused = screener.refuse(entry, ToolCallGuardrailScreener.REASON_REWRITE_NOT_APPLICABLE, record);
                    refusal = refused(document.arguments(), document.changed(), entry, refused, label, stage, unannounced);
                }
            } else if (result.refuses()) {
                if (result.text() != null && !field.replace(result.text())) {
                    // What the guardrail found does not stay in the transcript of a
                    // call that does not run.
                    field.withhold();
                }
                refusal = refused(document.arguments(), document.changed(), entry, result, label, stage, unannounced);
            } else {
                approval = firstApproval(approval, entry, result, label);
            }
            return refusal == null;
        }
    }

    /**
     * The approval this call already needs, else the one {@code result} demands,
     * else null. The sentence the approver reads is the author's
     * {@code blockMessage}, or one built from configuration and EDDI vocabulary —
     * never the screened text.
     */
    private static MandatoryApproval firstApproval(MandatoryApproval current, ToolCallGuardrailConfig entry,
                                                   ToolCallGuardrailScreener.Result result, String field) {
        if (current != null || result.decision() != Decision.REQUIRE_APPROVAL) {
            return current;
        }
        String summary = entry.getBlockMessage();
        if (summary == null || summary.isBlank()) {
            summary = "Guardrail '" + ToolCallGuardrailScreener.safe(entry.getType(), "guardrail") + "' "
                    + (result.undecided() ? "could not check" : "asks for a decision on") + " the arguments (field: "
                    + (field != null ? field : fieldLabel(entry, null)) + ", reason: "
                    + (result.issues().isEmpty() ? result.reason() : String.join(", ", result.issues())) + ").";
        }
        return new MandatoryApproval(REASON_APPROVAL, ApproverRule.ANY_PERMITTED_APPROVER, summary);
    }

    private CallOutcome refused(String arguments, boolean changed, ToolCallGuardrailConfig entry, ToolCallGuardrailScreener.Result result,
                                String field, String stage, List<GuardrailOutcome> unannounced) {
        count(stage, result.undecided() ? "undecided" : result.decision() == Decision.REPROMPT ? "reprompted" : "blocked");
        return new CallOutcome(arguments, changed, envelope(entry, result, field != null ? field : fieldLabel(entry, null)), null, unannounced);
    }

    /**
     * The {@code NOT_EXECUTED} result of a refused call — closed vocabulary only.
     */
    static String envelope(ToolCallGuardrailConfig entry, ToolCallGuardrailScreener.Result result, String field) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("status", "NOT_EXECUTED");
        envelope.put("reason", REFUSAL_REASON);
        envelope.put("guardrail", ToolCallGuardrailScreener.safe(entry.getType(), "guardrail"));
        envelope.put("field", field);
        envelope.put("issues", result.issues());
        if (TOLD_REASONS.contains(result.reason())) {
            // No author's issue code says what to change: these do.
            envelope.put("code", result.reason());
        }
        envelope.put("message", result.message() != null ? result.message() : ToolCallGuardrailScreener.blockMessage(entry));
        envelope.put("retryAllowed", result.decision() == Decision.REPROMPT);
        try {
            return MAPPER.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            return "{\"status\":\"NOT_EXECUTED\",\"reason\":\"" + REFUSAL_REASON + "\"}";
        }
    }

    /**
     * What a finding names as its field: the configured pointer — author text — or
     * {@code *} for "every string", never a key the model wrote.
     */
    private static String fieldLabel(ToolCallGuardrailConfig entry, ArgumentFields.Field field) {
        if (entry.getFields() == null || entry.getFields().isEmpty()) {
            return ArgumentFields.ALL_STRING_FIELDS;
        }
        if (field == null) {
            return String.join(",", entry.getFields());
        }
        return field.pointer();
    }

    /**
     * Reprompts this entry already sent in the turn, read from the trace — so a
     * HITL resume, whose trace is seeded with the turn's, continues the count.
     */
    static int repromptsSoFar(List<Map<String, Object>> trace, int entryIndex) {
        int count = 0;
        for (Map<String, Object> step : trace) {
            if (TRACE_TYPE.equals(step.get("type")) && "reprompt".equals(step.get("action"))
                    && Integer.valueOf(entryIndex).equals(step.get("entry"))) {
                count++;
            }
        }
        return count;
    }

    private boolean matches(List<String> tools, List<String> addresses) {
        if (tools == null || addresses.isEmpty()) {
            return false;
        }
        for (String glob : tools) {
            if (glob == null || glob.isBlank()) {
                continue;
            }
            Pattern pattern = patterns.get(glob);
            if (pattern == null) {
                pattern = ToolApprovalPatterns.compile(glob);
                if (patterns.size() >= MAX_CACHED_PATTERNS) {
                    patterns.clear();
                }
                patterns.put(glob, pattern);
            }
            for (String address : addresses) {
                if (pattern.matcher(address).matches()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Records each finding: audit record, SSE event, trace step. A
     * {@code require_approval} finding's event is put in {@code unannounced}
     * instead, until the gate has decided ({@link #announceApprovals}). The step
     * writes are skipped on an interrupted (abandoned) thread, so a cascade step
     * that was given up on never writes to the shared memory.
     */
    private Consumer<GuardrailOutcome> recorder(LlmConfiguration.Task task, IConversationMemory memory, List<Map<String, Object>> trace,
                                                String tool, String field, int entryIndex, String stage, List<GuardrailOutcome> unannounced,
                                                int count) {
        return outcome -> {
            Map<String, Object> step = new HashMap<>();
            step.put("type", TRACE_TYPE);
            step.put("tool", tool);
            step.put("guardrail", ToolCallGuardrailScreener.safe(outcome.type(), "guardrail"));
            step.put("action", outcome.action().label());
            step.put("field", field);
            step.put("entry", entryIndex);
            step.put("stage", stage);
            // A rewritten value is found once; elsewhere a value and the encoded string
            // around it both count, so the number would mislead.
            boolean counted = outcome.action() == GuardrailAction.REDACT && count > 1;
            if (counted) {
                step.put("count", count);
            }
            trace.add(step);
            LOGGER.debugf("Tool-call guardrail '%s' on '%s' (%s): %s", sanitize(outcome.type()), sanitize(tool), stage, outcome.action().label());
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            String taskId = task.getId() != null ? task.getId() : "";
            var currentStep = memory.getCurrentStep();
            if (currentStep != null) {
                String key = MemoryKeys.AUDIT_GUARDRAIL_PREFIX + outcome.phase().label() + ":" + outcome.type();
                List<Object> records = new ArrayList<>();
                IData<List<Object>> existing = currentStep.getLatestData(key);
                if (existing != null && existing.getResult() != null) {
                    records.addAll(existing.getResult());
                }
                Map<String, Object> record = outcome.toAuditRecord(taskId);
                record.put("tool", tool);
                record.put("field", field);
                record.put("stage", stage);
                if (counted) {
                    record.put("count", count);
                }
                records.add(record);
                currentStep.storeData(new Data<>(key, records));
            }
            if (outcome.action() == GuardrailAction.REQUIRE_APPROVAL) {
                unannounced.add(outcome);
                return;
            }
            var sink = memory.getEventSink();
            if (sink != null) {
                sink.onGuardrailTriggered(outcome.type(), outcome.phase().label(), outcome.action().label(), taskId);
            }
        };
    }

    private void count(String stage, String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_DECISIONS, "stage", stage, "outcome", outcome).increment();
        }
    }

    private static void replaceInTranscript(List<ChatMessage> messages, AiMessage original, AiMessage replacement) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) == original) {
                messages.set(i, replacement);
                return;
            }
        }
    }
}
