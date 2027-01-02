/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.PriceSaveCheck;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.approvals.ApprovalOverview;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.rag.model.EmbeddingParameters;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.MediaSourceSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.model.StoreParameters;
import ai.labs.eddi.configs.rag.model.VectorSpace;
import ai.labs.eddi.configs.rest.RestVersionInfo;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.modules.ingestion.IngestionBudgets;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.PinnedDestination;
import ai.labs.eddi.modules.ingestion.RagIngestionSchedules;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.Announced;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.OwedAt;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService.StillByHand;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import ai.labs.eddi.secrets.SecretResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.ws.rs.BadRequestException;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

/**
 * REST implementation for RAG (Knowledge Base) configuration store.
 */
@ApplicationScoped
@OrgBound
public class RestRagStore implements IRestRagStore {

    private static final Logger LOGGER = Logger.getLogger(RestRagStore.class);

    private final IRagStore ragStore;
    private final IJsonSchemaCreator jsonSchemaCreator;
    private final RestVersionInfo<RagConfiguration> restVersionInfo;
    private final ResourceAccessGuard resourceAccessGuard;
    private final RagSourceIngestionService sourceIngestionService;
    private final EmbeddingStoreFactory embeddingStoreFactory;
    private final KnowledgeBaseStorageGuard storageGuard;

    /**
     * Whether the caller may use the connections the sources name. Null when built
     * outside the container, where the check is skipped.
     */
    private SourceConnectionAccess sourceConnectionAccess;

    @Inject
    void useSourceConnectionAccess(SourceConnectionAccess access) {
        this.sourceConnectionAccess = access;
    }

    /**
     * Whether the caller belongs to the spaces whose secrets and variables a
     * knowledge base names. Null when built outside the container, where the check
     * is skipped.
     */
    private SpaceReferenceGuard spaceReferenceGuard;

    @Inject
    void useSpaceReferenceGuard(SpaceReferenceGuard guard) {
        this.spaceReferenceGuard = guard;
    }

    /**
     * Writes the audit record of vectors a deletion left in a store it did not
     * open. Null when built outside the container, where nothing is recorded.
     */
    private AdminActionRecorder adminActions;

    @Inject
    void useAdminActions(AdminActionRecorder recorder) {
        this.adminActions = recorder;
    }

    /**
     * Saving a knowledge base is using what it names: the server opens its vector
     * store later, for maintenance and for its deletion, with no caller to ask. So
     * whoever saves it must belong to every space whose secret or variable it names
     * — the rule ingestion and search apply when they run it.
     */
    private void requireSpaceMember(RagConfiguration configuration) {
        if (spaceReferenceGuard != null) {
            spaceReferenceGuard.requireSpaceMember(configuration, "knowledge base");
        }
    }

    /**
     * Whether this request may open the vector store of a knowledge base that is
     * already stored: its caller belongs to every space the stored document names.
     * A stored one may predate the rule, or its saver may have left the space.
     */
    private boolean mayOpenStoreOf(RagConfiguration stored) {
        return stored == null || spaceReferenceGuard == null || spaceReferenceGuard.isSpaceMember(stored, "knowledge base");
    }

    /**
     * Whether a removal may open the store, and the store parameters it was decided
     * for.
     *
     * @param pinned
     *            what the removal, or the record of what is left, has to use;
     *            {@code null} where no membership is asked for (the removal then
     *            expands the parameters itself) or the parameters could not be
     *            expanded, which is not allowed
     */
    private record StoreAccess(boolean allowed, PinnedDestination pinned) {

        /** Without the store parameters. */
        @Override
        public String toString() {
            return "StoreAccess[allowed=" + allowed + "]";
        }
    }

    /**
     * {@link #mayOpenStoreOf} for a removal: the store parameters are expanded
     * once, judged, and handed on, so a variable changed in between cannot make the
     * removal use a secret the caller was not judged by.
     */
    private StoreAccess storeAccessOf(String id, RagConfiguration stored) {
        boolean allowed = mayOpenStoreOf(stored);
        if (allowed && (stored == null || spaceReferenceGuard == null || !spaceReferenceGuard.isEnforcing())) {
            return new StoreAccess(true, null);
        }
        try {
            PinnedDestination pinned = sourceIngestionService.pinStore(id, stored);
            return new StoreAccess(allowed && spaceReferenceGuard.isSpaceMember(pinned.binding(), "knowledge base"), pinned);
        } catch (RuntimeException e) {
            LOGGER.warnf("The store parameters of knowledge base %s could not be expanded, so its store is not opened: %s",
                    LogSanitizer.sanitize(id), LogSanitizer.sanitize(e.getMessage()));
            return new StoreAccess(false, null);
        }
    }

    /**
     * The rules of a knowledge base with audience {@code OWNER}. Without the
     * container it knows no caller and refuses every one of them.
     */
    private KnowledgeBaseOwnerGuard ownerGuard = new KnowledgeBaseOwnerGuard();

    @Inject
    void useOwnerGuard(KnowledgeBaseOwnerGuard guard) {
        this.ownerGuard = guard;
    }

    /**
     * Which agents a personal knowledge base's owner lets answer from it. Null when
     * built outside the container, where the endpoints answer 503.
     */
    private KnowledgeBaseApprovals approvals;

    @Inject
    void useApprovals(KnowledgeBaseApprovals knowledgeBaseApprovals) {
        this.approvals = knowledgeBaseApprovals;
    }

    private KnowledgeBaseApprovals approvalsOf(String id) {
        if (approvals == null) {
            throw new ServiceUnavailableException("The approvals of this knowledge base cannot be read right now.");
        }
        restVersionInfo.requireViewAccess(id);
        return approvals;
    }

