/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.a2a.A2AConversations;
import java.util.function.BooleanSupplier;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IRestGroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupAttachmentRejectedException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDepthExceededException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService.Refusal;
import ai.labs.eddi.engine.attachments.ShareResult;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.llm.tools.AttachmentShareBinding.AnswerReaders;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * LLM tool that starts a discussion of another agent group and waits for its
 * answer ({@code delegate_to_group}). Constructed per tool assembly by
 * {@code DynamicAgentToolsProvider}, bound to the calling conversation; it
 * never takes a conversation, user or file reference from the model (I1).
 * <p>
 * Guards, in order: dynamic agents enabled and {@code allowDelegation} on; the
 * group on the governing policy's {@code allowedGroupTargets} (an empty list
 * refuses everything); not the group whose discussion this turn belongs to; the
 * bound user may use the group (the same USE check {@code converseWithAgent}
 * applies to agents); the group depth ({@code eddi.groups.max-depth});
 * {@code maxDelegationsPerTask}. Only then are files vetted and the discussion
 * started. The discussion runs under its own cost ceiling
 * ({@code protocol.maxCostPerDiscussion}).
 * <p>
 * The discussion is synchronous. The tool waits at most its wait budget (the
 * policy's {@code delegationTimeoutSeconds}, cut to fit inside the tool's own
 * execution timeout) and then answers with the discussion's id and status; the
 * discussion keeps running.
 *
 * @since 6.7.0
 */
@Vetoed // Instantiated per tool assembly by DynamicAgentToolsProvider — not a CDI bean
public class DelegateToGroupTool {

    private static final Logger LOGGER = Logger.getLogger(DelegateToGroupTool.class);

    private static final String SHARED_NOTE = "📎 Handed to the group: ";

    private final GroupDiscussionLauncher launcher;
    private volatile BooleanSupplier peerOrigin = () -> false;
    private volatile Function<String, DiscussionPeople> people = groupId -> DiscussionPeople.unknown();
    private volatile Supplier<AnswerReaders> answerReaders = () -> null;
    private final String userId;
    private final String sourceConversationId;
    private final DynamicAgentConfig config;
    private final int currentGroupDepth;
    private final String currentGroupId;
    private final BiPredicate<String, String> useCheck;
    private final TurnCounter delegationCount;
    private final AttachmentShareBinding shareBinding;
    private final long waitMillis;

    /**
     * @param launcher
     *            starts the discussion
     * @param userId
     *            the bound conversation's user — the discussion runs as them
     * @param sourceConversationId
     *            the bound conversation: the only source files are taken from
     * @param config
     *            the governing group policy; {@code null} refuses everything
     * @param currentGroupDepth
     *            the depth of the discussion this turn belongs to; the new one runs
     *            one deeper
     * @param currentGroupId
     *            the group of the discussion this turn belongs to, or {@code null}
     * @param useCheck
     *            {@code (groupId, principal) -> may that principal use the group};
     *            {@code null} skips it (direct construction only)
     * @param delegationCount
     *            the turn's delegation count for this task, shared with
     *            {@code converseWithAgent}; {@code null} counts per instance
     * @param shareBinding
     *            the files side, or {@code null} when files cannot be handed on
     * @param waitMillis
     *            how long to wait for the discussion before answering with its id
     */
    public DelegateToGroupTool(GroupDiscussionLauncher launcher, String userId, String sourceConversationId, DynamicAgentConfig config,
            int currentGroupDepth, String currentGroupId, BiPredicate<String, String> useCheck, TurnCounter delegationCount,
            AttachmentShareBinding shareBinding, long waitMillis) {
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.userId = userId;
        this.sourceConversationId = sourceConversationId;
        this.config = config;
        this.currentGroupDepth = Math.max(0, currentGroupDepth);
        this.currentGroupId = currentGroupId;
        this.useCheck = useCheck;
        this.delegationCount = delegationCount != null ? delegationCount : TurnCounter.local();
        this.shareBinding = shareBinding;
        this.waitMillis = Math.max(1L, waitMillis);
    }

    /**
     * How this tool learns whether an A2A peer reached the conversation it acts
     * for; asked before a discussion is started.
     */
    public DelegateToGroupTool markPeerOrigin(BooleanSupplier peerOrigin) {
        this.peerOrigin = peerOrigin;
        return this;
    }

    /**
     * Who is in a group, asked before a file is handed to it. Without it no library
     * file is handed on.
     */
    public DelegateToGroupTool withPeople(Function<String, DiscussionPeople> people) {
        this.people = people;
        return this;
    }

