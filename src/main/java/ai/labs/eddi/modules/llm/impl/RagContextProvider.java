/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.memory.ConversationGroups;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.modules.llm.tools.ConverseWithAgentTool;
import ai.labs.eddi.modules.llm.tools.CreateSubAgentTool;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.rag.KnowledgeBaseFailureRedactor;
import ai.labs.eddi.modules.rag.OperatorFailureException;
import ai.labs.eddi.modules.rag.RagFailures;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.modules.rag.VectorSpaceMismatchException;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.KnowledgeBaseReference;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.RagDefaults;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.ContentMetadata;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import ai.labs.eddi.modules.ingestion.FolderScopeRetrievalFilter;
import ai.labs.eddi.modules.ingestion.RetrievalMerger;
import dev.langchain4j.store.embedding.filter.Filter;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Discovers RAG configurations from the workflow, performs retrieval, and
 * formats context for injection into LLM system messages.
 *
 * <p>
 * Follows the same WorkflowTraversal pattern as httpcall and mcpcalls discovery
 * in {@link HttpCallToolsProvider} and {@link McpToolsProvider}.
 * </p>
 */
@ApplicationScoped
public class RagContextProvider {

    private static final Logger LOGGER = Logger.getLogger(RagContextProvider.class);
    private static final String RAG_TYPE = "eddi://ai.labs.rag";
    private static final String TRACE_PREFIX = "rag:trace:";
    /**
     * In every trace entry: whether the knowledge base has audience {@code OWNER}.
     * Entries of a turn that an older version stored do not say it.
     */
    private static final String IS_PERSONAL = "personal";
    /**
     * In a trace entry: the id of the personal knowledge base that was found in.
     */
    private static final String PERSONAL = "personalKnowledgeBase";
    /**
     * Next to {@link #PERSONAL}: the digests of the approvals the search went by.
     */
    private static final String APPROVED_BY = "approvedBy";

    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IResourceClientLibrary resourceClientLibrary;
    private final EmbeddingModelFactory embeddingModelFactory;
    private final EmbeddingStoreFactory embeddingStoreFactory;
    private final IDataFactory dataFactory;

    /**
     * Refuses retrieval from a vector store that holds another embedding model's
     * vectors. Field-injected so the constructor keeps its shape; null when built
     * by hand, which skips the check.
     */
    @Inject
    VectorSpaceGuard vectorSpaceGuard;

    /**
     * Redacts a retrieval failure for the log line, which never gets the exception
     * object: an embedding provider's or a store's message can quote a key.
     * Field-injected; null when built by hand, which then redacts credential shapes
     * only.
     */
    @Inject
    KnowledgeBaseFailureRedactor failureRedactor;

    /**
     * Workflow steps already warned about for naming a document index: one WARN per
     * step URI and process, not one per turn. Holds URIs only.
     */
    private final Set<String> warnedDocumentIndexes = ConcurrentHashMap.newKeySet();

    /**
     * Applies each Google Drive source's current folder scope to what is retrieved.
     * Field-injected so a hand-built provider keeps working without it.
     */
    @Inject
    FolderScopeRetrievalFilter folderScopes;

    /**
     * Who sends the turn. Null when built by hand, which then answers from no
     * knowledge base with audience {@code OWNER}.
     */
    @Inject
    CallerIdentityContext callerIdentityContext;

    /**
     * Which agent versions the owner of a knowledge base with audience
     * {@code OWNER} approved. Null when built by hand, which then answers from none
     * of them.
     */
    @Inject
    KnowledgeBaseApprovals approvals;

    /**
     * The most matches one retrieval asks the store for, while grouping and the
     * folder scope leave fewer than wanted. Field-injected with its default.
     */
    @ConfigProperty(name = "eddi.rag.retrieval.max-fetch", defaultValue = "400")
    int maxFetch = 400;

    /** Builds the data that filter templates are rendered from. */
    @Inject
    IMemoryItemConverter memoryItemConverter;

    /**
     * Renders templated filter values. Field-injected like the converter; when
     * null, a templated value cannot be rendered and the knowledge base returns
     * nothing.
     */
    @Inject
    ITemplatingEngine templatingEngine;

    /** The clock {@code maxAgeDays} counts back from. */
    Clock clock = Clock.systemUTC();

