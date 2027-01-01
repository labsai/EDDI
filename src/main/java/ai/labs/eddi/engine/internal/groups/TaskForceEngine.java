/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TaskDefinition;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.UnparseableVerdictPolicy;
import ai.labs.eddi.configs.groups.model.DiscussionStylePresets;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterTask;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.configs.hitl.HitlGranularity;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.documents.SummaryCacheKey;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.internal.GroupConversationService.MemberTurnCancellation;
import ai.labs.eddi.engine.internal.GroupConversationService.MemberTurnCancelledException;
import ai.labs.eddi.engine.internal.TaskListParser;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.QuotaRefusal;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Runs the TASK_FORCE-style task-oriented phases (PLAN, EXECUTE, VERIFY), which
 * operate on a group's shared task list rather than iterating speakers over a
 * common question. Extracted from {@code GroupConversationService} (Wave R, R1
 * step 6) as a pure move — no behavior change.
 * <p>
 * <b>Concurrency contracts preserved verbatim</b> (pinned by
 * {@code GroupConversationServiceConcurrencyTest}):
 * <ul>
 * <li>Lock order is always {@code taskList} → {@code transcript}.</li>
 * <li>{@link #recordTaskFailure} (the document-mutating half of a task failure)
 * must run under the caller's {@code taskList} monitor;
 * {@link #notifyTaskFailure} (the SSE emission) must run outside it — the split
 * exists so an SSE sink is never invoked while holding the monitor.</li>
 * <li>{@link #resetStrandedInProgressTasks} scans and resets under the same
 * {@code taskList} monitor {@link SharedTaskList}'s own synchronized methods
 * use, so the sweep is a compare-and-set against live state, not a stale
 * snapshot.</li>
 * </ul>
 * Shares the facade's virtual-thread {@link ExecutorService} and
 * {@code discussionControls} map by reference (not ownership) — see
 * {@link PhaseExecutionEngine}'s Javadoc for why.
 *
 * @author ginccc
 */
public class TaskForceEngine {

    private static final Logger LOGGER = Logger.getLogger(TaskForceEngine.class);

    private final MemberTurnExecutor memberTurnExecutor;
    private final ITemplatingEngine templatingEngine;
    private final IJsonSerialization jsonSerialization;
    private final ExecutorService executorService;
    private final CallerIdentityContext callerIdentityContext;
    private final Map<String, DiscussionControlToken> discussionControls;
    private final int defaultAgentTimeoutSeconds;
    private final int memberTurnCancelDrainSeconds;
    private GroupSigningGuard signingGuard;
    private TaskAttachmentResolver taskAttachmentResolver;
    private DocumentSplitSource documentSplitSource;
    private ChapterSummaryCache summaryCache;

    public TaskForceEngine(MemberTurnExecutor memberTurnExecutor, ITemplatingEngine templatingEngine,
            IJsonSerialization jsonSerialization, ExecutorService executorService, CallerIdentityContext callerIdentityContext,
            Map<String, DiscussionControlToken> discussionControls, int defaultAgentTimeoutSeconds, int memberTurnCancelDrainSeconds) {
        this.memberTurnExecutor = memberTurnExecutor;
        this.templatingEngine = templatingEngine;
        this.jsonSerialization = jsonSerialization;
        this.executorService = executorService;
        this.callerIdentityContext = callerIdentityContext;
        this.discussionControls = discussionControls;
        this.defaultAgentTimeoutSeconds = defaultAgentTimeoutSeconds;
        this.memberTurnCancelDrainSeconds = memberTurnCancelDrainSeconds;
    }

    /**
     * Wires the guard every task prompt (execute, verify, bid) reads the transcript
     * and the task records through. Without it they read them as stored.
     */
    public void setSigningGuard(GroupSigningGuard signingGuard) {
        this.signingGuard = signingGuard;
    }

    /**
     * Wires what turns a configured task's file parts into selectors (WP 3.1).
     * Without it a configured task that names file parts fails before it runs;
     * tasks without parts are unaffected.
     */
    public void setTaskAttachmentResolver(TaskAttachmentResolver taskAttachmentResolver) {
        this.taskAttachmentResolver = taskAttachmentResolver;
    }

    /**
     * Wires the {@code documentSplit} task source (WP 3.2). Without it a group
     * whose split is enabled gets a note that it did not run, and its configured
     * tasks' file parts keep the deployment's split.
     */
    public void setDocumentSplitSource(DocumentSplitSource documentSplitSource) {
        this.documentSplitSource = documentSplitSource;
    }

    /**
     * Wires the {@code SUMMARY} cache of chapter results (WP 3.3). Without it every
     * chapter task runs its member turn.
     */
    public void setSummaryCache(ChapterSummaryCache summaryCache) {
        this.summaryCache = summaryCache;
    }

    /**
     * The task records as {@code readerId} may be shown them. {@code config}
     * decides which assignees are human; {@code null} treats none as human. A HUMAN
     * reader has no peer-verification setting, so it is shown them as stored: its
     * id is never looked up as an agent or a nested group, where a store failure
     * would read as an unknown requirement and withhold its task.
     */
    private TaskRecordView taskRecords(String readerId, GroupConversation gc, AgentGroupConfiguration config) {
        GroupSigningGuard guard = GroupHumanTasks.isHumanAssignee(config, readerId) ? null : signingGuard;
        return TaskRecordView.of(GroupSigningGuard.viewOf(guard, readerId, gc), readerId, gc, config);
    }

    /**
     * Dispatches task-oriented phases (PLAN, EXECUTE, VERIFY) to their specific
     * handlers. These phases are structurally different from debate phases — they
     * operate on a shared task list rather than iterating speakers with a common
     * question.
     */
    public void executeTaskPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers,
                                 DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                 GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {

        switch (phase.type()) {
            case PLAN -> executeTaskPlanPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
            case EXECUTE -> executeTaskExecutionPhase(gc, config, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
            case VERIFY -> executeTaskVerificationPhase(gc, config, speakers, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);
            default -> LOGGER.warnf("Unexpected phase type %s routed to executeTaskPhase", phase.type());
        }
    }

    /**
     * Turn the group's configured {@code tasks} into the discussion's task list:
     * create every item, resolve {@code dependsOn} subjects to ids, then assign by
     * role (round-robin for {@code ALL}), leaving BID-mode tasks for the auction.
     * <p>
     * Shared by the PLAN phase and by an EXECUTE phase that runs with no plan
     * before it — see {@link #executeTaskExecutionPhase}.
     * <p>
     * Not idempotent by itself, deliberately: each PLAN phase files the configured
     * tasks — a continuation round re-runs them against its new question. An
     * EXECUTE phase calls this only while the task list is empty, so an EXECUTE
     * after a PLAN never files them twice.
     * <p>
     * A task with {@link TaskDefinition#attachments()} gets its file parts resolved
     * here ({@link TaskAttachmentResolver}) and stored on the task, so a resumed
     * discussion sends the same pages. A task whose parts cannot be resolved is
     * created FAILED with the reason and never assigned — it does not run with the
     * whole file instead.
     */
    void materializeConfiguredTasks(GroupConversation gc, AgentGroupConfiguration config, int phaseIdx, DiscussionPhase phase) {
        materializeTasks(gc, config, config.getTasks() != null ? config.getTasks() : List.of(), phaseIdx, phase);
    }

    /**
     * {@link #materializeConfiguredTasks} over {@code definitions}: the group's
     * configured tasks followed by the {@code documentSplit}'s chapter tasks (WP
     * 3.2), which go through exactly the same three passes.
     */
    void materializeTasks(GroupConversation gc, AgentGroupConfiguration config, List<TaskDefinition> definitions, int phaseIdx,
                          DiscussionPhase phase) {
        materializeTasks(gc, config, definitions, Map.of(), phaseIdx, phase);
    }

    /**
     * As above; {@code chapters} maps the index of each chapter task in
     * {@code definitions} to its place in the document, recorded on the task list
     * as a new batch of chapter tasks (WP 3.3) for the ordered merge and the unit
     * failure policy.
     */
    void materializeTasks(GroupConversation gc, AgentGroupConfiguration config, List<TaskDefinition> definitions,
                          Map<Integer, DocumentSplitSource.Chapter> chapters, int phaseIdx, DiscussionPhase phase) {
        if (gc.getTaskList() == null) {
            gc.setTaskList(new SharedTaskList());
        }
        // The group's own split, when it has a documentSplit block; otherwise null and
        // the resolver keeps the deployment's split, as before the block existed.
        SplitConfig groupSplit = documentSplitSource != null ? documentSplitSource.groupSplit(config) : null;
        // First pass: create all TaskItems, with their file parts resolved
        List<TaskItem> createdItems = new ArrayList<>();
        Map<String, String> unresolvable = new LinkedHashMap<>();
        for (TaskDefinition td : definitions) {
            TaskItem task = new TaskItem(td.subject(), td.description(), td.priority()).filedBy(td.createdByAgentId());
            if (!td.attachments().isEmpty()) {
                TaskAttachmentResolver.Resolution resolution;
                if (taskAttachmentResolver == null) {
                    resolution = TaskAttachmentResolver.unavailable(td.attachments());
                } else if (groupSplit == null) {
                    resolution = taskAttachmentResolver.resolve(gc, td.attachments());
                } else {
                    resolution = taskAttachmentResolver.resolve(gc, td.attachments(), groupSplit);
                }
                if (resolution.failed()) {
                    unresolvable.put(task.id(), "Not run: " + resolution.failure());
                } else {
                    task = task.withAttachments(resolution.selectors());
                }
            }
            gc.getTaskList().addTask(task);
            createdItems.add(task);
        }
        markChapters(gc, createdItems, chapters, groupSplit, unresolvable);

        // Second pass: resolve dependsOn subjects to task IDs
        for (int i = 0; i < definitions.size(); i++) {
            TaskDefinition td = definitions.get(i);
            TaskItem original = createdItems.get(i);
            if (td.dependsOn() != null && !td.dependsOn().isEmpty()) {
                List<String> resolvedDepIds = td.dependsOn().stream()
                        .map(depSubject -> createdItems.stream()
                                .filter(ci -> ci.subject().equalsIgnoreCase(depSubject))
                                .map(TaskItem::id)
                                .findFirst().orElse(null))
                        .filter(Objects::nonNull)
                        .toList();
                if (!resolvedDepIds.isEmpty()) {
                    // Replace with dependency-aware TaskItem
                    TaskItem withDeps = new TaskItem(
                            original.id(), original.subject(), original.description(),
                            original.status(), original.assignedAgentId(), original.assignedDisplayName(),
                            resolvedDepIds, original.result(), original.verificationNote(),
                            original.verified(), original.priority(), original.createdAt(), original.completedAt(),
                            original.createdByAgentId(), original.bet(), original.attachments());
                    gc.getTaskList().updateTask(withDeps); // replace with dependency-aware version
                }
            }
        }

        // Third pass: resolve assignments with round-robin for "ALL"
        for (int i = 0; i < createdItems.size(); i++) {
            TaskItem task = createdItems.get(i);
            TaskDefinition td = definitions.get(i);
            String failure = unresolvable.get(task.id());
            if (failure != null) {
                // Failed before it runs, and never assigned: a task whose file parts
                // cannot be sent does not run with the whole file instead. Its
                // dependents wait on it, as on any failed task.
                gc.getTaskList().failTask(task.id(), failure);
                LOGGER.warnf("Configured task %s of group conversation '%s' fails before it runs: %s", task.id(),
                        LogSanitizer.sanitize(gc.getId()), failure);
                gc.getTranscript().add(new TranscriptEntry("system", "System", null, phaseIdx, phase.name(), TranscriptEntryType.ERROR,
                        Instant.now(), "Task '" + task.subject() + "' — " + failure, null));
                continue;
            }
            // I18: BID-mode tasks are deliberately left unassigned — the
            // EXECUTE wave announces them and awards by bid; assigning here
            // would preempt the auction with the planner's guess.
            if (TaskBidEngine.effectiveMode(td, config) == AgentGroupConfiguration.AssignmentMode.BID) {
                LOGGER.debugf("Task %s is BID-mode — left for the execution wave's auction", task.id());
                continue;
            }
            String assignedAgentId = resolveTaskAssignment(
                    td.assignToRole(), config.getMembers(), config.getModeratorAgentId(), i);
            if (assignedAgentId != null) {
                GroupMember assignedMember = findMember(config.getMembers(), assignedAgentId);
                String displayName = assignedMember != null ? assignedMember.displayName() : assignedAgentId;
                gc.getTaskList().assignTask(task.id(), assignedAgentId, displayName);
            } else {
                LOGGER.warnf("Could not resolve assignment for task %s with role '%s'", task.id(),
                        LogSanitizer.sanitize(td.assignToRole()));
            }
        }

        gc.getTranscript().add(new TranscriptEntry(
                "system", "System",
                "Pre-configured task plan: " + definitions.size() + " tasks",
                phaseIdx, phase.name(), TranscriptEntryType.PLAN,
                Instant.now(), null, null));
    }

    /** Why a chapter task never ran: its pages could not be resolved. */
    static final String GAP_PAGES_UNRESOLVED = "its pages could not be resolved";

    /**
     * Records the chapter tasks among {@code created} as a new batch (WP 3.3). When
     * there are none, the previous batch is retired, so the round merges no chapter
     * results of an earlier question.
     */
    static void markChapters(GroupConversation gc, List<TaskItem> created, Map<Integer, DocumentSplitSource.Chapter> chapters,
                             SplitConfig groupSplit, Map<String, String> unresolvable) {
        SharedTaskList taskList = gc.getTaskList();
        if (chapters == null || chapters.isEmpty()) {
            // A plan that files no chapters retires the earlier batch: its results belong
            // to an earlier question, and synthesis must not merge them into this answer.
            if (!taskList.latestChapterTasks().isEmpty()) {
                taskList.nextChapterBatch();
            }
            return;
        }
        int batch = taskList.nextChapterBatch();
        String splitHash = groupSplit != null ? groupSplit.hash() : null;
        for (Map.Entry<Integer, DocumentSplitSource.Chapter> entry : chapters.entrySet()) {
            int index = entry.getKey();
            if (index < 0 || index >= created.size()) {
                continue;
            }
            TaskItem task = created.get(index);
            DocumentSplitSource.Chapter chapter = entry.getValue();
            ChapterTask filed = ChapterTask.filed(batch, chapter.order(), chapter.label(), chapter.title(), chapter.pages(), splitHash);
            taskList.markChapter(task.id(), unresolvable.containsKey(task.id()) ? filed.withGap(GAP_PAGES_UNRESOLVED) : filed);
        }
    }

    /**
     * PLAN phase: Decompose the goal into tasks. If pre-configured tasks exist in
     * the group config, uses those directly (skipping LLM planning). Otherwise, the
     * moderator agent decomposes the goal via its pipeline and the output is parsed
     * with three-tier fallback (JSON → Markdown → single task).
     */
    private void executeTaskPlanPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers,
                                      DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                      GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {

        // I1: LLM planning is a paid moderator turn, so it gets the same pre-turn
        // gate as EXECUTE and VERIFY. Checked before the pre-configured branch too —
        // that branch is free, but letting it run under a blown budget would build a
        // task list the EXECUTE phase is then gated out of ever running.
        if (GroupCostLedger.enforceCeiling(gc, protocol, phaseIdx, phase)) {
            return;
        }

        if (gc.getTaskList() == null) {
            gc.setTaskList(new SharedTaskList());
        }

        // The configured tasks and the documentSplit's chapter tasks (WP 3.2). The
        // split is planned first: a refusal (over the cost ceiling, a HUMAN member
        // outside the file's owner) ends the discussion before any task is filed and
        // before any model call.
        PlannedTasks planned = plannedTasks(gc, config, protocol, phaseIdx, phase);
        boolean preConfigured = !planned.definitions().isEmpty();

        if (preConfigured) {
            // Config-driven tasks — skip LLM planning
            materializeTasks(gc, config, planned.definitions(), planned.chapters(), phaseIdx, phase);
        } else {
            // LLM-driven planning via moderator
            if (speakers.isEmpty()) {
                throw new GroupDiscussionException("PLAN phase requires a moderator but no speakers resolved");
            }

            GroupMember planner = speakers.getFirst();
            turnCounter.incrementAndGet();

            if (listener != null) {
                listener.onSpeakerStart(
                        new GroupConversationEventSink.SpeakerStartEvent(planner.agentId(), planner.displayName(), phaseIdx, phase.name()));
            }

            // Build planning input with member info
            String planTemplate = DiscussionStylePresets.templateFor(phase, PhaseType.PLAN);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("question", question);
            data.put("displayName", planner.displayName());
            List<Map<String, Object>> memberList = config.getMembers().stream()
                    .filter(m -> !m.agentId().equals(planner.agentId()) || config.getMembers().size() == 1)
                    .map(m -> {
                        Map<String, Object> md = new LinkedHashMap<>();
                        md.put("agentId", m.agentId());
                        md.put("displayName", m.displayName());
                        md.put("capabilities", (GroupHumanTasks.isHuman(m) ? HUMAN_PLANNER_NOTE : "") + (m.role() != null ? m.role() : ""));
                        return md;
                    }).collect(Collectors.toList());
            data.put("members", memberList);

            String planInput;
            try {
                planInput = templatingEngine.processTemplate(planTemplate, data, ITemplatingEngine.TemplateMode.TEXT);
            } catch (ITemplatingEngine.TemplateEngineException e) {
                planInput = "Decompose this goal into tasks for your team: " + question;
            }

            TranscriptEntry planEntry = memberTurnExecutor.executeAgentTurn(planner, gc, planInput, protocol, phaseIdx, phase, null, listener);
            gc.getTranscript().add(planEntry);

            if (listener != null) {
                // Through `of`, so a planner turn that failed or timed out says so
                // (with no content) instead of reading as an empty contribution.
                listener.onSpeakerComplete(GroupConversationEventSink.SpeakerCompleteEvent.of(planEntry, phaseIdx, phase.name(), null, null));
            }

            // Parse the plan output
            List<TaskListParser.ParsedTask> parsedTasks = TaskListParser.parse(planEntry.content(), config.getMembers());

            for (int i = 0; i < parsedTasks.size(); i++) {
                TaskListParser.ParsedTask pt = parsedTasks.get(i);
                TaskItem task = new TaskItem(pt.subject(), pt.description(), pt.priority());
                gc.getTaskList().addTask(task);

                // I18: under a BID-mode default, planned tasks stay unassigned for
                // the execution wave's auction (the planner cannot know members'
                // actual fit or load — that is the point of bidding).
                if (TaskBidEngine.effectiveMode(null, config) == AgentGroupConfiguration.AssignmentMode.BID) {
                    LOGGER.debugf("Planned task '%s' is BID-mode — left for the execution wave's auction", pt.subject());
                    continue;
                }

                // Resolve assignment — null-safe (C4 fix)
                String agentId = TaskListParser.resolveAgent(pt.assignedTo(), config.getMembers());
                if (agentId == null) {
                    agentId = TaskListParser.roundRobinAssign(i, config.getMembers());
                    LOGGER.debugf("Could not resolve assignee '%s', round-robin assigning to %s", pt.assignedTo(), agentId);
                }
                if (agentId != null) {
                    GroupMember member = findMember(config.getMembers(), agentId);
                    String displayName = member != null ? member.displayName() : agentId;
                    gc.getTaskList().assignTask(task.id(), agentId, displayName);
                } else {
                    LOGGER.warnf("Task '%s' has no assignable agent, will be skipped during execution", pt.subject());
                }
            }
        }

        // Validate no circular dependencies (covers both pre-configured and LLM-planned
        // paths)
        List<String> cycles = gc.getTaskList().detectCycles();
        if (!cycles.isEmpty()) {
            throw new GroupDiscussionException(
                    "Circular task dependencies detected: " + String.join(" → ", cycles));
        }

        // Emit task plan event
        if (listener != null) {
            List<GroupConversationEventSink.TaskSummary> summaries = gc.getTaskList().all().stream()
                    .map(t -> new GroupConversationEventSink.TaskSummary(t.id(), t.subject(), t.assignedDisplayName(), t.priority()))
                    .toList();
            listener.onTaskPlanCreated(new GroupConversationEventSink.TaskPlanCreatedEvent(summaries, preConfigured));
        }
    }

    /**
     * EXECUTE phase: Run each assigned task by sending it to the responsible
     * agent's pipeline. Tasks for different agents execute in parallel; tasks for
     * the same agent execute sequentially within a single CompletableFuture.
     */
    public void executeTaskExecutionPhase(GroupConversation gc, AgentGroupConfiguration config,
                                          DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                          GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {
        executeTaskExecutionPhase(gc, config, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns, true);
    }

    /**
     * As above. {@code allowHumanPause} decides whether the loop may pause for a
     * HUMAN-assigned task once no agent task is left ({@link GroupHumanTasks}); a
     * VERIFY rework passes {@code false}, because a pause from inside VERIFY would
     * replay the whole verification pass on resume.
     */
    public void executeTaskExecutionPhase(GroupConversation gc, AgentGroupConfiguration config,
                                          DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                          GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns,
                                          boolean allowHumanPause)
            throws GroupDiscussionException {

        if ((gc.getTaskList() == null || gc.getTaskList().isEmpty())
                && ((config.getTasks() != null && !config.getTasks().isEmpty()) || splitEnabled(config))) {
            // A CUSTOM group with an EXECUTE phase and configured tasks (or a
            // documentSplit) but no PLAN phase: only PLAN used to turn config.tasks into
            // the task list, so the configured work silently never ran. Materialize it
            // here — the same code path PLAN uses for pre-configured tasks.
            PlannedTasks planned = plannedTasks(gc, config, protocol, phaseIdx, phase);
            if (!planned.definitions().isEmpty()) {
                LOGGER.infof("EXECUTE phase '%s' runs without a preceding PLAN — materializing the %d configured tasks", phase.name(),
                        planned.definitions().size());
                materializeTasks(gc, config, planned.definitions(), planned.chapters(), phaseIdx, phase);
                List<String> cycles = gc.getTaskList().detectCycles();
                if (!cycles.isEmpty()) {
                    throw new GroupDiscussionException("Circular task dependencies detected: " + String.join(" → ", cycles));
                }
            }
        }
        if (gc.getTaskList() == null || gc.getTaskList().isEmpty()) {
            LOGGER.warn("EXECUTE phase: no tasks to execute");
            return;
        }

        // Resolve HITL TASK-level flag locally (not available from executeDiscussion
        // scope)
        boolean taskLevelHitl = config.getHitlConfig() != null
                && config.getHitlConfig().getGranularity() == HitlGranularity.TASK;

        // Note: unlike executeParallelPhase, no transcript snapshot is needed here
        // because agents receive task-specific input via buildTaskExecutionInput(),
        // not transcript context.

        List<GroupDiscussionException> errors = Collections.synchronizedList(new ArrayList<>());
        // WP 3.3: the documentSplit's unit failure policy and cost bound for chapter
        // tasks, and the chapters that failed under onUnitFailure=FAIL.
        final EffectiveDocumentSplit unitPolicy = effectiveSplit(config);
        List<GroupDiscussionException> unitFailures = Collections.synchronizedList(new ArrayList<>());
        int maxWaves = 100; // safety cap to prevent infinite loops
        final SharedTaskList taskList = gc.getTaskList();

        // Wave loop: re-query executable tasks after each wave completes.
        // Tasks that become executable when their dependencies finish are picked up
        // in the next wave. This handles dependsOn chains across any depth.
        for (int wave = 0; wave < maxWaves; wave++) {
            // NEW-3: Check control token at top of wave loop
            var token = discussionControls.get(gc.getId());
            if (token != null && token.isCancelled()) {
                LOGGER.infof("EXECUTE wave loop cancelled via control token at wave %d", wave);
                break;
            }

            // I1: checked before each wave — a wave already in flight may still
            // overshoot the ceiling, which is accepted (see GroupCostLedger's Javadoc).
            if (GroupCostLedger.enforceCeiling(gc, protocol, phaseIdx, phase)) {
                break;
            }

            // I18: announce-bid-award for this wave's unassigned BID-mode tasks —
            // runs before the grouping below so awarded tasks join the same wave.
            runBidRoundIfNeeded(gc, config, phase, protocol, question, phaseIdx, listener, turnCounter, maxTurns);

            Map<String, List<TaskItem>> tasksByAgent = gc.getTaskList().findExecutableTasks().stream()
                    .filter(t -> t.assignedAgentId() != null)
                    // A person never sits inside a wave: HUMAN-assigned tasks pause
                    // one at a time once the agents are done (GroupHumanTasks).
                    .filter(t -> !GroupHumanTasks.isHumanAssignee(config, t.assignedAgentId()))
                    .collect(Collectors.groupingBy(TaskItem::assignedAgentId));

            if (tasksByAgent.isEmpty()) {
                var humanTurn = allowHumanPause ? nextHumanTurn(gc, config, question, phase, turnCounter, maxTurns) : null;
                if (humanTurn != null) {
                    throw humanTurn;
                }
                if (wave == 0) {
                    LOGGER.warn("EXECUTE phase: no assigned tasks found");
                }
                break; // no more executable tasks — all waves complete
            }

            // WP 3.2: while a documentSplit is enabled, at most maxParallelUnits members
            // work at once; the others' tasks stay ASSIGNED for the next wave. The wave
            // budget below is computed from the members kept.
            tasksByAgent = boundParallelMembers(tasksByAgent, parallelUnitCap(config));

            LOGGER.debugf("EXECUTE phase wave %d: %d agents, %d tasks",
                    wave + 1, tasksByAgent.size(),
                    tasksByAgent.values().stream().mapToInt(List::size).sum());

            // Cooperative cancellation for this wave's member turns: cancel(true) on
            // the futures below does NOT interrupt their bodies, so aborting the wave
            // has to signal through this token instead.
            var cancellation = new MemberTurnCancellation();

            // Execute agents in parallel, tasks per agent sequentially
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            // Task workers are a further fan-out of their own; without this every
            // task wave loses ${caller:...}.
            final var waveCaller = callerIdentityContext.callerForStartedTurn();

            for (Map.Entry<String, List<TaskItem>> agentEntry : tasksByAgent.entrySet()) {
                String agentId = agentEntry.getKey();
                List<TaskItem> agentTasks = agentEntry.getValue();
                GroupMember member = findMemberIncludingDynamic(config.getMembers(), gc, agentId);

                if (member == null) {
                    LOGGER.warnf("Task assigned to unknown agent '%s', skipping", agentId);
                    continue;
                }

                CompletableFuture<Void> future = CompletableFuture.runAsync(callerIdentityContext.withIdentity(waveCaller, () -> {
                    for (TaskItem task : agentTasks) {
                        // WP 3.3: the task's chapter when the documentSplit filed it; null
                        // for any other task, which runs exactly as before.
                        final ChapterTask chapter = taskList.chapterOf(task.id());
                        // The member's spend before a chapter's turn; NaN when not yet taken
                        // or already charged. Read by the failure path below, so spend a
                        // turn recorded before it threw still counts against the chapter.
                        double spentBefore = Double.NaN;
                        try {
                            // A member that verifies is not asked to do a task whose own
                            // text does not verify for it. That is no failure of the member:
                            // the task fails, with no turn taken, no speaker events, and no
                            // ABORT of the discussion.
                            var records = taskRecords(member.agentId(), gc, config);
                            if (!records.showsTask(task)) {
                                synchronized (taskList) {
                                    if (cancellation.isCancelled()) {
                                        break;
                                    }
                                    synchronized (gc.getTranscript()) {
                                        gc.getTranscript().add(new TranscriptEntry(member.agentId(), member.displayName(), null, phaseIdx,
                                                phase.name(), TranscriptEntryType.SKIPPED, Instant.now(), UNVERIFIED_TASK_REASON, null));
                                    }
                                    taskList.failTask(task.id(), "No result: " + UNVERIFIED_TASK_REASON);
                                    if (chapter != null) {
                                        taskList.updateChapter(task.id(), c -> c.withGap(ChapterResults.GAP_UNVERIFIED));
                                    }
                                }
                                continue;
                            }

                            // WP 3.3: the SUMMARY cache. The key is computed once, before the
                            // turn, and serves both the lookup and the store. Looked up only
                            // on a first attempt: a rework (or a rejected approval) would get
                            // back the very result that was not accepted. Store I/O stays
                            // outside the task-list monitor.
                            // The key covers the member's whole task input (the question,
                            // dependency results and the task text), not the chapter text
                            // alone: another discussion's question must not hit this entry.
                            String taskInput = buildTaskExecutionInput(task, question, phase, gc, records);
                            SummaryCacheKey cacheKey = chapter != null && summaryCache != null
                                    ? summaryCache.keyFor(member, chapter, task, taskInput).orElse(null)
                                    : null;
                            if (cacheKey != null && mayUseCachedResult(taskList, task)) {
                                var cached = summaryCache.find(gc, task, cacheKey);
                                if (cached.isPresent()) {
                                    Metrics.counter(METER_CHAPTER_CACHE_HIT).increment();
                                } else {
                                    Metrics.counter(METER_CHAPTER_CACHE_MISS).increment();
                                }
                                if (cached.isPresent()) {
                                    if (!completeFromCache(gc, task, chapter, member, cached.get(), cancellation,
                                            taskLevelHitl && phase.requiresApproval(), phaseIdx, phase)) {
                                        break;
                                    }
                                    continue;
                                }
                            }

                            // Claim the turn budget and the task itself under the task-list
                            // monitor, together with the cancellation check. Atomically,
                            // because (a) N agent threads racing a check-then-act on the
                            // counter would overshoot maxTurns by up to N-1 LLM calls and
                            // (b) a task must never flip to IN_PROGRESS after an aborting
                            // orchestrator swept the list — that would strand it forever.
                            synchronized (taskList) {
                                if (cancellation.isCancelled() || !reserveTurn(turnCounter, maxTurns)) {
                                    break;
                                }
                                taskList.startTask(task.id());
                            }

                            if (listener != null) {
                                listener.onSpeakerStart(new GroupConversationEventSink.SpeakerStartEvent(
                                        member.agentId(), member.displayName(), phaseIdx, phase.name()));
                            }

                            // Build task-specific input from the records as the member may
                            // see them.
                            // A task with file parts sends exactly those parts on its turn
                            // (and not the discussion-wide set); one without keeps today's
                            // call.
                            // WP 3.3: one member runs its tasks one after another, so what its
                            // ledger entries grew by during the turn is this chapter's cost.
                            spentBefore = chapter != null ? memberSpend(gc, member.agentId()) : Double.NaN;
                            TranscriptEntry entry = task.attachments().isEmpty()
                                    ? memberTurnExecutor.executeAgentTurn(member, gc, taskInput, protocol, phaseIdx, phase, null, listener,
                                            cancellation)
                                    : memberTurnExecutor.executeTaskTurn(member, gc, taskInput, protocol, phaseIdx, phase, listener,
                                            cancellation, task.attachments());

                            // The orchestrator owns the group document from the moment it
                            // cancels this wave: publish the result only if the wave is
                            // still live, again under the task-list monitor so the reset
                            // sweep cannot interleave. Lock order is always taskList →
                            // transcript.
                            boolean producedNothing;
                            boolean completed = false;
                            UnitDecision decision = UnitDecision.NONE;
                            synchronized (taskList) {
                                if (cancellation.isCancelled()) {
                                    break;
                                }
                                synchronized (gc.getTranscript()) {
                                    gc.getTranscript().add(entry);
                                }
                                if (chapter != null) {
                                    chargeChapter(gc, task, memberSpend(gc, member.agentId()) - spentBefore, unitPolicy, phaseIdx, phase);
                                    spentBefore = Double.NaN;
                                }

                                // A member that was skipped (timed out, unavailable, paused
                                // for HITL under onAgentFailure=SKIP) or errored produced no
                                // result: the task FAILS. Completing it with a null result
                                // unblocked its dependents, which then ran without the output
                                // they depend on, and sent a "(no result)" task to VERIFY.
                                producedNothing = hasNoTaskResult(entry);
                                if (producedNothing) {
                                    taskList.failTask(task.id(), noResultReason(entry));
                                    if (chapter != null) {
                                        // WP 3.3: a chapter follows the unit failure policy, not
                                        // onAgentFailure: retry once elsewhere, then a gap or FAIL.
                                        decision = applyUnitFailure(gc, config, task, member, whyNoResult(entry), unitPolicy, unitFailures,
                                                phaseIdx, phase);
                                    } else if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT) {
                                        // The wave controller only stops on a recorded error. Without
                                        // one it re-queries the list and runs the still-ASSIGNED tasks
                                        // in the next wave although the policy says ABORT.
                                        errors.add(new GroupDiscussionException(noResultReason(entry)));
                                    }
                                } else if (taskLevelHitl && phase.requiresApproval()) {
                                    // HITL TASK-level: submit for approval only when BOTH
                                    // taskLevelHitl AND this phase requires approval. Otherwise
                                    // auto-complete. Without this check, TASK_FORCE phases
                                    // (requiresApproval=false) strand tasks in AWAITING_APPROVAL.
                                    taskList.submitForApproval(task.id(), entry.content());
                                } else {
                                    taskList.completeTask(task.id(), entry.content());
                                    completed = true;
                                }
                            }

                            // WP 3.3: a completed chapter is cached for the next identical run
                            // — outside the monitor, and never failing the task.
                            if (completed && cacheKey != null) {
                                summaryCache.store(gc, task, cacheKey, entry.content());
                            }

                            if (listener != null) {
                                // Through `of`: a task turn that failed, timed out or was skipped
                                // carries its outcome, so a client does not read the contentless
                                // completion as the member abstaining.
                                listener.onSpeakerComplete(
                                        GroupConversationEventSink.SpeakerCompleteEvent.of(entry, phaseIdx, phase.name(), null, null));
                            }
                            if (decision == UnitDecision.FAIL) {
                                break;
                            }
                            if (producedNothing && chapter == null && protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT) {
                                break;
                            }

                        } catch (MemberTurnCancelledException e) {
                            // Wave aborted while this turn was waiting — leave the group
                            // document alone; the reset sweep reclaims the task.
                            break;
                        } catch (GroupDiscussionException e) {
                            // Quota errors are non-retryable — abort all tasks immediately.
                            // Checked before the cancellation guard so a quota breach is still
                            // reported even when the wave is already unwinding.
                            if (e.getCause() instanceof QuotaRefusal) {
                                errors.add(e);
                                return; // exit the entire agent's CompletableFuture
                            }
                            // The check AND the write go under the monitor, exactly like the
                            // success path above.
                            //
                            // The tempting argument for reading the token unlocked is that
                            // abortWave is cancel() THEN allOf(futures).get(...), so the reset
                            // sweep cannot begin until every worker has returned. That argument
                            // does NOT hold: the join is bounded by
                            // memberTurnCancelDrainSeconds and proceeds to
                            // resetStrandedInProgressTasks on timeout — and that timeout is
                            // reachable, because a member parked in tryResolveMemberToolPause
                            // or in a nested GROUP discuss() never observes the token (see
                            // memberTurnCancelDrainSeconds). A late failure write can
                            // therefore race the sweep, marking a task FAILED that the sweep
                            // just reset and appending an error entry to a finished wave.
                            // Only the monitor orders the two. Lock order: taskList -> transcript.
                            boolean recorded;
                            UnitDecision decision = UnitDecision.NONE;
                            synchronized (taskList) {
                                recorded = !cancellation.isCancelled();
                                if (recorded) {
                                    // WP 3.3: a chapter's failure is the unit failure policy's to
                                    // judge, so it is not recorded as an error of the wave.
                                    recordTaskFailure(gc, config, task, member, e.getMessage(), phaseIdx, phase,
                                            chapter != null ? new ArrayList<>() : errors, e);
                                    if (chapter != null) {
                                        // A turn that recorded its cost and then threw (ABORT) still
                                        // spent it: charge the chapter before the retry is decided,
                                        // or a capped chapter would get a second paid attempt.
                                        if (!Double.isNaN(spentBefore)) {
                                            chargeChapter(gc, task, memberSpend(gc, member.agentId()) - spentBefore, unitPolicy, phaseIdx, phase);
                                            spentBefore = Double.NaN;
                                        }
                                        decision = applyUnitFailure(gc, config, task, member, GAP_TURN_FAILED, unitPolicy, unitFailures, phaseIdx,
                                                phase);
                                    }
                                }
                            }
                            if (!recorded) {
                                break; // no writes after the orchestrator gave up on this wave
                            }
                            // Outside the monitor: the listener is an SSE sink, and holding
                            // taskList across a client write would stall sibling workers. The
                            // success path emits its event outside the lock for the same reason.
                            notifyTaskFailure(listener, member, e.getMessage(), phaseIdx, phase);
                            if (decision == UnitDecision.FAIL) {
                                break;
                            }
                            if (chapter == null && protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT) {
                                break;
                            }
                        } catch (IllegalStateException e) {
                            // H5 fix: catch status transition errors (e.g., double completion)
                            LOGGER.warnf("Task state error for task %s: %s", task.id(), e.getMessage());
                            boolean recorded;
                            UnitDecision decision = UnitDecision.NONE;
                            synchronized (taskList) { // see the reasoning above
                                recorded = !cancellation.isCancelled();
                                if (recorded) {
                                    recordTaskFailure(gc, config, task, member, e.getMessage(), phaseIdx, phase,
                                            chapter != null ? new ArrayList<>() : errors, new GroupDiscussionException(e.getMessage(), e));
                                    if (chapter != null) {
                                        decision = applyUnitFailure(gc, config, task, member, GAP_TURN_FAILED, unitPolicy, unitFailures, phaseIdx,
                                                phase);
                                    }
                                }
                            }
                            if (!recorded) {
                                break;
                            }
                            notifyTaskFailure(listener, member, e.getMessage(), phaseIdx, phase);
                            if (decision == UnitDecision.FAIL) {
                                break;
                            }
                        }
                    }
                }), executorService);
                futures.add(future);
            }

            // Wait for this wave. The budget is per-member-turn × the longest task
            // chain one agent holds, and the per-turn figure comes from
            // parallelBatchBudgetSeconds — NOT from a bare agentTimeoutSeconds.
            //
            // A bare timeout was wrong in both directions. It ignored retries, so
            // under onAgentFailure=RETRY a member legitimately consuming
            // timeout × (maxRetries + 1) blew a deadline sized for one attempt and
            // the wave aborted mid-flight; and it carried no setup grace, so even
            // with one task and no retries the orchestrator's clock (armed at
            // dispatch) could expire while the member was still inside its own
            // budget, because a member turn reaches responseFuture.get() only after
            // agent lookup, conversation start and attachment grants. That is the
            // exact defect PARALLEL_BATCH_GRACE_FLOOR_SECONDS exists to prevent, and
            // both the debate batch (PhaseExecutionEngine) and the bid round below
            // already size themselves this way.
            int maxTasksPerAgent = tasksByAgent.values().stream().mapToInt(List::size).max().orElse(1);
            long waveBudgetSeconds = waveBudgetSeconds(protocol, maxTasksPerAgent);
            try {
                var allOf = CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
                // NEW-3: Register the blocking future so IMMEDIATE cancel can interrupt.
                // Re-check the signal AFTER registering: a CANCEL_IMMEDIATE that landed
                // while this future was being built cancelled only the previous handle,
                // so cancel it here too — otherwise the wave blocks in get() until the
                // timeout despite the cancel already having been requested.
                if (token != null) {
                    token.setActiveFuture(allOf);
                    if (token.isCancelled()) {
                        allOf.cancel(true);
                    }
                }
                allOf.get(waveBudgetSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                LOGGER.warnf("Task execution timed out for group %s (wave %d)",
                        LogSanitizer.sanitize(gc.getGroupId()), wave + 1);
                abortWave(gc, futures, cancellation, "wave timeout");
                break;
            } catch (CancellationException e) {
                // R2: CANCEL_IMMEDIATE fires allOf.cancel(true) → CancellationException.
                // allOf.cancel does not propagate to the source futures — and cancelling
                // those would not stop their bodies either — so abort cooperatively.
                LOGGER.infof("Wave cancelled via CANCEL_IMMEDIATE for group %s (wave %d)",
                        LogSanitizer.sanitize(gc.getGroupId()), wave + 1);
                abortWave(gc, futures, cancellation, "wave cancellation");
                break;
            } catch (ExecutionException | InterruptedException e) {
                LOGGER.warnf("Task execution error for group %s: %s",
                        LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(e.getMessage()));
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                abortWave(gc, futures, cancellation, "wave error");
                break;
            }

            // Quota errors always abort, regardless of onAgentFailure policy
            for (GroupDiscussionException error : errors) {
                if (error.getCause() instanceof QuotaRefusal) {
                    throw error;
                }
            }

            // WP 3.3: a chapter that failed under onUnitFailure=FAIL ends the
            // discussion, whatever onAgentFailure says.
            if (!unitFailures.isEmpty()) {
                throw unitFailures.getFirst();
            }

            // If ABORT policy and there were errors, stop further waves
            if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT && !errors.isEmpty()) {
                throw errors.getFirst();
            }

            if (turnCounter.get() >= maxTurns) {
                break;
            }
        }

        // Final error propagation after all waves (ABORT policy)
        if (!unitFailures.isEmpty()) {
            throw unitFailures.getFirst();
        }
        if (protocol.onAgentFailure() == ProtocolConfig.MemberFailurePolicy.ABORT && !errors.isEmpty()) {
            throw errors.getFirst();
        }
    }

    /**
     * The tasks a discussion files without LLM planning: the group's configured
     * {@code tasks}, then the {@code documentSplit}'s chapter tasks in document
     * order (WP 3.2). The split's notes (why it did not run, what was merged, the
     * cost estimate) go to the transcript.
     *
     * @throws GroupDiscussionException
     *             when the split refuses the run — before any task is filed
     */
    List<TaskDefinition> taskDefinitions(GroupConversation gc, AgentGroupConfiguration config, ProtocolConfig protocol, int phaseIdx,
                                         DiscussionPhase phase)
            throws GroupDiscussionException {
        return plannedTasks(gc, config, protocol, phaseIdx, phase).definitions();
    }

    /**
     * The tasks to file, and which of them are chapter tasks (WP 3.3).
     *
     * @param definitions
     *            the configured tasks, then the chapter tasks in document order
     * @param chapters
     *            index in {@code definitions} → that chapter task's place in the
     *            document
     */
    record PlannedTasks(List<TaskDefinition> definitions, Map<Integer, DocumentSplitSource.Chapter> chapters) {
        PlannedTasks {
            definitions = List.copyOf(definitions);
            chapters = Map.copyOf(chapters);
        }
    }

    /** As {@link #taskDefinitions}, with the chapter tasks marked. */
    PlannedTasks plannedTasks(GroupConversation gc, AgentGroupConfiguration config, ProtocolConfig protocol, int phaseIdx,
                              DiscussionPhase phase)
            throws GroupDiscussionException {
        List<TaskDefinition> definitions = new ArrayList<>();
        if (config.getTasks() != null) {
            definitions.addAll(config.getTasks());
        }
        DocumentSplitSource.Outcome split;
        if (documentSplitSource != null) {
            try {
                split = documentSplitSource.plan(gc, config, protocol);
            } catch (GroupDiscussionException refused) {
                // The refusal ends the discussion; the transcript says why.
                synchronized (gc.getTranscript()) {
                    gc.getTranscript().add(new TranscriptEntry("system", "System", null, phaseIdx, phase.name(), TranscriptEntryType.ERROR,
                            Instant.now(), refused.getMessage(), null));
                }
                throw refused;
            }
        } else if (splitEnabled(config)) {
            split = DocumentSplitSource.Outcome.note("Document split did not run: no document service is available.");
        } else {
            split = DocumentSplitSource.Outcome.OFF;
        }
        for (String note : split.notes()) {
            synchronized (gc.getTranscript()) {
                gc.getTranscript().add(new TranscriptEntry("system", "System", note, phaseIdx, phase.name(), TranscriptEntryType.PLAN,
                        Instant.now(), null, null));
            }
        }
        Map<Integer, DocumentSplitSource.Chapter> chapters = new LinkedHashMap<>();
        for (int i = 0; i < split.chapters().size(); i++) {
            chapters.put(definitions.size() + i, split.chapters().get(i));
        }
        definitions.addAll(split.tasks());
        return new PlannedTasks(definitions, chapters);
    }

    /** Whether the group's {@code documentSplit} is switched on. */
    static boolean splitEnabled(AgentGroupConfiguration config) {
        return config.getDocumentSplit() != null && Boolean.TRUE.equals(config.getDocumentSplit().enabled());
    }

    /**
     * How many members an EXECUTE wave runs at once: {@code maxParallelUnits} while
     * the group's {@code documentSplit} is enabled, otherwise unbounded (0).
     */
    static int parallelUnitCap(AgentGroupConfiguration config) {
        if (!splitEnabled(config)) {
            return 0;
        }
        return EffectiveDocumentSplit.resolve(config.getDocumentSplit(), null).maxParallelUnits();
    }

    /**
     * Keeps the first {@code cap} members of a wave — those holding the earliest
     * task (lowest priority value, then member id) — so chapters run in document
     * order. A cap of 0 or below, or a wave within it, is returned unchanged.
     */
    static Map<String, List<TaskItem>> boundParallelMembers(Map<String, List<TaskItem>> tasksByAgent, int cap) {
        if (cap <= 0 || tasksByAgent.size() <= cap) {
            return tasksByAgent;
        }
        Map<String, List<TaskItem>> kept = new LinkedHashMap<>();
        tasksByAgent.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, List<TaskItem>>>comparingInt(
                        e -> e.getValue().stream().mapToInt(TaskItem::priority).min().orElse(Integer.MAX_VALUE))
                        .thenComparing(Map.Entry::getKey))
                .limit(cap)
                .forEach(e -> kept.put(e.getKey(), e.getValue()));
        return kept;
    }

    // ==================== WP 3.3 — chapter results ====================

    /**
     * Why a chapter's turn failed, in the engine's words (never exception text).
     */
    static final String GAP_TURN_FAILED = "the member's turn failed";

    /** The transcript note of a chapter completed from the SUMMARY cache. */
    static final String NOTE_FROM_CACHE = "Chapter %s: result reused from the document's summary cache — no member turn.";

    /** The transcript note of a chapter handed to another member. */
    static final String NOTE_RETRIED = "Chapter %s is retried on %s: %s.";

    /** The transcript note of a chapter that reached its cost bound. */
    static final String NOTE_CAPPED = "Chapter %s reached documentSplit.maxCostPerUnit (%s; spent %s): it gets no further attempt.";

    /** What the unit failure policy decided for a failed chapter. */
    enum UnitDecision {
        /** Not a failure the policy judged. */
        NONE,
        /** Handed to another member for its one retry. */
        RETRIED,
        /** Recorded as a gap the merge names. */
        GAP,
        /** {@code onUnitFailure=FAIL}: the discussion ends. */
        FAIL
    }

    /** The group's {@code documentSplit}, resolved. */
    private EffectiveDocumentSplit effectiveSplit(AgentGroupConfiguration config) {
        return documentSplitSource != null
                ? documentSplitSource.effective(config)
                : EffectiveDocumentSplit.resolve(config != null ? config.getDocumentSplit() : null, null);
    }

    /**
     * Whether a cached result may stand in for {@code task}'s turn: only on its
     * first attempt. A rework carries the verifier's feedback (and a rejected
     * approval the reviewer's) — the cache would hand back the very result that was
     * not accepted.
     */
    static boolean mayUseCachedResult(SharedTaskList taskList, TaskItem task) {
        return taskList.reworkCount(task.id()) == 0 && (task.verificationNote() == null || task.verificationNote().isBlank());
    }

    /**
     * Completes {@code task} with a result from the SUMMARY cache: no turn is
     * reserved and no member runs. The result goes into the transcript as the
     * member's own entry — it is that member agent's text from an earlier run of
     * the same version, model, instruction and pages — signed as the engine signs
     * any entry of the member, so the merge and VERIFY read it like a fresh one.
     *
     * @return {@code false} when the wave was cancelled first
     */
    private boolean completeFromCache(GroupConversation gc, TaskItem task, ChapterTask chapter, GroupMember member, String cached,
                                      MemberTurnCancellation cancellation, boolean submitForApproval, int phaseIdx, DiscussionPhase phase) {
        TranscriptEntry entry = memberTurnExecutor.sign(gc, new TranscriptEntry(member.agentId(), member.displayName(), cached, phaseIdx,
                phase.name(), TranscriptEntryType.TASK_RESULT, Instant.now(), null, null));
        SharedTaskList taskList = gc.getTaskList();
        synchronized (taskList) {
            if (cancellation.isCancelled()) {
                return false;
            }
            taskList.startTask(task.id());
            synchronized (gc.getTranscript()) {
                gc.getTranscript().add(new TranscriptEntry("system", "System", NOTE_FROM_CACHE.formatted(chapter.label()), phaseIdx, phase.name(),
                        TranscriptEntryType.PLAN, Instant.now(), null, null));
                gc.getTranscript().add(entry);
            }
            if (submitForApproval) {
                taskList.submitForApproval(task.id(), cached);
            } else {
                taskList.completeTask(task.id(), cached);
            }
        }
        return true;
    }

    /**
     * What a member has spent in this discussion so far: its ledger entry and those
     * of its retired or nested conversations ({@code <agentId>:<conversationId>}).
     */
    static double memberSpend(GroupConversation gc, String agentId) {
        double spent = 0.0;
        if (agentId == null || gc.getMemberCosts() == null) {
            return spent;
        }
        String prefix = agentId + ":";
        for (Map.Entry<String, Double> cost : gc.getMemberCosts().entrySet()) {
            Double value = cost.getValue();
            if (value != null && Double.isFinite(value) && (cost.getKey().equals(agentId) || cost.getKey().startsWith(prefix))) {
                spent += value;
            }
        }
        return spent;
    }

    /**
     * Adds a turn's cost to its chapter (WP 3.3, {@code maxCostPerUnit}). A chapter
     * whose spend over every attempt reaches the bound gets no further attempt — no
     * retry on another member, no rework — and the transcript says so; a result the
     * turn produced is kept, since it is paid for. Called under the task-list
     * monitor.
     */
    private void chargeChapter(GroupConversation gc, TaskItem task, double delta, EffectiveDocumentSplit policy, int phaseIdx,
                               DiscussionPhase phase) {
        SharedTaskList taskList = gc.getTaskList();
        ChapterTask before = taskList.chapterOf(task.id());
        if (before == null) {
            return;
        }
        // Decimal, so 0.35 + 0.05 reaches a bound of 0.40 exactly instead of falling a
        // rounding error short of it.
        BigDecimal total = BigDecimal.valueOf(before.spentUsd()).add(BigDecimal.valueOf(Double.isFinite(delta) ? Math.max(0.0, delta) : 0.0));
        double spent = total.doubleValue();
        double cap = policy.maxCostPerUnit();
        boolean reached = cap > 0 && total.compareTo(BigDecimal.valueOf(cap)) >= 0;
        taskList.updateChapter(task.id(), c -> c.withSpent(spent, reached));
        if (reached && !before.capped()) {
            Metrics.counter(METER_CHAPTER_CAPPED).increment();
            synchronized (gc.getTranscript()) {
                gc.getTranscript().add(new TranscriptEntry("system", "System",
                        NOTE_CAPPED.formatted(before.label(), DocumentSplitEstimator.formatUsd(cap), DocumentSplitEstimator.formatUsd(spent)),
                        phaseIdx, phase.name(), TranscriptEntryType.PLAN, Instant.now(), null, null));
            }
        }
    }

    /**
     * The unit failure policy (WP 3.3) for a chapter task that just failed: one
     * retry on another member when {@code retryOnOtherMember} (never for a chapter
     * that reached {@code maxCostPerUnit}, and never twice), then a gap the merge
     * names ({@code NOTE_GAP}) or the end of the discussion ({@code FAIL}). A
     * VERIFY rejection never comes here — {@code maxReworks} governs those — so
     * neither counts against the other. Called under the task-list monitor, with
     * the task already FAILED.
     *
     * @param why
     *            the engine's reason, safe to show to a model and in the answer
     */
    private UnitDecision applyUnitFailure(GroupConversation gc, AgentGroupConfiguration config, TaskItem task, GroupMember member, String why,
                                          EffectiveDocumentSplit policy, List<GroupDiscussionException> unitFailures, int phaseIdx,
                                          DiscussionPhase phase) {
        SharedTaskList taskList = gc.getTaskList();
        ChapterTask chapter = taskList.chapterOf(task.id());
        if (chapter == null) {
            return UnitDecision.NONE;
        }
        if (policy.retryOnOtherMember() && !chapter.retried() && !chapter.capped()) {
            GroupMember other = otherTaker(config, gc, member.agentId(), policy);
            if (other != null) {
                taskList.reassignFailed(task.id(), other.agentId(), other.displayName() != null ? other.displayName() : other.agentId(), null);
                taskList.updateChapter(task.id(), ChapterTask::withRetried);
                Metrics.counter(METER_CHAPTER_RETRIED).increment();
                synchronized (gc.getTranscript()) {
                    gc.getTranscript().add(new TranscriptEntry("system", "System",
                            NOTE_RETRIED.formatted(chapter.label(), PeerContentGuard.speaker(other.displayName()), why), phaseIdx, phase.name(),
                            TranscriptEntryType.PLAN, Instant.now(), null, null));
                }
                return UnitDecision.RETRIED;
            }
        }
        String reason = chapter.capped()
                ? "its cost reached documentSplit.maxCostPerUnit (" + DocumentSplitEstimator.formatUsd(policy.maxCostPerUnit()) + ")"
                : why;
        taskList.updateChapter(task.id(), c -> c.withGap(reason));
        Metrics.counter(METER_CHAPTER_GAP).increment();
        if (policy.onUnitFailure() == EffectiveDocumentSplit.UnitFailure.FAIL) {
            unitFailures.add(new GroupDiscussionException("Document split: chapter %s (pages %s) was not summarized — %s — and "
                    .formatted(chapter.label(), chapter.pages(), reason) + "documentSplit.onUnitFailure is FAIL"));
            return UnitDecision.FAIL;
        }
        return UnitDecision.GAP;
    }

    /**
     * The member a failed chapter is retried on: the next of the split's takers
     * after {@code failedAgentId} (round the list), never the same member and never
     * a HUMAN one; {@code null} when there is no other.
     */
    private GroupMember otherTaker(AgentGroupConfiguration config, GroupConversation gc, String failedAgentId, EffectiveDocumentSplit policy) {
        List<String> takers = DocumentSplitSource.takers(config, policy);
        if (takers.isEmpty()) {
            return null;
        }
        int at = takers.indexOf(failedAgentId);
        for (int step = 1; step <= takers.size(); step++) {
            String candidate = takers.get(((at < 0 ? -1 : at) + step) % takers.size());
            if (!candidate.equals(failedAgentId)) {
                return findMemberIncludingDynamic(config.getMembers(), gc, candidate);
            }
        }
        return null;
    }

    /** Why a turn produced no result, without the "No result: " prefix. */
    private static String whyNoResult(TranscriptEntry entry) {
        return entry != null && entry.errorReason() != null ? entry.errorReason() : "the member produced no result";
    }

    /**
     * Whether a SYNTHESIS phase of {@code gc} merges its chapters by concatenation
     * — {@code merge.strategy: CONCATENATE} and chapter tasks filed by the split. A
     * discussion whose split did not run synthesizes as usual.
     */
    public boolean concatenatesChapters(GroupConversation gc, AgentGroupConfiguration config) {
        return ChapterResults.present(gc) && ChapterResults.strategy(config) == EffectiveDocumentSplit.MergeStrategy.CONCATENATE;
    }

    /**
     * The SYNTHESIS of a {@code CONCATENATE} merge: every chapter result in
     * document order under its heading, gaps named in place — the engine's entry,
     * made with no model call. The results are read as every reader of the
     * discussion may count them, since the entry is the engine's own text.
     */
    public TranscriptEntry concatenateChapters(GroupConversation gc, AgentGroupConfiguration config, DiscussionPhase phase, int phaseIdx,
                                               GroupDiscussionEventListener listener) {
        List<DocumentMergeBuilder.Unit> units = ChapterResults.units(gc, ChapterResults.forAllReaders(signingGuard, gc, config));
        TranscriptEntry entry = new TranscriptEntry("system", "System", DocumentMergeBuilder.concatenate(units), phaseIdx, phase.name(),
                TranscriptEntryType.SYNTHESIS, Instant.now(), null, null);
        synchronized (gc.getTranscript()) {
            gc.getTranscript().add(entry);
        }
        if (listener != null) {
            listener.onSpeakerStart(new GroupConversationEventSink.SpeakerStartEvent("system", "System", phaseIdx, phase.name()));
            listener.onSpeakerComplete(new GroupConversationEventSink.SpeakerCompleteEvent("system", "System", entry.content(), phaseIdx,
                    phase.name()));
        }
        return entry;
    }

    /** What the planner is told about a HUMAN member, ahead of their role. */
    static final String HUMAN_PLANNER_NOTE = "(human — assign only work that needs a person; slow) ";

    /**
     * Why a task failed without running: its assignee requires peer verification
     * and the task's own text does not verify for it.
     */
    static final String UNVERIFIED_TASK_REASON = "Its task text could not be verified, and this member requires peer verification";

    /**
     * The engine's note for the tasks a verifier that requires peer verification
     * was not given: their text or result does not verify for it.
     */
    static final String UNREADABLE_BY_VERIFIER = "%d task(s) not verified: their text or result could not be verified, "
            + "and the verifier requires peer verification";

    /**
     * The pause for the next executable HUMAN-assigned task, or {@code null} when
     * there is none or the turn budget is spent (a human task is a turn).
     */
    private PhaseExecutionEngine.HumanTurnRequired nextHumanTurn(GroupConversation gc, AgentGroupConfiguration config, String question,
                                                                 DiscussionPhase phase, AtomicInteger turnCounter, int maxTurns) {
        if (maxTurns > 0 && turnCounter.get() >= maxTurns) {
            return null;
        }
        var task = GroupHumanTasks.nextHumanTask(config, gc.getTaskList()).orElse(null);
        GroupMember member = task != null ? findMember(config.getMembers(), task.assignedAgentId()) : null;
        return member != null
                ? GroupHumanTasks.humanTurnFor(member, task,
                        buildTaskExecutionInput(task, question, phase, gc, taskRecords(member.agentId(), gc, config)))
                : null;
    }

    /**
     * Wall-clock budget one EXECUTE wave gets before the orchestrator gives up on
     * the agents still running.
     * <p>
     * Derived from {@link GroupConversationService#parallelBatchBudgetSeconds} —
     * the per-member-turn figure that already accounts for retries and setup grace
     * — multiplied by the longest task chain any single agent holds, since one
     * agent runs its own tasks sequentially.
     * <p>
     * Extracted so the derivation is assertable without timing a real wave. It was
     * previously an inline {@code agentTimeoutSeconds × maxTasksPerAgent}, which
     * under-budgeted a RETRY wave by a factor of {@code maxRetries + 1} and carried
     * no setup grace at all.
     *
     * @param maxTasksPerAgent
     *            the largest number of tasks assigned to one agent in this wave;
     *            values below 1 are treated as 1
     */
    static long waveBudgetSeconds(ProtocolConfig protocol, int maxTasksPerAgent) {
        long perTurn = GroupConversationService.parallelBatchBudgetSeconds(protocol);
        return perTurn * Math.max(1, maxTasksPerAgent);
    }

    /**
     * Atomically reserve one turn from the shared budget.
     * <p>
     * A check-then-act ({@code turnCounter.get() >= maxTurns} followed by
     * {@code incrementAndGet()}) lets all N member threads of a parallel wave pass
     * the check on the last remaining turn and overshoot {@code maxTurns} by up to
     * N-1 LLM calls. The CAS loop below hands out at most {@code maxTurns} turns in
     * total, no matter how many threads race for them.
     * <p>
     * Callers of this method already hold the {@code taskList} monitor (see
     * {@link #executeTaskExecutionPhase}), so this is not itself a source of the
     * race it prevents — it exists because {@code AtomicInteger} alone cannot make
     * "check budget, then claim a task" atomic across threads.
     *
     * @return {@code true} if a turn was reserved, {@code false} if the budget is
     *         exhausted
     */
    public static boolean reserveTurn(AtomicInteger turnCounter, int maxTurns) {
        while (true) {
            int current = turnCounter.get();
            if (current >= maxTurns) {
                return false;
            }
            if (turnCounter.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * Aborts a wave of member turns and reclaims what they left behind.
     * <p>
     * Order matters: signal cooperative cancellation first (the futures' own
     * {@code cancel(true)} would not stop their bodies), then give the member
     * threads a bounded moment to unwind, and only then sweep the task list.
     * Sweeping while a member thread is still running is what strands a task
     * permanently IN_PROGRESS — the thread flips it after the sweep has passed it.
     */
    private void abortWave(GroupConversation gc, List<CompletableFuture<Void>> futures,
                           MemberTurnCancellation cancellation, String cause) {
        cancellation.cancel();
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .get(memberTurnCancelDrainSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            // A turn that has not reached its next await point yet still cannot write:
            // every write is gated on the cancellation token under the task-list monitor.
            LOGGER.debugf("Member turns of group %s did not unwind within %ds after %s",
                    LogSanitizer.sanitize(gc.getId()), memberTurnCancelDrainSeconds, cause);
        }
        resetStrandedInProgressTasks(gc, cause);
    }

    /**
     * Resets tasks stranded IN_PROGRESS by an aborted wave back to ASSIGNED.
     * Without this, a TASK-level pause committed after the abort persists tasks
     * that {@code findExecutableTasks} can never pick up again — they and their
     * dependents would silently never execute after resume (F11).
     * <p>
     * The scan and the resets run under the task list's own monitor (the same one
     * {@link SharedTaskList}'s synchronized methods use), so the sweep is a
     * compare-and-set on each task's live state rather than on a stale snapshot: a
     * member turn can neither start a task in the middle of the sweep nor complete
     * one between the scan and the reset.
     */
    public void resetStrandedInProgressTasks(GroupConversation gc, String cause) {
        final SharedTaskList taskList = gc.getTaskList();
        if (taskList == null) {
            return;
        }
        synchronized (taskList) {
            for (TaskItem task : taskList.all()) {
                if (task.status() != TaskStatus.IN_PROGRESS) {
                    continue;
                }
                try {
                    taskList.resetToAssigned(task.id());
                    LOGGER.infof("Reset stranded task '%s' to ASSIGNED after %s", task.id(), cause);
                } catch (Exception ex) {
                    LOGGER.warnf("Failed to reset task '%s': %s", task.id(), ex.getMessage());
                }
            }
        }
    }

    /**
     * VERIFY phase: the first resolved speaker (the moderator by default) reviews
     * all COMPLETED tasks and provides pass/fail assessments, which are parsed and
     * applied to the task list. A task that fails is sent back for rework up to
     * {@code maxReworks} times and verified again (not a HUMAN-assigned task, not
     * when the EXECUTE phase gates each task for approval, and not once the turn or
     * cost budget is spent).
     */
    public void executeTaskVerificationPhase(GroupConversation gc, AgentGroupConfiguration config, List<GroupMember> speakers,
                                             DiscussionPhase phase, ProtocolConfig protocol, String question, int phaseIdx,
                                             GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns)
            throws GroupDiscussionException {

        // I1: VERIFY runs a paid verifier turn, so it needs the same pre-turn gate
        // the EXECUTE wave loop has — otherwise a discussion whose budget is already
        // blown still pays for verification.
        if (GroupCostLedger.enforceCeiling(gc, protocol, phaseIdx, phase)) {
            return;
        }

        if (gc.getTaskList() == null || gc.getTaskList().isEmpty()) {
            LOGGER.warn("VERIFY phase: no tasks to verify");
            return;
        }

        List<TaskItem> completedTasks = gc.getTaskList().all().stream()
                .filter(t -> t.status() == TaskStatus.COMPLETED)
                .toList();

        if (completedTasks.isEmpty()) {
            LOGGER.warn("VERIFY phase: no completed tasks to verify");
            gc.getTranscript().add(new TranscriptEntry(
                    "system", "System", "No completed tasks to verify",
                    phaseIdx, phase.name(), TranscriptEntryType.VERIFICATION,
                    Instant.now(), null, null));
            return;
        }

        if (speakers.isEmpty()) {
            LOGGER.warn("VERIFY phase: no verifier available");
            return;
        }

        GroupMember verifier = speakers.getFirst();
        List<TaskItem> verified = completedTasks;
        boolean verifierSkipped = runVerificationPass(gc, config, verifier, verified, phase, question, phaseIdx, protocol, listener, turnCounter);

        // E2 maxReworks: a task that failed this pass goes back to its member with the
        // verifier's feedback and is checked again, up to maxReworks times per task.
        // Bounded twice: by round (each round reworks at least one task) and per task.
        int maxReworks = config.getMaxReworks();
        var humanTasksNoted = new HashSet<String>();
        for (int round = 1; round <= maxReworks && !verifierSkipped; round++) {
            List<TaskItem> toRework = GroupHumanTasks.withoutHumanAssignees(gc, config, phase, phaseIdx,
                    failedThisPass(gc, verified, maxReworks), humanTasksNoted);
            if (toRework.isEmpty()) {
                return;
            }
            DiscussionPhase executePhase = executePhaseBefore(gc, config, phaseIdx);
            if (config.getHitlConfig() != null && config.getHitlConfig().getGranularity() == HitlGranularity.TASK
                    && executePhase.requiresApproval()) {
                LOGGER.warnf("VERIFY phase '%s': maxReworks is not applied — the EXECUTE phase '%s' gates each task for human approval",
                        phase.name(), executePhase.name());
                return;
            }
            // The rework needs a turn per task plus the verifier's; when either budget
            // has no room left, the failed tasks stay FAILED rather than half-reworked.
            if (GroupCostLedger.wouldExceedCeiling(gc, protocol) || (maxTurns > 0 && turnCounter.get() + toRework.size() + 1 > maxTurns)) {
                addVerificationNote(gc, phase, phaseIdx,
                        "Rework stopped: the turn budget or the cost ceiling leaves no room for another attempt");
                return;
            }
            for (TaskItem failed : toRework) {
                String feedback = failed.verificationNote() != null && !failed.verificationNote().isBlank()
                        ? failed.verificationNote()
                        : "The verifier did not accept this result.";
                gc.getTaskList().reworkTask(failed.id(), feedback);
                Metrics.counter(METER_TASK_REWORKS).increment();
                // The note is the engine's, shown to every verifying member as such, so it
                // does not quote the verifier: its feedback reaches the member through the
                // task, where the records trace it to the verifier's entry. Nor does it quote
                // a subject the group's records do not count (see noteSubject).
                addVerificationNote(gc, phase, phaseIdx, "Returned for rework (%d/%d): %s — the verifier's feedback is on the task".formatted(
                        gc.getTaskList().reworkCount(failed.id()), maxReworks, noteSubject(gc, config, failed)));
            }
            executeTaskExecutionPhase(gc, config, executePhase, protocol, question, phaseIdx, listener, turnCounter, maxTurns,
                    false);
            // A rework that did not get to run (budget, cancel, a wave error) ends FAILED,
            // never stranded ASSIGNED. Its note stays the verifier's own text, which is
            // how the records trace it to the verifier's entry (TaskRecordView); the
            // engine says the rework did not run in a note of its own.
            int notRun = 0;
            for (TaskItem failed : toRework) {
                TaskItem live = gc.getTaskList().findById(failed.id());
                if (live != null && (live.status() == TaskStatus.ASSIGNED || live.status() == TaskStatus.PENDING)) {
                    gc.getTaskList().failTask(live.id(), live.verificationNote());
                    notRun++;
                }
            }
            if (notRun > 0) {
                addVerificationNote(gc, phase, phaseIdx, "The rework of %d task(s) did not run; they stay failed".formatted(notRun));
            }
            verified = gc.getTaskList().all().stream().filter(t -> t.status() == TaskStatus.COMPLETED).toList();
            if (verified.isEmpty() || GroupCostLedger.enforceCeiling(gc, protocol, phaseIdx, phase)
                    || (maxTurns > 0 && turnCounter.get() >= maxTurns)) {
                return;
            }
            verifierSkipped = runVerificationPass(gc, config, verifier, verified, phase, question, phaseIdx, protocol, listener, turnCounter);
        }
    }

    /** Micrometer name of the counter of tasks VERIFY sent back for rework (E2). */
    static final String METER_TASK_REWORKS = "eddi.group.task.reworks";
    static final String METER_CHAPTER_CACHE_HIT = "eddi.group.chapter.cache.hit";
    static final String METER_CHAPTER_CACHE_MISS = "eddi.group.chapter.cache.miss";
    static final String METER_CHAPTER_RETRIED = "eddi.group.chapter.retried";
    static final String METER_CHAPTER_CAPPED = "eddi.group.chapter.capped";
    static final String METER_CHAPTER_GAP = "eddi.group.chapter.gap";

    /**
     * Micrometer name of the counter of VERIFY verdicts that could not be parsed,
     * on which every task was auto-verified (fail-open, as before E2).
     */
    static final String METER_VERIFY_UNPARSEABLE = "eddi.group.verify.unparseable";

    /**
     * Micrometer name of the counter of VERIFY passes whose verifier did not answer
     * — its tasks were failed, not verified (K4).
     */
    static final String METER_VERIFY_UNANSWERED = "eddi.group.verify.unanswered";

    /** The verification note of a task whose verifier did not answer. */
    static final String NOTE_VERIFIER_DID_NOT_ANSWER = "Not verified: the verifier did not answer";

    /**
     * K4: a verifier that did not answer — not deployed, skipped, failed, timed out
     * — verified nothing. Every task of the pass still {@code COMPLETED} fails (and
     * is reworked within {@code maxReworks}); the verifier's own entry is recorded
     * so the transcript shows why. These tasks used to be "Auto-verified": a
     * TASK_FORCE whose moderator was not deployed passed all of its work.
     */
    private void failUnverifiedTasks(GroupConversation gc, List<TaskItem> pass, TranscriptEntry verifyEntry, int phaseIdx,
                                     DiscussionPhase phase, GroupDiscussionEventListener listener) {
        Metrics.counter(METER_VERIFY_UNANSWERED).increment();
        LOGGER.warnf("VERIFY for group %s: the verifier did not answer (%s) — %d task(s) not verified", LogSanitizer.sanitize(gc.getGroupId()),
                verifyEntry.outcome(), pass.size());
        gc.getTranscript().add(verifyEntry);
        if (listener != null) {
            listener.onSpeakerComplete(GroupConversationEventSink.SpeakerCompleteEvent.of(verifyEntry, phaseIdx, phase.name(), null, null));
        }
        for (TaskItem task : pass) {
            TaskItem live = gc.getTaskList().findById(task.id());
            if (live == null || live.status() != TaskStatus.COMPLETED) {
                continue;
            }
            gc.getTaskList().verifyTask(live.id(), false, NOTE_VERIFIER_DID_NOT_ANSWER);
            if (listener != null) {
                listener.onTaskVerified(new GroupConversationEventSink.TaskVerifiedEvent(live.id(), live.subject(), false,
                        NOTE_VERIFIER_DID_NOT_ANSWER));
            }
        }
    }

    /**
     * The tasks of a verification pass that failed it and may still be reworked.
     */
    private static List<TaskItem> failedThisPass(GroupConversation gc, List<TaskItem> pass, int maxReworks) {
        List<TaskItem> failed = new ArrayList<>();
        for (TaskItem task : pass) {
            TaskItem live = gc.getTaskList().findById(task.id());
            // WP 3.3: a chapter that reached maxCostPerUnit gets no rework either.
            ChapterTask chapter = gc.getTaskList().chapterOf(task.id());
            if (live != null && live.status() == TaskStatus.FAILED && !live.verified()
                    && gc.getTaskList().reworkCount(live.id()) < maxReworks && (chapter == null || !chapter.capped())) {
                failed.add(live);
            }
        }
        return failed;
    }

    /**
     * The EXECUTE phase a rework runs again: the nearest one before this VERIFY in
     * the list the discussion executes (a facilitator-diverged runtime list, the
     * configured phases, or the style preset), or a default EXECUTE phase.
     */
    static DiscussionPhase executePhaseBefore(GroupConversation gc, AgentGroupConfiguration config, int phaseIdx) {
        List<DiscussionPhase> phases;
        if (gc.getRuntimePhases() != null && !gc.getRuntimePhases().isEmpty()) {
            phases = gc.getRuntimePhases();
        } else if (config.getPhases() != null && !config.getPhases().isEmpty()) {
            phases = config.getPhases();
        } else {
            phases = DiscussionStylePresets.expand(config.getStyle() != null ? config.getStyle() : DiscussionStyle.TASK_FORCE,
                    config.getMaxRounds());
        }
        for (int i = Math.min(phaseIdx - 1, phases.size() - 1); i >= 0; i--) {
            DiscussionPhase candidate = phases.get(i);
            if (candidate != null && candidate.type() == PhaseType.EXECUTE) {
                return candidate;
            }
        }
        return new DiscussionPhase("Rework", PhaseType.EXECUTE);
    }

    /**
     * {@code task}'s subject as an engine note may quote it. A note is recorded
     * once, under the engine's name, and a verifying member is shown it as the
     * engine's text, unauthenticated, so it quotes only what the group's records
     * count ({@link GroupSigningGuard#recordedTask}): the subject as stored, or
     * {@link TaskRecordView#WITHHELD} once a reader requires peer verification and
     * the subject comes from a plan or a task tool that does not verify for every
     * reader. {@code config} {@code null} (could not be read) counts as such a
     * reader; without a guard the subject is quoted as stored.
     */
    private String noteSubject(GroupConversation gc, AgentGroupConfiguration config, TaskItem task) {
        return GroupSigningGuard.recordedTask(signingGuard, gc, config, task).subject();
    }

    private static void addVerificationNote(GroupConversation gc, DiscussionPhase phase, int phaseIdx, String text) {
        synchronized (gc.getTranscript()) {
            gc.getTranscript().add(new TranscriptEntry("system", "System", text, phaseIdx, phase.name(), TranscriptEntryType.VERIFICATION,
                    Instant.now(), null, null));
        }
    }

    /**
     * One verifier turn over {@code completedTasks}: the verdict is parsed and
     * applied, and the transcript shows it in readable form. A verifier that
     * verifies judges only the tasks whose text and result it may be shown; the
     * others stay COMPLETED, unverified, since passing work the verifier could not
     * read (the fail-open path for a verdict that does not parse) or failing it
     * (which sends it to a rework that is withheld again) would both be wrong. With
     * none left, it gets no turn.
     *
     * @return whether the verifier's turn was SKIPPED (deterministically, so a
     *         rework would be skipped again)
     */
    private boolean runVerificationPass(GroupConversation gc, AgentGroupConfiguration config, GroupMember verifier, List<TaskItem> completedTasks,
                                        DiscussionPhase phase,
                                        String question, int phaseIdx, ProtocolConfig protocol, GroupDiscussionEventListener listener,
                                        AtomicInteger turnCounter)
            throws GroupDiscussionException {
        var records = taskRecords(verifier.agentId(), gc, config);
        List<TaskItem> readable = completedTasks.stream().filter(records::showsWork).toList();
        if (readable.size() < completedTasks.size()) {
            // A count, never the tasks' subjects: this note is the engine's, and quoting
            // unverified text in it would show that text to every verifying member.
            addVerificationNote(gc, phase, phaseIdx, UNREADABLE_BY_VERIFIER.formatted(completedTasks.size() - readable.size()));
        }
        if (readable.isEmpty()) {
            return false;
        }
        turnCounter.incrementAndGet();

        if (listener != null) {
            listener.onSpeakerStart(
                    new GroupConversationEventSink.SpeakerStartEvent(verifier.agentId(), verifier.displayName(), phaseIdx, phase.name()));
        }

        // Build verification input from the records as the verifier may see them
        String verifyTemplate = DiscussionStylePresets.templateFor(phase, PhaseType.VERIFY);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", question);
        data.put("displayName", verifier.displayName());
        List<Map<String, Object>> taskData = readable.stream().map(records::seen).map(t -> {
            Map<String, Object> td = new LinkedHashMap<>();
            // Planner-written subject and description are quoted like the result; the
            // subject on one line, the form verdictTarget matches a verdict against.
            td.put("id", t.id());
            td.put("subject", PeerContentGuard.fenced(TaskBidEngine.subjectLine(t.subject())));
            td.put("description", PeerContentGuard.fenced(t.description()));
            td.put("assignedDisplayName", PeerContentGuard.speaker(t.assignedDisplayName()));
            td.put("result", t.result() != null ? PeerContentGuard.fenced(t.result()) : "(no result)");
            return td;
        }).collect(Collectors.toList());
        data.put("completedTasks", taskData);

        String verifyInput;
        try {
            verifyInput = templatingEngine.processTemplate(verifyTemplate, data, ITemplatingEngine.TemplateMode.TEXT);
        } catch (ITemplatingEngine.TemplateEngineException e) {
            verifyInput = "Review the task results and provide pass/fail for each task.";
        }

        TranscriptEntry verifyEntry = memberTurnExecutor.executeAgentTurn(verifier, gc, PeerContentGuard.withQuotedNotice(verifyInput), protocol,
                phaseIdx, phase, null, listener);

        // K4: a verifier that did not answer (not deployed, skipped, failed, timed
        // out) verified nothing. Its tasks used to be "Auto-verified".
        if (!verifyEntry.answered()) {
            failUnverifiedTasks(gc, readable, verifyEntry, phaseIdx, phase, listener);
            // S6: a SKIPPED verifier (not deployed, a pause the group cannot honour) is
            // skipped again on every rework — reworking would only spend member turns.
            return verifyEntry.outcome() == GroupConversation.TurnOutcome.SKIPPED;
        }

        // Parse verification results — same three-tier fallback, over the tasks the
        // verifier was shown only
        UnparseableVerdictPolicy onUnparseable = unparseablePolicy(config);
        parseAndApplyVerification(gc, readable, verifyEntry.content(), listener, onUnparseable);

        // Replace raw JSON with a human-readable summary for the transcript.
        // The JSON was needed for parseAndApplyVerification above; users should
        // see formatted pass/fail results, not raw JSON.
        // Rendered with the policy that was applied, so it never says "Passed" for a
        // task the list just failed.
        boolean failClosed = onUnparseable == UnparseableVerdictPolicy.FAIL;
        String formattedContent = formatVerificationForDisplay(verifyEntry.content(), failClosed, readable);
        if (failClosed) {
            formattedContent = withPolicyOutcomes(formattedContent, gc, readable);
        }
        // Signed for the verifier, as a DISSENT or BID is: the summary is its own
        // verdict in readable form, and unsigned it would be withheld from every peer
        // that verifies, though the verifier signs.
        TranscriptEntry displayEntry = memberTurnExecutor.sign(gc, new TranscriptEntry(
                verifyEntry.speakerAgentId(), verifyEntry.speakerDisplayName(),
                formattedContent, verifyEntry.phaseIndex(), verifyEntry.phaseName(),
                verifyEntry.type(), verifyEntry.timestamp(), verifyEntry.errorReason(),
                verifyEntry.targetAgentId()));
        gc.getTranscript().add(displayEntry);

        if (listener != null) {
            listener.onSpeakerComplete(new GroupConversationEventSink.SpeakerCompleteEvent(
                    verifier.agentId(), verifier.displayName(), formattedContent, phaseIdx, phase.name()));
        }
        return false;
    }

    /**
     * Builds the input message for a task execution phase, respecting the
     * configured context scope.
     */
    public String buildTaskExecutionInput(TaskItem task, String question, DiscussionPhase phase, GroupConversation gc) {
        return buildTaskExecutionInput(task, question, phase, gc, taskRecords(task.assignedAgentId(), gc, null));
    }

    /**
     * As above, quoting the task, its dependencies' results and the reviewer's
     * feedback as {@code records}' reader may see them.
     */
    private String buildTaskExecutionInput(TaskItem storedTask, String question, DiscussionPhase phase, GroupConversation gc,
                                           TaskRecordView records) {
        TaskItem task = records.seen(storedTask);
        String template = DiscussionStylePresets.templateFor(phase, PhaseType.EXECUTE);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("question", question);
        data.put("taskSubject", task.subject());
        data.put("taskDescription", task.description());

        // Add dependency results if scope is TASK_WITH_DEPS
        if (phase.contextScope() == ContextScope.TASK_WITH_DEPS && gc.getTaskList() != null) {
            List<Map<String, Object>> depResults = task.dependsOnIds().stream()
                    .map(depId -> records.seen(gc.getTaskList().findById(depId)))
                    .filter(dep -> dep != null && dep.result() != null)
                    .map(dep -> {
                        Map<String, Object> dr = new LinkedHashMap<>();
                        dr.put("subject", dep.subject());
                        dr.put("result", PeerContentGuard.fenced(dep.result()));
                        return dr;
                    }).collect(Collectors.toList());
            if (!depResults.isEmpty()) {
                data.put("dependencyResults", depResults);
            }
        }

        String input;
        try {
            input = templatingEngine.processTemplate(template, data, ITemplatingEngine.TemplateMode.TEXT);
        } catch (ITemplatingEngine.TemplateEngineException e) {
            LOGGER.warnf("Template processing failed for task execution, using plain text: %s", e.getMessage());
            input = "Task: " + task.subject() + "\n" + task.description();
        }
        // RETRY rejection policy: surface the reviewer's rejection feedback so the
        // re-executing agent addresses it instead of reproducing the same output
        if (task.verificationNote() != null && !task.verificationNote().isBlank()) {
            input += "\n\nReviewer feedback on the previous attempt (address this): " + task.verificationNote();
        }
        // A member's task turn carries the task's file parts as attachments; the text
        // only says which pages they are. Server-resolved values, nothing from the
        // file.
        String parts = describeParts(storedTask);
        if (parts != null) {
            input += "\n\nThis task covers " + parts + " of the discussion's file(s).";
        }
        return data.containsKey("dependencyResults") ? PeerContentGuard.withQuotedNotice(input) : input;
    }

    /**
     * "pages 12-19 (u3), the whole file" — what a task's file parts are, or
     * {@code null} when it has none.
     */
    static String describeParts(TaskItem task) {
        if (task == null || task.attachments().isEmpty()) {
            return null;
        }
        return task.attachments().stream().map(s -> {
            if (s.pages() == null) {
                return "the whole file";
            }
            return "pages " + s.pages() + (s.unit() != null ? " (" + s.unit() + ")" : "");
        }).collect(Collectors.joining(", "));
    }

    /**
     * Parses verification output and applies pass/fail to the task list. Falls back
     * to marking all tasks as passed if parsing fails (safe default).
     */
    public void parseAndApplyVerification(GroupConversation gc, List<TaskItem> completedTasks,
                                          String verifyContent, GroupDiscussionEventListener listener) {
        parseAndApplyVerification(gc, completedTasks, verifyContent, listener, UnparseableVerdictPolicy.PASS);
    }

    /**
     * As
     * {@link #parseAndApplyVerification(GroupConversation, List, String, GroupDiscussionEventListener)},
     * with what an unreadable verdict does configurable
     * ({@code taskListConfig.onUnparseableVerdict}): {@code PASS} auto-verifies,
     * {@code FAIL} fails every task the verdict did not settle.
     */
    public void parseAndApplyVerification(GroupConversation gc, List<TaskItem> completedTasks,
                                          String verifyContent, GroupDiscussionEventListener listener,
                                          UnparseableVerdictPolicy onUnparseable) {
        boolean failClosed = onUnparseable == UnparseableVerdictPolicy.FAIL;
        // H4 fix: dedicated verification parser that reads 'passed' boolean from JSON
        try {
            if (verifyContent != null && verifyContent.contains("[")) {
                if (tryParseVerificationJson(gc, completedTasks, verifyContent, listener, failClosed)) {
                    // A verdict that names only some tasks leaves the rest COMPLETED,
                    // never checked. Under FAIL they fail too, so they are reworked
                    // (maxReworks) instead of passing through unchecked.
                    if (failClosed) {
                        failUnsettled(gc, completedTasks, listener, NOTE_NOT_NAMED);
                    }
                    return;
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Failed to parse verification output: %s", e.getMessage());
        }
        if (failClosed) {
            failUnsettled(gc, completedTasks, listener, NOTE_UNPARSEABLE);
            return;
        }

        // Fallback: mark all still-completed tasks as verified (safe default).
        // Fail-open
        // as before E2, but no longer silent: counted, and warned with the group.
        Metrics.counter(METER_VERIFY_UNPARSEABLE).increment();
        LOGGER.warnf("VERIFY verdict for group %s could not be parsed — auto-verifying %d task(s)",
                LogSanitizer.sanitize(gc.getGroupId()), completedTasks.size());
        //
        // Status is re-read live rather than taken from `completedTasks`, which is a
        // snapshot taken before the verification phase ran, and TaskItem is
        // immutable — so a task the JSON pass already moved to VERIFIED/FAILED still
        // reads COMPLETED here. tryParseVerificationJson can verify several tasks and
        // *then* throw (a verifier LLM repeating the same subject twice is enough:
        // the second match re-verifies an already-VERIFIED task), its catch returns
        // false, and control lands in this loop with those tasks already terminal.
        // Re-verifying them trips verifyTask's requireStatus(COMPLETED) guard, and
        // since this loop sits outside the try above, that IllegalStateException
        // escapes parseAndApplyVerification and executeTaskVerificationPhase — losing
        // the verifier's transcript entry and its onSpeakerComplete event entirely.
        for (TaskItem task : completedTasks) {
            TaskItem live = gc.getTaskList().findById(task.id());
            if (live == null || live.status() != TaskStatus.COMPLETED) {
                continue; // already verified/failed by the JSON pass, or gone
            }
            gc.getTaskList().verifyTask(live.id(), true, "Auto-verified (verification parse failed)");
            if (listener != null) {
                listener.onTaskVerified(new GroupConversationEventSink.TaskVerifiedEvent(
                        live.id(), live.subject(), true, "Auto-verified"));
            }
        }
    }

    /**
     * Attempts to parse verification results from JSON. The expected schema is:
     * {@code [{"id": "...", "subject": "...", "passed": true, "feedback": "..."}]}.
     * An entry settles the task its {@code id} names; without a known id, the one
     * its {@code subject} names ({@link #verdictTarget}). See {@link Verdict} for
     * an entry whose id and subject disagree, and {@link #overruled} for several
     * entries on one task.
     *
     * @return true if parsing succeeded and at least one task was verified
     */
    public boolean tryParseVerificationJson(GroupConversation gc, List<TaskItem> completedTasks,
                                            String content, GroupDiscussionEventListener listener) {
        return tryParseVerificationJson(gc, completedTasks, content, listener, false);
    }

    /**
     * The verification note of a task failed because the verdict was unreadable.
     */
    static final String NOTE_UNPARSEABLE = "Not verified: the verifier's verdict could not be parsed";
    /**
     * The verification note of a task failed because the verdict did not name it.
     */
    static final String NOTE_NOT_NAMED = "Not verified: the verifier's verdict did not name this task";

    /**
     * Fails every task of the pass that is still {@code COMPLETED} under
     * {@code onUnparseableVerdict=FAIL}: the verdict was unreadable
     * ({@link #NOTE_UNPARSEABLE}) or did not name the task
     * ({@link #NOTE_NOT_NAMED}). Live status, for the reasons the auto-verify loop
     * documents.
     */
    private void failUnsettled(GroupConversation gc, List<TaskItem> completedTasks, GroupDiscussionEventListener listener,
                               String note) {
        boolean unparseable = NOTE_UNPARSEABLE.equals(note);
        if (unparseable) {
            Metrics.counter(METER_VERIFY_UNPARSEABLE).increment();
        }
        int failed = 0;
        for (TaskItem task : completedTasks) {
            TaskItem live = gc.getTaskList().findById(task.id());
            if (live == null || live.status() != TaskStatus.COMPLETED) {
                continue;
            }
            gc.getTaskList().verifyTask(live.id(), false, note);
            failed++;
            if (listener != null) {
                listener.onTaskVerified(new GroupConversationEventSink.TaskVerifiedEvent(
                        live.id(), live.subject(), false, unparseable ? "Verdict unparseable" : "Not in the verdict"));
            }
        }
        if (unparseable || failed > 0) {
            LOGGER.warnf("VERIFY verdict for group %s %s — failed %d task(s) (onUnparseableVerdict=FAIL)",
                    LogSanitizer.sanitize(gc.getGroupId()), unparseable ? "could not be parsed" : "left tasks unnamed", failed);
        }
    }

    /**
     * {@code formatted} plus a line for every task of the pass that
     * {@code onUnparseableVerdict=FAIL} failed, so the transcript says what the
     * task list says — the verifier's own text may claim the opposite.
     */
    static String withPolicyOutcomes(String formatted, GroupConversation gc, List<TaskItem> completedTasks) {
        var sb = new StringBuilder();
        for (TaskItem task : completedTasks) {
            TaskItem live = gc.getTaskList() != null ? gc.getTaskList().findById(task.id()) : null;
            if (live != null && live.status() == TaskStatus.FAILED
                    && (NOTE_UNPARSEABLE.equals(live.verificationNote()) || NOTE_NOT_NAMED.equals(live.verificationNote()))) {
                sb.append("❌ **").append(live.subject()).append("**: Failed\n").append(live.verificationNote()).append("\n\n");
            }
        }
        if (sb.isEmpty()) {
            return formatted;
        }
        return (formatted != null && !formatted.isBlank() ? formatted.stripTrailing() + "\n\n" : "")
                + "## Applied by onUnparseableVerdict=FAIL\n\n" + sb.toString().stripTrailing();
    }

    /** The configured VERIFY outcome for an unreadable verdict; PASS when unset. */
    static UnparseableVerdictPolicy unparseablePolicy(AgentGroupConfiguration config) {
        return config != null && config.getTaskListConfig() != null
                ? config.getTaskListConfig().onUnparseableVerdict()
                : UnparseableVerdictPolicy.PASS;
    }

    /**
     * As
     * {@link #tryParseVerificationJson(GroupConversation, List, String, GroupDiscussionEventListener)};
     * with {@code missingPassedFails} a verdict entry without a {@code passed}
     * field counts as not passed.
     */
    @SuppressWarnings("unchecked")
    public boolean tryParseVerificationJson(GroupConversation gc, List<TaskItem> completedTasks,
                                            String content, GroupDiscussionEventListener listener, boolean missingPassedFails) {
        try {
            // The first balanced JSON array the reply contains (it may be wrapped in
            // a markdown fence or prose). Not first '[' to last ']': a bracketed
            // aside such as "Checked [details]: [...]" made that slice unparseable,
            // which sent the whole phase down the fail-open auto-verify path.
            var verdictArray = verdictArray(content, completedTasks);
            List<?> items = verdictArray != null ? verdictArray.value() : null;
            // Several verdicts in one reply: none is chosen, but a rejection in any of
            // them must not be lost to the PASS auto-verify fallback. Under FAIL the
            // reply stays unreadable, which fails every task.
            boolean rivals = false;
            if (items == null && !missingPassedFails) {
                items = rivalVerdictEntries(content, completedTasks);
                rivals = true;
            }
            if (items == null || items.isEmpty()) {
                return false;
            }

            boolean anyVerified = false;
            // A verdict entry whose label two tasks share settles nothing by itself,
            // but it is still a verdict: it must not send the pass down the PASS
            // auto-verify fallback, which would approve a task the verifier rejected.
            boolean anyAmbiguous = false;
            // Every entry is resolved before any is applied: one that rejects a task
            // must count whatever stands before it.
            List<Verdict> verdicts = resolveVerdicts(items, completedTasks, missingPassedFails);
            for (Verdict verdict : verdicts) {
                if (verdict.target() == null) {
                    if (!verdict.affected().isEmpty()) {
                        anyAmbiguous = true;
                        if (!verdict.passed()) {
                            // The verifier rejected what this entry points at; it cannot
                            // have meant only one of those tasks, so every one of them
                            // goes back for rework rather than one passing unchecked.
                            anyVerified |= failAmbiguous(gc, verdict, listener);
                        }
                        // A pass approves none of them: they stay unverified, as tasks
                        // the verdict did not name do.
                    }
                    continue;
                }
                if (overruled(verdict, verdicts, rivals)) {
                    continue;
                }
                // Live status, not the snapshot's: `completedTasks` was
                // captured before this phase, TaskItem is immutable, and a
                // verifier repeating the same subject twice would otherwise
                // re-verify an already-VERIFIED task and trip verifyTask's
                // requireStatus guard — aborting the whole parse mid-way and
                // dropping every verdict after it.
                TaskItem live = gc.getTaskList().findById(verdict.target().id());
                if (live == null || live.status() != TaskStatus.COMPLETED) {
                    continue;
                }
                gc.getTaskList().verifyTask(live.id(), verdict.passed(), verdict.feedback());
                if (listener != null) {
                    listener.onTaskVerified(new GroupConversationEventSink.TaskVerifiedEvent(
                            live.id(), live.subject(), verdict.passed(), verdict.feedback()));
                }
                anyVerified = true;
            }
            return anyVerified || anyAmbiguous;
        } catch (Exception e) {
            LOGGER.debugf("Verification JSON parse failed: %s", e.getMessage());
            return false;
        }
    }

    /**
     * The one array of {@code content} that is the verdict on {@code tasks}, or
     * {@code null} when there is none or more than one. Arrays that decide on a
     * task ({@link #decidesOnTask}) are looked for first, so that a list which only
     * refers to tasks - by id, or echoing their subjects - does not compete with
     * the verdict and make the reply ambiguous. Without such an array, one that
     * names a task by its {@code subject} is read: {@code passed} is optional in a
     * verdict.
     */
    private EmbeddedJson.Match<List<?>> verdictArray(String content, List<TaskItem> tasks) {
        var anyDecides = new AtomicBoolean();
        EmbeddedJson.Match<List<?>> decided = EmbeddedJson.soleArrayMatch(content, json -> {
            List<?> list = readVerdictList(json, item -> decidesOnTask(item, tasks));
            if (list != null) {
                anyDecides.set(true);
            }
            return list;
        });
        if (anyDecides.get()) {
            return decided; // null when two arrays decide: neither is picked
        }
        return EmbeddedJson.soleArrayMatch(content, json -> readVerdictList(json, TaskForceEngine::namesSubject));
    }

    /**
     * The entries of every array that decides on a task, for a reply in which
     * {@link #verdictArray} chose none. When the search could not reach the end of
     * the reply, only the rejections: what was not read could reject a task that
     * was passed.
     */
    private List<?> rivalVerdictEntries(String content, List<TaskItem> tasks) {
        var arrays = EmbeddedJson.<List<?>>allArrays(content, json -> readVerdictList(json, item -> decidesOnTask(item, tasks)));
        List<Object> entries = new ArrayList<>();
        arrays.values().forEach(entries::addAll);
        if (!arrays.complete()) {
            entries.removeIf(item -> !(item instanceof Map<?, ?> map && map.containsKey("passed") && !saysPassed(map.get("passed"))));
        }
        return entries;
    }

    private static boolean saysPassed(Object passed) {
        return Boolean.TRUE.equals(passed) || "true".equalsIgnoreCase(String.valueOf(passed));
    }

    /**
     * Whether a decoded array element carries a decision ({@code passed}) on a task
     * it names, by {@code subject} or by the {@code id} of one of {@code tasks}.
     * Decoding succeeding says nothing about shape - a {@code Sources: [{"title":
     * ...}]} list in the same reply is a map too, and counting it made the reply
     * ambiguous, which auto-verified every task instead of applying the failed
     * verdict.
     */
    private static boolean decidesOnTask(Object item, List<TaskItem> tasks) {
        return item instanceof Map<?, ?> map && map.containsKey("passed")
                && (map.get("subject") != null || taskById(tasks, map.get("id")) != null);
    }

    private static boolean namesSubject(Object item) {
        return item instanceof Map<?, ?> map && map.get("subject") != null;
    }

    /**
     * As {@link #readJsonList}, but for applying verdicts: the array must hold an
     * element shaped like a verdict, so an unrelated object array in the same reply
     * is neither the verdict list nor a rival to it. (Display formatting tries it
     * first and falls back to the lenient reader, so it renders the verdicts that
     * were applied, or else whatever the verifier wrote.)
     */
    private List<?> readVerdictList(String json, Predicate<Object> isVerdict) {
        List<?> list = readJsonList(json);
        return list != null && list.stream().anyMatch(isVerdict) ? list : null;
    }

    /**
     * A JSON array span as a list of verdict objects, or {@code null} when it is
     * not one - an array of plain values ({@code [1]}, a citation in the prose) is
     * not a verdict and must not count as one.
     */
    private List<?> readJsonList(String json) {
        try {
            List<?> list = jsonSerialization.deserialize(json, List.class);
            return list != null && list.stream().anyMatch(Map.class::isInstance) ? list : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A map value as a string, or {@code null} when the key is absent <em>or</em>
     * explicitly null.
     * <p>
     * {@code containsKey} is true for a JSON {@code "subject": null}, and
     * {@code String.valueOf} turns that into the literal four-character string
     * "null" — which then passes every {@code != null} guard and reaches users as a
     * task named "null". Deserialized LLM output is exactly where that happens.
     *
     * @param value
     *            a value read from a deserialized JSON map
     * @return its string form, or null
     */
    /**
     * The task a verdict entry's {@code subject} names: the task with that exact
     * subject (any case) or, failing that, the one task whose subject shows as that
     * line in the VERIFY prompt ({@link TaskBidEngine#subjectLine}).
     * <p>
     * When two tasks show as the same line ({@code Review\nlogs} and
     * {@code Review logs} both show as "Review logs") the verdict names neither,
     * exact match included: the verifier saw two identical labels and cannot have
     * meant one of them by that text, so picking the exact match would land a
     * verdict on whichever task happened to be written that way. A rejection of
     * that label fails all of them and a pass approves none
     * ({@link #tasksShownAs}); either way the reply counts as a readable verdict,
     * so the {@code PASS} auto-verify fallback never approves them.
     */
    static TaskItem verdictTarget(List<TaskItem> tasks, String subject) {
        String shown = TaskBidEngine.subjectLine(subject);
        TaskItem exact = null;
        TaskItem match = null;
        int sameLine = 0;
        for (TaskItem task : tasks) {
            if (exact == null && task.subject() != null && task.subject().equalsIgnoreCase(subject)) {
                exact = task;
            }
            if (TaskBidEngine.subjectLine(task.subject()).equalsIgnoreCase(shown)) {
                sameLine++;
                match = task;
            }
        }
        if (sameLine > 1) {
            return null;
        }
        return exact != null ? exact : match;
    }

    /**
     * Every task whose subject shows as the same VERIFY-prompt line as
     * {@code subject} ({@link TaskBidEngine#subjectLine}, any case).
     */
    static List<TaskItem> tasksShownAs(List<TaskItem> tasks, String subject) {
        String shown = TaskBidEngine.subjectLine(subject);
        List<TaskItem> sharing = new ArrayList<>();
        for (TaskItem task : tasks) {
            if (TaskBidEngine.subjectLine(task.subject()).equalsIgnoreCase(shown)) {
                sharing.add(task);
            }
        }
        return sharing;
    }

    /**
     * The task a verdict entry's {@code id} names, which no other task can share,
     * or {@code null}: no id in the reply (a custom verifier prompt, a model that
     * returns labels only) or one that names no task the verifier was shown (a copy
     * error, a number of the model's own). The entry's subject then decides.
     */
    static TaskItem taskById(List<TaskItem> tasks, Object id) {
        if (tasks == null || id == null) {
            return null;
        }
        String given = String.valueOf(id).trim();
        return tasks.stream().filter(task -> given.equalsIgnoreCase(task.id())).findFirst().orElse(null);
    }

    /**
     * One entry of a verifier's reply, resolved against the tasks it was shown.
     *
     * @param target
     *            the one task the entry settles; {@code null} when it names none,
     *            or several it cannot tell apart ({@code affected})
     * @param affected
     *            every task the entry is about: the target, the tasks that share
     *            its label or, when {@code id} and {@code subject} name different
     *            tasks, all of those. A rejection fails them all, a pass without a
     *            target approves none
     * @param named
     *            the task of its {@code id}, or {@code null} without a known one
     */
    private record Verdict(String subject, boolean passed, String feedback, TaskItem target, List<TaskItem> affected, TaskItem named) {

        /** Whether the id names one task and the subject another. */
        boolean conflicting() {
            return named != null && target == null;
        }
    }

    /**
     * The objects among {@code items} as verdicts on {@code tasks}, in the order
     * given.
     */
    private static List<Verdict> resolveVerdicts(List<?> items, List<TaskItem> tasks, boolean missingPassedFails) {
        List<Verdict> verdicts = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            // Test the value, not the key: a JSON "subject": null satisfies
            // containsKey, and String.valueOf then yields the literal "null" — which
            // names no task and reads as one in the display.
            String subject = stringOrNull(map.get("subject"));
            boolean passed = !missingPassedFails; // absent: passed unless onUnparseableVerdict=FAIL
            if (map.containsKey("passed")) {
                passed = saysPassed(map.get("passed"));
            }
            TaskItem named = taskById(tasks, map.get("id"));
            List<TaskItem> shown = subject != null ? tasksShownAs(tasks, subject) : List.of();
            TaskItem target;
            List<TaskItem> affected;
            if (named == null) {
                target = subject != null ? verdictTarget(tasks, subject) : null;
                affected = target != null ? List.of(target) : shown;
            } else if (shown.isEmpty() || shown.contains(named)) {
                target = named;
                affected = List.of(named);
            } else {
                target = null;
                affected = new ArrayList<>(shown);
                affected.addFirst(named);
            }
            verdicts.add(new Verdict(subject, passed, stringOrNull(map.get("feedback")), target, affected, named));
        }
        return verdicts;
    }

    /**
     * Whether a pass must not be applied because another entry rejects the same
     * task. Within one array only when one of the entries on that task carries its
     * id: among entries with labels alone the first one counts, as it did before
     * ids existed. Entries of rival arrays ({@code rivals}) have no such order, so
     * any rejection counts.
     */
    private static boolean overruled(Verdict pass, List<Verdict> verdicts, boolean rivals) {
        if (!pass.passed() || pass.target() == null) {
            return false;
        }
        List<Verdict> same = verdicts.stream().filter(other -> other.affected().contains(pass.target())).toList();
        return (rivals || same.stream().anyMatch(other -> other.named() != null)) && same.stream().anyMatch(other -> !other.passed());
    }

    /**
     * The verification note of a task failed by a rejection whose id and subject
     * name different tasks.
     */
    static final String NOTE_CONFLICTING_REJECTION = "Not verified: the verifier rejected an entry whose id and subject name different tasks";

    /** The verification note of a task failed by a rejection of a shared label. */
    static final String NOTE_AMBIGUOUS_REJECTION = "Not verified: the verifier rejected a label this task shares with another";

    /**
     * Fails every still-completed task an explicit rejection is about: the tasks
     * that show as its label, or the ones its id and subject name.
     *
     * @return whether any task was failed
     */
    private boolean failAmbiguous(GroupConversation gc, Verdict rejection, GroupDiscussionEventListener listener) {
        String note = rejectionNote(rejection);
        boolean failed = false;
        for (TaskItem task : rejection.affected()) {
            TaskItem live = gc.getTaskList().findById(task.id());
            if (live == null || live.status() != TaskStatus.COMPLETED) {
                continue;
            }
            gc.getTaskList().verifyTask(live.id(), false, note);
            if (listener != null) {
                listener.onTaskVerified(new GroupConversationEventSink.TaskVerifiedEvent(live.id(), live.subject(), false, note));
            }
            failed = true;
        }
        return failed;
    }

    /**
     * The verification note {@link #failAmbiguous} stores. The transcript renders
     * the same text, since a note is traced to its verifier's entry by it
     * ({@link TaskRecordView}).
     */
    private static String rejectionNote(Verdict rejection) {
        String reason = rejection.conflicting() ? NOTE_CONFLICTING_REJECTION : NOTE_AMBIGUOUS_REJECTION;
        String feedback = rejection.feedback();
        return feedback == null || feedback.isBlank() ? reason : reason + ": " + feedback;
    }

    private static String stringOrNull(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    /** Why a pass approved nothing, or {@code null} when it was applied. */
    private static String notAppliedReason(Verdict pass, List<Verdict> verdicts, boolean rivals) {
        if (pass.conflicting()) {
            return "its id and its subject name different tasks, so this pass approved none of them";
        }
        if (pass.affected().size() > 1) {
            return pass.affected().size() + " tasks are shown with this label, so this pass approved none of them";
        }
        return overruled(pass, verdicts, rivals) ? "another entry of this verdict rejects this task" : null;
    }

    /**
     * Converts raw verification output (typically JSON) into a human-readable
     * summary suitable for display in the UI. Falls back to the raw content if
     * formatting fails.
     */
    public String formatVerificationForDisplay(String rawContent) {
        return formatVerificationForDisplay(rawContent, false);
    }

    /**
     * As {@link #formatVerificationForDisplay(String)}; with
     * {@code missingPassedFails} an entry without {@code passed} renders as failed,
     * the reading {@code onUnparseableVerdict=FAIL} applied to the task.
     */
    public String formatVerificationForDisplay(String rawContent, boolean missingPassedFails) {
        return formatVerificationForDisplay(rawContent, missingPassedFails, null);
    }

    /**
     * As {@link #formatVerificationForDisplay(String, boolean)}, rendering each
     * verdict as it was applied to {@code tasks} (the tasks the verifier was
     * shown): a pass that approved nothing is not shown as passed. {@code null}
     * renders the verdicts as written.
     */
    @SuppressWarnings("unchecked")
    public String formatVerificationForDisplay(String rawContent, boolean missingPassedFails, List<TaskItem> tasks) {
        if (rawContent == null || !rawContent.contains("[")) {
            return rawContent;
        }

        try {
            // The verdicts the engine applied first, so a reply with a second array still
            // shows them, with their feedback decoded: a task's verification note is
            // traced to the verifier's entry by that text (TaskRecordView). That holds
            // for rival verdict arrays too, which tryParseVerificationJson applies
            // unless missingPassedFails.
            var match = verdictArray(rawContent, tasks);
            List<?> items = match != null ? match.value() : null;
            boolean rivals = false;
            if (match == null && !missingPassedFails) {
                items = rivalVerdictEntries(rawContent, tasks);
                rivals = !items.isEmpty();
            }
            if (match == null && !rivals) {
                match = EmbeddedJson.soleArrayMatch(rawContent, this::readJsonList);
                items = match != null ? match.value() : null;
            }
            if (items == null || items.isEmpty()) {
                return rawContent;
            }

            var sb = new StringBuilder("## Task Verification Results\n\n");
            List<Verdict> verdicts = resolveVerdicts(items, tasks != null ? tasks : List.of(), missingPassedFails);
            for (Verdict verdict : verdicts) {
                // A JSON "subject": null must fall back to "Unknown Task", not render as
                // the word "null".
                String subject = Objects.requireNonNullElse(verdict.named() != null
                        ? TaskBidEngine.subjectLine(verdict.named().subject())
                        : verdict.subject(), "Unknown Task");
                String notApplied = verdict.passed() ? notAppliedReason(verdict, verdicts, rivals) : null;
                if (verdict.conflicting()) {
                    subject += "** / **" + TaskBidEngine.subjectLine(verdict.subject());
                }
                if (notApplied != null) {
                    // tryParseVerificationJson approved nothing by this entry: say so, rather
                    // than "Passed" over a task that failed or stays unverified.
                    sb.append("⚠️ **").append(subject).append("**: Not applied — ").append(notApplied).append("\n");
                } else {
                    sb.append(verdict.passed() ? "✅" : "❌").append(" **").append(subject).append("**: ");
                    sb.append(verdict.passed() ? "Passed" : "Failed").append("\n");
                }
                if (verdict.feedback() != null && !verdict.feedback().isBlank()) {
                    // A rejection without a target is stored with its reason in front
                    // (failAmbiguous), so it is shown that way. Without feedback the note
                    // is the engine's own and stays out of the verifier's entry.
                    boolean untargeted = !verdict.passed() && verdict.target() == null && !verdict.affected().isEmpty();
                    sb.append(untargeted ? rejectionNote(verdict) : verdict.feedback()).append("\n");
                }
                sb.append("\n");
            }

            // Append any text outside the JSON (e.g. "Overall Assessment: ..."); rival
            // arrays have no one end to take it from.
            String afterJson = match != null ? rawContent.substring(match.end()).trim() : "";
            // Strip markdown code fence closing if present
            if (afterJson.startsWith("```")) {
                afterJson = afterJson.substring(3).trim();
            }
            if (!afterJson.isBlank()) {
                sb.append(afterJson);
            }

            return sb.toString().trim();
        } catch (Exception e) {
            LOGGER.debugf("Failed to format verification for display: %s", e.getMessage());
            return rawContent;
        }
    }

    // --- I18: announce-bid-award (CNP-lite) ---

    /**
     * Runs one blind, parallel bid round over this wave's unassigned BID-mode tasks
     * (I18). Eligible members receive the announced batch with NO transcript and NO
     * peer bids (blindness is what makes the self-assessed confidences comparable);
     * each task goes to the highest confidence, deterministic tie-break by speaking
     * order; a task nobody bid on falls back to the ROLE path — an auction must
     * never stall a wave.
     * <p>
     * Skips itself (with a log — a silent cap reads as coverage) when it cannot
     * beat its own overhead: fewer than {@link TaskBidEngine#MIN_BIDDERS} eligible
     * members or {@link TaskBidEngine#MIN_TASKS} unassigned tasks, or a turn budget
     * too small for one bid turn per member.
     */
    void runBidRoundIfNeeded(GroupConversation gc, AgentGroupConfiguration config, DiscussionPhase phase,
                             ProtocolConfig protocol, String question, int phaseIdx,
                             GroupDiscussionEventListener listener, AtomicInteger turnCounter, int maxTurns) {
        SharedTaskList taskList = gc.getTaskList();
        List<TaskItem> unassigned = taskList.findExecutableTasks().stream()
                .filter(t -> t.assignedAgentId() == null)
                .filter(t -> TaskBidEngine.effectiveMode(taskDefinitionFor(config, t), config) == AgentGroupConfiguration.AssignmentMode.BID)
                .toList();
        if (unassigned.isEmpty()) {
            return;
        }
        List<GroupMember> bidders = config.getMembers().stream()
                .filter(m -> m != null && m.memberType() == AgentGroupConfiguration.MemberType.AGENT)
                .filter(m -> !m.agentId().equals(config.getModeratorAgentId()))
                .toList();

        if (!TaskBidEngine.auctionWorthwhile(bidders.size(), unassigned.size())) {
            LOGGER.infof("Group %s: skipping bid round (%d bidder(s), %d unassigned task(s) — the auction cannot beat "
                    + "its own overhead); falling back to ROLE assignment",
                    LogSanitizer.sanitize(gc.getGroupId()), bidders.size(), unassigned.size());
            fallbackRoleAssign(gc, config, unassigned);
            return;
        }
        if (maxTurns > 0 && turnCounter.get() + bidders.size() > maxTurns) {
            LOGGER.infof("Group %s: skipping bid round — %d bid turn(s) would exceed the remaining turn budget; "
                    + "falling back to ROLE assignment", LogSanitizer.sanitize(gc.getGroupId()), bidders.size());
            fallbackRoleAssign(gc, config, unassigned);
            return;
        }
        turnCounter.addAndGet(bidders.size());

        var cancellation = new MemberTurnCancellation();
        final var bidCaller = callerIdentityContext.callerForStartedTurn();
        List<CompletableFuture<List<TaskBidEngine.Bid>>> futures = bidders.stream()
                .map(member -> CompletableFuture.supplyAsync(callerIdentityContext.withIdentitySupplying(bidCaller, () -> {
                    try {
                        // Each bidder is announced only the tasks whose text it may see.
                        var records = taskRecords(member.agentId(), gc, config);
                        List<TaskItem> announced = unassigned.stream().filter(records::showsTask).toList();
                        if (announced.isEmpty()) {
                            return List.<TaskBidEngine.Bid>of();
                        }
                        String prompt = TaskBidEngine.buildBidPrompt(announced, member, question);
                        TranscriptEntry reply = memberTurnExecutor.executeAgentTurn(member, gc, prompt, protocol,
                                phaseIdx, phase, null, listener, cancellation);
                        if (reply != null && reply.content() != null && !reply.content().isBlank()) {
                            // Recorded as a BID entry — peer-hidden while the phase
                            // runs (F4's blind-bid rule), auditable afterwards. Signed as
                            // a BID, as a DISSENT is: the signature covers the entry type.
                            gc.getTranscript().add(memberTurnExecutor.sign(gc, new TranscriptEntry(member.agentId(),
                                    member.displayName(), reply.content(), phaseIdx, phase.name(), TranscriptEntryType.BID,
                                    Instant.now(), null, null)));
                        }
                        // A bid counts only on a task this bidder was announced: one it was
                        // not shown would be awarded to it and then fail as unverified.
                        var bidderSubjects = announced.stream().map(TaskItem::subject).collect(Collectors.toSet());
                        return TaskBidEngine.parseBids(reply != null ? reply.content() : null, member, bidderSubjects);
                    } catch (Exception e) {
                        LOGGER.warnf("Bid turn failed for '%s': %s — casting no bids",
                                LogSanitizer.sanitize(member.agentId()), LogSanitizer.sanitize(e.getMessage()));
                        return List.<TaskBidEngine.Bid>of();
                    }
                }), executorService)).toList();

        List<TaskBidEngine.Bid> allBids = new ArrayList<>();
        long deadlineNanos = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(GroupConversationService.parallelBatchBudgetSeconds(protocol));
        for (CompletableFuture<List<TaskBidEngine.Bid>> future : futures) {
            try {
                long remainingNanos = Math.max(0, deadlineNanos - System.nanoTime());
                allBids.addAll(future.get(remainingNanos, TimeUnit.NANOSECONDS));
            } catch (TimeoutException e) {
                cancellation.cancel();
                LOGGER.warnf("Group %s: bid round timed out — late bidders cast no bids",
                        LogSanitizer.sanitize(gc.getGroupId()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancellation.cancel();
                break;
            } catch (ExecutionException e) {
                LOGGER.warnf("Group %s: bid future failed: %s",
                        LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(e.getMessage()));
            }
        }

        Map<String, SharedTaskList.AwardedBid> awards = TaskBidEngine.award(unassigned, allBids);
        synchronized (taskList) {
            for (TaskItem task : unassigned) {
                SharedTaskList.AwardedBid winner = awards.get(task.id());
                if (winner != null) {
                    GroupMember member = findMemberIncludingDynamic(config.getMembers(), gc, winner.agentId());
                    taskList.assignTask(task.id(), winner.agentId(),
                            member != null ? member.displayName() : winner.agentId());
                    taskList.recordAwardedBid(task.id(), winner);
                    LOGGER.infof("Group %s: task '%s' awarded to '%s' (confidence %.2f)",
                            LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(task.subject()),
                            LogSanitizer.sanitize(winner.agentId()), winner.confidence());
                }
            }
        }
        // Tasks nobody bid on fall back to ROLE — never stall the wave on silence.
        fallbackRoleAssign(gc, config, unassigned.stream()
                .filter(t -> !awards.containsKey(t.id()))
                .toList());
    }

    /**
     * The TaskDefinition a task was created from, matched by subject; null for
     * planned/filed tasks.
     */
    private TaskDefinition taskDefinitionFor(AgentGroupConfiguration config, TaskItem task) {
        if (config.getTasks() == null) {
            return null;
        }
        return config.getTasks().stream()
                .filter(td -> td.subject().equalsIgnoreCase(task.subject()))
                .findFirst().orElse(null);
    }

    /**
     * ROLE/round-robin assignment for tasks the auction did not (or could not)
     * award.
     */
    private void fallbackRoleAssign(GroupConversation gc, AgentGroupConfiguration config, List<TaskItem> tasks) {
        SharedTaskList taskList = gc.getTaskList();
        synchronized (taskList) {
            for (int i = 0; i < tasks.size(); i++) {
                TaskItem task = tasks.get(i);
                TaskDefinition td = taskDefinitionFor(config, task);
                String agentId = resolveAssignee(td != null ? td.assignToRole() : null,
                        config.getMembers(), config.getModeratorAgentId(), i);
                if (agentId != null) {
                    GroupMember member = findMember(config.getMembers(), agentId);
                    taskList.assignTask(task.id(), agentId, member != null ? member.displayName() : agentId);
                } else {
                    LOGGER.warnf("Group %s: no fallback assignee for task '%s'",
                            LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(task.subject()));
                }
            }
        }
    }

    // --- Task assignment helpers ---

    /**
     * Resolves task assignment. For "ALL" role, uses round-robin across
     * non-moderator, non-HUMAN members to distribute tasks evenly (H3 fix).
     *
     * @param taskIndex
     *            index of the task in the list, used for round-robin distribution
     */
    public String resolveTaskAssignment(String assignToRole, List<GroupMember> members,
                                        String moderatorAgentId, int taskIndex) {
        return resolveAssignee(assignToRole, members, moderatorAgentId, taskIndex);
    }

    /**
     * The same resolution, reachable without an engine instance (I5).
     * <p>
     * {@code GroupTaskTools} has to answer "who does this role mean?" for an
     * agent-filed task, and it runs in the tool layer where no engine exists. The
     * instance method above stays as the call site every existing caller and
     * characterization test already uses; this is one implementation, not a second
     * one, so the loop's assignment and a filed task's assignment cannot drift
     * apart.
     */
    public static String resolveAssignee(String assignToRole, List<GroupMember> members,
                                         String moderatorAgentId, int taskIndex) {
        if (assignToRole == null || "ALL".equalsIgnoreCase(assignToRole)) {
            // Round-robin across non-moderator members (H3 fix), never a HUMAN one —
            // a person is assigned work explicitly or not at all.
            List<GroupMember> eligible = GroupHumanTasks.nonHuman(members).stream()
                    .filter(m -> !m.agentId().equals(moderatorAgentId))
                    .toList();
            if (eligible.isEmpty()) {
                List<GroupMember> agents = GroupHumanTasks.nonHuman(members);
                return agents.isEmpty() ? null : agents.getFirst().agentId();
            }
            return eligible.get(taskIndex % eligible.size()).agentId();
        }
        if (assignToRole.toUpperCase().startsWith("ROLE:")) {
            String role = assignToRole.substring(5).trim();
            return members.stream()
                    .filter(m -> role.equalsIgnoreCase(m.role()))
                    .map(GroupMember::agentId)
                    .findFirst()
                    .orElse(null);
        }
        // Direct agentId reference
        return TaskListParser.resolveAgent(assignToRole, members);
    }

    /**
     * The document-mutating half of a task failure: fail the task and append the
     * error entry. Callers MUST hold the task-list monitor so this write is ordered
     * against {@code abortWave}'s reset sweep — see the call sites for why the
     * cancel-then-join ordering does not suffice on its own.
     * <p>
     * Split from {@link #notifyTaskFailure} deliberately: the listener is an SSE
     * sink and must not be invoked while holding the monitor.
     */
    public void recordTaskFailure(GroupConversation gc, TaskItem task, GroupMember member,
                                  String errorMessage, int phaseIdx, DiscussionPhase phase,
                                  List<GroupDiscussionException> errors, GroupDiscussionException ex) {
        recordTaskFailure(gc, null, task, member, errorMessage, phaseIdx, phase, errors, ex);
    }

    /**
     * {@link #recordTaskFailure(GroupConversation, TaskItem, GroupMember, String, int, DiscussionPhase, List, GroupDiscussionException)}
     * for the group configured as {@code config}, which decides whether the note
     * may quote the task's subject (see {@link #noteSubject}); {@code null} counts
     * as a group with a reader that requires peer verification.
     */
    public void recordTaskFailure(GroupConversation gc, AgentGroupConfiguration config, TaskItem task, GroupMember member,
                                  String errorMessage, int phaseIdx, DiscussionPhase phase,
                                  List<GroupDiscussionException> errors, GroupDiscussionException ex) {
        try {
            gc.getTaskList().failTask(task.id(), errorMessage);
        } catch (IllegalStateException ise) {
            LOGGER.debugf("Could not fail task '%s' (already terminal): %s", task.id(), ise.getMessage());
        }

        // Add error transcript entry
        synchronized (gc.getTranscript()) {
            // The engine's note, not the member's result: recorded as the engine's, so a
            // peer that verifies is not shown it as an unsigned entry of the member, and
            // quoting no subject the group's records do not count (see noteSubject).
            gc.getTranscript().add(new TranscriptEntry(
                    "system", member.displayName(),
                    "[ERROR] Task '%s' failed: %s".formatted(noteSubject(gc, config, task), errorMessage),
                    phaseIdx, phase.name(), TranscriptEntryType.TASK_RESULT,
                    Instant.now(), null, member.agentId()));
        }

        errors.add(ex);
    }

    /**
     * Emit the failure to SSE clients. Called OUTSIDE the task-list monitor.
     */
    private void notifyTaskFailure(GroupDiscussionEventListener listener, GroupMember member,
                                   String errorMessage, int phaseIdx, DiscussionPhase phase) {
        if (listener != null) {
            listener.onSpeakerComplete(new GroupConversationEventSink.SpeakerCompleteEvent(
                    member.agentId(), member.displayName(),
                    "[ERROR] " + errorMessage, phaseIdx, phase.name()));
        }
    }

    /**
     * A SKIPPED or ERROR turn — or one with no content at all — is no task result.
     */
    static boolean hasNoTaskResult(TranscriptEntry entry) {
        return entry == null || entry.content() == null || entry.content().isBlank()
                || entry.type() == TranscriptEntryType.SKIPPED || entry.type() == TranscriptEntryType.ERROR;
    }

    private static String noResultReason(TranscriptEntry entry) {
        String why = entry != null && entry.errorReason() != null ? entry.errorReason() : "the member produced no result";
        return "No result: " + why;
    }

    public GroupMember findMember(List<GroupMember> members, String agentId) {
        if (agentId == null)
            return null;
        return members.stream()
                .filter(m -> agentId.equals(m.agentId()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Find a member by agentId, searching both static config members and
     * dynamically added members from the conversation.
     */
    public GroupMember findMemberIncludingDynamic(List<GroupMember> configMembers, GroupConversation gc, String agentId) {
        GroupMember member = findMember(configMembers, agentId);
        if (member == null && gc.getDynamicMembers() != null) {
            List<GroupMember> dynamicMembers = gc.getDynamicMembers();
            synchronized (dynamicMembers) {
                member = findMember(dynamicMembers, agentId);
            }
        }
        return member;
    }
}