    /**
     * Who reads the group's answer in the discussion this turn answers into, asked
     * before a file is handed on; {@code null} from it means no discussion.
     */
    public DelegateToGroupTool withAnswerReaders(Supplier<AnswerReaders> answerReaders) {
        this.answerReaders = answerReaders;
        return this;
    }

    @Tool("Start a discussion of another agent group on a question and receive its synthesized "
            + "answer. Only the groups this agent is allowed to delegate to can be used. If the discussion takes longer than "
            + "the wait limit, you receive its groupConversationId and status instead; it keeps running.")
    public String delegateToGroup(@P("The ID of the group to start a discussion with") String groupId,
                                  @P("The question or instruction for the group") String instruction) {
        return delegate(groupId, instruction, null);
    }

    /**
     * The body both tool classes run; only {@link DelegateToGroupAndFilesTool}
     * passes {@code attachments}.
     */
    String delegate(String groupId, String instruction, List<String> attachments) {
        if (groupId == null || groupId.isBlank()) {
            return "⚠️ Group ID is required.";
        }
        if (instruction == null || instruction.isBlank()) {
            return "⚠️ Instruction is required.";
        }
        if (instruction.length() > IRestGroupConversation.MAX_QUESTION_CHARS) {
            return "⚠️ The instruction is too long (%d characters; at most %d).".formatted(instruction.length(),
                    IRestGroupConversation.MAX_QUESTION_CHARS);
        }
        String target = groupId.strip();

        // --- Guardrail: dynamic agents on at all ---
        if (config == null || !config.isEnabled() || !config.isAllowDelegation()) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: dynamic agents or delegation are off", sanitize(target));
            return "⚠️ Delegating to a group is not enabled for this agent.";
        }

