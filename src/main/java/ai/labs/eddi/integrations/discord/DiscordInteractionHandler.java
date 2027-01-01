/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.ResolvedTarget;
import ai.labs.eddi.integrations.channels.ChatThreadConversations;
import ai.labs.eddi.integrations.channels.ChatThreadConversations.ThreadConversation;
import ai.labs.eddi.integrations.discord.DiscordApiClient.InteractionRef;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Handles one verified Discord interaction in two steps.
 * <p>
 * <b>{@link #triage} — synchronous, inside Discord's 3 seconds.</b> Decides
 * whether the interaction is answered at all, from the signed payload only:
 * <ol>
 * <li>The integration is the one bound to the interaction's channel — or, in a
 * thread, to the thread's parent channel — <em>and</em> declaring the
 * application the endpoint path named and whose key verified the request.</li>
 * <li>The interaction comes from a guild in that integration's
 * {@code allowedGuildIds}, through the guild install: an interaction whose
 * {@code authorizing_integration_owners} does not name that guild under the
 * guild-install key ({@code "0"}) is a user install and is refused.</li>
 * <li>The channel is a text channel or a public thread; the command is the
 * integration's {@code commandName}.</li>
 * </ol>
 * A refusal is the ephemeral answer; anything else is deferred (type 5) and
 * handed to {@link #dispatch}.
 * <p>
 * <b>{@link #dispatch} — in the background.</b> Run in a text channel, the
 * command gets a thread: started from the deferred response message (the D1
 * spike), else from a message of the bot's own; the deferred message becomes a
 * one-line pointer to it. Run inside a thread, the thread is the conversation.
 * The thread id is the conversation key; the agent's answer is posted into the
 * thread with the bot token, because a turn may outlast the 15-minute
 * interaction token. Without the thread permissions the answer is given in the
 * channel, naming what is missing.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordInteractionHandler {

    private static final Logger LOGGER = Logger.getLogger(DiscordInteractionHandler.class);

    static final int TYPE_APPLICATION_COMMAND = 2;
    public static final int TYPE_MESSAGE_COMPONENT = 3;
    public static final int TYPE_MODAL_SUBMIT = 5;
    static final int CHANNEL_GUILD_TEXT = 0;
    static final int CHANNEL_PUBLIC_THREAD = 11;
    static final String GUILD_INSTALL = "0";

    static final BigInteger CREATE_PUBLIC_THREADS = BigInteger.ONE.shiftLeft(35);
    static final BigInteger SEND_MESSAGES_IN_THREADS = BigInteger.ONE.shiftLeft(38);

    /** The interaction token's lifetime, less a margin for the call itself. */
    static final Duration FOLLOWUP_WINDOW = Duration.ofMinutes(14);

    /** The string option that carries the user's text. */
    public static final String OPTION_MESSAGE = "message";

    static final String HELP_TEXT = "Ask me something with `/%s message:<your question>`. I answer in a thread; to continue, run "
            + "the command again inside that thread.";
    static final String GUILD_REFUSED_TEXT = "This bot is not enabled for this server.";
    static final String USER_INSTALL_REFUSED_TEXT = "This command only works where the bot is installed in the server, not as a "
            + "user app.";
    static final String DM_REFUSED_TEXT = "Direct messages are not supported yet. Use the command in a server channel.";
    static final String NOT_SERVED_TEXT = "This channel is not connected to an agent.";
    static final String UNSUPPORTED_CHANNEL_TEXT = "This command works in text channels and their threads only — not in forum, "
            + "media, announcement or voice channels.";
    static final String UNKNOWN_COMMAND_TEXT = "Unknown command.";
    static final String UNSUPPORTED_TYPE_TEXT = "This button or form is not handled here.";
    static final String POINTER_TEXT = "Answering in the thread <#%s>.";
    static final String MISSING_THREAD_PERMISSIONS = "\n\n-# I could not open a thread: the bot needs the Create Public Threads and "
            + "Send Messages in Threads permissions in this channel.";
    static final String THREAD_LIMIT_REACHED = "\n\n-# I could not open a thread: this server has reached Discord's limit of active threads. "
            + "Archive a thread that is no longer needed, or try again later.";
    static final String THREAD_UNAVAILABLE = "\n\n-# I could not open a thread: Discord did not answer the request. Please try again.";
    static final String GROUP_THREAD_UNAVAILABLE = "A group discussion runs in a thread of its own, and I could not open one just now: "
            + "Discord did not answer the request. Please try again.";
    static final String GROUP_THREAD_LIMIT = "A group discussion runs in a thread of its own, and I could not open one: this server has "
            + "reached Discord's limit of active threads. Archive a thread that is no longer needed, or try again later.";
    static final String GROUP_NEEDS_THREAD = "A group discussion runs in a thread of its own, and I could not open one here: the bot "
            + "needs the Create Public Threads and Send Messages in Threads permissions in this channel.";
    /**
     * Said when the thread's target cannot be read or claimed: agent threads too,
     * so it does not talk about a discussion.
     */
    static final String THREAD_STATE_UNAVAILABLE = "⚠️ EDDI cannot reach its shared state right now, so it cannot tell which agent or group "
            + "this thread belongs to. Please try again in a minute.";
    static final String GROUP_NOT_SUPPORTED = "Group discussions are not available in Discord yet.";
    static final String DELIVERY_FAILED_TEXT = "⚠️ I have an answer but could not post it here. Please try again.";
    static final String CONVERSATION_ENDED_TEXT = "This conversation has ended, and a new one ended straight away too. "
            + "Please try again in a moment.";
    static final String ERROR_TEXT = "⚠️ Sorry, I encountered an error processing your message. Please try again.";
    public static final String BUSY_TEXT = "I'm answering too many questions right now. Please try again in a minute.";
    static final String NO_OUTPUT_NOTICE = "_The agent finished without a reply._";
    static final String AWAITING_NOTICE = "⏸️ This conversation is waiting for a reviewer's approval before it can continue.";

    private static final SimpleConversationMemorySnapshot SKIPPED_STILL_AWAITING = new SimpleConversationMemorySnapshot();
    private static final SimpleConversationMemorySnapshot SKIPPED_NOT_ACTIVE = new SimpleConversationMemorySnapshot();
    private static final SimpleConversationMemorySnapshot SKIPPED_ENDED = new SimpleConversationMemorySnapshot();

    /** The parsed fields of an interaction this handler uses. */
    record Interaction(String id, int type, String applicationId, String token, String guildId, String channelId, int channelType,
            String parentId, String userId, String guildInstallOwner, String appPermissions, String commandName, String text) {

        /** The channel an integration is bound to: the parent of a thread. */
        String routingChannelId() {
            return channelType == CHANNEL_PUBLIC_THREAD ? parentId : channelId;
        }

        boolean inThread() {
            return channelType == CHANNEL_PUBLIC_THREAD;
        }

        @Override
        public String toString() {
            return "Interaction[id=" + id + ", type=" + type + ", channelId=" + channelId + ", token=<REDACTED>]";
        }
    }

    /**
     * The outcome of {@link #triage}: either an ephemeral refusal or an accepted
     * interaction for {@link #dispatch}.
     */
    public record Triage(String ephemeralText, Accepted accepted) {
        static Triage refuse(String text) {
            return new Triage(text, null);
        }
    }

    /** An interaction to defer and process. */
    public record Accepted(ChannelIntegrationConfiguration integration, Interaction interaction, Instant receivedAt) {
        @Override
        public String toString() {
            return "Accepted[integration=" + (integration == null ? null : integration.getName()) + ", interaction=" + interaction + "]";
        }
    }

    private final ChannelTargetRouter router;
    private final DiscordApiClient api;
    private final ChatThreadConversations threads;
    private final IConversationService conversationService;
    private final DiscordMetrics metrics;
    private final int requestTimeoutSeconds;
    private final Clock clock;
    private final ExecutorService executor;
    private final Semaphore turns;
    private final DiscordGroupThreads groups;
    private final DiscordHitlSupport hitl;

    static final int ORIGINAL_ATTEMPTS = 3;

    /** Between reads of the deferred message; zero in tests. */
    Duration originalRetryDelay = Duration.ofMillis(700);

    @Inject
    public DiscordInteractionHandler(ChannelTargetRouter router, DiscordApiClient api, ChatThreadConversations threads,
            IConversationService conversationService, DiscordGroupThreads groups, DiscordHitlSupport hitl, DiscordMetrics metrics,
            @ConfigProperty(name = "eddi.discord.request-timeout-seconds", defaultValue = "300") int requestTimeoutSeconds,
            @ConfigProperty(name = "eddi.discord.max-concurrent-turns", defaultValue = "32") int maxConcurrentTurns) {
        this(router, api, threads, conversationService, metrics, requestTimeoutSeconds, Clock.systemUTC(), maxConcurrentTurns, groups, hitl);
    }

    DiscordInteractionHandler(ChannelTargetRouter router, DiscordApiClient api, ChatThreadConversations threads,
            IConversationService conversationService, DiscordMetrics metrics, int requestTimeoutSeconds, Clock clock, int maxConcurrentTurns,
            DiscordGroupThreads groups, DiscordHitlSupport hitl) {
        this.groups = groups;
        this.hitl = hitl;
        this.turns = new Semaphore(Math.max(1, maxConcurrentTurns));
        this.router = router;
        this.api = api;
        this.threads = threads;
        this.conversationService = conversationService;
        this.metrics = metrics != null ? metrics : DiscordMetrics.none();
        this.requestTimeoutSeconds = requestTimeoutSeconds;
        this.clock = clock;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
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

    // ─── Parsing ────────────────────────────────────────────────────────────────

    static Interaction parse(JsonNode node) {
        JsonNode channel = node.path("channel");
        JsonNode data = node.path("data");
        String userId = text(node.path("member").path("user"), "id");
        if (userId == null) {
            userId = text(node.path("user"), "id");
        }
        String message = null;
        for (JsonNode option : data.path("options")) {
            if (OPTION_MESSAGE.equals(text(option, "name")) && option.path("value").isTextual()) {
                message = option.path("value").asText();
            }
        }
        String channelId = text(node, "channel_id");
        if (channelId == null) {
            channelId = text(channel, "id");
        }
        return new Interaction(text(node, "id"), node.path("type").asInt(-1), text(node, "application_id"), text(node, "token"),
                text(node, "guild_id"), channelId, channel.path("type").asInt(-1), text(channel, "parent_id"), userId,
                text(node.path("authorizing_integration_owners"), GUILD_INSTALL), text(node, "app_permissions"), text(data, "name"),
                message == null ? "" : message.trim());
    }

    // ─── Triage ─────────────────────────────────────────────────────────────────

    /**
     * Decides, synchronously, whether a verified interaction is answered. Called
     * only after the signature check with {@code verifyingKey} and the
     * {@code application_id} check.
     *
     * @param verifiedApplicationId
     *            the application of the endpoint path, whose key verified the
     *            request
     * @param verifyingKey
     *            the public key that verified it (lower-case hex)
     */
    public Triage triage(String verifiedApplicationId, String verifyingKey, JsonNode node) {
        Interaction interaction = parse(node);
        if (interaction.type() != TYPE_APPLICATION_COMMAND) {
            metrics.interaction(DiscordMetrics.UNSUPPORTED_TYPE);
            return Triage.refuse(UNSUPPORTED_TYPE_TEXT);
        }
        if (interaction.guildId() == null) {
            metrics.interaction(DiscordMetrics.DM_REFUSED);
            return Triage.refuse(DM_REFUSED_TEXT);
        }
        if (!interaction.guildId().equals(interaction.guildInstallOwner())) {
            // A user install: commands arrive from servers the bot is not in, its token
            // cannot post there, and nobody admitted that server.
            metrics.interaction(DiscordMetrics.USER_INSTALL_REFUSED);
            return Triage.refuse(USER_INSTALL_REFUSED_TEXT);
        }
        if (interaction.channelType() != CHANNEL_GUILD_TEXT && interaction.channelType() != CHANNEL_PUBLIC_THREAD) {
            metrics.interaction(DiscordMetrics.UNSUPPORTED_CHANNEL);
            return Triage.refuse(UNSUPPORTED_CHANNEL_TEXT);
        }
        String routingChannel = interaction.routingChannelId();
        ChannelIntegrationConfiguration integration = routingChannel == null
                ? null
                : router.getIntegration(DiscordChannelType.ID, routingChannel)
                        .filter(cfg -> declares(cfg, verifiedApplicationId, verifyingKey))
                        .orElse(null);
        if (integration == null) {
            metrics.interaction(DiscordMetrics.CHANNEL_NOT_SERVED);
            return Triage.refuse(NOT_SERVED_TEXT);
        }
        if (!DiscordChannelType.allowedGuilds(integration.getPlatformConfig()).contains(interaction.guildId())) {
            LOGGER.warnf("[DISCORD] Interaction for integration '%s' from guild %s, which it does not allow — refused",
                    sanitize(integration.getName()), sanitize(interaction.guildId()));
            metrics.interaction(DiscordMetrics.GUILD_REFUSED);
            return Triage.refuse(GUILD_REFUSED_TEXT);
        }
        String commandName = DiscordChannelType.commandName(integration.getPlatformConfig());
        if (!commandName.equals(interaction.commandName())) {
            metrics.interaction(DiscordMetrics.UNKNOWN_COMMAND);
            return Triage.refuse(UNKNOWN_COMMAND_TEXT);
        }
        if (interaction.text().isEmpty() || "help".equalsIgnoreCase(interaction.text())) {
            metrics.interaction(DiscordMetrics.HELP);
            return Triage.refuse(HELP_TEXT.formatted(commandName));
        }
        if (!DiscordChannelType.isSnowflake(interaction.userId()) || !DiscordChannelType.isSnowflake(interaction.id())) {
            metrics.interaction(DiscordMetrics.UNSUPPORTED_TYPE);
            return Triage.refuse(UNKNOWN_COMMAND_TEXT);
        }
        try {
            new InteractionRef(verifiedApplicationId, interaction.id(), interaction.token());
        } catch (IllegalArgumentException e) {
            metrics.interaction(DiscordMetrics.UNSUPPORTED_TYPE);
            return Triage.refuse(UNKNOWN_COMMAND_TEXT);
        }
        metrics.interaction(DiscordMetrics.HANDLED);
        return new Triage(null, new Accepted(integration, interaction, clock.instant()));
    }

    /**
     * Whether {@code integration} declares the application and carries the key that
     * verified the request: an integration whose stored key differs (an import that
     * skipped the save-time proof) does not answer requests signed for another.
     */
    static boolean declares(ChannelIntegrationConfiguration integration, String applicationId, String verifyingKey) {
        Map<String, String> pc = integration.getPlatformConfig();
        return pc != null && applicationId != null && applicationId.equals(pc.get(DiscordChannelType.KEY_APPLICATION_ID))
                && verifyingKey != null && verifyingKey.equals(DiscordChannelType.publicKey(pc));
    }

    /**
     * The integration an interaction in a channel belongs to, by the same rules as
     * {@link #triage}: a guild install, from a guild the integration allows, in a
     * text channel or public thread whose (parent) channel the integration is bound
     * to, declaring the application and holding the verifying key. {@code null}
     * otherwise. Used for approval clicks and modal submits.
     */
    static ChannelIntegrationConfiguration servingIntegration(ChannelTargetRouter router, String applicationId, String verifyingKey,
                                                              Interaction interaction) {
        if (interaction.guildId() == null || !interaction.guildId().equals(interaction.guildInstallOwner())
                || (interaction.channelType() != CHANNEL_GUILD_TEXT && interaction.channelType() != CHANNEL_PUBLIC_THREAD)
                || interaction.routingChannelId() == null) {
            return null;
        }
        return router.getIntegration(DiscordChannelType.ID, interaction.routingChannelId())
                .filter(cfg -> declares(cfg, applicationId, verifyingKey))
                .filter(cfg -> DiscordChannelType.allowedGuilds(cfg.getPlatformConfig()).contains(interaction.guildId()))
                .orElse(null);
    }

    // ─── Background ─────────────────────────────────────────────────────────────

    /**
     * Processes a deferred interaction in the background, unless
     * {@code eddi.discord.max-concurrent-turns} commands are already being waited
     * on: every member of an allowed server can run the command, and each may hold
     * a slot for {@code request-timeout-seconds}. The slot is released when the
     * wait ends, not when the engine turn does: a turn that outlives the wait runs
     * on without one (the engine does not cancel it), as a group discussion past
     * its completion timeout does. The cap bounds this node's waiting threads, not
     * its live engine turns; the documentation of the property says so.
     *
     * @return {@code false} when it was not taken; the caller refuses it
     */
    public boolean dispatch(Accepted accepted) {
        if (!turns.tryAcquire()) {
            metrics.interaction(DiscordMetrics.BUSY);
            return false;
        }
        try {
            executor.submit(OrgPropagation.wrap(() -> {
                try {
                    handle(accepted);
                } catch (Exception e) {
                    // The message only: a cause may name an interaction-webhook URI.
                    LOGGER.errorf("[DISCORD] Error handling an interaction for integration '%s': %s",
                            sanitize(accepted.integration().getName()), e.getClass().getSimpleName() + ": " + e.getMessage());
                } finally {
                    turns.release();
                }
            }));
        } catch (RuntimeException e) {
            turns.release();
            throw e;
        }
        return true;
    }

    void handle(Accepted admitted) {
        Interaction interaction = admitted.interaction();
        InteractionRef ref = new InteractionRef(interaction.applicationId(), interaction.id(), interaction.token());
        // The router's binding as it is now: an operator may have changed the
        // connection (and retired the old one) since triage, and every bot call of this
        // command must use the current one. A binding that no longer admits the
        // command is refused before a thread is opened.
        ChannelIntegrationConfiguration current = interaction.routingChannelId() == null
                ? null
                : router.getIntegration(DiscordChannelType.ID, interaction.routingChannelId())
                        .filter(cfg -> sameBinding(admitted.integration(), cfg)).orElse(null);
        if (current == null) {
            trySend(new Reply(admitted, ref, null, false, ""), NOT_SERVED_TEXT);
            return;
        }
        if (!DiscordChannelType.allowedGuilds(current.getPlatformConfig()).contains(interaction.guildId())) {
            metrics.interaction(DiscordMetrics.GUILD_REFUSED);
            trySend(new Reply(admitted, ref, null, false, ""), GUILD_REFUSED_TEXT);
            return;
        }
        Accepted accepted = current == admitted.integration() ? admitted : new Accepted(current, interaction, admitted.receivedAt());
        ChannelIntegrationConfiguration integration = accepted.integration();
        Reply reply;
        if (interaction.inThread()) {
            metrics.threadCreated("existing");
            reply = new Reply(accepted, ref, interaction.channelId(), true, "");
        } else {
            reply = openThread(accepted, ref);
        }
        try {
            converse(reply, integration, interaction);
        } catch (ClusterUnavailableException e) {
            // The thread's target lives in a shared cache that fails closed: one node's
            // copy cannot say which target another node gave this thread.
            LOGGER.warnf("[DISCORD] Thread targets unavailable: %s", e.getMessage());
            trySend(reply, THREAD_STATE_UNAVAILABLE);
        }
    }

    /**
     * One more attempt to start the thread from the same message after an uncertain
     * failure: {@code originalId} when it now exists (created, or Discord says one
     * already does), else {@code null}.
     */
    private String reconcileThread(ChannelIntegrationConfiguration integration, String channelId, String originalId, String name) {
        try {
            DiscordResponse again = api.startThreadFromMessage(integration, channelId, originalId, name);
            if (again.ok() || again.errorCode() == 160004) {
                metrics.threadCreated("deferred_response");
                return originalId;
            }
        } catch (DiscordDeliveryException e) {
            LOGGER.warnf("[DISCORD] Could not confirm the thread of the deferred response for integration '%s': %s",
                    sanitize(integration.getName()), e.getMessage());
        }
        return null;
    }

    /**
     * Starts the conversation thread for a command run in a text channel. The order
     * is the D1 spike's: read the deferred message's id, start the thread from it,
     * and only then edit that message into a pointer.
     */
    Reply openThread(Accepted accepted, InteractionRef ref) {
        ChannelIntegrationConfiguration integration = accepted.integration();
        Interaction interaction = accepted.interaction();
        if (!hasThreadPermissions(interaction.appPermissions())) {
            // Known from the signed payload: trying anyway would only spend a 403 from
            // the IP's shared invalid-request budget.
            metrics.threadCreated("failed");
            return new Reply(accepted, ref, null, false, MISSING_THREAD_PERMISSIONS);
        }
        String threadId = null;
        // Whether any request failed on Discord's side (5xx, rate limit, network)
        // rather than being refused: the permissions are in the payload, so a failure
        // with them present must not tell the user to change them.
        boolean[] transientFailure = {false};
        // Discord's 160006: the server's active-thread limit, which has nothing to do
        // with the bot's permissions.
        boolean[] threadLimit = {false};
        String name = DiscordApiClient.threadName(interaction.text());
        String originalId = null;
        try {
            Optional<String> original = originalMessageId(integration, ref);
            if (original.isPresent()) {
                originalId = original.get();
                DiscordResponse started = api.startThreadFromMessage(integration, interaction.channelId(), original.get(), name);
                transientFailure[0] |= transientFailure(started);
                threadLimit[0] |= started.errorCode() == 160006;
                if (started.ok() || started.errorCode() == 160004) {
                    // 160004: a thread already exists for this message — its id is the
                    // message id.
                    threadId = original.get();
                    metrics.threadCreated("deferred_response");
                }
            }
        } catch (DiscordDeliveryException e) {
            // A 5xx or a network failure on the deferred-message path says nothing about
            // the bot-message path (the 4xx answers fall through the same way): try it.
            transientFailure[0] = true;
            LOGGER.warnf("[DISCORD] Could not start a thread from the deferred response for integration '%s': %s",
                    sanitize(integration.getName()), e.getMessage());
            if (originalId != null) {
                // A lost answer does not say Discord refused: the thread may exist already. Ask
                // the same message again — 160004 means it does, and starting a second thread
                // from another message would leave this one empty.
                threadId = reconcileThread(integration, interaction.channelId(), originalId, name);
            }
        }
        try {
            if (threadId == null) {
                DiscordResponse own = api.createMessage(integration, interaction.channelId(), "🧵 " + name);
                transientFailure[0] |= transientFailure(own);
                String ownId = own.ok() ? own.body().path("id").asText(null) : null;
                if (DiscordChannelType.isSnowflake(ownId)) {
                    DiscordResponse started = api.startThreadFromMessage(integration, interaction.channelId(), ownId, name);
                    transientFailure[0] |= transientFailure(started);
                    threadLimit[0] |= started.errorCode() == 160006;
                    if (started.ok() || started.errorCode() == 160004) {
                        threadId = ownId;
                        metrics.threadCreated("own_message");
                    }
                }
            }
        } catch (DiscordDeliveryException e) {
            transientFailure[0] = true;
            LOGGER.warnf("[DISCORD] Could not open a thread for integration '%s': %s", sanitize(integration.getName()), e.getMessage());
        }
        if (threadId == null) {
            metrics.threadCreated("failed");
            String notice = transientFailure[0] ? THREAD_UNAVAILABLE : threadLimit[0] ? THREAD_LIMIT_REACHED : MISSING_THREAD_PERMISSIONS;
            return new Reply(accepted, ref, null, false, notice);
        }
        pointTo(integration, ref, threadId);
        return new Reply(accepted, ref, threadId, false, "");
    }

    /**
     * A response that says Discord failed (server error, rate limit), not refused.
     */
    private static boolean transientFailure(DiscordResponse response) {
        return response != null && (response.status() >= 500 || response.status() == 429);
    }

    /**
     * Turns the deferred response into the pointer to the thread. When Discord
     * refuses the edit, the pointer goes out as a follow-up in the channel instead,
     * so the command is not left without a link to where its answer is.
     */
    private void pointTo(ChannelIntegrationConfiguration integration, InteractionRef ref, String threadId) {
        String pointer = POINTER_TEXT.formatted(threadId);
        try {
            DiscordResponse edited = api.editOriginal(integration, ref, pointer);
            if (edited != null && edited.ok()) {
                return;
            }
            LOGGER.debugf("[DISCORD] Discord refused the pointer edit (HTTP %s); following up instead",
                    edited == null ? "?" : String.valueOf(edited.status()));
        } catch (DiscordDeliveryException e) {
            LOGGER.debugf("[DISCORD] Could not edit the deferred response into a pointer: %s", e.getMessage());
        }
        try {
            DiscordResponse followed = api.followup(integration, ref, pointer, false);
            if (followed == null || !followed.ok()) {
                LOGGER.debugf("[DISCORD] The pointer follow-up was refused too (HTTP %s)",
                        followed == null ? "?" : String.valueOf(followed.status()));
            }
        } catch (DiscordDeliveryException e) {
            LOGGER.debugf("[DISCORD] Could not post the pointer as a follow-up either: %s", e.getMessage());
        }
    }

    /**
     * The deferred message's id. The deferral is this endpoint's HTTP answer, so
     * the background task can ask before Discord has stored it; a few short retries
     * keep that race from sending every conversation down the fallback path.
     */
    private Optional<String> originalMessageId(ChannelIntegrationConfiguration integration, InteractionRef ref) {
        for (int attempt = 0; attempt < ORIGINAL_ATTEMPTS; attempt++) {
            Optional<String> id = api.originalMessageId(integration, ref);
            if (id.isPresent()) {
                return id;
            }
            if (attempt + 1 < ORIGINAL_ATTEMPTS && !originalRetryDelay.isZero()) {
                try {
                    Thread.sleep(originalRetryDelay.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    static boolean hasThreadPermissions(String appPermissions) {
        if (appPermissions == null || !appPermissions.matches("^[0-9]{1,40}$")) {
            return false;
        }
        BigInteger bits = new BigInteger(appPermissions);
        return bits.and(CREATE_PUBLIC_THREADS).signum() != 0 && bits.and(SEND_MESSAGES_IN_THREADS).signum() != 0;
    }

    private void converse(Reply reply, ChannelIntegrationConfiguration integration, Interaction interaction) {
        String conversationKey = reply.threadId() != null ? reply.threadId() : interaction.channelId();
        String routingChannel = interaction.routingChannelId();
        String threadKey = interaction.applicationId() + "|" + conversationKey;

        // Only a real thread keeps a target. Without one (the channel fallback) the key
        // would be the channel itself, and one command's trigger would route every
        // later command there.
        boolean inThread = reply.threadId() != null;
        ResolvedTarget resolved = null;
        ResolvedTarget locked = inThread ? router.resolveThreadTarget(DiscordChannelType.ID, routingChannel, threadKey) : null;
        // Checked against the integration the router holds now (the lock's), not the
        // copy triage read: a refresh in between may have removed the target.
        if (locked != null && sameBinding(locked.integration(), integration) && stillBound(locked.integration(), locked.target())) {
            resolved = locked;
        }
        if (resolved == null) {
            resolved = router.resolveTarget(DiscordChannelType.ID, routingChannel, interaction.text());
            if (inThread) {
                resolved = keepLinkedGroup(resolved, threadKey);
            }
        }
        if (resolved == null || !sameBinding(resolved.integration(), integration)) {
            trySend(reply, HELP_TEXT.formatted(DiscordChannelType.commandName(integration.getPlatformConfig())));
            return;
        }
        // The binding that supplies the target decides admission too: a refresh since
        // triage may have removed this server from its allowedGuildIds. Its connection
        // is the one every bot call of this turn (answer, approval card) uses.
        reply.useIntegration(resolved.integration());
        if (!DiscordChannelType.allowedGuilds(resolved.integration().getPlatformConfig()).contains(interaction.guildId())) {
            metrics.interaction(DiscordMetrics.GUILD_REFUSED);
            trySend(reply, GUILD_REFUSED_TEXT);
            return;
        }
        if (resolved.strippedMessage() != null && resolved.strippedMessage().isBlank()) {
            // A group trigger and nothing else ("research:"): refused before the thread is
            // locked to that target, so the user can still choose another.
            trySend(reply, HELP_TEXT.formatted(DiscordChannelType.commandName(integration.getPlatformConfig())));
            return;
        }
        if (inThread && resolved != locked) {
            if (resolved.target().getType() != ChannelTarget.TargetType.GROUP && groups != null && groups.linkedDiscussionActive(threadKey)) {
                // A group target an admin removed (or an agent made the default) must not
                // take the thread while its discussion is still going or its state is
                // unknown: no command could reach that discussion afterwards.
                trySend(reply, DiscordGroupThreads.STILL_RUNNING);
                return;
            }
            resolved = lock(routingChannel, threadKey, locked, resolved);
        }
        ChannelTarget target = resolved.target();
        String message = resolved.strippedMessage() != null ? resolved.strippedMessage() : interaction.text();
        switch (target.getType()) {
            case AGENT -> converseWithAgent(reply, interaction, conversationKey, target.getTargetId(), message);
            case GROUP -> discussInThread(reply, interaction, conversationKey, target.getTargetId(), message);
            default -> LOGGER.warnf("[DISCORD] Unsupported target type %s", target.getType());
        }
    }

    /**
     * A thread's target lock lives for a day, its group discussion's link for a
     * week. Once the lock has expired, a plain follow-up would otherwise route to
     * the default target and replace a completed discussion's link instead of
     * continuing it: the link keeps the group, for as long as the integration still
     * binds it (a group an admin removed is not revived).
     */
    private ResolvedTarget keepLinkedGroup(ResolvedTarget resolved, String threadKey) {
        if (resolved == null || groups == null || resolved.integration() == null || resolved.integration().getTargets() == null) {
            return resolved;
        }
        Optional<String> linked = groups.linkedGroupId(threadKey);
        if (linked == null || linked.isEmpty()) {
            return resolved;
        }
        ChannelTarget current = resolved.target();
        if (current != null && current.getType() == ChannelTarget.TargetType.GROUP && linked.get().equals(current.getTargetId())) {
            return resolved;
        }
        for (ChannelTarget bound : resolved.integration().getTargets()) {
            if (bound != null && bound.getType() == ChannelTarget.TargetType.GROUP && linked.get().equals(bound.getTargetId())) {
                // The whole text: a trigger named in it is not this target's.
                return new ResolvedTarget(bound, null, resolved.integration(), resolved.legacyBotToken(), resolved.legacySigningSecret());
            }
        }
        return resolved;
    }

    /**
     * Locks the thread to {@code resolved}'s target. A thread without a lock is
     * claimed atomically: when two first commands race, the one whose lock landed
     * decides, and this command goes to that target too (with its whole text: the
     * trigger it named is not the winner's). A lock whose target is no longer bound
     * is replaced the same way (only while it is still the one read).
     */
    private ResolvedTarget lock(String routingChannel, String threadKey, ResolvedTarget locked, ResolvedTarget resolved) {
        // An obsolete lock is replaced only while it is still the one read; the loser
        // of
        // a race goes to the winner, as the claim of a thread without a lock does.
        ChannelTarget winner = locked != null
                ? router.replaceThreadTarget(DiscordChannelType.ID, routingChannel, threadKey, locked.target(), resolved.target())
                : router.claimThreadTarget(DiscordChannelType.ID, routingChannel, threadKey, resolved.target());
        if (winner == null || sameTarget(winner, resolved.target()) || !stillBound(resolved.integration(), winner)) {
            return resolved;
        }
        return new ResolvedTarget(winner, null, resolved.integration(), resolved.legacyBotToken(), resolved.legacySigningSecret());
    }

    static boolean sameTarget(ChannelTarget a, ChannelTarget b) {
        return a != null && b != null && a.getType() == b.getType() && Objects.equals(a.getTargetId(), b.getTargetId());
    }

    /**
     * Whether the integration still routes to {@code target}. A thread's lock keeps
     * the target it started with, so a target an admin removed from the binding
     * would otherwise keep answering in the threads that locked it.
     */
    static boolean stillBound(ChannelIntegrationConfiguration integration, ChannelTarget target) {
        if (integration == null || target == null || integration.getTargets() == null) {
            return false;
        }
        return integration.getTargets().stream()
                .anyMatch(current -> current != null && current.getType() == target.getType()
                        && Objects.equals(current.getTargetId(), target.getTargetId()));
    }

    /**
     * The same integration: the same application and channel. Not the display name,
     * which older data does not keep unique; a channel is held by one integration
     * of the type.
     */
    static boolean sameIntegration(ChannelIntegrationConfiguration a, ChannelIntegrationConfiguration b) {
        if (a == null || b == null || a.getPlatformConfig() == null || b.getPlatformConfig() == null) {
            return false;
        }
        String channel = a.getPlatformConfig().get(DiscordChannelType.KEY_CHANNEL_ID);
        String application = a.getPlatformConfig().get(DiscordChannelType.KEY_APPLICATION_ID);
        return channel != null && application != null && channel.equals(b.getPlatformConfig().get(DiscordChannelType.KEY_CHANNEL_ID))
                && application.equals(b.getPlatformConfig().get(DiscordChannelType.KEY_APPLICATION_ID));
    }

    /**
     * The same integration (see {@link #sameIntegration}) <em>and</em> the same
     * public key: the router is refreshed between triage, which admitted the
     * interaction because the binding held the key that verified it, and the
     * dispatch, and a binding that now carries another key does not verify it.
     */
    static boolean sameBinding(ChannelIntegrationConfiguration admitted, ChannelIntegrationConfiguration current) {
        if (!sameIntegration(admitted, current)) {
            return false;
        }
        String key = DiscordChannelType.publicKey(admitted.getPlatformConfig());
        return key != null && key.equals(DiscordChannelType.publicKey(current.getPlatformConfig()));
    }

    /**
     * A group discussion in the conversation's thread. The thread (with the
     * application) keys it: the first command starts it, a later one in the same
     * thread continues it. Every message goes through {@link #send}, so the thread,
     * permission and archive handling is the agent path's.
     */
    private void discussInThread(Reply reply, Interaction interaction, String conversationKey, String groupId, String message) {
        if (groups == null) {
            trySend(reply, GROUP_NOT_SUPPORTED);
            return;
        }
        if (reply.threadId() == null) {
            // No thread could be opened: keyed by the channel, every group command there
            // would share one discussion, and the next person's would be refused as theirs.
            // The notice names the missing permissions itself: the suffix is spent first.
            String suffix = reply.takeSuffix();
            trySend(reply, THREAD_UNAVAILABLE.equals(suffix)
                    ? GROUP_THREAD_UNAVAILABLE
                    : THREAD_LIMIT_REACHED.equals(suffix) ? GROUP_THREAD_LIMIT : GROUP_NEEDS_THREAD);
            return;
        }
        try {
            groups.run(interaction.applicationId() + "|" + conversationKey, groupId, DiscordUserIdentity.eddiUserId(interaction.userId()),
                    message, text -> trySend(reply, text));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void converseWithAgent(Reply reply, Interaction interaction, String conversationKey, String agentId, String message) {
        String userId = DiscordUserIdentity.eddiUserId(interaction.userId());
        // The intent names the bound channel too, so the HITL outcome finds the
        // integration that posts it (DiscordHitlResumeObserver).
        String intent = DiscordHitlResumeObserver.intent(interaction.applicationId(), interaction.routingChannelId(), conversationKey,
                agentId);
        String conversationId = null;
        try {
            ThreadConversation thread = threads.open(agentId, userId, intent);
            conversationId = thread.conversationId();
            try {
                deliver(reply, sendAndWait(thread.conversationId(), message), thread.conversationId(), agentId);
            } catch (IConversationService.ConversationEndedException e) {
                ThreadConversation fresh = threads.replaceEnded(agentId, userId, intent, thread.conversationId(),
                        threads.endReasonOf(thread.conversationId()));
                conversationId = fresh.conversationId();
                try {
                    deliver(reply, sendAndWait(fresh.conversationId(), message), fresh.conversationId(), agentId);
                } catch (IConversationService.ConversationEndedException again) {
                    // The fresh conversation ended too (an agent that ends on its first turn):
                    // an ordinary state, not an error.
                    send(reply, CONVERSATION_ENDED_TEXT);
                }
            }
        } catch (IConversationService.ConversationAwaitingApprovalException e) {
            // The admission check refused the turn before onSkipped: the same answer as a
            // skipped one, card included, so a card whose first post failed comes back.
            try {
                send(reply, AWAITING_NOTICE);
            } finally {
                postApprovalCard(reply, conversationId, agentId);
            }
        } catch (TimeoutException e) {
            send(reply, "⏳ That took longer than " + requestTimeoutSeconds
                    + " seconds, so I stopped waiting. The agent may still be working — ask again in a moment.");
        } catch (DiscordDeliveryException e) {
            LOGGER.warnf("[DISCORD] Could not deliver the answer for integration '%s': %s", sanitize(reply.integrationName()),
                    e.getMessage());
            if (!e.isCircuitOpen()) {
                trySend(reply, DELIVERY_FAILED_TEXT);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOGGER.errorf(e, "[DISCORD] Turn failed for integration '%s'", sanitize(reply.integrationName()));
            trySend(reply, ERROR_TEXT);
        }
    }

    private void deliver(Reply reply, SimpleConversationMemorySnapshot snapshot, String conversationId, String agentId)
            throws IConversationService.ConversationEndedException {
        if (snapshot == SKIPPED_ENDED) {
            throw new IConversationService.ConversationEndedException("Conversation has ended!");
        }
        if (snapshot == SKIPPED_STILL_AWAITING) {
            try {
                send(reply, AWAITING_NOTICE);
            } finally {
                // A card for this pause is posted once; a pause that has none yet (its
                // first card failed, or it is a new pause) gets one now — whether or not
                // the notice could be posted.
                postApprovalCard(reply, conversationId, agentId);
            }
            return;
        }
        if (snapshot == SKIPPED_NOT_ACTIVE) {
            send(reply, SlackHitlSupport.CONVERSATION_NOT_ACTIVE_NOTICE);
            return;
        }
        String response = SlackHitlSupport.extractSlackResponseText(snapshot);
        boolean paused = snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN;
        // A paused turn that produced no text is waiting, not "completed without
        // output": the placeholders are dropped and the approval notice stands alone.
        boolean placeholder = paused && response != null && SlackHitlSupport.producedNoText(response.strip());
        StringBuilder text = new StringBuilder(response == null || response.isBlank() || placeholder ? "" : response);
        if (text.isEmpty() && !paused) {
            // A blank answer would chunk to nothing and leave the deferred "thinking"
            // message.
            text.append(NO_OUTPUT_NOTICE);
        }
        if (paused) {
            text.append(text.isEmpty() ? "" : "\n\n").append(AWAITING_NOTICE);
        }
        try {
            send(reply, text.toString());
        } finally {
            // Independent of the answer's delivery: the pause stands either way, and the
            // card is the only way to decide it from Discord.
            if (paused) {
                postApprovalCard(reply, conversationId, agentId);
            }
        }
    }

    /**
     * The approval card of a paused conversation, into its thread (or channel).
     * Best effort: the pause stands whether or not the card can be posted.
     */
    private void postApprovalCard(Reply reply, String conversationId, String agentId) {
        if (hitl == null || conversationId == null) {
            return;
        }
        String target = reply.threadId() != null ? reply.threadId() : reply.accepted().interaction().channelId();
        try {
            hitl.notifyApprovers(reply.accepted().integration(), target, conversationId, agentId, hitl.loadBookmark(conversationId));
        } catch (RuntimeException e) {
            LOGGER.warnf("[DISCORD] Could not post the approval card for %s: %s", sanitize(conversationId), e.getMessage());
        }
    }

    private SimpleConversationMemorySnapshot sendAndWait(String conversationId, String message) throws Exception {
        var inputData = new InputData();
        inputData.setInput(message);
        inputData.setContext(Map.of("discord", new Context(Context.ContextType.string, "true")));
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
                });
        return future.get(requestTimeoutSeconds, TimeUnit.SECONDS);
    }

    private void trySend(Reply reply, String text) {
        try {
            send(reply, text);
        } catch (DiscordDeliveryException again) {
            LOGGER.debugf("[DISCORD] The notice could not be posted either: %s", again.getMessage());
        }
    }

    /**
     * Posts {@code text} where the reply belongs, chunked:
     * <ul>
     * <li>into the thread with the bot token, when there is one and the command ran
     * in the channel (the deferred message is the pointer by now);</li>
     * <li>for a command run inside a thread, or without a thread, as the edit of
     * the deferred message plus follow-ups while the interaction token lives, else
     * with the bot token into the thread or channel.</li>
     * </ul>
     */
    void send(Reply reply, String text) {
        // A group discussion posts from the group service's thread while the turn's
        // own thread may post a timeout notice: one reply at a time keeps the edit of
        // the deferred message and the follow-ups in order.
        synchronized (reply) {
            sendNow(reply, text);
        }
    }

    private void sendNow(Reply reply, String text) {
        List<String> chunks = DiscordMessageChunker.chunk(text + reply.takeSuffix());
        if (chunks.isEmpty()) {
            return;
        }
        boolean interactionRoute = reply.threadId() == null || reply.inThread();
        ChannelIntegrationConfiguration integration = reply.accepted().integration();
        int sent = 0;
        // The window is rechecked before every chunk: a delivery that started just
        // inside it, with rate-limited follow-ups, can outlast the token, and what is
        // left then goes out with the bot token instead of being lost.
        while (interactionRoute && !reply.botRoute() && sent < chunks.size() && withinFollowupWindow(reply)) {
            String chunk = chunks.get(sent);
            // An edit that threw may have been applied (a lost answer): what is said next
            // must
            // not edit the same message again and replace the answer with a notice.
            boolean first = !reply.originalUsed() && !reply.editUnconfirmed();
            DiscordResponse response;
            if (first) {
                reply.editStarted();
                response = api.editOriginal(integration, reply.ref(), chunk);
                reply.editAnswered();
            } else {
                response = api.followup(integration, reply.ref(), chunk, false);
            }
            if (!response.ok()) {
                if (interactionRouteGone(response) || first && response.errorCode() == UNKNOWN_MESSAGE) {
                    // Discord says the interaction webhook no longer exists: the bot route is a
                    // separate one and may still work, so the rest goes out there. The same holds
                    // for a first edit Discord answers with 10008 (unknown message): the deferral
                    // is not stored yet, and the answer must not wait for it. The choice is kept
                    // on the reply: a later edit of the deferral could land after this answer and
                    // put the messages out of order.
                    reply.useBotRoute();
                    break;
                }
                throw new DiscordDeliveryException("Discord refused the interaction reply (HTTP " + response.status() + ")");
            }
            if (first) {
                // Recorded at once: a follow-up that fails next must not let the error
                // notice overwrite the part of the answer already shown.
                reply.markOriginalUsed();
            }
            sent++;
        }
        if (sent >= chunks.size()) {
            return;
        }
        Interaction interaction = reply.accepted().interaction();
        String target = reply.threadId() != null ? reply.threadId() : interaction.channelId();
        for (String chunk : chunks.subList(sent, chunks.size())) {
            postToChannel(integration, target, interaction.routingChannelId(), chunk);
        }
    }

    /**
     * Discord's definitive answers that an interaction webhook is unusable: unknown
     * webhook (10015), unknown interaction (10062) or invalid webhook token
     * (50027).
     */
    private static final int UNKNOWN_MESSAGE = 10008;

    private static boolean interactionRouteGone(DiscordResponse response) {
        int code = response.errorCode();
        return code == 10015 || code == 10062 || code == 50027;
    }

    private boolean withinFollowupWindow(Reply reply) {
        return Duration.between(reply.accepted().receivedAt(), clock.instant()).compareTo(FOLLOWUP_WINDOW) < 0;
    }

    /**
     * Posts into a thread; an archived one is unarchived and retried, and when that
     * fails too the message goes to the parent channel with a link to the thread.
     */
    private void postToChannel(ChannelIntegrationConfiguration integration, String threadOrChannel, String parentChannel, String chunk) {
        DiscordResponse response = api.createMessage(integration, threadOrChannel, chunk);
        if (response.ok()) {
            return;
        }
        if (response.errorCode() == 50083 && !threadOrChannel.equals(parentChannel)) {
            try {
                DiscordResponse unarchived = api.unarchiveThread(integration, threadOrChannel);
                if (unarchived.ok()) {
                    try {
                        if (api.createMessage(integration, threadOrChannel, chunk).ok()) {
                            return;
                        }
                    } catch (DiscordDeliveryException e) {
                        if (!e.isNotApplied()) {
                            // The retry's outcome is unknown: Discord may have stored the message
                            // and lost the answer. Posting it to the parent as well could show it
                            // twice.
                            LOGGER.warnf("[DISCORD] Could not confirm the retried message in thread %s: %s", sanitize(threadOrChannel),
                                    e.getMessage());
                            return;
                        }
                        // A rate limit definitely refused it: nothing was posted, so the parent
                        // channel below still gets the answer.
                        LOGGER.debugf("[DISCORD] The retried message in thread %s was refused: %s", sanitize(threadOrChannel),
                                e.getMessage());
                    }
                }
            } catch (DiscordDeliveryException e) {
                // A 5xx or a network failure reopening the thread is a failed recovery, not
                // the end: the parent channel below still gets the answer.
                LOGGER.debugf("[DISCORD] Could not reopen thread %s to post into it: %s", sanitize(threadOrChannel), e.getMessage());
            }
        }
        if (!threadOrChannel.equals(parentChannel)) {
            // The link makes a full-length chunk too long for one message: every part.
            boolean posted = true;
            for (String part : DiscordMessageChunker.chunk("<#" + threadOrChannel + ">\n" + chunk)) {
                if (!api.createMessage(integration, parentChannel, part).ok()) {
                    posted = false;
                    break;
                }
            }
            if (posted) {
                return;
            }
        }
        throw new DiscordDeliveryException("Discord refused the message (HTTP " + response.status() + ", code " + response.errorCode() + ")");
    }

    /**
     * Where a turn's answers go. Mutable only in whether the deferred message was
     * already replaced and whether its suffix was shown; written under the reply's
     * lock by {@link #send}, because a group discussion posts from another thread.
     */
    static final class Reply {
        private volatile Accepted accepted;
        private final InteractionRef ref;
        private final String threadId;
        private final boolean inThread;
        private final String suffix;
        private volatile boolean originalUsed;
        private volatile boolean editUnconfirmed;
        private volatile boolean suffixShown;
        private volatile boolean botRoute;

        Reply(Accepted accepted, InteractionRef ref, String threadId, boolean inThread, String suffix) {
            this.accepted = accepted;
            this.ref = ref;
            this.threadId = threadId;
            this.inThread = inThread;
            this.suffix = suffix;
        }

        Accepted accepted() {
            return accepted;
        }

        /**
         * Delivers with {@code integration} (the binding as the router holds it now).
         */
        void useIntegration(ChannelIntegrationConfiguration integration) {
            Accepted now = accepted;
            if (integration != null && integration != now.integration()) {
                accepted = new Accepted(integration, now.interaction(), now.receivedAt());
            }
        }

        InteractionRef ref() {
            return ref;
        }

        String threadId() {
            return threadId;
        }

        boolean inThread() {
            return inThread;
        }

        /**
         * The suffix (the missing-thread-permissions note) once, on the first message
         * of the turn; a streamed group discussion does not repeat it on every post.
         */
        String takeSuffix() {
            if (suffixShown || suffix == null || suffix.isEmpty()) {
                return "";
            }
            suffixShown = true;
            return suffix;
        }

        boolean originalUsed() {
            return originalUsed;
        }

        /** The first edit was sent and no answer to it was seen. */
        boolean editUnconfirmed() {
            return editUnconfirmed;
        }

        void editStarted() {
            editUnconfirmed = true;
        }

        void editAnswered() {
            editUnconfirmed = false;
        }

        void markOriginalUsed() {
            originalUsed = true;
        }

        boolean botRoute() {
            return botRoute;
        }

        void useBotRoute() {
            botRoute = true;
        }

        String integrationName() {
            return accepted.integration().getName();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }
}