    @Inject
    public RagContextProvider(IAgentStore agentStore, IWorkflowStore workflowStore, IResourceClientLibrary resourceClientLibrary,
            EmbeddingModelFactory embeddingModelFactory, EmbeddingStoreFactory embeddingStoreFactory, IDataFactory dataFactory) {
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
        this.embeddingModelFactory = embeddingModelFactory;
        this.embeddingStoreFactory = embeddingStoreFactory;
        this.dataFactory = dataFactory;
    }

    /**
     * Result of a single KB retrieval — the KB name and the content chunk.
     */
    record RetrievalResult(String kbName, Content content) {
    }

    /** As the other one, where nothing was rendered before. */
    public String retrieveContext(IConversationMemory memory, LlmConfiguration.Task task, String userQuery) {
        return retrieveContext(memory, task, userQuery, null);
    }

    /**
     * Discovers RAG configurations from the workflow and performs retrieval.
     * Returns formatted context string for injection into LLM messages, or null if
     * no RAG is configured/active for this task.
     *
     * @param memory
     *            conversation memory (provides agentId/version)
     * @param task
     *            the LLM task configuration
     * @param userQuery
     *            the user's current input
     * @param templateData
     *            what this turn renders its prompts and settings with; a personal
     *            knowledge base is searched only when those values are approved
     * @return formatted context string, or null if no RAG retrieval
     */
    public String retrieveContext(IConversationMemory memory, LlmConfiguration.Task task, String userQuery, Map<String, Object> templateData) {

        // Step 1: Determine which KBs to use
        List<KnowledgeBaseReference> kbRefs = task.getKnowledgeBases();
        boolean hasExplicitRefs = kbRefs != null && !kbRefs.isEmpty();
        boolean useWorkflowDiscovery = !hasExplicitRefs && Boolean.TRUE.equals(task.getEnableWorkflowRag());

        if (!hasExplicitRefs && !useWorkflowDiscovery) {
            return null; // No RAG for this task
        }

        // Step 2: Discover all RAG configs from workflow
        var ragSteps = WorkflowTraversal.discoverConfigs(memory, RAG_TYPE, RagConfiguration.class, agentStore, workflowStore,
                resourceClientLibrary);

        if (ragSteps.isEmpty()) {
            LOGGER.debug("No RAG steps found in workflow");
            return null;
        }

        // Step 3: Match KBs by name (or use all if auto-discovery)
        List<RetrievalResult> allResults = new ArrayList<>();
        List<Map<String, Object>> traceEntries = new ArrayList<>();
        List<String> withheld = new ArrayList<>();
        List<String> notApproved = new ArrayList<>();
        var currentStep = memory.getCurrentStep();
        String taskId = task.getId() != null ? task.getId() : "default";
        // Filters render from the data the turn renders its prompts from; an owner's
        // approval was judged by the same. Without it, converted once and only if a
        // filter renders a template.
        var filterData = new AtomicReference<>(templateData);

        for (var step : ragSteps) {
            RagConfiguration ragConfig = step.config();
            String kbName = ragConfig.getName();

            // A document index holds users' and conversations' files, and an agent's
            // retrieval answers every user of the agent. Saving refuses a workflow
            // step that names one (and the flag on a configuration a workflow
            // uses); this is the runtime backstop for whatever got past that — a
            // stored workflow, an import, a direct write. Before anything else, so
            // neither a knowledge-base reference by name nor workflow discovery
            // reaches its store. The configuration's current version counts too: a
            // step pinned to an earlier, ordinary version of a configuration that is
            // now a document index is skipped as well (see
            // DocumentIndexEligibility.namesDocumentIndex). When that cannot be
            // decided, the knowledge base is reported as failed, not searched.
            boolean documentIndex;
            RagConfiguration current;
            try {
                current = DocumentIndexEligibility.isDocumentIndex(ragConfig)
                        ? null
                        : currentVersionOf(step.stepConfig(), ragConfig);
                documentIndex = DocumentIndexEligibility.namesDocumentIndex(ragConfig, current);
            } catch (Exception e) {
                LOGGER.warnf("Knowledge base '%s' is skipped: whether it is a document index could not be checked (%s)",
                        LogSanitizer.sanitize(kbName), LogSanitizer.sanitize(e.getMessage()));
                Map<String, Object> errorTrace = traceEntry(kbName, KnowledgeBaseAudience.isOwnerOnly(ragConfig));
                errorTrace.put("error", "could not check whether the knowledge base is a document index");
                traceEntries.add(errorTrace);
                continue;
            }
            boolean personal = KnowledgeBaseAudience.isOwnerOnly(ragConfig) || KnowledgeBaseAudience.isOwnerOnly(current);
            if (documentIndex) {
                String stepUri = step.stepConfig() == null ? null : String.valueOf(step.stepConfig().get("uri"));
                if (warnedDocumentIndexes.add(String.valueOf(stepUri))) {
                    LOGGER.warnf("Workflow RAG step %s names a document index (\"documentIndex\": true); it is skipped. "
                            + "Remove it from the workflow: a document index is never an agent's knowledge base.",
                            LogSanitizer.sanitize(stepUri));
                }
                Map<String, Object> skipped = traceEntry(kbName, personal);
                skipped.put("skipped", "documentIndex");
                traceEntries.add(skipped);
                continue;
            }

            // Determine retrieval params
            int maxResults;
            double minScore;
            KnowledgeBaseReference reference = null;

            if (useWorkflowDiscovery) {
                // Use ragDefaults or KB defaults
                RagDefaults defaults = task.getRagDefaults();
                maxResults = defaults != null && defaults.getMaxResults() != null ? defaults.getMaxResults() : ragConfig.getMaxResults();
                minScore = defaults != null && defaults.getMinScore() != null ? defaults.getMinScore() : ragConfig.getMinScore();
            } else {
                // Find matching reference (logically non-null here, but guard for null
                // analysis)
                if (kbRefs == null)
                    continue;
                var ref = kbRefs.stream().filter(r -> kbName.equals(r.getName())).findFirst().orElse(null);
                if (ref == null)
                    continue; // This KB not referenced by task
                reference = ref;

                maxResults = ref.getMaxResults() != null ? ref.getMaxResults() : ragConfig.getMaxResults();
                minScore = ref.getMinScore() != null ? ref.getMinScore() : ragConfig.getMinScore();
            }

            // A knowledge base with audience OWNER answers its owner only. Judged by the
            // bound version and by the current one, whichever is stricter.
            if (!mayRead(memory, ragConfig) || !mayRead(memory, current)) {
                Map<String, Object> withheldTrace = traceEntry(kbName, personal);
                withheldTrace.put("withheld", "audience");
                traceEntries.add(withheldTrace);
                withheld.add(kbName);
                continue;
            }

            // And only on an agent version its owner approved, because the agent decides
            // which model and which tools receive the text. Before anything of the
            // knowledge base is opened.
            List<String> approvedBy = List.of();
            if (personal) {
                Approval approval = approvalOf(memory, templateData, step.stepConfig(), kbName,
                        KnowledgeBaseAudience.isOwnerOnly(current) ? current.getOwner() : ragConfig.getOwner());
                if (approval.missing() != null) {
                    Map<String, Object> withheldTrace = traceEntry(kbName, true);
                    withheldTrace.put("withheld", "not_approved");
                    traceEntries.add(withheldTrace);
                    notApproved.add(approval.missing());
                    continue;
                }
                approvedBy = approval.digests();
            }

            // Finding I3: chunkStrategy was accepted and never read — ingestion always
            // splits recursively. Surface an unimplemented value as a warning plus a
            // trace entry, but never drop the knowledge base: chunkStrategy is an
            // ingestion-time setting, the documents are already embedded, and they
            // stay retrievable. Rejection belongs at the create/update boundary
            // (RestRagStore), not on the retrieval hot path — failing here would mean
            // a knowledge base that answered fine yesterday silently contributes
            // nothing today.
            String unsupportedSettings = ragConfig.findUnsupportedSettings();
            if (unsupportedSettings != null) {
                LOGGER.warnf("Knowledge base '%s': %s Retrieval continues unaffected.", LogSanitizer.sanitize(kbName),
                        LogSanitizer.sanitize(unsupportedSettings));
                Map<String, Object> warningTrace = traceEntry(kbName, personal);
                warningTrace.put("warning", unsupportedSettings);
                traceEntries.add(warningTrace);
            }

            // The author's metadata filter, built before anything is embedded or
            // searched. A filter that cannot be built completely stops this knowledge
            // base: searching without it would return what the author excluded.
            KnowledgeBaseFilters.Compiled filtered = KnowledgeBaseFilters.compile(reference, templatingEngine,
                    () -> filterData.updateAndGet(data -> data != null ? data : templateData(memory)), clock);
            if (filtered.refusal() != null) {
                traceEntries.add(refusedTrace(kbName, personal, filtered));
                continue;
            }
            if (!filtered.skippedKeys().isEmpty()) {
                LOGGER.warnf("Knowledge base '%s': the filter on %s rendered empty and is left out (onEmptyFilterValue=skipCondition)",
                        LogSanitizer.sanitize(kbName), LogSanitizer.sanitize(String.join(", ", filtered.skippedKeys())));
            }

            try {
                // Step 4: Build EmbeddingModel + EmbeddingStore + ContentRetriever
                // QUERY: this vector is the search key, not a stored document. Passing
                // DOCUMENT here (which is what a shared instance did) measurably
                // costs recall on an asymmetric model.
                // The store is the one bound in the workflow, addressed by the bound
                // configuration's id — never by its name, which another knowledge base
                // may share.
                String ragConfigId = ragConfigIdOf(step.stepConfig());
                // Retrieval runs for the conversation's agent.
                SecretAccess access = SecretAccess.agent(memory.getAgentId());
                // The store's grant first: the vector-space check below may read the
                // store's catalogue, with the store's credential and no grant check of
                // its own.
                embeddingStoreFactory.requireGranted(ragConfig, access);
                if (vectorSpaceGuard != null) {
                    // Another model's vectors rank by meaningless scores: better no
                    // knowledge-base context, with the reason in the trace and the log,
                    // than context that looks right and is not.
                    vectorSpaceGuard.requireCompatible(ragConfigId, ragConfig);
                }
                EmbeddingModel embeddingModel = embeddingModelFactory.getOrCreate(ragConfig, EmbeddingInputType.QUERY, access);
                EmbeddingStore<TextSegment> store = embeddingStoreFactory.getOrCreate(ragConfigId, ragConfig, access);
                // The model is held across opening the store, which can read vault grant
                // metadata: a grant revoked in that window must stop the embedding call that
                // would still send the key resolved when the model was built.
                embeddingModelFactory.requireGranted(ragConfig, embeddingModelFactory.bindingOf(embeddingModel), access);

                // A folder taken out of a Drive source's scope stops answering at once,
                // not only once a complete listing has removed its vectors: matches
                // outside the current scope are dropped, so more are asked for.
                FolderScopeRetrievalFilter.Scopes scopes = folderScopes == null
                        ? null
                        : folderScopes.forKnowledgeBase(ragConfigId, current != null ? current : ragConfig);
                int fetch = scopes == null ? maxResults : scopes.fetchSize(maxResults);
                // Isolation at read time as well as at write time: a knowledge base in
                // the per-id layout only ever sees chunks tagged with its own id, even
                // in a physical table it shares.
                Filter isolation = EmbeddingStoreFactory.retrievalFilter(ragConfigId, ragConfig);
                // The author's filter only ever narrows what isolation admits.
                Filter searchFilter = KnowledgeBaseFilters.and(isolation, filtered.filter());

                // Step 5: Retrieve — one hit per media segment, each entry judged by its
                // own threshold, the folder scope applied, then cut to maxResults.
                Embedding queryVector = embeddingModel.embed(userQuery).content();
                double mediaMinScore = RetrievalMerger.mediaMinScore(ragConfig, minScore);
                boolean scoped = scopes != null && scopes.active();
                var storeAnswered = new AtomicBoolean();
                List<EmbeddingMatch<TextSegment>> matches = RetrievalMerger.retrieve(
                        (size, threshold) -> {
                            var found = store.search(EmbeddingSearchRequest.builder()
                                    // As EmbeddingStoreContentRetriever sent it: a store that
                                    // reads the query text (hybrid search) still gets it.
                                    .query(userQuery)
                                    .queryEmbedding(queryVector)
                                    .maxResults(size)
                                    .minScore(threshold)
                                    .filter(searchFilter)
                                    .build()).matches();
                            if (!found.isEmpty()) {
                                storeAnswered.set(true);
                            }
                            return found;
                        },
                        maxResults, minScore, mediaMinScore, RetrievalMerger.initialFetch(ragConfig, fetch, maxResults),
                        scoped ? scopes::admits : null, maxFetch);
                List<Content> relevant = matches.stream()
                        .filter(match -> match.embedded() != null)
                        .map(match -> Content.from(match.embedded(), Map.of(ContentMetadata.SCORE, match.score(),
                                ContentMetadata.EMBEDDING_ID, String.valueOf(match.embeddingId()))))
                        .toList();
                if (vectorSpaceGuard != null && storeAnswered.get()) {
                    // Chunks came back (before the folder scope and the merge drop any), so the
                    // store holds vectors: a knowledge base with no
                    // recorded model is pinned to the configured one now, not before.
                    // The space the query model was built in, not the configuration
                    // resolved again now (see VectorSpaceGuard#requireCompatibleForWrite).
                    vectorSpaceGuard.adoptAfterRetrieval(ragConfigId, ragConfig, embeddingModelFactory.spaceOf(embeddingModel));
                }

                LOGGER.debugf("RAG retrieval from KB '%s': %d results (maxResults=%d, minScore=%.2f)", kbName, relevant.size(), maxResults, minScore);

                // Build trace entry
                Map<String, Object> traceEntry = traceEntry(kbName, personal);
                traceEntry.put("provider", ragConfig.getEmbeddingProvider());
                traceEntry.put("storeType", ragConfig.getStoreType());
                traceEntry.put("maxResults", maxResults);
                traceEntry.put("minScore", minScore);
                traceEntry.put("retrievedCount", relevant.size());
                // Keys only: a rendered value may be personal data.
                if (!filtered.appliedKeys().isEmpty()) {
                    traceEntry.put("filterKeys", filtered.appliedKeys());
                }
                if (!filtered.skippedKeys().isEmpty()) {
                    traceEntry.put("filterSkippedKeys", filtered.skippedKeys());
                }
                if (personal && !relevant.isEmpty()) {
                    traceEntry.put(PERSONAL, ragConfigId);
                    traceEntry.put(APPROVED_BY, approvedBy);
                }
                traceEntries.add(traceEntry);

                allResults.addAll(relevant.stream().map(c -> new RetrievalResult(kbName, c)).toList());

            } catch (Exception e) {
                if (e instanceof VectorSpaceMismatchException || e instanceof OperatorFailureException) {
                    // Refused on every turn, so said once a minute and without a stack trace.
                    if (vectorSpaceGuard != null) {
                        vectorSpaceGuard.logRefusal(ragConfigIdOrName(step.stepConfig(), kbName), kbName, e);
                    }
                } else {
                    LOGGER.warnf("Failed to retrieve from KB '%s': %s", LogSanitizer.sanitize(kbName),
                            KnowledgeBaseFailureRedactor.logText(failureRedactor, ragConfig, e));
                }

                Map<String, Object> errorTrace = traceEntry(kbName, personal);
                // What the trace stores is read by whoever may read the conversation: never
                // the raw exception text, which can hold driver output.
                errorTrace.put("error", RagFailures.clientMessage(e));
                traceEntries.add(errorTrace);
            }
        }

        // Step 6: Store audit trace in memory
        if (!traceEntries.isEmpty()) {
            // Another task of this turn may have the same id, or none as well: what it
            // found is in the turn still.
            String key = TRACE_PREFIX + taskId;
            IData<Object> before = currentStep.getData(key);
            List<Object> entries = before != null && before.getResult() instanceof List<?> stored ? new ArrayList<>(stored) : new ArrayList<>();
            entries.addAll(traceEntries);
            var ragTraceData = dataFactory.createData(key, entries);
            currentStep.storeData(ragTraceData);
        }

        String notice = noticeOf(withheld, notApproved);
        if (allResults.isEmpty()) {
            return notice;
        }

        // Step 7: Format context, bounded by the task's maxRagContextChars.
        // Finding F7: without this, every chunk from every matched knowledge base was
        // concatenated verbatim into the system prompt, which maxContextTokens
        // explicitly does not cover — with enableWorkflowRag across N knowledge bases
        // the prompt grew until the provider rejected the request.
        String formattedContext = formatRagContext(allResults, resolveMaxChars(task));

        // Store formatted context in memory for audit
        var ragContextData = dataFactory.createData("rag:context:" + taskId, formattedContext);
        currentStep.storeData(ragContextData);

        return notice == null ? formattedContext : notice + "\n\n" + formattedContext;
    }

