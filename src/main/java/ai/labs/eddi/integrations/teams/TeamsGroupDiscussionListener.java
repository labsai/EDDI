/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Streams a group discussion into a Teams channel.
 * <p>
 * Each member's first contribution is a new post in the channel, holding the
 * member's name and a one-line preview; the full text is the first reply in
 * that post's reply chain. Peer feedback goes into the reply chain of the
 * member it addresses, a revision into the member's own chain, and the
 * synthesis is a post of its own. Everything else (start, approval and
 * cancellation notices, decisions, tasks, artifacts) is a reply in the chain of
 * the user's message that started the discussion.
 * <p>
 * Every send goes through {@link TeamsConnectorClient}, which paces it to the
 * channel's limits (7 a second for the whole channel), so a fast discussion
 * waits rather than being refused. A send that fails is logged and skipped: one
 * lost message does not end the discussion.
 * <p>
 * Each member post is reported to {@code onMemberPost} as soon as it exists, so
 * a reply in that chain reaches the member as a follow-up.
 * <p>
 * Text EDDI writes around member output (names, the question, reasons,
 * subjects) is escaped with {@link TeamsMarkdown}; the members' own answers are
 * posted as they are, like any agent answer.
 *
 * @since 6.7.0
 */
public class TeamsGroupDiscussionListener implements GroupDiscussionEventListener {

    private static final Logger LOGGER = Logger.getLogger(TeamsGroupDiscussionListener.class);

    /** A paused discussion is decided in EDDI; Teams shows no card for it yet. */
    static final String PAUSE_NOTICE = "⏸️ **Discussion awaiting approval.** A reviewer decides in EDDI (Manager, REST or MCP); "
            + "the rest of the discussion is shown there, not in this channel.";

    static final String ERROR_NOTICE = "⚠️ The group discussion ran into an error. Please try again.";

    /** At most this many lines of a tally or task list. */
    private static final int MAX_LINES = 6;

    /** Receives each member post, for follow-up routing. */
    @FunctionalInterface
    public interface MemberPostSink {
        void memberPosted(String rootMessageId, String agentId);
    }

    /**
     * What a member said, for a follow-up in its reply chain.
     *
     * @param feedbackReceived
     *            peer feedback addressed to the member, empty when none
     */
    public record AgentContext(String agentId, String displayName, String contribution, String feedbackReceived, String groupQuestion,
            String groupConversationId) {
    }

    private final TeamsConnectorClient connector;
    private final ChannelIntegrationConfiguration integration;
    private final String serviceUrl;
    private final String channelId;
    private final String userRootId;
    private final MemberPostSink sink;

    private final Map<String, String> agentRootIds = new ConcurrentHashMap<>();
    private final Map<String, AgentContext> agentContexts = new ConcurrentHashMap<>();

    private volatile boolean synthesisPhase;
    private volatile boolean synthesisPosted;
    private volatile String groupQuestion;
    private volatile String groupConversationId;

    /**
     * @param channelId
     *            the channel, without {@code ;messageid=}
     * @param userRootId
     *            the root message of the reply chain the user started the
     *            discussion in
     */
    public TeamsGroupDiscussionListener(TeamsConnectorClient connector, ChannelIntegrationConfiguration integration, String serviceUrl,
            String channelId, String userRootId, MemberPostSink sink) {
        this.connector = connector;
        this.integration = integration;
        this.serviceUrl = serviceUrl;
        this.channelId = channelId;
        this.userRootId = userRootId;
        this.sink = sink != null ? sink : (root, agent) -> {
        };
    }

    @Override
    public void onGroupStart(GroupConversationEventSink.GroupStartEvent event) {
        groupQuestion = event.question();
        groupConversationId = event.groupConversationId();
        String style = event.style() == null ? "group" : event.style().replace("_", " ").toLowerCase();
        int members = event.memberAgentIds() == null ? 0 : event.memberAgentIds().size();
        post(userRootId, String.format("🗣️ **%s discussion started**, %d members%s", TeamsMarkdown.escape(style), members,
                TeamsMarkdown.quote(event.question())));
    }

