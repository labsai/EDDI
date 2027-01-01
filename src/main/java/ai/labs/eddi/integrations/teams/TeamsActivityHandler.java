/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.ResolvedTarget;
import ai.labs.eddi.integrations.channels.ChatThreadConversations;
import ai.labs.eddi.integrations.channels.ChatThreadConversations.ThreadConversation;
import ai.labs.eddi.integrations.channels.InboundOrigin;
import ai.labs.eddi.integrations.channels.ObserveGate;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Handles one verified Bot Connector activity: finds the integration that owns
 * it, checks the tenant, routes it to a target and answers in the same
 * conversation.
 * <p>
 * Everything here runs after {@link TeamsTokenVerifier} established the app id
 * the activity was sent to ({@code aud}) and that the {@code serviceUrl} is the
 * Bot Connector's own. Nothing in the body is trusted to name an integration:
 * <ol>
 * <li>The integration is the one bound to the conversation's channel
 * ({@code conversationId} without its {@code ;messageid=} suffix) <em>and</em>
 * declaring the verified app id, or else the app's channel-less integration.
 * </li>
 * <li>The activity's tenant must be the integration's {@code tenantId} or one
 * of its {@code allowedTenantIds}. Single-tenant bots receive no tenant
 * isolation from the platform, so this check is the boundary.</li>
 * <li>The integration's connection must still be the app's own (its client id
 * and pinned token endpoint), because an import or a direct store write skips
 * save validation.</li>
 * <li>The route is resolved from that integration only; a locked thread target
 * is used only if that integration still serves it.</li>
 * </ol>
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsActivityHandler {

    private static final Logger LOGGER = Logger.getLogger(TeamsActivityHandler.class);

    static final String HELP_TEXT = "Hi! Send me a message and I'll pass it to the agent. In a channel, @mention me.";
    static final String WELCOME_TEXT = "Hi! I'm connected. Send me a message to get started.";
    static final String DELIVERY_FAILED_TEXT = "⚠️ I have an answer but could not post it here. Please try again, or ask for a shorter reply.";
    /**
     * Posted when the connection broke during the post, so the answer may be there.
     */
    static final String DELIVERY_UNKNOWN_TEXT = "⚠️ The connection to Teams broke while I was posting the answer. If you don't see all of it above, please ask again.";
    static final String ERROR_TEXT = "⚠️ Sorry, I encountered an error processing your message. Please try again.";
    /**
     * Posted when a finished turn's only text renders blank, so the user is not
     * left in silence.
     */
    static final String NO_TEXT_REPLY = "ℹ️ The agent finished without a text reply.";

    private static final SimpleConversationMemorySnapshot SKIPPED_STILL_AWAITING = new SimpleConversationMemorySnapshot();
    private static final SimpleConversationMemorySnapshot SKIPPED_NOT_ACTIVE = new SimpleConversationMemorySnapshot();
    private static final SimpleConversationMemorySnapshot SKIPPED_ENDED = new SimpleConversationMemorySnapshot();

    private final ChannelTargetRouter router;
    private final TeamsChannelType channelType;
    private final ChannelConnectionCredentials credentials;
    private final ChatThreadConversations threads;
    private final IConversationService conversationService;
    private final TeamsConnectorClient connector;
    private final ITeamsConversationReferenceStore references;
    private final TeamsHitlSupport hitl;
    private final TeamsGroupDiscussions groups;
    private final ObserveGate observeGate;
    private final ToolCostTracker costs;
    private final int requestTimeoutSeconds;
    private final TeamsMetrics metrics;
    private final ExecutorService executor;
    private final Semaphore inFlight;
    /**
     * The wall clock every turn deadline is measured on. Package-private for tests.
     */
    LongSupplier clock = System::currentTimeMillis;

    @Inject
    public TeamsActivityHandler(ChannelTargetRouter router, TeamsChannelType channelType, ChannelConnectionCredentials credentials,
            ChatThreadConversations threads, IConversationService conversationService, TeamsConnectorClient connector,
            ITeamsConversationReferenceStore references, TeamsHitlSupport hitl, TeamsGroupDiscussions groups,
            ObserveGate observeGate, ToolCostTracker costs, TeamsMetrics metrics,
            @ConfigProperty(name = "eddi.teams.request-timeout-seconds", defaultValue = "60") int requestTimeoutSeconds,
            @ConfigProperty(name = "eddi.teams.max-in-flight", defaultValue = "200") int maxInFlight) {
        this.metrics = metrics != null ? metrics : TeamsMetrics.none();
        this.router = router;
        this.channelType = channelType;
        this.credentials = credentials;
        this.threads = threads;
        this.conversationService = conversationService;
        this.connector = connector;
        this.references = references;
        this.hitl = hitl;
        this.groups = groups;
        this.observeGate = observeGate;
        this.costs = costs;
        this.requestTimeoutSeconds = requestTimeoutSeconds;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.inFlight = new Semaphore(Math.max(1, maxInFlight));
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** Whether some Teams integration declares {@code appId}. */
    public boolean isKnownApp(String appId) {
        return router.declaresApplication(TeamsChannelType.ID, appId);
    }

    /**
     * Processes a verified activity in the background.
     * <p>
     * At most {@code eddi.teams.max-in-flight} activities are processed at once,
     * from acceptance until the answer was posted. Beyond that this throws
     * {@link RejectedExecutionException} instead of accepting more, so the webhook
     * answers 503 and a later redelivery is processed, rather than the node piling
     * up work it acknowledged but cannot get to.
     *
     * @throws RejectedExecutionException
     *             when no slot is free or the node is shutting down
     */
    public void handleAsync(String verifiedAppId, JsonNode activity) {
        if (!inFlight.tryAcquire()) {
            metrics.activity(TeamsMetrics.BUSY);
            throw new RejectedExecutionException("Too many Teams activities in progress");
        }
        try {
            executor.submit(() -> {
                try {
                    handle(verifiedAppId, activity);
                } catch (Exception e) {
                    LOGGER.errorf(e, "Error handling Teams activity for app %s", sanitize(verifiedAppId));
                } finally {
                    inFlight.release();
                }
            });
        } catch (RuntimeException e) {
            inFlight.release();
            throw e;
        }
    }

    /** Free processing slots. Package-private for tests. */
    int freeSlots() {
        return inFlight.availablePermits();
    }

    /** The parsed fields of an activity this handler uses. */
    record Activity(String type, String id, String serviceUrl, String conversationId, String conversationType, String tenantId,
            String fromId, String fromAadObjectId, String fromName, String recipientId, boolean targeted, String text, String replyChainId,
            JsonNode raw) {

        String baseConversationId() {
            return TeamsActivityHandler.baseConversationId(conversationId);
        }

        /**
         * The root message of the reply chain this message belongs to (in a channel),
         * or the message itself.
         */
        String rootId() {
            return replyChainId != null ? replyChainId : id;
        }

        /**
         * The conversation id of this message's reply chain
         * ({@code <channel>;messageid=<root>}), or the conversation id itself outside a
         * chain. Answers, the conversation intent and the stored reference all use it,
         * so they agree whichever field carried the root.
         */
        String chainConversationId() {
            return replyChainId != null ? baseConversationId() + ";messageid=" + replyChainId : conversationId;
        }

        /**
         * A channel or group chat, where people talk to each other and not to the bot.
         */
        boolean multiParty() {
            return "channel".equals(conversationType) || "groupChat".equals(conversationType);
        }
    }

    /** The conversation without a channel thread's {@code ;messageid=} part. */
    static String baseConversationId(String conversationId) {
        int semicolon = conversationId.indexOf(';');
        return semicolon < 0 ? conversationId : conversationId.substring(0, semicolon);
    }

    /**
     * Reads the fields this handler uses. The tenant may appear in
     * {@code channelData.tenant.id} and in {@code conversation.tenantId}; when both
     * are present and disagree, the activity has no tenant (and is refused), rather
     * than one of the two being picked.
     */
    static Activity parse(JsonNode node) {
        JsonNode conversation = node.path("conversation");
        String channelDataTenant = text(node.path("channelData").path("tenant"), "id");
        String conversationTenant = text(conversation, "tenantId");
        String tenantId;
        if (channelDataTenant != null && conversationTenant != null) {
            tenantId = channelDataTenant.equalsIgnoreCase(conversationTenant) ? channelDataTenant : null;
        } else {
            tenantId = channelDataTenant != null ? channelDataTenant : conversationTenant;
        }
        JsonNode recipient = node.path("recipient");
        // channelData.replyChain.id names the root of a channel reply chain; older
        // payloads carry it only as the ;messageid= part of the conversation id.
        String replyChainId = text(node.path("channelData").path("replyChain"), "id");
        String conversationId = text(conversation, "id");
        if (replyChainId == null && conversationId != null && conversationId.contains(";messageid=")) {
            String suffix = conversationId.substring(conversationId.indexOf(";messageid=") + ";messageid=".length());
            replyChainId = suffix.isBlank() ? null : suffix;
        }
        return new Activity(text(node, "type"), text(node, "id"), text(node, "serviceUrl"), text(conversation, "id"),
                text(conversation, "conversationType"), tenantId, text(node.path("from"), "id"), text(node.path("from"), "aadObjectId"),
                text(node.path("from"), "name"), text(recipient, "id"), recipient.path("isTargeted").asBoolean(false), text(node, "text"),
                replyChainId, node);
    }

    void handle(String verifiedAppId, JsonNode node) throws Exception {
        Activity activity = parse(node);
        if (activity.conversationId() == null || activity.serviceUrl() == null) {
            LOGGER.debug("[TEAMS] Activity without a conversation or serviceUrl — ignoring");
            return;
        }
        // The conversation may be an integration's approval conversation. Approval
        // cards are posted there, so its reference is kept (under the conversation's
        // own id, without a thread's ;messageid=) whether or not an integration also
        // answers messages in it.
        rememberApprovalConversation(verifiedAppId, activity);
        ChannelIntegrationConfiguration integration = owningIntegration(verifiedAppId, activity.baseConversationId()).orElse(null);
        if (integration == null && approvalOwner(verifiedAppId, activity.baseConversationId()).isPresent()) {
            // An approval conversation no integration answers in: nothing to answer.
            return;
        }
        if (integration == null) {
            LOGGER.warnf("[TEAMS] No integration serves app %s in conversation %s — ignoring", sanitize(verifiedAppId),
                    sanitize(activity.baseConversationId()));
            metrics.activity(TeamsMetrics.NO_INTEGRATION);
            return;
        }
        String tenantId = activity.tenantId() == null ? null : activity.tenantId().toLowerCase(Locale.ROOT);
        if (!TeamsChannelType.isGuid(tenantId) || !TeamsChannelType.acceptedTenants(integration.getPlatformConfig()).contains(tenantId)) {
            LOGGER.warnf("[TEAMS] Activity for integration '%s' from tenant %s, which it does not accept — ignoring",
                    sanitize(integration.getName()), sanitize(String.valueOf(activity.tenantId())));
            metrics.activity(TeamsMetrics.TENANT_REFUSED);
            return;
        }
        ChannelConnectionCredentials.IdentityCheck identity = credentials.checkRequiredIdentity(channelType, integration);
        if (identity == ChannelConnectionCredentials.IdentityCheck.UNVERIFIED) {
            // The token endpoint could not be reached to prove the connection: an outage,
            // not a wrong connection. Dropped all the same (fail closed), but said so.
            LOGGER.warnf("[TEAMS] Could not prove the connection of integration '%s' right now (the token endpoint is unavailable, or its credential "
                    + "was being rotated) — "
                    + "ignoring this activity; the proof is retried within minutes", sanitize(integration.getName()));
            metrics.activity(TeamsMetrics.IDENTITY_UNVERIFIED);
            return;
        }
        if (identity != ChannelConnectionCredentials.IdentityCheck.HELD) {
            LOGGER.warnf("[TEAMS] Integration '%s' names a connection that is not app %s's own (oauth.clientId, tokenUrl and scope "
                    + "must match, and Entra must accept its credential) — ignoring", sanitize(integration.getName()),
                    sanitize(verifiedAppId));
            metrics.activity(TeamsMetrics.IDENTITY_MISMATCH);
            return;
        }
        if (activity.fromId() != null && activity.fromId().equals(activity.recipientId())) {
            return;
        }
        if (activity.targeted()) {
            // A private message in a channel or group chat. Answering it the normal way
            // would post the reply for everyone; private replies are not built yet.
            LOGGER.debugf("[TEAMS] Ignoring a targeted (private) activity in conversation %s", sanitize(activity.baseConversationId()));
            metrics.activity(TeamsMetrics.TARGETED_IGNORED);
            return;
        }
        if ("conversationUpdate".equals(activity.type()) && botIn(activity, "membersRemoved")) {
            // The bot is gone from this conversation: nothing can be sent there again.
            forgetConversation(verifiedAppId, activity);
            metrics.activity(TeamsMetrics.BOT_REMOVED);
            return;
        }
        // Under RSC every channel message arrives; most are not for the bot. Their
        // reference is stored only once the bot answers (handleMessage).
        boolean unaddressed = "message".equals(activity.type()) && activity.multiParty()
                && !mentionsBot(activity.raw(), activity.recipientId());
        if (!unaddressed) {
            rememberConversation(verifiedAppId, tenantId, activity);
        }
        metrics.activity(TeamsMetrics.HANDLED);

        switch (activity.type() == null ? "" : activity.type()) {
            case "message" -> handleMessage(verifiedAppId, tenantId, integration, activity);
            case "conversationUpdate" -> handleConversationUpdate(integration, activity);
            default -> LOGGER.debugf("[TEAMS] Ignoring activity type %s", sanitize(activity.type()));
        }
    }

    /** Whether the bot itself is among the members listed under {@code field}. */
    private static boolean botIn(Activity activity, String field) {
        if (activity.recipientId() == null) {
            return false;
        }
        for (JsonNode member : activity.raw().path(field)) {
            if (activity.recipientId().equals(text(member, "id"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The integration bound to the conversation's channel when it declares the
     * verified app, otherwise the app's channel-less integration.
     */
    Optional<ChannelIntegrationConfiguration> owningIntegration(String appId, String baseConversationId) {
        Optional<ChannelIntegrationConfiguration> bound = router.getIntegration(TeamsChannelType.ID, baseConversationId)
                .filter(cfg -> declaresApp(cfg, appId));
        if (bound.isPresent()) {
            return bound;
        }
        return router.getIntegrationForApplication(TeamsChannelType.ID, appId);
    }

    /**
     * Whether {@code integration} declares the app and accepts the tenant, and,
     * when it is not the configuration whose connection was already proven, holds
     * the app's connection itself.
     */
    boolean stillAccepts(ChannelIntegrationConfiguration integration, ChannelIntegrationConfiguration proven, String appId, String tenantId) {
        return declaresApp(integration, appId) && TeamsChannelType.acceptedTenants(integration.getPlatformConfig()).contains(tenantId)
                && (integration == proven
                        || credentials.checkRequiredIdentity(channelType, integration) == ChannelConnectionCredentials.IdentityCheck.HELD);
    }

    private boolean declaresApp(ChannelIntegrationConfiguration integration, String appId) {
        return integration != null && channelType.applicationId(integration.getPlatformConfig()).filter(appId::equals).isPresent();
    }

    private void handleConversationUpdate(ChannelIntegrationConfiguration integration, Activity activity) {
        if (botIn(activity, "membersAdded")) {
            reply(integration, activity, WELCOME_TEXT);
        }
    }

    private void handleMessage(String appId, String tenantId, ChannelIntegrationConfiguration integration, Activity activity)
            throws Exception {
        if (!TeamsChannelType.isGuid(activity.fromAadObjectId())) {
            LOGGER.debugf("[TEAMS] Message without an Entra object id — ignoring");
            return;
        }
        String userId = TeamsUserIdentity.eddiUserId(appId, tenantId, activity.fromAadObjectId());
        String text = stripBotMentions(activity.text(), activity.raw(), activity.recipientId());
        boolean addressed = !activity.multiParty() || mentionsBot(activity.raw(), activity.recipientId());
        boolean channelBound = activity.baseConversationId().equals(integration.getPlatformConfig().get(TeamsChannelType.KEY_CONVERSATION_ID));

        // A message in a group-discussion member's reply chain goes to that member,
        // mentioned or not, before anything else routes it: resolved afresh, an
        // @mention there would start the discussion again.
        Optional<TeamsGroupDiscussions.FollowUp> followUp = "channel".equals(activity.conversationType())
                ? groups.followUp(appId, activity.baseConversationId(), activity.replyChainId())
                        .filter(f -> f.integrationName().equals(integration.getName()) && servesGroup(integration, f.groupId()))
                : Optional.empty();
        if (followUp.isPresent()) {
            if (!text.isBlank()) {
                if (!addressed) {
                    rememberConversation(appId, tenantId, activity);
                }
                metrics.activity(TeamsMetrics.FOLLOW_UP);
                converse(integration, activity, appId, userId, followUp.get().agentId(),
                        TeamsGroupDiscussions.followUpInput(followUp.get().context(), text));
            }
            return;
        }
        if (!addressed) {
            // Delivered only because the app holds the RSC permission to read every
            // message: nobody asked the bot anything.
            handleUnaddressed(integration, activity, appId, tenantId, userId, text, channelBound);
            return;
        }
        if (text.isBlank()) {
            reply(integration, activity, HELP_TEXT);
            return;
        }
        InboundOrigin origin = InboundOrigin.application(TeamsChannelType.ID, appId);

        ResolvedTarget resolved = null;
        ResolvedTarget locked = router.resolveThreadTarget(TeamsChannelType.ID, activity.baseConversationId(), threadKey(appId, activity));
        if (locked != null) {
            resolved = channelBound ? locked : router.threadCredentialsForDm(locked.target(), origin);
            // The lock names a target; it holds only while this integration still serves
            // it. An agent removed from the targets must not go on answering for the
            // lifetime of the lock.
            if (resolved == null || !sameIntegration(resolved.integration(), integration) || !serves(integration, locked.target())) {
                LOGGER.warnf("[TEAMS] Conversation %s is locked to a target integration '%s' no longer serves — resolving afresh",
                        sanitize(activity.baseConversationId()), sanitize(integration.getName()));
                resolved = null;
            }
        }
        if (resolved == null) {
            resolved = channelBound
                    ? router.resolveTarget(TeamsChannelType.ID, activity.baseConversationId(), text)
                    : router.resolveDefaultForOrigin(origin, text);
        }
        if (resolved == null) {
            reply(integration, activity, HELP_TEXT);
            return;
        }
        if (!sameIntegration(resolved.integration(), integration)) {
            LOGGER.warnf("[TEAMS] Route for conversation %s belongs to another integration — ignoring",
                    sanitize(activity.baseConversationId()));
            return;
        }
        // The route comes from the router's current configuration, which may be newer
        // than the snapshot the activity was checked against. The configuration that
        // runs the target and posts the reply must itself declare the app and accept
        // the tenant; from here on only that one is used.
        ChannelIntegrationConfiguration running = resolved.integration();
        if (!stillAccepts(running, integration, appId, tenantId)) {
            LOGGER.warnf("[TEAMS] Integration '%s' changed while the activity was routed and no longer accepts it — ignoring",
                    sanitize(running.getName()));
            metrics.activity(TeamsMetrics.TENANT_REFUSED);
            return;
        }
        // A GROUP target binds only where its discussion can run: a refused one would
        // otherwise answer every later mention with the refusal.
        if (resolved.target().getType() != ChannelTarget.TargetType.GROUP || "channel".equals(activity.conversationType())) {
            router.lockThreadTarget(TeamsChannelType.ID, activity.baseConversationId(), threadKey(appId, activity), resolved.target());
        }

        ChannelTarget target = resolved.target();
        switch (target.getType()) {
            case AGENT -> converse(running, activity, appId, userId, target.getTargetId(),
                    resolved.strippedMessage() != null ? resolved.strippedMessage() : text);
            case GROUP -> startGroup(running, activity, appId, userId, target.getTargetId(),
                    resolved.strippedMessage() != null ? resolved.strippedMessage() : text);
            default -> LOGGER.warnf("[TEAMS] Unsupported target type %s", target.getType());
        }
    }

    private void startGroup(ChannelIntegrationConfiguration integration, Activity activity, String appId, String userId, String groupId,
                            String question) {
        if (!"channel".equals(activity.conversationType())) {
            metrics.activity(TeamsMetrics.GROUP_REFUSED);
            reply(integration, activity, TeamsGroupDiscussions.NOT_IN_A_CHANNEL);
            return;
        }
        groups.start(integration, appId, activity.serviceUrl(), activity.baseConversationId(), activity.rootId(), groupId, question, userId);
    }

    /**
     * A message in a channel or group chat that does not mention the bot. It is
     * answered only
     * <ol>
     * <li>in a reply chain already bound to an agent target (someone addressed the
     * bot there, or an observer answered there): the conversation goes on, as it
     * does in Slack;</li>
     * <li>by an observer of this integration, when the integration is bound to this
     * conversation and {@link ObserveGate} lets one answer.</li>
     * </ol>
     * Anything else is ignored without a word.
     */
    private void handleUnaddressed(ChannelIntegrationConfiguration integration, Activity activity, String appId, String tenantId,
                                   String userId, String text, boolean channelBound)
            throws Exception {
        if (text.isBlank() || !channelBound) {
            metrics.activity(TeamsMetrics.UNADDRESSED_IGNORED);
            return;
        }
        ResolvedTarget locked = activity.replyChainId() == null
                ? null
                : router.resolveThreadTarget(TeamsChannelType.ID, activity.baseConversationId(), threadKey(appId, activity));
        // As for an addressed message: a target removed from the integration no longer
        // answers in the chains it was bound to.
        if (locked != null && sameIntegration(locked.integration(), integration) && serves(integration, locked.target())
                && locked.target().getType() == ChannelTarget.TargetType.AGENT) {
            rememberConversation(appId, tenantId, activity);
            converse(integration, activity, appId, userId, locked.target().getTargetId(), text);
            return;
        }
        List<ChannelTarget> observers = integration.getTargets() == null
                ? List.of()
                : integration.getTargets().stream()
                        .filter(t -> t.isObserveMode() && t.getType() == ChannelTarget.TargetType.AGENT)
                        .toList();
        if (observers.isEmpty()) {
            metrics.activity(TeamsMetrics.UNADDRESSED_IGNORED);
            return;
        }
        // Keywords only: Teams attaches a text/html copy of any formatted message, so
        // attachment types say nothing about files and MIME triggers are not used.
        Optional<ObserveGate.Match> match;
        try {
            match = observeGate.select(TeamsChannelType.ID, activity.baseConversationId(), observers, text, List.of());
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "[OBSERVE] Selection failed in Teams conversation %s", sanitize(activity.baseConversationId()));
            return;
        }
        if (match.isEmpty()) {
            metrics.activity(TeamsMetrics.UNADDRESSED_IGNORED);
            return;
        }
        metrics.activity(TeamsMetrics.OBSERVED);
        rememberConversation(appId, tenantId, activity);
        observe(integration, activity, appId, userId, match.get().target(), text);
    }

    /**
     * An observer's turn. Nobody addressed the bot, so nothing is posted but the
     * answer itself (and a pause notice, if the turn pauses): no error, timeout or
     * help text. The reply chain is bound to the observer only once it has
     * answered, and the turn's tool spend is charged to the observer's daily budget
     * only when it could be read both before and after.
     */
    private void observe(ChannelIntegrationConfiguration integration, Activity activity, String appId, String userId, ChannelTarget target,
                         String text) {
        String agentId = target.getTargetId();
        String intent = TeamsHitlResumeObserver.intent(appId, activity.chainConversationId(), agentId);
        // The same single budget as an addressed turn (see converse).
        long givesUpAt = clock.getAsLong() + TimeUnit.SECONDS.toMillis(requestTimeoutSeconds);
        String conversationId = null;
        OptionalDouble costBefore = OptionalDouble.empty();
        CompletableFuture<SimpleConversationMemorySnapshot> stillRunning = null;
        try {
            ThreadConversation thread = threads.open(agentId, userId, intent);
            conversationId = thread.conversationId();
            costBefore = conversationCost(conversationId);
            boolean answered;
            try {
                answered = deliverQuietly(integration, activity, appId, agentId, conversationId,
                        sendAndWait(conversationId, text, givesUpAt));
            } catch (IConversationService.ConversationEndedException e) {
                if (clock.getAsLong() >= givesUpAt) {
                    throw new TimeoutException("The budget ran out before the ended conversation could be replaced");
                }
                ThreadConversation fresh = threads.replaceEnded(agentId, userId, intent, thread.conversationId(),
                        threads.endReasonOf(thread.conversationId()));
                conversationId = fresh.conversationId();
                costBefore = OptionalDouble.of(0.0);
                answered = deliverQuietly(integration, activity, appId, agentId, conversationId,
                        sendAndWait(conversationId, text, givesUpAt));
            }
            // Only a reply chain is bound: a group chat has none, and binding the chat
            // would send every later mention there to the observer.
            if (answered && activity.replyChainId() != null) {
                router.lockThreadTarget(TeamsChannelType.ID, activity.baseConversationId(), threadKey(appId, activity), target);
            }
        } catch (TimeoutException e) {
            stillRunning = e instanceof TurnTimeoutException running ? running.pending : null;
            LOGGER.warnf("[OBSERVE] Target '%s' took too long in Teams conversation %s — nothing posted", sanitize(target.getName()),
                    sanitize(activity.baseConversationId()));
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            LOGGER.debugf("[OBSERVE] Target '%s' is waiting for an approval in Teams conversation %s — nothing posted",
                    sanitize(target.getName()), sanitize(activity.baseConversationId()));
        } catch (Exception e) {
            LOGGER.errorf(e, "[OBSERVE] Target '%s' could not answer in Teams conversation %s", sanitize(target.getName()),
                    sanitize(activity.baseConversationId()));
        } finally {
            OptionalDouble costAfter = conversationCost(conversationId);
            chargeObserver(activity, target, costBefore, costAfter);
            if (stillRunning != null) {
                // The rest, once the turn really ends, from the figure just charged.
                String running = conversationId;
                stillRunning.whenComplete((snapshot, error) -> chargeObserver(activity, target, costAfter, conversationCost(running)));
            }
        }
    }

    /**
     * Charges an observer what was spent between two readings: both or neither, or
     * one turn would be charged the conversation's whole history.
     */
    private void chargeObserver(Activity activity, ChannelTarget target, OptionalDouble before, OptionalDouble after) {
        if (before.isPresent() && after.isPresent() && after.getAsDouble() > before.getAsDouble()) {
            observeGate.addCost(TeamsChannelType.ID, activity.baseConversationId(), target, after.getAsDouble() - before.getAsDouble());
        }
    }

    /**
     * Posts an observer's answer.
     *
     * @return whether anything was posted
     */
    private boolean deliverQuietly(ChannelIntegrationConfiguration integration, Activity activity, String appId, String agentId,
                                   String conversationId, SimpleConversationMemorySnapshot snapshot)
            throws IConversationService.ConversationEndedException {
        if (snapshot == SKIPPED_ENDED) {
            throw new IConversationService.ConversationEndedException("Conversation has ended!");
        }
        if (snapshot == SKIPPED_STILL_AWAITING || snapshot == SKIPPED_NOT_ACTIVE) {
            return false;
        }
        String response = SlackHitlSupport.extractSlackResponseText(snapshot);
        boolean paused = snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
        // The extractor fills an empty turn with an italic placeholder ("_No response
        // from agent._"); an observer nobody asked does not post it.
        if (!paused && (response == null || response.isBlank() || SlackHitlSupport.producedNoText(response))) {
            return false;
        }
        deliver(integration, activity, appId, agentId, conversationId, snapshot);
        return true;
    }

    /**
     * Tool spend of a conversation so far: {@code 0.0} when nothing is tracked,
     * empty when it cannot be read.
     */
    private OptionalDouble conversationCost(String conversationId) {
        if (conversationId == null || costs == null) {
            return OptionalDouble.empty();
        }
        try {
            var spent = costs.getConversationCosts(conversationId);
            return OptionalDouble.of(spent != null ? spent.getTotalCost() : 0.0);
        } catch (RuntimeException e) {
            LOGGER.debugf("[OBSERVE] Could not read the tool cost of conversation %s", sanitize(conversationId));
            return OptionalDouble.empty();
        }
    }

    /**
     * Whether the bot is among the message's {@code mention} entities. Teams
     * delivers every channel message to an app holding the RSC permission, and the
     * entities, not the text, say who was mentioned.
     */
    static boolean mentionsBot(JsonNode activity, String recipientId) {
        if (recipientId == null) {
            return false;
        }
        for (JsonNode entity : activity.path("entities")) {
            if ("mention".equals(text(entity, "type")) && recipientId.equals(text(entity.path("mentioned"), "id"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The thread-lock key: the app id, the conversation and, in a channel, the root
     * of the reply chain. Two bots in one conversation therefore keep separate
     * locks instead of overwriting each other's.
     */
    static String threadKey(String appId, Activity activity) {
        String root = activity.replyChainId();
        return appId + "|" + activity.baseConversationId() + (root != null ? "|" + root : "");
    }

    /**
     * Whether {@code target} (by name, type and target id) is still one of the
     * integration's targets.
     */
    static boolean serves(ChannelIntegrationConfiguration integration, ChannelTarget target) {
        if (integration.getTargets() == null || target == null) {
            return false;
        }
        return integration.getTargets().stream()
                .anyMatch(t -> t != null && Objects.equals(t.getName(), target.getName()) && t.getType() == target.getType()
                        && Objects.equals(t.getTargetId(), target.getTargetId()));
    }

    /** Whether the group {@code groupId} is still a target of the integration. */
    private static boolean servesGroup(ChannelIntegrationConfiguration integration, String groupId) {
        return groupId != null && integration.getTargets() != null && integration.getTargets().stream()
                .anyMatch(t -> t != null && t.getType() == ChannelTarget.TargetType.GROUP && groupId.equals(t.getTargetId()));
    }

    /**
     * Whether {@code agentId}'s answer after an approval may still be posted into a
     * conversation: it is an agent target of the integration or, in a reply chain,
     * a member of one of its groups (a follow-up to a discussion). The follow-up
     * record also knows members the stored group does not list, such as those of a
     * nested group, but only on the node that ran the discussion.
     */
    boolean stillAnswers(ChannelIntegrationConfiguration integration, String appId, String conversationId, String agentId) {
        if (ChannelTargetRouter.targetsAgent(integration, agentId)) {
            return true;
        }
        int root = conversationId.indexOf(";messageid=");
        if (root < 0 || integration.getTargets() == null) {
            return false;
        }
        boolean remembered = groups
                .followUp(appId, baseConversationId(conversationId), conversationId.substring(root + ";messageid=".length()))
                .filter(f -> f.integrationName().equals(integration.getName()) && servesGroup(integration, f.groupId())
                        && f.agentId().equals(agentId))
                .isPresent();
        return remembered || integration.getTargets().stream()
                .anyMatch(t -> t != null && t.getType() == ChannelTarget.TargetType.GROUP && groups.isMember(t.getTargetId(), agentId));
    }

    private static boolean sameIntegration(ChannelIntegrationConfiguration a, ChannelIntegrationConfiguration b) {
        return a != null && b != null && a.getName() != null && a.getName().equals(b.getName());
    }

    private void converse(ChannelIntegrationConfiguration integration, Activity activity, String appId, String userId, String agentId,
                          String message)
            throws Exception {
        String intent = TeamsHitlResumeObserver.intent(appId, activity.chainConversationId(), agentId);
        // One budget for the whole activity: a conversation that turns out to have
        // ended is replaced within it, not given a fresh one, so an answer can never
        // arrive later than eddi.teams.request-timeout-seconds after the start.
        long givesUpAt = clock.getAsLong() + TimeUnit.SECONDS.toMillis(requestTimeoutSeconds);
        String conversationId = null;
        try {
            ThreadConversation thread = threads.open(agentId, userId, intent);
            conversationId = thread.conversationId();
            try {
                deliver(integration, activity, appId, agentId, conversationId, sendAndWait(conversationId, message, givesUpAt));
            } catch (IConversationService.ConversationEndedException e) {
                if (clock.getAsLong() >= givesUpAt) {
                    throw new TimeoutException("The budget ran out before the ended conversation could be replaced");
                }
                ThreadConversation fresh = threads.replaceEnded(agentId, userId, intent, thread.conversationId(),
                        threads.endReasonOf(thread.conversationId()));
                conversationId = fresh.conversationId();
                deliver(integration, activity, appId, agentId, conversationId, sendAndWait(conversationId, message, givesUpAt));
            }
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // Already paused, input not consumed. A pause of the conversation's first turn
            // has had no card yet: post it now (one per pause, so a repeat is a no-op).
            reply(integration, activity, ChatHitlNotices.STILL_AWAITING_NOTICE);
            if (conversationId != null) {
                hitl.notifyApprovers(integration, appId, conversationId, agentId, hitl.loadBookmark(conversationId));
            }
        } catch (TimeoutException e) {
            reply(integration, activity, "⏳ That took longer than " + requestTimeoutSeconds
                    + " seconds, so I stopped waiting. The agent may still be working — ask again in a moment.");
        } catch (TeamsDeliveryException e) {
            // The answer could not be posted (too large, refused, rate-limited). Try a
            // short notice so the user is not left waiting in silence; it may fail too.
            LOGGER.warnf("[TEAMS] Could not deliver the answer for integration '%s': %s", sanitize(integration.getName()),
                    e.getMessage());
            try {
                reply(integration, activity, e.isOutcomeUnknown() ? DELIVERY_UNKNOWN_TEXT : DELIVERY_FAILED_TEXT);
            } catch (TeamsDeliveryException again) {
                LOGGER.debugf("[TEAMS] The delivery-failure notice could not be posted either: %s", again.getMessage());
            }
        } catch (Exception e) {
            LOGGER.errorf(e, "[TEAMS] Turn failed for integration '%s'", sanitize(integration.getName()));
            reply(integration, activity, ERROR_TEXT);
        }
    }

    private void deliver(ChannelIntegrationConfiguration integration, Activity activity, String appId, String agentId, String conversationId,
                         SimpleConversationMemorySnapshot snapshot)
            throws IConversationService.ConversationEndedException {
        if (snapshot == SKIPPED_ENDED) {
            throw new IConversationService.ConversationEndedException("Conversation has ended!");
        }
        if (snapshot == SKIPPED_STILL_AWAITING) {
            // A queued turn dropped because the conversation is paused: no second card.
            reply(integration, activity, ChatHitlNotices.STILL_AWAITING_NOTICE);
            return;
        }
        if (snapshot == SKIPPED_NOT_ACTIVE) {
            reply(integration, activity, ChatHitlNotices.CONVERSATION_NOT_ACTIVE_NOTICE);
            return;
        }
        String response = SlackHitlSupport.extractSlackResponseText(snapshot);
        boolean paused = snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
        boolean hasText = response != null && !response.isBlank();
        if (!paused) {
            // A text template that rendered empty: the connector posts nothing for blank
            // text, so say that the turn finished rather than leave the user waiting.
            reply(integration, activity, hasText ? response : NO_TEXT_REPLY);
        } else if (hasText && !SlackHitlSupport.producedNoText(response)) {
            reply(integration, activity, response);
        }
        if (paused) {
            // Read once, with a brief retry until the pause is persisted, for both the
            // notice and the card.
            ConversationMemorySnapshot bookmark = hitl.loadBookmark(conversationId);
            reply(integration, activity, ChatHitlNotices.pauseNotice(bookmark, TeamsMarkdown::quote));
            hitl.notifyApprovers(integration, appId, conversationId, agentId, bookmark);
        }
    }

    /** The wait ran out while the turn goes on; {@link #pending} ends with it. */
    private static final class TurnTimeoutException extends TimeoutException {
        private static final long serialVersionUID = 1L;

        private final transient CompletableFuture<SimpleConversationMemorySnapshot> pending;

        TurnTimeoutException(CompletableFuture<SimpleConversationMemorySnapshot> pending) {
            super("The turn did not finish in time");
            this.pending = pending;
        }
    }

    private SimpleConversationMemorySnapshot sendAndWait(String conversationId, String message, long givesUpAt) throws Exception {
        var inputData = new InputData();
        inputData.setInput(message);
        inputData.setContext(Map.of("teams", new Context(Context.ContextType.string, "true")));
        // The wait below gives up at the activity's deadline; a turn still queued then
        // is
        // dropped by the engine instead of running unseen later.
        inputData.setCallerGivesUpAtEpochMs(givesUpAt);
        var future = new CompletableFuture<SimpleConversationMemorySnapshot>();
        conversationService.say(conversationId, false, true, Collections.emptyList(), inputData, false,
                new IConversationService.ConversationResponseHandler() {
                    @Override
                    public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                        if (snapshot != null) {
                            future.complete(snapshot);
                        } else {
                            future.completeExceptionally(new IllegalStateException("Agent returned null response"));
                        }
                    }

                    @Override
                    public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                        ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
                        future.complete(state == ConversationState.AWAITING_HUMAN
                                ? SKIPPED_STILL_AWAITING
                                : state == ConversationState.ENDED ? SKIPPED_ENDED : SKIPPED_NOT_ACTIVE);
                    }

                    @Override
                    public void onCallerGone(SimpleConversationMemorySnapshot snapshot) {
                        // Dropped at the deadline stamped above: this wait has run out
                        // too, so it is the timeout, not an ended or busy conversation.
                        future.completeExceptionally(new TimeoutException("The turn was still queued when the wait ran out"));
                    }
                });
        try {
            // Only the time left until the stamped deadline: say() itself can take a
            // while, and a turn that finishes after the deadline is not posted.
            return future.get(Math.max(0, givesUpAt - clock.getAsLong()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new TurnTimeoutException(future);
        } catch (ExecutionException e) {
            // A turn dropped at the deadline completes the future with a timeout; it
            // must reach the caller as one, not as a generic failure.
            if (e.getCause() instanceof TimeoutException timeout) {
                throw timeout;
            }
            throw e;
        }
    }

    private void reply(ChannelIntegrationConfiguration integration, Activity activity, String text) {
        connector.sendText(integration, activity.serviceUrl(), activity.chainConversationId(), activity.id(), text);
    }

    /**
     * The integration of {@code appId} whose {@code hitlApprovalConversationId} is
     * {@code baseConversationId}, if any.
     */
    Optional<ChannelIntegrationConfiguration> approvalOwner(String appId, String baseConversationId) {
        return router.integrationsDeclaringApplication(TeamsChannelType.ID, appId).stream()
                .filter(cfg -> baseConversationId.equals(cfg.getPlatformConfig().get(TeamsChannelType.KEY_HITL_CONVERSATION_ID)))
                .findFirst();
    }

    /**
     * Keeps the reference of an approval conversation, after the same tenant and
     * identity checks a message gets, so approval cards can be posted there. The
     * bot being removed drops it.
     */
    private void rememberApprovalConversation(String appId, Activity activity) {
        ChannelIntegrationConfiguration owner = approvalOwner(appId, activity.baseConversationId()).orElse(null);
        if (owner == null || references == null) {
            return;
        }
        String tenantId = activity.tenantId() == null ? null : activity.tenantId().toLowerCase(Locale.ROOT);
        if (!TeamsChannelType.isGuid(tenantId) || !TeamsChannelType.acceptedTenants(owner.getPlatformConfig()).contains(tenantId)
                || credentials.checkRequiredIdentity(channelType, owner) != ChannelConnectionCredentials.IdentityCheck.HELD) {
            return;
        }
        try {
            if ("conversationUpdate".equals(activity.type()) && botIn(activity, "membersRemoved")) {
                references.delete(appId, activity.baseConversationId());
                return;
            }
            // Written only when something a later card needs has changed: every
            // message in a busy approval channel would otherwise be a write.
            boolean unchanged = references.find(appId, activity.baseConversationId())
                    .filter(known -> Objects.equals(known.serviceUrl(), activity.serviceUrl())
                            && Objects.equals(known.tenantId(), tenantId)
                            && Objects.equals(known.botId(), activity.recipientId())
                            && Objects.equals(known.conversationType(), activity.conversationType()))
                    .isPresent();
            if (!unchanged) {
                references.upsert(new TeamsConversationReference(appId, activity.baseConversationId(), activity.conversationType(),
                        activity.serviceUrl(), tenantId, activity.recipientId(), null, Instant.now()));
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("[TEAMS] Could not store the approval conversation reference: %s", e.getMessage());
        }
    }

    private void forgetConversation(String appId, Activity activity) {
        if (references == null) {
            return;
        }
        try {
            references.delete(appId, activity.conversationId());
        } catch (RuntimeException e) {
            LOGGER.warnf("[TEAMS] Could not delete the conversation reference: %s", e.getMessage());
        }
    }

    private void rememberConversation(String appId, String tenantId, Activity activity) {
        if (references == null) {
            return;
        }
        boolean personal = "personal".equals(activity.conversationType());
        String userId = personal && TeamsChannelType.isGuid(activity.fromAadObjectId())
                ? TeamsUserIdentity.eddiUserId(appId, tenantId, activity.fromAadObjectId())
                : null;
        try {
            references.upsert(new TeamsConversationReference(appId, activity.chainConversationId(), activity.conversationType(),
                    activity.serviceUrl(), tenantId, activity.recipientId(), userId, Instant.now()));
        } catch (RuntimeException e) {
            LOGGER.warnf("[TEAMS] Could not store the conversation reference: %s", e.getMessage());
        }
    }

    /**
     * Removes the {@code <at>…</at>} mentions of the bot itself (the entities of
     * type {@code mention} whose {@code mentioned.id} is the recipient), then
     * trims. Mentions of other people stay in the text.
     */
    static String stripBotMentions(String text, JsonNode activity, String recipientId) {
        if (text == null) {
            return "";
        }
        String result = text;
        for (JsonNode entity : activity.path("entities")) {
            if (!"mention".equals(text(entity, "type")) || recipientId == null) {
                continue;
            }
            if (!recipientId.equals(text(entity.path("mentioned"), "id"))) {
                continue;
            }
            String mentionText = text(entity, "text");
            if (mentionText != null && !mentionText.isEmpty()) {
                result = result.replace(mentionText, "");
            }
        }
        return result.replace("&nbsp;", " ").trim();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