    private Map<String, Object> templateData(IConversationMemory memory) {
        return memoryItemConverter == null ? Map.of() : memoryItemConverter.convert(memory);
    }

    /**
     * The trace entry of a knowledge base that was not searched because of its
     * filter.
     */
    private static Map<String, Object> refusedTrace(String kbName, boolean personal, KnowledgeBaseFilters.Compiled filtered) {
        if (KnowledgeBaseFilters.REFUSED_EMPTY_VALUE.equals(filtered.refusal())) {
            LOGGER.debugf("Knowledge base '%s' returns nothing: the filter on %s rendered empty", LogSanitizer.sanitize(kbName),
                    LogSanitizer.sanitize(String.join(", ", filtered.refusedKeys())));
        } else {
            LOGGER.warnf("Knowledge base '%s' returns nothing: its filter on %s cannot be applied (%s)", LogSanitizer.sanitize(kbName),
                    LogSanitizer.sanitize(String.join(", ", filtered.refusedKeys())), filtered.refusal());
        }
        Map<String, Object> trace = traceEntry(kbName, personal);
        trace.put("filtered", filtered.refusal());
        trace.put("filterKeys", filtered.refusedKeys());
        trace.put("retrievedCount", 0);
        return trace;
    }

    private static Map<String, Object> traceEntry(String kbName, boolean personal) {
        Map<String, Object> entry = new HashMap<>();
        entry.put("kb", kbName);
        entry.put(IS_PERSONAL, personal);
        return entry;
    }

