/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.mongo;

import ai.labs.eddi.configs.hitl.HitlConfigValidation;
import ai.labs.eddi.configs.PriceSaveCheck;
import ai.labs.eddi.configs.agents.AgentPresentationValidator;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.mongo.DocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.ResourceUtilities;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.mongo.WorkflowStore;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.HistorizedResourceStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.ReferringVersions;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.utils.RuntimeUtilities;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.RestUtilities.extractResourceId;

/**
 * @author ginccc
 */
@ApplicationScoped
public class AgentStore extends AbstractResourceStore<AgentConfiguration> implements IAgentStore {
    public static final String WORKFLOWS_FIELD = "workflows";
    private static final String WORKFLOW_RESOURCE_URI = "eddi://ai.labs.workflow/workflowstore/workflows/";
    private static final String VERSION_QUERY_PARAM = "?version=";
    /** The compatibility generation a new agent starts at. */
    static final int FIRST_COMPATIBILITY_GENERATION = 1;

    private final IDocumentDescriptorStore documentDescriptorStore;
    /**
     * Where the reverse lookup reads a workflow's LIVE version from — the
     * descriptor's lags it (see {@link ResourceUtilities#clampToLiveVersion}).
     * Resolved lazily: the workflow store's own graph reaches back to the agent
     * store through the REST facades.
     */
    private final Provider<IWorkflowStore> workflowStore;

    /**
     * Who may write an agent that runs {@code ${caller:token}}, and the mark every
     * version gets. Field-injected so the constructor keeps its shape; null in
     * stores built by hand in tests.
     */
    @Inject
    CallerTokenChainPolicy callerTokenChainPolicy;

