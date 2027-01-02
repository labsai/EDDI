/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.hitl.model.HitlNotifyConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.events.GroupHitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore.SlackApprovalRecord;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Posts the Slack approval card for <b>every</b> committed pause whose agent or
 * group names a Slack channel integration ({@code hitlConfig.notify.slack}), or
 * that falls to the deployment default
 * ({@code eddi.slack.hitl.notify.default-integration}) — not only for
 * conversations and discussions a Slack message started. A schedule, a team
 * cadence, a webhook-triggered agent or a REST/MCP conversation that pauses
 * reaches its approvers in Slack the same way.
 * <p>
 * <b>Trigger.</b> {@link HitlPauseCommittedEvent} and
 * {@link GroupHitlPauseCommittedEvent}, fired asynchronously once a pause is
 * durable. Nothing polls for pauses.
 * <p>
 * <b>The same card, the same security.</b> The card is built from the stored
 * pause exactly as the Slack-started path builds it: the redacted tool-call
 * preview, the approval context only when the integration opts in
 * ({@code hitlApprovalContext}), buttons only when it lists
 * {@code hitlApproverUserIds}. Before the card is posted an approval record is
 * written for {@code (integration, subject, pause)} with a fresh card id that
 * goes into the buttons, so {@link SlackInteractivityHandler} accepts a click
 * only from this card, only for the pause it was posted for, only from that
 * integration's approvers and workspace. The integration's own bot token posts
 * into its own approval channel; the agent configuration chooses an
 * integration, never a channel or a token.
 * <p>
 * <b>One card per pause and integration.</b> The record doubles as the
 * idempotency marker, so a pause that the Slack thread path also announces
 * through the same integration gets one card, whichever path writes the record
 * first. That path then posts it with the retries both share
 * ({@link SlackApprovalCardPoster}), since the other one does not come back.
 * <p>
 * <b>Resolution.</b> The card's {@code ts} is kept on the record. When the
 * pause ends anywhere — a button, the Manager, REST or MCP, a timeout, a cancel
 * — the card's buttons are replaced by the outcome: at once for a conversation
 * ({@link HitlResumeCompletedEvent}, on the card of the pause it decided only),
 * and by {@link #sweep()} for everything that event does not cover (group
 * discussions, a cancel, a pause replaced by a new one, a deleted subject). The
 * record is then removed. It is kept, and the next sweep retries, while Slack
 * cannot be reached and while no integration of the card's name with a usable
 * bot token is found — for {@link #KEEP_WITHOUT_INTEGRATION} at most, after
 * which the card is given up. The sweep leaves a conversation's card alone
 * while the conversation is {@code IN_PROGRESS}, since that may be a resume of
 * the card's own pause that fails and restores it.
 * <p>
 * <b>Known limits.</b> A group discussion stays {@code IN_PROGRESS} for the
 * rest of its run after an approval and has no resume event, so its card is
 * retired as soon as the sweep sees the discussion running; a group resume that
 * then fails restores the pause without a card (resolve it in the Manager, REST
 * or MCP). And the record is written before the card is posted, so it outlives
 * its post in two cases: the process stops after the record is written and
 * before the post returns, or Slack accepts the card but its {@code ts} cannot
 * be stored. The record then marks the pause as announced until it expires, so
 * the pause gets no second card and the sweep cannot retire the first. A post
 * that returns no {@code ts}, an interrupted one included, deletes its record,
 * so a card Slack accepted anyway can stay visible without a record, untracked.
 * <p>
 * Best-effort throughout: a failure here never affects the pause.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class SlackPauseNotifier {

    private static final Logger LOGGER = Logger.getLogger(SlackPauseNotifier.class);

    static final String CHANNEL_TYPE_SLACK = "slack";
    static final String METER = "eddi.slack.hitl.notify";

    /** Cards one sweep checks. */
    static final int SWEEP_BATCH = 50;
    /** Pages one sweep reads at most. */
    static final int SWEEP_PAGES = 20;
    /**
     * How long a card whose pause has ended waits for its integration, from the
     * moment this node first missed it. "Not found" does not mean deleted: the
     * integration can be unreadable right now, being renamed, or without its bot
     * token because the vault does not answer, and without the record nothing
     * replaces the card's buttons any more.
     */
    static final Duration KEEP_WITHOUT_INTEGRATION = Duration.ofHours(24);
    /** Where the next sweep resumes in the oldest-first list of tracked cards. */
    private volatile int sweepCursor;
    /**
     * Card id → when the card's integration was first missed. In memory: a restart
     * starts the wait again, and the record's own expiry ends it in any case.
     */
    private final Cache<String, Long> integrationMissedAt = Caffeine.newBuilder().expireAfterWrite(KEEP_WITHOUT_INTEGRATION.multipliedBy(2))
            .maximumSize(10_000).build();
    /** The clock of that wait. Package-private for tests. */
    LongSupplier clock = System::currentTimeMillis;

    static final String RESOLVED_TEXT = "✔️ This approval request is no longer waiting — it was decided, cancelled or expired.";
    static final String GROUP_REJECTED_TEXT = "⛔ Rejected — the discussion did not continue past this approval.";
    static final String GROUP_CANCELLED_TEXT = "🛑 The discussion was cancelled — this approval request is no longer waiting.";
    static final String GROUP_DECIDED_TEXT = "✔️ This approval request was decided — the discussion has moved on.";

    private final IConversationMemoryStore conversationMemoryStore;
    private final IGroupConversationStore groupConversationStore;
    private final IAgentStore agentStore;
    private final IAgentGroupStore groupStore;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final ChannelTargetRouter channelTargetRouter;
    private final SlackWebApiClient slackApi;
    private final ISlackApprovalRecordStore approvalRecords;
    private final MeterRegistry meterRegistry;
    private final SlackNotifyAccess notifyAccess;
    private final String defaultIntegration;
    /**
     * The Slack API retry budget for posting a card; {@code null} (direct
     * construction) means the default number of attempts with no wait between them.
     */
    @Inject
    SlackConfig slackConfig;

    /**
     * Whether the integration's approver list may decide. Field-injected; null in
     * hand-built tests, where it may.
     */
    @Inject
    ChannelApproverAuthority approverAuthority;

    @Inject
    public SlackPauseNotifier(IConversationMemoryStore conversationMemoryStore, IGroupConversationStore groupConversationStore,
            IAgentStore agentStore, IAgentGroupStore groupStore, IDocumentDescriptorStore documentDescriptorStore,
            ChannelTargetRouter channelTargetRouter, SlackWebApiClient slackApi, ISlackApprovalRecordStore approvalRecords,
            MeterRegistry meterRegistry, SlackNotifyAccess notifyAccess,
            @ConfigProperty(name = "eddi.slack.hitl.notify.default-integration") Optional<String> defaultIntegration) {
        this.conversationMemoryStore = conversationMemoryStore;
        this.groupConversationStore = groupConversationStore;
        this.agentStore = agentStore;
        this.groupStore = groupStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.channelTargetRouter = channelTargetRouter;
        this.slackApi = slackApi;
        this.approvalRecords = approvalRecords;
        this.meterRegistry = meterRegistry;
        this.notifyAccess = notifyAccess;
        String configured = defaultIntegration == null ? null : defaultIntegration.map(String::trim).orElse(null);
        this.defaultIntegration = configured == null || configured.isEmpty() ? null : configured;
    }

    @PostConstruct
    void registerMeters() {
        for (String outcome : List.of("posted", "duplicate", "failed", "no_integration", "not_permitted", "no_channel", "no_token", "resolved")) {
            counter(outcome);
        }
        if (defaultIntegration != null) {
            LOGGER.infof("Slack approval cards for pauses without hitlConfig.notify.slack go to integration '%s' "
                    + "(eddi.slack.hitl.notify.default-integration)", sanitize(defaultIntegration));
        }
    }

    private Counter counter(String outcome) {
        return meterRegistry.counter(METER, "outcome", outcome);
    }

    private void count(String outcome) {
        counter(outcome).increment();
    }

    // --- Triggers ------------------------------------------------------------

    void onPauseCommitted(@ObservesAsync HitlPauseCommittedEvent event) {
        try {
            notifyConversationPause(event.conversationId(), event.pauseId());
        } catch (RuntimeException e) {
            LOGGER.warnf("Slack approval card for conversation %s failed: %s", sanitize(event.conversationId()), e.getMessage());
        }
    }

    void onGroupPauseCommitted(@ObservesAsync GroupHitlPauseCommittedEvent event) {
        // asynchronous: no request bound this thread; the event carries the org (plan
        // §6.3)
        OrgContext.runAs(event.org(), () -> onGroupPauseCommittedBound(event));
    }

    private void onGroupPauseCommittedBound(GroupHitlPauseCommittedEvent event) {
        try {
            notifyGroupPause(event.groupConversationId(), event.pauseId());
        } catch (RuntimeException e) {
            LOGGER.warnf("Slack approval card for group conversation %s failed: %s", sanitize(event.groupConversationId()),
                    e.getMessage());
        }
    }

    void onResumeCompleted(@ObservesAsync HitlResumeCompletedEvent event) {
        if (cannotPost()) {
            return;
        }
        try {
            var snapshot = event.snapshot();
            if (event.conversationId() == null || snapshot == null || snapshot.getAgentId() == null) {
                return; // the sweep resolves it
            }
            String integrationName = integrationFor(readAgent(snapshot.getAgentId(), snapshot.getAgentVersion()));
            if (integrationName == null) {
                return;
            }
            if (event.pauseId() == null) {
                // The event cannot say which pause it ended (a cancel, an abort): the
                // sweep retires the card, with neutral text.
                return;
            }
            String text = SlackHitlResumeObserver.decisionSummary(event.verdict(), event.decidedBy(), snapshot);
            // The event is observed asynchronously: by now the conversation may be in a
            // NEWER pause (whose card must stay live), and that one may have ended too.
            // An event finalizes only the card of the pause it decided; every other card
            // waits for its own event or for the sweep, so no card is labelled with
            // another pause's outcome, nor retired before its own outcome arrives.
            List<SlackApprovalRecord> decided = new ArrayList<>();
            for (SlackApprovalRecord record : approvalRecords.findBySubject(integrationName, event.conversationId())) {
                if (record.messageTs() != null && event.pauseId().equals(record.pauseEpoch())
                        && conversationResolution(record, false) != null) {
                    decided.add(record);
                }
            }
            for (SlackApprovalRecord record : decided) {
                finalizeCard(record, text);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Slack approval card for conversation %s not updated on resume (the sweep will): %s",
                    sanitize(event.conversationId()), e.getMessage());
        }
    }

    // --- Conversations -------------------------------------------------------

    void notifyConversationPause(String conversationId, String pauseId) {
        if (conversationId == null || pauseId == null || cannotPost()) {
            return;
        }
        ConversationMemorySnapshot snapshot = currentConversationPause(conversationId, pauseId);
        if (snapshot == null) {
            return; // decided, cancelled or replaced before we got here
        }
        AgentConfiguration agent = readAgent(snapshot.getAgentId(), snapshot.getAgentVersion());
        String integrationName = integrationFor(agent);
        if (integrationName == null) {
            return; // not configured: off
        }
        ChannelIntegrationConfiguration integration = resolveIntegration(integrationName, conversationId);
        if (integration == null || !permitted(notifyOf(agent), snapshot.getAgentId(), "agent", integration, conversationId)) {
            return;
        }
        Map<String, String> platformConfig = integration.getPlatformConfig();
        String agentLabel = agentLabel(snapshot.getAgentId(), snapshot.getAgentVersion());
        String timeoutInfo = SlackEventHandler.formatTimeoutInfo(
                snapshot.getHitlTimeoutPolicy() != null ? snapshot.getHitlTimeoutPolicy().name() : null, snapshot.getHitlApprovalTimeout());
        String pauseType = snapshot.getHitlPauseType();
        var pendingToolCalls = snapshot.getHitlPendingToolCalls();
        boolean entitled = approverAuthority == null
                || approverAuthority.mayDecideForAgent(integration, snapshot.getAgentId(), snapshot.getAgentVersion());
        postCard(integration, conversationId, pauseId, entitled, buttonsAllowed -> {
            String actionValue = SlackHitlSupport.buildActionValue(integration.getName(), conversationId, buttonsAllowed.cardId(),
                    HitlPlanHash.presentable(snapshot.getHitlPlanHash()));
            var blocks = SlackHitlSupport.buildApprovalBlocks("⏸️ Conversation awaiting approval", "Conversation", conversationId,
                    agentLabel, snapshot.getHitlPauseReason(), timeoutInfo, actionValue, buttonsAllowed.includeButtons(), pauseType,
                    pendingToolCalls, SlackHitlEditModal.forCard(pauseType, pendingToolCalls, snapshot, platformConfig),
                    buttonsAllowed.noButtonsNote());
            boolean contextShown = SlackApprovalContextBlocks.insertBeforeActions(blocks, snapshot.getHitlApprovalContext(),
                    SlackApprovalContextBlocks.enabled(platformConfig));
            return new Card(blocks, "Conversation " + conversationId + " is awaiting human approval.", contextShown);
        });
    }

    /**
     * The conversation's snapshot when it is still in exactly this pause, else
     * {@code null}.
     */
    private ConversationMemorySnapshot currentConversationPause(String conversationId, String pauseId) {
        try {
            if (conversationMemoryStore.getConversationState(conversationId) != ConversationState.AWAITING_HUMAN) {
                return null;
            }
            ConversationMemorySnapshot snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot == null || !pauseId.equals(HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()))) {
                return null;
            }
            return snapshot;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Pause " + pauseId + " of conversation " + conversationId + " could not be read", e);
        }
    }

    /**
     * The agent's configuration. An unreadable agent is NOT the same as an agent
     * without an override: falling back to the deployment default there could post
     * to an integration the agent's own config never chose, so this throws and the
     * observer skips the card (the failure is logged there).
     */
    private AgentConfiguration readAgent(String agentId, Integer agentVersion) {
        if (agentId == null) {
            throw new IllegalStateException("The pause names no agent, so its Slack notify setting is unknown");
        }
        try {
            AgentConfiguration agent = agentStore.read(agentId, agentVersion);
            if (agent == null) {
                throw new IllegalStateException("Agent " + sanitize(agentId) + " v" + agentVersion + " read as empty");
            }
            return agent;
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Agent " + sanitize(agentId) + " v" + agentVersion + " could not be read: " + e.getMessage(), e);
        }
    }

    /** "name (id)" when the agent has a name, else the id. */
    private String agentLabel(String agentId, Integer agentVersion) {
        try {
            var descriptor = documentDescriptorStore.readDescriptor(agentId, agentVersion);
            String name = descriptor == null ? null : descriptor.getName();
            if (name != null && !name.isBlank()) {
                return name + " (" + agentId + ")";
            }
        } catch (Exception e) {
            LOGGER.debugf("No descriptor for agent %s: %s", sanitize(agentId), e.getMessage());
        }
        return agentId;
    }

    /**
     * No card can go out: there is no deployment default and no Slack integration
     * at all. Checked first, from the router's cached index, so a deployment
     * without Slack reads no conversation, snapshot or agent on every pause and
     * resume.
     */
    private boolean cannotPost() {
        return defaultIntegration == null && channelTargetRouter.hasNoIntegrations(CHANNEL_TYPE_SLACK);
    }

    /**
     * The integration an agent's pauses go to: its {@code hitlConfig.notify.slack},
     * else the deployment default, else {@code null} (off).
     */
    String integrationFor(AgentConfiguration agent) {
        return integrationFor(notifyOf(agent));
    }

    String integrationFor(AgentGroupConfiguration group) {
        return integrationFor(notifyOf(group));
    }

    private static HitlNotifyConfig notifyOf(AgentConfiguration agent) {
        return agent != null && agent.getHitlConfig() != null ? agent.getHitlConfig().getNotify() : null;
    }

    private static HitlNotifyConfig notifyOf(AgentGroupConfiguration group) {
        return group != null && group.getHitlConfig() != null ? group.getHitlConfig().getNotify() : null;
    }

    private String integrationFor(HitlNotifyConfig notify) {
        if (notify != null && notify.getSlack() != null) {
            String named = notify.getSlack().getIntegration();
            if (named != null && !named.isBlank()) {
                return named.trim();
            }
        }
        return defaultIntegration;
    }

    // --- Groups --------------------------------------------------------------

    void notifyGroupPause(String groupConversationId, String pauseId) {
        if (groupConversationId == null || pauseId == null || cannotPost()) {
            return;
        }
        GroupConversation gc = currentGroupPause(groupConversationId, pauseId);
        if (gc == null) {
            return;
        }
        AgentGroupConfiguration group = readCurrentGroup(gc.getGroupId());
        String integrationName = integrationFor(group);
        if (integrationName == null) {
            return;
        }
        ChannelIntegrationConfiguration integration = resolveIntegration(integrationName, groupConversationId);
        if (integration == null || !permitted(notifyOf(group), gc.getGroupId(), "group", integration, groupConversationId)) {
            return;
        }
        Map<String, String> platformConfig = integration.getPlatformConfig();
        String subject = SlackHitlSupport.GROUP_VALUE_PREFIX + groupConversationId;
        String phase = gc.getPausedPhaseName() != null ? gc.getPausedPhaseName() : ("phase " + gc.getPausedAtPhaseIndex());
        String label = group != null && group.getName() != null && !group.getName().isBlank() ? group.getName() + " — " + phase : phase;
        String timeoutInfo = SlackEventHandler.formatTimeoutInfo(gc.getHitlTimeoutPolicy() != null ? gc.getHitlTimeoutPolicy().name() : null,
                gc.getHitlApprovalTimeout());
        String planHash = HitlPlanHash.forGroup(gc);
        boolean entitled = approverAuthority == null || approverAuthority.mayDecideForGroup(integration, gc.getGroupId());
        postCard(integration, subject, pauseId, entitled, buttonsAllowed -> {
            String actionValue = SlackHitlSupport.buildActionValue(integration.getName(), subject, buttonsAllowed.cardId(), planHash);
            var blocks = SlackHitlSupport.buildApprovalBlocks("⏸️ Discussion awaiting approval", "Discussion", groupConversationId, label,
                    gc.getHitlPauseReason(), timeoutInfo, actionValue, buttonsAllowed.includeButtons(), null, null,
                    SlackHitlEditModal.CardEdits.NONE, buttonsAllowed.noButtonsNote());
            boolean contextShown = SlackApprovalContextBlocks.insertBeforeActions(blocks, gc.getHitlApprovalContext(),
                    SlackApprovalContextBlocks.enabled(platformConfig));
            return new Card(blocks, "Group discussion " + groupConversationId + " is awaiting human approval.", contextShown);
        });
    }

    private GroupConversation currentGroupPause(String groupConversationId, String pauseId) {
        try {
            GroupConversation gc = groupConversationStore.read(groupConversationId);
            if (gc == null || gc.getState() != GroupConversationState.AWAITING_APPROVAL
                    || !pauseId.equals(HitlDecision.pauseIdOf(gc.getPausedAt()))) {
                return null;
            }
            return gc;
        } catch (IResourceStore.ResourceNotFoundException | IGroupConversationStore.GroupConversationGoneException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Pause " + pauseId + " of group conversation " + groupConversationId + " could not be read", e);
        }
    }

    /** The group's current version, as the discussion engine reads it. */
    private AgentGroupConfiguration readCurrentGroup(String groupId) {
        // As for agents: unreadable is not "no override" (that would mean the
        // deployment default).
        if (groupId == null) {
            throw new IllegalStateException("The group conversation names no group, so its Slack notify setting is unknown");
        }
        try {
            IResourceStore.IResourceId current = groupStore.getCurrentResourceId(groupId);
            AgentGroupConfiguration group = current == null ? null : groupStore.read(groupId, current.getVersion());
            if (group == null) {
                throw new IllegalStateException("Group " + sanitize(groupId) + " read as empty");
            }
            return group;
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Group " + sanitize(groupId) + " could not be read: " + e.getMessage(), e);
        }
    }

    // --- Posting -------------------------------------------------------------

    /** The integration by name, or {@code null} (logged) when it cannot post. */
    private ChannelIntegrationConfiguration resolveIntegration(String integrationName, String subject) {
        Optional<ChannelIntegrationConfiguration> found = channelTargetRouter.getIntegrationByName(CHANNEL_TYPE_SLACK, integrationName);
        if (found.isEmpty() || found.get().getPlatformConfig() == null) {
            count("no_integration");
            LOGGER.warnf("No Slack channel integration named '%s' (or more than one) — approval card for %s NOT posted. "
                    + "Check hitlConfig.notify.slack.integration or eddi.slack.hitl.notify.default-integration",
                    sanitize(integrationName), sanitize(subject));
            return null;
        }
        return found.get();
    }

    /**
     * Whether a card may go out through {@code integration}. An integration the
     * agent or group named itself must be usable by its owner, checked now rather
     * than at save time: the name is resolved per pause, so an integration created
     * under it or renamed to it later is held to the same rule. The deployment
     * default is the operator's choice and is not checked. A refusal posts no card;
     * the pause itself, and every other way it is announced, is unaffected.
     */
    private boolean permitted(HitlNotifyConfig notify, String ownerResourceId, String kind, ChannelIntegrationConfiguration integration,
                              String subject) {
        if (SlackNotifyAccess.namedIntegration(notify) == null) {
            return true; // the deployment default
        }
        if (notifyAccess.ownerMayUse(ownerResourceId, integration)) {
            return true;
        }
        count("not_permitted");
        LOGGER.warnf("The owner of %s %s may not use Slack integration '%s' (hitlConfig.notify.slack.integration) — approval card for %s "
                + "NOT posted. Share the integration with the owner, or name one they may use", kind, sanitize(ownerResourceId),
                sanitize(integration.getName()), sanitize(subject));
        return false;
    }

    /** What a card builder is told: its id, and whether it may carry buttons. */
    record CardSlot(String cardId, boolean includeButtons, String noButtonsNote) {
    }

    /** A built card. */
    record Card(List<Map<String, Object>> blocks, String fallback, boolean contextShown) {
    }

    @FunctionalInterface
    interface CardBuilder {
        Card build(CardSlot slot);
    }

    /**
     * Records, posts and tracks one card: the record first (it binds the buttons
     * and keeps the card unique per pause), then the post, then its {@code ts} for
     * the resolution update. A card that could not be delivered gives its record
     * back, so a later announcement of the same pause may try again.
     *
     * @param entitled
     *            whether the integration's approver list may decide here; the click
     *            is judged by the same rule
     */
    void postCard(ChannelIntegrationConfiguration integration, String subject, String pauseEpoch, boolean entitled, CardBuilder builder) {
        Map<String, String> platformConfig = integration.getPlatformConfig();
        String integrationName = integration.getName();
        String approvalChannel = platformConfig.get(SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL);
        if (approvalChannel == null || approvalChannel.isBlank()) {
            count("no_channel");
            LOGGER.warnf("Slack integration '%s' has no %s — approval card for %s NOT posted", sanitize(integrationName),
                    SlackHitlSupport.CFG_HITL_APPROVAL_CHANNEL, sanitize(subject));
            return;
        }
        String botToken = platformConfig.get("botToken");
        if (botToken == null || botToken.isBlank()) {
            // Only the integration's own token posts its card — never another's.
            count("no_token");
            LOGGER.errorf("Slack integration '%s' has no bot token — approval card for %s NOT posted", sanitize(integrationName),
                    sanitize(subject));
            return;
        }
        boolean includeButtons = !SlackHitlSupport.parseApproverUserIds(platformConfig.get(SlackHitlSupport.CFG_HITL_APPROVER_USER_IDS))
                .isEmpty();
        if (!SlackHitlSupport.isBindableIntegrationName(integrationName)) {
            LOGGER.warnf("Slack integration '%s' has a name containing '|', which approval buttons cannot carry — posting the approval "
                    + "card without buttons; rename the integration", sanitize(integrationName));
            includeButtons = false;
        }
        String noButtonsNote = null;
        if (includeButtons && !entitled) {
            includeButtons = false;
            noButtonsNote = ChannelApproverAuthority.NOT_ENTITLED_NOTE;
        }
        String cardId = ISlackApprovalRecordStore.newCardId();
        boolean recorded;
        try {
            if (!approvalRecords.tryRecord(integrationName, subject, pauseEpoch, cardId, approvalChannel)) {
                count("duplicate");
                return; // this integration already posted a card for this pause
            }
            recorded = true;
        } catch (RuntimeException e) {
            // Fail closed: no record, no decision could be accepted — buttons would only
            // produce refusals.
            LOGGER.errorf("Could not record the Slack approval card for %s — posting it without buttons: %s", sanitize(subject),
                    e.getMessage());
            recorded = false;
            includeButtons = false;
        }

        Card card = builder.build(new CardSlot(cardId, includeButtons, noButtonsNote));
        String auth = "Bearer " + botToken;
        String ts = SlackApprovalCardPoster.post(slackApi, slackConfig, auth, approvalChannel, card.blocks(), card.fallback(), card.contextShown(),
                subject);
        if (ts == null) {
            count("failed");
            if (recorded) {
                forget(integrationName, subject, pauseEpoch);
            }
            return;
        }
        count("posted");
        if (recorded) {
            try {
                approvalRecords.markPosted(integrationName, subject, pauseEpoch, ts);
            } catch (RuntimeException e) {
                // The card works; it just will not be updated when the pause ends elsewhere.
                LOGGER.warnf("Could not remember the Slack approval card for %s — it will not be updated on resolution: %s",
                        sanitize(subject), e.getMessage());
            }
        }
    }

    private void forget(String integrationName, String subject, String pauseEpoch) {
        try {
            approvalRecords.delete(integrationName, subject, pauseEpoch);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not delete the record of an undelivered Slack approval card for %s: %s", sanitize(subject), e.getMessage());
        }
    }

    // --- Resolution ----------------------------------------------------------

    @Scheduled(every = "${eddi.slack.hitl.notify.sweep-interval:60s}", delayed = "60s", identity = "slack-hitl-card-sweeper",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        OrgJobs.run("job:SlackPauseNotifier.sweep", () -> sweepBound());
    }

    private void sweepBound() {
        try {
            sweepOnce();
        } catch (RuntimeException e) {
            LOGGER.warnf("Slack approval card sweep failed: %s", e.getMessage());
        }
    }

    /**
     * Updates every tracked card whose pause has ended. A subject that cannot be
     * read right now is left for the next sweep.
     */
    void sweepOnce() {
        // Oldest-first pages, walked past the records that are kept (still pending), so
        // a full page of old pending cards cannot hide a newer resolved one. A sweep
        // reads at most SWEEP_PAGES pages and the next one carries on from there.
        int offset = sweepCursor;
        for (int page = 0; page < SWEEP_PAGES; page++) {
            List<SlackApprovalRecord> records = approvalRecords.findPosted(SWEEP_BATCH, offset);
            for (SlackApprovalRecord record : records) {
                boolean finalized = false;
                try {
                    String text = resolutionText(record);
                    if (text != null) {
                        // false: the record was kept for a retry and still holds its place
                        finalized = finalizeCard(record, text);
                    }
                } catch (RuntimeException e) {
                    LOGGER.debugf("Slack approval card for %s not checked: %s", sanitize(record.subject()), e.getMessage());
                }
                if (!finalized) {
                    offset++; // a finalized record is gone, so the next one slid into its place
                }
            }
            if (records.size() < SWEEP_BATCH) {
                sweepCursor = 0; // reached the end: start over from the oldest
                return;
            }
        }
        sweepCursor = offset;
    }

    /**
     * The text that replaces the card's buttons, or {@code null} while the card's
     * pause is still the subject's current one, while a conversation is
     * {@code IN_PROGRESS} (possibly resuming this very pause), or when the subject
     * cannot be read.
     */
    String resolutionText(SlackApprovalRecord record) {
        String subject = record.subject();
        if (subject.startsWith(SlackHitlSupport.GROUP_VALUE_PREFIX)) {
            String groupConversationId = subject.substring(SlackHitlSupport.GROUP_VALUE_PREFIX.length());
            GroupConversation gc;
            try {
                gc = groupConversationStore.read(groupConversationId);
            } catch (IResourceStore.ResourceNotFoundException | IGroupConversationStore.GroupConversationGoneException e) {
                return RESOLVED_TEXT;
            } catch (IResourceStore.ResourceStoreException e) {
                return null;
            }
            if (gc == null) {
                return RESOLVED_TEXT;
            }
            if (gc.getState() == GroupConversationState.AWAITING_APPROVAL && record.matchesPause(gc.getPausedAt())) {
                return null;
            }
            return switch (gc.getState()) {
                // A rejection or a cancel clears the pause, so the group no longer says
                // WHICH pause it ended. A discussion that moved on after this card's pause
                // was approved there; only the pause it stopped at gets the terminal label.
                case REJECTED -> movedOnSince(gc, record) ? GROUP_DECIDED_TEXT : GROUP_REJECTED_TEXT;
                case CANCELLED -> movedOnSince(gc, record) ? GROUP_DECIDED_TEXT : GROUP_CANCELLED_TEXT;
                default -> GROUP_DECIDED_TEXT;
            };
        }
        return conversationResolution(record, true);
    }

    /**
     * Whether the discussion went on after the card's pause, so the pause was
     * approved and a later state is not its outcome: a later pause of the subject
     * has a card, or the transcript gained a turn after the pause began. A
     * rejection and a cancel append no turn, while an approval resumes the
     * discussion, whose next turns do. {@code ERROR} entries do not count: a resume
     * aborted for config drift appends one and leaves the pause waiting. A card
     * whose pause cannot be parsed counts as moved on, so it never claims a
     * terminal outcome. Should an approved pause be followed only by errors and no
     * carded pause, its card would show the later terminal state.
     */
    private boolean movedOnSince(GroupConversation gc, SlackApprovalRecord record) {
        long pauseEpoch;
        try {
            pauseEpoch = Long.parseLong(record.pauseEpoch());
        } catch (NumberFormatException e) {
            return true;
        }
        try {
            for (SlackApprovalRecord other : approvalRecords.findBySubject(record.integrationName(), record.subject())) {
                if (epochOf(other) > pauseEpoch) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Approval records of %s not read: %s", sanitize(record.subject()), e.getMessage());
        }
        List<GroupConversation.TranscriptEntry> transcript = gc.getTranscript();
        if (transcript == null) {
            return false;
        }
        synchronized (transcript) {
            for (GroupConversation.TranscriptEntry entry : transcript) {
                if (entry != null && entry.type() != GroupConversation.TranscriptEntryType.ERROR && entry.timestamp() != null
                        && entry.timestamp().toEpochMilli() > pauseEpoch) {
                    return true;
                }
            }
        }
        return false;
    }

    private static long epochOf(SlackApprovalRecord record) {
        try {
            return Long.parseLong(record.pauseEpoch());
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    /**
     * A conversation card's resolution text, or {@code null} while its pause is
     * still the conversation's current one (or cannot be read).
     *
     * @param keepWhileRunning
     *            {@code true} for the sweep: a conversation {@code IN_PROGRESS} may
     *            be a resume of this very pause that has not committed yet, and a
     *            resume that fails restores the pause — which then needs its card.
     *            The card is kept until the conversation settles; a resume that
     *            succeeds finalizes it at once through
     *            {@link HitlResumeCompletedEvent}. The event itself passes
     *            {@code false}: it proves its pause was settled.
     */
    private String conversationResolution(SlackApprovalRecord record, boolean keepWhileRunning) {
        String subject = record.subject();
        try {
            ConversationState state = conversationMemoryStore.getConversationState(subject);
            if (keepWhileRunning && state == ConversationState.IN_PROGRESS) {
                return null;
            }
            if (state == ConversationState.AWAITING_HUMAN) {
                // Without the history: the sweep asks this for every pending card, every
                // minute, and only the pause time is needed.
                ConversationMemoryTail tail = conversationMemoryStore.loadConversationMemoryTail(subject);
                if (tail != null && record.matchesPause(tail.snapshot().getHitlPausedAt())) {
                    return null;
                }
            }
            return RESOLVED_TEXT;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return RESOLVED_TEXT;
        } catch (IResourceStore.ResourceStoreException e) {
            return null;
        }
    }

    /**
     * Replaces the card's buttons with {@code text} and drops its record.
     * <p>
     * The record is kept, and the next sweep tries the update again, in two cases:
     * Slack could not be reached (a retryable {@link SlackDeliveryException}; until
     * the record expires), and the card's integration, or its bot token, cannot be
     * found (for {@link #KEEP_WITHOUT_INTEGRATION}). A click on the kept card is
     * still refused, since its pause is no longer the subject's current one.
     * Otherwise the record goes — after the update, after Slack refused it
     * ({@code ok:false}, which no retry changes), when that wait is over, and when
     * the record names no channel to update.
     *
     * @return {@code true} if the record was removed, {@code false} if it was kept
     *         for a retry
     */
    boolean finalizeCard(SlackApprovalRecord record, String text) {
        if (record.approvalChannelId() != null) {
            String botToken = channelTargetRouter.getIntegrationByName(CHANNEL_TYPE_SLACK, record.integrationName())
                    .map(ChannelIntegrationConfiguration::getPlatformConfig).map(c -> c.get("botToken")).filter(token -> !token.isBlank())
                    .orElse(null);
            if (botToken == null) {
                if (waitsForIntegration(record)) {
                    return false;
                }
            } else if (!updateCard("Bearer " + botToken, record, text)) {
                integrationMissedAt.invalidate(missedKey(record)); // found: a later absence is a new wait
                return false;
            }
        }
        integrationMissedAt.invalidate(missedKey(record));
        forget(record.integrationName(), record.subject(), record.pauseEpoch());
        return true;
    }

    /**
     * @return {@code false} when Slack could not be reached and the update is worth
     *         another try; {@code true} once Slack answered, a refusal included
     */
    private boolean updateCard(String auth, SlackApprovalRecord record, String text) {
        try {
            if (slackApi.updateMessage(auth, record.approvalChannelId(), record.messageTs(), text, SlackHitlSupport.buildResolvedBlocks(text))) {
                count("resolved");
            } else {
                LOGGER.warnf("Slack refused to update the resolved approval card for %s — it keeps its buttons, and a click on it "
                        + "is refused", sanitize(record.subject()));
            }
            return true;
        } catch (SlackDeliveryException e) {
            LOGGER.warnf("Could not update the resolved Slack approval card for %s (the next sweep retries): %s",
                    sanitize(record.subject()), e.getMessage());
            return false;
        }
    }

    /**
     * Whether a card whose integration (or its bot token) is not found stays for
     * another sweep. Logged when the wait begins and when it is given up, not on
     * every sweep.
     */
    private boolean waitsForIntegration(SlackApprovalRecord record) {
        long now = clock.getAsLong();
        Long since = integrationMissedAt.asMap().putIfAbsent(missedKey(record), now);
        if (since == null) {
            LOGGER.warnf("Slack integration '%s' cannot be found, or has no usable bot token — its resolved approval card for %s keeps its "
                    + "buttons until the integration is back (%d hours at most); a click on it is refused", sanitize(record.integrationName()),
                    sanitize(record.subject()), KEEP_WITHOUT_INTEGRATION.toHours());
            return true;
        }
        if (now - since < KEEP_WITHOUT_INTEGRATION.toMillis()) {
            return true;
        }
        LOGGER.warnf("Slack integration '%s' has been missing for %d hours — giving up on its resolved approval card for %s",
                sanitize(record.integrationName()), KEEP_WITHOUT_INTEGRATION.toHours(), sanitize(record.subject()));
        return false;
    }

    private static String missedKey(SlackApprovalRecord record) {
        return record.integrationName() + "\n" + record.subject() + "\n" + record.pauseEpoch();
    }
}