    /**
     * Whether this conversation may read a knowledge base: any may, unless its
     * audience is {@code OWNER}. Then only a conversation whose authenticated user
     * is the recorded owner, and which nobody else takes part in: not a member's
     * turn in a group discussion, whose transcript the others read, nor one a
     * discussion handed work to, nor one another agent opened, whose answer goes to
     * that agent's conversation.
     *
     * <p>
     * The person sending this turn must be the owner too: an administrator may
     * speak in anybody's conversation, and a schedule continues one while nobody is
     * there.
     */
    private boolean mayRead(IConversationMemory memory, RagConfiguration config) {
        if (!KnowledgeBaseAudience.isOwnerOnly(config)) {
            return true;
        }
        return callerIdentityContext != null && CallerIdentityContext.isSameUser(callerIdentityContext.current(), config.getOwner())
                && memory.getResolutionProvenance() == ResolutionPrincipal.Provenance.VERIFIED
                && KnowledgeBaseAudience.isOwnedBy(config, memory.getUserId())
                && !ConversationGroups.tookPartInDiscussion(memory)
                && !ConversationGroups.hasContext(memory, "context:" + DiscussionAudience.CONTEXT_KEY)
                && !ConversationGroups.hasContext(memory, "context:" + ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH)
                && !ConversationGroups.hasContext(memory, "context:" + CreateSubAgentTool.CONTEXT_OPENED_BY_AGENT);
    }

