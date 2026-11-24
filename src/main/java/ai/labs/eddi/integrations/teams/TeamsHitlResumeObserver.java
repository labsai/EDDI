/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Locale;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Posts the outcome of a resumed Teams conversation into the Teams conversation
 * it belongs to: the decision summary ({@link ChatHitlNotices#decisionSummary})
 * and, after an approval, the agent's continuation.
 * <p>
 * The conversation is found from its thread mapping
 * ({@code channel:teams:<appId>:<conversationId>:<agentId>}), and only when it
 * is owned by a {@code teams:} user: the intent is a general-purpose string an
 * editor could write for an agent of their own, but only the Teams adapter
 * creates conversations for {@code teams:} users. The message goes to the
 * {@code serviceUrl} last seen for that conversation, with the credential of
 * the integration that serves it.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class TeamsHitlResumeObserver {

    private static final Logger LOGGER = Logger.getLogger(TeamsHitlResumeObserver.class);

    static final String INTENT_PREFIX = "channel:teams:";
    private static final int APP_ID_LENGTH = 36;

    private final IUserConversationStore userConversationStore;
    private final ITeamsConversationReferenceStore references;
    private final TeamsActivityHandler handler;
    private final TeamsConnectorClient connector;

    @Inject
    public TeamsHitlResumeObserver(IUserConversationStore userConversationStore, ITeamsConversationReferenceStore references,
            TeamsActivityHandler handler, TeamsConnectorClient connector) {
        this.userConversationStore = userConversationStore;
        this.references = references;
        this.handler = handler;
        this.connector = connector;
    }

    /** The app id and Teams conversation id of a Teams thread intent. */
    record Route(String appId, String conversationId) {
    }

    /**
     * Parses {@code channel:teams:<appId>:<conversationId>:<agentId>}. The app id
     * is a GUID of fixed length; the conversation id may itself contain colons, so
     * the agent id is what follows the last one.
     */
    static Route parseIntent(String intent) {
        if (intent == null || !intent.startsWith(INTENT_PREFIX)) {
            return null;
        }
        String rest = intent.substring(INTENT_PREFIX.length());
        if (rest.length() <= APP_ID_LENGTH + 1 || rest.charAt(APP_ID_LENGTH) != ':') {
            return null;
        }
        String appId = rest.substring(0, APP_ID_LENGTH);
        String afterApp = rest.substring(APP_ID_LENGTH + 1);
        int lastColon = afterApp.lastIndexOf(':');
        if (!TeamsChannelType.isGuid(appId) || lastColon <= 0) {
            return null;
        }
        return new Route(appId.toLowerCase(Locale.ROOT), afterApp.substring(0, lastColon));
    }

    public void onResumeCompleted(@ObservesAsync HitlResumeCompletedEvent event) {
        try {
            deliver(event);
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not deliver the HITL outcome of %s: %s", sanitize(event.conversationId()), e.getMessage());
        }
    }

    void deliver(HitlResumeCompletedEvent event) throws Exception {
        UserConversation mapping = userConversationStore.readUserConversationByConversationId(event.conversationId());
        Route route = mapping == null ? null : parseIntent(mapping.getIntent());
        if (route == null) {
            return;
        }
        if (!TeamsUserIdentity.isTeamsPrincipal(mapping.getUserId())) {
            LOGGER.warnf("[TEAMS] Conversation %s has a Teams-shaped intent but is not owned by a Teams user — not posting its outcome",
                    sanitize(event.conversationId()));
            return;
        }
        var reference = references.find(route.appId(), route.conversationId());
        if (reference.isEmpty()) {
            LOGGER.debugf("[TEAMS] No conversation reference for %s — cannot post the HITL outcome", sanitize(route.conversationId()));
            return;
        }
        String base = baseOf(route.conversationId());
        ChannelIntegrationConfiguration integration = handler.owningIntegration(route.appId(), base).orElse(null);
        if (integration == null) {
            LOGGER.debugf("[TEAMS] No integration serves app %s any more — HITL outcome not posted", sanitize(route.appId()));
            return;
        }
        boolean failed = event.snapshot() != null && event.snapshot().getConversationState() == ConversationState.ERROR;
        StringBuilder text = new StringBuilder(
                ChatHitlNotices.decisionSummary(event.verdict(), event.decidedBy(), failed, TeamsHitlResumeObserver::deciderName));
        if (event.verdict() == HitlVerdict.APPROVED && !failed) {
            String continuation = SlackHitlSupport.extractSlackResponseText(event.snapshot());
            if (continuation != null && !continuation.startsWith("_")) {
                text.append("\n\n").append(continuation);
            }
        }
        connector.sendText(integration, reference.get().serviceUrl(), route.conversationId(), null, text.toString());
    }

    /** A Teams approver is shown generically: the id carries no display name. */
    static String deciderName(String decidedBy) {
        return decidedBy != null && decidedBy.startsWith(TeamsUserIdentity.PREFIX) ? "an approver" : TeamsMarkdown.escape(decidedBy);
    }

    private static String baseOf(String conversationId) {
        int semicolon = conversationId.indexOf(';');
        return semicolon < 0 ? conversationId : conversationId.substring(0, semicolon);
    }
}
