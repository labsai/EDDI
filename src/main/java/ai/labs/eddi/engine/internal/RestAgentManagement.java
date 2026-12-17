/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.triggermanagement.IRestAgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService.ConversationNotFoundException;
import ai.labs.eddi.engine.api.IConversationService.InputTooLargeException;
import ai.labs.eddi.engine.api.IRestAgentEngine;
import ai.labs.eddi.engine.api.IRestAgentManagement;
import ai.labs.eddi.engine.exception.InputTooLargeExceptionMapper;
import ai.labs.eddi.engine.model.*;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.security.UnauthorizedException;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.UUID;

import static ai.labs.eddi.engine.model.Deployment.Environment.production;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

@ApplicationScoped
@OrgBound
public class RestAgentManagement implements IRestAgentManagement {
    public static final String KEY_LANG = "lang";
    /**
     * Seconds a client should wait before retrying when no agent version is ready.
     */
    static final int NOT_READY_RETRY_AFTER_SECONDS = 5;
    static final String NOT_READY_MESSAGE = "No agent version is ready for interaction yet; retry shortly";
    private final IRestAgentEngine restAgentEngine;
    private final IUserConversationStore userConversationStore;
    private final IRestAgentTriggerStore restAgentManagementStore;
    private final boolean checkForUserAuthentication;
    private final SecurityIdentity identity;
    /**
     * Binds the {@code {userId}} path segment to the caller; see
     * {@link #requireUserAccess}.
     */
    private final OwnershipValidator ownershipValidator;

    private static final Logger log = Logger.getLogger(RestAgentManagement.class);

    @Inject
    public RestAgentManagement(IRestAgentEngine restAgentEngine, IUserConversationStore userConversationStore,
            IRestAgentTriggerStore restAgentManagementStore,
            @ConfigProperty(name = "quarkus.oidc.tenant-enabled") boolean checkForUserAuthentication, SecurityIdentity identity,
            OwnershipValidator ownershipValidator) {
        this.restAgentEngine = restAgentEngine;
        this.userConversationStore = userConversationStore;
        this.restAgentManagementStore = restAgentManagementStore;
        this.checkForUserAuthentication = checkForUserAuthentication;
        this.identity = identity;
        this.ownershipValidator = ownershipValidator;
    }

    @Override
    public void loadConversationMemory(String intent, String userId, String language, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                       List<String> returningFields, AsyncResponse asyncResponse) {

        try {
            requireUserAccess(userId);
            // initUserConversation authorizes the caller before it creates, deletes or
            // replaces anything, so an UnauthorizedException here means nothing changed.
            var userConversationResult = initUserConversation(intent, userId, language);
            var userConversation = userConversationResult.getUserConversation();

            var memorySnapshot = restAgentEngine.readConversation(userConversation.getConversationId(), returnDetailed, returnCurrentStepOnly,
                    returningFields);

            // Re-render only when the caller ASKED for a language that differs from
            // the stored one. A load without ?language= used to compare the stored
            // value against null, so any conversation that had ever carried a lang
            // property re-ran its last step on every load — another model call,
            // and its cost, each time the widget opened.
            Property languageProperty = extractLanguageProperty(memorySnapshot);
            if (!userConversationResult.isNewlyCreatedConversation() && !isNullOrEmpty(language)
                    && (languageProperty != null && languageProperty.getValueString() != null
                            && !languageProperty.getValueString().equals(language))) {
                restAgentEngine.rerunLastConversationStep(userConversation.getConversationId(), language, returnDetailed, returnCurrentStepOnly,
                        returningFields, asyncResponse);
            } else {
                asyncResponse.resume(memorySnapshot);
            }
        } catch (CannotCreateConversationException e) {
            throw new InternalServerErrorException(logAndBuildOpaqueMessage("Failed to load conversation memory", e));
        }
    }

    private static Property extractLanguageProperty(SimpleConversationMemorySnapshot memorySnapshot) {
        var conversationProperties = memorySnapshot.getConversationProperties();
        return conversationProperties != null ? conversationProperties.get("lang") : null;
    }