    /**
     * @param digests
     *            of the approvals that cover the agent
     * @param missing
     *            null when approved, otherwise what to tell the model
     */
    private record Approval(List<String> digests, String missing) {

        private static Approval missing(String notice) {
            return new Approval(List.of(), notice);
        }
    }

    /**
     * Whether the owner, who is the one asking here, has approved this agent
     * version for a knowledge base; what cannot be read is not approved.
     */
    private Approval approvalOf(IConversationMemory memory, Map<String, Object> templateData, Map<String, Object> stepConfig, String kbName,
                                String owner) {
        try {
            String ragId = ragConfigIdOf(stepConfig);
            if (approvals == null) {
                throw new IllegalStateException("no approvals");
            }
            List<String> digests = approvals.approvedBy(ragId, owner, memory.getAgentId(), memory.getAgentVersion(), templateData);
            if (!digests.isEmpty()) {
                return new Approval(digests, null);
            }
            return Approval.missing("Not searched: the owner of knowledge base '" + kbName + "' has not approved version "
                    + memory.getAgentVersion() + " of this agent as it is now. The owner can approve it in the Manager under the knowledge base, "
                    + "or with " + KnowledgeBaseApprovals.requestFor(ragId, memory.getAgentId(), memory.getAgentVersion()) + ".");
        } catch (RuntimeException e) {
            LOGGER.warnf("Knowledge base '%s' is not searched: whether its owner approved agent %s v%s could not be checked (%s)",
                    LogSanitizer.sanitize(kbName), LogSanitizer.sanitize(memory.getAgentId()), memory.getAgentVersion(),
                    LogSanitizer.sanitize(e.getMessage()));
            return Approval.missing("Not searched: whether the owner of knowledge base '" + kbName + "' has approved version "
                    + memory.getAgentVersion() + " of this agent could not be checked just now. Asking again in a moment may help; if it does "
                    + "not, the owner can look at the agent in the Manager under the knowledge base.");
        }
    }

