/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.AgentNotReadyException;
import ai.labs.eddi.engine.api.IConversationService.ConversationAwaitingApprovalException;
import ai.labs.eddi.engine.api.IConversationService.ConversationEndedException;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Starts the work an external event asks for: an agent turn or a group
 * discussion, on behalf of an integration that acts as its own synthetic
 * principal. Shared by the integrations that turn events into work.
 * <p>
 * It answers with a typed {@link Outcome}, not an HTTP status, and it does not
 * log refusals: the caller knows what a refusal means for its sender, and logs
 * it in its own words with {@link Outcome#cause()}.
 * <p>
 * <b>What runs on the caller's thread.</b> The two quota-consuming steps,
 * {@link IConversationService#startConversation} and
 * {@link IConversationService#say}, happen before the outcome is returned, so
 * that a quota refusal can still be told to whoever sent the event. Neither
 * holds the caller for the agent's work: the turn runs asynchronously, and a
 * group discussion runs on the group service's own threads. The one piece of
 * agent work that runs inline is a new conversation's
 * {@code CONVERSATION_START} turn.
 */
@ApplicationScoped
public class EventDispatcher {

    private static final Logger LOGGER = Logger.getLogger(EventDispatcher.class);

    /** Context key under which the event map reaches the conversation. */
    public static final String EVENT_CONTEXT_KEY = "event";

    private final IConversationService conversationService;
    private final IGroupConversationService groupConversationService;
    private final IUserConversationStore userConversationStore;
    private final ITemplatingEngine templatingEngine;

    @Inject
    public EventDispatcher(IConversationService conversationService,
            IGroupConversationService groupConversationService,
            IUserConversationStore userConversationStore,
            ITemplatingEngine templatingEngine) {
        this.conversationService = conversationService;
        this.groupConversationService = groupConversationService;
        this.userConversationStore = userConversationStore;
        this.templatingEngine = templatingEngine;
    }

    /** How a refusal should be treated by a caller that may try again. */
    public enum Category {
        /** The same request may well succeed later. */
        TEMPORARY,
        /** The same request will be refused again until something is changed. */
        PERMANENT,
        /** A failure nobody anticipated. */
        UNEXPECTED
    }

    /** Why nothing was started. */
    public enum Refusal {
        /** The target agent is not deployed. */
        AGENT_NOT_DEPLOYED(Category.TEMPORARY),
        /** The correlated conversation is awaiting human approval. */
        AWAITING_APPROVAL(Category.TEMPORARY),
        /** The tenant is over quota. */
        QUOTA_EXCEEDED(Category.TEMPORARY),
        /** The node is shutting down or has no capacity for more work. */
        CAPACITY(Category.TEMPORARY),
        /** The target does not exist or cannot run. */
        TARGET_UNAVAILABLE(Category.PERMANENT),
        /** The rendered input is over the input limit. */
        INPUT_TOO_LARGE(Category.PERMANENT),
        /** Processing is restricted for the principal. */
        PROCESSING_RESTRICTED(Category.PERMANENT),
        /** Anything else. */
        UNEXPECTED(Category.UNEXPECTED);

        private final Category category;

        Refusal(Category category) {
            this.category = category;
        }

        public Category category() {
            return category;
        }
    }

    /**
     * What became of a request to start work: either accepted, with the id of the
     * conversation or group conversation, or refused.
     *
     * @param conversationId
     *            the agent conversation the turn went to, if any; on a refusal the
     *            one that was created for the turn and ended again, because its
     *            start may already have cost something
     * @param groupConversationId
     *            the group discussion that was started, if any
     * @param refusal
     *            why nothing was started; null when accepted
     * @param cause
     *            the exception behind the refusal; null when accepted
     */
    public record Outcome(String conversationId, String groupConversationId, Refusal refusal, Exception cause) {

        public boolean accepted() {
            return refusal == null;
        }
    }

    /**
     * The integration work is started for.
     *
     * @param kind
     *            short lower-case name of the integration type, such as
     *            {@code webhook}; names it in logs and end reasons
     * @param contextKey
     *            key of the context entry that names the integration
     * @param integrationId
     *            value of that context entry
     * @param turnOrigin
     *            the origin taint ({@link TurnOrigin}) of the turns started, or
     *            {@code null} for none
     */
    public record Origin(String kind, String contextKey, String integrationId, String turnOrigin) {

        /** An integration whose turns carry no origin taint. */
        public Origin(String kind, String contextKey, String integrationId) {
            this(kind, contextKey, integrationId, null);
        }
    }

    /**
     * How an accepted agent turn ended. Called on the thread that completes the
     * turn, possibly before {@link #startAgentTurn} returns. The snapshot may be
     * null.
     */
    public interface TurnCallback {

        /** The turn ran and was stored. */
        void onCompleted(String conversationId, SimpleConversationMemorySnapshot snapshot);

        /**
         * The turn ran but its write failed; see {@code TurnNotStored.reasonOf} on the
         * snapshot's error.
         */
        void onNotStored(String conversationId, SimpleConversationMemorySnapshot snapshot);

        /** The turn was not run: the conversation was not ready. */
        void onSkipped(String conversationId, SimpleConversationMemorySnapshot snapshot);
    }

    /**
     * One agent turn.
     *
     * @param agentId
     *            the target agent
     * @param userId
     *            the integration's synthetic principal
     * @param input
     *            the turn's input text
     * @param event
     *            the event, passed as the {@value #EVENT_CONTEXT_KEY} context
     *            object
     * @param origin
     *            the integration
     * @param correlationIntent
     *            mapping key under which turns share one conversation, or null to
     *            start a new conversation
     * @param callback
     *            told how an accepted turn ended
     */
    public record AgentTurn(String agentId, String userId, String input, Map<String, Object> event, Origin origin, String correlationIntent,
            TurnCallback callback) {
    }

    /** Starts an agent turn. Never throws for a failure to start it. */
    public Outcome startAgentTurn(AgentTurn turn) {
        var orphaned = new AtomicReference<String>();
        try {
            return new Outcome(runAgentTurn(turn, orphaned), null, null, null);
        } catch (Exception e) {
            return new Outcome(orphaned.get(), null, classify(e), e);
        }
    }

    /**
     * Starts a group discussion. A group discussion takes a question, not a context
     * map: the question is all its members see of the event.
     */
    public Outcome startGroupDiscussion(String groupId, String question, String userId) {
        return startGroupDiscussion(groupId, question, userId, null);
    }

    /**
     * As {@link #startGroupDiscussion(String, String, String)}, with the origin
     * taint ({@link TurnOrigin}) the discussion and its members carry.
     */
    public Outcome startGroupDiscussion(String groupId, String question, String userId, String turnOrigin) {
        try {
            var groupConversation = TurnOrigin.callWith(turnOrigin,
                    () -> groupConversationService.startAndDiscussAsync(groupId, question, userId, null));
            return new Outcome(null, groupConversation.getId(), null, null);
        } catch (Exception e) {
            return new Outcome(null, null, classify(e), e);
        }
    }

    /** The refusal an exception thrown while starting work stands for. */
    public static Refusal classify(Exception e) {
        if (e instanceof AgentNotReadyException) {
            return Refusal.AGENT_NOT_DEPLOYED;
        }
        if (e instanceof ConversationAwaitingApprovalException) {
            return Refusal.AWAITING_APPROVAL;
        }
        if (e instanceof IResourceStore.ResourceNotFoundException || e instanceof GroupDiscussionException) {
            return Refusal.TARGET_UNAVAILABLE;
        }
        // Order matters: QuotaAccountingUnavailableException is a
        // RejectedExecutionException, not a QuotaExceededException.
        if (e instanceof QuotaExceededException) {
            return Refusal.QUOTA_EXCEEDED;
        }
        if (e instanceof RejectedExecutionException) {
            return Refusal.CAPACITY;
        }
        if (e instanceof ProcessingRestrictedException) {
            return Refusal.PROCESSING_RESTRICTED;
        }
        if (e instanceof IConversationService.InputTooLargeException) {
            return Refusal.INPUT_TOO_LARGE;
        }
        return Refusal.UNEXPECTED;
    }

    /**
     * The turn's input text: the author's template rendered with the event as its
     * only data, or {@code fallback}. The template is author configuration; the
     * event is never compiled — Qute substitutes values, it does not re-evaluate
     * them.
     *
     * @param onFailure
     *            told when the template could not be rendered, so that the caller
     *            can log it
     */
    public String renderInput(String inputTemplate, Map<String, Object> event, String fallback, Consumer<Exception> onFailure) {
        if (inputTemplate == null) {
            return fallback;
        }
        try {
            String rendered = templatingEngine.processTemplate(inputTemplate, Map.of(EVENT_CONTEXT_KEY, event),
                    ITemplatingEngine.TemplateMode.TEXT);
            return rendered == null || rendered.isBlank() ? fallback : rendered;
        } catch (Exception e) {
            onFailure.accept(e);
            return fallback;
        }
    }

    /**
     * @param orphaned
     *            receives the conversation a refused turn leaves behind
     */
    private String runAgentTurn(AgentTurn turn, AtomicReference<String> orphaned) throws Exception {
        String intent = turn.correlationIntent();
        if (intent == null) {
            String conversationId = startConversation(turn);
            try {
                say(conversationId, turn);
            } catch (Exception refused) {
                // The turn was refused (429 on the API-call quota, 503, ...) after the
                // conversation was created, and the sender will retry with a new one:
                // end this one rather than leave one orphan per retry. (A correlated
                // conversation below is kept - the retry reuses it.)
                orphaned.set(conversationId);
                endQuietly(conversationId, "system:" + turn.origin().kind() + "-turn-refused", turn.origin());
                throw refused;
            }
            return conversationId;
        }
        String conversationId = correlatedConversation(turn, intent);
        try {
            say(conversationId, turn);
        } catch (ConversationEndedException | IConversationService.ConversationNotFoundException ended) {
            // Ended between the state check and the turn: replace it once.
            userConversationStore.deleteUserConversationIfMatches(intent, turn.userId(), conversationId);
            conversationId = correlatedConversation(turn, intent);
            say(conversationId, turn);
        }
        return conversationId;
    }

    /**
     * The conversation of this correlation key: the mapped one while it can still
     * take turns, else a new one recorded in its place. Mirrors the Slack thread
     * mapping, including its create race: the stored mapping wins and the loser's
     * conversation is ended.
     */
    private String correlatedConversation(AgentTurn turn, String intent) throws Exception {
        String userId = turn.userId();
        UserConversation existing = userConversationStore.readUserConversation(intent, userId);
        if (existing != null && existing.getConversationId() != null) {
            if (isLive(existing.getConversationId())) {
                return existing.getConversationId();
            }
            userConversationStore.deleteUserConversationIfMatches(intent, userId, existing.getConversationId());
        }
        String conversationId = startConversation(turn);
        try {
            userConversationStore.createUserConversation(
                    new UserConversation(intent, userId, Deployment.Environment.production, turn.agentId(), conversationId));
        } catch (IResourceStore.ResourceAlreadyExistsException race) {
            UserConversation winner = userConversationStore.readUserConversation(intent, userId);
            if (winner != null && winner.getConversationId() != null) {
                endQuietly(conversationId, "system:lost-create-race", turn.origin());
                return winner.getConversationId();
            }
        }
        return conversationId;
    }

    private boolean isLive(String conversationId) {
        try {
            return conversationService.getConversationState(conversationId) != ConversationState.ENDED;
        } catch (IConversationService.ConversationNotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            // A store hiccup must not cost the key its conversation.
            return true;
        }
    }

    private void endQuietly(String conversationId, String reason, Origin origin) {
        try {
            conversationService.endConversation(conversationId, reason);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not end orphaned %s conversation %s", origin.kind(), sanitize(conversationId));
        }
    }

    private String startConversation(AgentTurn turn) throws Exception {
        Origin origin = turn.origin();
        Map<String, Context> context = TurnOrigin.withOrigin(
                Map.of(origin.contextKey(), new Context(Context.ContextType.string, origin.integrationId())), origin.turnOrigin());
        return conversationService.startConversation(Deployment.Environment.production, turn.agentId(), turn.userId(), context)
                .conversationId();
    }

    private void say(String conversationId, AgentTurn turn) throws Exception {
        Origin origin = turn.origin();
        Map<String, Context> context = new LinkedHashMap<>();
        context.put(EVENT_CONTEXT_KEY, new Context(Context.ContextType.object, turn.event()));
        context.put(origin.contextKey(), new Context(Context.ContextType.string, origin.integrationId()));
        var inputData = new InputData(turn.input(), TurnOrigin.withOrigin(context, origin.turnOrigin()));
        TurnCallback callback = turn.callback();
        conversationService.say(conversationId, false, true, Collections.emptyList(), inputData, false,
                new IConversationService.ConversationResponseHandler() {
                    @Override
                    public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                        if (snapshot != null && TurnNotStored.isNotStored(snapshot.getError())) {
                            // A turn whose write failed is completed with an ERROR snapshot.
                            callback.onNotStored(conversationId, snapshot);
                            return;
                        }
                        callback.onCompleted(conversationId, snapshot);
                    }

                    @Override
                    public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                        callback.onSkipped(conversationId, snapshot);
                    }
                });
    }
}