    @Override
    public void sayWithinContext(String intent, String userId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields,
                                 InputData inputData, AsyncResponse response) {
        try {
            requireUserAccess(userId);
            // Authorized inside initUserConversation, before any side effect.
            var userConversation = initUserConversation(intent, userId, extractLanguage(inputData)).getUserConversation();

            restAgentEngine.sayWithinContext(userConversation.getConversationId(), returnDetailed, returnCurrentStepOnly, returningFields, inputData,
                    response);

        } catch (UnauthorizedException | ForbiddenException e) {
            // Hand the exception to the JAX-RS exception mappers, exactly as a throw from
            // loadConversationMemory is: Quarkus answers 401 with its authentication
            // challenge, or 403 for a userId that is not the caller's. The generic
            // branch below would turn either into an opaque 500.
            response.resume(e);
        } catch (AgentNotReadyForManagedConversationException e) {
            // Not a server fault: no agent version is deployed yet (startup, rolling
            // deploy). Keep the 503 and its Retry-After rather than the opaque 500 below.
            response.resume(e.getResponse());
        } catch (InputTooLargeException e) {
            // The engine's admission check refused the turn's context before it ran (too
            // large): the same 413 body a direct POST /agents/{conversationId} gets, not
            // the opaque 500 and ERROR log the generic branch below would make of it.
            response.resume(InputTooLargeExceptionMapper.responseOf(e));
        } catch (BadRequestException e) {
            // A refusal the engine authored for the client (INVALID_CONTEXT: an untyped
            // entry, the legacy inputFiles key): pass its JSON body on unchanged.
            response.resume(e.getResponse());
        } catch (Exception e) {
            int status = e instanceof WebApplicationException webApplicationException
                    ? webApplicationException.getResponse().getStatus()
                    : Response.Status.INTERNAL_SERVER_ERROR.getStatusCode();

            // A 4xx message is authored for the client (e.g. the HITL 409 tells the
            // caller how to resolve the pause) and stays. Anything else is a server
            // fault whose message describes the deployment, so it is replaced.
            String entity = status < 400 || status >= 500
                    ? logAndBuildOpaqueMessage("Failed to process input", e)
                    : e.getLocalizedMessage();

            response.resume(Response.status(status).type(MediaType.TEXT_PLAIN).entity(entity).build());
        }
    }

    /**
     * Logs the failure detail at ERROR under a fresh correlation id and returns the
     * only thing safe to hand back to the caller: a fixed message plus that id.
     * <p>
     * The exception here can originate deep in the store layer (sneaky-thrown
     * {@code ResourceStoreException}s reach this catch), and those messages name
     * collections, hosts, and replica-set members. Echoing them turns any failing
     * request into deployment reconnaissance.
     */
    private static String logAndBuildOpaqueMessage(String context, Exception e) {
        String correlationId = UUID.randomUUID().toString();
        log.errorf(e, "%s [correlationId=%s]: %s", context, correlationId, e.getLocalizedMessage());
        return "Internal server error (correlationId: " + correlationId + ")";
    }

    /**
     * Resolves the caller's managed conversation, creating it when none exists and
     * replacing it when it has ended — and authorizes the caller before each of
     * those side effects, never after.
     * <p>
     * The authorization check depends on the environment of the conversation the
     * request acts on. A conversation that is about to be created (or to replace an
     * ended one) does not exist yet, so its environment is decided up front: the
     * agent deployment is picked from the intent's trigger first, the caller is
     * authorized against that deployment's environment, and only then is the
     * conversation started with <em>that same</em> deployment. The ended
     * conversation's own environment is not consulted — it is not what the request
     * goes on to talk to. A live existing conversation is authorized against its
     * stored environment. Only reads (the user conversation, the engine's
     * conversation state, the trigger) happen before the check, so an
     * {@link UnauthorizedException} from here means nothing was created, deleted or
     * replaced.
     */
    private UserConversationResult initUserConversation(String intent, String userId, String language) throws CannotCreateConversationException {

        UserConversation userConversation;
        boolean newlyCreatedConversation = false;

        userConversation = getUserConversation(intent, userId);
        if (userConversation == null) {
            AgentDeployment agentDeployment = selectAgentDeployment(intent);
            checkUserAuthIfApplicable(agentDeployment.getEnvironment());
            var created = createNewConversation(intent, userId, language, agentDeployment);
            userConversation = created.getUserConversation();
            newlyCreatedConversation = created.isNewlyCreatedConversation();
        }

        if (isConversationEnded(userConversation)) {
            AgentDeployment agentDeployment = selectAgentDeployment(intent);
            checkUserAuthIfApplicable(agentDeployment.getEnvironment());
            // Conditioned on the ended id: a concurrent request that replaced it
            // already must keep its fresh mapping, and this one then adopts it.
            deleteUserConversationIfMatches(intent, userId, userConversation.getConversationId());
            var created = createNewConversation(intent, userId, language, agentDeployment);
            userConversation = created.getUserConversation();
            newlyCreatedConversation = created.isNewlyCreatedConversation();
        }

        // The conversation the request acts on. For a live existing conversation this
        // is
        // the only check, and nothing has been mutated yet; for one this request
        // created
        // it repeats the check above; for one a concurrent request created it checks an
        // environment this request did not pick.
        checkUserAuthIfApplicable(userConversation);
        return new UserConversationResult(newlyCreatedConversation, userConversation);
    }