    /**
     * The personal knowledge bases this turn already holds passages of and whose
     * owner's approval does not cover the agent as it is now, or does not cover any
     * more what the turn went by when it searched, by name. To be asked when a
     * paused turn goes on, before those passages are sent to a model again. What
     * cannot be checked is not approved.
     *
     * <p>
     * An entry of an older version does not say whether its knowledge base is a
     * personal one. Then every personal knowledge base of the agent has to be
     * approved; an agent without one goes on.
     *
     * @param templateData
     *            what the turn has rendered now
     */
    public List<String> noLongerApproved(IConversationMemory memory, Map<String, Object> templateData) {
        List<String> names = new ArrayList<>();
        List<String> unstated = new ArrayList<>();
        for (IData<Object> trace : memory.getCurrentStep().<Object>getAllData(TRACE_PREFIX)) {
            if (!(trace.getResult() instanceof List<?> entries)) {
                continue;
            }
            for (Object entry : entries) {
                if (!(entry instanceof Map<?, ?> searched)) {
                    continue;
                }
                String name = String.valueOf(searched.get("kb"));
                if (searched.get(PERSONAL) instanceof String ragId) {
                    if (!isStillApproved(memory, templateData, ragId, memory.getUserId(), searched.get(APPROVED_BY))) {
                        names.add(name);
                    }
                } else if (!(searched.get(IS_PERSONAL) instanceof Boolean)) {
                    unstated.add(name);
                }
            }
        }
        if (!unstated.isEmpty()) {
            names.addAll(notApprovedForAgent(memory, templateData, unstated));
        }
        return names.stream().distinct().toList();
    }

