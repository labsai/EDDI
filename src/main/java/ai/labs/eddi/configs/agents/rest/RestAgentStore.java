/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.rest.StoredCredentials;
import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.RetiredSigningKeys;
import ai.labs.eddi.configs.agents.crypto.SignatureAlgorithm;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.mongo.AgentStore;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.crypto.AgentPublicKey;
import ai.labs.eddi.configs.agents.model.AgentCascadeRequest;
import ai.labs.eddi.configs.agents.model.AgentCascadeResult;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.rest.ResourceInUseGuard;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.engine.health.HealthAgentCleanup;
import ai.labs.eddi.engine.hitl.oversight.AgentCallOversightGuard;
import ai.labs.eddi.engine.cluster.TransientDeployments;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.DeploymentPreflight;
import ai.labs.eddi.engine.health.HealthConfigValidator;
import ai.labs.eddi.engine.health.HealthRefDeclarations;
import ai.labs.eddi.engine.security.spaces.StoredCredentialGuard;
import ai.labs.eddi.integrations.slack.SlackNotifyAccess;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.ratings.RatingConfigValidator;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.secrets.VaultGrantService;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.utils.RuntimeUtilities;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import static ai.labs.eddi.configs.descriptors.ResourceUtilities.*;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static jakarta.ws.rs.core.Response.Status.BAD_REQUEST;

/**
 * @author ginccc
 */

@ApplicationScoped
@OrgBound
public class RestAgentStore implements IRestAgentStore {
    private static final String WORKFLOW_URI = IRestWorkflowStore.resourceURI;
    private static final String SIGNING_KEYS_PATH = "/agentstore/agents/{id}/signing-keys";
    private static final String MINIMUM_ALGORITHM_PATH = "/agentstore/agents/{id}/minimum-signature-algorithm/{algorithm}";
    /** The path value that removes an agent's minimum signature algorithm. */
    static final String NO_MINIMUM_ALGORITHM = "none";
    private final IAgentStore agentStore;
    private final IRestWorkflowStore restWorkflowStore;
    private final IJsonSchemaCreator jsonSchemaCreator;
    private final RestVersionInfo<AgentConfiguration> restVersionInfo;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final ResourceAccessGuard resourceAccessGuard;
    private final IScheduleStore scheduleStore;
    private final CapabilityRegistryService capabilityRegistryService;
    private final IDeploymentStore deploymentStore;
    private final AgentSigningService agentSigningService;
    private final AgentCascadeService agentCascadeService;
    private final IAgentFactory agentFactory;
    private final String defaultTenantId;
    private final VaultGrantService vaultGrantService;
    /**
     * Built here from what this class already holds, so the constructor keeps its
     * shape.
     */
    private final RetiredSigningKeys retiredSigningKeys;

    private static final Logger log = Logger.getLogger(RestAgentStore.class);

    /** Response header of save-time warnings, as the channel store answers them. */
    static final String WARNINGS_HEADER = "X-Eddi-Warnings";

    /** On a delete that could not end every conversation it was asked to end. */
    public static final String CONVERSATIONS_LEFT_OPEN_HEADER = "X-Conversations-Left-Open";

    /**
     * The save-time check of {@code healthConfig.externalRefs} against the agent's
     * property setters — a warning only. Field-injected and null-checked: tests
     * build this class by hand.
     */
    @Inject
    Instance<HealthRefDeclarations> healthRefDeclarations;

    /** The response with the health warnings of {@code configuration}, if any. */
    private Response withHealthWarnings(Response response, AgentConfiguration configuration) {
        if (healthRefDeclarations == null || !healthRefDeclarations.isResolvable() || response == null || response.getStatus() >= 300) {
            return response;
        }
        List<String> warnings = healthRefDeclarations.get().warnings(configuration);
        return warnings.isEmpty() ? response : Response.fromResponse(response).header(WARNINGS_HEADER, String.join(",", warnings)).build();
    }

    /**
     * Refuses deleting a deployed agent with active conversations; null skips it.
     */
    private final ResourceInUseGuard inUseGuard;

    /**
     * Without the open-conversation guard and without vault-grant cleanup: for unit
     * tests that do not delete. The container uses the last constructor below.
     */
    public RestAgentStore(IAgentStore agentStore, IRestWorkflowStore restWorkflowStore, IDocumentDescriptorStore documentDescriptorStore,
            IJsonSchemaCreator jsonSchemaCreator, IScheduleStore scheduleStore, CapabilityRegistryService capabilityRegistryService,
            IDeploymentStore deploymentStore, ResourceAccessGuard resourceAccessGuard, AgentSigningService agentSigningService,
            IAgentFactory agentFactory, String defaultTenantId, AgentCascadeService agentCascadeService) {
        this(agentStore, restWorkflowStore, documentDescriptorStore, jsonSchemaCreator, scheduleStore, capabilityRegistryService,
                deploymentStore, resourceAccessGuard, agentSigningService, agentFactory, defaultTenantId, agentCascadeService, null, null);
    }

    /** Without the open-conversation guard: for unit tests of the other paths. */
    public RestAgentStore(IAgentStore agentStore, IRestWorkflowStore restWorkflowStore, IDocumentDescriptorStore documentDescriptorStore,
            IJsonSchemaCreator jsonSchemaCreator, IScheduleStore scheduleStore, CapabilityRegistryService capabilityRegistryService,
            IDeploymentStore deploymentStore, ResourceAccessGuard resourceAccessGuard, AgentSigningService agentSigningService,
            IAgentFactory agentFactory, String defaultTenantId, AgentCascadeService agentCascadeService, VaultGrantService vaultGrantService) {
        this(agentStore, restWorkflowStore, documentDescriptorStore, jsonSchemaCreator, scheduleStore, capabilityRegistryService,
                deploymentStore, resourceAccessGuard, agentSigningService, agentFactory, defaultTenantId, agentCascadeService, vaultGrantService,
                null);
    }

    /** Without vault-grant cleanup: for unit tests of the delete guard. */
    public RestAgentStore(IAgentStore agentStore, IRestWorkflowStore restWorkflowStore, IDocumentDescriptorStore documentDescriptorStore,
            IJsonSchemaCreator jsonSchemaCreator, IScheduleStore scheduleStore, CapabilityRegistryService capabilityRegistryService,
            IDeploymentStore deploymentStore, ResourceAccessGuard resourceAccessGuard, AgentSigningService agentSigningService,
            IAgentFactory agentFactory, String defaultTenantId, AgentCascadeService agentCascadeService, ResourceInUseGuard inUseGuard) {
        this(agentStore, restWorkflowStore, documentDescriptorStore, jsonSchemaCreator, scheduleStore, capabilityRegistryService,
                deploymentStore, resourceAccessGuard, agentSigningService, agentFactory, defaultTenantId, agentCascadeService, null, inUseGuard);
    }

    /**
     * Refuses an agent-originated write that changes {@code hitlConfig.oversight}.
     * Field-injected so the constructor keeps its shape; null in hand-built tests.
     */
    @Inject
    AgentCallOversightGuard oversightGuard;

    /**
     * Refuses a new reference to a configuration whose stored plaintext credential
     * the caller may not use. Field-injected; null in tests built with {@code new},
     * which skips the check.
     */
    @Inject
    StoredCredentialGuard storedCredentialGuard;

    /**
     * USE on a Slack integration named by {@code hitlConfig.notify.slack}.
     * Field-injected so the constructor keeps its shape; null in hand-built tests.
     */
    @Inject
    SlackNotifyAccess slackNotifyAccess;

    /**
     * Agent Health's administrative rows of a deleted agent — report links,
     * profile, alert states. Field-injected and null-checked: the tests build this
     * class by hand.
     */
    @Inject
    Instance<HealthAgentCleanup> healthCleanup;

    /**
     * Gives the key cleanup built in the constructor what the container would have
     * field-injected into it: without it a supersession ignores the cluster's
     * records and the deployments still queued here.
     */
    @Inject
    void retiredKeySources(TransientDeployments transientDeployments, IDeploymentListener deploymentListener) {
        retiredSigningKeys.useRuntimeSources(transientDeployments, deploymentListener);
    }

    @Inject
    public RestAgentStore(IAgentStore agentStore, IRestWorkflowStore restWorkflowStore, IDocumentDescriptorStore documentDescriptorStore,
            IJsonSchemaCreator jsonSchemaCreator, IScheduleStore scheduleStore, CapabilityRegistryService capabilityRegistryService,
            IDeploymentStore deploymentStore,
            ResourceAccessGuard resourceAccessGuard,
            AgentSigningService agentSigningService,
            IAgentFactory agentFactory,
            @ConfigProperty(name = "eddi.tenant.default-id", defaultValue = "default") String defaultTenantId,
            AgentCascadeService agentCascadeService, VaultGrantService vaultGrantService,
            ResourceInUseGuard inUseGuard) {
        this.vaultGrantService = vaultGrantService;
        this.inUseGuard = inUseGuard;
        this.agentCascadeService = agentCascadeService;
        this.agentFactory = agentFactory;
        this.resourceAccessGuard = resourceAccessGuard;
        restVersionInfo = new RestVersionInfo<>(resourceURI, agentStore, documentDescriptorStore, resourceAccessGuard);
        this.documentDescriptorStore = documentDescriptorStore;
        this.agentStore = agentStore;
        this.restWorkflowStore = restWorkflowStore;
        this.jsonSchemaCreator = jsonSchemaCreator;
        this.scheduleStore = scheduleStore;
        this.capabilityRegistryService = capabilityRegistryService;
        this.deploymentStore = deploymentStore;
        this.agentSigningService = agentSigningService;
        this.defaultTenantId = defaultTenantId;
        this.retiredSigningKeys = new RetiredSigningKeys(agentStore, deploymentStore, agentFactory, agentSigningService, defaultTenantId);
    }

    /**
     * Drops descriptors the caller may not view. Mirrors
     * {@code ResourceAccessGuard.requireAccess(id, VIEW, …)} exactly, so a caller
     * never lists something they could not then read.
     */
    private List<DocumentDescriptor> visibleOnly(List<DocumentDescriptor> descriptors) {
        if (descriptors == null || descriptors.isEmpty()) {
            return descriptors;
        }
        return descriptors.stream().filter(d -> resourceAccessGuard.canAccess(d, AccessLevel.VIEW))
                .map(resourceAccessGuard::redactForCaller).toList();
    }

