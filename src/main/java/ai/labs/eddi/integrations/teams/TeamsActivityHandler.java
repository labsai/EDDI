/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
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
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    static final String GROUP_NOT_SUPPORTED = "Group discussions are not available in Teams yet.";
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
    static final String AWAITING_NOTICE = "⏸️ This conversation is waiting for a reviewer's approval before it can continue.";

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
    private final int requestTimeoutSeconds;
    private final TeamsMetrics metrics;
    private final ExecutorService executor;
    private final Semaphore inFlight;
    /**
     * The wall clock every turn deadline is measured on. Package-private for tests.
     */
    LongSupplier clock = System::currentTimeMillis;
    private final TeamsFileDownloader files;
    private final Instance<IAttachmentStore> attachmentStore;

    /** Without file support: files are ignored. For tests. */
    public TeamsActivityHandler(ChannelTargetRouter router, TeamsChannelType channelType, ChannelConnectionCredentials credentials,
            ChatThreadConversations threads, IConversationService conversationService, TeamsConnectorClient connector,
            ITeamsConversationReferenceStore references, TeamsMetrics metrics, int requestTimeoutSeconds, int maxInFlight) {
        this(router, channelType, credentials, threads, conversationService, connector, references, metrics, null, null,
                requestTimeoutSeconds, maxInFlight);
    }

    @Inject
    public TeamsActivityHandler(ChannelTargetRouter router, TeamsChannelType channelType, ChannelConnectionCredentials credentials,
            ChatThreadConversations threads, IConversationService conversationService, TeamsConnectorClient connector,
            ITeamsConversationReferenceStore references, TeamsMetrics metrics, TeamsFileDownloader files,
            Instance<IAttachmentStore> attachmentStore,
            @ConfigProperty(name = "eddi.teams.request-timeout-seconds", defaultValue = "60") int requestTimeoutSeconds,
            @ConfigProperty(name = "eddi.teams.max-in-flight", defaultValue = "200") int maxInFlight) {
        this.files = files;
        this.attachmentStore = attachmentStore;
        this.metrics = metrics != null ? metrics : TeamsMetrics.none();
        this.router = router;
        this.channelType = channelType;
        this.credentials = credentials;
        this.threads = threads;
        this.conversationService = conversationService;
        this.connector = connector;
        this.references = references;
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
            String fromId, String fromAadObjectId, String recipientId, boolean targeted, String text, JsonNode raw) {

        String baseConversationId() {
            return TeamsActivityHandler.baseConversationId(conversationId);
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
        return new Activity(text(node, "type"), text(node, "id"), text(node, "serviceUrl"), text(conversation, "id"),
                text(conversation, "conversationType"), tenantId, text(node.path("from"), "id"), text(node.path("from"), "aadObjectId"),
                text(recipient, "id"), recipient.path("isTargeted").asBoolean(false), text(node, "text"), node);
    }

    void handle(String verifiedAppId, JsonNode node) throws Exception {
        Activity activity = parse(node);
        if (activity.conversationId() == null || activity.serviceUrl() == null) {
            LOGGER.debug("[TEAMS] Activity without a conversation or serviceUrl — ignoring");
            return;
        }
        ChannelIntegrationConfiguration integration = owningIntegration(verifiedAppId, activity.baseConversationId()).orElse(null);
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
        rememberConversation(verifiedAppId, tenantId, activity);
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
        List<TeamsFileDownloader.FileRef> sentFiles = sentFiles(integration, activity);
        if (text.isBlank() && sentFiles.isEmpty()) {
            reply(integration, activity, HELP_TEXT);
            return;
        }
        if (text.isBlank()) {
            // A file without a message: the turn still needs an input.
            text = "Attached: " + String.join(", ", sentFiles.stream().map(f -> f.name() == null ? "file" : f.name()).toList());
        }
        InboundOrigin origin = InboundOrigin.application(TeamsChannelType.ID, appId);
        boolean channelBound = activity.baseConversationId().equals(integration.getPlatformConfig().get(TeamsChannelType.KEY_CONVERSATION_ID));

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
        router.lockThreadTarget(TeamsChannelType.ID, activity.baseConversationId(), threadKey(appId, activity), resolved.target());

        ChannelTarget target = resolved.target();
        switch (target.getType()) {
            case AGENT -> converse(running, activity, appId, userId, target.getTargetId(),
                    resolved.strippedMessage() != null ? resolved.strippedMessage() : text, sentFiles);
            case GROUP -> reply(running, activity, GROUP_NOT_SUPPORTED);
            default -> LOGGER.warnf("[TEAMS] Unsupported target type %s", target.getType());
        }
    }

    /**
     * The thread-lock key: the app id with the full conversation id (a channel
     * thread's included). Two bots in one conversation therefore keep separate
     * locks instead of overwriting each other's.
     */
    static String threadKey(String appId, Activity activity) {
        return appId + "|" + activity.conversationId();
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

    private static boolean sameIntegration(ChannelIntegrationConfiguration a, ChannelIntegrationConfiguration b) {
        return a != null && b != null && a.getName() != null && a.getName().equals(b.getName());
    }

    private void converse(ChannelIntegrationConfiguration integration, Activity activity, String appId, String userId, String agentId,
                          String message, List<TeamsFileDownloader.FileRef> sentFiles)
            throws Exception {
        String intent = TeamsHitlResumeObserver.intent(appId, activity.conversationId(), agentId);
        // One budget for the whole activity: a conversation that turns out to have
        // ended is replaced within it, not given a fresh one, so an answer can never
        // arrive later than eddi.teams.request-timeout-seconds after the start.
        long givesUpAt = clock.getAsLong() + TimeUnit.SECONDS.toMillis(requestTimeoutSeconds);
        try {
            ThreadConversation thread = threads.open(agentId, userId, intent);
            StoredFiles stored = storeFiles(integration, activity, sentFiles, thread.conversationId(), userId, givesUpAt);
            if (clock.getAsLong() >= givesUpAt) {
                stored.discard(attachmentStore(), thread.conversationId());
                throw new TurnDroppedException("The budget ran out while the message's files were fetched");
            }
            try {
                deliver(integration, activity, runTurn(thread.conversationId(), message, givesUpAt, stored));
            } catch (IConversationService.ConversationEndedException e) {
                if (clock.getAsLong() >= givesUpAt) {
                    stored.discard(attachmentStore(), thread.conversationId());
                    throw new TurnDroppedException("The budget ran out before the ended conversation could be replaced");
                }
                ThreadConversation fresh;
                try {
                    fresh = threads.replaceEnded(agentId, userId, intent, thread.conversationId(), threads.endReasonOf(thread.conversationId()));
                } catch (Exception failed) {
                    stored.discard(attachmentStore(), thread.conversationId());
                    throw failed;
                }
                StoredFiles moved = stored.copyTo(attachmentStore(), thread.conversationId(), fresh.conversationId(), userId);
                List<String> lost = moved.newlySkipped(stored);
                if (!lost.isEmpty()) {
                    noticeSkipped(integration, activity, lost);
                }
                if (clock.getAsLong() >= givesUpAt) {
                    moved.discard(attachmentStore(), fresh.conversationId());
                    throw new TurnDroppedException("The budget ran out while the ended conversation was replaced");
                }
                try {
                    deliver(integration, activity, runTurn(fresh.conversationId(), message, givesUpAt, moved));
                } catch (IConversationService.ConversationEndedException again) {
                    // Ended as well: there is no second replacement to move the files to.
                    moved.discard(attachmentStore(), fresh.conversationId());
                    throw again;
                }
            }
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            reply(integration, activity, AWAITING_NOTICE);
        } catch (TurnDroppedException e) {
            reply(integration, activity, "⏳ That took longer than " + requestTimeoutSeconds
                    + " seconds, and the agent did not get your message. Please send it again.");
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

    private void deliver(ChannelIntegrationConfiguration integration, Activity activity, SimpleConversationMemorySnapshot snapshot)
            throws IConversationService.ConversationEndedException {
        if (snapshot == SKIPPED_ENDED) {
            throw new IConversationService.ConversationEndedException("Conversation has ended!");
        }
        if (snapshot == SKIPPED_STILL_AWAITING) {
            reply(integration, activity, AWAITING_NOTICE);
            return;
        }
        if (snapshot == SKIPPED_NOT_ACTIVE) {
            reply(integration, activity, SlackHitlSupport.CONVERSATION_NOT_ACTIVE_NOTICE);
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
            reply(integration, activity, AWAITING_NOTICE);
        }
    }

    /**
     * The files of a personal-chat message, when the integration accepts files and
     * this node can download and store them. Empty otherwise: in channels and group
     * chats Teams sends links, not file attachments.
     */
    List<TeamsFileDownloader.FileRef> sentFiles(ChannelIntegrationConfiguration integration, Activity activity) {
        if (files == null || !"personal".equals(activity.conversationType()) || !TeamsChannelType.filesEnabled(integration.getPlatformConfig())) {
            return List.of();
        }
        return TeamsFileDownloader.fileAttachments(activity.raw());
    }

    /**
     * The stored files of one message, as the turn's context sees them: an
     * {@code attachment_<n>} entry ({@code storageRef}, {@code fileName}) per
     * stored file, the way the email channel passes attachments, and
     * {@code teamsFiles}, every file with its {@code attachmentId} or why it was
     * {@code skipped}.
     */
    record StoredFiles(List<Map<String, Object>> described) {

        static final StoredFiles NONE = new StoredFiles(List.of());

        Map<String, Context> context() {
            Map<String, Context> context = new LinkedHashMap<>();
            int n = 0;
            for (Map<String, Object> file : described) {
                Object ref = file.get("attachmentId");
                if (ref != null) {
                    Map<String, Object> reference = new LinkedHashMap<>();
                    reference.put("storageRef", ref);
                    reference.put("fileName", file.get("fileName"));
                    context.put("attachment_" + n++, new Context(Context.ContextType.object, reference));
                }
            }
            if (!described.isEmpty()) {
                context.put("teamsFiles", new Context(Context.ContextType.object, described));
            }
            return context;
        }

        /**
         * The same files in another conversation, after the first one turned out to
         * have ended: each is copied, then removed from the ended conversation, so it
         * is stored (and counted against the quotas) once. A file that cannot be copied
         * is reported as skipped.
         */
        StoredFiles copyTo(IAttachmentStore store, String fromConversationId, String toConversationId, String userId) {
            if (described.isEmpty()) {
                return this;
            }
            List<Map<String, Object>> copied = new ArrayList<>();
            for (Map<String, Object> file : described) {
                Map<String, Object> entry = new LinkedHashMap<>(file);
                Object ref = file.get("attachmentId");
                if (ref != null) {
                    entry.remove("attachmentId");
                    try {
                        byte[] bytes = store.load(ref.toString(), fromConversationId);
                        String name = (String) file.get("fileName");
                        entry.put("attachmentId",
                                store.store(bytes, TeamsFileDownloader.mimeTypeOf(name, bytes), name, toConversationId, null, userId)
                                        .storageRef());
                    } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                        entry.put("skipped", "store_refused");
                    }
                    try {
                        store.delete(ref.toString(), fromConversationId);
                    } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                        LOGGER.debugf("[TEAMS] A file stored in an ended conversation could not be removed: %s", e.getMessage());
                    }
                }
                copied.add(entry);
            }
            return new StoredFiles(copied);
        }

        /**
         * Removes the files again when the conversation did not take the message: no
         * turn refers to them, and sending the message again would store them (and
         * count them against the quotas) a second time.
         */
        void discard(IAttachmentStore store, String conversationId) {
            for (Map<String, Object> file : described) {
                Object ref = file.get("attachmentId");
                if (ref == null) {
                    continue;
                }
                try {
                    store.delete(ref.toString(), conversationId);
                } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                    LOGGER.debugf("[TEAMS] A file of a message that was not taken could not be removed: %s", e.getMessage());
                }
            }
        }

        /** Files skipped here that were stored in {@code before}, as notice lines. */
        List<String> newlySkipped(StoredFiles before) {
            List<String> lost = new ArrayList<>();
            for (int i = 0; i < described.size() && i < before.described().size(); i++) {
                if (described.get(i).get("skipped") != null && before.described().get(i).get("skipped") == null) {
                    lost.add(described.get(i).get("fileName") + " (" + described.get(i).get("skipped").toString().replace('_', ' ') + ")");
                }
            }
            return lost;
        }
    }

    private IAttachmentStore attachmentStore() {
        return attachmentStore != null && attachmentStore.isResolvable() ? attachmentStore.get() : null;
    }

    /**
     * Downloads the files one at a time and stores each in the conversation, so at
     * most one file is held in memory per activity. Tells the user once about the
     * files that were left out.
     */
    StoredFiles storeFiles(ChannelIntegrationConfiguration integration, Activity activity, List<TeamsFileDownloader.FileRef> sentFiles,
                           String conversationId, String userId, long givesUpAt) {
        if (sentFiles.isEmpty()) {
            return StoredFiles.NONE;
        }
        IAttachmentStore store = attachmentStore();
        List<Map<String, Object>> described = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (int i = 0; i < sentFiles.size(); i++) {
            TeamsFileDownloader.FileRef file = sentFiles.get(i);
            String name = file.name() == null || file.name().isBlank() ? "file" : file.name();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("fileName", name);
            String reason;
            if (i >= TeamsFileDownloader.MAX_FILES) {
                reason = "too_many";
            } else if (store == null) {
                reason = "store_unavailable";
            } else {
                // Closed once stored: the bytes count against the download slots until then.
                try (TeamsFileDownloader.Outcome outcome = files.download(integration, file, givesUpAt)) {
                    reason = outcome.refused();
                    if (outcome.ok()) {
                        try {
                            entry.put("attachmentId", store
                                    .store(outcome.bytes(), TeamsFileDownloader.mimeTypeOf(name, outcome.bytes()), name, conversationId, null,
                                            userId)
                                    .storageRef());
                        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                            LOGGER.infof("[TEAMS] Integration '%s': a file was not stored: %s", sanitize(integration.getName()),
                                    sanitize(e.getMessage()));
                            reason = "store_refused";
                        }
                    }
                } catch (RuntimeException e) {
                    // One file's failure leaves the others, and the message, alone. Only the
                    // type is logged: the message may quote the link, which is a credential.
                    LOGGER.warnf("[TEAMS] Integration '%s': a file could not be downloaded: %s", sanitize(integration.getName()),
                            e.getClass().getSimpleName());
                    reason = "network";
                }
            }
            if (reason != null) {
                entry.put("skipped", reason);
                skipped.add(name + " (" + reason.replace('_', ' ') + ")");
            }
            described.add(entry);
        }
        if (!skipped.isEmpty()) {
            noticeSkipped(integration, activity, skipped);
        }
        return new StoredFiles(described);
    }

    private void noticeSkipped(ChannelIntegrationConfiguration integration, Activity activity, List<String> skipped) {
        try {
            reply(integration, activity, "⚠️ I could not read: " + String.join(", ", skipped) + ".");
        } catch (RuntimeException e) {
            // The turn goes on; the agent sees the skipped files in teamsFiles.
            LOGGER.debugf("[TEAMS] The skipped-files notice could not be posted: %s", sanitize(e.getMessage()));
        }
    }

    /** The time was up before a turn started: none ran, or will. */
    private static final class TurnDroppedException extends TimeoutException {
        private static final long serialVersionUID = 1L;

        TurnDroppedException(String message) {
            super(message);
        }
    }

    /**
     * Runs the turn, and removes the message's files again when the conversation
     * did not take it (it waits for an approval, refused the message, or never
     * started the turn). After a timeout the turn may still be reading them, so
     * they stay until the engine reports that it dropped the turn, if it does. An
     * ended conversation keeps them for its replacement.
     */
    private SimpleConversationMemorySnapshot runTurn(String conversationId, String message, long givesUpAt, StoredFiles stored) throws Exception {
        boolean taken = true;
        try {
            SimpleConversationMemorySnapshot snapshot = sendAndWait(conversationId, message, givesUpAt, stored.context(),
                    () -> stored.discard(attachmentStore(), conversationId));
            taken = snapshot != SKIPPED_STILL_AWAITING && snapshot != SKIPPED_NOT_ACTIVE;
            return snapshot;
        } catch (TurnDroppedException e) {
            taken = false;
            throw e;
        } finally {
            if (!taken) {
                stored.discard(attachmentStore(), conversationId);
            }
        }
    }

    /**
     * @param neverRan
     *            called when no turn will run and the returned snapshot or a
     *            {@link TurnDroppedException} does not say so: the service refused
     *            the message, or dropped the turn after this wait had ended
     */
    private SimpleConversationMemorySnapshot sendAndWait(String conversationId, String message, long givesUpAt, Map<String, Context> extraContext,
                                                         Runnable neverRan)
            throws Exception {
        var inputData = new InputData();
        inputData.setInput(message);
        Map<String, Context> context = new LinkedHashMap<>(extraContext);
        context.put("teams", new Context(Context.ContextType.string, "true"));
        inputData.setContext(context);
        // The wait below gives up at the activity's deadline; a turn still queued then
        // is
        // dropped by the engine instead of running unseen later.
        inputData.setCallerGivesUpAtEpochMs(givesUpAt);
        var future = new CompletableFuture<SimpleConversationMemorySnapshot>();
        var responses = new IConversationService.ConversationResponseHandler() {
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
                if (!future.complete(state == ConversationState.AWAITING_HUMAN
                        ? SKIPPED_STILL_AWAITING
                        : state == ConversationState.ENDED ? SKIPPED_ENDED : SKIPPED_NOT_ACTIVE)) {
                    neverRan.run();
                }
            }

            @Override
            public void onCallerGone(SimpleConversationMemorySnapshot snapshot) {
                // Dropped at the deadline stamped above: this wait has run out
                // too, so it is the timeout, not an ended or busy conversation.
                // Most often it has ended already: the turn is dropped when its place
                // in the queue comes up, after the deadline.
                if (!future.completeExceptionally(new TurnDroppedException("The turn was still queued when the wait ran out"))) {
                    neverRan.run();
                }
            }
        };
        try {
            conversationService.say(conversationId, false, true, Collections.emptyList(), inputData, false, responses);
        } catch (IConversationService.ConversationEndedException e) {
            // The caller moves the files to the replacement.
            throw e;
        } catch (Exception e) {
            neverRan.run();
            throw e;
        }
        try {
            // Only the time left until the stamped deadline: say() itself can take a
            // while, and a turn that finishes after the deadline is not posted.
            try {
                return future.get(Math.max(0, givesUpAt - clock.getAsLong()), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // Cancelled, so that a report that comes later knows nobody waits any more.
                if (future.cancel(false)) {
                    throw e;
                }
                return future.get();
            }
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
        connector.sendText(integration, activity.serviceUrl(), activity.conversationId(), activity.id(), text);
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
            references.upsert(new TeamsConversationReference(appId, activity.conversationId(), activity.conversationType(),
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