    private List<String> notApprovedForAgent(IConversationMemory memory, Map<String, Object> templateData, List<String> searched) {
        try {
            if (approvals == null) {
                throw new IllegalStateException("no approvals");
            }
            return approvals.notApprovedFor(memory.getAgentId(), memory.getAgentVersion(), memory.getUserId(), templateData);
        } catch (RuntimeException e) {
            LOGGER.warnf("Whether agent %s v%s is approved for the personal knowledge bases it uses could not be checked (%s)",
                    LogSanitizer.sanitize(memory.getAgentId()), memory.getAgentVersion(), LogSanitizer.sanitize(e.getMessage()));
            return searched;
        }
    }

    private boolean isStillApproved(IConversationMemory memory, Map<String, Object> templateData, String ragId, String owner, Object approvedBy) {
        try {
            return approvals != null && approvedBy instanceof List<?> digests
                    && approvals.isStillApproved(ragId, owner, memory.getAgentId(), digests.stream().map(String::valueOf).toList())
                    && approvals.isApproved(ragId, owner, memory.getAgentId(), memory.getAgentVersion(), templateData);
        } catch (RuntimeException e) {
            LOGGER.warnf("Whether the owner of knowledge base %s still approves agent %s v%s could not be checked (%s)", LogSanitizer.sanitize(ragId),
                    LogSanitizer.sanitize(memory.getAgentId()), memory.getAgentVersion(), LogSanitizer.sanitize(e.getMessage()));
            return false;
        }
    }

    /** All that was not searched, and why; null when everything was. */
    private static String noticeOf(List<String> withheld, List<String> notApproved) {
        List<String> notices = new ArrayList<>();
        String audience = withheldNotice(withheld);
        if (audience != null) {
            notices.add(audience);
        }
        notices.addAll(notApproved);
        return notices.isEmpty() ? null : String.join("\n\n", notices);
    }

    /**
     * Tells the model that a knowledge base was not searched, so that it does not
     * answer as if nothing had been found.
     */
    private static String withheldNotice(List<String> withheld) {
        return withheld.isEmpty()
                ? null
                : "Not searched, because only its owner may read it in a conversation of their own: " + String.join(", ", withheld)
                        + ". If the question needs it, say that it is not available here.";
    }