    @Override
    public Response endCurrentConversation(String intent, String userId) {
        requireUserAccess(userId);
        try {
            var userConversation = userConversationStore.readUserConversation(intent, userId);
            if (userConversation != null) {
                checkUserAuthIfApplicable(userConversation);
                restAgentEngine.endConversation(userConversation.getConversationId());
            }
            return Response.ok().build();
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Boolean isUndoAvailable(String intent, String userId) {
        requireUserAccess(userId);
        var userConversation = getUserConversation(intent, userId);
        if (userConversation != null) {
            checkUserAuthIfApplicable(userConversation);
            return restAgentEngine.isUndoAvailable(userConversation.getConversationId());
        } else {
            return false;
        }
    }

    @Override
    public Response undo(String intent, String userId) {
        requireUserAccess(userId);
        var userConversation = getUserConversation(intent, userId);
        if (userConversation != null) {
            checkUserAuthIfApplicable(userConversation);
            return restAgentEngine.undo(userConversation.getConversationId());
        } else {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
    }

    @Override
    public Boolean isRedoAvailable(String intent, String userId) {
        requireUserAccess(userId);
        var userConversation = getUserConversation(intent, userId);
        if (userConversation != null) {
            checkUserAuthIfApplicable(userConversation);
            return restAgentEngine.isRedoAvailable(userConversation.getConversationId());
        } else {
            return false;
        }
    }

    @Override
    public Response redo(String intent, String userId) {
        requireUserAccess(userId);
        var userConversation = getUserConversation(intent, userId);
        if (userConversation != null) {
            checkUserAuthIfApplicable(userConversation);
            return restAgentEngine.redo(userConversation.getConversationId());
        } else {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
    }

    private static String extractLanguage(InputData inputData) {
        var context = inputData.getContext();
        String language = null;
        if (context != null) {
            var langContext = context.get(KEY_LANG);
            if (langContext != null) {
                var contextValue = langContext.getValue();
                if (contextValue != null) {
                    language = contextValue.toString();
                }
            }
        }

        return language;
    }

    private void deleteUserConversationIfMatches(String intent, String userId, String conversationId) {
        try {
            userConversationStore.deleteUserConversationIfMatches(intent, userId, conversationId);
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Whether the mapped conversation can no longer be continued: it ended, or it
     * is gone. A conversation that was permanently deleted or swept by retention
     * leaves its user-conversation mapping behind (only GDPR erasure removes it),
     * so "not found" is treated like "ended" and the caller recreates it —
     * otherwise every later request for that intent and user would fail on the
     * stale mapping.
     */
    private boolean isConversationEnded(UserConversation userConversation) {
        try {
            ConversationState conversationState = restAgentEngine.getConversationState(userConversation.getConversationId());
            return ConversationState.ENDED.equals(conversationState);
        } catch (NotFoundException | ConversationNotFoundException e) {
            log.warnf("Stale user conversation mapping: conversation %s not found, recreating",
                    sanitize(userConversation.getConversationId()));
            return true;
        }
    }

    /**
     * Picks the deployment a new conversation for {@code intent} will be started
     * with. Read-only: it is called before the caller is authorized, so the check
     * can use the environment the conversation will actually have.
     */
    private AgentDeployment selectAgentDeployment(String intent) {
        AgentTriggerConfiguration agentTriggerConfig = getAgentTrigger(intent);
        return getRandom(agentTriggerConfig.getAgentDeployments());
    }

    /**
     * Starts a conversation with {@code agentDeployment} and claims the (intent,
     * userId) mapping for it. When a concurrent request stored its mapping first,
     * that one is returned and the conversation started here, which nothing points
     * at, is ended.
     * <p>
     * The result says whether this request's own conversation is the one mapped. An
     * adopted conversation was created by the other request and may already carry
     * another language, so {@link #loadConversationMemory} must treat it as an
     * existing conversation and still compare languages.
     */
    private UserConversationResult createNewConversation(String intent, String userId, String language, AgentDeployment agentDeployment)
            throws CannotCreateConversationException {

        String agentId = agentDeployment.getAgentId();
        // A per-request copy: the deployment belongs to the trigger held in the shared
        // agentTriggers cache, so writing this caller's language into its own map would
        // hand it to concurrent callers (and write a plain HashMap from several
        // threads).
        // The engine still receives a lang entry even when language is null, as before.
        Map<String, Context> triggerContext = agentDeployment.getInitialContext();
        Map<String, Context> initialContext = triggerContext != null ? new HashMap<>(triggerContext) : new HashMap<>();
        initialContext.put(KEY_LANG, new Context(Context.ContextType.string, language));
        Response agentResponse = restAgentEngine.startConversationWithContext(agentId, agentDeployment.getEnvironment(), userId, initialContext);
        int responseHttpCode = agentResponse.getStatus();
        if (responseHttpCode == Response.Status.NOT_FOUND.getStatusCode()
                || responseHttpCode == Response.Status.SERVICE_UNAVAILABLE.getStatusCode()) {
            // RestAgentEngine answers 404 when no version of the agent is ready for the
            // environment (and 503 when the node is draining or saturated). Either way
            // the conversation cannot be started YET: tell the client to retry instead
            // of failing the request with a 500.
            log.warnf("Agent %s not ready in environment %s (httpCode=%s)", sanitize(agentId), agentDeployment.getEnvironment(),
                    responseHttpCode);
            throw new AgentNotReadyForManagedConversationException();
        }
        if (responseHttpCode == 201) {
            var locationUri = URI.create(agentResponse.getHeaders().get("location").getFirst().toString());
            String conversationId = RestUtilities.extractResourceId(locationUri).getId();
            var candidate = new UserConversation(intent, userId, agentDeployment.getEnvironment(), agentId, conversationId);
            UserConversation claimed;
            try {
                claimed = userConversationStore.createOrAdopt(candidate);
            } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                // Unchecked too: the MongoDB store lets driver failures through as they
                // are. A failed claim does not prove the mapping was not stored, so the
                // conversation is ended only once the mapping is known not to name it.
                endConversationUnlessMapped(intent, userId, conversationId);
                throw sneakyThrow(e);
            }
            boolean claimedHere = conversationId.equals(claimed.getConversationId());
            if (!claimedHere) {
                // The returned mapping was read after the collision and names another
                // conversation, so nothing points at this one.
                endOrphanedConversation(conversationId);
            }
            return new UserConversationResult(claimedHere, claimed);
        } else {
            throw new CannotCreateConversationException(String.format("Cannot create conversation for agentId=%s in environment=%s (httpCode=%s)",
                    agentId, agentDeployment.getEnvironment(), responseHttpCode));
        }
    }

    /**
     * After a failed claim: ends {@code conversationId} only when the (intent,
     * userId) mapping is absent or names another conversation. A store can commit
     * the insert and still fail afterwards (an acknowledgement or connection close
     * that throws), and a concurrent request may already be talking to the
     * committed mapping, so the conversation is left running when the mapping names
     * it or when the mapping cannot be read.
     */
    private void endConversationUnlessMapped(String intent, String userId, String conversationId) {
        UserConversation mapped;
        try {
            mapped = userConversationStore.readUserConversationFromPrimary(intent, userId);
        } catch (IResourceStore.ResourceStoreException | RuntimeException readFailure) {
            log.warnf(readFailure, "Claim for managed conversation %s failed and the mapping could not be re-read; leaving it running",
                    sanitize(conversationId));
            return;
        }
        if (mapped != null && conversationId.equals(mapped.getConversationId())) {
            log.warnf("Claim for managed conversation %s failed, but the mapping names it; leaving it running", sanitize(conversationId));
            return;
        }
        endOrphanedConversation(conversationId);
    }

    /**
     * Best effort: the request already has the conversation it will act on (or is
     * failing for another reason), so a failure here is logged, never thrown.
     */
    private void endOrphanedConversation(String conversationId) {
        try {
            restAgentEngine.endConversation(conversationId);
        } catch (RuntimeException e) {
            log.warnf(e, "Could not end the unclaimed managed conversation %s", sanitize(conversationId));
        }
    }

    private AgentDeployment getRandom(List<AgentDeployment> agentDeployments) {
        // ThreadLocalRandom: this picks a deployment per incoming request on an
        // application-scoped bean, so a per-call Random both allocates and shares
        // its seed lock across concurrent callers.
        return agentDeployments.get(ThreadLocalRandom.current().nextInt(agentDeployments.size()));
    }

    private AgentTriggerConfiguration getAgentTrigger(String intent) {
        return restAgentManagementStore.readAgentTrigger(intent);
    }

    private UserConversation getUserConversation(String intent, String userId) {
        try {
            return userConversationStore.readUserConversation(intent, userId);
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    private void checkUserAuthIfApplicable(UserConversation userConversation) throws UnauthorizedException {
        checkUserAuthIfApplicable(userConversation.getEnvironment());
    }

    /**
     * The {@code {userId}} in the path names whose managed conversation the request
     * acts on, and until L9 of the 2026-10-15 security review nothing tied it to
     * the caller: {@link #checkUserAuthIfApplicable} only asks whether the caller
     * is anonymous, so any authenticated user could load, drive, undo or end
     * another user's managed conversation by naming them — and
     * {@link #initUserConversation} deleted the ended-conversation mapping before
     * the transitive 403 from the engine arrived. Runs first in every method, so
     * nothing is read, created or deleted for a user the caller is not.
     * {@link OwnershipValidator#validateUserAccess} is a no-op while
     * {@code authorization.enabled=false} and for an admin.
     */
    private void requireUserAccess(String userId) {
        ownershipValidator.validateUserAccess(identity, userId);
    }

    private void checkUserAuthIfApplicable(Deployment.Environment environment) throws UnauthorizedException {
        if (checkForUserAuthentication && !production.equals(environment) && identity.isAnonymous()) {
            throw new UnauthorizedException();
        }
    }

    /**
     * 503 with {@code Retry-After}: the managed conversation cannot be started
     * because no agent version is ready yet.
     */
    static class AgentNotReadyForManagedConversationException extends WebApplicationException {
        AgentNotReadyForManagedConversationException() {
            super(Response.status(Response.Status.SERVICE_UNAVAILABLE).type(MediaType.TEXT_PLAIN).entity(NOT_READY_MESSAGE)
                    .header("Retry-After", String.valueOf(NOT_READY_RETRY_AFTER_SECONDS)).build());
        }
    }

    private static class CannotCreateConversationException extends Exception {
        CannotCreateConversationException(String message) {
            super(message);
        }
    }

    public static class UserConversationResult {
        private boolean newlyCreatedConversation;
        private UserConversation userConversation;

        public UserConversationResult() {
        }

        public UserConversationResult(boolean newlyCreatedConversation, UserConversation userConversation) {
            this.newlyCreatedConversation = newlyCreatedConversation;
            this.userConversation = userConversation;
        }

        public boolean isNewlyCreatedConversation() {
            return newlyCreatedConversation;
        }

        public void setNewlyCreatedConversation(boolean newlyCreatedConversation) {
            this.newlyCreatedConversation = newlyCreatedConversation;
        }

        public UserConversation getUserConversation() {
            return userConversation;
        }

        public void setUserConversation(UserConversation userConversation) {
            this.userConversation = userConversation;
        }
    }
}