    @Override
    public ApprovalOverview readApprovals(String id, String agentId, Integer agentVersion) {
        try {
            return approvalsOf(id).overview(id, agentId, agentVersion);
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public ApprovalOverview.AgentApproval approveAgent(String id, String agentId, Integer agentVersion, String seen) {
        return approvalsOf(id).approve(id, agentId, agentVersion, seen);
    }

    @Override
    public Response revokeAgentApproval(String id, String agentId, Integer agentVersion) {
        approvalsOf(id).revoke(id, agentId, agentVersion);
        return Response.noContent().build();
    }

    /**
     * Before a permanent delete removes anything: afterwards nobody could repeat it
     * for an approval that is left.
     */
    private void forgetApprovalsFirst(String id) {
        if (approvals == null) {
            return;
        }
        try {
            approvals.forgetKnowledgeBase(id);
        } catch (RuntimeException e) {
            LOGGER.errorf("Knowledge base %s is not deleted: its approvals could not be removed: %s", LogSanitizer.sanitize(id),
                    LogSanitizer.sanitize(e.getMessage()));
            throw new ServiceUnavailableException("Nothing was deleted, because the approvals of agents for this knowledge base could not be "
                    + "removed just now. Repeat the permanent delete in a moment.");
        }
    }

    /**
     * Again after the delete, for an approval given meanwhile. One stored after
     * this is removed by the approving request, which finds the knowledge base
     * gone.
     */
    private void forgetApprovals(String id) {
        if (approvals == null) {
            return;
        }
        try {
            approvals.forgetKnowledgeBase(id);
        } catch (RuntimeException e) {
            LOGGER.errorf("Could not remove the approvals of deleted knowledge base %s: %s", LogSanitizer.sanitize(id),
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Resolves {@code ${vars:…}} in the embedding parameters an update compares:
     * {@code ${vars:embedding-model}} and the literal it holds are one model.
     */
    @Inject
    GlobalVariableResolver variables;

    /**
     * Records the previous vector space when an update changes the model of a
     * knowledge base that has no record yet; {@code null} when constructed directly
     * (tests), which skips it.
     */
    @Inject
    VectorSpaceGuard vectorSpaceGuard;

    @Inject
    public RestRagStore(IRagStore ragStore, IDocumentDescriptorStore documentDescriptorStore, IJsonSchemaCreator jsonSchemaCreator,
            ResourceAccessGuard resourceAccessGuard, RagSourceIngestionService sourceIngestionService,
            EmbeddingStoreFactory embeddingStoreFactory) {
        restVersionInfo = new RestVersionInfo<>(resourceURI, ragStore, documentDescriptorStore, resourceAccessGuard);
        this.ragStore = ragStore;
        this.resourceAccessGuard = resourceAccessGuard;
        this.jsonSchemaCreator = jsonSchemaCreator;
        this.sourceIngestionService = sourceIngestionService;
        this.embeddingStoreFactory = embeddingStoreFactory;
        // Built here from collaborators this class already has, rather than injected,
        // so every way of constructing it applies the same storage rules.
        this.storageGuard = new KnowledgeBaseStorageGuard(ragStore, documentDescriptorStore, resourceAccessGuard);
    }

    /**
     * Hands the guard the workflow lookup that decides whether
     * {@code documentIndex} may be turned on. A provider: workflows reach back to
     * RAG configurations.
     */
    @Inject
    void useWorkflowStore(Provider<IWorkflowStore> workflowStore) {
        storageGuard.useWorkflowStore(workflowStore);
    }

    @Override
    public Response readJsonSchema() {
        try {
            return Response.ok(jsonSchemaCreator.generateSchema(RagConfiguration.class)).build();
        } catch (Exception e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public List<DocumentDescriptor> readRagDescriptors(String filter, Integer index, Integer limit) {
        return restVersionInfo.readDescriptors(filter, index, limit);
    }

    @Override
    public RagConfiguration readRag(String id, Integer version) {
        RagConfiguration stored = restVersionInfo.read(id, version);
        // An administrator sees the document as stored, so a plaintext credential can
        // be found and moved into the vault; everyone else admitted here reads a copy
        // with literals redacted (M1 of the 2026-10-17 review) - see
        // ConfigSecretRedactor. ?version= reads go through the same path.
        RagConfiguration answer = resourceAccessGuard != null && resourceAccessGuard.isAdmin()
                ? stored
                : ConfigSecretRedactor.redact(stored, RagConfiguration.class);
        ownerGuard.hideFromOthers(answer);
        return answer;
    }

    /**
     * {@link #readRag} without the redaction, for the server-side work an editor's
     * request starts: ingestion builds the embedding model and store from this
     * document (a redacted {@code apiKey} would fail it), and upgrade and sync
     * compare against it and write it back. The same access check applies, and the
     * document never leaves the server.
     */
    public RagConfiguration readUnredacted(String id, Integer version) {
        return restVersionInfo.read(id, version);
    }

    @Override
    public Response updateRag(String id, Integer version, RagConfiguration ragConfiguration) {
        return update(id, version, ragConfiguration, true);
    }

    /**
     * {@link #updateRag} for a knowledge base that comes from an archive, a sync or
     * an upgrade, which its owner cannot edit first: settings that older versions
     * accepted and that the interactive save now refuses are brought into range or
     * kept, with a WARN naming the knowledge base and the field. Access, storage
     * rules and everything else are the same.
     */
    public Response updateRagLenient(String id, Integer version, RagConfiguration ragConfiguration) {
        return update(id, version, ragConfiguration, false);
    }

    /**
     * Keeps what an archive, a sync or an upgrade must not change in its owner's
     * personal knowledge base, before the update is written.
     * <p>
     * Where its vectors are stored: a fact about this deployment, like
     * {@code storeNamespace}, which an archive from elsewhere does not know. And
     * its sources, when the archive has none: an export made by somebody else
     * leaves them out and does not say so, and read as "all sources removed" the
     * update deleted everything they had ingested.
     * <p>
     * For the incoming document only, not for the undo of a failed import, which
     * has to put back what was stored. And only for the owner: anybody else's
     * update is refused, and with the sources in the document an earlier check
     * would name them and their connection.
     */
    public void keepPersonalSettings(String id, Integer version, RagConfiguration incoming) {
        if (incoming == null) {
            return;
        }
        RagConfiguration stored = readUnredacted(id, version);
        if (!KnowledgeBaseAudience.isOwnerOnly(stored) || !ownerGuard.isOwner(stored)) {
            return;
        }
        if (!Objects.equals(incoming.getStoreType(), stored.getStoreType())
                || !Objects.equals(incoming.getStoreParameters(), stored.getStoreParameters())) {
            LOGGER.warnf("Knowledge base %s belongs to one person; an import does not move it, so it keeps its vector store",
                    LogSanitizer.sanitize(id));
            incoming.setStoreType(stored.getStoreType());
            incoming.setStoreParameters(stored.getStoreParameters());
        }
        if ((incoming.getSources() == null || incoming.getSources().isEmpty()) && stored.getSources() != null
                && !stored.getSources().isEmpty()) {
            LOGGER.warnf("Knowledge base %s belongs to one person and arrives without sources; its stored sources are kept",
                    LogSanitizer.sanitize(id));
            incoming.setSources(stored.getSources());
            if (stored.getSources().stream().anyMatch(RestRagStore::readsMedia)) {
                // What such a source reads, and which models see it, is set there.
                incoming.setMultimodal(stored.getMultimodal());
            }
        }
    }

    private static boolean readsMedia(IngestionSource source) {
        return source != null && source.getSettings() != null && source.getSettings().getMedia() != null
                && source.getSettings().getMedia().isEnabled();
    }

    /**
     * Gives a source of an archive an id of its own when it has none, or when the
     * scrubber of an earlier release put its placeholder there: two such sources
     * would share the id, and with it their ingestion state.
     */
    public static void replaceUnusableSourceIds(RagConfiguration config) {
        if (config == null || config.getSources() == null) {
            return;
        }
        for (var source : config.getSources()) {
            if (source != null && (source.getId() == null || source.getId().isBlank() || source.getId().contains(SecretScrubber.REDACTED))) {
                source.setId(UUID.randomUUID().toString());
            }
        }
    }

    private static long redactedSourceIds(RagConfiguration config) {
        return config == null || config.getSources() == null
                ? 0
                : config.getSources().stream()
                        .filter(source -> source != null && source.getId() != null && source.getId().contains(SecretScrubber.REDACTED)).count();
    }

    private static final Set<RagConfiguration> TOLERATED = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * The one update older configurations go through — an import or a sync of an
     * archive, and an upgrade — whichever way the store was obtained: the lenient
     * update where the store is this class (it is also true of the CDI client
     * proxy, which subclasses it), the interactive one for anything else, such as a
     * test double.
     */
    public static Response updateOlderConfig(IRestRagStore store, String id, Integer version, RagConfiguration config) {
        return store instanceof RestRagStore lenient ? lenient.updateRagLenient(id, version, config) : store.updateRag(id, version, config);
    }

    /**
     * Keeps an older configuration usable on the lenient paths: retrieval settings
     * out of range are clamped, and what the interactive save would refuse (an
     * unknown store type, a host with a port, a blank name …) is kept, and said at
     * WARN.
     */
    public static void tolerateLegacySettings(RagConfiguration config) {
        if (config == null) {
            return;
        }
        // Said once per configuration object: a retried or tracked update presents the
        // same one again.
        synchronized (TOLERATED) {
            if (!TOLERATED.add(config)) {
                return;
            }
        }
        List<String> problems = config.findStrictProblems();
        if (config.clampRetrievalSettings()) {
            LOGGER.warnf("Knowledge base '%s': minScore or maxResults were outside the accepted range and were brought into it",
                    LogSanitizer.sanitize(config.getName()));
        }
        for (String problem : problems) {
            LOGGER.warnf("Knowledge base '%s': %s. Kept as it is: an interactive save would refuse it.", LogSanitizer.sanitize(config.getName()),
                    LogSanitizer.sanitize(problem));
        }
    }

    private Response update(String id, Integer version, RagConfiguration ragConfiguration, boolean interactive) {
        // Before the body is judged: a caller without EDIT should be told that,
        // rather than being handed validation errors about a resource they may not
        // change — and the 400s would also confirm the resource exists.
        restVersionInfo.requireEditAccess(id);
        prepareForWrite(ragConfiguration, interactive);
        requireSpaceMember(ragConfiguration);
        requireMayUseSourceConnections(ragConfiguration);
        // Read before writing: a source removed from sources[] must lose its
        // schedule, and afterwards there is nothing left to say which ones existed.
        // Not quietly: the document-index rules judge the update against this
        // version, and a read that failed would look like an ordinary knowledge base
        // — letting an update switch documentIndex off, or move the index's storage,
        // past both refusals. A failed read fails the update before anything is
        // written; one the store would refuse anyway (a missing or stale version)
        // fails it the same way.
        // Version 0 ("current") is resolved once, here, and the read and the write
        // both use the result: resolved twice, a promotion to a document index in
        // between would be judged against the version before it and then written
        // over. Pinned, the write of a superseded version is refused (409). The
        // restricted-provider check reads the same version.
        version = restVersionInfo.validateParameters(id, version);
        RagConfiguration previous = restVersionInfo.read(id, version);
        if (previous == null) {
            throw new IllegalStateException("Could not read knowledge base " + id + " to check the update against it");
        }
        requireMayAuthorProvider(ragConfiguration, previous);
        ownerGuard.prepareUpdate(previous, ragConfiguration, interactive);
        storageGuard.prepareUpdate(id, previous, ragConfiguration);
        requireSameLocation(id, previous, ragConfiguration);
        // A source that arrives without the id it is stored under - the documented
        // body carries none, an archive carries another instance's - is still that
        // source. Read as a new one, the stored one counts as removed, and the
        // cleanup below deletes everything it ingested and its uploaded files.
        IngestionSourceIdentity.keep(id, previous, ragConfiguration);
        if (!interactive && redactedSourceIds(previous) == 0) {
            // A redacted id that matched nothing. Where a stored source has the
            // placeholder itself, the two are one source, whatever it is called now.
            replaceUnusableSourceIds(ragConfiguration);
        }
        // After the identity is restored: a source that arrives without its stored id
        // is
        // found under it, so its recorded acknowledgement is kept, not stamped anew.
        acknowledgeMediaOrRefuse(ragConfiguration, previous);
        // Before the change is stored, and failing the update when it cannot be
        // recorded:
        // without a record of the previous space the first use would adopt the new
        // model
        // and mix its vectors with the old ones.
        // Only for the current version: a historical version is refused by the store
        // (409) after this point, and its model is not the one the vectors were
        // embedded with, so recording it would pin the wrong space.
        if (embeddingSpaceChanges(id, previous, ragConfiguration, true) && vectorSpaceGuard != null && !isHistoricalVersion(id, version)) {
            // A re-embed holds the rebuild mark and will put back the record it saw: a
            // model stored now would be recorded for vectors made by the old one.
            vectorSpaceGuard.requireNoReembedInFlight(id, previous);
            vectorSpaceGuard.adoptPreviousIfAbsent(id, previous);
        }
        Set<String> previousSourceIds = sourceIdsOf(previous);
        // Before the write, and before anything is announced. The store parameters the
        // caller was judged by are the ones everything below uses.
        PinnedDestination removeAt = requireMayRemoveSources(id, previous, ragConfiguration);
        // Before the write: a removal whose cleanup the vault grant would refuse is
        // refused here (403), rather than saved with its content left retrievable.
        sourceIngestionService.requireRemovalAuthorized(previous, ragConfiguration, removeAt);
        // On record before the write, so that no run of a source that takes a removed
        // one's place can write what the removal is about to take.
        List<Announced> announced = sourceIngestionService.announceRemovals(id, version, previous, ragConfiguration, removeAt);
        Response response;
        try {
            response = restVersionInfo.update(id, version, ragConfiguration);
        } catch (Exception e) {
            // Only when the store refused the update. After any other failure it may have
            // been stored all the same; a retry then decides by the version it finds.
            if (e instanceof IResourceStore.ResourceModifiedException || e instanceof IResourceStore.ResourceNotFoundException) {
                sourceIngestionService.withdrawAnnounced(announced);
            }
            throw e;
        }
        releaseSupersededInMemoryStore(id, previous, ragConfiguration);
        // It takes a running source run's claim, so the run writes nothing more, and
        // takes back what it still wrote once it has stopped
        // (RagSourceIngestionService.cleanUpAfterRun).
        forgetIngestionStateOnMove(id, previous, ragConfiguration);
        // Before the schedules, and only once the write succeeded: a source that is
        // gone from the document must not leave its documents answering questions.
        discardRemovedSources(id, previous, ragConfiguration, announced, removeAt);
        syncIngestionSchedules(response, id, ragConfiguration, previousSourceIds);
        return withEmbeddingSpaceWarning(response, id, previous, ragConfiguration);
    }

    /**
     * Removing a source empties it at the store the previous version names, and a
     * caller who is no member of a space that version uses may not make the server
     * connect there. Refused rather than saved with the content left behind: unlike
     * a deletion, the update can simply be made by someone who may.
     *
     * @return the store parameters the removal has to use, as
     *         {@link StoreAccess#pinned}; {@code null} also when no source goes
     */
    private PinnedDestination requireMayRemoveSources(String id, RagConfiguration previous, RagConfiguration updated) {
        if (!sourceIngestionService.removesSourceContent(previous, updated)) {
            return null;
        }
        StoreAccess access = storeAccessOf(id, previous);
        if (access.allowed()) {
            return access.pinned();
        }
        if (access.pinned() == null) {
            throw new ServiceUnavailableException("This update removes a source, but the parameters of the vector store that holds what it "
                    + "ingested could not be determined, so nothing was changed. The server log has the reason. Keep the source, or repeat "
                    + "the update once every variable those parameters name can be read.");
        }
        throw new ForbiddenException("This update removes a source, and what it ingested is in a vector store that uses secrets or "
                + "variables of a space you are not a member of, so it cannot be removed for you. Keep the source, or ask a member "
                + "of that space or an administrator to remove it.");
    }

    /**
     * One person's knowledge base keeps its persistent vector store: a deletion or
     * an erasure must find every document, and looks only where the configuration
     * says. A move would need the old place emptied and remembered across failures
     * and runs in flight, so it is refused. The in-memory store, which a new
     * knowledge base starts with, can be left: nothing there outlives the node.
     */
    private static void requireSameLocation(String id, RagConfiguration previous, RagConfiguration updated) {
        if (KnowledgeBaseAudience.isOwnerOnly(previous) && previous.getStoreType() != null && !"in-memory".equals(previous.getStoreType())
                && !Objects.equals(KnowledgeBaseStorage.locationKey(id, previous), KnowledgeBaseStorage.locationKey(id, updated))) {
            throw new BadRequestException("The vector store of a personal knowledge base cannot be changed once it is a persistent "
                    + "one: deleting or erasing it must find every document, and only this store is looked in. Create a new knowledge "
                    + "base for the other store and delete this one.");
        }
    }

    /**
     * @return empty when they are gone; {@link OwedAt#ITS_STORE} when the vault
     *         grant refused the removal, so nothing was opened;
     *         {@link OwedAt#UNKNOWN} when it failed otherwise, or the grant could
     *         not be checked, which is logged
     */
    private Set<OwedAt> removeVectorsQuietly(String id, RagConfiguration knowledgeBase, PinnedDestination pinned) {
        try {
            if (pinned == null) {
                embeddingStoreFactory.removeKnowledgeBaseVectors(id, knowledgeBase);
            } else {
                embeddingStoreFactory.removeKnowledgeBaseVectors(id, knowledgeBase, pinned.binding());
            }
            return Set.of();
        } catch (SecretResolver.SecretNotGrantedException e) {
            LOGGER.errorf("The vectors of personal knowledge base %s were not removed: %s", LogSanitizer.sanitize(id),
                    LogSanitizer.sanitize(e.getMessage()));
            return Set.of(RagSourceIngestionService.grantUnchecked(e) ? OwedAt.UNKNOWN : OwedAt.ITS_STORE);
        } catch (RuntimeException e) {
            LOGGER.errorf("Could not remove the vectors of personal knowledge base %s: %s", LogSanitizer.sanitize(id),
                    e.getClass().getSimpleName());
            return Set.of(OwedAt.UNKNOWN);
        }
    }

    /**
     * What an update answers with when it changes the embedding model of a
     * knowledge base that keeps its vectors where they are.
     *
     * <p>
     * A warning, not a refusal: the save is the only way to fix a model that was
     * wrong, a knowledge base that holds nothing yet loses nothing by it, and a
     * refusal would block imports and scripted updates that do not read response
     * bodies. The body is {@code {"warnings": [...], "code": ...}} next to the
     * usual {@code Location} header, and the refusal that follows (search and
     * ingest answer 409 until the knowledge base is re-embedded) is what makes the
     * change safe. Nothing is warned when the vectors move too — another store
     * location starts empty.
     */
    private Response withEmbeddingSpaceWarning(Response response, String id, RagConfiguration previous, RagConfiguration updated) {
        if (response == null || !embeddingSpaceChanges(id, previous, updated, false)) {
            return response;
        }
        VectorSpace before = VectorSpace.of(previous, resolvedEmbeddingParameters(previous));
        VectorSpace after = VectorSpace.of(updated, resolvedEmbeddingParameters(updated));
        IResourceId resourceId = resourceIdOf(response);
        String reembed = "POST /ragstore/rags/" + id + "/reembed"
                + (resourceId == null || resourceId.getVersion() == null ? "" : "?version=" + resourceId.getVersion());
        String warning = "The embedding model of this knowledge base changed from " + before.describe() + " to "
                + after.describe() + ". If its vector store already holds vectors, they were made by the old model: "
                + "searching and ingesting are refused until the knowledge base is re-embedded (" + reembed + ").";
        LOGGER.warnf("Knowledge base %s: %s", LogSanitizer.sanitize(id), LogSanitizer.sanitize(warning));
        return Response.fromResponse(response).type(MediaType.APPLICATION_JSON_TYPE)
                .entity(Map.of("warnings", List.of(warning), "code", "EMBEDDING_SPACE_CHANGED")).build();
    }

    /**
     * Whether an update changes the embedding model of a knowledge base that keeps
     * its vectors where they are (nothing is changed when the vectors move too:
     * another store location starts empty).
     */
    private boolean embeddingSpaceChanges(String id, RagConfiguration previous, RagConfiguration updated, boolean strict) {
        if (previous == null || updated == null) {
            return false;
        }
        // Resolver-aware, like the guard that records the space: ${vars:host} and the
        // host it stands for are one location.
        // Strict before the write: a location that cannot be resolved must fail the
        // update, not compare as "different" and skip recording the previous space.
        // After the write it only decides a warning, so it stays best effort.
        // The spaces are compared first (best effort, no location needed): a save
        // that keeps the model must not fail on a location it never uses.
        if (!VectorSpace.of(previous, resolvedEmbeddingParameters(previous))
                .conflictsWith(VectorSpace.of(updated, resolvedEmbeddingParameters(updated)))) {
            return false;
        }
        String location = resolvedLocation(id, updated, strict);
        return location != null && location.equals(resolvedLocation(id, previous, strict));
    }

    private String resolvedLocation(String id, RagConfiguration config, boolean strict) {
        if (vectorSpaceGuard != null) {
            try {
                return vectorSpaceGuard.locationOf(id, config);
            } catch (RuntimeException e) {
                if (strict) {
                    throw e;
                }
                // A variable that cannot be resolved now: compared as written.
            }
        }
        return KnowledgeBaseStorage.vectorSpaceLocation(id, config);
    }

    /**
     * The embedding parameters with their global variables resolved; as written
     * when they cannot be resolved right now (a reference then compares as the
     * reference, which at worst warns about a change that is none).
     */
    private Map<String, String> resolvedEmbeddingParameters(RagConfiguration config) {
        Map<String, String> params = config.getEmbeddingParameters();
        if (variables == null || params == null || params.isEmpty()) {
            return params;
        }
        try {
            Map<String, String> resolved = variables.resolveAll(params);
            return resolved == null ? params : resolved;
        } catch (RuntimeException e) {
            return params;
        }
    }

    /**
     * Frees the in-memory vector store an update leaves behind — moved to another
     * key (a rename in the 6.5.0 name layout, a switch to {@code storeNamespace:
     * "id"}), to another store type, or to another embedding model. Its documents
     * are unreachable or meaningless from now on, and an in-memory store is never
     * evicted on its own, so it would otherwise hold memory, and count against the
     * deployment's in-memory segment cap, until the next restart. An update that
     * keeps the store's key and the embedding configuration keeps the data.
     * <p>
     * Unlike the persistent stores, nothing is lost that the move rule below
     * protects: an in-memory store does not survive a restart in any case, and the
     * sources re-embed into the store the knowledge base now addresses.
     */
    private void releaseSupersededInMemoryStore(String id, RagConfiguration previous, RagConfiguration updated) {
        try {
            embeddingStoreFactory.dropSupersededInMemoryStore(id, previous, updated);
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not release the in-memory vector store knowledge base %s no longer uses",
                    LogSanitizer.sanitize(id));
        }
    }

    /**
     * Forgets what each source has ingested when an update moves the knowledge
     * base's vectors to another location.
     *
     * <p>
     * Ingestion state is keyed by the knowledge base's id, so a move — a 6.5.0
     * name-layout knowledge base being renamed or switched to the per-id layout, a
     * changed store type or explicit table — sends retrieval to a new, empty
     * location while every document still looks "unchanged": runs keep reporting
     * success and the agent retrieves nothing, for ever. Clearing the state makes
     * the next run repopulate the new location. Renaming a knowledge base in the
     * per-id layout does not move it, and keeps its state.
     *
     * <p>
     * The chunks in the old location are left there: they are no longer reachable
     * through this configuration, and deleting data on a save is worse than leaving
     * it. Drop the old table or collection if it is not wanted. One person's
     * knowledge base only leaves the in-memory store, see
     * {@link #requireSameLocation}.
     */
    private void forgetIngestionStateOnMove(String id, RagConfiguration previous, RagConfiguration updated) {
        if (previous == null || updated == null) {
            return;
        }
        String before = KnowledgeBaseStorage.locationKey(id, previous);
        String after = KnowledgeBaseStorage.locationKey(id, updated);
        if (Objects.equals(before, after)) {
            return;
        }
        if (updated.getSources() == null || updated.getSources().isEmpty()) {
            return;
        }
        LOGGER.warnf("Knowledge base %s now stores its vectors somewhere else (it was renamed in the 6.5.0 name layout, "
                + "switched layout, or its store changed), so ingestion state is being cleared and the next run of each "
                + "source will re-ingest into the new location. Chunks in the old location are left untouched.",
                LogSanitizer.sanitize(id));
        for (var source : updated.getSources()) {
            try {
                // Not the run-claimed purge: a rename cannot wait for a run to end,
                // and a run in flight stops once its row is gone.
                sourceIngestionService.forgetStateAfterRename(id, source);
            } catch (RuntimeException e) {
                LOGGER.errorf(e, "Could not clear ingestion state after renaming knowledge base %s; its sources "
                        + "will report every document as unchanged until they are purged by hand",
                        LogSanitizer.sanitize(id));
            }
        }
    }

    /**
     * Takes back what a removed source put into the knowledge base.
     *
     * <p>
     * Logged rather than thrown, like the schedule sync above: the knowledge base
     * itself saved correctly and refusing the write would be worse. But the failure
     * has to be visible — what is left behind is content the operator believes is
     * gone.
     */
    private void discardRemovedSources(String id, RagConfiguration previous, RagConfiguration updated, List<Announced> announced,
                                       PinnedDestination removeAt) {
        try {
            sourceIngestionService.discardRemovedSources(id, previous, updated, announced, removeAt);
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Could not remove what the sources dropped from knowledge base %s had ingested; "
                    + "their chunks stay retrievable and nothing lists them", LogSanitizer.sanitize(id));
        }
    }

    @Override
    public Response createRag(RagConfiguration ragConfiguration) {
        prepareForWrite(ragConfiguration);
        requireSpaceMember(ragConfiguration);
        requireMayUseSourceConnections(ragConfiguration);
        requireMayAuthorProvider(ragConfiguration, null);
        ownerGuard.prepareCreate(ragConfiguration);
        acknowledgeMediaOrRefuse(ragConfiguration, null);
        storageGuard.prepareNew(ragConfiguration, true);
        Response response = restVersionInfo.create(ragConfiguration);
        syncIngestionSchedules(response, null, ragConfiguration, Set.of());
        return response;
    }

    /**
     * Whether this knowledge base still has a current version after a delete.
     * Schedules belong to the knowledge base rather than to one version, so they
     * only go once nothing is left to crawl for.
     *
     * <p>
     * One lookup. {@code getCurrentResourceId} throws once the current row is
     * soft-deleted and succeeds while one exists, which is exactly this question.
     * An earlier version probed every version number up to the one in the request —
     * a loop sized by user input, so {@code ?version=2000000000} asked the server
     * for two billion reads (CodeQL flagged the arithmetic; the loop was the real
     * problem).
     */
    /** Whether {@code version} is known to be older than the current one. */
    private boolean isHistoricalVersion(String id, Integer version) {
        try {
            IResourceId current = restVersionInfo.getCurrentResourceId(id);
            return current != null && current.getVersion() != null && version != null && !current.getVersion().equals(version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    private boolean hasCurrentVersion(String id) {
        try {
            return restVersionInfo.getCurrentResourceId(id) != null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return false;
        }
    }

    /**
     * A source that names a connection — a Google Drive source's service account —
     * copies what that account can read into this knowledge base, on a schedule if
     * it has one. Saving it is using the connection, so the caller needs USE on
     * each one named (see {@link SourceConnectionAccess}); every save checks, since
     * a scope change under the same connection changes what it copies.
     */
    private void requireMayUseSourceConnections(RagConfiguration ragConfiguration) {
        if (sourceConnectionAccess == null) {
            return;
        }
        sourceConnectionAccess.refusalFor(ragConfiguration).ifPresent(refusal -> {
            throw new BadRequestException(refusal);
        });
    }

    /**
     * Refuses an embedding provider that authenticates with the server's own cloud
     * identity from a caller who is not an administrator, unless {@code previous}
     * already had exactly that setting — see {@link LlmProviderAuthorPolicy}.
     */
    private void requireMayAuthorProvider(RagConfiguration candidate, RagConfiguration previous) {
        if (llmProviderAuthorPolicy != null) {
            llmProviderAuthorPolicy.requireMayAuthor(candidate, previous, "rag");
        }
    }

    // Field-injected so the direct constructions in tests keep compiling; null
    // there, which skips the check.
    @Inject
    LlmProviderAuthorPolicy llmProviderAuthorPolicy;

    private RagConfiguration readQuietly(String id, Integer version) {
        try {
            return restVersionInfo.read(id, version);
        } catch (Exception e) {
            // Exception: a missing version arrives as an undeclared checked one, and it is
            // the ordinary case of a permanent delete that follows a soft one. A store that
            // could not be read is not: deleting on regardless would skip the cleanup.
            if (e instanceof IResourceStore.ResourceStoreException) {
                throw sneakyThrow(e);
            }
            return null;
        }
    }

    private static Set<String> sourceIdsOf(RagConfiguration configuration) {
        if (configuration == null || configuration.getSources() == null) {
            return Set.of();
        }
        return configuration.getSources().stream()
                .map(RagSourceIngestionService::sourceIdOf)
                .collect(Collectors.toSet());
    }

    /**
     * Makes the stored ingestion schedules match what was just written.
     *
     * <p>
     * A failure here is logged loudly rather than thrown: the knowledge base itself
     * saved correctly, and refusing the write would be worse. But it must be
     * visible — the draft this replaces swallowed the same failure and returned 201
     * for a source that looked scheduled and never ran.
     */
    private void syncIngestionSchedules(Response response, String knownId, RagConfiguration ragConfiguration,
                                        Set<String> previousSourceIds) {
        if (ragConfiguration == null
                || ((ragConfiguration.getSources() == null || ragConfiguration.getSources().isEmpty())
                        && previousSourceIds.isEmpty())) {
            // Nothing to add and nothing that used to exist — no schedule work.
            return;
        }
        IResourceId resourceId = resourceIdOf(response);
        String id = knownId != null ? knownId : resourceId == null ? null : resourceId.getId();
        if (id == null) {
            LOGGER.errorf("Could not determine the id of the knowledge base just written, so its ingestion "
                    + "schedules were NOT synchronised. Sources with a cron will not run until it is saved again.");
            return;
        }
        Integer version = resourceId == null ? null : resourceId.getVersion();
        try {
            sourceIngestionService.syncSchedules(id, version, ragConfiguration, previousSourceIds);
        } catch (RuntimeException e) {
            LOGGER.errorf(e, "Ingestion schedules for knowledge base %s were NOT synchronised. Sources with a "
                    + "cron will not run until it is saved again.", LogSanitizer.sanitize(id));
        }
    }

    private static IResourceId resourceIdOf(Response response) {
        if (response == null || response.getLocation() == null) {
            return null;
        }
        try {
            return RestUtilities.extractResourceId(response.getLocation());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Enforces at the write boundary what the engine can actually honour, so an
     * unusable knowledge base can never be persisted in the first place.
     * <p>
     * Historically documented but never implemented chunk strategies are rewritten
     * to the behavior ingestion always applied, which keeps knowledge bases created
     * against the old documentation updatable and importable (this method is also
     * on the import path via {@code RestImportService.updateRag}). Anything else
     * the engine cannot implement is rejected with an actionable 400 instead of
     * being accepted and silently ignored.
     * <p>
     * Retrieval deliberately does <em>not</em> enforce this — see
     * {@link RagConfiguration#findUnsupportedSettings()}.
     */
    private void prepareForWrite(RagConfiguration ragConfiguration) {
        prepareForWrite(ragConfiguration, true);
    }

    private void prepareForWrite(RagConfiguration ragConfiguration, boolean interactive) {
        if (ragConfiguration == null) {
            // RestVersionInfo rejects null with its own error message.
            return;
        }
        // A document read through the redacted view must not be stored with the
        // marker in place of the credential — see RedactionMarkerGuard.
        RedactionMarkerGuard.requireNone(ragConfiguration);

        normalizeLegacyChunkStrategy(ragConfiguration);
        warnOnPlaintextSecrets(ragConfiguration);

        try {
            // Before assignSourceIds, which would dereference a null entry and answer
            // a bad request with a 500.
            requireNoNullSources(ragConfiguration);
            if (!interactive && redactedSourceIds(ragConfiguration) > 1) {
                // Several would be refused as duplicates. A single one is looked at once the
                // stored sources are known, see update().
                replaceUnusableSourceIds(ragConfiguration);
            }
            assignSourceIds(ragConfiguration);
            if (interactive) {
                ragConfiguration.validate();
            } else {
                tolerateLegacySettings(ragConfiguration);
                ragConfiguration.validateLenient();
            }
            requirePricedBudgets(ragConfiguration, interactive);
            requireValidCronExpressions(ragConfiguration);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage(), e);
        }
    }

    /**
     * §9: with {@code eddi.rag.multimodal.require-paid-tier-ack} on, a source that
     * reads media must also acknowledge a paid tier. And every acknowledgement is
     * recorded — who, and when — by the server: a value the request carries is
     * replaced, so it cannot be backdated or attributed to someone else. Kept
     * across saves while the acknowledgement stays given.
     */
    private void acknowledgeMediaOrRefuse(RagConfiguration config, RagConfiguration previous) {
        try {
            acknowledgeMedia(config, previous);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage(), e);
        }
    }

    void acknowledgeMedia(RagConfiguration config, RagConfiguration previous) {
        if (config.getSources() == null) {
            return;
        }
        for (IngestionSource source : config.getSources()) {
            MediaSourceSettings media = source.getSettings() == null ? null : source.getSettings().getMedia();
            if (media == null || !media.isEnabled()) {
                continue;
            }
            if (requirePaidTierAck && !media.isAcknowledgePaidTier()) {
                throw new IllegalArgumentException("settings.media of ingestion source '" + source.getName()
                        + "': this deployment requires acknowledgePaidTier — the provider keys used for media must "
                        + "be on a paid tier, whose terms do not use the content to improve the model");
            }
            if (!media.isAcknowledgeProviderProcessing()) {
                media.setAcknowledgedBy(null);
                media.setAcknowledgedAt(null);
                continue;
            }
            MediaSourceSettings before = previousMedia(previous, source);
            if (before != null && before.isEnabled() && before.isAcknowledgeProviderProcessing()
                    && before.getAcknowledgedBy() != null) {
                media.setAcknowledgedBy(before.getAcknowledgedBy());
                media.setAcknowledgedAt(before.getAcknowledgedAt());
                continue;
            }
            String principal = resourceAccessGuard == null ? null : resourceAccessGuard.currentPrincipal();
            media.setAcknowledgedBy(principal == null ? "anonymous" : principal);
            media.setAcknowledgedAt(Instant.now().toString());
            LOGGER.infof("Media provider processing acknowledged for source '%s' of knowledge base '%s' by %s",
                    LogSanitizer.sanitize(source.getName()), LogSanitizer.sanitize(config.getName()),
                    LogSanitizer.sanitize(media.getAcknowledgedBy()));
        }
    }

    private static MediaSourceSettings previousMedia(RagConfiguration previous, IngestionSource source) {
        if (previous == null) {
            return null;
        }
        IngestionSource before = previous.findSource(source.effectiveId());
        return before == null || before.getSettings() == null ? null : before.getSettings().getMedia();
    }

    @ConfigProperty(name = "eddi.rag.multimodal.require-paid-tier-ack", defaultValue = "false")
    boolean requirePaidTierAck = false;

    // Visible for testing
    /**
     * Parameter names, in {@code embeddingParameters} and {@code storeParameters},
     * that hold a credential.
     * <p>
     * A vector store's connection parameters are not only API keys: pgvector takes
     * a database {@code password}, Elasticsearch a {@code password} and an
     * {@code apiKey}, MongoDB Atlas a {@code connectionString} whose userinfo
     * carries both.
     */
    static final Set<String> SECRET_PARAMETER_NAMES = Set.of("apikey", "password", "connectionstring", "token", "accesstoken",
            "secretkey", "secretaccesskey", "clientsecret", "privatekey");

    /**
     * Warns — rather than rejects — when a knowledge base stores a credential in
     * plaintext.
     * <p>
     * The same trade-off {@code RestLlmStore} and
     * {@code RestChannelIntegrationStore} already made, and for the same reasons: a
     * plaintext value is returned verbatim by {@code GET /ragstore/rags/{id}} and
     * lands in exports, but whether a value is a secret is a guess from its key
     * name, and rejecting would break every existing knowledge base on its next
     * update — including on the vault-less instances EDDI ships as the default. A
     * log line naming the parameter is the honest amount of certainty.
     * <p>
     * RAG was the one credential-carrying store with no such warning, which is how
     * a plaintext key here could stay invisible while the equivalent in an LLM
     * config was flagged. The value itself is never logged.
     */
    private static void warnOnPlaintextSecrets(RagConfiguration config) {
        for (String parameter : plaintextSecretParameters(config)) {
            LOGGER.warnf("Knowledge base '%s' stores %s in plaintext — it is returned verbatim by "
                    + "GET /ragstore/rags/{id} and included in exports. Store it in the secrets vault and "
                    + "reference it as ${vault:<key>} instead; it is resolved at retrieval time.",
                    LogSanitizer.sanitize(config.getName()), LogSanitizer.sanitize(parameter));
        }
    }

    // Visible for testing
    /**
     * The credential parameters of {@code config} whose value is a literal rather
     * than a reference ({@code ${vault:…}}, {@code ${connection:…}}) or a template
     * ({@code {properties.x}}).
     */
    static List<String> plaintextSecretParameters(RagConfiguration config) {
        List<String> found = new ArrayList<>();
        if (config == null) {
            return found;
        }
        collectPlaintextSecrets(config.getEmbeddingParameters(), "embeddingParameters", found);
        collectPlaintextSecrets(config.getStoreParameters(), "storeParameters", found);
        if (config.getMultimodal() != null && config.getMultimodal().getCompanionText() != null) {
            // The companion model's key is as much a credential as the embedding model's.
            collectPlaintextSecrets(config.getMultimodal().getCompanionText().getParameters(),
                    "multimodal.companionText.parameters", found);
        }
        return found;
    }

    private static void collectPlaintextSecrets(Map<String, String> parameters, String mapName, List<String> sink) {
        if (parameters == null) {
            return;
        }
        for (var parameter : parameters.entrySet()) {
            String name = parameter.getKey();
            String value = parameter.getValue();
            // A "{" means a reference or template — ${vault:…}, ${connection:…},
            // {properties.x} — resolved at runtime rather than a literal secret.
            // Deliberately the same test RestLlmStore applies: two different
            // answers to "is this a literal?" would be a bug waiting to happen.
            if (name != null && SECRET_PARAMETER_NAMES.contains(name.toLowerCase(Locale.ROOT)) && value != null && !value.isBlank()
                    && !value.contains("{")) {
                sink.add(mapName + "." + name);
            }
        }
    }

    /**
     * Strips a copy's inherited ingestion identity: new ids, and no schedule until
     * an operator asks for one.
     */
    private void detachIngestionSources(RagConfiguration ragConfiguration) {
        if (ragConfiguration == null || ragConfiguration.getSources() == null) {
            return;
        }
        for (var source : ragConfiguration.getSources()) {
            source.setId(UUID.randomUUID().toString());
            source.setCron(null);
        }
    }

    private void requireNoNullSources(RagConfiguration ragConfiguration) {
        if (ragConfiguration.getSources() == null) {
            return;
        }
        if (ragConfiguration.getSources().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("The sources list contains a null entry");
        }
    }

    /**
     * A dollar budget nothing can price would let every document through; refused
     * here rather than at the first run. The rule is
     * {@link IngestionBudgets#requirePricedBudgets}, shared with the ZIP import.
     * <p>
     * A store that cannot hold or index what a large source brings in is refused
     * here too ({@link KnowledgeBaseSizing}), before a backfill is paid for. Not at
     * import: an archive cannot be edited first, and a run of such a knowledge base
     * is refused at its start anyway.
     */
    private static void requirePricedBudgets(RagConfiguration ragConfiguration, boolean interactive) {
        IngestionBudgets.requirePricedBudgets(ragConfiguration);
        // Not on a lenient write: a merge that failed must be able to put back what
        // was stored.
        String sizing = interactive ? KnowledgeBaseSizing.findProblem(ragConfiguration) : null;
        if (sizing != null) {
            throw new IllegalArgumentException(sizing);
        }
    }

    /**
     * A cron the scheduler cannot parse is refused here, where the operator is
     * waiting for an answer. Stored, it becomes a schedule that simply never fires,
     * and the source looks scheduled on every screen that shows it.
     * <p>
     * The rule itself lives in {@link RagIngestionSchedules#requireValidCrons},
     * because this is not the only way a knowledge base is written: importing a ZIP
     * creates one through the store directly, and a second copy of the check would
     * have been a second chance to forget it.
     */
    private void requireValidCronExpressions(RagConfiguration ragConfiguration) {
        RagIngestionSchedules.requireValidCrons(ragConfiguration);
        // The deployment's minimum interval, which every other schedule already
        // answers to through the schedule API.
        sourceIngestionService.requireAllowedIntervals(ragConfiguration);
    }

    /**
     * Gives every ingestion source a stable id.
     *
     * <p>
     * The id is what the run, preview, history and purge endpoints address, and
     * what ingestion state is keyed by — so a source that arrives without one (the
     * normal case when the Manager adds it) must get one that then never changes.
     * Falling back to the source's <em>name</em> would mean renaming a source
     * orphaned everything it had ingested.
     */
    private void assignSourceIds(RagConfiguration ragConfiguration) {
        if (ragConfiguration.getSources() == null) {
            return;
        }
        for (var source : ragConfiguration.getSources()) {
            if (source.getId() == null || source.getId().isBlank()) {
                source.setId(UUID.randomUUID().toString());
            }
        }
    }

    /**
     * The half of {@link #prepareForWrite} that is always safe to apply: rewrite a
     * legacy strategy to what ingestion actually did, and say so.
     * <p>
     * Duplication uses only this half. Rejecting there would mean the store happily
     * serves a document through {@code readRag} that it then refuses to copy — a
     * new failure mode for data that already exists, rather than a guard against
     * creating bad data. Every other {@code duplicate*} endpoint declines to
     * validate for the same reason.
     */
    private void normalizeLegacyChunkStrategy(RagConfiguration ragConfiguration) {
        if (ragConfiguration == null) {
            return;
        }

        String normalized = ragConfiguration.normalizeLegacyChunkStrategy();
        if (normalized != null) {
            LOGGER.warnf("Knowledge base '%s': %s", LogSanitizer.sanitize(ragConfiguration.getName()), LogSanitizer.sanitize(normalized));
        }
    }

    @Override
    public Response deleteRag(String id, Integer version, Boolean permanent, Boolean force) {
        // The access check first (the delete below makes it again): the refusal for
        // the default index says what the deployment's property names, which is for
        // a caller who may delete this configuration only.
        restVersionInfo.requireOwnAccess(id);
        // The version the delete will act on (0 names the current one), resolved once:
        // the default-index check below and the delete must mean the same version.
        version = restVersionInfo.validateParameters(id, version);
        requireNotTheDefaultIndex(id, version, Boolean.TRUE.equals(permanent));
        // Read before deleting: afterwards there is nothing left to tell us which
        // schedules belonged to this knowledge base, and an orphaned schedule keeps
        // crawling a third-party site on behalf of a config that no longer exists.
        RagConfiguration deleted = readQuietly(id, version);
        // There, but not readable: what it holds is then not removed by this delete.
        boolean unreadable = deleted == null && hasCurrentVersion(id);
        List<String> leftBehind = new ArrayList<>();
        // Whether the answer already covers every removal on record.
        boolean recordsAnswered = false;
        if (Boolean.TRUE.equals(permanent)) {
            recordsAnswered = removePersonalContentFirst(id, version, Boolean.TRUE.equals(force), leftBehind);
        }
        Response response = restVersionInfo.delete(id, version, permanent, Boolean.TRUE.equals(force));

        if (Boolean.TRUE.equals(permanent)) {
            forgetApprovals(id);
        }

        // Only once no readable version is left. Deleting an OLD version of a
        // knowledge base that is still deployed at a newer one used to remove the
        // live version's schedules, so it silently stopped crawling.
        boolean gone = Boolean.TRUE.equals(permanent) || isGone(id, leftBehind);
        if (deleted != null && gone) {
            // A stored knowledge base may name a space its deleter is no member of. The
            // deletion still completes, but opens nothing: the schedules, the ingestion
            // state and the uploaded files go, the store is left as it is, and the answer
            // says what is left there.
            StoreAccess access = storeAccessOf(id, deleted);
            boolean mayOpenStore = access.allowed();
            Set<OwedAt> owedAt = EnumSet.noneOf(OwedAt.class);
            try {
                if (mayOpenStore) {
                    owedAt.addAll(sourceIngestionService.removeSchedules(id, deleted, access.pinned()));
                } else {
                    // What is EDDI's own (schedules, state, uploaded files) goes all the same.
                    sourceIngestionService.eraseContentWithoutStore(id, deleted);
                }
            } catch (RuntimeException e) {
                owedAt.add(OwedAt.UNKNOWN);
                LOGGER.errorf(e, "Could not remove ingestion schedules for knowledge base %s",
                        LogSanitizer.sanitize(id));
            }
            boolean personal = KnowledgeBaseAudience.isOwnerOnly(deleted);
            boolean directUnknown = false;
            if (!mayOpenStore) {
                // Only where an ordinary delete would have removed something: what a
                // shared knowledge base was handed directly is kept by every delete.
                boolean hasSources = deleted.getSources() != null && !deleted.getSources().isEmpty();
                if (leftBehind.isEmpty() && holdsVectorsElsewhere(deleted) && (personal || hasSources)) {
                    leftBehind.add(leftInStore(id, deleted, null));
                }
            } else if (!recordsAnswered || leftBehind.isEmpty()) {
                // Not after a permanent delete that already answered for the content.
                if (personal && leftBehind.isEmpty()) {
                    // Its sources' content went with the schedules; this is what was
                    // ingested directly. One person's documents must not outlive the
                    // knowledge base.
                    Set<OwedAt> direct = removeVectorsQuietly(id, deleted, access.pinned());
                    directUnknown = direct.contains(OwedAt.UNKNOWN);
                    owedAt.addAll(direct);
                }
                if (owedAt.contains(OwedAt.ITS_STORE)) {
                    leftBehind.add(owedUntilGranted(id, deleted, personal && !Boolean.TRUE.equals(permanent)));
                }
                if (owedAt.contains(OwedAt.ANOTHER_STORE)) {
                    leftBehind.add(OWED_AT_ANOTHER_STORE);
                }
                recordsAnswered = true;
            }
            if (owedAt.contains(OwedAt.UNKNOWN)) {
                // Whatever else is said: no other sentence covers it, and it covers a
                // removal on record.
                String said = notChecked(id, directUnknown && !Boolean.TRUE.equals(permanent));
                if (!leftBehind.contains(said)) {
                    leftBehind.add(said);
                }
                recordsAnswered = true;
            }
            // Same rule as the schedules: deleting an old version of a knowledge base
            // that is still live at a newer one must not empty its in-memory store.
            try {
                embeddingStoreFactory.dropInMemoryStore(id, deleted);
            } catch (RuntimeException e) {
                LOGGER.errorf(e, "Could not release the in-memory vector store of deleted knowledge base %s",
                        LogSanitizer.sanitize(id));
            }
        } else if (unreadable && !recordsAnswered && leftBehind.isEmpty() && gone) {
            LOGGER.errorf("Knowledge base %s could not be read before it was deleted, so its schedules and its content were not removed",
                    LogSanitizer.sanitize(id));
            leftBehind.add(notChecked(id, false));
            recordsAnswered = true;
        }
        if (!recordsAnswered && gone) {
            addStillOnRecord(id, leftBehind);
        }
        return withLeftBehind(response, leftBehind);
    }

    /**
     * Whether an ordinary delete that has been made left no version in use. When
     * that cannot be told, nothing may be cleaned up, because a newer version may
     * be live, and the answer says so: the delete itself is done.
     */
    private boolean isGone(String id, List<String> leftBehind) {
        try {
            return !hasCurrentVersion(id);
        } catch (Exception e) {
            LOGGER.errorf(e, "Knowledge base %s was deleted, but it could not be read whether a newer version is in use, so its schedules, "
                    + "its uploaded files and its vectors were not removed", LogSanitizer.sanitize(id));
            leftBehind.add("The knowledge base is deleted, but it could not be checked whether a newer version of it is in use, so its "
                    + "schedules, uploaded files and vectors were left in place, and nothing retries that. The server log has the reason.");
            return false;
        }
    }

    /**
     * Says that a removal is still on record, for a deletion that judged none of
     * them: its caller may not open the store, or nothing of the knowledge base was
     * left to read. It names no store.
     */
    private void addStillOnRecord(String id, List<String> leftBehind) {
        try {
            if (sourceIngestionService.owesARemoval(id)) {
                leftBehind.add("The knowledge base is deleted, but the removal of content it held is still on record from before. EDDI "
                        + "retries it by itself; the server log says what it waits for.");
            }
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Could not read the removals knowledge base %s is owed, so its deletion cannot say what is left",
                    LogSanitizer.sanitize(id));
            leftBehind.add(notChecked(id, false));
        }
    }

    /** Whether the knowledge base keeps its vectors outside this process. */
    private static boolean holdsVectorsElsewhere(RagConfiguration knowledgeBase) {
        return knowledgeBase.getStoreType() != null && !"in-memory".equals(knowledgeBase.getStoreType());
    }

    /** Where a knowledge base's vectors are, for a person who has to find them. */
    private static String whereVectorsAre(String id, RagConfiguration knowledgeBase) {
        String parameter = KnowledgeBaseStorage.physicalNameParameter(knowledgeBase.getStoreType());
        String place;
        try {
            place = parameter == null ? "" : " " + parameter + " '" + KnowledgeBaseStorage.physicalName(id, knowledgeBase) + "'";
        } catch (RuntimeException e) {
            place = "";
        }
        String tag;
        try {
            tag = KnowledgeBaseStorage.chunkKbId(id, knowledgeBase);
        } catch (RuntimeException e) {
            tag = id;
        }
        return "the " + knowledgeBase.getStoreType() + " store" + place + ", in the entries whose metadata '"
                + KnowledgeBaseStorage.METADATA_KB_ID + "' is '" + tag + "'";
    }

    /**
     * The sentence for vectors a deletion left because its caller may not make the
     * server open the store; logged and put on the audit record as well, since no
     * retry will ever remove them.
     *
     * @param permanentVersion
     *            the version a permanent delete named: what is left is then on
     *            record and the same delete by a permitted caller removes it.
     *            {@code null} when nothing is on record
     */
    private String leftInStore(String id, RagConfiguration knowledgeBase, Integer permanentVersion) {
        return "The knowledge base is deleted, but its vectors were not removed: its vector store uses secrets or variables of a space "
                + "you are not a member of, or EDDI could not determine them, so it did not connect to it for you. They remain in "
                + logLeftInStore(id, knowledgeBase, permanentVersion) + ". "
                + (permanentVersion == null
                        ? "Ask a member of that space or an administrator to delete those entries in the store"
                        : "Ask an administrator, or a member of that space who may delete this knowledge base, to repeat this delete (DELETE "
                                + "/ragstore/rags/" + id + "?version=" + permanentVersion + "&permanent=true), which removes them; until "
                                + "then a data erasure of the owner names them as outstanding")
                + "; this is also written to the server log and the audit ledger.";
    }

    /**
     * {@link #leftInStore} for what an earlier permanent delete left. The store is
     * then known from a record the caller cannot read, so the answer does not name
     * it; the log and the audit record do.
     */
    private String leftByAnEarlierDelete(String id, RagConfiguration recorded, Integer version) {
        logLeftInStore(id, recorded, version);
        return "Vectors of this deleted knowledge base are still in a vector store it used. That store uses secrets or variables of a "
                + "space you are not a member of, or EDDI could not determine them, so it did not connect to it for you. Ask an "
                + "administrator, or a member of that space who may delete this knowledge base, to repeat this delete (DELETE "
                + "/ragstore/rags/" + id + "?version=" + version + "&permanent=true), which removes them; the server log and the audit "
                + "ledger name the store.";
    }

    /** @return {@link #whereVectorsAre} */
    private String logLeftInStore(String id, RagConfiguration knowledgeBase, Integer permanentVersion) {
        String where = whereVectorsAre(id, knowledgeBase);
        LOGGER.errorf("Knowledge base %s was deleted by a caller who is not a member of a space its vector store's secrets or variables "
                + "belong to, or for whom that could not be determined, so the store was not opened and its vectors were NOT removed. They remain in %s; nothing "
                + "retries this. %s", LogSanitizer.sanitize(id), LogSanitizer.sanitize(where),
                permanentVersion == null ? "They have to be removed by hand." : "An administrator repeats the permanent delete to remove them.");
        if (adminActions != null) {
            String place;
            try {
                place = KnowledgeBaseStorage.physicalName(id, knowledgeBase);
            } catch (RuntimeException e) {
                place = null;
            }
            adminActions.recordLeftBehind("ragstore/rags", Arrays.asList(id, "vectors", knowledgeBase.getStoreType(), place),
                    "RestRagStore#deleteRag");
        }
        return where;
    }

    /**
     * The sentence for a removal that waits for the vault grant at a store the
     * deleted configuration does not name. It names no place: that is on a record
     * the caller cannot read.
     */
    private static final String OWED_AT_ANOTHER_STORE = "The knowledge base is deleted, but vectors of content that was removed from it "
            + "earlier are still in a vector store it used before: the vault secret of that store is granted to particular agents only, "
            + "which does not cover knowledge-base maintenance. The server log names the secret. Ask an administrator to open its grant "
            + "(allowedAgents [\"*\"]): EDDI then removes them by itself, without repeating anything."
            + RagSourceIngestionService.NARROW_GRANT_AGAIN;

    /**
     * The sentence for a deletion that cannot tell whether it left anything.
     *
     * @param directlyIngested
     *            what was handed to the knowledge base directly may be there too,
     *            and is not on record
     */
    private static String notChecked(String id, boolean directlyIngested) {
        return "The knowledge base is deleted, but it could not be checked whether vectors or uploaded files of it are left. The server "
                + "log has the reason. A removal that is on record is retried by EDDI itself"
                + (directlyIngested
                        ? "; one of documents that were ingested directly is not on record: delete the knowledge base permanently (DELETE "
                                + "/ragstore/rags/" + id + "?version=<version>&permanent=true), which fails while the store cannot be reached."
                        : ".")
                + RagSourceIngestionService.CHECK_ACCESS_LIST;
    }

    /**
     * The sentence for vectors whose removal waits for the vault grant.
     *
     * @param directlyIngested
     *            what was handed to the knowledge base directly is still there too,
     *            and only a permanent delete has put its removal on record
     */
    private static String owedUntilGranted(String id, RagConfiguration knowledgeBase, boolean directlyIngested) {
        return "The knowledge base is deleted, but its vectors (and the uploaded files they were made from) are still there: the vault "
                + "secret of its vector store is granted to particular agents only, which does not cover knowledge-base maintenance. "
                + "They remain in " + whereVectorsAre(id, knowledgeBase) + ". Ask an administrator to open that secret's grant "
                + "(allowedAgents [\"*\"]): what its sources ingested is then removed by EDDI itself, without repeating anything"
                + (directlyIngested
                        ? "; documents that were ingested directly are removed when the knowledge base is then deleted permanently "
                                + "(DELETE /ragstore/rags/" + id + "?version=<version>&permanent=true)."
                        : ".")
                + RagSourceIngestionService.NARROW_GRANT_AGAIN;
    }

    /**
     * {@link #owedUntilGranted} after a permanent delete, which put everything on
     * record.
     */
    private static String owedUntilGranted(String id, RagConfiguration knowledgeBase) {
        return "The knowledge base is deleted, but its vectors (and the uploaded files they were made from) are still there: the vault "
                + "secret of its vector store is granted to particular agents only, which does not cover knowledge-base maintenance. "
                + "They remain in " + whereVectorsAre(id, knowledgeBase) + ". Ask an administrator to open that secret's grant "
                + "(allowedAgents [\"*\"]): EDDI then removes them by itself, without repeating anything."
                + RagSourceIngestionService.NARROW_GRANT_AGAIN;
    }

    /**
     * A delete that left vectors behind says so in its answer: the status stays,
     * and the body is {@code {"warnings": [...], "code": "VECTORS_LEFT_BEHIND"}},
     * the shape an update's embedding-space warning has.
     */
    private static Response withLeftBehind(Response response, List<String> leftBehind) {
        if (response == null || leftBehind.isEmpty()) {
            return response;
        }
        return Response.fromResponse(response).type(MediaType.APPLICATION_JSON_TYPE)
                .entity(Map.of("warnings", List.copyOf(leftBehind), "code", "VECTORS_LEFT_BEHIND")).build();
    }

    /**
     * A permanent delete removes the only record of where one person's documents
     * are stored, so it waits until they are gone. The knowledge base is deleted
     * the ordinary way first, which stops its sources; when the removal then fails,
     * the request fails and can be repeated.
     *
     * <p>
     * Two cases do not fail it, because repeating would never help the caller: the
     * vault grant refuses the removal (it is then on record and made once the grant
     * allows it), or the caller may not make the server open the store at all (what
     * is left is then on record until a permitted caller repeats the delete). Each
     * adds a sentence to {@code leftBehind}, which the answer carries.
     *
     * @return whether that covers every removal on record that a retry makes
     */
    private boolean removePersonalContentFirst(String id, Integer version, boolean force, List<String> leftBehind) {
        RagConfiguration newest;
        try {
            newest = ragStore.readNewestIncludingDeleted(id);
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Could not read knowledge base " + id + " to remove its content", e);
        }
        if (newest == null) {
            // Deleted for good already: what an earlier permanent delete had to leave.
            forgetApprovalsFirst(id);
            removingContent(id, () -> settleOwedByHand(id, version, leftBehind));
            return false;
        }
        if (!KnowledgeBaseAudience.isOwnerOnly(newest)) {
            return false;
        }
        if (!force) {
            // Before anything goes: the permanent delete below refuses one that any
            // version of is in use, and its documents must still be there then.
            restVersionInfo.requireUnusedByAnyVersion(id, version);
        }
        restVersionInfo.requireCurrentVersion(id, version);
        forgetApprovalsFirst(id);
        if (hasCurrentVersion(id)) {
            restVersionInfo.delete(id, version, false, force);
        }
        var recordsAnswered = new AtomicBoolean();
        removingContent(id, () -> {
            // What cannot be removed for want of a permission is not a reason to keep
            // the request failing: nothing connects, the delete goes on, and the answer
            // says what is left and who can remove it. A store that is unreachable
            // still fails the request, which can then be repeated.
            StoreAccess access = storeAccessOf(id, newest);
            if (!access.allowed()) {
                boolean leavesVectors = holdsVectorsElsewhere(newest);
                if (leavesVectors && access.pinned() == null) {
                    // Before the files go: without the store there is nothing to put on record.
                    throw new IllegalStateException("The vector store of knowledge base " + id + " could not be determined");
                }
                sourceIngestionService.eraseContentWithoutStore(id, newest);
                linkOwedToOwner(id, newest);
                if (leavesVectors) {
                    sourceIngestionService.oweRemovalByHand(id, newest, access.pinned());
                    leftBehind.add(leftInStore(id, newest, version));
                }
                return;
            }
            Set<OwedAt> owedAt = sourceIngestionService.eraseContent(id, newest, access.pinned());
            recordsAnswered.set(true);
            if (!owedAt.isEmpty()) {
                linkOwedToOwner(id, newest);
            }
            if (owedAt.contains(OwedAt.ITS_STORE)) {
                leftBehind.add(owedUntilGranted(id, newest));
            }
            if (owedAt.contains(OwedAt.ANOTHER_STORE)) {
                leftBehind.add(OWED_AT_ANOTHER_STORE);
            }
            if (owedAt.contains(OwedAt.UNKNOWN)) {
                leftBehind.add(notChecked(id, false));
            }
            // At another store than the one just emptied or refused.
            settleOwedByHand(id, version, leftBehind);
        });
        return recordsAnswered.get();
    }

    /**
     * The knowledge base is about to go; an erasure of its owner must still find
     * what is owed.
     */
    private void linkOwedToOwner(String id, RagConfiguration knowledgeBase) {
        String person = KnowledgeBaseAudience.personOf(knowledgeBase);
        if (person != null) {
            sourceIngestionService.linkOwedRemovalsTo(id, person);
        }
    }

    /**
     * Removes, for a caller who may open the store, what an earlier permanent
     * delete had to leave there.
     */
    private void settleOwedByHand(String id, Integer version, List<String> leftBehind) {
        for (StillByHand left : sourceIngestionService.settleOwedByHand(id, this::mayOpenStoreOf)) {
            if (left.retried() && !leftBehind.isEmpty()) {
                // Said already, for the retry that settles this one too.
                continue;
            }
            String said = left.notGranted()
                    ? "The vectors of this deleted knowledge base are still there: the vault secret of its vector store is granted to "
                            + "particular agents only, which does not cover knowledge-base maintenance. They remain in "
                            + whereVectorsAre(id, left.knowledgeBase()) + ". Open that secret's grant (allowedAgents [\"*\"]), then "
                            + "repeat this delete." + RagSourceIngestionService.NARROW_GRANT_AGAIN
                    : leftByAnEarlierDelete(id, left.knowledgeBase(), version);
            if (!leftBehind.contains(said)) {
                leftBehind.add(said);
            }
        }
    }

    /** Runs {@code removal}; a failure answers 503, and the delete is repeated. */
    private static void removingContent(String id, Runnable removal) {
        try {
            removal.run();
        } catch (RuntimeException e) {
            LOGGER.errorf("Could not remove the content of personal knowledge base %s: %s", LogSanitizer.sanitize(id),
                    e.getClass().getSimpleName());
            throw new ServiceUnavailableException("The knowledge base is deleted, but its documents could not be removed from the vector "
                    + "store or the file store. Repeat the permanent delete when they are reachable." + RagSourceIngestionService.CHECK_ACCESS_LIST);
        }
    }

    /**
     * {@code eddi.documents.index.default-rag}, read where it is needed. A field so
     * a test can set it.
     */
    Supplier<Optional<String>> defaultIndexRag = () -> new DocumentSettings().indexDefaultRag();

    /**
     * The configuration {@code eddi.documents.index.default-rag} names (or the
     * version it pins) cannot be deleted — a permanent delete removes every version
     * — since every node checks that property when it starts, and would refuse to
     * start without it.
     */
    private void requireNotTheDefaultIndex(String id, Integer version, boolean permanent) {
        Optional<String> configured;
        try {
            configured = defaultIndexRag.get();
        } catch (RuntimeException e) {
            return; // no configuration to read: nothing names this one
        }
        if (configured.isEmpty()) {
            return;
        }
        DocumentIndexEligibility.Reference reference;
        try {
            reference = DocumentIndexEligibility.parseReference(configured.get());
        } catch (IllegalArgumentException e) {
            return; // the startup check reports a malformed property
        }
        if (id != null && id.equals(reference.id()) && (reference.version() == null || permanent || reference.version().equals(version))) {
            throw new BadRequestException("This RAG configuration is the deployment's default document index ("
                    + DocumentSettings.INDEX_DEFAULT_RAG + "). Change that property before deleting it: a node refuses to start "
                    + "while it names a configuration that does not exist.");
        }
    }

    @Override
    public Response duplicateRag(String id, Integer version) {
        restVersionInfo.validateParameters(id, version);
        RagConfiguration config = restVersionInfo.read(id, version);
        RedactionMarkerGuard.requireNone(config);
        // A copy is a new knowledge base authored by whoever duplicates it.
        requireSpaceMember(config);
        requireMayAuthorProvider(config, null);
        // Not validated as a whole (see below), but a copy must not carry a vault
        // reference outside the embedding credential: that is how a secret is read
        // back through the provider's error. Create and update refuse it in validate().
        String misplacedReference = EmbeddingParameters.findMisplacedVaultReference(config.getEmbeddingProvider(),
                config.getEmbeddingParameters());
        if (misplacedReference == null) {
            misplacedReference = StoreParameters.findMisplacedVaultReference(config.getStoreType(), config.getStoreParameters());
        }
        if (misplacedReference != null) {
            throw new BadRequestException(misplacedReference);
        }
        // Normalize only — see normalizeLegacyChunkStrategy: a copy of an existing
        // document must not be refused just because the rules tightened after it was
        // stored.
        normalizeLegacyChunkStrategy(config);
        // Kept for the same reason, and said: it is not charged as written.
        if (config.getSources() != null) {
            for (IngestionSource source : config.getSources()) {
                if (source != null) {
                    PriceSaveCheck.warn(source.settings().priceProblems(source.getName()));
                }
            }
        }
        // A copy must not inherit its original's ingestion identity. When a copy could
        // share the original's store (6.5.0 keyed stores by the NAME a duplicate
        // inherits; an explicit table is copied too), a copied source with the same id
        // and cron would run against the original's documents — replacing and
        // tombstoning them while the original's state still says "unchanged".
        detachIngestionSources(config);
        // The copy of an OWNER knowledge base belongs to whoever makes it, who would
        // read in it what the original does not show them. Before the check below,
        // whose refusal names a source and its connection.
        ownerGuard.hideFromOthers(config);
        // The copy names the original's connections, and its owner may run them: the
        // rule create applies. VIEW on a published original is no USE on its Drive.
        requireMayUseSourceConnections(config);
        ownerGuard.adopt(config);
        // A copy is a new knowledge base, so it gets a store of its own. A copy of a
        // 6.5.0 name-layout knowledge base used to share the original's store
        // through the name it inherits — and so read, and overwrite, its documents.
        storageGuard.prepareNew(config, false);
        return restVersionInfo.create(config);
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
    public IResourceStore.IResourceId getCurrentResourceId(String id) throws IResourceStore.ResourceNotFoundException {
        return ragStore.getCurrentResourceId(id);
    }
}
