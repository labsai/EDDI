/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Posts the outcome of a resumed Teams conversation into the chat or channel
 * thread it belongs to: {@link ChatHitlNotices#decisionSummary} and, after an
 * approval that continued, the agent's answer.
 * <p>
 * The conversation is found from its mapping
 * ({@code channel:teams:<appId>:<conversationId>:<agentId>}), and only when it
 * is owned by a {@code teams:} user: the intent is a general-purpose string an
 * editor could write for an agent of their own, but only the Teams adapter
 * creates conversations for {@code teams:} users. Where to send comes from the
 * stored {@link TeamsConversationReference}, never from the intent, and the
 * conversation has to pass what an inbound activity passes now
 * ({@link TeamsActivityHandler#owningIntegration},
 * {@link TeamsActivityHandler#stillAccepts}): an integration that declares the
 * app, accepts the tenant and holds the app's own connection. The connector
 * then applies its own checks to the {@code serviceUrl}, as for every send. The
 * agent's answer is added only while that integration still has the agent as a
 * target; otherwise the outcome is posted alone.
 * <p>
 * <b>Known limit.</b> A resumed turn that reaches another gate fires a pause,
 * not this event, and a pause of a turn the user just sent is announced by that
 * turn, so nothing here can tell the two apart: the second wait is not
 * announced in Teams.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsHitlResumeObserver {

    private static final Logger LOGGER = Logger.getLogger(TeamsHitlResumeObserver.class);

    static final String INTENT_PREFIX = "channel:teams:";
    private static final int MAX_DECIDER_LENGTH = 120;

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

    /** Where a Teams conversation lives, and its agent. */
    record Route(String appId, String conversationId, String agentId) {
    }

    /** The intent of a Teams conversation. */
    static String intent(String appId, String conversationId, String agentId) {
        return INTENT_PREFIX + appId + ":" + conversationId + ":" + agentId;
    }

    /**
     * Parses {@link #intent}. A Teams conversation id contains colons, an app id
     * and an agent id do not, so it is what lies between the first and the last
     * one.
     */
    static Route parseIntent(String intent) {
        if (intent == null || !intent.startsWith(INTENT_PREFIX)) {
            return null;
        }
        String rest = intent.substring(INTENT_PREFIX.length());
        int first = rest.indexOf(':');
        int last = rest.lastIndexOf(':');
        if (first < 0 || last <= first + 1 || last == rest.length() - 1 || !TeamsChannelType.isGuid(rest.substring(0, first))) {
            return null;
        }
        return new Route(rest.substring(0, first), rest.substring(first + 1, last), rest.substring(last + 1));
    }

    public void onResumeCompleted(@ObservesAsync HitlResumeCompletedEvent event) {
        try {
            if (event.org() == null) {
                deliver(event);
            } else {
                // the engine does not bind this thread: run under the org that fired the event
                event.org().call(() -> {
                    deliver(event);
                    return null;
                });
            }
        } catch (Exception e) {
            LOGGER.warnf("[TEAMS] Could not deliver the HITL outcome of %s: %s", sanitize(event.conversationId()), sanitize(e.getMessage()));
        }
    }

    void deliver(HitlResumeCompletedEvent event) throws Exception {
        UserConversation mapping = userConversationStore.readUserConversationByConversationId(event.conversationId());
        Route route = mapping == null ? null : parseIntent(mapping.getIntent());
        if (route == null) {
            return;
        }
        String ownerTenant = TeamsUserIdentity.tenantOf(mapping.getUserId());
        if (ownerTenant == null) {
            LOGGER.warnf("[TEAMS] Conversation %s has a Teams-shaped intent but is not owned by a Teams user — not posting to it",
                    sanitize(event.conversationId()));
            return;
        }
        TeamsConversationReference reference = references.find(route.appId(), route.conversationId()).orElse(null);
        if (reference == null) {
            LOGGER.infof("[TEAMS] The bot is no longer in the Teams conversation of %s, so its approval outcome is not posted",
                    sanitize(event.conversationId()));
            return;
        }
        var integration = handler.owningIntegration(route.appId(), TeamsActivityHandler.baseConversationId(route.conversationId())).orElse(null);
        // The tenants of the user and of the last activity seen there can differ (a
        // chat
        // with a guest); both have to be accepted now, as they were when they wrote.
        if (integration == null || !handler.stillAccepts(integration, null, route.appId(), ownerTenant)
                || !TeamsChannelType.acceptedTenants(integration.getPlatformConfig()).contains(reference.tenantId())) {
            LOGGER.warnf("[TEAMS] No integration serves app %s for the tenant of conversation %s any more, or its connection could not be "
                    + "proven — its approval outcome is not posted", sanitize(route.appId()), sanitize(event.conversationId()));
            return;
        }
        boolean failed = event.snapshot() != null && event.snapshot().getConversationState() == ConversationState.ERROR;
        var text = new StringBuilder(
                ChatHitlNotices.decisionSummary(event.verdict(), event.decidedBy(), failed, TeamsHitlResumeObserver::decider));
        // A message that carries the agent's answer is labelled like any other answer.
        // No feedback buttons: which step this answer is, is not bound to the message.
        boolean aiLabel = false;
        if (event.verdict() == HitlVerdict.APPROVED && !failed) {
            String continuation = SlackHitlSupport.extractSlackResponseText(event.snapshot());
            if (!ChannelTargetRouter.targetsAgent(integration, route.agentId())) {
                LOGGER.infof("[TEAMS] The agent of conversation %s is no longer a target of integration '%s' — its answer is not posted",
                        sanitize(event.conversationId()), sanitize(integration.getName()));
            } else if (!continuation.isBlank() && !SlackHitlSupport.producedNoText(continuation)) {
                text.append("\n\n").append(continuation);
                aiLabel = TeamsChannelType.aiLabel(integration.getPlatformConfig());
            }
        }
        connector.sendText(integration, reference.serviceUrl(), reference.conversationId(), null, text.toString(), aiLabel, false);
    }

    /**
     * The decider's id as plain text: Teams renders the message as Markdown with
     * HTML, and the id comes from another system, so everything but the characters
     * of an id, a name or a mail address is left out.
     */
    static String decider(String decidedBy) {
        String plain = decidedBy.replaceAll("[^\\p{L}\\p{M}\\p{N} ._:@+'-]", " ").replaceAll(" {2,}", " ").trim();
        return plain.length() <= MAX_DECIDER_LENGTH ? plain : plain.substring(0, MAX_DECIDER_LENGTH);
    }
}