    @Override
    public void onSpeakerComplete(GroupConversationEventSink.SpeakerCompleteEvent event) {
        if (event.response() == null || event.response().isBlank()) {
            return;
        }
        if (synthesisPhase) {
            postSynthesis(nameOf(event.displayName(), event.agentId()), event.response());
            return;
        }
        if (event.targetAgentId() != null) {
            postFeedback(event);
        } else if (agentRootIds.containsKey(event.agentId())) {
            postRevision(event);
        } else {
            postFirstContribution(event);
        }
    }

    @Override
    public void onSynthesisStart(GroupConversationEventSink.SynthesisStartEvent event) {
        synthesisPhase = true;
    }

    @Override
    public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
        synthesisPhase = false;
        if (!synthesisPosted && event.synthesizedAnswer() != null && !event.synthesizedAnswer().isBlank()) {
            postSynthesis("Moderator", event.synthesizedAnswer());
        }
    }

    @Override
    public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
        synthesisPhase = false;
        post(userRootId, ERROR_NOTICE);
    }

    @Override
    public void onCancelled(GroupConversationEventSink.CancelledEvent event) {
        String who = event.cancelledBy() != null ? " by " + TeamsMarkdown.escape(event.cancelledBy()) : "";
        String reason = event.reason() != null && !event.reason().isBlank() ? TeamsMarkdown.quote(event.reason()) : "";
        post(userRootId, "🛑 **Discussion cancelled**" + who + reason);
    }

    @Override
    public void onHitlPause(GroupConversationEventSink.HitlPauseEvent event) {
        String reason = event.reason() != null && !event.reason().isBlank() ? TeamsMarkdown.quote(event.reason()) : "";
        String id = groupConversationId != null ? "\n\nDiscussion `" + TeamsMarkdown.escape(groupConversationId) + "`" : "";
        post(userRootId, PAUSE_NOTICE + id + reason);
    }

    @Override
    public void onHitlResume(GroupConversationEventSink.HitlResumeEvent event) {
        String verdict = event.verdict() != null ? event.verdict() : "resolved";
        String emoji = "APPROVED".equalsIgnoreCase(verdict) ? "✅" : "REJECTED".equalsIgnoreCase(verdict) ? "⛔" : "ℹ️";
        String who = event.decidedBy() != null ? " by " + TeamsMarkdown.escape(event.decidedBy()) : "";
        String note = event.note() != null && !event.note().isBlank() ? TeamsMarkdown.quote(event.note()) : "";
        post(userRootId, String.format("%s **Discussion %s**%s%s", emoji, TeamsMarkdown.escape(verdict.toLowerCase()), who, note));
    }

    @Override
    public void onMemberPauseSkipped(GroupConversationEventSink.MemberPauseSkippedEvent event) {
        String name = nameOf(event.displayName(), event.agentId());
        String reason = event.reason() != null && !event.reason().isBlank() ? " (" + TeamsMarkdown.escape(event.reason()) + ")" : "";
        post(userRootId, String.format("⚠️ **%s** asked for approval mid-turn, which a group discussion does not support; its turn was "
                + "skipped%s.", TeamsMarkdown.escape(name), reason));
    }

    @Override
    public void onHumanInputRequested(GroupConversationEventSink.HumanInputRequestedEvent event) {
        if (event == null || event.memberId() == null) {
            return;
        }
        String name = nameOf(event.displayName(), event.memberId());
        String what = event.detail() != null && event.detail().isTieBreak()
                ? "🗳️ There is a tie, and **%s** decides it in **%s**."
                : event.detail() != null && event.detail().isTask()
                        ? "📋 **%s**: a task assigned to you is ready in **%s**."
                        : "🙋 **%s**: it is your turn in **%s**.";
        post(userRootId, String.format(what, TeamsMarkdown.escape(name), TeamsMarkdown.escape(String.valueOf(event.phaseName())))
                + " Respond in EDDI (discussion `" + TeamsMarkdown.escape(String.valueOf(groupConversationId)) + "`).");
    }

    @Override
    public void onDecisionReached(GroupConversationEventSink.DecisionReachedEvent event) {
        var decision = event.decision();
        if (decision == null || decision.type() == DecisionType.NONE) {
            return;
        }
        var text = new StringBuilder("⚖️ **Decision reached** (").append(decision.type()).append(')');
        if (decision.winner() != null && !decision.winner().isBlank()) {
            text.append("\n\nWinner: **").append(TeamsMarkdown.escape(preview(decision.winner(), 120))).append("**");
        }
        if (decision.outcome() != null && !decision.outcome().isBlank()) {
            text.append(TeamsMarkdown.quote(preview(decision.outcome(), 600)));
        }
        post(userRootId, text.toString());
    }

    @Override
    public void onTaskPlanCreated(GroupConversationEventSink.TaskPlanCreatedEvent event) {
        List<GroupConversationEventSink.TaskSummary> tasks = event.tasks();
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        var text = new StringBuilder("📝 **Task plan").append(event.preConfigured() ? " loaded**" : " created**");
        for (int i = 0; i < Math.min(tasks.size(), MAX_LINES); i++) {
            var task = tasks.get(i);
            text.append("\n\n").append(i + 1).append(". ").append(TeamsMarkdown.escape(preview(task.subject(), 120)));
            if (task.assignedTo() != null && !task.assignedTo().isBlank()) {
                text.append(", assigned to ").append(TeamsMarkdown.escape(task.assignedTo()));
            }
        }
        if (tasks.size() > MAX_LINES) {
            text.append("\n\n… and ").append(tasks.size() - MAX_LINES).append(" more");
        }
        post(userRootId, text.toString());
    }

    @Override
    public void onTaskVerified(GroupConversationEventSink.TaskVerifiedEvent event) {
        String status = event.passed() ? "✅ passed" : "❌ failed";
        String feedback = event.feedback() != null && !event.feedback().isBlank() ? TeamsMarkdown.quote(preview(event.feedback(), 600)) : "";
        post(userRootId, "**Task " + TeamsMarkdown.escape(preview(event.taskSubject(), 120)) + "**: " + status + feedback);
    }

    @Override
    public void onArtifactUpdated(GroupConversationEventSink.ArtifactUpdatedEvent event) {
        if (event == null || event.name() == null) {
            return;
        }
        String verb = event.created() ? "📄 created" : "✏️ updated";
        String by = event.editorAgentId() != null && !event.editorAgentId().isBlank() ? " by " + TeamsMarkdown.escape(event.editorAgentId()) : "";
        String fin = "FINAL".equals(event.status()) ? ", final" : "";
        post(userRootId, String.format("Artifact **%s** %s (v%d)%s%s", TeamsMarkdown.escape(event.name()), verb, event.version(), by, fin));
    }

    // ─── Posts ───

    private void postFirstContribution(GroupConversationEventSink.SpeakerCompleteEvent event) {
        String name = nameOf(event.displayName(), event.agentId());
        String root = post(null, "🟢 **" + TeamsMarkdown.escape(name) + "**\n\n_" + TeamsMarkdown.escape(preview(event.response(), 150)) + "_");
        // Kept only as far as a follow-up uses it: the record lives for a day.
        agentContexts.put(event.agentId(), new AgentContext(event.agentId(), name, TeamsGroupDiscussions.cut(event.response()), "",
                TeamsGroupDiscussions.cut(groupQuestion), groupConversationId));
        if (root == null) {
            // No post to hang it on: the answer goes into the user's chain.
            post(userRootId, "🟢 **" + TeamsMarkdown.escape(name) + "**\n\n" + event.response());
            return;
        }
        agentRootIds.put(event.agentId(), root);
        sink.memberPosted(root, event.agentId());
        post(root, event.response());
    }

    private void postFeedback(GroupConversationEventSink.SpeakerCompleteEvent event) {
        String name = nameOf(event.displayName(), event.agentId());
        String target = nameOf(event.targetDisplayName(), event.targetAgentId());
        String root = agentRootIds.get(event.targetAgentId());
        post(root != null ? root : userRootId,
                "💬 **" + TeamsMarkdown.escape(name) + "** → **" + TeamsMarkdown.escape(target) + "**\n\n" + event.response());
        agentContexts.computeIfPresent(event.targetAgentId(), (id, ctx) -> new AgentContext(ctx.agentId(), ctx.displayName(),
                ctx.contribution(), feedbackSoFar(ctx.feedbackReceived(), name, event.response()),
                ctx.groupQuestion(), ctx.groupConversationId()));
    }

    private void postRevision(GroupConversationEventSink.SpeakerCompleteEvent event) {
        String name = nameOf(event.displayName(), event.agentId());
        post(agentRootIds.get(event.agentId()), "🔄 **" + TeamsMarkdown.escape(name) + " (revised)**\n\n" + event.response());
        agentContexts.computeIfPresent(event.agentId(), (id, ctx) -> new AgentContext(ctx.agentId(), ctx.displayName(),
                TeamsGroupDiscussions.cut(event.response()),
                ctx.feedbackReceived(), ctx.groupQuestion(), ctx.groupConversationId()));
    }

    /**
     * The feedback a member received, as far as a follow-up uses it: the first
     * {@link TeamsGroupDiscussions#MAX_CONTEXT_CHARS} characters, so once that is
     * full later feedback is not kept.
     */
    static String feedbackSoFar(String received, String from, String response) {
        return TeamsGroupDiscussions.cut((received.isEmpty() ? "" : received + "\n") + "From " + from + ": " + response);
    }

    private void postSynthesis(String name, String response) {
        synthesisPosted = true;
        synthesisPhase = false;
        String root = post(null,
                "📋 **Synthesis** (by " + TeamsMarkdown.escape(name) + ")\n\n_" + TeamsMarkdown.escape(preview(response, 200)) + "_");
        post(root != null ? root : userRootId, response);
    }

    /**
     * One message: into the reply chain of {@code rootId}, or a new post when it is
     * {@code null}.
     *
     * @return the id of the message, or {@code null} when it was not sent
     */
    private String post(String rootId, String text) {
        try {
            // A chain reply goes to <channel>;messageid=<root>, the form every other Teams
            // answer uses; the pacing key strips the suffix, so the channel shares one
            // budget.
            String conversation = rootId == null ? channelId : channelId + ";messageid=" + rootId;
            return connector.sendText(integration, serviceUrl, conversation, rootId, text);
        } catch (RuntimeException e) {
            LOGGER.warnf("[TEAMS] Group discussion %s: a message could not be posted: %s", groupConversationId, e.getMessage());
            return null;
        }
    }

    private static String nameOf(String displayName, String id) {
        return displayName != null && !displayName.isBlank() ? displayName : String.valueOf(id);
    }

    /**
     * The first line that is not empty, a heading, a rule or a code fence, cut to
     * {@code max} characters.
     */
    static String preview(String text, int max) {
        if (text == null || text.isBlank()) {
            return "…";
        }
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("```") || trimmed.matches("^[-─═*_]{3,}$")) {
                continue;
            }
            trimmed = trimmed.replaceAll("\\*\\*(.+?)\\*\\*", "$1");
            return trimmed.length() > max ? trimmed.substring(0, max) + "…" : trimmed;
        }
        return text.length() > max ? text.substring(0, max) + "…" : text.strip();
    }

    // ─── Accessors ───

    /**
     * The context of a member, for a follow-up; {@code null} when it has not
     * spoken.
     */
    public AgentContext agentContext(String agentId) {
        return agentContexts.get(agentId);
    }

    /** The question the discussion started with. */
    String groupQuestion() {
        return groupQuestion;
    }
}
