/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.workflows.mongo;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.ResourceUtilities;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.utils.RuntimeUtilities;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * @author ginccc
 */
@ApplicationScoped
public class WorkflowStore extends AbstractResourceStore<WorkflowConfiguration> implements IWorkflowStore {
    public static final String WORKFLOW_EXTENSIONS_FIELD = "workflowSteps";
    /**
     * Query paths into the PERSISTED document, so they must match what
     * {@link WorkflowConfiguration} actually serializes: {@code workflowSteps},
     * lower-case w.
     * <p>
     * They were spelled {@code WorkflowSteps} — and both MongoDB paths and
     * PostgreSQL JSON keys are case-sensitive, so every reverse lookup built on
     * them matched nothing, silently. That is what made
     * {@code RestWorkflowStore.deleteResourceSafely}'s "is anyone else still using
     * this?" guard a no-op: it always saw zero referencing workflows and
     * cascade-deleted configs that other workflows were still pointing at.
     */
    public static final String WORKFLOW_EXTENSIONS_CONFIG_URI_FIELD = "workflowSteps.config.uri";
    public static final String WORKFLOW_EXTENSIONS_DICTIONARIES_CONFIG_URI_FIELD = "workflowSteps.extensions.dictionaries.config.uri";
    private static final String VERSION_QUERY_PARAM = "?version=";

    private final IDocumentDescriptorStore documentDescriptorStore;
    /**
     * Where the reverse lookup reads the referenced resource's LIVE version from,
     * whatever its type — the descriptor's lags it (see
     * {@link ResourceUtilities#clampToLiveVersion}). Resolved lazily: the library
     * reaches back to this store through the REST facades.
     */
    private final Provider<IResourceClientLibrary> resourceClientLibrary;