        // --- Guardrail: the allow-list; empty means none ---
        List<String> allowed = config.getAllowedGroupTargets() == null
                ? List.of()
                : config.getAllowedGroupTargets().stream().filter(Objects::nonNull).map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (allowed.isEmpty()) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: allowedGroupTargets is empty", sanitize(target));
            return "⚠️ Delegating to a group is not enabled for this agent.";
        }
        if (!allowed.contains(target)) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: not in allowedGroupTargets", sanitize(target));
            return "⚠️ Group '%s' is not an allowed delegation target. Allowed: %s".formatted(target, allowed);
        }

        // --- Guardrail: not the discussion this turn is part of ---
        if (target.equals(currentGroupId)) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: it is the group of this discussion", sanitize(target));
            return "⚠️ Group '%s' is the group this discussion belongs to; it cannot be started from inside itself.".formatted(target);
        }

        // --- Guardrail: the user may use the group ---
        if (useCheck != null && !useCheck.test(target, userId)) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: the user has no access to it", sanitize(target));
            return "⚠️ Group '%s' is not available to this user, so it cannot be started.".formatted(target);
        }

        // --- Guardrail: group depth ---
        int nextDepth = currentGroupDepth + 1;
        int maxDepth = launcher.maxDepth();
        if (nextDepth > maxDepth) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: depth %d would exceed eddi.groups.max-depth=%d",
                    sanitize(target), nextDepth, maxDepth);
            return "⚠️ Maximum group depth (%d) reached — no further group discussion can be started from here. Answer directly."
                    .formatted(maxDepth);
        }

        // --- Guardrail: delegations per task (shared with converseWithAgent) ---
        if (delegationCount.increment() > config.getMaxDelegationsPerTask()) {
            LOGGER.warnf("[DELEGATE-GROUP] Delegation to group '%s' refused: maxDelegationsPerTask=%d exhausted", sanitize(target),
                    config.getMaxDelegationsPerTask());
            return "⚠️ Maximum delegations for this task (%d) reached.".formatted(config.getMaxDelegationsPerTask());
        }

        // --- Files: vetted against this conversation's listing; names only (I1) ---
        StringBuilder filesNote = new StringBuilder();
        List<ShareResult.Shared> vetted = vetFiles(target, attachments, filesNote);
        List<Attachment> handed = new ArrayList<>(vetted.size());
        for (ShareResult.Shared shared : vetted) {
            AttachmentSelector selector = shared.selector();
            Attachment attachment = new Attachment(shared.mimeType(), shared.fileName(), shared.sizeBytes(), selector.storageRef());
            var metadata = selector.toMetadata();
            if (!metadata.isEmpty()) {
                attachment.setMetadata(metadata);
            }
            handed.add(attachment);
        }

        AtomicReference<String> startedId = new AtomicReference<>();
        GroupDiscussionEventListener listener = new GroupDiscussionEventListener() {
            @Override
            public void onGroupStart(GroupConversationEventSink.GroupStartEvent event) {
                startedId.set(event.groupConversationId());
            }
        };
        String result;
        try {
            // the discussion runs on its own thread: carry this turn's org binding across
            // the hand-off
            Callable<GroupConversation> prepared = launcher.prepare(target, instruction, userId, nextDepth, listener, handed,
                    sourceConversationId, handed.isEmpty() ? -1 : shareBinding.currentDepth() + 1,
                    handed.isEmpty() ? -1 : shareBinding.maxDepth());
            boolean peer = peerOrigin.getAsBoolean();
            Callable<GroupConversation> work = OrgPropagation.wrap(() -> A2AConversations.callAsPeerDiscussion(peer, prepared));
            CompletableFuture<GroupConversation> future = new CompletableFuture<>();
            Thread.ofVirtual().name("delegate-to-group").start(() -> {
                try {
                    future.complete(work.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
            GroupConversation gc = future.get(waitMillis, TimeUnit.MILLISECONDS);
            result = finished(target, gc, vetted, filesNote);
        } catch (TimeoutException e) {
            result = stillRunning(target, startedId.get(), vetted, filesNote,
                    "⏳ The group discussion is still running (groupConversationId: %s, status: IN_PROGRESS); it did not finish within "
                            + "the wait limit of %ds. It keeps running: its answer is not available in this turn.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = stillRunning(target, startedId.get(), vetted, filesNote,
                    "⚠️ Stopped waiting for the group discussion (groupConversationId: %s, status: IN_PROGRESS; wait limit %ds). "
                            + "It may still be running.");
        } catch (ExecutionException e) {
            result = failedToStart(target, e.getCause(), vetted, startedId.get());
        } catch (RuntimeException e) {
            result = failedToStart(target, e, vetted, startedId.get());
        }
        return filesNote.isEmpty() ? result : filesNote + result;
    }

    private List<ShareResult.Shared> vetFiles(String groupId, List<String> attachments, StringBuilder filesNote) {
        if (attachments == null || attachments.stream().allMatch(a -> a == null || a.isBlank())) {
            return List.of();
        }
        if (shareBinding == null) {
            filesNote.append("⚠️ Files not handed on: ").append(Refusal.UNAVAILABLE.text()).append(".\n");
            return List.of();
        }
        ShareResult vetted = shareBinding.vetForGroup(attachments, people.apply(groupId), answerReaders.get());
        if (!vetted.refused().isEmpty()) {
            boolean capped = false;
            List<String> reasons = new ArrayList<>();
            for (ShareResult.Refused refused : vetted.refused()) {
                reasons.add(refused.requestedName() + " (" + refused.reason() + ")");
                capped |= Refusal.FILES_PER_SHARE.text().equals(refused.reason());
            }
            filesNote.append("⚠️ Not handed on: ").append(String.join("; ", reasons)).append('.');
            if (capped) {
                filesNote.append(" At most ").append(shareBinding.maxFilesPerShare()).append(" files can be handed on per call.");
            }
            filesNote.append('\n');
            // A refused file that is not just the tail past the per-call cap would leave
            // the
            // survivors in an earlier slot than the one the model named: a task that
            // selects
            // its input by position could then run on the wrong file. Hand on nothing.
            if (!vetted.shared().isEmpty() && vetted.refused().stream().anyMatch(r -> !Refusal.FILES_PER_SHARE.text().equals(r.reason()))) {
                filesNote.append("⚠️ No file was handed on, so the order of the files cannot shift; name only files that can be handed on.\n");
                return List.of();
            }
        }
        return vetted.shared();
    }

    private String finished(String groupId, GroupConversation gc, List<ShareResult.Shared> vetted, StringBuilder filesNote) {
        if (gc == null) {
            return "❌ The discussion of group '%s' returned no result.".formatted(groupId);
        }
        // What the discussion actually holds: its start drops a reference it may not
        // take, with only a log line, so the model is told what did not arrive.
        Set<AttachmentSelector> held = gc.getAttachmentSelectors() == null ? Set.of() : new HashSet<>(gc.getAttachmentSelectors());
        List<ShareResult.Shared> delivered = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (ShareResult.Shared shared : vetted) {
            if (held.contains(shared.selector())) {
                delivered.add(shared);
            } else {
                missing.add(shared.fileName());
            }
        }
        if (shareBinding != null) {
            shareBinding.recordGroupDelivered(gc.getId(), delivered);
        }
        if (!delivered.isEmpty()) {
            filesNote.append(SHARED_NOTE).append(String.join(", ", delivered.stream().map(ShareResult.Shared::fileName).toList()))
                    .append(".\n");
        }
        if (!missing.isEmpty()) {
            filesNote.append("⚠️ Not delivered to the group: ").append(String.join(", ", missing)).append(".\n");
        }
        GroupConversationState state = gc.getState();
        String id = gc.getId();
        if (state == GroupConversationState.COMPLETED || state == GroupConversationState.CLOSED) {
            String answer = gc.getSynthesizedAnswer();
            LOGGER.debugf("[DELEGATE-GROUP] Group '%s' answered in discussion '%s'", sanitize(groupId), id);
            return "✅ Group discussion answer (groupConversationId: %s):\n%s".formatted(id,
                    answer != null && !answer.isBlank() ? answer : "[no answer]");
        }
        if (state == GroupConversationState.AWAITING_APPROVAL || state == GroupConversationState.AWAITING_HUMAN_INPUT) {
            return ("PAUSED: the group discussion %s is waiting for a person (status: %s); it has no answer yet. "
                    + "Tell the user; the discussion continues once a person acts on it.").formatted(id, state);
        }
        // FAILED, REJECTED, CANCELLED or anything else: a status, never an answer.
        return "⚠️ The group discussion %s ended without an answer (status: %s). This is not the group's answer.".formatted(id,
                state);
    }

    private String stillRunning(String groupId, String startedId, List<ShareResult.Shared> vetted, StringBuilder filesNote,
                                String template) {
        LOGGER.warnf("[DELEGATE-GROUP] Stopped waiting for group '%s' after %dms", sanitize(groupId), waitMillis);
        if (startedId == null) {
            // Not started yet (or its start is still storing the files): no id to give.
            return "⏳ The discussion of group '%s' is still starting; it did not report an id within the wait limit of %ds."
                    .formatted(groupId, waitSeconds());
        }
        if (shareBinding != null && !vetted.isEmpty()) {
            // The start event follows the file intake, so the files were handed over;
            // whether each was taken is known only once the discussion returns.
            shareBinding.recordGroupDelivered(startedId, vetted);
            filesNote.append(SHARED_NOTE).append(String.join(", ", vetted.stream().map(ShareResult.Shared::fileName).toList()))
                    .append(" (not yet confirmed).\n");
        }
        return template.formatted(startedId, waitSeconds());
    }

    private String failedToStart(String groupId, Throwable cause, List<ShareResult.Shared> vetted, String startedId) {
        if (startedId != null) {
            // The discussion exists (its start event fired after the file intake): give its
            // id and
            // status so the caller can find it, and do not claim the files were not handed
            // on.
            LOGGER.errorf("[DELEGATE-GROUP] Discussion '%s' of group '%s' failed after it started: %s", sanitize(startedId), sanitize(groupId),
                    cause != null ? cause.getClass().getSimpleName() : "unknown");
            return "⚠️ The group discussion %s failed after it started (groupConversationId: %s, status: FAILED). This is not the group's answer.%s"
                    .formatted(startedId, startedId, vetted.isEmpty() ? "" : " Files may already have been handed to it.");
        }
        String filesLost = vetted.isEmpty() ? "" : " No file was handed on.";
        if (cause instanceof GroupDepthExceededException) {
            return "⚠️ Maximum group depth reached — the discussion of group '%s' cannot be started from here.%s".formatted(groupId,
                    filesLost);
        }
        if (cause instanceof IResourceStore.ResourceNotFoundException) {
            return "⚠️ Group '%s' was not found.%s".formatted(groupId, filesLost);
        }
        if (cause instanceof GroupAttachmentRejectedException rejected) {
            return "⚠️ The discussion of group '%s' was refused because of its files: %s".formatted(groupId, rejected.getMessage());
        }
        if (cause instanceof GroupDiscussionException discussion) {
            return "⚠️ The discussion of group '%s' could not run: %s".formatted(groupId, discussion.getMessage());
        }
        if (cause instanceof RejectedExecutionException) {
            return "⚠️ The discussion of group '%s' could not be started now; try again later.%s".formatted(groupId, filesLost);
        }
        LOGGER.errorf("[DELEGATE-GROUP] Discussion of group '%s' failed: %s", sanitize(groupId),
                cause != null ? cause.getClass().getSimpleName() : "unknown");
        return "❌ The discussion of group '%s' failed.%s".formatted(groupId, filesLost);
    }

    private long waitSeconds() {
        return Math.max(1L, (waitMillis + 999) / 1000);
    }
}