    @Inject
    public AgentStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, DocumentDescriptorStore documentDescriptorStore,
            Provider<IWorkflowStore> workflowStore) {
        super(storageFactory, "agents", documentBuilder, AgentConfiguration.class, WORKFLOWS_FIELD);
        this.documentDescriptorStore = documentDescriptorStore;
        this.workflowStore = workflowStore;
    }

    @Override
    public IResourceStore.IResourceId create(AgentConfiguration agentConfiguration) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkCollectionNoNullElements(agentConfiguration.getWorkflows(), WORKFLOWS_FIELD);
        validateWorkflowUris(agentConfiguration);
        canonicalizeWorkflowUris(agentConfiguration);
        validateSettings(agentConfiguration);
        // Store-owned: whatever the body claims is replaced. A new agent — including a
        // duplicate or an import — starts its own chain, compatible with nothing.
        agentConfiguration.setCompatibilityGeneration(FIRST_COMPATIBILITY_GENERATION);
        applyCallerTokenChainPolicy(null, agentConfiguration);
        return super.create(agentConfiguration);
    }

    /**
     * A versioned update from the primary: the marker lands on a new version, the
     * successor of {@code version}, guarded on {@code version} still being current.
     * <p>
     * Not a rewrite of {@code version} in place. A PUT that read {@code version}
     * before the stamp carries the unmarked value it read (engine-owned fields are
     * copied from the stored version); an in-place stamp left {@code version}
     * current, so that PUT's version check still passed and its successor erased
     * the marker. Here the version moves on, and that PUT is refused as modified.
     * <p>
     * Not through {@link #update} either: its generation rule would make this an
     * incompatible change. The stored configuration is written back unchanged
     * except for the marker, so its generation is kept.
     * <p>
     * The {@link HistorizedResourceStore} over the primary view is built per call,
     * so its per-id locks do not serialise the stamp against a same-node permanent
     * delete; the storage's version-checked write decides between them.
     */
    @Override
    public Integer stampDynamicOrigin(String id, Integer version, AgentConfiguration.DynamicOrigin dynamicOrigin)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        RuntimeUtilities.checkNotNull(id, "id");
        RuntimeUtilities.checkNotNull(version, "version");
        RuntimeUtilities.checkNotNull(dynamicOrigin, "dynamicOrigin");
        // From the primary: this runs right after the create, and a lagging secondary
        // would answer "not found" and fail the setup. The update below reads
        // through the same view and archives the version it read.
        IResourceStorage<AgentConfiguration> primary = resourceStorage.primaryReads();
        IResourceStorage.IResource<AgentConfiguration> current = primary.read(id, version);
        if (current == null) {
            throw new IResourceStore.ResourceNotFoundException(
                    String.format("Agent version not current, cannot record its dynamicOrigin (id=%s, version=%s)", id, version));
        }
        AgentConfiguration stored;
        try {
            stored = current.getData();
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to record the agent's dynamicOrigin: " + e.getMessage(), e);
        }
        stored.setDynamicOrigin(dynamicOrigin);
        return new HistorizedResourceStore<>(primary).update(id, version, stored);
    }

    /** A breaking change: every new version is one unless declared compatible. */
    @Override
    @IResourceStore.ConfigurationUpdate
    public Integer update(String id, Integer version, AgentConfiguration agentConfiguration)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        return update(id, version, agentConfiguration, false);
    }

    @Override
    @IResourceStore.ConfigurationUpdate
    public Integer update(String id, Integer version, AgentConfiguration agentConfiguration, boolean compatible)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        RuntimeUtilities.checkCollectionNoNullElements(agentConfiguration.getWorkflows(), WORKFLOWS_FIELD);
        validateWorkflowUris(agentConfiguration);
        canonicalizeWorkflowUris(agentConfiguration);
        validateSettings(agentConfiguration);
        // Only the current version can be updated (the historized store refuses any
        // other), so the version replaced here always carries the agent's highest
        // generation and this rule keeps generations monotonic without looking at
        // any other version.
        AgentConfiguration previous = read(id, version);
        agentConfiguration.setCompatibilityGeneration(nextCompatibilityGeneration(previous, compatible));
        applyCallerTokenChainPolicy(previous, agentConfiguration);
        return super.update(id, version, agentConfiguration);
    }

    /**
     * Who wrote this version decides whether it may release {@code ${caller:token}}
     * ({@link CallerTokenChainPolicy}). Here, below every path that writes an agent
     * — REST, the cascade, setup-api, import, sync, upgrade — so none of them can
     * skip it: refuse a non-author's agent whose workflows run a caller-token
     * configuration, then stamp {@code callerTokenAuthor} from the writer, never
     * from the body — except that a version differing from {@code previous} only in
     * its signing identity, and one the agent cascade writes, carry
     * {@code previous}'s mark forward and never a higher one
     * ({@link CallerTokenChainPolicy#agentMark}). Without the policy (a store built
     * by hand in a test) the mark is false, which only ever withholds a token.
     *
     * @param previous
     *            the version being replaced; {@code null} for a create
     */
    private void applyCallerTokenChainPolicy(AgentConfiguration previous, AgentConfiguration agentConfiguration) {
        if (callerTokenChainPolicy == null) {
            agentConfiguration.setCallerTokenAuthor(Boolean.FALSE);
            agentConfiguration.setSavedBy(null);
            return;
        }
        callerTokenChainPolicy.requireMayAssembleAgent(agentConfiguration);
        // The saver before the mark: both compare this version with the previous one,
        // and neither field is part of what they compare.
        String savedBy = callerTokenChainPolicy.agentSaver(previous, agentConfiguration);
        agentConfiguration.setCallerTokenAuthor(callerTokenChainPolicy.agentMark(previous, agentConfiguration));
        agentConfiguration.setSavedBy(savedBy);
    }

    /**
     * The generation of the version that replaces {@code previous}: the same one
     * when the change is declared compatible, the next one otherwise.
     * <p>
     * A {@code previous} without a generation predates the field. It is compatible
     * only with itself, so there is no chain to continue: the new version starts
     * one, whatever was declared, and the old version's conversations stay pinned.
     */
    public static int nextCompatibilityGeneration(AgentConfiguration previous, boolean compatible) {
        Integer previousGeneration = previous != null ? previous.getCompatibilityGeneration() : null;
        if (previousGeneration == null) {
            return FIRST_COMPATIBILITY_GENERATION;
        }
        return compatible ? previousGeneration : previousGeneration + 1;
    }

    /**
     * Every entry of {@code workflows} must be a versioned workflow resource URI.
     * <p>
     * Anything was accepted before —
     * {@code eddi://ai.labs.workflow/.../zzz?version=1}, a rules URI, a URI without
     * a version — and the mistake only surfaced at deploy time as an opaque
     * failure, far from the request that caused it. This is the shape check every
     * write path shares (REST, ZIP import, sync, setup); whether the workflow
     * exists is checked by {@code RestAgentStore}, because import and sync write
     * their workflows before the agent and the mock-based store tests have none to
     * resolve.
     */
    static void validateWorkflowUris(AgentConfiguration agentConfiguration) {
        var workflows = agentConfiguration.getWorkflows();
        if (workflows == null) {
            return;
        }
        for (int i = 0; i < workflows.size(); i++) {
            String uri = workflows.get(i).toString();
            IResourceStore.IResourceId resourceId = uri.startsWith(WORKFLOW_RESOURCE_URI) ? ResourceUtilities.validateUri(uri) : null;
            if (resourceId == null) {
                throw new IllegalArgumentException("workflows[" + i + "] must be a workflow resource URI of the form "
                        + WORKFLOW_RESOURCE_URI + "<id>" + VERSION_QUERY_PARAM + "<version>, got: " + uri);
            }
        }
    }

    /**
     * The checks {@link #create} and {@link #update} apply to the agent's own
     * settings — everything but its workflow list: the HITL config, the Dream
     * consolidation settings, the continuation bounds and the presentation blocks
     * ({@code appearance}, {@code titleGeneration}). Public so that a path which
     * writes other resources before the agent (an upgrade or a sync,
     * {@code UpgradeExecutor}) can refuse settings the update would refuse before
     * its first write.
     *
     * @throws IllegalArgumentException
     *             naming the offending field
     */
    public static void validateSettings(AgentConfiguration agentConfiguration) {
        HitlConfigValidation.validate(agentConfiguration.getHitlConfig());
        validateUserMemoryConfig(agentConfiguration);
        validateContinuation(agentConfiguration);
        AgentPresentationValidator.validate(agentConfiguration);
    }

    /**
     * Stores every entry of {@code workflows} in its canonical form,
     * {@code <path>?version=<n>} ({@link WorkflowStore#canonicalReference}). The
     * runtime reads only the id and the version, so {@code ?version=1&extra=x}
     * resolves like {@code ?version=1}; the in-use guard's reverse lookup
     * ({@link #findAgentVersionsListing}) is an exact match on the stored string,
     * and did not find such an entry, so the workflow version it names could be
     * deleted while the agent still used it.
     */
    static void canonicalizeWorkflowUris(AgentConfiguration agentConfiguration) {
        var workflows = agentConfiguration.getWorkflows();
        if (workflows == null) {
            return;
        }
        List<URI> canonical = new ArrayList<>(workflows.size());
        boolean changed = false;
        for (URI workflow : workflows) {
            String stored = WorkflowStore.canonicalReference(workflow.toString());
            if (stored.equals(workflow.toString())) {
                canonical.add(workflow);
            } else {
                canonical.add(URI.create(stored));
                changed = true;
            }
        }
        if (changed) {
            agentConfiguration.setWorkflows(canonical);
        }
    }

    /**
     * {@code maxContinuations} within {@code 0}..{@value #MAX_CONTINUATIONS} and
     * {@code continuationInput} at most {@value #MAX_CONTINUATION_INPUT_LENGTH}
     * characters. A bound the engine enforces on every agent: a typo of one extra
     * zero must not turn a job of 100 turns into one of 1,000,000.
     */
    public static void validateContinuation(AgentConfiguration agentConfiguration) {
        Integer max = agentConfiguration.getMaxContinuations();
        if (max != null && (max < 0 || max > MAX_CONTINUATIONS)) {
            throw new IllegalArgumentException("maxContinuations must be between 0 and " + MAX_CONTINUATIONS + ", got: " + max);
        }
        String input = agentConfiguration.getContinuationInput();
        if (input != null && input.length() > MAX_CONTINUATION_INPUT_LENGTH) {
            throw new IllegalArgumentException("continuationInput must be at most " + MAX_CONTINUATION_INPUT_LENGTH
                    + " characters, got: " + input.length());
        }
    }

    /** Upper bound of {@code maxContinuations}. */
    public static final int MAX_CONTINUATIONS = 10_000;

    /** Upper bound of {@code continuationInput}, in characters. */
    public static final int MAX_CONTINUATION_INPUT_LENGTH = 4096;

    /**
     * Write-time bound on the Dream consolidation settings.
     * <p>
     * This rule used to live in
     * {@code AgentConfiguration.DreamConfig.setSummarizeTargetEntries}, which
     * Jackson calls on every READ — so an agent stored before the rule existed
     * became impossible to load, deploy, export or repair. Checking here rejects
     * the same bad input at save time with a 400 (via
     * {@code IllegalArgumentExceptionMapper}) while leaving stored documents
     * readable.
     */
    private static void validateUserMemoryConfig(AgentConfiguration agentConfiguration) {
        var userMemoryConfig = agentConfiguration.getUserMemoryConfig();
        if (userMemoryConfig == null || userMemoryConfig.getDream() == null) {
            return;
        }
        if (userMemoryConfig.getDream().getSummarizeTargetEntries() < 1) {
            throw new IllegalArgumentException(
                    "userMemoryConfig.dream.summarizeTargetEntries must be >= 1, got: "
                            + userMemoryConfig.getDream().getSummarizeTargetEntries());
        }
        List<String> priceProblems = new ArrayList<>();
        ConfiguredPrices.checkTokenPrice(userMemoryConfig.getDream().getInputPricePer1M(), "userMemoryConfig.dream.inputPricePer1M",
                priceProblems);
        ConfiguredPrices.checkTokenPrice(userMemoryConfig.getDream().getOutputPricePer1M(), "userMemoryConfig.dream.outputPricePer1M",
                priceProblems);
        PriceSaveCheck.refuseOrWarn(priceProblems);
    }

    public List<DocumentDescriptor> getAgentDescriptorsContainingWorkflow(String workflowId, Integer workflowVersion, boolean includePreviousVersions)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {

        List<DocumentDescriptor> ret = new LinkedList<>();
        // Only a walk is clamped: an exact lookup is two queries, and rewriting its
        // version would answer for a version the caller did not ask about.
        if (includePreviousVersions && workflowVersion != null) {
            workflowVersion = ResourceUtilities.clampToLiveVersion(liveWorkflowVersion(workflowId), workflowVersion);
        }
        do {
            String workflowUri = WORKFLOW_RESOURCE_URI + workflowId + VERSION_QUERY_PARAM + workflowVersion;

            // Search in current resources
            List<IResourceStore.IResourceId> currentIds = resourceStorage.findResourceIdsContaining(WORKFLOWS_FIELD, workflowUri);
            // Search in history
            List<IResourceStore.IResourceId> historyIds = resourceStorage.findHistoryResourceIdsContaining(WORKFLOWS_FIELD, workflowUri);

            // Merge and sort
            List<IResourceStore.IResourceId> allIds = new LinkedList<>(currentIds);
            allIds.addAll(historyIds);
            Comparator<IResourceStore.IResourceId> comparator = Comparator.comparing(IResourceStore.IResourceId::getId)
                    .thenComparingInt(IResourceStore.IResourceId::getVersion).reversed();
            allIds = allIds.stream().sorted(comparator).collect(Collectors.toList());

            for (IResourceStore.IResourceId agentId : allIds) {
                if (isStaleReference(agentId.getId(), agentId.getVersion())) {
                    continue;
                }

                boolean alreadyContainsResource = ret.stream()
                        .anyMatch(descriptor -> extractResourceId(descriptor.getResource()).getId().equals(agentId.getId()));
                if (alreadyContainsResource) {
                    continue;
                }

                try {
                    var agentDescriptor = documentDescriptorStore.readDescriptor(agentId.getId(), agentId.getVersion());
                    ret.add(agentDescriptor);
                } catch (ResourceNotFoundException e) {
                    // skip, as this resource is not available anymore due to deletion
                }
            }

            workflowVersion--;
        } while (includePreviousVersions && workflowVersion >= 1);

        return ret;
    }

    @Override
    public ReferringVersions findAgentVersionsListing(Collection<String> workflowUris) {
        List<IResourceStore.IResourceId> live = new ArrayList<>();
        List<IResourceStore.IResourceId> historical = new ArrayList<>();
        List<String> uris = new ArrayList<>(new LinkedHashSet<>(workflowUris));
        // From the primary: the delete guard acts on this answer, and a lagging
        // secondary that has not seen the latest agent version would let a workflow
        // that version lists be deleted.
        var storage = resourceStorage.primaryReads();
        for (int from = 0; from < uris.size(); from += REFERENCE_QUERY_CHUNK) {
            List<String> chunk = uris.subList(from, Math.min(uris.size(), from + REFERENCE_QUERY_CHUNK));
            live.addAll(storage.findResourceIdsContainingAny(WORKFLOWS_FIELD, chunk));
            historical.addAll(storage.findHistoryResourceIdsContainingAny(WORKFLOWS_FIELD, chunk));
        }
        return new ReferringVersions(live, historical);
    }

    /** The workflow's live version from its own store, or null when it has none. */
    private Integer liveWorkflowVersion(String workflowId) {
        try {
            IResourceStore.IResourceId current = workflowStore.get().getCurrentResourceId(workflowId);
            return current == null ? null : current.getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    @Override
    public CurrentAgent readCurrentOnPrimary(String id) throws IResourceStore.ResourceStoreException {
        Map.Entry<Integer, AgentConfiguration> current = readCurrentEntryOnPrimary(id);
        return current == null ? null : new CurrentAgent(current.getKey(), current.getValue());
    }
}