    @Inject
    public WorkflowStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, IDocumentDescriptorStore documentDescriptorStore,
            Provider<IResourceClientLibrary> resourceClientLibrary) {
        super(storageFactory, "workflows", documentBuilder, WorkflowConfiguration.class, WORKFLOW_EXTENSIONS_CONFIG_URI_FIELD,
                WORKFLOW_EXTENSIONS_DICTIONARIES_CONFIG_URI_FIELD);
        this.documentDescriptorStore = documentDescriptorStore;
        this.resourceClientLibrary = resourceClientLibrary;
    }

    /**
     * Where a RAG step's configuration is read from to refuse a document index.
     * Lazily, and optional so the store can still be built with {@code new}: then
     * the save check is skipped and retrieval's runtime skip is what holds.
     */
    private Provider<IRagStore> ragStore;

    @Inject
    void useRagStore(Provider<IRagStore> ragStore) {
        this.ragStore = ragStore;
    }

    @Override
    public IResourceStore.IResourceId create(WorkflowConfiguration workflowConfiguration) throws IResourceStore.ResourceStoreException {
        RuntimeUtilities.checkCollectionNoNullElements(workflowConfiguration.getWorkflowSteps(), WORKFLOW_EXTENSIONS_FIELD);
        refuseDocumentIndexSteps(workflowConfiguration);
        return super.create(workflowConfiguration);
    }

    /**
     * A workflow may not use a document index as a RAG step: a document index holds
     * users' and conversations' files, and a RAG step's retrieval answers every
     * user of the agent. This also covers an LLM task's {@code knowledgeBases} and
     * {@code enableWorkflowRag}, which only ever reach the workflow's own RAG
     * steps. A step is refused when the version it pins or the configuration's
     * current version is a document index, so pinning an earlier, ordinary version
     * of a promoted index does not get past it. The RAG side refuses the reverse
     * order (the flag turned on while a workflow uses the configuration); a step
     * whose configuration does not exist is left to the runtime skip in
     * {@code RagContextProvider}.
     *
     * @throws IllegalArgumentException
     *             naming the step
     */
    void refuseDocumentIndexSteps(WorkflowConfiguration workflowConfiguration) throws IResourceStore.ResourceStoreException {
        if (ragStore == null || workflowConfiguration == null || workflowConfiguration.getWorkflowSteps() == null) {
            return;
        }
        List<WorkflowConfiguration.WorkflowStep> steps = workflowConfiguration.getWorkflowSteps();
        for (int i = 0; i < steps.size(); i++) {
            // The same parser getWorkflowDescriptorsWithRagStep decides by. A step it
            // cannot read as a RAG reference (another host, malformed) is not judged
            // here: RagTask refuses a malformed one at deploy.
            DocumentIndexEligibility.Reference ragId = DocumentIndexEligibility.ragStepReference(ragStepUri(steps.get(i)));
            if (ragId == null) {
                continue;
            }
            // Both the version the step pins and the current one: a configuration
            // promoted to a document index stays one, and an earlier, ordinary
            // version in the 6.5.0 name layout retrieves without a tag filter — from
            // the same location, if the promotion kept it.
            IRagStore rags = ragStore.get();
            Integer currentVersion = currentVersionOf(rags, ragId.id());
            RagConfiguration current = currentVersion == null ? null : readOrNull(rags, ragId.id(), currentVersion);
            RagConfiguration pinned = ragId.version() == null || ragId.version().equals(currentVersion)
                    ? current
                    : readOrNull(rags, ragId.id(), ragId.version());
            if (DocumentIndexEligibility.namesDocumentIndex(pinned, current)) {
                throw new IllegalArgumentException("workflowSteps[" + i + "] uses RAG configuration " + ragId.id()
                        + ", which is a document index (\"documentIndex\": true). A document index holds users' documents "
                        + "and is never an agent's knowledge base; use an ordinary RAG configuration.");
            }
        }
    }

    /** The configuration's current version, or {@code null} when it has none. */
    private static Integer currentVersionOf(IRagStore rags, String id) throws IResourceStore.ResourceStoreException {
        try {
            IResourceStore.IResourceId current = rags.getCurrentResourceId(id);
            return current == null ? null : current.getVersion();
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    /**
     * That version of the configuration, or {@code null} when it does not exist.
     */
    private static RagConfiguration readOrNull(IRagStore rags, String id, Integer version) throws IResourceStore.ResourceStoreException {
        try {
            return rags.read(id, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    @Override
    @ConfigurationUpdate
    public Integer update(String id, Integer version, WorkflowConfiguration workflowConfiguration)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException {
        RuntimeUtilities.checkCollectionNoNullElements(workflowConfiguration.getWorkflowSteps(), WORKFLOW_EXTENSIONS_FIELD);
        refuseDocumentIndexSteps(workflowConfiguration);
        return super.update(id, version, workflowConfiguration);
    }

    @Override
    public List<DocumentDescriptor> getWorkflowDescriptorsContainingResource(String resourceURI, boolean includePreviousVersions)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {

        List<DocumentDescriptor> ret = new LinkedList<>();
        ReverseLookup lookup = reverseLookup(resourceURI, includePreviousVersions);
        int version = lookup.startVersion();

        do {
            addCurrentReferrers(referrersOf(lookup.uriWithoutVersion() + version), ret);
            version--;
        } while (includePreviousVersions && version >= 1);

        return ret;
    }

    @Override
    public List<DocumentDescriptor> getWorkflowDescriptorsWithRagStep(String ragConfigId) throws IResourceStore.ResourceStoreException {
        if (ragConfigId == null || ragConfigId.isBlank()) {
            throw new IResourceStore.ResourceStoreException("A RAG configuration id is required");
        }
        // Not referrersOf: storage matches a stored URI exactly, and a step's
        // config.uri is stored as submitted, so the forms that name this
        // configuration — extra query parameters, a negative version, none — cannot
        // be listed in advance. Every current workflow is read instead and its steps
        // decided by the parser refuseDocumentIndexSteps uses. One page, no paging: a
        // listing without a sort is not stable across pages, and one that may have
        // missed a workflow must not answer "unused".
        List<IResourceStore.IResourceId> current;
        try {
            current = resourceStorage.findResources(new IResourceFilter.QueryFilters[0], null, 0, IResourceStorage.MAX_RESULT_LIMIT);
        } catch (RuntimeException e) {
            throw new IResourceStore.ResourceStoreException("Could not list the workflows: " + e.getMessage(), e);
        }
        if (current.size() >= IResourceStorage.MAX_RESULT_LIMIT) {
            throw new IResourceStore.ResourceStoreException("More than " + (IResourceStorage.MAX_RESULT_LIMIT - 1)
                    + " workflows exist, too many to check every one of them for a RAG step");
        }
        List<DocumentDescriptor> ret = new ArrayList<>();
        for (IResourceStore.IResourceId workflowId : current) {
            String id = workflowId.getId();
            int version = workflowId.getVersion();
            WorkflowConfiguration workflow;
            try {
                IResourceStorage.IResource<WorkflowConfiguration> resource = resourceStorage.read(id, version);
                if (resource == null) {
                    // Updated since it was listed: its new version may use the configuration
                    // too, so it is read again rather than skipped. Only a workflow that no
                    // longer exists is left out.
                    Integer now = resourceStorage.getCurrentVersion(id);
                    if (now == null || now < 1) {
                        continue;
                    }
                    resource = resourceStorage.read(id, now);
                    if (resource == null) {
                        throw new IResourceStore.ResourceStoreException("Workflow " + id + " changed while it was being checked");
                    }
                    version = now;
                }
                workflow = resource.getData();
            } catch (IOException | RuntimeException e) {
                // Fail closed: the workflow that cannot be read may be the one that uses it.
                throw new IResourceStore.ResourceStoreException("Could not read workflow " + id + ": " + e.getMessage(), e);
            }
            if (workflow == null || workflow.getWorkflowSteps() == null) {
                continue;
            }
            // Case-insensitive: both backends read an id regardless of case (an ObjectId,
            // a ::uuid cast), so a step naming it in another case uses the same
            // configuration — and the id the RAG side asks with comes from a REST path.
            boolean uses = workflow.getWorkflowSteps().stream()
                    .map(step -> DocumentIndexEligibility.ragStepReference(ragStepUri(step)))
                    .anyMatch(reference -> reference != null && ragConfigId.equalsIgnoreCase(reference.id()));
            if (uses) {
                ret.add(descriptorOf(id, version));
            }
        }
        return ret;
    }

    /** A step's {@code config.uri}, or {@code null}. */
    private static Object ragStepUri(WorkflowConfiguration.WorkflowStep step) {
        return step == null || step.getConfig() == null ? null : step.getConfig().get("uri");
    }

    /**
     * The workflow's descriptor; one that is missing still counts, under the
     * workflow's resource URI, so a workflow without a descriptor is not left out.
     */
    private DocumentDescriptor descriptorOf(String id, int version) throws IResourceStore.ResourceStoreException {
        try {
            DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(id, version);
            if (descriptor != null) {
                return descriptor;
            }
        } catch (ResourceNotFoundException e) {
            // counted below, under its resource URI
        }
        DocumentDescriptor bare = new DocumentDescriptor();
        bare.setResource(URI.create(IRestWorkflowStore.resourceURI + id + VERSION_QUERY_PARAM + version));
        return bare;
    }

    /**
     * Adds the descriptor of each referrer that is its workflow's current version,
     * once per workflow; deleted workflows are skipped.
     */
    private void addCurrentReferrers(List<IResourceStore.IResourceId> referrers, List<DocumentDescriptor> ret)
            throws IResourceStore.ResourceStoreException {
        for (IResourceStore.IResourceId workflowId : referrers) {
            if (isStaleReference(workflowId.getId(), workflowId.getVersion())) {
                continue;
            }

            boolean alreadyContainsResource = ret.stream().anyMatch(resource -> {
                var id = RestUtilities.extractResourceId(resource.getResource()).getId();
                return id.equals(workflowId.getId());
            });
            if (alreadyContainsResource) {
                continue;
            }

            try {
                var packageDescriptor = documentDescriptorStore.readDescriptor(workflowId.getId(), workflowId.getVersion());
                ret.add(packageDescriptor);
            } catch (ResourceNotFoundException e) {
                // skip, as this resource is not available anymore due to deletion
            }
        }
    }

    @Override
    public List<IResourceStore.IResourceId> getWorkflowVersionsContainingResource(String resourceURI)
            throws IResourceStore.ResourceStoreException {
        ReverseLookup lookup = reverseLookup(resourceURI, true);
        Set<String> seen = new HashSet<>();
        List<IResourceStore.IResourceId> ret = new ArrayList<>();
        for (int version = lookup.startVersion(); version >= 1; version--) {
            for (IResourceStore.IResourceId workflowId : referrersOf(lookup.uriWithoutVersion() + version)) {
                if (seen.add(workflowId.getId() + "#" + workflowId.getVersion())) {
                    ret.add(workflowId);
                }
            }
        }
        return ret;
    }

    /** Where a reverse lookup for one resource URI starts. */
    private record ReverseLookup(String uriWithoutVersion, int startVersion) {
    }

    private ReverseLookup reverseLookup(String resourceURI, boolean walk) throws IResourceStore.ResourceStoreException {
        // Parsed, not scraped. The previous "everything after the last '='" split
        // threw NumberFormatException — undeclared by this interface — for any URI
        // without a version query or with a second query parameter, and callers such
        // as RestWorkflowStore.deleteResourceSafely feed step config.uri values in
        // verbatim. There the throw is caught and logged as "reference check failed",
        // so one unversioned reference turned cascade cleanup into a permanent no-op.
        URI parsedResourceUri = parseResourceUri(resourceURI);
        String resourceURIPart = RestUtilities.pathWithoutVersionQuery(parsedResourceUri);
        Integer version = resourceURIPart == null ? null : RestUtilities.extractResourceId(parsedResourceUri).getVersion();
        if (resourceURIPart == null || version == null || version < 1) {
            throw new IResourceStore.ResourceStoreException(
                    "Reverse lookup requires a versioned resource URI ('...?version=<n>' with n >= 1), got: " + resourceURI);
        }
        // Only a walk is clamped: an exact lookup is a fixed handful of queries, and
        // rewriting its version would answer for a version the caller did not ask
        // about.
        if (walk) {
            IResourceStore.IResourceId live = resourceClientLibrary.get().getCurrentResourceId(parsedResourceUri);
            version = ResourceUtilities.clampToLiveVersion(live == null ? null : live.getVersion(), version);
        }
        return new ReverseLookup(resourceURIPart + VERSION_QUERY_PARAM, version);
    }

    /**
     * Every workflow id/version, current or historical, that references exactly
     * {@code resourceURI} from a step's {@code config.uri} or a step's
     * dictionaries, sorted by id and then version, newest first.
     */
    private List<IResourceStore.IResourceId> referrersOf(String resourceURI) {
        List<IResourceStore.IResourceId> allIds = new LinkedList<>();

        // Search in config.uri field
        allIds.addAll(resourceStorage.findResourceIdsContaining(WORKFLOW_EXTENSIONS_CONFIG_URI_FIELD, resourceURI));
        allIds.addAll(resourceStorage.findHistoryResourceIdsContaining(WORKFLOW_EXTENSIONS_CONFIG_URI_FIELD, resourceURI));

        // Search in dictionaries config.uri field
        allIds.addAll(resourceStorage.findResourceIdsContaining(WORKFLOW_EXTENSIONS_DICTIONARIES_CONFIG_URI_FIELD, resourceURI));
        allIds.addAll(resourceStorage.findHistoryResourceIdsContaining(WORKFLOW_EXTENSIONS_DICTIONARIES_CONFIG_URI_FIELD, resourceURI));

        Comparator<IResourceStore.IResourceId> comparator = Comparator.comparing(IResourceStore.IResourceId::getId)
                .thenComparingInt(IResourceStore.IResourceId::getVersion).reversed();
        return allIds.stream().sorted(comparator).collect(Collectors.toList());
    }

    /**
     * {@code URI.create} on a caller-supplied string, with its unchecked
     * {@link IllegalArgumentException} turned into {@code null} so the single
     * validation branch above reports every malformed input the same way.
     */
    private static URI parseResourceUri(String resourceURI) {
        if (resourceURI == null || resourceURI.isBlank()) {
            return null;
        }
        try {
            return URI.create(resourceURI);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