    @Override
    public Response readJsonSchema() {
        try {
            return Response.ok(jsonSchemaCreator.generateSchema(AgentConfiguration.class)).build();
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public List<DocumentDescriptor> readAgentDescriptors(String filter, Integer index, Integer limit, String space, String ownership) {
        return restVersionInfo.readDescriptors(filter, index, limit, space, ownership);
    }

    @Override
    public List<DocumentDescriptor> readAgentDescriptors(String filter, Integer index, Integer limit, String containingWorkflowUri,
                                                         Boolean includePreviousVersions) {

        IResourceId validatedResourceId = validateUri(containingWorkflowUri);
        if (validatedResourceId == null || !containingWorkflowUri.startsWith(WORKFLOW_URI)) {
            throw malformedResourceUri(containingWorkflowUri);
        }

        try {
            // Post-filtered rather than query-filtered: this is a reverse-reference lookup
            // in the store, not a descriptor listing, so there is no AccessScope to hand
            // it. Unfiltered it is a cross-workspace enumeration — anyone holding one
            // resource URI could list every resource in the deployment that references it,
            // with the full descriptor payload. The page can come back short; that is the
            // right trade for a diagnostic listing bounded by how many things reference
            // one resource.
            //
            // filter/index/limit are applied here for the same reason, and used to be
            // accepted and then dropped: paging clients got the whole list back on every
            // page, and a resource referenced by thousands of workflows returned all of
            // them at once.
            return filterAndPage(visibleOnly(agentStore.getAgentDescriptorsContainingWorkflow(validatedResourceId.getId(),
                    validatedResourceId.getVersion(), includePreviousVersions)), filter, index, limit);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * The agent as stored for an {@code eddi-admin}, and with every plaintext
     * credential redacted for anyone else — the {@code dream.parameters} of the
     * consolidation model ({@code apiKey}) and a legacy {@code channels[].config}
     * ({@code botToken}, {@code signingSecret}). The same rule
     * {@code RestLlmStore.readLlm} applies; without it an editor with VIEW read an
     * administrator's literal key straight out of the agent.
     */
    @Override
    public AgentConfiguration readAgent(String id, Integer version) {
        AgentConfiguration stored = restVersionInfo.read(id, version);
        return resourceAccessGuard != null && resourceAccessGuard.isAdmin()
                ? stored
                : ConfigSecretRedactor.redact(stored, AgentConfiguration.class, NOT_CONFIGURATION);
    }

    /**
     * Maps in an agent whose keys a designer names freely and whose values are
     * labels, not credentials: the review reason codes ({@code code -> label}) and
     * a capability's attributes. Judged by key name, a reason code such as
     * {@code LEAKED_SECRET} was read back to non-admins as the redaction marker,
     * and every save of the agent by an editor was then refused for carrying it.
     */
    public static final Set<String> NOT_CONFIGURATION = Set.of("hitlConfig.review.reasonCodes", "capabilities[].attributes");

    /**
     * {@link #readAgent} without the read-redaction, for server-side work an
     * editor's request starts that writes the agent back or compares against it —
     * re-pointing a workflow, the cascade, setup-api sync, upgrade and sync.
     * Working from the redacted copy would write the marker over the stored
     * credential (or be refused for carrying it). The same access check applies.
     */
    public AgentConfiguration readUnredacted(String id, Integer version) {
        return restVersionInfo.read(id, version);
    }

    /**
     * {@link #readUnredacted} when {@code store} is this bean — in production it
     * always is, the injected interface being its client proxy — and
     * {@link IRestAgentStore#readAgent} otherwise (a test double, which redacts
     * nothing).
     */
    public static AgentConfiguration readUnredacted(IRestAgentStore store, String id, Integer version) {
        return store instanceof RestAgentStore local ? local.readUnredacted(id, version) : store.readAgent(id, version);
    }

    /**
     * Refuses the redaction marker ({@link RedactionMarkerGuard}) and warns about,
     * but keeps accepting, a plaintext credential: {@code dream.parameters} and a
     * legacy channel connector have always taken literals, and refusing them now
     * would break every stored agent that has one on its next save. The log line
     * names the paths, never the values.
     */
    private static void checkCredentials(AgentConfiguration agentConfiguration) {
        RedactionMarkerGuard.requireNone(agentConfiguration);
        List<String> plaintext = ConfigSecretRedactor.plaintextSecretPaths(agentConfiguration, NOT_CONFIGURATION);
        if (!plaintext.isEmpty()) {
            log.warnf("Agent configuration stores %s in plaintext — GET /agentstore/agents/{id} returns it to administrators "
                    + "(redacted for everyone else) and it is scrubbed from exports. Store the key in the secrets vault and "
                    + "reference it as ${vault:<key>} instead.", String.join(", ", plaintext));
        }
    }

    @Override
    public Response updateAgent(String id, Integer version, AgentConfiguration agentConfiguration, Boolean compatible) {
        Response response = checkAndStore(id, version, agentConfiguration, Boolean.TRUE.equals(compatible));
        capabilityRegistryService.register(id, agentConfiguration);
        return withKnowledgeBaseNotice(withHealthWarnings(response, agentConfiguration), id);
    }

    /**
     * Every check of an update and the write itself, and nothing after the write:
     * when this returns, the new version is stored; when it throws, it is not.
     */
    private Response checkAndStore(String id, Integer version, AgentConfiguration agentConfiguration, boolean compatible) {
        checkCredentials(agentConfiguration);
        RatingConfigValidator.validate(agentConfiguration);
        HealthConfigValidator.validate(agentConfiguration);
        // The agent's own EDIT check first: the workflow lookup below answers "exists
        // / does not exist", which a caller with no rights to this agent must not be
        // able to use as an oracle for arbitrary workflow ids — and the signing-key
        // check asks the vault about this agent's key.
        restVersionInfo.requireEditAccess(id);
        requireSlackNotifyUse(agentConfiguration);
        // An agent's own call (marked X-EDDI-Agent-Call) may not change any agent's
        // oversight policy — sampled audit and earned autonomy are a human's to set.
        // version 0 means "current". Resolved once, here, and used for the oversight
        // check, the engine-owned fields and the write: resolving it again later let a
        // version saved in between be checked against one version and overwritten as
        // another.
        Integer resolvedVersion = restVersionInfo.validateParameters(id, version);
        if (oversightGuard != null) {
            oversightGuard.requireNoOversightChange(id, agentConfiguration, () -> agentStore.read(id, resolvedVersion));
        }
        // Engine-owned fields: keep what is stored, never what the body says, for
        // every caller — a person's PUT, an import merge, a sync, the cascade and
        // autonomy all arrive here.
        // - dynamicOrigin is the provenance teardown_agent and group cleanup rely on
        // before they delete an agent: an editor must not be able to erase the
        // marker (the sub-agent would then outlive its discussion) or plant one.
        // - identity holds the public keys peers verify this agent's signatures
        // with. Whoever could write it could plant a key whose private half they
        // hold, delete the revocation an admin made, or shrink the list a permanent
        // delete sizes its vault sweep from. It changes only through the admin-only
        // signing-key endpoints; an import or sync keeps this instance's identity
        // too, since its private keys are in this instance's vault.
        AgentConfiguration stored = storedVersion(id, resolvedVersion);
        agentConfiguration.setDynamicOrigin(stored != null ? stored.getDynamicOrigin() : null);
        agentConfiguration.setIdentity(stored != null ? stored.getIdentity() : null);
        // - security.minimumSignatureAlgorithm is not engine-owned, but a save only
        // ever raises it: every editor's PUT, an import merge, a sync and the cascade
        // arrive here, and a ZIP exported before the field existed has none. If any
        // of them could lower it, the floor would stop nobody who can save the agent.
        // Lowering is the admin-only call that names the new value in its path.
        neverLowerMinimumSignatureAlgorithm(id, agentConfiguration, stored);
        validateSecurityFlags(id, agentConfiguration);
        requireWorkflowsExist(agentConfiguration, stored);
        requireMayReference(agentConfiguration, stored);
        // The version the carry-over check reads (stored) is the version updated.
        requireMayAuthorProvider(agentConfiguration, stored);
        return updateWithCompatibility(id, resolvedVersion, agentConfiguration, compatible);
    }

    /**
     * Says which personal knowledge bases a saved agent names and is not approved
     * for. Field-injected so the constructor keeps its shape; null in hand-built
     * tests, where nothing is said.
     */
    @Inject
    KnowledgeBaseApprovals knowledgeBaseApprovals;

    /**
     * {@code response} with the notices for the version just saved, when there are
     * any: the code in {@code X-Eddi-Warnings}, the sentences in the body's
     * {@code warnings} where the response has no body of its own.
     */
    private Response withKnowledgeBaseNotice(Response response, String id) {
        if (knowledgeBaseApprovals == null || response == null || response.getStatus() >= 300 || response.getLocation() == null) {
            return response;
        }
        IResourceId saved = RestUtilities.extractResourceId(response.getLocation());
        List<String> warnings = saved == null
                ? List.of()
                : knowledgeBaseApprovals.notices(id, saved.getVersion()).stream().map(DeploymentPreflight.Notice::message).toList();
        if (warnings.isEmpty()) {
            return response;
        }
        Object codes = response.getHeaders().getFirst(WARNINGS_HEADER);
        Response.ResponseBuilder answered = Response.fromResponse(response).header(WARNINGS_HEADER, null).header(WARNINGS_HEADER,
                codes == null ? KnowledgeBaseApprovals.NEEDS_APPROVAL : codes + "," + KnowledgeBaseApprovals.NEEDS_APPROVAL);
        if (!response.hasEntity()) {
            answered.type(MediaType.APPLICATION_JSON_TYPE).entity(Map.of("warnings", warnings));
        }
        return answered.build();
    }

    /**
     * What an agent version does with people's own accounts, and the author marks
     * an approval sets. Field-injected so the constructor keeps its shape; null in
     * hand-built tests, where both calls answer 503.
     */
    @Inject
    PersonalAccountAgents personalAccountAgents;

    @Inject
    CallerTokenChainPolicy callerTokenChainPolicy;

    @Inject
    IWorkflowStore workflowStore;

    @Override
    public PersonalAccountAgents.Assessment readPersonalAccountUse(String id, Integer version) {
        restVersionInfo.requireEditAccess(id);
        Integer resolved = restVersionInfo.validateParameters(id, version);
        return assessPersonalAccountUse(id, resolved).withMayApprove(callerMayApprovePersonalAccounts());
    }

    /**
     * The role rule of {@link #approvePersonalAccountUse}, which the preview
     * reports too.
     */
    private boolean callerMayApprovePersonalAccounts() {
        return callerTokenChainPolicy != null && workflowStore != null
                && (!callerTokenChainPolicy.isActive() || Boolean.TRUE.equals(callerTokenChainPolicy.authorMark()));
    }

    private PersonalAccountAgents.Assessment assessPersonalAccountUse(String id, Integer version) {
        if (personalAccountAgents == null) {
            throw new ServiceUnavailableException("The use of personal accounts cannot be checked right now.");
        }
        try {
            return personalAccountAgents.assess(id, version);
        } catch (IllegalStateException e) {
            log.warnf("Could not tell which personal accounts agent %s v%s uses: %s", sanitize(id), version,
                    sanitize(e.getMessage()));
            throw new ServiceUnavailableException("Part of this agent's configuration could not be read, so its use of personal "
                    + "accounts cannot be checked right now. Try again.");
        }
    }

    /**
     * The explicit re-save an approval is: every workflow of this agent version
     * that no author saved is stored again, unchanged, as a new version, and the
     * agent as a new version that uses them. Each store stamps the new version with
     * the caller's author mark, exactly as an ordinary save by that person does;
     * nothing is marked in place, and nothing is deployed.
     */
    @Override
    public Response approvePersonalAccountUse(String id, Integer version) {
        restVersionInfo.requireEditAccess(id);
        if (callerTokenChainPolicy == null || workflowStore == null) {
            throw new ServiceUnavailableException("Approvals are not available right now.");
        }
        if (!callerMayApprovePersonalAccounts()) {
            throw new ForbiddenException("Approving an agent to act with people's own accounts vouches for everything it runs, so it "
                    + "takes an author role (" + CallerTokenAuthorPolicy.AUTHOR_ROLES_PROPERTY + ", by default eddi-admin). Ask an "
                    + "administrator to approve agent " + id + ".");
        }
        Integer resolved = restVersionInfo.validateParameters(id, version);
        PersonalAccountAgents.Assessment before = assessPersonalAccountUse(id, resolved);
        AgentConfiguration agent;
        try {
            IResourceStore.IResourceId current = agentStore.getCurrentResourceId(id);
            if (current == null || !resolved.equals(current.getVersion())) {
                throw new WebApplicationException(Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                        .entity(Map.of("error", "Version " + resolved + " is not this agent's current version"
                                + (current == null ? "" : " (" + current.getVersion() + ")")
                                + ". An approval saves a new version on top of the current one: look at the current version and "
                                + "approve that."))
                        .build());
            }
            agent = agentStore.read(id, resolved);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
        if (!before.needsApproval()) {
            if (!before.connections().isEmpty()) {
                // Repeated for a version whose approval was stored but could not be
                // finished: its descriptor catches up here.
                advanceDescriptorOf(agentUri(id, resolved), ChangeKind.NONE);
            }
            Map<String, Object> unchanged = new LinkedHashMap<>();
            unchanged.put("agentId", id);
            unchanged.put("approvedVersion", resolved);
            unchanged.put("changed", false);
            unchanged.put("connections", before.connections());
            unchanged.put("alsoForwardsSignInToken", before.alsoForwardsSignInToken());
            unchanged.put("message", before.connections().isEmpty()
                    ? "This agent version names no connection that carries a person's own account; there is nothing to approve."
                    : "This agent version and its workflows were saved by an author already; nothing was changed.");
            return Response.ok(unchanged, MediaType.APPLICATION_JSON).build();
        }
        // First read and check everything, then write: a refusal found halfway through
        // must not leave some workflows saved again and others not.
        record Resave(URI uri, IResourceStore.IResourceId used, WorkflowConfiguration workflow, URI alreadySavedAs) {
        }
        List<Resave> plan = new ArrayList<>();
        for (URI workflowUri : callerTokenChainPolicy.workflowsNotSavedByAnAuthor(agent)) {
            IResourceStore.IResourceId used = RestUtilities.extractResourceId(workflowUri);
            try {
                WorkflowConfiguration workflow = workflowStore.read(used.getId(), used.getVersion());
                IResourceStore.IResourceId newest = workflowStore.getCurrentResourceId(used.getId());
                if (workflow == null || newest == null) {
                    throw new IResourceStore.ResourceNotFoundException("workflow " + used.getId());
                }
                if (used.getVersion().equals(newest.getVersion())) {
                    plan.add(new Resave(workflowUri, used, workflow, null));
                    continue;
                }
                // An earlier approval that did not finish saved this workflow again
                // already: its current version is the pinned one with an author's mark.
                // Taken as it is, so repeating the approval saves nothing twice.
                WorkflowConfiguration current = workflowStore.read(used.getId(), newest.getVersion());
                if (callerTokenChainPolicy.isAuthorSavedCopyOf(current, workflow)) {
                    plan.add(new Resave(workflowUri, used, workflow,
                            RestUtilities.createURI(IRestWorkflowStore.resourceURI, used.getId(), versionQueryParam, newest.getVersion())));
                    continue;
                }
                throw new WebApplicationException(Response.status(Response.Status.CONFLICT).type(MediaType.APPLICATION_JSON)
                        .entity(Map.of("error", "This agent uses workflow " + used.getId() + " at version " + used.getVersion()
                                + ", but that workflow's current version is " + newest.getVersion() + " and differs from it. Point the "
                                + "agent at the current version first (or decide to keep the old one by saving it again as the "
                                + "current version), then approve. Nothing was changed."))
                        .build());
            } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
                log.warnf("Approval of agent %s v%s: workflow %s could not be read: %s", sanitize(id), resolved, sanitize(used.getId()),
                        sanitize(e.getMessage()));
                throw new WebApplicationException(Response.status(Response.Status.SERVICE_UNAVAILABLE).type(MediaType.APPLICATION_JSON)
                        .entity(Map.of("error", "Workflow " + used.getId() + " (version " + used.getVersion() + ") of this agent could "
                                + "not be read, so the approval was not started. Nothing was changed; try again."))
                        .build());
            }
        }
        List<Map<String, Object>> resaved = new ArrayList<>();
        List<URI> workflows = new ArrayList<>(agent.getWorkflows() == null ? List.<URI>of() : agent.getWorkflows());
        Integer approved;
        Response savedAgent;
        try {
            for (Resave step : plan) {
                URI savedAs = step.alreadySavedAs() != null
                        ? step.alreadySavedAs()
                        : restWorkflowStore.updateWorkflow(step.used().getId(), step.used().getVersion(), step.workflow()).getLocation();
                workflows.replaceAll(uri -> uri.equals(step.uri()) ? savedAs : uri);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("workflowId", step.used().getId());
                entry.put("fromVersion", step.used().getVersion());
                entry.put("toVersion", RestUtilities.extractResourceId(savedAs).getVersion());
                resaved.add(entry);
                // Deployment looks a workflow's descriptor up by the version the agent
                // names, and no response filter follows this in-process save. Also for a
                // workflow an earlier attempt saved: that attempt may have stopped here.
                advanceDescriptorOf(savedAs, step.alreadySavedAs() == null ? ChangeKind.UPDATE : ChangeKind.NONE);
            }
            agent.setWorkflows(workflows);
            // Compatible: an approval changes nothing the agent runs.
            savedAgent = checkAndStore(id, resolved, agent, true);
            approved = RestUtilities.extractResourceId(savedAgent.getLocation()).getVersion();
        } catch (Exception e) {
            // Said as it is: some workflows may have a new version, the agent has not.
            log.errorf(e, "[PERSONAL-ACCOUNT] The approval of agent %s v%s stopped after %d workflow(s) were saved again; the agent was "
                    + "not saved", sanitize(id), resolved, resaved.size());
            Map<String, Object> partial = new LinkedHashMap<>();
            partial.put("error", "The approval did not finish. " + (resaved.isEmpty()
                    ? "Nothing was saved."
                    : resaved.size() + " workflow(s) were saved again as new versions (listed in workflowsSavedAgain); the agent itself was "
                            + "not saved, so it still uses the earlier versions and is not approved.")
                    + " Repeating the approval is safe: a workflow that was saved again already is taken as it is, not saved a second "
                    + "time.");
            partial.put("agentId", id);
            partial.put("approved", false);
            partial.put("workflowsSavedAgain", resaved);
            int status = e instanceof WebApplicationException refused && refused.getResponse() != null
                    ? refused.getResponse().getStatus()
                    : Response.Status.INTERNAL_SERVER_ERROR.getStatusCode();
            throw new WebApplicationException(Response.status(status).type(MediaType.APPLICATION_JSON).entity(partial).build());
        }
        // From here on the approved version is stored, and every answer says so.
        List<String> unfinished = new ArrayList<>();
        boolean deployable = true;
        try {
            advanceDescriptorOf(savedAgent.getLocation(), ChangeKind.UPDATE);
        } catch (Exception e) {
            log.errorf(e, "[PERSONAL-ACCOUNT] Agent %s was approved as version %s, but its descriptor could not be moved to it",
                    sanitize(id), approved);
            deployable = false;
            unfinished.add("its descriptor could not be moved to that version, so it cannot be deployed yet. Repeat the approval for version "
                    + approved + ", which finishes this and saves nothing again");
        }
        try {
            capabilityRegistryService.register(id, agent);
        } catch (Exception e) {
            log.errorf(e, "[PERSONAL-ACCOUNT] Agent %s was approved as version %s, but its capabilities could not be registered", sanitize(id),
                    approved);
            unfinished.add("its capabilities could not be registered, so other agents may not find it by capability until it is saved again "
                    + "or the server restarts");
        }
        if (!unfinished.isEmpty()) {
            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("error", "The agent was approved and saved as version " + approved + ", but " + String.join("; and ", unfinished) + ".");
            stored.put("agentId", id);
            stored.put("approved", true);
            stored.put("fromVersion", resolved);
            stored.put("approvedVersion", approved);
            stored.put("deployable", deployable);
            stored.put("workflowsSavedAgain", resaved);
            throw new WebApplicationException(
                    Response.status(Response.Status.INTERNAL_SERVER_ERROR).type(MediaType.APPLICATION_JSON).entity(stored).build());
        }
        log.infof("[PERSONAL-ACCOUNT] Agent %s was approved to act with people's own accounts %s: version %s was saved as version %s "
                + "with %d workflow(s) saved again. The approved version is not deployed by this.", sanitize(id),
                sanitize(String.valueOf(before.connections())), resolved, approved, resaved.size());
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("agentId", id);
        answer.put("fromVersion", resolved);
        answer.put("approvedVersion", approved);
        answer.put("changed", true);
        answer.put("connections", before.connections());
        answer.put("alsoForwardsSignInToken", before.alsoForwardsSignInToken());
        answer.put("vouchedFor", before.notSavedByAnAuthor());
        answer.put("workflows", resaved);
        answer.put("message", "Version " + approved + " is approved and can act with people's own accounts once it is deployed. Deploy "
                + "it: POST /administration/{environment}/deploy/" + id + "?version=" + approved + ". A later change by someone without "
                + "an author role needs a new approval; an unchanged agent is never asked again."
                + (before.alsoForwardsSignInToken() ? " " + PersonalAccountAgents.SIGN_IN_TOKEN_NOTE : ""));
        return Response.ok(answer, MediaType.APPLICATION_JSON).location(savedAgent.getLocation()).build();
    }

    private static URI agentUri(String id, int version) {
        return RestUtilities.createURI(resourceURI, id, versionQueryParam, version);
    }

    /**
     * Moves the descriptor of a version an approval saved on to it, as
     * {@code DocumentDescriptorFilter} does after an ordinary save. A resource that
     * has no descriptor is left without one, as there; any other failure is thrown.
     */
    private void advanceDescriptorOf(URI saved, ChangeKind kind) throws IllegalStateException {
        try {
            documentDescriptorStore.advanceDescriptor(RestUtilities.extractResourceId(saved).getId(), saved, kind);
        } catch (IResourceStore.ResourceNotFoundException e) {
            log.warnf("Stored %s, which has no descriptor to move to that version: %s", sanitize(saved.toString()), sanitize(e.getMessage()));
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceModifiedException e) {
            throw new IllegalStateException("The descriptor of " + saved + " could not be moved to that version", e);
        }
    }

    /**
     * {@code RestVersionInfo.update}, calling the agent store's update that takes
     * the compatibility declaration — the generic one cannot carry it.
     */
    private Response updateWithCompatibility(String id, Integer version, AgentConfiguration agentConfiguration, boolean compatible) {
        version = restVersionInfo.validateParameters(id, version);
        RuntimeUtilities.checkNotNull(agentConfiguration, "document");
        try {
            Integer newVersion = agentStore.update(id, version, agentConfiguration, compatible);
            URI newResourceUri = RestUtilities.createURI(resourceURI, id, versionQueryParam, newVersion);
            return Response.ok().location(newResourceUri).build();
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response updateResourceInAgent(String id, Integer version, URI resourceURI, Boolean compatible) {
        // The supplied URI must carry a real version, not merely a '?'. A stored
        // reference to the same workflow is REPLACED by this URI, so '...?other=2'
        // would match a versioned reference and overwrite it with a versionless one —
        // silently unpinning the workflow the agent resolves.
        // (Testing lastIndexOf('?') alone also made substring(0, -1) throw, turning
        // malformed input into a 500 on the re-point cascade an approval-gated agent
        // must walk to finish an edit.)
        if (RestUtilities.pathWithoutVersionQuery(resourceURI) == null) {
            return Response.status(BAD_REQUEST)
                    .entity("resourceURI must carry a version, e.g. '...?version=2'")
                    .type(MediaType.TEXT_PLAIN).build();
        }

        // A stored reference may be relative, but what replaces it is written for the
        // engine, which loads complete URIs only.
        if (!RestUtilities.isCompleteResourceUri(resourceURI)) {
            return Response.status(BAD_REQUEST)
                    .entity("resourceURI must be the complete URI of the workflow, e.g. "
                            + "'eddi://ai.labs.workflow/workflowstore/workflows/<id>?version=2'")
                    .type(MediaType.TEXT_PLAIN).build();
        }
        List<String> resource = RestUtilities.resourcePath(resourceURI);

        boolean updated = false;
        // Unredacted: the agent is written back, and the redacted copy would carry the
        // marker in place of a stored credential.
        AgentConfiguration agentConfig = readUnredacted(id, version);
        List<URI> packages = agentConfig.getWorkflows();
        for (int index = 0; index < packages.size(); index++) {
            if (!resource.isEmpty() && resource.equals(RestUtilities.resourcePath(packages.get(index)))) {
                packages.set(index, resourceURI);
                updated = true;
            }
        }

        if (updated) {
            return updateAgent(id, version, agentConfig, compatible);
        } else {
            // This store's own constant, qualified because the method parameter shadows
            // it. It was RestWorkflowStore.resourceURI — copied from the workflow-store
            // variant where it is correct — so the 400 body named a workflow URI built
            // from an AGENT id, which no resource has.
            URI uri = RestUtilities.createURI(IRestAgentStore.resourceURI, id, versionQueryParam, version);
            return Response.status(BAD_REQUEST).entity(uri).type(MediaType.TEXT_PLAIN).build();
        }
    }

    /**
     * A 400 in the JSON shape the other client-error mappers use
     * ({@code {"error":"bad_request","message":…}}), so the operator and the
     * Manager read a cascade refusal the same way as any other malformed request.
     * Carrying an entity, it passes through {@code ClientErrorExceptionMapper}
     * untouched.
     */
    private static BadRequestException cascadeBadRequest(String message) {
        return new BadRequestException(message, ErrorResponses.badRequest(message));
    }

    @Override
    public AgentCascadeResult cascadeAgentChanges(String id, Integer version, AgentCascadeRequest request) {
        if (request == null) {
            throw cascadeBadRequest("A request body with resourceMappings is required");
        }
        if (version == null) {
            throw cascadeBadRequest("version is required");
        }
        // The agent's own EDIT check first, for the reason updateAgent gives: what
        // follows answers "exists / does not exist" for the agent and its workflows.
        restVersionInfo.requireEditAccess(id);
        Deployment.Environment environment;
        try {
            environment = Deployment.Environment.parseStrict(request.environment());
        } catch (IllegalArgumentException e) {
            throw cascadeBadRequest(e.getMessage());
        }
        try {
            return agentCascadeService.cascade(id, version, request.resourceMappings(), Boolean.TRUE.equals(request.redeploy()), environment,
                    Boolean.TRUE.equals(request.compatible()));
        } catch (AgentCascadeService.CascadeException e) {
            switch (e.kind()) {
                case NOT_FOUND :
                    throw new NotFoundException(e.getMessage());
                case CONFLICT :
                    throw new ClientErrorException(e.getMessage(), Response.Status.CONFLICT);
                case FORBIDDEN :
                    // Kept a 403, with the store's reason in the message: a cascade an
                    // editor may not run is refused, not a server fault.
                    throw new ForbiddenException(e.getMessage(), Response.status(Response.Status.FORBIDDEN)
                            .type(MediaType.APPLICATION_JSON_TYPE).entity(ErrorResponses.body("forbidden", e.getMessage())).build());
                case UNAVAILABLE :
                    throw new WebApplicationException(e.getMessage(), e, Response.status(Response.Status.SERVICE_UNAVAILABLE)
                            .type(MediaType.APPLICATION_JSON_TYPE).entity(ErrorResponses.body("service_unavailable", e.getMessage())).build());
                case FAILED :
                    throw new InternalServerErrorException(e.getMessage(), e);
                default :
                    throw cascadeBadRequest(e.getMessage());
            }
        }
    }

    /**
     * The agent's current stored version, the source of its engine-owned fields
     * ({@code dynamicOrigin}, {@code identity}), or {@code null} when it does not
     * exist (the update then fails on its own). A store failure propagates rather
     * than being read as "nothing stored": silently dropping the fields would turn
     * a transient error into a sub-agent that group cleanup can no longer delete,
     * or an agent whose keys are gone.
     */
    private AgentConfiguration storedCurrentVersion(String id) {
        try {
            IResourceId current = agentStore.getCurrentResourceId(id);
            if (current == null) {
                return null;
            }
            return agentStore.read(id, current.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * The agent's Dream settings name an LLM provider: a restricted one needs an
     * administrator unless the replaced version already had it — see
     * {@link LlmProviderAuthorPolicy}.
     */
    private void requireMayAuthorProvider(AgentConfiguration candidate, AgentConfiguration stored) {
        if (llmProviderAuthorPolicy != null) {
            llmProviderAuthorPolicy.requireMayAuthor(candidate, stored, "agent");
        }
    }

    // Field-injected so the direct constructions in tests keep compiling; null
    // there, which skips the check.
    @Inject
    LlmProviderAuthorPolicy llmProviderAuthorPolicy;

    /**
     * As {@link #storedCurrentVersion}, for a version already resolved — so an
     * update takes its engine-owned fields from the same version it checks and
     * replaces.
     */
    private AgentConfiguration storedVersion(String id, Integer version) {
        try {
            return agentStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public Response createAgent(AgentConfiguration agentConfiguration) {
        checkCredentials(agentConfiguration);
        // Nothing is stored yet, so there is nothing to lower: this only refuses a
        // value that names no algorithm and writes the name the canonical way.
        neverLowerMinimumSignatureAlgorithm(null, agentConfiguration, null);
        validateSecurityFlags(null, agentConfiguration);
        RatingConfigValidator.validate(agentConfiguration);
        HealthConfigValidator.validate(agentConfiguration);
        requireWorkflowsExist(agentConfiguration, null);
        requireMayReference(agentConfiguration, null);
        requireMayAuthorProvider(agentConfiguration, null);
        requireSlackNotifyUse(agentConfiguration);
        // A new agent's identity is not the caller's to declare either: no vault key
        // can exist for an id that does not exist yet, so any key in the body is one
        // whose private half someone else holds. See updateAgent.
        agentConfiguration.setIdentity(null);
        // Nor its dynamicOrigin, for any caller. It names the user whose standalone
        // sub-agent cap counts the agent and the conversation whose end cleanup and
        // teardown_agent delete it, so a body that carried one planted an agent in
        // someone else's quota and cleanup. create_sub_agent's own agents come
        // through here too (AgentSetupService calls this endpoint over the REST
        // loopback, indistinguishable from any other POST) and get their marker
        // in-process afterwards, through IAgentStore.stampDynamicOrigin. Dropped
        // rather than refused, like update, duplicate and import: a client that
        // round-trips a read agent into a create keeps working.
        agentConfiguration.setDynamicOrigin(null);

        // createDocument() because the id and version are what this method needs.
        // NOT because Response.getLocation() is broken for eddi:// URIs — it is not;
        // RestWorkflowStoreCrudTest.duplicateDeepCopyWithParserDictionaries proves it
        // works with the real JAX-RS RuntimeDelegate.
        IResourceId resourceId = restVersionInfo.createDocument(agentConfiguration);
        URI createdUri = RestUtilities.createURI(resourceURI, resourceId.getId(), versionQueryParam, resourceId.getVersion());

        try {
            capabilityRegistryService.register(resourceId.getId(), agentConfiguration);
        } catch (Exception e) {
            log.debugf("Could not register capabilities for new agent: %s", sanitize(e.getMessage()));
        }

        return withKnowledgeBaseNotice(withHealthWarnings(Response.created(createdUri).location(createdUri)
                .header("X-Resource-URI", createdUri.toString()).build(), agentConfiguration), resourceId.getId());
    }

    @Override
    public Response duplicateAgent(String id, Integer version, Boolean deepCopy) {
        // A copy of stored configurations (a deep copy duplicates every workflow and
        // config too): the save-time structure checks only warn.
        return LenientConfigWrite.call(() -> copyAgent(id, version, deepCopy));
    }

    private Response copyAgent(String id, Integer version, Boolean deepCopy) {
        restVersionInfo.requireViewAccess(id);
        // Keep the normalised version: validateParameters maps 0 -> current, and
        // discarding the return value left agentStore.read(id, 0) matching nothing,
        // so the '0 means current' shorthand that PUT and DELETE accept 404'd here.
        version = restVersionInfo.validateParameters(id, version);
        try {
            // Read from the store, not through readAgent: the copy of somebody who may edit
            // the original keeps its credentials; anyone else's comes without them. A
            // marker can only be here if something stored one.
            var copy = StoredCredentials.copyFor(resourceAccessGuard, id, agentStore.read(id, version), AgentConfiguration.class);
            AgentConfiguration agentConfig = copy.document();
            Set<String> droppedNotices = new LinkedHashSet<>(copy.notices());
            RatingConfigValidator.validate(agentConfig);
            HealthConfigValidator.validate(agentConfig);
            requireMayAuthorProvider(agentConfig, null);
            // The copy is an agent a person made, not one create_sub_agent
            // provisioned: it must not inherit the original's provenance.
            agentConfig.setDynamicOrigin(null);
            // Nor the original's identity. Its private keys are in the vault under the
            // ORIGINAL's id, so the copy could never sign with them, and verifiers would
            // take the copy's public keys for the original's. The copy signs once an
            // admin generates a key of its own and turns signing back on.
            agentConfig.setIdentity(null);
            if (agentConfig.getSecurity() != null) {
                agentConfig.getSecurity().setSignInterAgentMessages(false);
            }
            if (!deepCopy && storedCredentialGuard != null) {
                // The copy names the original's workflows; a deep copy gets its own.
                storedCredentialGuard.requireMayCopyShallow(agentConfig);
            }
            if (deepCopy) {
                List<URI> packages = agentConfig.getWorkflows();
                for (int i = 0; i < packages.size(); i++) {
                    URI workflowUri = packages.get(i);
                    IResourceId wfResId = RestUtilities.extractResourceId(workflowUri);
                    Response duplicateResourceResponse = restWorkflowStore.duplicateWorkflow(wfResId.getId(), wfResId.getVersion(), true);
                    URI newResourceLocation = extractCreatedUri(duplicateResourceResponse);
                    if (newResourceLocation == null) {
                        throw new IllegalStateException(String.format(
                                "Could not determine created workflow URI while duplicating workflow '%s' (id=%s, version=%s); response status=%s",
                                workflowUri, wfResId.getId(), wfResId.getVersion(), duplicateResourceResponse.getStatus()));
                    }
                    packages.set(i, newResourceLocation);
                    droppedNotices.addAll(StoredCredentials.noticesOf(duplicateResourceResponse));
                }
            }

            IResourceId newAgentId = restVersionInfo.createDocument(agentConfig);
            URI createdUri = RestUtilities.createURI(resourceURI, newAgentId.getId(), versionQueryParam, newAgentId.getVersion());
            createDocumentDescriptorForDuplicate(documentDescriptorStore, resourceAccessGuard, id, version, createdUri);

            Response created = Response.created(createdUri).location(createdUri)
                    .header("X-Resource-URI", createdUri.toString()).build();
            return StoredCredentials.withDroppedNotice(created, droppedNotices);
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Extracts the created resource URI from a create/duplicate response.
     *
     * <p>
     * {@code getLocation()} is the answer, and it works fine for {@code eddi://}
     * URIs — contrary to what the comments here used to claim, and as
     * {@code RestWorkflowStoreCrudTest.duplicateDeepCopyWithParserDictionaries}
     * shows against the real JAX-RS {@code RuntimeDelegate}. Every production
     * caller reaches this with a {@code Response} built by
     * {@code RestWorkflowStore.duplicateWorkflow}, which sets it.
     * </p>
     *
     * <p>
     * The header and entity fallbacks are kept as defence for a response built
     * without a {@code Location} — they cost nothing and this runs on a path that
     * creates resources before it needs the answer — but they are not a workaround
     * for a broken JAX-RS, and nothing should be written to depend on them. Note
     * {@code RestImportService} is NOT such a caller: it uses direct CDI store
     * calls, so no proxy ever strips anything from its responses.
     * </p>
     */
    private URI extractCreatedUri(Response response) {
        URI location = response.getLocation();
        if (location != null)
            return location;

        String header = response.getHeaderString("X-Resource-URI");
        if (header != null && !header.isBlank())
            return URI.create(header);

        if (response.hasEntity()) {
            Object entity = response.getEntity();
            if (entity instanceof String s && !s.isBlank()) {
                try {
                    return URI.create(s);
                } catch (Exception ignored) {
                    /* not a URI */ }
            }
        }
        return null;
    }

    @Override
    public Response deleteAgent(String id, Integer version, Boolean permanent, Boolean cascade, Boolean endAllActiveConversations) {
        // Before the cascade, not after — see RestVersionInfo.requireOwnAccess.
        restVersionInfo.requireOwnAccess(id);

        // Resolve '0' to the current version up front. restVersionInfo.delete() does
        // it too, but only at the very END — so with ?version=0 the cascade read
        // version 0, found nothing, and skipped itself with a WARN while the delete
        // went through: cascade=true silently did not cascade.
        version = restVersionInfo.validateParameters(id, version);

        // Read BEFORE the delete — afterwards there is no row at all to ask whether
        // this Agent had signing key material to clean out of the vault, nor which
        // rotated versions it declares. Only asked on the permanent path; see the
        // vault cleanup below for why. null means "no key material".
        List<Integer> signingKeyVersions = Boolean.TRUE.equals(permanent) ? signingKeyVersions(id, version) : null;

        // Collected BEFORE the delete for the same reason: the deployment records are
        // removed below, and afterwards nothing names the versions still running.
        LiveDeployments discovered = liveDeploymentsOf(id);
        List<DeploymentInfo> liveDeployments = discovered.deployments();
        // A version the discovery could not see would be neither checked for open
        // conversations below nor undeployed after the delete: refuse (503) instead.
        if (inUseGuard != null) {
            inUseGuard.requireCompleteDeploymentDiscovery(id, discovered.complete());
        }

        // 409 while a deployed version has active conversations, as undeploy does —
        // unless endAllActiveConversations=true. Only counted here: nothing is ended
        // until the agent is deleted.
        boolean endConversations = Boolean.TRUE.equals(endAllActiveConversations);
        if (inUseGuard != null) {
            inUseGuard.requireNoOpenConversations(id, liveDeployments.stream().map(DeploymentInfo::getAgentVersion).distinct().toList(),
                    endConversations);
        }

        // DECIDED before the delete, EXECUTED after it — the same split, and for the
        // same reason, as RestWorkflowStore.deleteWorkflow.
        //
        // isCurrentVersion() is a check-then-act. A concurrent update committing
        // between it and restVersionInfo.delete() — a PUT, or the 10-second
        // deployment sweep touching this Agent — left the schedules deleted and every
        // exclusively owned workflow (plus, through deleteWorkflow's own cascade, its
        // extensions) torn down while the delete answered 409 "nothing was deleted":
        // the live Agent kept its config and lost everything it pointed at, and the
        // 409 contract IRestAgentStore documents was false on this path. The store's
        // own delete is version-checked (HistorizedResourceStore.delete raises
        // ResourceModifiedException), so making it the gate means an Agent that moved
        // on raises before anything it references has been touched.
        //
        // Deciding first is what keeps the reference guard honest: the "> 1" below
        // counts this Agent among a workflow's referrers, which it only is while it
        // still exists.
        List<IResourceId> cascadeTargets = cascade && isCurrentVersion(id, version) ? planCascade(id, version) : null;

        Response response = restVersionInfo.delete(id, version, permanent);

        // Ending users' conversations cannot be undone, so it comes after the one step
        // that can still refuse: the version-checked delete above. Ended before it, an
        // update of the agent committing in between left the delete answering 409 with
        // the conversations gone. From here on no version can be added, so the versions
        // are fixed; one deployed since the check above is found by looking again.
        if (endConversations && inUseGuard != null) {
            LiveDeployments now = withDeploymentsMadeSince(id, liveDeployments);
            liveDeployments = now.deployments();
            boolean mayBeLeftOpen = !now.complete();
            if (mayBeLeftOpen) {
                // Unlike before the delete, no reason to refuse: the agent is gone. But a
                // version nobody saw may have conversations nobody will end.
                log.errorf("Agent %s was deleted, but its deployments could not be listed again: open conversations of a version"
                        + " deployed while the delete ran are not ended", sanitize(id));
            }
            try {
                inUseGuard.endOpenConversations(id, liveDeployments.stream().map(DeploymentInfo::getAgentVersion).distinct().toList());
            } catch (RuntimeException e) {
                // The agent is gone: its deployments, schedules and records must still go,
                // and the caller is told what is left.
                log.errorf(e, "Agent %s was deleted, but not all of its open conversations could be ended", sanitize(id));
                mayBeLeftOpen = true;
            }
            if (mayBeLeftOpen) {
                response = Response.fromResponse(response).header(CONVERSATIONS_LEFT_OPEN_HEADER, "true").build();
            }
        }

        // After the delete, which throws on a stale or unknown version: a refused
        // delete must leave a running Agent running.
        undeployLiveDeployments(id, liveDeployments);

        // undeployAgent drops cached versions only for deployments that were live. A
        // permanent delete with none must still drop them, or a version of the deleted
        // agent stays readable from the cache (CWE-636: an audit entry signed with a
        // key
        // revoked later would verify VALID).
        if (Boolean.TRUE.equals(permanent)) {
            try {
                agentFactory.invalidateAgentCaches(id);
            } catch (Exception e) {
                log.warnf("Failed to drop cached versions of permanently deleted Agent %s: %s", sanitize(id), sanitize(e.getMessage()));
            }
        }

        if (cascadeTargets != null) {
            try {
                int deletedSchedules = scheduleStore.deleteSchedulesByAgentId(id);
                if (deletedSchedules > 0) {
                    log.infof("Cascade-deleted %d schedule(s) for Agent %s", deletedSchedules, sanitize(id));
                }
            } catch (Exception e) {
                log.warnf("Failed to cascade-delete schedules for Agent %s: %s", sanitize(id), sanitize(e.getMessage()));
            }

            for (IResourceId target : cascadeTargets) {
                if (stillReferencedAfterAgentDelete(target)) {
                    continue;
                }
                // stillReferencedAfterAgentDelete sees current agent versions only. A
                // DEPLOYED older version of another agent that lists the workflow pins it
                // too: ask the in-use guard, which counts those, leaving out this agent.
                if (inUseGuard != null && inUseGuard.workflowUsedByOtherAgents(target.getId(), target.getVersion(), id)) {
                    log.infof("Skipping cascade-delete of package %s (v%d) — another agent version still uses it", sanitize(target.getId()),
                            target.getVersion());
                    continue;
                }
                try {
                    // NEVER permanent down a cascade, whatever the request asked for.
                    // The guard in planCascade answers a VERSION-scoped question ("who
                    // references W?version=2?") while permanent=true performs an
                    // ID-scoped delete — deleteAllPermanently drops every version and
                    // every history row. Soft-deleting the current version keeps the two
                    // scopes in agreement; permanently removing a shared resource stays
                    // an explicit, non-cascading request against that resource.
                    // In the cascade's scope: the agent that named this workflow is gone by
                    // now while its deployment records are not, so the guard leaves it out.
                    // The guard still runs for the workflow and for every configuration
                    // its cascade deletes, so a configuration a deployed version of another
                    // agent still uses through an older workflow version is kept (and
                    // counted in X-Cascade-Skipped).
                    ResourceInUseGuard.callInAgentCascade(id,
                            () -> restWorkflowStore.deleteWorkflow(target.getId(), target.getVersion(), false, true));
                    log.infof("Cascade-deleted package %s (v%d) for Agent %s", sanitize(target.getId()), target.getVersion(),
                            sanitize(id));
                } catch (Exception e) {
                    log.warnf("Failed to cascade-delete package %s: %s", sanitize(target.getId()), sanitize(e.getMessage()));
                }
            }
        }

        // Deliberately after the delete, which throws on a stale or unknown version.
        // Clearing first would strip a still-live Agent of the capabilities that
        // capabilityMatch rules and A2A discovery route on, with no error anywhere.
        capabilityRegistryService.unregister(id);

        // Same reason: only once the delete went through. Never throws.
        if (healthCleanup != null && healthCleanup.isResolvable()) {
            healthCleanup.get().agentDeleted(id, Boolean.TRUE.equals(permanent));
        }

        // Permanent deletes ONLY, and only for Agents that actually declare key
        // material.
        //
        // Deleting an Agent used to leave its Ed25519 private key in the vault
        // forever — nothing else ever removes it, and the entry outlives the config
        // that documented what it was for. But destroying it is irreversible in a way
        // the config itself is not: a private key that is gone cannot be recreated
        // (createSigningKey makes a NEW one), and an Agent restored from a ZIP backup
        // would come back with a public key whose private half no longer exists —
        // unable to sign until an admin generates it a new key. A soft delete is the
        // deliberately recoverable path and must stay
        // recoverable, by the same rule the cascade above follows: destroying shared
        // or unrecreatable material is an explicit request, never a side effect.
        // The residual leak (soft-delete then never purge) is the recoverable failure
        // of the two.
        if (signingKeyVersions != null) {
            // Bounded BY the declared versions rather than a blind 1..100 sweep — but
            // not narrowed to exactly them: a rotation whose follow-up config write
            // failed leaves a vault entry that no keys[] entry names. See
            // AgentSigningService.versionsToSweep.
            agentSigningService.deleteKeyPair(defaultTenantId, id, signingKeyVersions);
        }

        // Permanent deletes ONLY, by the rule above: a soft delete can be undone, and
        // the restored Agent must still be granted what it was granted. A permanent one
        // cannot, and its id left on a secret's allowedAgents is a grant to nobody that
        // reads as a grant to someone — every replaced Platform Operator used to leave
        // one behind. Never widens a grant; see VaultGrantService.revokeDeletedAgent.
        if (Boolean.TRUE.equals(permanent) && vaultGrantService != null) {
            try {
                vaultGrantService.revokeDeletedAgent(id, resourceAccessGuard.currentPrincipal());
            } catch (Exception e) {
                log.warnf("Failed to remove permanently deleted Agent %s from vault grants: %s", sanitize(id), sanitize(e.getMessage()));
            }
        }

        // A record left behind makes the runtime retry a
        // doomed redeploy on every startup.
        try {
            int deletedDeployments = deploymentStore.deleteDeploymentInfos(id);
            if (deletedDeployments > 0) {
                log.infof("Cascade-deleted %d deployment record(s) for Agent %s", deletedDeployments, sanitize(id));
            }
        } catch (Exception e) {
            log.warnf("Failed to delete deployment record(s) for Agent %s: %s", sanitize(id), sanitize(e.getMessage()));
        }

        return response;
    }

    /**
     * {@code known} and every deployment of {@code id} made since it was read. One
     * that cannot be listed now is no reason to fail, the agent is deleted already;
     * the result then says it is not complete.
     */
    private LiveDeployments withDeploymentsMadeSince(String id, List<DeploymentInfo> known) {
        List<DeploymentInfo> all = new ArrayList<>(known);
        LiveDeployments current = liveDeploymentsOf(id);
        for (DeploymentInfo now : current.deployments()) {
            if (known.stream().noneMatch(seen -> seen.getEnvironment() == now.getEnvironment()
                    && Objects.equals(seen.getAgentVersion(), now.getAgentVersion()))) {
                all.add(now);
            }
        }
        return new LiveDeployments(all, current.complete());
    }

    /**
     * Every deployment of {@code id} that is still live, from the deployment
     * records and from the runtime itself.
     * <p>
     * Deleting an Agent removed its deployment records but never undeployed it, so
     * a deleted Agent kept answering in its environment until the process restarted
     * — and nothing could stop it, because every undeploy path starts by reading
     * the configuration that was just deleted. The runtime is asked as well as the
     * records because a version can be running without a record (a record write
     * that failed, or one a previous delete already removed).
     */
    private LiveDeployments liveDeploymentsOf(String id) {
        List<DeploymentInfo> live = new ArrayList<>();
        boolean complete = true;
        try {
            for (DeploymentInfo info : deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)) {
                if (id.equals(info.getAgentId())) {
                    live.add(info);
                }
            }
        } catch (Exception e) {
            complete = false;
            log.warnf("Could not read deployment records for Agent %s before deleting it: %s", sanitize(id), sanitize(e.getMessage()));
        }
        for (Deployment.Environment environment : Deployment.Environment.values()) {
            try {
                for (IAgent agent : agentFactory.getAllDeployedAgents(environment)) {
                    if (id.equals(agent.getAgentId()) && live.stream().noneMatch(
                            info -> info.getEnvironment() == environment && Objects.equals(info.getAgentVersion(), agent.getAgentVersion()))) {
                        DeploymentInfo info = new DeploymentInfo();
                        info.setAgentId(id);
                        info.setAgentVersion(agent.getAgentVersion());
                        info.setEnvironment(environment);
                        info.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
                        live.add(info);
                    }
                }
            } catch (Exception e) {
                complete = false;
                log.warnf("Could not list running Agents in %s before deleting Agent %s: %s", environment, sanitize(id), sanitize(e.getMessage()));
            }
        }
        return new LiveDeployments(live, complete);
    }

    /**
     * The live deployments of an agent, and whether every source answered: false
     * when the deployment records or an environment's runtime could not be read, so
     * versions may be missing.
     */
    private record LiveDeployments(List<DeploymentInfo> deployments, boolean complete) {
    }

    private void undeployLiveDeployments(String id, List<DeploymentInfo> liveDeployments) {
        for (DeploymentInfo info : liveDeployments) {
            try {
                agentFactory.undeployAgent(info.getEnvironment(), id, info.getAgentVersion());
                log.infof("Undeployed Agent %s v%d from %s because the Agent was deleted", sanitize(id), info.getAgentVersion(),
                        info.getEnvironment());
            } catch (Exception e) {
                log.warnf("Failed to undeploy deleted Agent %s v%d from %s: %s", sanitize(id), info.getAgentVersion(), info.getEnvironment(),
                        sanitize(e.getMessage()));
            }
        }
    }

    /**
     * Rejects a create or update that names a workflow which does not exist.
     * <p>
     * {@code AgentStore} checks the shape of each URI; this checks that it
     * resolves. Accepting a dangling reference with 201 moved the failure to deploy
     * time, where it surfaced as an opaque deployment ERROR with nothing pointing
     * back at the typo. It lives here rather than in the store because ZIP import
     * and sync write through the store directly, after creating the workflows they
     * reference.
     * <p>
     * The lookup goes through the access-guarded REST store on purpose: pointing an
     * agent at a workflow the caller cannot view is refused (403) rather than
     * accepted — assembling an agent from someone else's private workflow is not a
     * reference the caller is entitled to make.
     * <p>
     * A reference the replaced version already has, at the same version, is kept
     * without that access, as {@code RestWorkflowStore} keeps one: it grants
     * nothing new, and refusing it blocked every save of an agent whose workflow's
     * owner had narrowed a share.
     */
    private void requireWorkflowsExist(AgentConfiguration agentConfiguration, AgentConfiguration replaced) {
        List<URI> workflows = agentConfiguration.getWorkflows();
        if (workflows == null) {
            return;
        }
        List<URI> carriedOver = replaced == null || replaced.getWorkflows() == null ? List.of() : replaced.getWorkflows();
        for (URI workflowUri : workflows) {
            IResourceId resourceId = workflowUri == null ? null : validateUri(workflowUri.toString());
            if (resourceId == null) {
                // Malformed: AgentStore rejects it with the precise message.
                continue;
            }
            if (carriedOver.contains(workflowUri) && !resourceAccessGuard.hasAccess(resourceId.getId(), AccessLevel.VIEW)) {
                continue;
            }
            try {
                restWorkflowStore.readWorkflow(resourceId.getId(), resourceId.getVersion());
            } catch (Exception e) {
                if (e instanceof IResourceStore.ResourceNotFoundException || e instanceof NotFoundException) {
                    throw new BadRequestException(Response.status(BAD_REQUEST).type(MediaType.TEXT_PLAIN)
                            .entity("workflows references a workflow that does not exist: " + workflowUri).build());
                }
                throw sneakyThrow(e);
            }
        }
    }

    /**
     * Refuses an agent naming a workflow that reaches a configuration whose stored
     * plaintext credential the caller may not use, see
     * {@link StoredCredentialGuard}. Workflows the replaced version names are
     * carried over.
     */
    private void requireMayReference(AgentConfiguration agentConfiguration, AgentConfiguration replaced) {
        if (storedCredentialGuard != null) {
            storedCredentialGuard.requireMayReference(agentConfiguration, replaced);
        }
    }

    /**
     * Re-asks "does any Agent still reference this workflow?" immediately before
     * the irreversible cascade delete.
     *
     * <p>
     * {@link #planCascade} answers that question BEFORE this Agent is deleted — it
     * has to, so this Agent still counts among the referrers — and an Agent
     * created, or re-pointed at this workflow, in the window between the two would
     * then have its newly shared workflow (and, through {@code deleteWorkflow}'s
     * own cascade, that workflow's extensions) torn down underneath it. This Agent
     * is gone by the time this runs, so the honest expectation is ZERO referrers
     * rather than the {@code > 1} the plan phase used: the reverse lookup drops a
     * soft-deleted or erased referrer (see
     * {@code AbstractResourceStore.isStaleReference}).
     * </p>
     *
     * <p>
     * It narrows the window to the instants between this query and the delete
     * rather than closing it, and FAILS CLOSED — a lookup that cannot answer is not
     * a licence to delete.
     * </p>
     *
     * @return true when the workflow must NOT be cascade-deleted
     */
    private boolean stillReferencedAfterAgentDelete(IResourceId target) {
        List<DocumentDescriptor> referencingAgents;
        try {
            referencingAgents = agentStore.getAgentDescriptorsContainingWorkflow(target.getId(), target.getVersion(), true);
        } catch (Exception e) {
            log.warnf("Re-check of package %s after the Agent delete failed — NOT cascade-deleting it: %s",
                    sanitize(target.getId()), sanitize(e.getMessage()));
            return true;
        }
        if (referencingAgents == null) {
            log.warnf("Re-check of package %s after the Agent delete returned no answer — NOT cascade-deleting it",
                    sanitize(target.getId()));
            return true;
        }
        if (!referencingAgents.isEmpty()) {
            log.infof("Skipping cascade-delete of package %s (v%d) — it became referenced by %d Agent(s) after the cascade was planned",
                    sanitize(target.getId()), target.getVersion(), referencingAgents.size());
            return true;
        }
        return false;
    }

    /**
     * Decides — before the Agent is deleted — which of its workflows the cascade
     * may remove.
     *
     * <p>
     * Deciding and deleting are separate steps so the reference guard still counts
     * this Agent among the referrers (hence {@code > 1}) while the Agent itself is
     * deleted first; see {@link #deleteAgent}.
     * </p>
     *
     * @return the workflows to delete, addressed at their CURRENT version — never
     *         null, so "nothing to cascade" and "no cascade requested" stay
     *         distinct at the call site
     */
    private List<IResourceId> planCascade(String id, Integer version) {
        List<IResourceId> targets = new ArrayList<>();
        try {
            AgentConfiguration agentConfig = agentStore.read(id, version);
            for (URI workflowUri : agentConfig.getWorkflows()) {
                IResourceId pinned = RestUtilities.extractResourceId(workflowUri);
                try {
                    // Resolve the reference to the version that EXISTS. An agent's
                    // workflow reference is version-pinned and is NOT re-pointed when the
                    // workflow is edited, so an agent pinning W?version=1 while W is at v2
                    // is the normal state. Against the pinned version both steps here were
                    // wrong at once: the reference check asked who else pins a version
                    // nobody may still pin, and deleteWorkflow's own isCurrentVersion()
                    // then answered 409 — swallowed as a bare WARN. cascade=true
                    // consequently deleted nothing for any workflow that had ever been
                    // edited.
                    IResourceId target = restWorkflowStore.getCurrentResourceId(pinned.getId());

                    // includePreviousVersions=true, starting from the CURRENT version:
                    // the reverse lookup walks that version down to 1, so an agent still
                    // pinning an older version protects the workflow, and there is no
                    // newer version above for the walk to miss.
                    var referencingAgents = agentStore.getAgentDescriptorsContainingWorkflow(target.getId(), target.getVersion(), true);
                    if (referencingAgents.size() > 1) {
                        log.infof("Skipping cascade-delete of package %s (v%d) — still referenced by %d other agent(s)",
                                sanitize(target.getId()), target.getVersion(), referencingAgents.size() - 1);
                        continue;
                    }
                    targets.add(target);
                } catch (IResourceStore.ResourceNotFoundException e) {
                    log.infof("Skipping cascade-delete of package %s — it has no live version left", sanitize(pinned.getId()));
                } catch (Exception e) {
                    // FAIL CLOSED per workflow, exactly as the workflow store's own
                    // cascade does: a reference check that cannot answer is not a licence
                    // to delete, and letting the throwable out here would abort the whole
                    // request before the Agent itself had been deleted.
                    log.warnf("Failed to plan cascade-delete of package %s: %s", sanitize(pinned.getId()), sanitize(e.getMessage()));
                }
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            log.warnf("Agent %s (v%d) not found for cascade — deleting Agent only", sanitize(id), version);
        } catch (IResourceStore.ResourceStoreException e) {
            log.warnf("Error reading Agent %s for cascade: %s", sanitize(id), sanitize(e.getMessage()));
        }
        return targets;
    }

    /**
     * The rotated signing key versions this Agent declares, or {@code null} when it
     * declares no key material at all and its deletion has no vault entry to clean
     * up.
     *
     * <p>
     * Read through {@code readIncludingDeleted}, NOT {@code read}.
     * {@code HistorizedResourceStore.read} throws {@code ResourceNotFoundException}
     * for a history row flagged deleted — that is, for every soft-deleted Agent —
     * and "soft-delete first, then purge with {@code permanent=true}" is exactly
     * the two-step flow {@link #isCurrentVersion} documents as ordinary. On that
     * flow the probe therefore answered "no key material", {@code deleteKeyPair}
     * never ran, and the Ed25519 private key stayed in the vault after the config
     * and its whole history had been erased: the leak this cleanup exists to close,
     * surviving on the only recommended path to closing it.
     * </p>
     *
     * <p>
     * An empty list means "key material, but no rotated versions" — the legacy
     * unversioned key — and is deliberately distinct from {@code null}.
     * </p>
     *
     * <p>
     * Best-effort: an unreadable Agent reports {@code null}. Failing the delete
     * because the key-cleanup probe could not run would be the wrong trade — a
     * leaked vault entry is recoverable, a config that cannot be deleted is not.
     * </p>
     */
    private List<Integer> signingKeyVersions(String id, Integer version) {
        try {
            AgentConfiguration config = agentStore.readIncludingDeleted(id, version);
            var identity = config == null ? null : config.getIdentity();
            if (identity == null) {
                return null;
            }
            boolean hasLegacyKey = identity.getPublicKey() != null && !identity.getPublicKey().isBlank();
            List<AgentPublicKey> keys = identity.getKeys();
            boolean hasRotatedKeys = keys != null && !keys.isEmpty();
            if (!hasLegacyKey && !hasRotatedKeys) {
                return null;
            }
            return hasRotatedKeys ? keys.stream().map(AgentPublicKey::version).toList() : List.of();
        } catch (Exception e) {
            // Every remaining failure mode reports "no key material", deliberately:
            // not found, store unreachable, a document that will not deserialize. The
            // alternative is failing the delete on a probe, and a leaked vault entry
            // is recoverable where a config that cannot be deleted is not.
            log.debugf("Could not read Agent %s (v%s) to check for signing key material: %s", sanitize(id), version,
                    sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Whether {@code version} is the Agent's live version, i.e. whether a cascade
     * addressed at it may run.
     *
     * <p>
     * The cascade tears down schedules and workflows <em>before</em>
     * {@code restVersionInfo.delete()} — the only place the version is checked —
     * has run. {@code agentStore.read(id, staleVersion)} succeeds through the
     * history fallback, so {@code DELETE ?version=1&cascade=true} against an Agent
     * that is at v2 (a stale browser tab, an optimistic-lock race) deleted v1's
     * workflows and schedules and only then answered 409: the live Agent kept its
     * config and lost everything it pointed at. So a stale version is refused here,
     * with nothing touched.
     * </p>
     *
     * @return true when the versions match; false when the Agent has no live
     *         version at all (already soft-deleted — the cascade is skipped so a
     *         {@code permanent=true} purge of the remaining history still works)
     * @throws WebApplicationException
     *             409, carrying the current resource URI, when the Agent is live at
     *             a different version
     */
    private boolean isCurrentVersion(String id, Integer version) {
        IResourceId current;
        try {
            current = agentStore.getCurrentResourceId(id);
        } catch (IResourceStore.ResourceNotFoundException e) {
            // No current row at all: the Agent is already soft-deleted. Skip the
            // cascade — nothing live is left to protect — and let the delete below
            // purge the remaining history. Dereferencing the missing id instead would
            // NPE partway through a destructive operation.
            return false;
        }

        if (!current.getVersion().equals(version)) {
            throw RestUtilities.createConflictException(resourceURI, current);
        }
        return true;
    }

    @Override
    public String getResourceURI() {
        return restVersionInfo.getResourceURI();
    }

    @Override
    public void requireCurrentVersionAccess(String id) {
        restVersionInfo.requireViewAccess(id);
    }

    @Override
    public IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return agentStore.getCurrentResourceId(id);
    }

    /**
     * Every check {@link #updateAgent} — here and in {@code AgentStore.update} —
     * applies to an agent's own settings, as opposed to its workflow list, other
     * than the signing check: {@code ratingConfig}, {@code healthConfig}, the HITL
     * config, the Dream settings, the continuation bounds and the presentation
     * blocks. Whether {@code signInterAgentMessages} can stay on depends on the
     * target's own keys, so {@code UpgradeExecutor} turns it off with a warning
     * instead ({@link #signingKeyProblem(String)}).
     * <p>
     * An upgrade or a sync ({@code UpgradeExecutor}) writes snippets, extensions
     * and workflows before the agent, so it runs these on the settings it is about
     * to adopt before its first write. Otherwise a refusal came only at the agent
     * update, wrapped into a 500, with everything before it left in place.
     *
     * @throws BadRequestException
     *             naming the offending field
     */
    public static void validateSettings(AgentConfiguration config) {
        RatingConfigValidator.validate(config);
        HealthConfigValidator.validate(config);
        try {
            AgentStore.validateSettings(config);
        } catch (IllegalArgumentException e) {
            // A 400 like the one IllegalArgumentExceptionMapper gives the update.
            throw new BadRequestException(e.getMessage(), ErrorResponses.badRequest(e.getMessage()));
        }
    }

    @Override
    public Response createSigningKey(String id, Integer version, String algorithmName) {
        restVersionInfo.requireEditAccess(id);
        version = restVersionInfo.validateParameters(id, version);
        // Absent is the default. A value that names no algorithm is refused rather
        // than read as the default: the caller asked for something, and another
        // algorithm in its place would be a choice nobody made.
        SignatureAlgorithm algorithm = SignatureAlgorithm.DEFAULT_FOR_NEW_KEYS;
        if (algorithmName != null && !algorithmName.isBlank()) {
            algorithm = SignatureAlgorithm.parse(algorithmName);
            if (algorithm == null) {
                throw new BadRequestException("algorithm '" + algorithmName + "' is not one of " + SignatureAlgorithm.ids() + ".");
            }
        }
        // Refused BEFORE the vault is touched. The next key version is computed from
        // the configuration read here, so a stale one would number the new key from
        // an outdated list.
        AgentConfiguration config = currentVersionForKeyChange(id, version);

        var identity = config.getIdentity() != null ? config.getIdentity() : new AgentConfiguration.AgentIdentity();
        refuseWeakerKey(config, identity, algorithm);
        int previousVersion = identity.signingKeyVersion();
        int nextVersion = previousVersion + 1;
        if (nextVersion > AgentPublicKey.MAX_VERSION) {
            throw new ClientErrorException("Agent " + id + " has used every signing key version up to " + AgentPublicKey.MAX_VERSION
                    + "; no further key can be generated for it.", Response.Status.CONFLICT);
        }
        AgentSigningService.GeneratedKey generated;
        try {
            generated = agentSigningService.generateKey(defaultTenantId, id, nextVersion, algorithm);
        } catch (AgentSigningService.AgentSigningException e) {
            log.warnf("Could not generate a signing key for Agent %s: %s", sanitize(id), sanitize(e.getMessage()));
            throw vaultUnavailable("Could not generate a signing key: " + e.getMessage());
        }

        // Older keys stay declared: entries they signed are verified by the exact
        // version they name, and only the newest key signs from now on. The key this
        // one replaces gets an expiry, a grace ahead so that an entry signed on a node
        // whose clock runs slightly ahead is still inside it. Hygiene, not a defence:
        // the window is checked at a time the signer chooses, so only superseding or
        // revoking the old key stops whoever holds it.
        AgentPublicKey key = AgentPublicKey.createCurrent(generated.version(), generated.publicKeyB64(), algorithm);
        long replacedUntil = key.validFromMs() + agentSigningService.retiredKeyGraceMs();
        List<AgentPublicKey> keys = new ArrayList<>();
        for (AgentPublicKey declared : identity.getKeys() != null ? identity.getKeys() : List.<AgentPublicKey>of()) {
            boolean replaced = previousVersion > 0 && declared.version() == previousVersion && !declared.revoked()
                    && declared.validUntilMs() == 0;
            keys.add(replaced ? declared.withExpiry(replacedUntil) : declared);
        }
        keys.add(key);
        identity.setKeys(keys);
        config.setIdentity(identity);
        Integer newVersion;
        try {
            newVersion = agentStore.update(id, version, config, true);
        } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            // Refused before anything was written: nothing declares the stored key, so
            // take it back out of the vault.
            agentSigningService.discardKey(defaultTenantId, id, generated.version());
            throw sneakyThrow(e);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // The outcome is unknown: a socket error or a lost commit acknowledgement can
            // arrive AFTER the write was applied. Discarding the key then would leave an
            // agent that declares a key its vault no longer holds — it could not sign,
            // and every later save would be refused — so look before discarding.
            newVersion = versionIfSaved(id, "Saving signing key v" + key.version(), saved -> declaresKey(saved, key), e);
            if (newVersion == null) {
                agentSigningService.discardKey(defaultTenantId, id, generated.version());
                throw sneakyThrow(e);
            }
        }
        advanceDescriptor(id, version, newVersion);
        log.infof("Generated %s signing key v%d for Agent %s (now at version %d)", algorithm.id(), generated.version(), sanitize(id),
                newVersion);
        // A key change is a moment to look again at keys superseded earlier whose
        // private half had to wait for a deployed version to stop signing with them.
        retiredSigningKeys.discardUnused(id);
        return keyChangeResponse(id, newVersion, key);
    }

    /**
     * Refuses a new key of {@code algorithm} that would downgrade the agent: weaker
     * than the minimum signature algorithm in force for it, or weaker than its
     * newest key. Without this a single weaker key generation would quietly move an
     * agent that had reached ML-DSA back, since the newest key is the one that
     * signs. The newest key's strength is read from the key itself; a revoked or
     * superseded newest key still counts, because its algorithm is what the agent
     * had reached.
     *
     * @throws BadRequestException
     *             naming the weakest algorithm that is accepted
     */
    private void refuseWeakerKey(AgentConfiguration config, AgentConfiguration.AgentIdentity identity, SignatureAlgorithm algorithm) {
        SignatureAlgorithm floor = agentSigningService.effectiveFloor(config);
        if (floor != null && !algorithm.atLeast(floor)) {
            throw new BadRequestException("A " + algorithm.id() + " key is weaker than this agent's minimum signature algorithm, "
                    + floor.id() + " (security.minimumSignatureAlgorithm, or the deployment's eddi.agents.signing.minimum-algorithm)."
                    + " Generate it with ?algorithm=" + floor.id() + " or stronger.");
        }
        int newestVersion = identity.signingKeyVersion();
        SignatureAlgorithm newest = agentSigningService.algorithmOf(identity.getKeyForVersion(newestVersion));
        if (newest != null && !algorithm.atLeast(newest)) {
            throw new BadRequestException("A " + algorithm.id() + " key is weaker than this agent's newest key ("
                    + (newestVersion > 0 ? "v" + newestVersion : "the legacy key") + ", " + newest.id() + "): the newest key is the one"
                    + " that signs, so this would downgrade the agent. Generate it with ?algorithm=" + newest.id() + " or stronger.");
        }
    }

    @Override
    public Response supersedeSigningKey(String id, Integer keyVersion, Integer version) {
        restVersionInfo.requireEditAccess(id);
        version = restVersionInfo.validateParameters(id, version);
        if (keyVersion == null) {
            throw new BadRequestException("keyVersion is required");
        }
        AgentConfiguration config = currentVersionForKeyChange(id, version);
        var identity = config.getIdentity();
        String notDeclared = "Agent " + id + " declares no signing key v" + keyVersion
                + (keyVersion == 0 ? " and no legacy signing key (identity.publicKey)" : "");
        if (identity == null) {
            throw new NotFoundException(notDeclared);
        }
        boolean legacy = keyVersion == 0 && identity.getPublicKey() != null && !identity.getPublicKey().isBlank();
        List<AgentPublicKey> keys = identity.getKeys() != null ? identity.getKeys() : List.of();
        List<AgentPublicKey> entries = keys.stream().filter(k -> k.version() == keyVersion).toList();
        if (!legacy && entries.isEmpty()) {
            throw new NotFoundException(notDeclared);
        }
        // A revoked key is trusted for nothing, and stays that way: superseding it
        // would make what it signed read as old evidence instead.
        if (entries.stream().anyMatch(AgentPublicKey::revoked)) {
            throw new ClientErrorException("Signing key v" + keyVersion + " of agent " + id + " is revoked. A revoked key is trusted for"
                    + " nothing, whenever it signed, and cannot be superseded.", Response.Status.CONFLICT);
        }
        long now = System.currentTimeMillis();
        boolean alreadySuperseded = (!legacy || identity.getPublicKeySupersededAtMs() != null)
                && entries.stream().allMatch(AgentPublicKey::superseded);
        if (alreadySuperseded) {
            // Nothing to write, and the answer names the version that says so. The
            // delete of its private half is deferred while a deployed version signs
            // with it, so calling again is how it is retried.
            retiredSigningKeys.discardUnused(id);
            return keyChangeResponse(id, version, supersededEntry(identity, keyVersion, legacy, entries));
        }
        requireNewerCurrentKey(id, identity, keyVersion, now);

        // Every entry of that version, as for revocation. The window is closed too,
        // a grace ahead: live verification reads the supersession from here whatever
        // an entry claims, and the expiry says the same to anything that reads only
        // windows.
        long until = now + agentSigningService.retiredKeyGraceMs();
        identity.setKeys(keys.stream().map(k -> {
            if (k.version() != keyVersion) {
                return k;
            }
            AgentPublicKey superseded = k.supersede(now);
            return superseded.validUntilMs() == 0 ? superseded.withExpiry(until) : superseded;
        }).toList());
        if (legacy && identity.getPublicKeySupersededAtMs() == null) {
            identity.setPublicKeySupersededAtMs(now);
        }
        AgentPublicKey answer = supersededEntry(identity, keyVersion, legacy, identity.getKeys().stream().filter(k -> k.version() == keyVersion)
                .toList());

        Integer newVersion;
        try {
            newVersion = agentStore.update(id, version, config, true);
        } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // The outcome is unknown, as when generating or revoking a key.
            newVersion = versionIfSaved(id, "Superseding signing key v" + keyVersion,
                    saved -> saved.getIdentity() != null && saved.getIdentity().supersededAtMs(keyVersion) != null, e);
            if (newVersion == null) {
                throw sneakyThrow(e);
            }
        }
        advanceDescriptor(id, version, newVersion);
        // After the configuration that says so is written, and only for keys no
        // deployed version signs with: see RetiredSigningKeys.
        Set<Integer> discarded = retiredSigningKeys.discardUnused(id);
        log.infof("Superseded signing key v%d of Agent %s (now at version %d); its private key %s", keyVersion, sanitize(id), newVersion,
                discarded.contains(keyVersion)
                        ? "was deleted from the vault"
                        : "stays in the vault until no deployed version signs with it");
        return keyChangeResponse(id, newVersion, answer);
    }

    /**
     * Refuses to supersede key {@code keyVersion} unless a newer key is current:
     * the key the agent signs with (its highest version) is newer, not revoked, not
     * superseded, inside its validity window, and its private half is in the vault
     * and matches. Otherwise superseding would leave an agent that can sign with
     * nothing: the old key retired, the new one unusable.
     *
     * @throws ClientErrorException
     *             409, naming what is wrong with the newer key
     * @throws WebApplicationException
     *             503, if the vault could not answer
     */
    private void requireNewerCurrentKey(String id, AgentConfiguration.AgentIdentity identity, int keyVersion, long now) {
        String refused = "Signing key v" + keyVersion + " of agent " + id + " cannot be superseded: ";
        int newestVersion = identity.signingKeyVersion();
        AgentPublicKey newest = identity.signingKey();
        if (newest == null || newestVersion <= keyVersion) {
            throw new ClientErrorException(refused + "it is the agent's newest key. Generate its replacement first with POST "
                    + SIGNING_KEYS_PATH + " (eddi-admin).", Response.Status.CONFLICT);
        }
        String problem = null;
        if (newest.revoked()) {
            problem = "is revoked";
        } else if (identity.supersededAtMs(newestVersion) != null) {
            problem = "is superseded itself";
        } else if (!newest.isValidAt(now)) {
            problem = "is outside its validity window";
        } else {
            AgentSigningService.SigningKeyStatus status;
            try {
                status = agentSigningService.checkSigningKey(defaultTenantId, id, newestVersion, newest.publicKeyB64());
            } catch (AgentSigningService.AgentSigningException e) {
                throw vaultUnavailable("Could not check the newer signing key: " + e.getMessage());
            }
            if (status != AgentSigningService.SigningKeyStatus.USABLE) {
                problem = "cannot sign (" + status + ")";
            }
        }
        if (problem != null) {
            throw new ClientErrorException(refused + "the agent's newest key, v" + newestVersion + ", " + problem
                    + ", so the agent would be left with no key that signs. Generate a new key first with POST " + SIGNING_KEYS_PATH
                    + " (eddi-admin).", Response.Status.CONFLICT);
        }
    }

    /**
     * The superseded key as a key change answers it; version 0 is the legacy key.
     */
    private static AgentPublicKey supersededEntry(AgentConfiguration.AgentIdentity identity, int keyVersion, boolean legacy,
                                                  List<AgentPublicKey> entries) {
        if (!entries.isEmpty()) {
            return entries.get(0);
        }
        return new AgentPublicKey(0, legacy ? identity.getPublicKey() : null, 0, 0, false, SignatureAlgorithm.ED25519.id(),
                identity.getPublicKeySupersededAtMs());
    }

    /** What {@link #setMinimumSignatureAlgorithm} answers. */
    public record MinimumSignatureAlgorithm(String minimumSignatureAlgorithm) {
    }

    @Override
    public Response setMinimumSignatureAlgorithm(String id, String algorithmName, Integer version) {
        restVersionInfo.requireEditAccess(id);
        version = restVersionInfo.validateParameters(id, version);
        SignatureAlgorithm requested = null;
        if (algorithmName == null || !NO_MINIMUM_ALGORITHM.equalsIgnoreCase(algorithmName.trim())) {
            requested = SignatureAlgorithm.parse(algorithmName);
            if (requested == null) {
                throw new BadRequestException("algorithm '" + algorithmName + "' is not one of " + SignatureAlgorithm.ids() + " or '"
                        + NO_MINIMUM_ALGORITHM + "'.");
            }
        }
        AgentConfiguration config = currentVersionForKeyChange(id, version);
        AgentConfiguration.SecurityConfig security = config.getSecurity();
        String storedValue = security != null ? security.getMinimumSignatureAlgorithm() : null;
        String requestedValue = requested != null ? requested.id() : null;
        if (Objects.equals(storedValue, requestedValue)) {
            return minimumAlgorithmResponse(id, version, requestedValue);
        }
        SignatureAlgorithm storedFloor = AgentSigningService.declaredFloor(config);
        if (security == null) {
            security = new AgentConfiguration.SecurityConfig();
            config.setSecurity(security);
        }
        security.setMinimumSignatureAlgorithm(requestedValue);
        // Raising it above the key the agent signs with would make every message it
        // signs from now on one its peers refuse: the stronger key comes first. Only
        // when raising: lowering must stay possible whatever the key is.
        boolean raised = requested != null && (storedFloor == null || requested.compareTo(storedFloor) > 0);
        if (raised && security.isSignInterAgentMessages()) {
            String problem = belowMinimum(config.getIdentity(), agentSigningService.effectiveFloor(config));
            if (problem != null) {
                throw new BadRequestException(problem);
            }
        }
        Integer newVersion;
        try {
            newVersion = agentStore.update(id, version, config, true);
        } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // The outcome is unknown, as for a key change.
            newVersion = versionIfSaved(id, "Setting the minimum signature algorithm",
                    saved -> Objects.equals(requestedValue,
                            saved.getSecurity() != null ? saved.getSecurity().getMinimumSignatureAlgorithm() : null),
                    e);
            if (newVersion == null) {
                throw sneakyThrow(e);
            }
        }
        advanceDescriptor(id, version, newVersion);
        boolean lowered = storedFloor != null && (requested == null || requested.compareTo(storedFloor) < 0);
        if (lowered) {
            // The audit ledger records the call (method, path with the new value, status)
            // through AdminActionAuditFilter; this is the line an operator greps for.
            log.warnf("Minimum signature algorithm of Agent %s LOWERED from %s to %s by '%s' (now at version %d)", sanitize(id),
                    sanitize(storedValue), requestedValue != null ? requestedValue : NO_MINIMUM_ALGORITHM,
                    sanitize(resourceAccessGuard.currentPrincipal()), newVersion);
        } else {
            log.infof("Minimum signature algorithm of Agent %s set to %s (now at version %d)", sanitize(id),
                    requestedValue != null ? requestedValue : NO_MINIMUM_ALGORITHM, newVersion);
        }
        return minimumAlgorithmResponse(id, newVersion, requestedValue);
    }

    /** 200 with the stored value, like {@link #keyChangeResponse}. */
    private static Response minimumAlgorithmResponse(String id, int agentVersion, String storedValue) {
        URI location = RestUtilities.createURI(resourceURI, id, versionQueryParam, agentVersion);
        return Response.ok(new MinimumSignatureAlgorithm(storedValue)).location(location).build();
    }

    /**
     * Keeps a save from lowering {@code security.minimumSignatureAlgorithm}: the
     * value written is the stricter of the body's and the stored one, spelled the
     * canonical way. A body that says less (or nothing, as every body written
     * before the field existed does) keeps the stored value, exactly as it keeps
     * the stored {@code identity}; lowering is
     * {@link #setMinimumSignatureAlgorithm}, admin-only and on the audit record. A
     * stored value that names no algorithm counts as the strictest one, as it does
     * when signatures are checked.
     *
     * @param stored
     *            the version being replaced, or {@code null} for a new agent
     * @throws BadRequestException
     *             if the body's value names no algorithm
     */
    private void neverLowerMinimumSignatureAlgorithm(String id, AgentConfiguration config, AgentConfiguration stored) {
        AgentConfiguration.SecurityConfig security = config.getSecurity();
        String declared = security != null ? security.getMinimumSignatureAlgorithm() : null;
        SignatureAlgorithm requested = null;
        if (declared != null && !declared.isBlank()) {
            requested = SignatureAlgorithm.parse(declared);
            if (requested == null) {
                throw new BadRequestException(
                        "security.minimumSignatureAlgorithm '" + declared + "' is not one of " + SignatureAlgorithm.ids() + ".");
            }
        }
        SignatureAlgorithm kept = SignatureAlgorithm.stricter(requested, AgentSigningService.declaredFloor(stored));
        if (kept != requested) {
            log.infof("A save of Agent %s asked for minimum signature algorithm %s; the stored %s is kept. Lower it with POST %s"
                    + " (eddi-admin)", sanitize(id), requested != null ? requested.id() : NO_MINIMUM_ALGORITHM, kept.id(),
                    MINIMUM_ALGORITHM_PATH);
        }
        if (kept == null) {
            if (security != null) {
                security.setMinimumSignatureAlgorithm(null);
            }
            return;
        }
        if (security == null) {
            security = new AgentConfiguration.SecurityConfig();
            config.setSecurity(security);
        }
        security.setMinimumSignatureAlgorithm(kept.id());
    }

    /**
     * Why the key {@code identity} signs with does not satisfy {@code floor}, or
     * {@code null} when it does (or there is no floor, or no key to judge — which
     * {@link #signingKeyProblem(String, AgentConfiguration.AgentIdentity, SignatureAlgorithm)}
     * reports on its own).
     */
    private String belowMinimum(AgentConfiguration.AgentIdentity identity, SignatureAlgorithm floor) {
        if (floor == null || identity == null) {
            return null;
        }
        int keyVersion = identity.signingKeyVersion();
        String publicKey = identity.getKeyForVersion(keyVersion);
        if (publicKey == null || publicKey.isBlank()) {
            return null;
        }
        SignatureAlgorithm algorithm = agentSigningService.algorithmOf(publicKey);
        if (algorithm != null && algorithm.atLeast(floor)) {
            return null;
        }
        String key = keyVersion > 0 ? "Signing key v" + keyVersion : "The legacy signing key (identity.publicKey)";
        return key + " is " + (algorithm != null ? "an " + algorithm.id() + " key" : "of no supported algorithm")
                + ", weaker than this agent's minimum signature algorithm " + floor.id() + " (security.minimumSignatureAlgorithm, or the"
                + " deployment's eddi.agents.signing.minimum-algorithm): its peers would refuse what it signs. Generate a stronger key"
                + " with POST " + SIGNING_KEYS_PATH + "?algorithm=" + floor.id() + " (eddi-admin), or turn signInterAgentMessages off.";
    }

    @Override
    public Response revokeSigningKey(String id, Integer keyVersion, Integer version) {
        restVersionInfo.requireEditAccess(id);
        version = restVersionInfo.validateParameters(id, version);
        if (keyVersion == null) {
            throw new BadRequestException("keyVersion is required");
        }
        AgentConfiguration config = currentVersionForKeyChange(id, version);
        var identity = config.getIdentity();
        String notDeclared = "Agent " + id + " declares no signing key v" + keyVersion
                + (keyVersion == 0 ? " and no legacy signing key (identity.publicKey)" : "");
        if (identity == null) {
            // No identity block declares no key at all: answered before anything below
            // reads or writes the identity.
            throw new NotFoundException(notDeclared);
        }

        // The legacy unversioned key (keyVersion 0) has no revoked flag to set, so
        // revoking it removes it: an entry signed as v0 then names no key and is not
        // trusted. An identity.keys entry that is itself declared as v0 — malformed,
        // but what a peer checks a v0 signature against — is revoked with it.
        boolean legacy = keyVersion == 0 && identity.getPublicKey() != null && !identity.getPublicKey().isBlank();
        List<AgentPublicKey> keys = identity.getKeys() != null ? identity.getKeys() : List.of();
        List<AgentPublicKey> entries = keys.stream().filter(k -> k.version() == keyVersion).toList();
        if (!legacy && entries.isEmpty()) {
            throw new NotFoundException(notDeclared);
        }
        AgentPublicKey revoked = legacy ? new AgentPublicKey(0, identity.getPublicKey(), 0, 0, true) : entries.get(0).revoke();
        if (!legacy && entries.stream().allMatch(AgentPublicKey::revoked)) {
            // Already revoked: nothing to write, and the answer names the version that
            // says so. The private key is still deleted: that delete is best effort
            // below, so revoking again is how a key the vault kept is retried.
            agentSigningService.discardKey(defaultTenantId, id, keyVersion);
            return keyChangeResponse(id, version, revoked);
        }
        String legacyKey = legacy ? identity.getPublicKey() : null;
        if (legacy) {
            identity.setPublicKey(null);
        }
        // Every entry of that version: a list that names a version twice must not
        // keep a trusted copy of it.
        identity.setKeys(keys.stream().map(k -> k.version() == keyVersion ? k.revoke() : k).toList());

        Integer newVersion;
        try {
            newVersion = agentStore.update(id, version, config, true);
        } catch (IResourceStore.ResourceModifiedException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            // The outcome is unknown, as when generating a key. Rethrowing a write that
            // landed would leave the descriptor behind, and a retry could not repair it
            // (the old version is refused as stale, the new one is already revoked). If
            // it did not land, the key is still declared, so its private half stays.
            newVersion = versionIfSaved(id, "Revoking signing key v" + keyVersion,
                    saved -> !trustsKey(saved, keyVersion, legacyKey), e);
            if (newVersion == null) {
                throw sneakyThrow(e);
            }
        }
        advanceDescriptor(id, version, newVersion);
        // The private half can sign nothing anyone will accept any more; it goes
        // after the configuration that says so is written, so a failed write leaves
        // a key that is still declared and still usable. Best effort: a key left
        // behind is swept by the agent's permanent delete.
        agentSigningService.discardKey(defaultTenantId, id, keyVersion);
        log.infof("Revoked signing key v%d of Agent %s (now at version %d)", keyVersion, sanitize(id), newVersion);
        retiredSigningKeys.discardUnused(id);
        return keyChangeResponse(id, newVersion, revoked);
    }

    /**
     * The agent's configuration at {@code version}, refused with 409 unless that is
     * its current version: a key change computed from a stale configuration would
     * write over whatever changed since.
     */
    private AgentConfiguration currentVersionForKeyChange(String id, Integer version) {
        try {
            IResourceId current = agentStore.getCurrentResourceId(id);
            if (current == null) {
                throw new NotFoundException("Agent " + id + " has no current version");
            }
            if (!current.getVersion().equals(version)) {
                throw RestUtilities.createConflictException(resourceURI, current);
            }
            catchUpDescriptor(id, version);
            return agentStore.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * Repairs what an earlier key change left behind when its agent write landed
     * but {@link #advanceDescriptor} did not: the agent at {@code agentVersion},
     * its descriptor still one version back. The 500 that change answered names the
     * new version, so retrying there (or at the version a 409 hands back) is the
     * way out — it moves the descriptor first, before this change writes the agent
     * again on top of a descriptor that would then be two versions behind. Only
     * that one-behind shape is repaired; a descriptor that is missing or further
     * off is left as it is, for the change to fail on as before.
     */
    private void catchUpDescriptor(String id, int agentVersion) {
        IResourceId descriptorId;
        try {
            descriptorId = documentDescriptorStore.getCurrentResourceId(id);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return;
        }
        if (descriptorId == null || descriptorId.getVersion() == null || descriptorId.getVersion() != agentVersion - 1) {
            return;
        }
        log.warnf("Agent %s is at version %d but its descriptor names version %d (an earlier key change did not finish): moving it",
                sanitize(id), agentVersion, agentVersion - 1);
        advanceDescriptor(id, agentVersion - 1, agentVersion);
    }

    /**
     * After a key change whose write failed with an outcome that is unknown: the
     * agent's current version if it shows the change ({@code saved}), so the caller
     * can carry on as if the write had answered; {@code null} if it did not land,
     * for the caller to decide what happens to the private key. If the agent cannot
     * be read to find out, the vault is left as it is — a key left behind is swept
     * by the agent's permanent delete, where a declared key that is gone breaks
     * signing — and {@code failure} is rethrown.
     */
    private Integer versionIfSaved(String id, String change, Predicate<AgentConfiguration> saved, Exception failure) {
        AgentConfiguration current;
        IResourceId currentId;
        try {
            currentId = agentStore.getCurrentResourceId(id);
            current = currentId == null ? null : agentStore.read(id, currentId.getVersion());
        } catch (Exception readFailure) {
            log.errorf("%s of Agent %s failed (%s) and the agent cannot be read to tell whether it was saved (%s). The vault is left as it is.",
                    change, sanitize(id), sanitize(failure.getMessage()), sanitize(readFailure.getMessage()));
            throw sneakyThrow(failure);
        }
        if (current == null || !saved.test(current)) {
            return null;
        }
        log.warnf("%s of Agent %s reported a failure (%s), but version %d shows it: the save landed.", change, sanitize(id),
                sanitize(failure.getMessage()), currentId.getVersion());
        return currentId.getVersion();
    }

    private static boolean declaresKey(AgentConfiguration config, AgentPublicKey key) {
        var identity = config.getIdentity();
        return identity != null && identity.getKeys() != null && identity.getKeys().stream()
                .anyMatch(k -> k.version() == key.version() && Objects.equals(k.publicKeyB64(), key.publicKeyB64()));
    }

    /**
     * Whether {@code config} still trusts key {@code keyVersion}: an entry of that
     * version that is not revoked, or — for {@code legacyKey}, the legacy key being
     * revoked — that key still declared as {@code identity.publicKey}.
     */
    private static boolean trustsKey(AgentConfiguration config, int keyVersion, String legacyKey) {
        var identity = config.getIdentity();
        if (identity == null) {
            return false;
        }
        return (legacyKey != null && legacyKey.equals(identity.getPublicKey()))
                || (identity.getKeys() != null && identity.getKeys().stream().anyMatch(k -> k.version() == keyVersion && !k.revoked()));
    }

    /**
     * Moves the agent's descriptor from {@code fromVersion} to {@code toVersion},
     * as {@code DocumentDescriptorFilter} does for a {@code PUT}. A key change
     * writes the agent in process and answers a {@code POST}, which that filter
     * treats as a creation or not at all, so without this the descriptor stays
     * behind: every later save of the agent is answered 404, and a conversation on
     * the new version cannot start.
     * <p>
     * A descriptor that is not at {@code fromVersion}, because an earlier save
     * never moved it, catches up from where it is
     * ({@link IDocumentDescriptorStore#advanceDescriptor}).
     * <p>
     * Also what every other in-process save of an agent has to call, see
     * {@link IRestAgentStore#advanceDescriptor}.
     */
    @Override
    public void advanceDescriptor(String id, int fromVersion, int toVersion) {
        URI saved = RestUtilities.createURI(resourceURI, id, versionQueryParam, toVersion);
        try {
            try {
                DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(id, fromVersion);
                descriptor.setLastModifiedOn(new Date());
                descriptor.setResource(saved);
                DescriptorAccess.rebuildIndex(descriptor);
                documentDescriptorStore.updateDescriptor(id, fromVersion, descriptor, ChangeKind.UPDATE);
            } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceModifiedException elsewhere) {
                // Lagging, or moved on by a concurrent save.
                documentDescriptorStore.advanceDescriptor(id, saved, ChangeKind.UPDATE);
            }
        } catch (Exception e) {
            log.errorf(e, "Agent %s was saved as version %d, but its descriptor could not be moved from version %d", sanitize(id), toVersion,
                    fromVersion);
            throw new InternalServerErrorException("Agent " + id + " was saved as version " + toVersion
                    + ", but its descriptor still names version " + fromVersion + ": " + e.getMessage(), e);
        }
    }

    /**
     * 200, not 201: nothing new is created at {@code Location}, and a POST answered
     * 201 is what {@code DocumentDescriptorFilter} takes for a creation — it would
     * try to create a second descriptor for this agent and turn the answer into a
     * 500.
     */
    private static Response keyChangeResponse(String id, int agentVersion, AgentPublicKey key) {
        URI location = RestUtilities.createURI(resourceURI, id, versionQueryParam, agentVersion);
        return Response.ok(key).location(location).build();
    }

    @Override
    public String signingKeyProblem(String id) {
        AgentConfiguration stored = storedCurrentVersion(id);
        if (stored == null) {
            throw new NotFoundException("Agent " + id + " not found");
        }
        return signingKeyProblem(id, stored.getIdentity(), agentSigningService.effectiveFloor(stored));
    }

    /**
     * Refuses {@code signInterAgentMessages} unless the agent can actually sign —
     * see
     * {@link #signingKeyProblem(String, AgentConfiguration.AgentIdentity, SignatureAlgorithm)}.
     * <p>
     * Without this the save succeeded and every turn after it logged a WARN and
     * wrote an UNSIGNED transcript entry, while the configuration said messages
     * were signed. {@code requirePeerVerification} needs nothing of the agent's
     * own: verifying uses the speakers' public keys.
     *
     * @param agentId
     *            the agent being saved, or {@code null} for one being created —
     *            which has no key yet, since keys are stored under the agent's id
     * @throws BadRequestException
     *             if signing is on and the agent cannot sign
     * @throws WebApplicationException
     *             503, if the vault could not answer
     */
    private void requireSlackNotifyUse(AgentConfiguration config) {
        if (slackNotifyAccess != null && config != null && config.getHitlConfig() != null) {
            slackNotifyAccess.requireUseAtSave(config.getHitlConfig().getNotify());
        }
    }

    private void validateSecurityFlags(String agentId, AgentConfiguration config) {
        if (config.getSecurity() == null || !config.getSecurity().isSignInterAgentMessages()) {
            return;
        }
        if (agentId == null) {
            throw new BadRequestException("A new agent has no signing key yet. Create it with signInterAgentMessages off, "
                    + "generate its key with POST " + SIGNING_KEYS_PATH + " (eddi-admin), then turn signInterAgentMessages on.");
        }
        String problem = signingKeyProblem(agentId, config.getIdentity(), agentSigningService.effectiveFloor(config));
        if (problem != null) {
            throw new BadRequestException(problem);
        }
    }

    /**
     * Why an agent with this identity cannot sign right now, or {@code null} when
     * it can. It can when:
     * <ul>
     * <li>every key it declares that is not revoked is well-formed: a version from
     * 1 to {@link AgentPublicKey#MAX_VERSION}, declared once, holding a Base64
     * X.509 public key of a supported algorithm, and declaring no other algorithm
     * than the key's own. A peer trusts every declared key, not only the one that
     * signs;</li>
     * <li>the key version it would sign with ({@code identity.signingKeyVersion()},
     * the same rule the signer uses) has a public key, is not revoked, is not
     * superseded and is inside its validity window — the signer refuses a key
     * outside it and does not fall back to an older one;</li>
     * <li>that key is at least as strong as {@code floor}, the minimum signature
     * algorithm in force for the agent — its peers refuse a weaker one;</li>
     * <li>the vault holds the private key that signs as that public key.</li>
     * </ul>
     * Each answer names the way out.
     *
     * @param floor
     *            the minimum signature algorithm in force, or {@code null} for none
     * @throws WebApplicationException
     *             503, if the vault could not answer
     */
    private String signingKeyProblem(String agentId, AgentConfiguration.AgentIdentity identity, SignatureAlgorithm floor) {
        String malformed = malformedKey(identity);
        if (malformed != null) {
            return malformed + " Revoke it with POST " + SIGNING_KEYS_PATH + "/{keyVersion}/revoke (eddi-admin), or turn signInterAgentMessages off.";
        }
        int keyVersion = identity != null ? identity.signingKeyVersion() : 0;
        String publicKey = identity != null ? identity.getKeyForVersion(keyVersion) : null;
        if (publicKey == null || publicKey.isBlank()) {
            return "signInterAgentMessages needs a signing key, and this agent declares none. Generate one with POST "
                    + SIGNING_KEYS_PATH + " (eddi-admin), then save with signInterAgentMessages on.";
        }
        String key = keyVersion > 0 ? "Signing key v" + keyVersion : "The legacy signing key (identity.publicKey)";
        String fix = " Generate a new key with POST " + SIGNING_KEYS_PATH + " (eddi-admin), or turn signInterAgentMessages off.";
        AgentPublicKey signingKey = identity.signingKey();
        if (signingKey != null && signingKey.revoked()) {
            return key + " is revoked." + fix;
        }
        if (identity.supersededAtMs(keyVersion) != null) {
            return key + " is superseded." + fix;
        }
        if (signingKey != null && !signingKey.isValidAt(System.currentTimeMillis())) {
            return key + " is outside its validity window (validFromMs " + signingKey.validFromMs() + ", validUntilMs "
                    + signingKey.validUntilMs() + ")." + fix;
        }
        // The legacy unversioned key is Ed25519 by definition; the vault never held
        // anything else under its name.
        if (keyVersion == 0 && !AgentSigningService.isEd25519PublicKey(publicKey)) {
            return key + " is not a Base64 X.509 Ed25519 public key." + fix;
        }
        String belowMinimum = belowMinimum(identity, floor);
        if (belowMinimum != null) {
            return belowMinimum;
        }
        AgentSigningService.SigningKeyStatus status;
        try {
            status = agentSigningService.checkSigningKey(defaultTenantId, agentId, keyVersion, publicKey);
        } catch (AgentSigningService.AgentSigningException e) {
            throw vaultUnavailable("Could not check this agent's signing key: " + e.getMessage());
        }
        return switch (status) {
            case USABLE -> null;
            case INVALID_PUBLIC_KEY -> key + NOT_A_PUBLIC_KEY + fix;
            case NOT_IN_VAULT -> key + " has no private key in the secrets vault." + fix;
            case UNREADABLE -> key + " is in the secrets vault but is not an Ed25519, ML-DSA-65 or ML-DSA-87 private key." + fix;
            case MISMATCH -> key + " does not match the private key in the secrets vault." + fix;
        };
    }

    /**
     * The first declared key that is not revoked and is not well-formed, described,
     * or {@code null} when there is none. Well-formed includes agreeing with
     * itself: the {@code algorithm} a key declares must be the one its bytes name.
     * Only the signing-key endpoints write keys, and they write well-formed ones;
     * this finds what an agent stored before identity became engine-owned may still
     * carry.
     */
    private static String malformedKey(AgentConfiguration.AgentIdentity identity) {
        if (identity == null || identity.getKeys() == null) {
            return null;
        }
        Set<Integer> seen = new HashSet<>();
        for (AgentPublicKey key : identity.getKeys()) {
            if (key.revoked()) {
                continue;
            }
            if (key.version() < 1 || key.version() > AgentPublicKey.MAX_VERSION) {
                return "Signing key v" + key.version() + " has a version outside 1 to " + AgentPublicKey.MAX_VERSION + ".";
            }
            if (!seen.add(key.version())) {
                return "Signing key v" + key.version() + " is declared more than once.";
            }
            // The key is the authority: its algorithm is read from its own bytes, and a
            // declaration that says otherwise is refused rather than believed. It also
            // tells ML-DSA-65 from ML-DSA-87, which a parse of the family alone does not.
            SignatureAlgorithm algorithm = SignatureAlgorithm.ofPublicKey(key.publicKeyB64());
            if (algorithm == null) {
                return "Signing key v" + key.version() + NOT_A_PUBLIC_KEY;
            }
            if (key.algorithm() != null && SignatureAlgorithm.parse(key.algorithm()) != algorithm) {
                return "Signing key v" + key.version() + " declares algorithm '" + key.algorithm() + "' but is an " + algorithm.id() + " key.";
            }
        }
        return null;
    }

    /**
     * How a key that is no public key of a supported algorithm is described. The
     * first clause is the wording older clients and tests know.
     */
    private static final String NOT_A_PUBLIC_KEY = " is not a Base64 X.509 Ed25519 public key, nor an ML-DSA-65 or ML-DSA-87 one.";

    /**
     * A 503 whose JSON body carries {@code message}: the exception mapper that
     * copies a message into the body handles 4xx only.
     */
    private static WebApplicationException vaultUnavailable(String message) {
        return new WebApplicationException(message, Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .type(MediaType.APPLICATION_JSON_TYPE).entity(ErrorResponses.body("vault_unavailable", message)).build());
    }
}