    private static String ragConfigIdOrName(Map<String, Object> stepConfig, String fallback) {
        try {
            return ragConfigIdOf(stepConfig);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    /**
     * The id of the RAG configuration a workflow step binds, from its {@code uri}.
     *
     * @throws IllegalArgumentException
     *             when the step's URI names no id — retrieval then reports this
     *             knowledge base as failed rather than guessing a store
     */
    static String ragConfigIdOf(Map<String, Object> stepConfig) {
        Object uri = stepConfig == null ? null : stepConfig.get("uri");
        IResourceStore.IResourceId resourceId = null;
        if (uri != null) {
            try {
                resourceId = RestUtilities.extractResourceId(URI.create(uri.toString()));
            } catch (IllegalArgumentException e) {
                resourceId = null;
            }
        }
        if (resourceId == null || resourceId.getId() == null || resourceId.getId().isBlank()) {
            throw new IllegalArgumentException("The workflow step's knowledge base URI names no id: " + uri);
        }
        return resourceId.getId();
    }

    /**
     * The current version of the RAG configuration a workflow step binds;
     * {@code pinned} itself when the step pins exactly the current version, which
     * costs one lookup of the current version and no second read. A step that pins
     * no version is read again at the current one: {@code pinned} comes from
     * WorkflowTraversal's cache, which does not expire, so it may be a version from
     * before a promotion.
     *
     * @throws IllegalStateException
     *             when the step's URI names no configuration, or its current
     *             version cannot be determined — a configuration with no live
     *             version left included
     */
    private RagConfiguration currentVersionOf(Map<String, Object> stepConfig, RagConfiguration pinned) throws Exception {
        Object uri = stepConfig == null ? null : stepConfig.get("uri");
        if (uri == null) {
            throw new IllegalStateException("the workflow step names no knowledge base");
        }
        URI stepUri = URI.create(uri.toString());
        IResourceStore.IResourceId pinnedId = RestUtilities.extractResourceId(stepUri);
        if (pinnedId == null || pinnedId.getId() == null) {
            throw new IllegalStateException("the workflow step's knowledge base URI names no id");
        }
        IResourceStore.IResourceId current = resourceClientLibrary.getCurrentResourceId(stepUri);
        if (current == null || current.getVersion() == null) {
            throw new IllegalStateException("its current version cannot be determined");
        }
        if (current.getVersion().equals(pinnedId.getVersion())) {
            return pinned;
        }
        URI currentUri = new URI(stepUri.getScheme(), stepUri.getAuthority(), stepUri.getPath(), "version=" + current.getVersion(), null);
        RagConfiguration currentConfig = resourceClientLibrary.getResource(currentUri, RagConfiguration.class);
        if (currentConfig == null) {
            throw new IllegalStateException("its current version cannot be read");
        }
        return currentConfig;
    }

    /**
     * Resolve the character cap for the assembled RAG block. {@code null},
     * {@code -1} or {@code 0} mean "unbounded" (the pre-F7 behavior).
     */
    static int resolveMaxChars(LlmConfiguration.Task task) {
        Integer configured = task != null ? task.getMaxRagContextChars() : null;
        return configured != null && configured > 0 ? configured : -1;
    }

    /**
     * Formats retrieval results into a structured context string for the LLM,
     * stopping once {@code maxChars} is reached.
     *
     * @param maxChars
     *            character ceiling for the whole block; {@code -1} = unbounded
     */
    static String formatRagContext(List<RetrievalResult> results, int maxChars) {
        StringBuilder sb = new StringBuilder();
        String currentKb = null;
        int omitted = 0;

        for (RetrievalResult result : results) {
            var chunk = new StringBuilder();
            if (!result.kbName().equals(currentKb)) {
                if (currentKb != null) {
                    chunk.append("\n");
                }
                chunk.append("### Source: ").append(result.kbName()).append("\n\n");
            }
            chunk.append(result.content().textSegment() != null && result.content().textSegment().text() != null
                    ? result.content().textSegment().text()
                    : "").append("\n\n");

            if (maxChars > 0 && sb.length() + chunk.length() > maxChars) {
                omitted++;
                continue;
            }
            if (!result.kbName().equals(currentKb)) {
                currentKb = result.kbName();
            }
            sb.append(chunk);
        }

        if (omitted > 0) {
            LOGGER.warnf("RAG context capped at %d chars — %d retrieved chunk(s) omitted. "
                    + "Raise maxRagContextChars or lower maxResults/knowledge base count.", maxChars, omitted);
            sb.append("\n[... ").append(omitted).append(" further retrieved passage(s) omitted: RAG context limit (")
                    .append(maxChars).append(" chars) reached ...]");
        }

        return sb.toString().trim();
    }
}
