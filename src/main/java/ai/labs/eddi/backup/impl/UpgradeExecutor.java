/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.workflows.rest.RestWorkflowStore;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.engine.runtime.rest.interceptors.DocumentDescriptorFilter;
import ai.labs.eddi.engine.runtime.service.WorkflowStoreService;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.documents.ConfigurationReferenceAccess;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.hitl.oversight.AgentCallOversightGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IResourceSource.*;
import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.backup.model.UpgradeResult.ResourceFailure;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.IRestApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.dictionary.IDictionaryStore;
import ai.labs.eddi.configs.dictionary.IRestDictionaryStore;
import ai.labs.eddi.configs.dictionary.model.DictionaryConfiguration;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.IRestMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.output.IOutputStore;
import ai.labs.eddi.configs.output.IRestOutputStore;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.parser.IRestParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.propertysetter.IPropertySetterStore;
import ai.labs.eddi.configs.propertysetter.IRestPropertySetterStore;
import ai.labs.eddi.configs.propertysetter.model.PropertySetterConfiguration;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.RestRagStore;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseStorageGuard;
import ai.labs.eddi.configs.rules.ExistingRuleSetWrite;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.rules.IRestRuleSetStore;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.WorkflowConfigSaveValidator;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.modules.llm.impl.LlmConfigSaveValidator;
import ai.labs.eddi.modules.llm.impl.VaultReferencePlacementGuard;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.stream.Collectors;

import static ai.labs.eddi.backup.impl.AbstractBackupService.AGENT_EXT;
import static ai.labs.eddi.backup.impl.AbstractBackupService.PARSER_EXT;
import static ai.labs.eddi.backup.impl.AbstractBackupService.WORKFLOW_EXT;
import static ai.labs.eddi.configs.descriptors.ResourceUtilities.createDocumentDescriptor;

/**
 * Executes an upgrade by syncing content from a source into an existing target
 * agent. For each selected resource in the preview, writes the source content
 * into the target's existing resource (creating a new version).
 * <p>
 * Matched resources are written as new versions of the target's own resources
 * and the agent is re-pointed at them. Beyond that, a run can create resources
 * and whole workflows the target lacks, take off the workflows the source no
 * longer has, reorder workflows, and adopt the source agent's own settings
 * (except {@code signInterAgentMessages}, which stays off when the target's own
 * key cannot sign); a resource the target changed locally since the last sync
 * (CONFLICT) is only overwritten when it is named in the selection. Nothing is
 * written when the source changes nothing.
 * <p>
 * Adding an extension type takes two edits: register the resource authority in
 * {@link WorkflowExtensions} (file extension + remote REST path) and add its
 * store operations to {@link #resolveExtensionOps(String)}.
 *
 * @since 6.0.0
 */
@ApplicationScoped
public class UpgradeExecutor {

    private static final Logger LOGGER = Logger.getLogger(UpgradeExecutor.class);

    private final IRestAgentStore agentStore;
    private final IRestWorkflowStore workflowStore;
    private final IRestPromptSnippetStore snippetStore;
    private final IJsonSerialization jsonSerialization;
    private final StructuralMatcher structuralMatcher;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final BackupMetrics metrics;

    private final ResourceAccessGuard resourceAccessGuard;

    /**
     * Who may write {@code ${caller:token}}. Null when built outside the container,
     * where the check is skipped. Updates go through the REST stores, which apply
     * it themselves; the direct create in createExtension bypasses them, so they
     * apply it here.
     */
    private CallerTokenAuthorPolicy callerTokenAuthorPolicy;

    @Inject
    void useCallerTokenAuthorPolicy(CallerTokenAuthorPolicy policy) {
        this.callerTokenAuthorPolicy = policy;
    }

    /**
     * Who may write restricted LLM providers, Jlama paths and content logging. Null
     * when built outside the container, where the check is skipped; applied to the
     * direct create in createExtension like the caller-token policy above.
     */
    private LlmProviderAuthorPolicy llmProviderAuthorPolicy;

    @Inject
    void useLlmProviderAuthorPolicy(LlmProviderAuthorPolicy policy) {
        this.llmProviderAuthorPolicy = policy;
    }

    /**
     * Whether the caller may use the configurations an LLM configuration names (a
     * summary model, a document index). Null when built outside the container,
     * where the check is skipped.
     */
    private ConfigurationReferenceAccess referenceAccess;

    @Inject
    void useReferenceAccess(ConfigurationReferenceAccess access) {
        this.referenceAccess = access;
    }

    /**
     * Refuses a {@code ${vault:…}} outside a model's credential parameters. Null
     * when built outside the container, where the check is skipped. Updates go
     * through the REST stores, which apply it; the direct create in createExtension
     * applies it here.
     */
    private VaultReferencePlacementGuard vaultReferencePlacementGuard;

    @Inject
    void useVaultReferencePlacementGuard(VaultReferencePlacementGuard guard) {
        this.vaultReferencePlacementGuard = guard;
    }

    /**
     * The storage rules for a knowledge base this run creates. Null when built
     * outside the container; {@link #applyStorageRulesToNewRag} then still forces
     * per-id isolation.
     */
    private KnowledgeBaseStorageGuard knowledgeBaseStorageGuard;

    @Inject
    void useKnowledgeBaseStorageGuard(KnowledgeBaseStorageGuard guard) {
        this.knowledgeBaseStorageGuard = guard;
    }

    /**
     * Whether the caller may use the connections a created knowledge base's sources
     * name — the check the REST create and the import make. Null when built outside
     * the container, where it is skipped.
     */
    private SourceConnectionAccess sourceConnectionAccess;

    /**
     * Gives a created knowledge base with audience {@code OWNER} to the caller.
     * Without the container it has no owner, so nobody can read it.
     */
    private KnowledgeBaseOwnerGuard ownerGuard = new KnowledgeBaseOwnerGuard();

    @Inject
    void useOwnerGuard(KnowledgeBaseOwnerGuard guard) {
        this.ownerGuard = guard;
    }

    @Inject
    void useSourceConnectionAccess(SourceConnectionAccess access) {
        this.sourceConnectionAccess = access;
    }

    /** See {@link RestImportService#applyStorageRulesToNewRag}. */
    void applyStorageRulesToNewRag(RagConfiguration config) {
        if (knowledgeBaseStorageGuard != null) {
            knowledgeBaseStorageGuard.prepareNew(config, false);
        } else if (config != null) {
            config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        }
    }

    /**
     * Refuses an agent-originated upgrade that would change the target's
     * {@code hitlConfig.oversight}. Null when built outside the container.
     */
    private AgentCallOversightGuard oversightGuard;

    @Inject
    void useOversightGuard(AgentCallOversightGuard guard) {
        this.oversightGuard = guard;
    }

    /** Field-injected; null in tests that build this executor by hand. */
    private AdminActionRecorder signingAudit;

    @Inject
    void useSigningAudit(AdminActionRecorder recorder) {
        this.signingAudit = recorder;
    }

    @Inject
    public UpgradeExecutor(IRestAgentStore agentStore,
            IRestWorkflowStore workflowStore,
            IRestPromptSnippetStore snippetStore,
            IJsonSerialization jsonSerialization,
            StructuralMatcher structuralMatcher,
            IDocumentDescriptorStore documentDescriptorStore,
            BackupMetrics metrics,
            ResourceAccessGuard resourceAccessGuard) {
        this.metrics = metrics;
        this.resourceAccessGuard = resourceAccessGuard;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.snippetStore = snippetStore;
        this.jsonSerialization = jsonSerialization;
        this.structuralMatcher = structuralMatcher;
        this.documentDescriptorStore = documentDescriptorStore;
    }

    /**
     * Execute an upgrade of the target agent with content from the source.
     *
     * @param source
     *            the resource source (ZIP, remote API, local)
     * @param targetAgentId
     *            the local agent to upgrade
     * @param selectedSourceIds
     *            source resource IDs to process (null = all)
     * @param workflowOrder
     *            desired final workflow order (null = append new ones at end)
     * @return what actually happened, per resource — see {@link UpgradeResult}
     */
    public UpgradeResult executeUpgrade(IResourceSource source,
                                        String targetAgentId,
                                        Set<String> selectedSourceIds,
                                        List<String> workflowOrder) {
        return executeUpgrade(source, targetAgentId, selectedSourceIds, workflowOrder, false);
    }

    /**
     * Refuses, before the caller writes anything of its own, agent settings that
     * {@link #executeUpgrade} would refuse: the same preview, the same selection,
     * the same checks. A ZIP upgrade imports the archive's connections before it
     * calls the upgrade, and a refusal there could only roll them back on a best
     * effort basis; checked here first, nothing is written. Settings the upgrade
     * would not adopt (no change, or an unselected conflict) are not checked.
     * <p>
     * The answer is what this check decided, to be handed to
     * {@link #executeUpgrade(IResourceSource, String, Set, List, boolean, AdoptionCheck)}:
     * the upgrade builds its own preview, and refuses to write when that preview no
     * longer agrees with this one.
     *
     * @return the target agent version this check saw and whether it would adopt
     *         the source's settings
     * @throws jakarta.ws.rs.BadRequestException
     *             naming the offending field
     */
    public AdoptionCheck checkAdoptedSettings(IResourceSource source, String targetAgentId, Set<String> selectedSourceIds)
            throws IOException {
        if (resourceAccessGuard != null) {
            resourceAccessGuard.requireAccess(targetAgentId, AccessLevel.EDIT, "agent");
        }
        ImportPreview preview = structuralMatcher.buildPreview(source, targetAgentId, true);
        String agentSettings = adoptedSettings(preview, selectedSourceIds, new Outcome());
        if (agentSettings != null) {
            validateAdoptedSettings(agentSettings);
        }
        return new AdoptionCheck(targetVersionSeen(preview, targetAgentId), agentSettings != null);
    }

    /**
     * What {@link #checkAdoptedSettings} decided, held through to the write.
     * <p>
     * The check and the upgrade each build their own preview of the target, and a
     * ZIP upgrade imports the archive's connections in between. Without this, a
     * change to the target agent in that gap — another sync, an edit, a
     * reconciliation — changed which settings the upgrade adopted, and the write
     * went ahead on a decision nobody had checked. Before its first write the
     * upgrade compares its own preview against this one, then re-reads the target's
     * current version from the store, and refuses with 409 when either disagrees. A
     * change landing after that re-read is caught only at the agent write, the last
     * one, and only when the upgrade adopts the source agent's settings — see
     * {@link #executeUpgrade(IResourceSource, String, Set, List, boolean, AdoptionCheck)}.
     * <p>
     * It deliberately carries no settings: the preview's content has the target's
     * credentials restored into it.
     *
     * @param targetAgentVersion
     *            the target agent version the check's preview compared against;
     *            {@code null} when it could not be established
     * @param adoptsSettings
     *            whether the upgrade would write the source agent's settings
     */
    public record AdoptionCheck(Integer targetAgentVersion, boolean adoptsSettings) {
    }

    /**
     * The target agent version a preview compared against: its agent row's, or the
     * store's current one when the preview has no agent row. One derivation for the
     * check and the upgrade, so the two agree whenever the target did not change.
     */
    private Integer targetVersionSeen(ImportPreview preview, String targetAgentId) {
        ResourceDiff agentDiff = agentRow(preview);
        if (agentDiff != null && agentDiff.targetVersion() != null) {
            return agentDiff.targetVersion();
        }
        return resolveLatestVersion(targetAgentId);
    }

    /**
     * Refuses (409) an upgrade whose own preview disagrees with the one
     * {@code precondition} was decided on. Called before the first write; a
     * {@code null} precondition (no check was made) passes. It compares the version
     * the preview recorded, not the store's current one: that is
     * {@link #requireTargetStillAtCheckedVersion}.
     */
    private void requireUnchangedSinceCheck(AdoptionCheck precondition, ImportPreview preview, String targetAgentId,
                                            String agentSettings) {
        if (precondition == null) {
            return;
        }
        Integer now = targetVersionSeen(preview, targetAgentId);
        boolean adoptsNow = agentSettings != null;
        if (Objects.equals(precondition.targetAgentVersion(), now) && precondition.adoptsSettings() == adoptsNow) {
            return;
        }
        throw targetChangedSinceCheck(targetAgentId, precondition.targetAgentVersion(), "now " + now,
                precondition.adoptsSettings() != adoptsNow
                        ? ", and the upgrade would " + (adoptsNow ? "now" : "no longer") + " adopt the source agent's settings"
                        : "");
    }

    /**
     * Refuses (409) an upgrade whose target agent the store no longer holds at the
     * version {@code precondition} was checked against. Called immediately before
     * the first resource write, after {@link #requireUnchangedSinceCheck}.
     * <p>
     * That comparison reads the version recorded in the upgrade's own preview, so a
     * save that landed after the preview was built passed it, and was noticed only
     * at the agent write: after snippets, extensions and workflows had been
     * written, as a 207 that kept the ZIP import's connections. This re-reads the
     * store, the authority. Nothing holds the agent for the length of the run, so a
     * save landing between this read and the first write is still caught only at
     * the agent write ({@link #updateAgentConfig}).
     * <p>
     * A {@code null} precondition, or one without a version, passes. A version the
     * store cannot name now is refused too: the agent write would fail on it after
     * the other writes had landed.
     * <p>
     * Reads the store only ({@link #readStoreVersion}), never the descriptor
     * fallback of {@link #resolveLatestVersion}: when the store lookup fails, the
     * descriptor may still name the version both previews saw while the store has
     * moved on, and this check would pass on exactly the stale answer it exists to
     * catch.
     */
    private void requireTargetStillAtCheckedVersion(AdoptionCheck precondition, String targetAgentId) {
        if (precondition == null || precondition.targetAgentVersion() == null) {
            return;
        }
        Integer current = readStoreVersion(targetAgentId);
        if (precondition.targetAgentVersion().equals(current)) {
            return;
        }
        throw targetChangedSinceCheck(targetAgentId, precondition.targetAgentVersion(),
                current != null ? "now " + current : "its current version could not be established", "");
    }

    /**
     * The 409 both pre-write checks refuse with; the body is {@code {"error":
     * "…"}}, like every other refusal of the import API.
     */
    private static WebApplicationException targetChangedSinceCheck(String targetAgentId, Integer checkedVersion, String now,
                                                                   String adoptionChange) {
        String message = "The target agent " + targetAgentId + " changed after the import was checked (version "
                + checkedVersion + ", " + now + ")" + adoptionChange
                + ". The upgrade wrote nothing; review the target agent and retry.";
        return new WebApplicationException(message, Response.status(Response.Status.CONFLICT)
                .entity(Map.of("error", message)).type(MediaType.APPLICATION_JSON).build());
    }

    /** The preview's agent row; {@code null} when it has none. */
    private static ResourceDiff agentRow(ImportPreview preview) {
        return preview.resources().stream()
                .filter(diff -> "agent".equals(diff.resourceType()))
                .findFirst().orElse(null);
    }

    /**
     * The source agent's settings the upgrade will write: the preview's agent row
     * when it is an UPDATE, a CONFLICT only when named; {@code null} otherwise.
     */
    private String adoptedSettings(ImportPreview preview, Set<String> selectedSourceIds, Outcome outcome) {
        ResourceDiff agentDiff = agentRow(preview);
        DiffAction agentAction = agentDiff != null && isSelected(selectedSourceIds, agentDiff.sourceId())
                ? resolveConflict(agentDiff, selectedSourceIds, "agent", agentDiff.name(), outcome)
                : null;
        return agentAction == DiffAction.UPDATE ? agentDiff.sourceContent() : null;
    }

    /**
     * Execute an upgrade, declaring whether the agent version it writes is
     * compatible with the one it replaces.
     * <p>
     * {@code compatible=false} is the default for every caller: a promoted
     * configuration comes from elsewhere and nobody has judged it against the
     * conversations running here, so it is a breaking version and those
     * conversations stay on the version they started on. The operator who has
     * judged it passes {@code true}, exactly as for a normal save, and
     * conversations on the previous version switch to the new one on their next
     * turn. Nothing is written when the source changes nothing, so the flag then
     * has no effect.
     *
     * @param compatible
     *            whether the new agent version continues the previous one's
     *            compatibility generation
     */
    public UpgradeResult executeUpgrade(IResourceSource source,
                                        String targetAgentId,
                                        Set<String> selectedSourceIds,
                                        List<String> workflowOrder,
                                        boolean compatible) {
        return executeUpgrade(source, targetAgentId, selectedSourceIds, workflowOrder, compatible, null);
    }

    /**
     * Execute an upgrade that {@link #checkAdoptedSettings} checked first.
     * <p>
     * Before anything is written, the upgrade's own preview is compared with the
     * check's, and then the target agent's current version is re-read from the
     * store: when the target is at another version, or the upgrade would now decide
     * otherwise about adopting the source agent's settings, it refuses with a 409
     * {@code WebApplicationException} and writes nothing.
     * <p>
     * Nothing holds the target for the length of the run, so a change landing after
     * that re-read is caught only at the agent write, which comes last, and only
     * when the run adopts the source agent's settings ({@link #updateAgentConfig}
     * compares versions only then). The run then records an agent failure instead
     * of a 409 (a 207): snippets it created stay, and the workflow and extension
     * versions it wrote stay in their stores but are not referenced by the agent. A
     * retry starts from that partly changed target. When the agent row is SKIP, no
     * settings are written: the newer agent version keeps its own settings, the
     * written workflows are attached to it, and no agent failure is recorded (a 201
     * unless another resource failed). An agent CONFLICT not named is a failure
     * ({@code resolveConflict}) whether or not the agent changed.
     *
     * @param precondition
     *            what the check decided; {@code null} skips the comparison
     */
    public UpgradeResult executeUpgrade(IResourceSource source,
                                        String targetAgentId,
                                        Set<String> selectedSourceIds,
                                        List<String> workflowOrder,
                                        boolean compatible,
                                        AdoptionCheck precondition) {
        // Configs from another instance or an older release keep importing: every
        // write of this run, its compensations included, is the write of an existing
        // configuration, so the stores' save-time checks only log. What they find in a
        // document that was written is collected into the result's warnings
        // (recordWritten); for a refused write it goes into the failure's reason.
        return LenientConfigWrite.call(() -> runUpgrade(source, targetAgentId, selectedSourceIds, workflowOrder, compatible, precondition));
    }

    /**
     * How a warning names a document: its name, which may be missing or shared with
     * another document, and its id.
     */
    private static String documentIdentity(String name, String id) {
        return name == null || name.isBlank() ? id : name + ", " + id;
    }

    /**
     * What the save-time checks find in a document: LLM configurations and
     * workflows have them.
     */
    static List<String> validatorFindings(Object content) {
        if (content instanceof LlmConfiguration llm) {
            return LlmConfigSaveValidator.problems(llm);
        }
        if (content instanceof WorkflowConfiguration workflow) {
            return WorkflowConfigSaveValidator.problems(workflow);
        }
        return List.of();
    }

    /**
     * Collects the warnings of a document the store has accepted: what the
     * save-time checks find, and where it carries the export placeholder. Only
     * after the write, so that a warning is never about content the target did not
     * take.
     *
     * @param identity
     *            names the document on this instance: the created resource's URI,
     *            or the updated resource's name and id
     */
    private static void recordWritten(Outcome outcome, Object content, String identity) {
        outcome.addFindings(validatorFindings(content));
        // Every type: the export placeholder ${vault:REDACTED} names no secret of this
        // instance, in an HTTP call's path as much as in an LLM key.
        try {
            outcome.addFindings(ImportRedactedPlaceholders.labelled(ImportRedactedPlaceholders.findIn(content, Set.of()), identity));
        } catch (Exception e) {
            LOGGER.warnf("Could not check an upgraded document for export placeholders (${vault:REDACTED}): %s",
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * The reason of a failed write, with what the save-time checks found in the
     * document that was not written: they may explain the refusal.
     */
    private static String withValidatorFindings(String reason, Object content) {
        List<String> found = validatorFindings(content);
        return found.isEmpty() ? reason : reason + " (the save checks on that document found: " + String.join("; ", found) + ")";
    }

    private UpgradeResult runUpgrade(IResourceSource source,
                                     String targetAgentId,
                                     Set<String> selectedSourceIds,
                                     List<String> workflowOrder,
                                     boolean compatible,
                                     AdoptionCheck precondition) {
        var outcome = new Outcome();
        metrics.upgradeAttempted();
        try {
            // 0. The caller must be able to EDIT the target before anything is written.
            // The writes below each go through a guarded REST store, but the agent —
            // the one write that would refuse a caller holding only VIEW or USE — comes
            // LAST, after snippets, extensions and workflows have already been created
            // or versioned. Refusing up front leaves nothing half-applied.
            if (resourceAccessGuard != null) {
                resourceAccessGuard.requireAccess(targetAgentId, AccessLevel.EDIT, "agent");
            }
            // 1. Build the preview to get the match map. Content is requested because
            // the target's current JSON is needed to put back values the export's
            // secret scrubber replaced with ${vault:REDACTED} — see
            // restoreRedactedSecrets.
            ImportPreview preview = structuralMatcher.buildPreview(source, targetAgentId, true);
            // Before anything is written, like the EDIT check above: an agent's own call
            // may not change the target's oversight policy through a sync.
            requireNoAgentOriginatedOversightChange(preview, targetAgentId, selectedSourceIds);
            // The agent's adopted settings are written last; a refusal of them must come
            // before the first snippet, extension or workflow is.
            requireMayAdoptAgentSettings(preview, selectedSourceIds, targetAgentId);

            List<WorkflowSourceData> sourceWorkflows = source.readWorkflows();
            List<SnippetSourceData> sourceSnippets = source.readSnippets();

            // Build a lookup: sourceId → ResourceDiff
            Map<String, ResourceDiff> diffMap = preview.resources().stream()
                    .collect(Collectors.toMap(ResourceDiff::sourceId, d -> d, (a, b) -> a));

            // The agent's own settings — HITL, capabilities, memory policy, channels.
            // Only workflows were ever written, so a changed setting showed as an
            // agent UPDATE in the preview and then never arrived. The preview's
            // source content is already rewritten onto the target (its workflows, its
            // identity, its secrets), so it is exactly what is written.
            // A CONFLICT — settings changed here since the last sync — is taken only
            // when named; the workflow changes below are written either way.
            String agentSettings = adoptedSettings(preview, selectedSourceIds, outcome);

            // The caller checked this upgrade on a preview of its own (a ZIP upgrade,
            // before it imports the archive's connections). Written on a decision that
            // check never saw, a change to the target in between would go unnoticed.
            requireUnchangedSinceCheck(precondition, preview, targetAgentId, agentSettings);

            // Refused before the first write. The agent store checks these settings
            // only at the agent update, the LAST write: an invalid healthConfig or
            // HITL gate then failed the run with a generic 500 after the snippets,
            // extensions and workflows had landed, and none of them were rolled back.
            if (agentSettings != null) {
                validateAdoptedSettings(agentSettings);
            }

            // The comparison above reads the version the preview recorded, so a save
            // after the preview was built slipped through it. Re-read from the store
            // immediately before the first write; nothing may come in between.
            requireTargetStillAtCheckedVersion(precondition, targetAgentId);

            // 2. Process snippets first (they must exist before other resources reference
            // them)
            for (SnippetSourceData snippet : sourceSnippets) {
                ResourceDiff diff = diffMap.get(snippet.sourceId());
                if (diff == null || !isSelected(selectedSourceIds, snippet.sourceId()))
                    continue;
                processSnippet(snippet, diff, selectedSourceIds, outcome);
            }

            // 3. Process each workflow's extensions
            // Track workflow URI updates: targetWorkflowId → new version URI
            Map<String, URI> updatedWorkflowUris = new LinkedHashMap<>();
            List<URI> newWorkflowUris = new ArrayList<>();
            // Workflows rewritten, and extensions whose new version a rewritten workflow
            // references. Counted as updated only once the agent that loads those
            // workflows has been written: before that, nothing deployed uses them.
            int deliveredResources = 0;

            for (WorkflowSourceData sourceWf : sourceWorkflows) {
                Map<String, ResourceDiff> workflowDiffs = diffsOfWorkflow(preview, diffMap, sourceWf.positionIndex());
                ResourceDiff wfDiff = workflowDiffs.get(sourceWf.sourceId());
                if (wfDiff == null)
                    continue;

                if (wfDiff.action() == DiffAction.CREATE) {
                    // New workflow — create it if selected
                    if (isSelected(selectedSourceIds, sourceWf.sourceId())) {
                        URI newUri = createNewWorkflow(sourceWf, selectedSourceIds, outcome);
                        if (newUri != null) {
                            newWorkflowUris.add(newUri);
                            outcome.created++;
                        }
                    }
                } else {
                    // Matched workflow — process its extensions whatever the
                    // workflow-level action says.
                    //
                    // The action is decided from the workflow JSON alone, and on the
                    // most natural sync path — export an agent, edit one extension in
                    // the ZIP, upgrade the same agent — that JSON is byte-identical on
                    // both sides, so the workflow came back SKIP. Reading the extension
                    // diffs only inside the UPDATE branch therefore threw away every
                    // extension change the preview had just shown the operator, and the
                    // response still said 200 OK.
                    // The workflow document itself changed — reordered steps, a
                    // changed step config, a condition — and the preview said so.
                    // Counting that as "skipped" and writing nothing told the
                    // operator the sync was a no-op while their edit was dropped.
                    //
                    // A CONFLICT — steps changed on this instance since the last sync —
                    // is adopted only when named; otherwise the extensions below are
                    // still written and repointed, and only the step structure stays.
                    DiffAction workflowAction = isSelected(selectedSourceIds, sourceWf.sourceId())
                            ? resolveConflict(wfDiff, selectedSourceIds, "workflow", sourceWf.name(), outcome)
                            : wfDiff.action();
                    boolean adoptSourceConfig = workflowAction == DiffAction.UPDATE
                            && isSelected(selectedSourceIds, sourceWf.sourceId());

                    Map<String, WorkflowExtensions.ExtensionRef> targetRefs = targetReferences(wfDiff);
                    // Decided before anything is written: a resource for a step the
                    // source adds may only be created when the adoption that places it
                    // is certain to happen. Deciding it afterwards left the resource
                    // behind, unreferenced, whenever the adoption was then refused.
                    String adoptionBlocker = adoptSourceConfig
                            ? adoptionBlocker(sourceWf, targetRefs, workflowDiffs, selectedSourceIds)
                            : workflowAction == null
                                    ? "the workflow was changed on this instance and is left alone"
                                    : wfDiff.action() == DiffAction.SKIP
                                            ? "the source workflow itself did not change"
                                            : "the workflow was left out of the selection";

                    // Asked before anything is written, like for a new workflow: the store
                    // refuses such a document only after the resources it names were
                    // written, which then nothing uses.
                    String hiddenCredential = hiddenCredentialIn(sourceWf, wfDiff, workflowDiffs, selectedSourceIds, adoptSourceConfig,
                            adoptionBlocker, targetRefs);
                    if (hiddenCredential != null) {
                        outcome.failed(sourceWf.sourceId(), "workflow", sourceWf.name(), hiddenCredential);
                        continue;
                    }

                    Set<String> createdForAdoption = new HashSet<>();
                    Set<String> deliverableKeys = new LinkedHashSet<>();
                    Map<String, URI> extensionUpdates = processWorkflowExtensions(
                            sourceWf, workflowDiffs, selectedSourceIds, adoptionBlocker, targetRefs, createdForAdoption,
                            deliverableKeys, outcome);

                    int failuresBefore = outcome.failures.size();
                    Set<String> placedKeys = new LinkedHashSet<>();
                    URI updatedUri = extensionUpdates.isEmpty() && !adoptSourceConfig
                            ? null
                            : updateMatchedWorkflow(sourceWf, wfDiff, extensionUpdates,
                                    adoptSourceConfig, createdForAdoption, placedKeys, outcome);
                    if (updatedUri != null) {
                        updatedWorkflowUris.put(wfDiff.targetId(), updatedUri);
                        // Counted only when nothing failed on the way: a workflow whose
                        // descriptor still names the old version was written but cannot be
                        // deployed, and reporting it as updated overstates what landed.
                        if (outcome.failures.size() == failuresBefore) {
                            deliveredResources++;
                        }
                        // An extension counts as updated only once the workflow the agent
                        // is about to point at references its new version — and, below,
                        // once that agent has been written. Counting it when it was written
                        // let a run report "2 updated" next to a failure saying that very
                        // resource is not deployed, or count extensions whose workflow the
                        // store then refused.
                        for (String key : deliverableKeys) {
                            // A dictionary only a parser document names is placed by that
                            // document, so it is delivered when the parser's step is.
                            int marker = key.indexOf(WorkflowExtensions.DOCUMENT_MARKER);
                            if (placedKeys.contains(marker < 0 ? key : key.substring(0, marker))) {
                                deliveredResources++;
                            }
                        }
                    } else if (extensionUpdates.isEmpty() && outcome.failures.size() == failuresBefore
                            && (wfDiff.action() == DiffAction.SKIP || adoptSourceConfig)) {
                        // "skipped" means the content was already identical. A workflow the
                        // preview marked changed and the operator deselected is neither —
                        // like every other deselected resource, it is not counted at all.
                        outcome.skipped++;
                    }
                }
            }

            // 4. Update the agent config with new workflow version URIs — but only
            // when there is something to write. An unconditional update wrote a
            // byte-identical agent configuration and bumped its version, so a CI job
            // that syncs on every build inflated the version history forever and
            // 'v14' said nothing about whether anything had changed.
            // Workflows the source no longer has. They come off the agent; the documents
            // stay in the store, because earlier agent versions still name them.
            Set<String> removedWorkflowIds = new LinkedHashSet<>();
            for (ResourceDiff diff : preview.resources()) {
                if ("workflow".equals(diff.resourceType()) && diff.action() == DiffAction.REMOVE
                        && diff.targetId() != null && isSelected(selectedSourceIds, diff.sourceId())) {
                    removedWorkflowIds.add(diff.targetId());
                }
            }

            boolean agentMayChange = !updatedWorkflowUris.isEmpty()
                    || !newWorkflowUris.isEmpty()
                    || !removedWorkflowIds.isEmpty()
                    || agentSettings != null
                    || (workflowOrder != null && !workflowOrder.isEmpty());

            int failuresBeforeAgent = outcome.failures.size();
            URI writtenAgentUri = agentMayChange
                    ? updateAgentConfig(targetAgentId, updatedWorkflowUris, newWorkflowUris, removedWorkflowIds,
                            agentSettings, agentSettings != null ? agentRow(preview).targetVersion() : null,
                            agentSettings != null && PreviewRedaction.hidesPartOf(AGENT_EXT, source.readAgent().config()), workflowOrder,
                            compatible, outcome)
                    : null;
            boolean agentUpdated = writtenAgentUri != null;
            URI agentUri = agentUpdated ? writtenAgentUri : currentAgentUri(targetAgentId);

            // The agent write can land while its descriptor bump fails: the new
            // agent version exists but the deployment and the next sync still
            // resolve the old one, so nothing it references is delivered yet.
            // Counting the workflows and extensions then reported "N updated" next
            // to a failure saying the agent that loads them is not deployable.
            if (agentUri != null && outcome.failures.size() == failuresBeforeAgent) {
                outcome.updated += deliveredResources;
            }

            if (!agentUpdated) {
                LOGGER.infof("Agent '%s' upgrade wrote no agent changes — agent version left at %s",
                        LogSanitizer.sanitize(targetAgentId), LogSanitizer.sanitize(String.valueOf(agentUri)));
            }

            UpgradeResult result = outcome.toResult(agentUri, agentUpdated);
            metrics.upgradeCompleted(result.updated(), result.created(), result.skipped(),
                    result.failures().size());
            return result;

        } catch (WebApplicationException e) {
            // A target agent that cannot be read is a 404 the operator can act on.
            // Wrapping it turned the one actionable failure of a sync into a 500.
            metrics.upgradeFailed();
            LOGGER.errorf(e, "Upgrade failed for target agent %s", LogSanitizer.sanitize(targetAgentId));
            throw e;
        } catch (ForbiddenException e) {
            // The caller's refusal, not a server fault: re-thrown as is so the
            // endpoint answers 403 rather than wrapping it into a 500.
            metrics.upgradeFailed();
            throw e;
        } catch (Exception e) {
            metrics.upgradeFailed();
            LOGGER.errorf(e, "Upgrade failed for target agent %s", LogSanitizer.sanitize(targetAgentId));
            throw new RuntimeException("Upgrade failed: " + e.getMessage(), e);
        }
    }

    /**
     * Refuses (403) an upgrade carrying {@code X-EDDI-Agent-Call} whose agent
     * settings would change the target's {@code hitlConfig.oversight}. The agent
     * write at the end goes through {@code RestAgentStore.updateAgent}, which
     * refuses it as well — but only after workflows and extensions have been
     * written; checked here, nothing is. Both an UPDATE and a CONFLICT are checked,
     * since either may be adopted.
     */
    void requireNoAgentOriginatedOversightChange(ImportPreview preview, String targetAgentId, Set<String> selectedSourceIds)
            throws IOException {
        if (oversightGuard == null || !oversightGuard.isAgentOriginated() || preview == null || preview.resources() == null) {
            return;
        }
        ResourceDiff agentDiff = preview.resources().stream().filter(diff -> "agent".equals(diff.resourceType())).findFirst().orElse(null);
        if (agentDiff == null || agentDiff.sourceContent() == null || !isSelected(selectedSourceIds, agentDiff.sourceId())) {
            return;
        }
        // Mirrors resolveConflict: a CONFLICT is adopted only when the caller names the
        // agent explicitly; otherwise its settings stay as they are and there is
        // nothing to refuse.
        boolean adopted = agentDiff.action() == DiffAction.UPDATE || (agentDiff.action() == DiffAction.CONFLICT
                && selectedSourceIds != null && selectedSourceIds.contains(agentDiff.sourceId()));
        if (!adopted) {
            return;
        }
        AgentConfiguration incoming = jsonSerialization.deserialize(agentDiff.sourceContent(), AgentConfiguration.class);
        oversightGuard.requireNoOversightChange(targetAgentId, incoming, () -> {
            Integer version = resolveLatestVersion(targetAgentId);
            if (version == null) {
                // Not "no stored agent": unknown. Thrown, so the guard refuses up front
                // instead of comparing against nothing and letting resources be written.
                throw new IllegalStateException("the current version of agent " + targetAgentId + " could not be established");
            }
            return agentStore.readAgent(targetAgentId, version);
        });
    }

    /**
     * Mutable tally of what an upgrade did, turned into an immutable
     * {@link UpgradeResult} at the end.
     * <p>
     * One instance belongs to exactly one {@code executeUpgrade} call and never
     * escapes it, so the bean itself stays stateless.
     */
    private static final class Outcome {
        private int updated;
        private int created;
        private int skipped;
        /** What the agent write was declared and the generation it landed on. */
        private Boolean compatible;
        private Integer compatibilityGeneration;
        private final List<ResourceFailure> failures = new ArrayList<>();
        /** See {@link UpgradeResult#warnings()}. */
        private final List<String> warnings = new ArrayList<>();
        /**
         * Target resource id -> the version this run's own update produced. A resource
         * two target workflows share is written once per workflow, and the second write
         * meets a 409 naming the first one's version: that newer version is this run's,
         * not a local edit to protect.
         */
        private final Map<String, Integer> versionsWritten = new HashMap<>();

        static String reasonOf(Throwable cause) {
            return cause.getMessage() != null
                    ? cause.getClass().getSimpleName() + ": " + cause.getMessage()
                    : cause.getClass().getSimpleName();
        }

        void failed(String sourceId, String resourceType, String name, Throwable cause) {
            failures.add(new ResourceFailure(sourceId, resourceType, name, reasonOf(cause)));
        }

        void failed(String sourceId, String resourceType, String name, String reason) {
            failures.add(new ResourceFailure(sourceId, resourceType, name, reason));
        }

        /**
         * What the stores' save-time checks find in the documents this run wrote (they
         * only log inside {@link LenientConfigWrite}), and the export placeholders
         * those documents carry. Reported whether or not the agent moved.
         */
        private final List<String> findings = new ArrayList<>();

        void addFindings(List<String> found) {
            found.stream().filter(finding -> !findings.contains(finding)).forEach(findings::add);
        }

        UpgradeResult toResult(URI agentUri, boolean agentUpdated) {
            List<String> reported = new ArrayList<>(agentUpdated ? warnings : List.of());
            findings.stream().filter(finding -> !reported.contains(finding)).forEach(reported::add);
            return new UpgradeResult(agentUri, agentUpdated, updated, created, skipped, List.copyOf(failures),
                    agentUpdated ? compatible : null, agentUpdated ? compatibilityGeneration : null, reported);
        }
    }

    // ==================== Snippet Processing ====================

    private void processSnippet(SnippetSourceData sourceSnippet, ResourceDiff diff, Set<String> selectedSourceIds,
                                Outcome outcome) {
        DiffAction action = resolveConflict(diff, selectedSourceIds, "snippet", sourceSnippet.name(), outcome);
        if (action == null) {
            return;
        }
        try {
            if (action == DiffAction.UPDATE && diff.targetId() != null) {
                // Update existing snippet. The store answers a non-200 without
                // throwing, and advancing the descriptor past a write that did not
                // happen points every reader at a version that does not exist.
                Response updated = snippetStore.updateSnippet(diff.targetId(), diff.targetVersion(), sourceSnippet.snippet());
                if (updated == null || updated.getStatus() != 200) {
                    outcome.failed(sourceSnippet.sourceId(), "snippet", sourceSnippet.name(),
                            "the store did not accept the update");
                    return;
                }
                recordWritten(outcome, sourceSnippet.snippet(), documentIdentity(sourceSnippet.name(), diff.targetId()));
                if (bumpDescriptorOrFail(diff.targetId(), diff.targetVersion(), "snippet",
                        sourceSnippet.sourceId(), sourceSnippet.name(), outcome)) {
                    outcome.updated++;
                }
                LOGGER.infof("Updated snippet '%s' (target=%s, v%d→v%d)",
                        LogSanitizer.sanitize(sourceSnippet.name()), LogSanitizer.sanitize(diff.targetId()), diff.targetVersion(),
                        diff.targetVersion() + 1);
            } else if (action == DiffAction.CREATE) {
                // Create the new snippet. Counted only when it can be found afterwards:
                // the store answers a refusal without throwing, and a snippet with no
                // descriptor never resolves in a template — counting either as created
                // reported it in "created" and in "failures" at once.
                Response created = snippetStore.createSnippet(sourceSnippet.snippet());
                if (created == null || created.getStatus() != Response.Status.CREATED.getStatusCode()) {
                    outcome.failed(sourceSnippet.sourceId(), "snippet", sourceSnippet.name(),
                            "the store did not accept the create");
                    return;
                }
                String createdSnippet = created.getHeaderString("X-Resource-URI");
                recordWritten(outcome, sourceSnippet.snippet(), createdSnippet != null
                        ? createdSnippet
                        : documentIdentity(sourceSnippet.name(), sourceSnippet.sourceId()));
                if (createDescriptorFor(created, "snippet", sourceSnippet.sourceId(), sourceSnippet.name(), outcome)) {
                    outcome.created++;
                }
                LOGGER.infof("Created snippet '%s'", LogSanitizer.sanitize(sourceSnippet.name()));
            } else {
                outcome.skipped++;
            }
        } catch (Exception e) {
            LOGGER.warnf(e, "Failed to process snippet '%s'", LogSanitizer.sanitize(sourceSnippet.name()));
            outcome.failed(sourceSnippet.sourceId(), "snippet", sourceSnippet.name(), e);
        }
    }

    /**
     * What to do with a resource the preview called CONFLICT — changed on this
     * instance since the last sync wrote it, and changed on the source too.
     * <p>
     * Written only when the caller named it in {@code selectedResources}: that is
     * the operator deciding the source wins. A sync of everything leaves it alone
     * and says so, because silently overwriting a production hotfix with the
     * staging copy is the one outcome a promotion must never produce unasked.
     *
     * @return the action to carry out — the diff's own, UPDATE for a conflict the
     *         caller chose to overwrite — or null when it is left alone (the reason
     *         is recorded)
     */
    private static DiffAction resolveConflict(ResourceDiff diff, Set<String> selectedSourceIds, String resourceType,
                                              String name, Outcome outcome) {
        if (diff.action() != DiffAction.CONFLICT) {
            return diff.action();
        }
        if (selectedSourceIds != null && selectedSourceIds.contains(diff.sourceId())) {
            return DiffAction.UPDATE;
        }
        outcome.failed(diff.sourceId(), resourceType, name,
                "it was changed on this instance since the last sync wrote it (now v" + diff.targetVersion()
                        + "), and the source changed it too — it was left alone. To overwrite the local change,"
                        + " select it explicitly (selectedResources); or carry that change back to the source first");
        return null;
    }

    /**
     * Writes the {@link DocumentDescriptor} for a resource this run created.
     * <p>
     * Nothing else will. A create through the HTTP API gets its descriptor from
     * {@code DocumentDescriptorFilter}; an in-process create gets nothing, and for
     * a snippet that is not cosmetic — {@code PromptSnippetService} enumerates
     * snippets <em>by descriptor</em>, so one without a descriptor never resolves
     * in a template, and {@link StructuralMatcher#buildExistingSnippetNameMap}
     * lists them the same way, so the next preview offers the same snippet as
     * CREATE again and every sync writes another copy.
     *
     * @param createResponse
     *            the store's answer to the create
     * @return true when the descriptor was written; otherwise the failure has been
     *         recorded
     */
    private boolean createDescriptorFor(Response createResponse, String resourceType, String sourceId,
                                        String name, Outcome outcome) {
        String createdUri = createResponse == null ? null : createResponse.getHeaderString("X-Resource-URI");
        if (createdUri == null || createdUri.isBlank()) {
            outcome.failed(sourceId, resourceType, name,
                    "it was created but the store named no resource URI, so no descriptor could be written"
                            + " and nothing will find it");
            return false;
        }
        try {
            URI uri = URI.create(createdUri);
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            if (resourceId == null || resourceId.getId() == null) {
                throw new IllegalStateException("created URI carries no resource id: " + createdUri);
            }
            DocumentDescriptor descriptor = createDocumentDescriptor(uri);
            // Named, so the Manager's list does not show a blank row and the matcher
            // can pair it by name on the next sync without reading the document.
            descriptor.setName(name);
            descriptor.setSyncedVersion(resourceId.getVersion());
            documentDescriptorStore.createDescriptor(resourceId.getId(), resourceId.getVersion(),
                    resourceAccessGuard.stampNewDescriptor(descriptor), ChangeKind.IMPORT);
            return true;
        } catch (Exception e) {
            LOGGER.warnf(e, "Created %s '%s' but could not write its descriptor",
                    LogSanitizer.sanitize(resourceType), LogSanitizer.sanitize(name));
            outcome.failed(sourceId, resourceType, name,
                    "it was created but its descriptor could not be written, so nothing will find it: "
                            + e.getMessage());
            return false;
        }
    }

    // ==================== Workflow Extension Processing ====================

    /**
     * The preview's rows as one workflow sees them: the rows the matcher emitted
     * for this workflow's position take precedence over same-id rows of other
     * workflows.
     * <p>
     * A resource two source workflows share has a copy per workflow on the target
     * (an import copies it once per workflow), so the matcher emits one row per
     * workflow with different targets. Looking it up by source id alone answered
     * every workflow with the first workflow's row: the second workflow's copy was
     * never written, the first one was written twice (the second time against a
     * stale version), the second workflow was repointed at the first workflow's
     * copy and its own was orphaned — and a SKIP in the first workflow hid an
     * UPDATE in the second that the preview had shown.
     */
    private static Map<String, ResourceDiff> diffsOfWorkflow(ImportPreview preview, Map<String, ResourceDiff> allDiffs,
                                                             int workflowIndex) {
        Map<String, ResourceDiff> own = new HashMap<>();
        for (ResourceDiff diff : preview.resources()) {
            if (diff.workflowIndex() == workflowIndex) {
                own.putIfAbsent(diff.sourceId(), diff);
            }
        }
        if (own.isEmpty()) {
            return allDiffs;
        }
        Map<String, ResourceDiff> scoped = new HashMap<>(allDiffs);
        scoped.putAll(own);
        return scoped;
    }

    /**
     * Why a matched workflow cannot be written, because a document this run would
     * store for it carries the marker that stands for a hidden credential (see
     * {@link RedactionMarkerGuard}); null when none does. Looks at every selected
     * resource with something to write and a place to go, and at the workflow
     * document itself: the source's when its steps are adopted, otherwise the one
     * on this instance, whose references are repointed.
     */
    private String hiddenCredentialIn(WorkflowSourceData sourceWf, ResourceDiff wfDiff, Map<String, ResourceDiff> diffMap,
                                      Set<String> selectedSourceIds, boolean adoptSourceConfig, String adoptionBlocker,
                                      Map<String, WorkflowExtensions.ExtensionRef> targetRefs) {
        boolean writesAResource = false;
        for (Map.Entry<String, ExtensionSourceData> entry : sourceWf.extensions().entrySet()) {
            ExtensionSourceData extension = entry.getValue();
            ResourceDiff diff = diffMap.get(extension.sourceId());
            if (diff == null || !isWritten(diff, selectedSourceIds)
                    || placementBlocker(entry.getKey(), extension, diff.action(), sourceWf, diffMap, selectedSourceIds, adoptionBlocker,
                            targetRefs) != null) {
                continue;
            }
            writesAResource = true;
            List<String> fields = hiddenCredentialsOf(extension, diff);
            if (!fields.isEmpty()) {
                return "nothing in this workflow was changed: its " + extension.type() + " '" + extension.name()
                        + "' has a hidden credential at " + String.join(", ", fields) + HOW_TO_SUPPLY_A_HIDDEN_CREDENTIAL;
            }
        }
        if (adoptSourceConfig && adoptionBlocker == null) {
            WorkflowConfiguration adopted = adoptedConfig(sourceWf, wfDiff);
            List<String> fields = ConfigSecretRedactor.markerPaths(adopted).stream().map(path -> WorkflowExtensions.namingStep(path, adopted))
                    .toList();
            return fields.isEmpty()
                    ? null
                    : "nothing in this workflow was changed: its steps have a hidden credential at " + String.join(", ", fields)
                            + HOW_TO_SUPPLY_A_HIDDEN_CREDENTIAL;
        }
        if (writesAResource) {
            List<String> fields = hiddenCredentialsOfTarget(wfDiff);
            if (!fields.isEmpty()) {
                return "nothing in this workflow was changed: the workflow on this instance has a hidden credential at "
                        + String.join(", ", fields) + ". Open it here, replace the credential with a ${vault:…} reference or ask an"
                        + " administrator to do it, and run the upgrade again";
            }
        }
        return null;
    }

    private static final String HOW_TO_SUPPLY_A_HIDDEN_CREDENTIAL = ". Replace it with a ${vault:…} reference in the source, or ask an"
            + " administrator to export it, and run the upgrade again";

    /** As {@link #resolveConflict} decides, without reporting anything. */
    private boolean isWritten(ResourceDiff diff, Set<String> selectedSourceIds) {
        return isSelected(selectedSourceIds, diff.sourceId()) && switch (diff.action()) {
            case CREATE, UPDATE -> true;
            case CONFLICT -> selectedSourceIds != null && selectedSourceIds.contains(diff.sourceId());
            default -> false;
        };
    }

    private List<String> hiddenCredentialsOf(ExtensionSourceData extension, ResourceDiff diff) {
        try {
            // An update puts this instance's own credential back where it has one.
            String json = diff.action() == DiffAction.CREATE
                    ? extension.contentJson()
                    : restoreRedactedSecrets(extension, extension.contentJson(), diff.targetContent());
            Object content = jsonSerialization.deserialize(json, resolveExtensionOps(extension.type()).configClass());
            return RedactionMarkerGuard.isRedactedDocumentType(content) ? ConfigSecretRedactor.markerPaths(content) : List.of();
        } catch (Exception e) {
            // Reported where the resource is written, as the error it is.
            LOGGER.debugf("Could not look for hidden credentials in %s '%s': %s", LogSanitizer.sanitize(extension.type()),
                    LogSanitizer.sanitize(extension.name()), LogSanitizer.sanitize(e.getMessage()));
            return List.of();
        }
    }

    /** What {@link #updateMatchedWorkflow} writes for a workflow it adopts. */
    private WorkflowConfiguration adoptedConfig(WorkflowSourceData sourceWf, ResourceDiff wfDiff) {
        WorkflowConfiguration target = null;
        try {
            target = RestWorkflowStore.readUnredacted(workflowStore, wfDiff.targetId(), wfDiff.targetVersion());
        } catch (Exception e) {
            // Reported where the workflow is written.
            LOGGER.debugf("Could not read workflow %s to look for hidden credentials: %s", LogSanitizer.sanitize(wfDiff.targetId()),
                    LogSanitizer.sanitize(e.getMessage()));
        }
        return WorkflowOnTarget.of(sourceWf.config(), target);
    }

    private List<String> hiddenCredentialsOfTarget(ResourceDiff wfDiff) {
        try {
            return ConfigSecretRedactor.markerPaths(RestWorkflowStore.readUnredacted(workflowStore, wfDiff.targetId(), wfDiff.targetVersion()));
        } catch (Exception e) {
            // Reported where the workflow is written.
            LOGGER.debugf("Could not look for hidden credentials in workflow %s: %s", LogSanitizer.sanitize(wfDiff.targetId()),
                    LogSanitizer.sanitize(e.getMessage()));
            return List.of();
        }
    }

    /**
     * For each extension in a matched workflow, update the target extension with
     * the source content.
     *
     * @param adoptionBlocker
     *            null when the source workflow's steps will replace the target's —
     *            a resource for a step the target does not have is then created and
     *            wired in by the adoption; otherwise why they will not, for the
     *            operator
     * @param targetRefs
     *            the target workflow's own references
     * @param createdForAdoption
     *            receives the key of every resource created for the adoption to
     *            place — the only references the adoption may add
     * @param deliverableKeys
     *            filled with the keys whose new version is fully written —
     *            descriptor included — and may be counted as updated once the
     *            workflow references it; see the caller
     * @return map of canonical extension key → updated extension URI (with new
     *         version), for the workflow's own references only — a resource a
     *         parser document names is repointed in that document, not in the
     *         workflow
     */
    private Map<String, URI> processWorkflowExtensions(
                                                       WorkflowSourceData sourceWf,
                                                       Map<String, ResourceDiff> diffMap,
                                                       Set<String> selectedSourceIds,
                                                       String adoptionBlocker,
                                                       Map<String, WorkflowExtensions.ExtensionRef> targetRefs,
                                                       Set<String> createdForAdoption,
                                                       Set<String> deliverableKeys,
                                                       Outcome outcome) {

        Map<String, URI> updates = new LinkedHashMap<>();
        // Target resource id -> the URI this run wrote it at, for the parser
        // documents that name those resources and are written after them.
        Map<String, URI> writtenThisRun = new HashMap<>();
        // Source resource id -> where that resource lives on the target now: what a
        // parser document's references are repointed at.
        Map<String, URI> onTargetBySourceId = new HashMap<>();

        for (Map.Entry<String, ExtensionSourceData> entry : parsersLast(sourceWf.extensions())) {
            String extensionKey = entry.getKey();
            ExtensionSourceData sourceExt = entry.getValue();
            ResourceDiff extDiff = diffMap.get(sourceExt.sourceId());
            boolean inDocument = WorkflowExtensions.isInDocument(extensionKey);

            if (extDiff == null)
                continue;
            if (extDiff.targetId() != null && extDiff.targetVersion() != null) {
                URI onTarget = targetUriOf(sourceExt.type(), extDiff.targetId(), extDiff.targetVersion());
                if (onTarget != null) {
                    onTargetBySourceId.put(sourceExt.sourceId(), onTarget);
                }
            }
            if (!isSelected(selectedSourceIds, sourceExt.sourceId()))
                continue;

            DiffAction action = resolveConflict(extDiff, selectedSourceIds, sourceExt.type(), sourceExt.name(), outcome);
            if (action == null) {
                continue;
            }
            if (action == DiffAction.CREATE || action == DiffAction.UPDATE) {
                String blocker = placementBlocker(extensionKey, sourceExt, action, sourceWf, diffMap, selectedSourceIds, adoptionBlocker,
                        targetRefs);
                if (blocker != null) {
                    outcome.failed(sourceExt.sourceId(), sourceExt.type(), sourceExt.name(), blocker);
                    LOGGER.warnf("Skipped %s '%s': %s", LogSanitizer.sanitize(sourceExt.type()), LogSanitizer.sanitize(sourceExt.name()),
                            LogSanitizer.sanitize(blocker));
                    continue;
                }
            }
            if (PARSER_EXT.equals(sourceExt.type())) {
                // The source's parser names the source's dictionaries. Written as it
                // is, the target's parser would name ids that exist only on the source
                // — so each one is swapped for its counterpart on the target, at the
                // version this run wrote where it wrote one.
                sourceExt = new ExtensionSourceData(sourceExt.sourceId(), sourceExt.name(), sourceExt.type(),
                        sourceExt.stepType(),
                        NestedReferences.repointBySourceId(sourceExt.contentJson(), onTargetBySourceId));
                // The preview already says UPDATE when a dictionary the parser names is
                // written; this holds the same for a write the preview could not foresee
                // (a conflict retry that moved a version), so the parser never keeps
                // naming the version just superseded.
                if (action == DiffAction.SKIP
                        && NestedReferences.namesAny(extDiff.targetContent(), writtenThisRun.keySet())) {
                    action = DiffAction.UPDATE;
                }
            }
            if (action == DiffAction.SKIP) {
                outcome.skipped++;
                continue;
            }

            try {
                if (action == DiffAction.UPDATE && extDiff.targetId() != null) {
                    WrittenExtension written = updateExtension(sourceExt, extDiff.targetId(), extDiff.targetVersion(),
                            extDiff.targetContent(), outcome);
                    if (written != null) {
                        // Only a resource whose descriptor now names the new version counts
                        // as updated: one the deployment cannot resolve was written, but it
                        // was not delivered, and counting it says the sync did something it
                        // did not.
                        if (bumpDescriptorOrFail(extDiff.targetId(), written.previousVersion(), sourceExt.type(),
                                sourceExt.sourceId(), sourceExt.name(), outcome)) {
                            deliverableKeys.add(extensionKey);
                        }
                        if (!inDocument) {
                            updates.put(extensionKey, written.uri());
                        }
                        writtenThisRun.put(extDiff.targetId(), written.uri());
                        onTargetBySourceId.put(sourceExt.sourceId(), written.uri());
                        LOGGER.infof("Updated %s '%s' (target=%s, v%d→v%d)",
                                LogSanitizer.sanitize(sourceExt.type()), LogSanitizer.sanitize(sourceExt.name()),
                                LogSanitizer.sanitize(extDiff.targetId()), written.previousVersion(),
                                written.previousVersion() + 1);
                    }
                } else if (action == DiffAction.CREATE) {
                    URI created = null;
                    if (inDocument) {
                        // Named by a parser document, which is written after this and
                        // repointed at it — the one referrer a CREATE needs.
                        created = createExtension(sourceExt, "a parser document names it", outcome);
                    } else {
                        WorkflowExtensions.ExtensionRef targetRef = targetRefs.get(extensionKey);
                        if (targetRef != null) {
                            // The target's step names a resource the target no longer has.
                            created = createExtension(sourceExt, "the target's workflow names " + targetRef.extensionUri()
                                    + ", which it does not have", outcome);
                        } else {
                            // A step the source added. The workflow's own row is an UPDATE
                            // whose diff shows the new step — its steps are compared with
                            // the target's references repointed, so the added step is the
                            // difference — and the adoption about to happen writes the
                            // source's steps, which name this. It is placed there, so it is
                            // not an orphan.
                            //
                            // Refusing these made the ordinary way of working — add a step on
                            // staging, promote — impossible without hand-editing production,
                            // and once a sync had removed a step it could never add it back.
                            created = createExtension(sourceExt, "the source workflow adds a step for it", outcome);
                            if (created != null) {
                                createdForAdoption.add(extensionKey);
                            }
                        }
                    }
                    if (created != null) {
                        if (!inDocument) {
                            updates.put(extensionKey, created);
                        }
                        onTargetBySourceId.put(sourceExt.sourceId(), created);
                    }
                }
            } catch (ChangedSincePreviewException e) {
                LOGGER.warn(LogSanitizer.sanitize(e.getMessage()));
                outcome.failed(sourceExt.sourceId(), sourceExt.type(), sourceExt.name(), e.getMessage());
            } catch (Exception e) {
                LOGGER.warnf(e, "Failed to process extension %s '%s'", LogSanitizer.sanitize(sourceExt.type()),
                        LogSanitizer.sanitize(sourceExt.name()));
                outcome.failed(sourceExt.sourceId(), sourceExt.type(), sourceExt.name(), e);
            }
        }

        return updates;
    }

    /**
     * Why a resource this run is to create or update has no place on the target,
     * and is therefore not written; null when it has one. Writes and reports
     * nothing, so the check before an upgrade asks it too.
     */
    private String placementBlocker(String extensionKey, ExtensionSourceData extension, DiffAction action, WorkflowSourceData sourceWf,
                                    Map<String, ResourceDiff> diffMap, Set<String> selectedSourceIds, String adoptionBlocker,
                                    Map<String, WorkflowExtensions.ExtensionRef> targetRefs) {
        if (WorkflowExtensions.isInDocument(extensionKey)) {
            // Only its parser document names this dictionary, and that document is
            // written after it. When the document will not be written this run, a
            // created dictionary is an orphan the next sync creates again, and an
            // updated one is a version nothing loads — so neither is written.
            String ownerBlocker = documentOwnerBlocker(extensionKey, sourceWf, diffMap, selectedSourceIds, adoptionBlocker, targetRefs);
            return ownerBlocker == null
                    ? null
                    : "only its parser document names it, and that document is not written this run: " + ownerBlocker;
        }
        if (action != DiffAction.CREATE) {
            return null;
        }
        WorkflowExtensions.ExtensionRef targetRef = targetRefs.get(extensionKey);
        if (targetRef != null) {
            try {
                return danglingRepairBlocker(extension, targetRef);
            } catch (RuntimeException e) {
                return Outcome.reasonOf(e);
            }
        }
        // Without the adoption nothing would place it: the new URI would have no
        // reference, and an unreferenced copy is created again by every later sync.
        return adoptionBlocker == null
                ? null
                : "the source adds a step for this " + extension.type() + ", but there is no step to put it in: " + adoptionBlocker;
    }

    /**
     * Why the parser document that names an in-document resource will not be
     * written this run, or null when it will. Mirrors the decisions the loop makes
     * for the document itself, taken before either is written.
     */
    private String documentOwnerBlocker(String extensionKey, WorkflowSourceData sourceWf,
                                        Map<String, ResourceDiff> diffMap, Set<String> selectedSourceIds,
                                        String adoptionBlocker, Map<String, WorkflowExtensions.ExtensionRef> targetRefs) {
        int marker = extensionKey.indexOf(WorkflowExtensions.DOCUMENT_MARKER);
        String ownerKey = marker < 0 ? null : extensionKey.substring(0, marker);
        ExtensionSourceData owner = ownerKey == null ? null : sourceWf.extensions().get(ownerKey);
        ResourceDiff ownerDiff = owner == null ? null : diffMap.get(owner.sourceId());
        if (ownerDiff == null) {
            return "the source did not supply the parser document";
        }
        if (!isSelected(selectedSourceIds, owner.sourceId())) {
            return "the parser document was left out of the selection";
        }
        if (ownerDiff.action() == DiffAction.CONFLICT
                && (selectedSourceIds == null || !selectedSourceIds.contains(owner.sourceId()))) {
            return "the parser document was changed on this instance and is left alone";
        }
        if (ownerDiff.action() == DiffAction.CREATE) {
            // A CREATE is written either by repairing the reference the target's step
            // already has, or by the adoption that adds the step — whichever applies
            // has to be able to proceed.
            WorkflowExtensions.ExtensionRef targetRef = targetRefs.get(ownerKey);
            return targetRef != null ? danglingRepairBlocker(owner, targetRef) : adoptionBlocker;
        }
        return null;
    }

    /**
     * The URI of an existing target resource of this extension type, or null for a
     * type with no store registered.
     */
    private URI targetUriOf(String extensionType, String targetId, int targetVersion) {
        ExtensionStoreOps<?> ops;
        try {
            ops = resolveExtensionOps(extensionType);
        } catch (IllegalArgumentException unregistered) {
            // Reported where the resource is processed, as the wiring error it is;
            // this lookup only feeds the parser repointing and must not preempt that.
            return null;
        }
        return URI.create(ops.resourceUri() + targetId + ops.versionQueryParam() + targetVersion);
    }

    /**
     * The target workflow's references keyed as the matcher keys them; empty when
     * the workflow cannot be read, which leaves every CREATE a plain CREATE.
     */
    private Map<String, WorkflowExtensions.ExtensionRef> targetReferences(ResourceDiff wfDiff) {
        Map<String, WorkflowExtensions.ExtensionRef> refs = new HashMap<>();
        if (wfDiff == null || wfDiff.targetId() == null || wfDiff.targetVersion() == null) {
            return refs;
        }
        try {
            for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions
                    .scan(RestWorkflowStore.readUnredacted(workflowStore, wfDiff.targetId(), wfDiff.targetVersion()))) {
                refs.put(ref.key(), ref);
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not read target workflow %s to look for dangling references: %s",
                    LogSanitizer.sanitize(wfDiff.targetId()), LogSanitizer.sanitize(e.getMessage()));
        }
        return refs;
    }

    /**
     * Why a resource the target's step names cannot be recreated from the source,
     * or null when the store confirms it is gone and it can. Answered without
     * writing anything, so a dictionary that only this resource would name can be
     * decided on before either is written.
     * <p>
     * The matcher reports such a resource as CREATE, because it could not read the
     * target's copy. The common way to get here is a parser document: archives
     * written before parser documents travelled kept the source's parser id in the
     * step, so every agent promoted that way names a parser its own instance never
     * had.
     * <p>
     * Only a resource the store <em>confirms</em> is missing is recreated. A read
     * that failed for any other reason — access, a timeout — would otherwise swap a
     * live resource for a copy and orphan the original.
     */
    private String danglingRepairBlocker(ExtensionSourceData source, WorkflowExtensions.ExtensionRef targetRef) {
        String couldNotCompare = "the target's " + source.type() + " at " + targetRef.extensionUri()
                + " could not be read, so it was neither compared nor replaced — sync again";
        if (!targetRef.fileExtension().equals(source.type())) {
            return couldNotCompare;
        }
        ExtensionStoreOps<Object> ops = resolveExtensionOps(source.type());
        IResourceStore<Object> store = getStore(ops.storeClass());
        try {
            store.read(targetRef.resourceId().getId(), targetRef.resourceId().getVersion());
            // It is there after all: the preview's read of it failed for some other
            // reason, and nothing it said about this resource can be trusted.
            return couldNotCompare;
        } catch (IResourceStore.ResourceNotFoundException missing) {
            return null;
        } catch (Exception e) {
            LOGGER.debugf("Could not confirm whether %s is missing: %s",
                    LogSanitizer.sanitize(String.valueOf(targetRef.extensionUri())), LogSanitizer.sanitize(e.getMessage()));
            return couldNotCompare;
        }
    }

    /**
     * Creates a resource from the source's content, with its descriptor, and counts
     * it; null, with the failure recorded, when that fails.
     *
     * @param why
     *            what will reference it, for the log
     */
    private URI createExtension(ExtensionSourceData source, String why, Outcome outcome) {
        // Set while there is a decoded document that the store has not taken.
        Object unwritten = null;
        try {
            ExtensionStoreOps<Object> ops = resolveExtensionOps(source.type());
            IResourceStore<Object> store = getStore(ops.storeClass());
            // Decoded first, then checked: the object checked is the object stored. The
            // raw JSON was checked before — and a JSON escape for the dollar sign in
            // front of {caller:token} hid the reference from that text scan, which
            // deserialization then turned
            // into a live one.
            Object content = jsonSerialization.deserialize(source.contentJson(), ops.configClass());
            unwritten = content;
            // Inside the per-resource try on purpose: an upgrade is not transactional
            // and reports each resource's outcome, so a refusal is recorded as that
            // resource failing (nothing is written), exactly as the same refusal from
            // the REST store does on the update path. Throwing here would abort the run
            // with earlier resources already written and no rollback.
            List<String> leftOut = dropUnusableReferences(content, null);
            requireMayCreate(content, source.type());
            if (content instanceof ParserConfiguration parser) {
                // RestParserStore's create check, recorded like the one above: a
                // dictionary the source did not serve keeps the source's reference,
                // which may name a dictionary here the caller cannot read.
                WorkflowReferenceAccess.requireAccessToParserReferences(resourceAccessGuard, parser);
            }
            if (content instanceof RagConfiguration rag) {
                // A created knowledge base is a new one, addressed by its own id — the
                // rule the REST create and the import apply. Without it a source config
                // could keep the legacy "name" layout and name another knowledge base's
                // collection, whose search then runs without an isolation filter.
                applyStorageRulesToNewRag(rag);
                ownerGuard.adopt(rag);
                // The ceiling the import and the update path apply: stored unchanged, a
                // source from before it would keep a value its next save refuses.
                RestImportService.clampImportedPageCaps(rag);
                RestRagStore.replaceUnusableSourceIds(rag);
                if (sourceConnectionAccess != null) {
                    // A source naming a connection the caller may not use would copy that
                    // account's files on its schedule. Recorded as this resource failing,
                    // like the checks above.
                    sourceConnectionAccess.requireMayUseAll(rag);
                }
            }
            // The REST stores refuse a document carrying the read-redaction marker; this
            // direct create must too, for the types whose reads produce it. A sync
            // source read through a non-admin peer credential carries it, and storing
            // it would replace a credential with the marker. Recorded as this resource
            // failing, like the check above.
            RedactionMarkerGuard.requireNoneIfRedactedType(content);
            // The REST stores refuse a vault reference outside a model's credential
            // parameters; this direct create must too. Recorded as this resource failing.
            if (vaultReferencePlacementGuard != null) {
                vaultReferencePlacementGuard.requireNone(content);
            }
            // Copied from the sync source, where it exists already: a ruleset among
            // them keeps a retired condition config, with a WARN, as on deploy, and the
            // save-time LLM config checks and the graph and timesOccurred checks of a save
            // only warn.
            IResourceId created = ExistingRuleSetWrite.call(() -> LenientConfigWrite.call(() -> store.create(content)));
            unwritten = null;
            outcome.addFindings(leftOut);
            URI createdUri = URI.create(ops.resourceUri() + created.getId() + ops.versionQueryParam() + created.getVersion());
            recordWritten(outcome, content, createdUri.toString());
            DocumentDescriptor descriptor = createDocumentDescriptor(createdUri);
            descriptor.setName(source.name());
            descriptor.setSyncedVersion(created.getVersion());
            documentDescriptorStore.createDescriptor(created.getId(), created.getVersion(),
                    resourceAccessGuard.stampNewDescriptor(descriptor), ChangeKind.IMPORT);
            outcome.created++;
            LOGGER.infof("Created %s '%s': %s", LogSanitizer.sanitize(source.type()),
                    LogSanitizer.sanitize(source.name()), LogSanitizer.sanitize(why));
            return createdUri;
        } catch (Exception e) {
            LOGGER.warnf(e, "Failed to create %s '%s'", LogSanitizer.sanitize(source.type()),
                    LogSanitizer.sanitize(source.name()));
            outcome.failed(source.sourceId(), source.type(), source.name(), withValidatorFindings(Outcome.reasonOf(e), unwritten));
            return null;
        }
    }

    /**
     * The workflow's extensions with parser documents moved to the end, in their
     * order otherwise. A parser document is repointed at the dictionaries this run
     * writes, so it has to be written after them.
     */
    private static List<Map.Entry<String, ExtensionSourceData>> parsersLast(Map<String, ExtensionSourceData> extensions) {
        List<Map.Entry<String, ExtensionSourceData>> ordered = new ArrayList<>(extensions.size());
        List<Map.Entry<String, ExtensionSourceData>> parsers = new ArrayList<>();
        for (Map.Entry<String, ExtensionSourceData> entry : extensions.entrySet()) {
            (PARSER_EXT.equals(entry.getValue().type()) ? parsers : ordered).add(entry);
        }
        ordered.addAll(parsers);
        return ordered;
    }

    // ==================== Extension Store Registry ====================

    /**
     * Maps an extension's file-extension label ({@code behavior},
     * {@code langchain}, …) to its configuration class and store operations. This
     * is the only place in the upgrade path that knows about concrete stores; the
     * matching side derives everything else from {@link WorkflowExtensions}.
     */
    @SuppressWarnings("unchecked")
    private <T> ExtensionStoreOps<T> resolveExtensionOps(String extensionType) {
        return (ExtensionStoreOps<T>) switch (extensionType) {
            case "parser" -> new ExtensionStoreOps<>(
                    ParserConfiguration.class,
                    IParserStore.class,
                    (id, version, config) -> getStore(IRestParserStore.class).updateParser(id, version, config),
                    IRestParserStore.resourceURI,
                    IRestParserStore.versionQueryParam);
            case "regulardictionary" -> new ExtensionStoreOps<>(
                    DictionaryConfiguration.class,
                    IDictionaryStore.class,
                    (id, version, config) -> getStore(IRestDictionaryStore.class).updateRegularDictionary(id, version, config),
                    IRestDictionaryStore.resourceURI,
                    IRestDictionaryStore.versionQueryParam);
            case "behavior" -> new ExtensionStoreOps<>(
                    RuleSetConfiguration.class,
                    IRuleSetStore.class,
                    // A synced ruleset exists on the source already: a retired condition
                    // config is accepted with a WARN, as on deploy, and the graph checks
                    // of a save only warn.
                    (id, version, config) -> ExistingRuleSetWrite.call(() -> LenientConfigWrite
                            .call(() -> getStore(IRestRuleSetStore.class).updateRuleSet(id, version, config))),
                    IRestRuleSetStore.resourceURI,
                    IRestRuleSetStore.versionQueryParam);
            case "httpcalls" -> new ExtensionStoreOps<>(
                    ApiCallsConfiguration.class,
                    IApiCallsStore.class,
                    (id, version, config) -> getStore(IRestApiCallsStore.class).updateApiCalls(id, version, config),
                    IRestApiCallsStore.resourceURI,
                    IRestApiCallsStore.versionQueryParam);
            case "langchain" -> new ExtensionStoreOps<>(
                    LlmConfiguration.class,
                    ILlmStore.class,
                    (id, version, config) -> LenientConfigWrite.call(() -> getStore(IRestLlmStore.class).updateLlm(id, version, config)),
                    IRestLlmStore.resourceURI,
                    IRestLlmStore.versionQueryParam);
            case "property" -> new ExtensionStoreOps<>(
                    PropertySetterConfiguration.class,
                    IPropertySetterStore.class,
                    (id, version, config) -> getStore(IRestPropertySetterStore.class).updatePropertySetter(id, version, config),
                    IRestPropertySetterStore.resourceURI,
                    IRestPropertySetterStore.versionQueryParam);
            case "output" -> new ExtensionStoreOps<>(
                    OutputConfigurationSet.class,
                    IOutputStore.class,
                    (id, version, config) -> LenientConfigWrite.call(() -> getStore(IRestOutputStore.class).updateOutputSet(id, version, config)),
                    IRestOutputStore.resourceURI,
                    IRestOutputStore.versionQueryParam);
            case "mcpcalls" -> new ExtensionStoreOps<>(
                    McpCallsConfiguration.class,
                    IMcpCallsStore.class,
                    (id, version, config) -> getStore(IRestMcpCallsStore.class).updateMcpCalls(id, version, config),
                    IRestMcpCallsStore.resourceURI,
                    IRestMcpCallsStore.versionQueryParam);
            case "rag" -> new ExtensionStoreOps<>(
                    RagConfiguration.class,
                    IRagStore.class,
                    // Clamped first, as the import's merge does: an archive from before
                    // the maxBytesPerPage ceiling would otherwise fail the REST validation.
                    // Whose the target is does not come from the source instance.
                    (id, version, config) -> {
                        config.setOwner(null);
                        IRestRagStore ragStore = getStore(IRestRagStore.class);
                        if (ragStore instanceof RestRagStore local) {
                            local.keepPersonalSettings(id, version, config);
                        }
                        return RestImportService.updateRagClamped(ragStore, id, version, config);
                    },
                    IRestRagStore.resourceURI,
                    IRestRagStore.versionQueryParam);
            // Loud, not silent: a type registered in WorkflowExtensions but missing
            // here used to return null, which every caller turned into "the store
            // did not accept it" — a wrong diagnosis for a wiring mistake.
            default -> throw new IllegalArgumentException(
                    "No store operations are registered for extension type '" + extensionType + "'.");
        };
    }

    /** Applies the source content to an existing resource in its own store. */
    @FunctionalInterface
    private interface ExtensionUpdate<T> {
        Response apply(String targetId, Integer targetVersion, T config);
    }

    /**
     * Holds the configuration class, its stores and the URI pattern for a single
     * extension type. {@code storeClass} is the in-process store, used to confirm a
     * resource is gone and to recreate it — see {@link #danglingRepairBlocker}.
     * <p>
     * The update call is a typed lambda so that dispatch happens here, in the one
     * table, instead of a second switch on the config class's <em>simple name</em>
     * — a string comparison that a class rename would have broken with no compile
     * error.
     */
    private record ExtensionStoreOps<T>(
            Class<T> configClass,
            Class<? extends IResourceStore<T>> storeClass,
            ExtensionUpdate<T> update,
            String resourceUri,
            String versionQueryParam) {
    }

    // ==================== Extension Update/Create (Unified) ====================

    /**
     * Updates a target extension resource with content from the source. Dispatches
     * to the correct store via {@link #resolveExtensionOps}.
     *
     * @param targetContentJson
     *            the target's current config as JSON, used to put back values the
     *            export scrubbed — may be null when the target could not be read
     * @throws IllegalArgumentException
     *             if no store is registered for the source's extension type. That
     *             is a wiring mistake, not a store rejection, and is deliberately
     *             not caught here: swallowing it reported "the store did not accept
     *             the update" to the operator, which sends them to look at the
     *             wrong thing entirely.
     */
    private WrittenExtension updateExtension(ExtensionSourceData source, String targetId, Integer targetVersion,
                                             String targetContentJson, Outcome outcome) {
        ExtensionStoreOps<?> ops = resolveExtensionOps(source.type());
        Object content = null;
        try {
            String contentJson = restoreRedactedSecrets(source, source.contentJson(), targetContentJson);
            content = jsonSerialization.deserialize(contentJson, ops.configClass());
            List<String> leftOut = content instanceof LlmConfiguration
                    ? dropUnusableReferences(content,
                            targetContentJson == null ? null : jsonSerialization.deserialize(targetContentJson, ops.configClass()))
                    : List.of();
            if (!leftOut.isEmpty()) {
                contentJson = jsonSerialization.serialize(content);
            }
            Integer version = targetVersion;
            Response resp;
            try {
                resp = dispatchUpdate(ops, contentJson, targetId, version);
            } catch (WebApplicationException conflict) {
                Integer current = currentVersionFrom(conflict);
                if (current == null || current.equals(version)) {
                    throw conflict;
                }
                boolean ownWrite = current.equals(outcome.versionsWritten.get(targetId));
                if (!ownWrite) {
                    // Not this run's own write, so the store holds a version nobody here
                    // accounts for. It may be somebody's edit made after the preview was
                    // built (its descriptor moves only after the content commits, so no
                    // read can tell an edit in flight from a lost descriptor bump), and
                    // writing over it would discard that edit without the CONFLICT the
                    // preview reports for every other local change. Fail safe: report it.
                    throw new ChangedSincePreviewException(source.type() + " '" + source.name() + "' was changed on this instance"
                            + " (now v" + current + ", previewed at v" + version + ") while the sync ran; it was not"
                            + " overwritten — preview and sync again");
                }
                // The newer version is this run's own earlier write of the same target
                // (two rows naming one resource): writing against it is the correct next
                // step, not an overwrite.
                LOGGER.infof("%s '%s' is at v%d, not v%d — retrying the update against the version the store reports",
                        LogSanitizer.sanitize(source.type()), LogSanitizer.sanitize(source.name()), current, version);
                version = current;
                resp = dispatchUpdate(ops, contentJson, targetId, version);
            }
            if (resp == null || resp.getStatus() != 200) {
                outcome.failed(source.sourceId(), source.type(), source.name(),
                        withValidatorFindings("the store did not accept the update", content));
                return null;
            }
            outcome.addFindings(leftOut);
            recordWritten(outcome, content, documentIdentity(source.name(), targetId));
            outcome.versionsWritten.put(targetId, version + 1);
            return new WrittenExtension(
                    URI.create(ops.resourceUri() + targetId + ops.versionQueryParam() + (version + 1)), version);
        } catch (ChangedSincePreviewException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.warnf(e, "Failed to update %s '%s' (target=%s)", LogSanitizer.sanitize(source.type()), LogSanitizer.sanitize(source.name()),
                    LogSanitizer.sanitize(targetId));
            // A refusal says what the caller may not do, and is written for them.
            boolean refused = e instanceof ForbiddenException || e instanceof WebApplicationException answered
                    && answered.getResponse().getStatus() == Response.Status.FORBIDDEN.getStatusCode();
            outcome.failed(source.sourceId(), source.type(), source.name(),
                    withValidatorFindings("the store did not accept the update" + (refused ? ": " + e.getMessage() : ""), content));
            return null;
        }
    }

    /**
     * A target resource changed on this instance between the preview this run built
     * and its write. Reported as that resource's failure, with a reason the
     * operator can act on.
     */
    private static final class ChangedSincePreviewException extends RuntimeException {
        ChangedSincePreviewException(String message) {
            super(message);
        }
    }

    /**
     * An extension this run wrote: its new URI, and the version it was written
     * against.
     * <p>
     * The two can differ from what the preview said — see the conflict retry in
     * {@link #updateExtension} — and the descriptor has to be moved from the
     * version that was actually written, not the one that was planned.
     */
    private record WrittenExtension(URI uri, int previousVersion) {
    }

    /**
     * The version a 409 names as current, or null when this is not that answer.
     * <p>
     * {@code RestVersionInfo.update} refuses a write against a version the resource
     * has moved past, and {@link RestUtilities#createConflictException} puts the
     * resource's real current URI in the body. That is the only authority on the
     * live version that this path can reach — the descriptor, which is what it
     * normally asks, is precisely what may be stale.
     */
    private static Integer currentVersionFrom(WebApplicationException conflict) {
        Response response = conflict.getResponse();
        if (response == null || response.getStatus() != Response.Status.CONFLICT.getStatusCode()) {
            return null;
        }
        Object entity = response.getEntity();
        if (entity == null) {
            return null;
        }
        IResourceId current = RestUtilities.extractResourceId(URI.create(entity.toString()));
        return current == null ? null : current.getVersion();
    }

    /**
     * Puts the target's own value back wherever the source content carries a
     * scrubbed secret.
     * <p>
     * Everything in an export ZIP has been through the secret scrubber, which
     * replaces live credentials with a placeholder. Writing that straight into the
     * target replaced a production agent's working API keys with placeholders — an
     * upgrade from an export silently broke the agent it was meant to update. A
     * placeholder with no counterpart in the target is left alone and reported,
     * because there is nothing to preserve and the operator has to supply the
     * value.
     * <p>
     * The merge itself lives in {@link ScrubbedSecrets} so that
     * {@link StructuralMatcher} decides its {@link DiffAction} on exactly the
     * content this method is about to write.
     *
     * @return the source JSON, with scrubbed leaves replaced by the target's values
     */
    private String restoreRedactedSecrets(ExtensionSourceData source, String sourceJson, String targetJson) {
        if (!ScrubbedSecrets.carriesTargetBoundValue(sourceJson)) {
            return sourceJson;
        }
        if (targetJson == null) {
            LOGGER.warnf("%s '%s' carries scrubbed secrets and the target's current config could not be read —"
                    + " the placeholders will be written as-is and must be replaced by hand",
                    LogSanitizer.sanitize(source.type()), LogSanitizer.sanitize(source.name()));
            return sourceJson;
        }
        try {
            String mergedJson = ScrubbedSecrets.restore(sourceJson, targetJson, jsonSerialization);
            if (ScrubbedSecrets.carriesPlaceholder(mergedJson)) {
                LOGGER.warnf("%s '%s' still carries scrubbed secrets the target has no value for —"
                        + " they must be replaced by hand",
                        LogSanitizer.sanitize(source.type()), LogSanitizer.sanitize(source.name()));
            }
            return mergedJson != null ? mergedJson : sourceJson;
        } catch (Exception e) {
            LOGGER.warnf(e, "Could not restore scrubbed secrets for %s '%s' — writing the source content as-is",
                    LogSanitizer.sanitize(source.type()), LogSanitizer.sanitize(source.name()));
            return sourceJson;
        }
    }

    /**
     * Deserializes JSON and calls the store's update method through the typed
     * lambda held by {@link #resolveExtensionOps}.
     */
    private <T> Response dispatchUpdate(ExtensionStoreOps<T> ops, String json,
                                        String targetId, Integer targetVersion)
            throws Exception {
        T config = jsonSerialization.deserialize(json, ops.configClass());
        return ops.update().apply(targetId, targetVersion, config);
    }

    // ==================== Workflow Updates ====================

    /**
     * Creates a workflow the source agent has and the target does not — its
     * resources first, then the workflow itself naming them by their ids on this
     * instance.
     * <p>
     * It used to store the source's workflow document as it was. Every step then
     * named a resource id that exists only on the source, none of those resources
     * were created, and the sync answered 201: the agent version it wrote could not
     * be deployed ("Resource not found"), and no later sync could repair it.
     * <p>
     * All or nothing on the selection: a workflow whose steps name a resource the
     * operator left out has nothing to point that step at, so it is refused before
     * anything is written rather than created half-wired.
     */
    /**
     * The authoring policies a created extension must pass, on its decoded content:
     * no {@code ${caller:token}} an editor may not write, and no LLM provider
     * setting only an administrator may author. A created resource has no stored
     * version to carry a setting over from.
     */
    private void requireMayCreate(Object content, String type) {
        if (callerTokenAuthorPolicy != null) {
            callerTokenAuthorPolicy.requireMayAuthor(content, type);
        }
        if (llmProviderAuthorPolicy != null) {
            llmProviderAuthorPolicy.requireMayAuthor(content, null, type);
        }
        if (referenceAccess != null && content instanceof LlmConfiguration llm) {
            // Without the references it cannot have here; createExtension reports them.
            referenceAccess.dropUnusable(llm, null);
            referenceAccess.requireMayReference(llm, null, true);
        }
        if (content instanceof RagConfiguration rag && sourceConnectionAccess != null) {
            // Also here, not only at the final create: the workflow preflight runs this
            // before anything is written, and a refusal at the create boundary alone
            // left the workflow's earlier extensions created and unattached on every retry.
            sourceConnectionAccess.requireMayUseAll(rag);
        }
    }

    /**
     * Takes the configurations an LLM configuration names by id but cannot have on
     * this instance out of it; see
     * {@link ConfigurationReferenceAccess#dropUnusable}.
     */
    private List<String> dropUnusableReferences(Object content, Object target) {
        return referenceAccess != null && content instanceof LlmConfiguration llm
                ? referenceAccess.dropUnusable(llm, target instanceof LlmConfiguration before ? before : null)
                : List.of();
    }

    private URI createNewWorkflow(WorkflowSourceData sourceWf, Set<String> selectedSourceIds, Outcome outcome) {
        for (ExtensionSourceData extension : sourceWf.extensions().values()) {
            if (!isSelected(selectedSourceIds, extension.sourceId())) {
                outcome.failed(sourceWf.sourceId(), "workflow", sourceWf.name(),
                        "it was not created: its " + extension.type() + " '" + extension.name()
                                + "' was left out of the selection, and a new workflow needs every resource its steps name");
                return null;
            }
        }

        // The REST create's reference check, which the direct create below bypasses -
        // run before anything is written, so a refusal leaves no orphans. The
        // references WorkflowExtensions recognises are about to be repointed at
        // resources this run creates; any other one (a legacy authority the engine
        // still resolves, a padded uri, say) would reach the store as written, naming
        // a configuration the caller may not be able to read.
        //
        // Exempting by "<host>|<id>" key would excuse an unrecognised reference that
        // shares a key with a recognised one, so the check runs on a copy in which each
        // recognised reference has already been replaced by a stand-in for the
        // resource this run will create: whatever still names an original id is then
        // checked, and only the stand-ins are exempt.
        try {
            WorkflowConfiguration preview = jsonSerialization.deserialize(
                    jsonSerialization.serialize(sourceWf.config()), WorkflowConfiguration.class);
            // Checked again on what is stored; here so that a refusal leaves no orphans.
            RedactionMarkerGuard.requireNone(preview);
            Set<String> repointed = new HashSet<>();
            int standIn = 0;
            for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(preview)) {
                URI created = URI.create("eddi://" + ref.extensionUri().getHost() + "/created/" + "created-by-this-run-" + standIn++
                        + "?version=1");
                repointed.add(WorkflowReferenceAccess.keyOf(created));
                ref.repointTo(created);
            }
            WorkflowReferenceAccess.requireAccessToReferences(resourceAccessGuard, preview, repointed);
            ownerGuard.requireMayBind(preview, repointed);
            // The workflow's own inline settings as well: a parser step can name a
            // restricted embedding provider in its semanticFallback.
            requireMayCreate(preview, "workflow");
            // Every extension's authoring policies and hidden credentials too, before the
            // first is created: a refusal of the third (a restricted LLM config, say) once
            // the first two were written left those two behind, unreferenced, on every
            // retry. The checks run again in createExtension on what is actually stored.
            // In the order they are created, so that a parser's reference to a dictionary
            // created before it is a stand-in here, as in the workflow above.
            Map<String, URI> standIns = new HashMap<>();
            for (ExtensionSourceData extension : parsersLast(sourceWf.extensions()).stream().map(Map.Entry::getValue).toList()) {
                ExtensionStoreOps<Object> ops = resolveExtensionOps(extension.type());
                String json = PARSER_EXT.equals(extension.type())
                        ? NestedReferences.repointBySourceId(extension.contentJson(), standIns)
                        : extension.contentJson();
                Object content = jsonSerialization.deserialize(json, ops.configClass());
                requireMayCreate(content, extension.type());
                RedactionMarkerGuard.requireNoneIfRedactedType(content);
                if (content instanceof ParserConfiguration parser) {
                    WorkflowReferenceAccess.requireAccessToParserReferences(resourceAccessGuard, parser, repointed);
                }
                URI created = URI.create(ops.resourceUri() + "created-by-this-run-" + standIn++ + ops.versionQueryParam() + 1);
                repointed.add(WorkflowReferenceAccess.keyOf(created));
                standIns.put(extension.sourceId(), created);
            }
        } catch (Exception e) {
            outcome.failed(sourceWf.sourceId(), "workflow", sourceWf.name(), e);
            return null;
        }

        Map<String, URI> createdByKey = new HashMap<>();
        Map<String, URI> createdBySourceId = new HashMap<>();
        for (Map.Entry<String, ExtensionSourceData> entry : parsersLast(sourceWf.extensions())) {
            ExtensionSourceData extension = entry.getValue();
            if (PARSER_EXT.equals(extension.type())) {
                // Its dictionaries were created just before it; it has to name those.
                extension = new ExtensionSourceData(extension.sourceId(), extension.name(), extension.type(),
                        extension.stepType(), NestedReferences.repointBySourceId(extension.contentJson(), createdBySourceId));
            }
            URI created = createExtension(extension, "the new workflow '" + sourceWf.name() + "' names it", outcome);
            if (created == null) {
                outcome.failed(sourceWf.sourceId(), "workflow", sourceWf.name(),
                        "it was not created, because a resource one of its steps names could not be");
                return null;
            }
            createdBySourceId.put(extension.sourceId(), created);
            if (!WorkflowExtensions.isInDocument(entry.getKey())) {
                createdByKey.put(entry.getKey(), created);
            }
        }

        WorkflowConfiguration unwritten = null;
        try {
            WorkflowConfiguration config = jsonSerialization.deserialize(
                    jsonSerialization.serialize(sourceWf.config()), WorkflowConfiguration.class);
            unwritten = config;
            for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(config)) {
                URI created = createdByKey.get(ref.key());
                if (created == null) {
                    // The source named it but could not serve it, so there is nothing
                    // here to point the step at.
                    outcome.failed(sourceWf.sourceId(), "workflow", sourceWf.name(),
                            "it was not created: its step at '" + ref.key() + "' names " + ref.extensionUri()
                                    + ", which the source did not supply");
                    return null;
                }
                ref.repointTo(created);
            }

            // This create bypasses the REST store, so it repeats its refusal of a
            // document carrying the read-redaction marker (a sync source read through a
            // peer credential that is not an administrator's).
            RedactionMarkerGuard.requireNone(config);
            IWorkflowStore store = CDI.current().select(IWorkflowStore.class).get();
            IResourceId resourceId = store.create(config);
            unwritten = null;
            URI createdUri = RestUtilities.createURI(IRestWorkflowStore.resourceURI, resourceId.getId(),
                    IRestWorkflowStore.versionQueryParam, resourceId.getVersion());
            recordWritten(outcome, config, createdUri.toString());

            // Create the DocumentDescriptor that the DocumentDescriptorFilter would
            // normally create on a 201 response — ownership stamp included.
            DocumentDescriptor descriptor = createDocumentDescriptor(createdUri);
            descriptor.setName(sourceWf.name());
            descriptor.setSyncedVersion(resourceId.getVersion());
            documentDescriptorStore.createDescriptor(resourceId.getId(), resourceId.getVersion(),
                    resourceAccessGuard.stampNewDescriptor(descriptor), ChangeKind.IMPORT);

            return createdUri;
        } catch (Exception e) {
            LOGGER.warnf(e, "Failed to create workflow '%s'", LogSanitizer.sanitize(sourceWf.name()));
            outcome.failed(sourceWf.sourceId(), "workflow", sourceWf.name(), withValidatorFindings(Outcome.reasonOf(e), unwritten));
            return null;
        }
    }

    /**
     * Writes the target workflow: its own document when the source workflow changed
     * and can be adopted, plus the extension URIs of everything this run
     * re-versioned.
     * <p>
     * The new URI is written into the step's {@code config} map — the one the
     * engine reads. Writing it into {@code extensions} left the deployed pipeline
     * loading the OLD extension version while the agent version was bumped, and
     * left a stray {@code extensions.uri} that reference scans do not count, so the
     * resource it named looked orphaned.
     * <p>
     * Any key this method cannot place is reported as a failure rather than
     * dropped. A written resource whose URI nothing consumes is an orphan the
     * operator is never told about, and the run would still answer success.
     *
     * @param adoptSourceConfig
     *            whether the preview said the workflow document itself changed, so
     *            the source's steps replace the target's. Honoured only when the
     *            two workflows wire up the same extensions — see
     *            {@link #adoptableSourceConfig}
     * @param placedKeys
     *            filled with the {@code extensionUpdates} keys the written workflow
     *            references; meaningful only when a URI is returned
     * @return the workflow's new version URI, or null when nothing was written
     */
    private URI updateMatchedWorkflow(WorkflowSourceData sourceWf, ResourceDiff wfDiff,
                                      Map<String, URI> extensionUpdates,
                                      boolean adoptSourceConfig, Set<String> createdForAdoption,
                                      Set<String> placedKeys, Outcome outcome) {
        String workflowId = wfDiff.targetId();
        Integer workflowVersion = wfDiff.targetVersion();
        // Set while there is a workflow document that the store has not taken.
        WorkflowConfiguration unwritten = null;
        try {
            // Unredacted, because it is written back.
            WorkflowConfiguration targetConfig = RestWorkflowStore.readUnredacted(workflowStore, workflowId, workflowVersion);

            // What the target has a reference for: a source step naming anything else
            // would keep a resource id that exists only on the source instance.
            Map<String, URI> targetRefs = new LinkedHashMap<>();
            for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(targetConfig)) {
                targetRefs.put(ref.key(), ref.extensionUri());
            }

            String refusedAdoption = null;
            WorkflowConfiguration configToWrite = targetConfig;
            if (adoptSourceConfig && targetConfig == null) {
                LOGGER.warnf("Workflow %s changed in the source but its current version could not be read —"
                        + " its steps are left as they are", LogSanitizer.sanitize(workflowId));
            } else if (adoptSourceConfig && hasSteps(sourceWf.config())) {
                refusedAdoption = adoptableSourceConfig(sourceWf.config(), targetRefs, createdForAdoption);
                if (refusedAdoption == null) {
                    configToWrite = WorkflowOnTarget.of(sourceWf.config(), targetConfig);
                }
            }

            boolean changed = configToWrite != null && configToWrite != targetConfig;
            Set<String> unconsumed = new LinkedHashSet<>(extensionUpdates.keySet());
            for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(configToWrite)) {
                URI newExtUri = extensionUpdates.get(ref.key());
                if (newExtUri != null) {
                    unconsumed.remove(ref.key());
                    placedKeys.add(ref.key());
                }
                if (newExtUri != null && !newExtUri.equals(ref.extensionUri())) {
                    ref.repointTo(newExtUri);
                    changed = true;
                }
            }

            for (String key : unconsumed) {
                outcome.failed(workflowId, "workflow", null,
                        "the target workflow has no reference at '" + key + "' for "
                                + extensionUpdates.get(key) + ", so the updated resource is not deployed");
            }
            if (refusedAdoption != null) {
                outcome.failed(workflowId, "workflow", sourceWf.name(), refusedAdoption);
            }

            // Adopting a config that repoints to exactly what the target already has
            // is the cross-instance no-op: same steps, different resource ids. Writing
            // it would burn a workflow and an agent version to change nothing. A source
            // that brings a plaintext credential is a change, as in the preview.
            if (changed && configToWrite != targetConfig && sameSteps(configToWrite, targetConfig)
                    && !PreviewRedaction.hidesPartOf(WORKFLOW_EXT, sourceWf.config())) {
                changed = false;
            }

            if (changed && refusedAdoption != null) {
                // The source's steps were to replace this document, so the check before the
                // upgrade did not look at it. The store refuses it with a marker in it.
                List<String> fields = ConfigSecretRedactor.markerPaths(configToWrite);
                if (!fields.isEmpty()) {
                    outcome.failed(workflowId, "workflow", sourceWf.name(), "the workflow itself was not changed and still uses the earlier "
                            + "versions of its resources, because the workflow on this instance has a hidden credential at "
                            + String.join(", ", fields) + ". These resources were already written, and nothing uses them yet: "
                            + extensionUpdates.values().stream().map(URI::toString).collect(Collectors.joining(", "))
                            + ". Open the workflow here, replace the credential with a ${vault:…} reference or ask an administrator to do it, "
                            + "and run the upgrade again");
                    return null;
                }
            }
            if (changed) {
                unwritten = configToWrite;
                Response resp = workflowStore.updateWorkflow(workflowId, workflowVersion, configToWrite);
                if (resp != null && resp.getStatus() == 200) {
                    unwritten = null;
                    recordWritten(outcome, configToWrite, documentIdentity(sourceWf.name(), workflowId));
                    // A workflow is the one resource a deployment resolves through its
                    // DESCRIPTOR (WorkflowStoreService.getWorkflowDocumentDescriptor), so
                    // pointing the agent at a version whose descriptor did not move
                    // would trade a deployable agent for an undeployable one. The write
                    // stands and is reported; the agent keeps its last resolvable
                    // reference until a later sync repairs the descriptor.
                    if (!bumpDescriptorOrFail(workflowId, workflowVersion, "workflow",
                            sourceWf.sourceId(), sourceWf.name(), outcome)) {
                        return null;
                    }
                    return URI.create(IRestWorkflowStore.resourceURI + workflowId
                            + IRestWorkflowStore.versionQueryParam + (workflowVersion + 1));
                }
                outcome.failed(workflowId, "workflow", null,
                        withValidatorFindings("the workflow store did not accept the updated workflow", unwritten));
            }

            return null;
        } catch (Exception e) {
            LOGGER.warnf(e, "Failed to update workflow %s", LogSanitizer.sanitize(workflowId));
            outcome.failed(workflowId, "workflow", null, withValidatorFindings(Outcome.reasonOf(e), unwritten));
            return null;
        }
    }

    /**
     * Whether the source workflow's steps may replace the target's, or the reason
     * they may not.
     * <p>
     * Only when both sides wire up the same extensions. A source step referencing
     * something the target workflow does not have would be written pointing at a
     * resource id from the other instance — a pipeline step loading a config that
     * is not in this database. That is the same refusal
     * {@link #processWorkflowExtensions} makes for a CREATE extension, applied to
     * the step that would reference it.
     *
     * @return null when the source config can be adopted, otherwise the reason for
     *         the operator
     */
    private String adoptableSourceConfig(WorkflowConfiguration sourceConfig, Map<String, URI> targetRefs,
                                         Set<String> createdForAdoption) {
        for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(sourceConfig)) {
            // A reference whose resource this run created for the adoption to place
            // is placed like any other.
            if (!targetRefs.containsKey(ref.key()) && !createdForAdoption.contains(ref.key())) {
                return "the source workflow's steps were not applied: it references a " + ref.fileExtension()
                        + " at '" + ref.key() + "' that the target workflow does not have"
                        + " — add the step to the target workflow, or import the source workflow as a new one";
            }
        }
        return null;
    }

    /**
     * Why the source workflow's steps cannot replace the target's in this run, or
     * null when they can. Mirrors what {@link #adoptableSourceConfig} will check
     * after the extensions are written, but answered before anything is created,
     * from what the run is about to do: every step the source has either names a
     * resource the target already has at that place, or one this run will create
     * because it was served by the source and selected.
     */
    private String adoptionBlocker(WorkflowSourceData sourceWf, Map<String, WorkflowExtensions.ExtensionRef> targetRefs,
                                   Map<String, ResourceDiff> diffMap, Set<String> selectedSourceIds) {
        if (!hasSteps(sourceWf.config())) {
            return "the source workflow has no steps";
        }
        for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(sourceWf.config())) {
            if (targetRefs.containsKey(ref.key())) {
                continue;
            }
            ExtensionSourceData added = sourceWf.extensions().get(ref.key());
            if (added == null || diffMap.get(added.sourceId()) == null) {
                return "its step at '" + ref.key() + "' names a " + ref.fileExtension()
                        + " the source instance did not supply";
            }
            if (!isSelected(selectedSourceIds, added.sourceId())) {
                return "its new " + added.type() + " '" + added.name() + "' was left out of the selection";
            }
        }
        // Every added resource's authoring policies too, before the first is created,
        // as createNewWorkflow does: a refusal of the second addition (a restricted LLM
        // config, say) once the first was created refused the adoption and left the
        // first behind, unreferenced, on every retry. createExtension checks again on
        // what it stores.
        for (WorkflowExtensions.ExtensionRef ref : WorkflowExtensions.scan(sourceWf.config())) {
            if (targetRefs.containsKey(ref.key())) {
                continue;
            }
            ExtensionSourceData added = sourceWf.extensions().get(ref.key());
            ResourceDiff addedDiff = diffMap.get(added.sourceId());
            if (addedDiff.action() != DiffAction.CREATE) {
                continue;
            }
            try {
                ExtensionStoreOps<Object> ops = resolveExtensionOps(added.type());
                requireMayCreate(jsonSerialization.deserialize(added.contentJson(), ops.configClass()), added.type());
            } catch (Exception refused) {
                return "its new " + added.type() + " '" + added.name() + "' cannot be created: " + refused.getMessage();
            }
        }
        return null;
    }

    /**
     * Whether a source workflow carries a pipeline to apply at all.
     * <p>
     * A source with no steps is left alone rather than adopted. A workflow with
     * zero steps deploys an agent that runs no lifecycle task and answers nothing
     * (see {@link WorkflowConfiguration#setWorkflowSteps}), so emptying a live
     * pipeline is never what a sync is for — and it is what an unparsed or
     * partially read source workflow looks like.
     */
    private static boolean hasSteps(WorkflowConfiguration config) {
        return config != null && config.getWorkflowSteps() != null && !config.getWorkflowSteps().isEmpty();
    }

    /**
     * Whether two workflow documents describe the same pipeline.
     * {@link WorkflowConfiguration} has no {@code equals}, and the comparison has
     * to hold without a serializer so that it cannot itself fail.
     */
    private static boolean sameSteps(WorkflowConfiguration left, WorkflowConfiguration right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        List<WorkflowConfiguration.WorkflowStep> leftSteps = left.getWorkflowSteps();
        List<WorkflowConfiguration.WorkflowStep> rightSteps = right.getWorkflowSteps();
        if (leftSteps == null || rightSteps == null) {
            return leftSteps == rightSteps;
        }
        if (leftSteps.size() != rightSteps.size()) {
            return false;
        }
        for (int i = 0; i < leftSteps.size(); i++) {
            WorkflowConfiguration.WorkflowStep leftStep = leftSteps.get(i);
            WorkflowConfiguration.WorkflowStep rightStep = rightSteps.get(i);
            if (leftStep == null || rightStep == null) {
                if (leftStep != rightStep) {
                    return false;
                }
                continue;
            }
            if (!Objects.equals(leftStep.getType(), rightStep.getType())
                    || !Objects.equals(leftStep.getConfig(), rightStep.getConfig())
                    || !Objects.equals(leftStep.getExtensions(), rightStep.getExtensions())) {
                return false;
            }
        }
        return true;
    }

    // ==================== Agent Config Update ====================

    /**
     * Refuses agent settings the agent update would refuse, with the same 400
     * naming the field ({@link RestAgentStore#validateSettings}). They are the
     * preview's source content; the workflow list is not checked here, since the
     * update replaces it with the target's own, and neither is the signing flag,
     * which {@link #signOnlyIfTargetCan} turns off rather than refuses. The refusal
     * is a {@code BadRequestException}, which {@link #executeUpgrade} passes on as
     * is.
     */
    private void validateAdoptedSettings(String adoptedSettings) throws IOException {
        AgentConfiguration adopted = jsonSerialization.deserialize(adoptedSettings, AgentConfiguration.class);
        if (adopted != null) {
            RestAgentStore.validateSettings(adopted);
        }
    }

    /**
     * Updates the agent configuration:
     * <ul>
     * <li>Takes the source's agent-level settings, when the preview said they
     * changed and the agent row was selected</li>
     * <li>Replaces workflow URIs with updated versions</li>
     * <li>Takes off the workflows the source no longer has</li>
     * <li>Appends new workflows at specified positions</li>
     * <li>Applies custom workflow order if specified</li>
     * </ul>
     *
     * @param adoptedSettings
     *            the source agent as the preview rewrote it onto this target, or
     *            null to keep the target's own settings
     * @param adoptedFromVersion
     *            the target version the preview compared against and rewrote
     *            {@code adoptedSettings} onto; when the agent is at another version
     *            by the time it is written, nothing is written and the run fails
     * @param bringsCredential
     *            whether the source's settings hold a plaintext credential of their
     *            own, which counts as a change whatever the target holds
     * @return the agent's new URI, or null when the result is what the agent
     *         already is — nothing is written and no version is burned
     */
    private URI updateAgentConfig(String agentId,
                                  Map<String, URI> updatedWorkflowUris,
                                  List<URI> newWorkflowUris,
                                  Set<String> removedWorkflowIds,
                                  String adoptedSettings,
                                  Integer adoptedFromVersion,
                                  boolean bringsCredential,
                                  List<String> workflowOrder,
                                  boolean compatible,
                                  Outcome outcome) {
        try {
            Integer resolved = resolveLatestVersion(agentId);
            if (resolved == null) {
                // Guessing 1 here wrote against a version the agent had long moved
                // past: a 409 AFTER every extension and workflow had already been
                // written, reported as a 500, with nothing rolled back. If the version
                // cannot be established, say so instead of writing.
                throw new IllegalStateException("the current version of agent " + agentId
                        + " could not be established from its descriptor, so it was not written");
            }
            int currentVersion = resolved;
            if (adoptedSettings != null && adoptedFromVersion != null && adoptedFromVersion != currentVersion) {
                // The adopted settings are the preview's: the source rewritten onto the
                // target as it stood at version adoptedFromVersion, the target's own
                // credentials restored into it. Written against a newer version they
                // would silently undo whatever changed here since — a rotated key comes
                // back as the old one, with no conflict anywhere, because the version
                // passed to the store is the one resolved just now.
                //
                // The message deliberately does not promise that a re-run recovers.
                // The workflow and extension versions written above stay in their
                // stores while the agent keeps its old references, so a new preview
                // names those old versions as its targets. The next upgrade then
                // finds each store at a newer version that it did not write itself:
                // an extension fails as changed since the preview (updateExtension),
                // a workflow as a refused write.
                outcome.failed(agentId, "agent", null, "the agent changed on this instance (v" + adoptedFromVersion + " → v"
                        + currentVersion + ") after the upgrade compared against it, so its settings were not overwritten."
                        + " The workflow and extension versions this run wrote stay in their stores, but the agent still"
                        + " references the earlier ones, so none of them is deployed. Upgrading again does not clear this:"
                        + " a new preview still targets the earlier versions, and the next upgrade's writes of the"
                        + " resources this run wrote are refused because each store now holds a newer version. Review the"
                        + " agent and those resources here before syncing again");
                return null;
            }
            // Unredacted: this document is written back, and an editor's redacted copy
            // carries the marker in place of the agent's stored credentials.
            AgentConfiguration current = RestAgentStore.readUnredacted(agentStore, agentId, currentVersion);

            // Replace workflow URIs with updated versions, and take off the ones the
            // source no longer has
            List<URI> workflows = new ArrayList<>();
            for (URI workflow : current.getWorkflows() != null ? current.getWorkflows() : List.<URI>of()) {
                IResourceId wfResId = RestUtilities.extractResourceId(workflow);
                if (wfResId != null && removedWorkflowIds.contains(wfResId.getId())) {
                    continue;
                }
                workflows.add(wfResId != null && updatedWorkflowUris.containsKey(wfResId.getId())
                        ? updatedWorkflowUris.get(wfResId.getId())
                        : workflow);
            }

            // Append new workflows
            workflows.addAll(newWorkflowUris);

            // Apply custom workflow order if specified
            if (workflowOrder != null && !workflowOrder.isEmpty()) {
                workflows = reorderWorkflows(workflows, workflowOrder);
            }

            List<URI> originalWorkflows = current.getWorkflows() != null ? List.copyOf(current.getWorkflows()) : List.of();
            AgentConfiguration adopted = adoptedSettings != null
                    ? jsonSerialization.deserialize(adoptedSettings, AgentConfiguration.class)
                    : null;
            boolean signedBefore = current.getSecurity() != null && current.getSecurity().isSignInterAgentMessages();
            boolean settingsChanged = false;
            if (adopted != null) {
                // Bound to this instance whatever the source says — see
                // StructuralMatcher.adoptableAgentJson.
                adopted.setIdentity(current.getIdentity());
                adopted.setWorkflows(originalWorkflows);
                signOnlyIfTargetCan(agentId, adopted, outcome);
                String adoptedJson = jsonSerialization.serialize(adopted);
                settingsChanged = bringsCredential || adoptedJson == null || !adoptedJson.equals(jsonSerialization.serialize(current));
            }
            if (!settingsChanged && workflows.equals(originalWorkflows)) {
                // Everything that could have changed did not — e.g. a new workflow
                // whose creation failed was the only difference. Writing would burn a
                // version to say nothing.
                return null;
            }
            AgentConfiguration agentConfig = settingsChanged ? adopted : current;
            if (!settingsChanged) {
                // The target's own flag: written back unchanged, it would be refused all
                // the same, and with it every workflow change this run made.
                signOnlyIfTargetCan(agentId, agentConfig, outcome);
            }
            agentConfig.setWorkflows(workflows);

            // Update the agent
            // Breaking unless the operator declared otherwise: a synced configuration
            // comes from another instance, and nobody has judged it against the
            // conversations running here until the operator says so.
            Response resp = agentStore.updateAgent(agentId, currentVersion, agentConfig, compatible);
            if (resp != null && resp.getStatus() == 200) {
                recordWritten(outcome, agentConfig, agentId);
                bumpDescriptorOrFail(agentId, currentVersion, "agent", agentId, null, outcome);
                URI updatedUri = URI.create(IRestAgentStore.resourceURI + agentId + "?version=" + (currentVersion + 1));
                if (signedBefore && signingAudit != null
                        && (agentConfig.getSecurity() == null || !agentConfig.getSecurity().isSignInterAgentMessages())) {
                    // In the ledger too, not only in this run's result: a later reader could
                    // not tell unsigned audit entries from those of an agent that never signed.
                    signingAudit.record("SIGNING_OFF", "/agentstore/agents/" + agentId, Map.of(), "UpgradeExecutor#sync", 200,
                            updatedUri.toString(), null);
                }
                outcome.compatible = compatible;
                outcome.compatibilityGeneration = generationOfWritten(agentId, currentVersion + 1);
                LOGGER.infof("Agent '%s' upgraded successfully (v%d→v%d)", LogSanitizer.sanitize(agentId), currentVersion,
                        currentVersion + 1);
                return updatedUri;
            }

            // Answered without throwing: every workflow and extension this run wrote
            // is now referenced by nothing the deployment loads, which the caller has
            // to hear about rather than infer from a null URI.
            outcome.failed(agentId, "agent", null, "the agent store did not accept the updated agent"
                    + (resp == null ? "" : " (HTTP " + resp.getStatus() + ")")
                    + ", so the workflows and extensions written by this run are not deployed");
            return null;
        } catch (ForbiddenException refused) {
            return refusedAgentWrite(agentId, refused, outcome);
        } catch (WebApplicationException e) {
            // The oversight guard refuses with the JAX-RS ForbiddenException (a 403
            // WebApplicationException), the access guard with Quarkus' (above).
            if (e.getResponse() != null && e.getResponse().getStatus() == Response.Status.FORBIDDEN.getStatusCode()) {
                return refusedAgentWrite(agentId, e, outcome);
            }
            LOGGER.errorf(e, "Failed to update agent config %s", LogSanitizer.sanitize(agentId));
            throw new RuntimeException("Agent config update failed: " + e.getMessage(), e);
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to update agent config %s", LogSanitizer.sanitize(agentId));
            throw new RuntimeException("Agent config update failed: " + e.getMessage(), e);
        }
    }

    /**
     * The agent write was refused (403) — an admin changed the target's oversight,
     * say, after the preflight check. The workflows and extensions are written by
     * then, so the caller gets the result that lists them as not deployed rather
     * than a bare failure that hides them.
     */
    private static URI refusedAgentWrite(String agentId, RuntimeException refused, Outcome outcome) {
        LOGGER.warnf("Agent config update of %s refused: %s", LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(refused.getMessage()));
        outcome.failed(agentId, "agent", null, "the agent update was refused (" + refused.getMessage()
                + "), so the workflows and extensions written by this run are not deployed");
        return null;
    }

    /**
     * Refuses, before anything is written, agent settings this run would adopt that
     * the caller may not author ({@link LlmProviderAuthorPolicy}). The agent is
     * written last, after every snippet, extension and workflow, so a refusal there
     * left those behind, referenced by nothing, on every retry.
     * {@link #updateAgentConfig} checks again through the agent store on what it
     * actually writes. A target that cannot be read here is checked with no stored
     * version to carry settings over from.
     */
    private void requireMayAdoptAgentSettings(ImportPreview preview, Set<String> selectedSourceIds, String agentId) {
        if (llmProviderAuthorPolicy == null) {
            return;
        }
        ResourceDiff agentDiff = preview.resources().stream().filter(diff -> "agent".equals(diff.resourceType())).findFirst()
                .orElse(null);
        if (agentDiff == null || agentDiff.sourceContent() == null || !isSelected(selectedSourceIds, agentDiff.sourceId())) {
            return;
        }
        // As resolveConflict decides it, without recording anything: a CONFLICT is
        // adopted only when named.
        boolean adopted = agentDiff.action() == DiffAction.UPDATE || (agentDiff.action() == DiffAction.CONFLICT
                && selectedSourceIds != null && selectedSourceIds.contains(agentDiff.sourceId()));
        if (!adopted) {
            return;
        }
        AgentConfiguration settings;
        try {
            settings = jsonSerialization.deserialize(agentDiff.sourceContent(), AgentConfiguration.class);
        } catch (Exception e) {
            LOGGER.debugf("Could not read the settings agent %s would adopt ahead of the upgrade; the agent write checks them: %s",
                    LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(e.getMessage()));
            return;
        }
        if (settings == null) {
            return;
        }
        Integer version = resolveLatestVersion(agentId);
        Integer previewed = agentDiff.targetVersion();
        if (version != null && previewed != null && !version.equals(previewed)) {
            // The settings were compared against an older version. The agent write
            // would refuse them at the end (updateAgentConfig), after the workflows and
            // extensions were written and left referenced by nothing; and the carry-over
            // below would be judged against a version the settings were not built from.
            throw new ClientErrorException("Agent " + agentId + " changed on this instance (v" + previewed + " → v" + version
                    + ") after the upgrade compared against it; nothing was written. Preview the upgrade again.",
                    Response.Status.CONFLICT);
        }
        AgentConfiguration current;
        try {
            // Unredacted, as the agent store reads it for its own check: an editor's
            // redacted copy carries the marker in place of a stored credential, which
            // would make an unchanged restricted Dream setting look changed.
            current = version != null ? RestAgentStore.readUnredacted(agentStore, agentId, version) : null;
        } catch (Exception e) {
            // Checked against no stored version, i.e. with no carry-over: a caller who
            // may author these settings outright passes, anyone else is refused here,
            // before anything is written — not by the agent write at the end, after
            // the workflows and extensions it would have left behind.
            LOGGER.debugf("Could not read agent %s ahead of the upgrade; its settings are checked without carry-over: %s",
                    LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(e.getMessage()));
            current = null;
        }
        if (current != null) {
            // What updateAgentConfig binds to this instance whatever the source says.
            settings.setIdentity(current.getIdentity());
            settings.setWorkflows(current.getWorkflows());
        }
        llmProviderAuthorPolicy.requireMayAuthor(settings, current, "agent");
    }

    /**
     * Turns {@code signInterAgentMessages} off in {@code config}, and says so in
     * the result's warnings, when the target agent cannot sign. A sync never
     * replaces the target's identity — its private keys are this instance's — so
     * the source's "sign" is only honoured where the target's own newest key is
     * usable; otherwise the agent save would be refused, and with it every workflow
     * change this run wrote.
     */
    private void signOnlyIfTargetCan(String agentId, AgentConfiguration config, Outcome outcome) {
        var security = config.getSecurity();
        if (security == null || !security.isSignInterAgentMessages()) {
            return;
        }
        String problem = agentStore.signingKeyProblem(agentId);
        if (problem == null) {
            return;
        }
        security.setSignInterAgentMessages(false);
        String warning = "Agent " + agentId + ": signInterAgentMessages was turned off: " + problem;
        outcome.warnings.add(warning);
        LOGGER.warnf("Sync: %s", LogSanitizer.sanitize(warning));
    }

    /**
     * The generation the store gave the agent version just written, or null when it
     * cannot be read back — reporting it is best effort and never fails the run.
     */
    private Integer generationOfWritten(String agentId, int version) {
        try {
            AgentConfiguration written = agentStore.readAgent(agentId, version);
            return written != null ? written.getCompatibilityGeneration() : null;
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read back the generation of agent %s v%d: %s", LogSanitizer.sanitize(agentId), version,
                    LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * The agent's current URI, for an upgrade that had nothing to write.
     * <p>
     * This does not fall back to version 1. A fallback that swallowed every
     * descriptor failure and answered 1 once handed the caller {@code ?version=1}
     * for an agent that may well be at v14 — a wrong version number reported as the
     * outcome of a successful no-op sync. When the version cannot be established
     * the URI is returned without a {@code ?version=} parameter instead, which is
     * this codebase's "unspecified, i.e. latest" form and states no number the
     * deployment might not agree with.
     */
    private URI currentAgentUri(String agentId) {
        Integer currentVersion = resolveLatestVersion(agentId);
        if (currentVersion == null) {
            LOGGER.warnf("Could not establish the current version of agent %s — reporting its URI without one"
                    + " rather than guessing", LogSanitizer.sanitize(agentId));
            return URI.create(IRestAgentStore.resourceURI + agentId);
        }
        return URI.create(IRestAgentStore.resourceURI + agentId + "?version=" + currentVersion);
    }

    /**
     * The latest version of a resource per its descriptor, or {@code null} when
     * that cannot be established — an unreadable descriptor, one with no resource
     * URI, or one whose URI carries no resource id.
     * <p>
     * Resolved through {@link IDocumentDescriptorStore#readCurrentDescriptor},
     * never {@code readDescriptor(id, null)}: the descriptor store is historized
     * and its read requires a version, so passing null always threw and this method
     * always answered null. A former fallback then substituted 1, so every upgrade
     * after the first one read and wrote the target's <em>version 1</em> — the
     * store refused it, and the sync reported "the store did not accept the update"
     * forever. See {@link StructuralMatcher}'s counterpart for the matching half of
     * the same defect.
     */
    private Integer resolveLatestVersion(String resourceId) {
        // The store is the authority; the descriptor is a projection of it, and
        // the two disagree exactly when something has gone wrong — which is when
        // writing against the right version matters most.
        Integer fromStore = readStoreVersion(resourceId);
        if (fromStore != null) {
            return fromStore;
        }
        try {
            DocumentDescriptor desc = documentDescriptorStore.readCurrentDescriptor(resourceId);
            if (desc != null && desc.getResource() != null) {
                IResourceId resId = RestUtilities.extractResourceId(desc.getResource());
                if (resId != null)
                    return resId.getVersion();
            }
        } catch (Exception e) {
            LOGGER.debugf(e, "Could not find latest version for %s", LogSanitizer.sanitize(resourceId));
        }
        return null;
    }

    /**
     * The current version of an agent as the agent store names it, or {@code null}
     * when the store cannot name one (it threw, or returned no version). Unlike
     * {@link #resolveLatestVersion} it never falls back to the descriptor: callers
     * that must not act on a possibly stale answer use this one.
     */
    private Integer readStoreVersion(String resourceId) {
        try {
            IResourceId current = agentStore.getCurrentResourceId(resourceId);
            if (current != null && current.getVersion() != null) {
                return current.getVersion();
            }
        } catch (Exception e) {
            LOGGER.debugf("Store could not name the current version of %s: %s",
                    LogSanitizer.sanitize(resourceId), LogSanitizer.sanitize(e.getMessage()));
        }
        return null;
    }

    // ==================== Descriptor Bookkeeping ====================

    /**
     * Moves a resource's {@link DocumentDescriptor} onto the version this run just
     * wrote.
     * <p>
     * Every other write path in EDDI gets this for free: a {@code PUT} through the
     * HTTP API passes {@link DocumentDescriptorFilter}, which bumps the descriptor
     * on the way out. An upgrade calls the same stores <em>in-process</em>, through
     * CDI proxies, so no JAX-RS filter ever runs and the descriptors stayed behind
     * on the version the resources had before the sync.
     * <p>
     * That is not cosmetic. The descriptor is what
     * {@link WorkflowStoreService#getWorkflowDocumentDescriptor} reads when an
     * agent is deployed, so a synced agent version could be written successfully
     * and then refuse to deploy with "Resource not found", and it is what
     * {@link #resolveLatestVersion} reads, so the next sync aimed at the old
     * version. It is also the row the Manager lists, so the UI kept showing the
     * pre-sync version.
     *
     * @throws Exception
     *             when the descriptor cannot be moved — deliberately propagated so
     *             the caller records a failure. A resource whose descriptor was not
     *             bumped is written but unreachable, which is precisely the state
     *             this method exists to prevent, and reporting success for it is
     *             how the original defect stayed invisible.
     */
    private void bumpDescriptor(String resourceId, int previousVersion) throws Exception {
        DocumentDescriptor descriptor = readDescriptorOrNull(resourceId, previousVersion);
        if (descriptor == null) {
            // The descriptor lags the resource: an earlier run wrote a version and then
            // failed to move the descriptor (exactly the failure bumpDescriptorOrFail
            // reports). The resource itself heals — updateExtension retries against the
            // version the store names — but reading the descriptor at that exact
            // version could never succeed, so every later sync failed here again and
            // the resource stayed undeployable. Walk the descriptor forward one version
            // at a time instead, so every resource version it skipped gets the
            // descriptor a deployment of that version looks up.
            descriptor = catchUpLaggingDescriptor(resourceId, previousVersion);
        }
        // IMPORT: this executor serves a ZIP upgrade and a live sync alike; the
        // recorder records SYNC when the request's origin is a sync.
        advanceDescriptor(resourceId, previousVersion, descriptor, ChangeKind.IMPORT);
    }

    /**
     * Most versions a lagging descriptor is walked forward in one run. A gap wider
     * than this is not the "one bump went missing" state and is reported instead.
     */
    private static final int MAX_DESCRIPTOR_CATCH_UP = 50;

    /**
     * Moves a descriptor that lags {@code previousVersion} up to it, and returns it
     * ready for the final {@link #advanceDescriptor}.
     *
     * @throws IllegalStateException
     *             when there is no descriptor at all, when it is not behind, or
     *             when the gap exceeds {@link #MAX_DESCRIPTOR_CATCH_UP}
     */
    private DocumentDescriptor catchUpLaggingDescriptor(String resourceId, int previousVersion) throws Exception {
        IResourceId current;
        try {
            current = documentDescriptorStore.getCurrentResourceId(resourceId);
        } catch (IResourceStore.ResourceNotFoundException e) {
            current = null;
        }
        Integer lagging = current == null ? null : current.getVersion();
        if (lagging == null || lagging >= previousVersion || previousVersion - lagging > MAX_DESCRIPTOR_CATCH_UP) {
            throw new IllegalStateException("No descriptor for " + resourceId + " at version " + previousVersion
                    + (lagging != null ? " (its current descriptor is at version " + lagging + ")" : ""));
        }
        DocumentDescriptor descriptor = readDescriptorOrNull(resourceId, lagging);
        if (descriptor == null) {
            throw new IllegalStateException("No descriptor for " + resourceId + " at version " + previousVersion
                    + ", and its current one (version " + lagging + ") could not be read");
        }
        LOGGER.infof("Descriptor of %s lags its resource (v%d vs v%d) — moving it forward",
                LogSanitizer.sanitize(resourceId), lagging, previousVersion);
        for (int version = lagging; version < previousVersion; version++) {
            // NONE: catching a lagging descriptor up to versions that are already
            // stored; the sync's own version is recorded by the final advance.
            advanceDescriptor(resourceId, version, descriptor, ChangeKind.NONE);
        }
        return descriptor;
    }

    private DocumentDescriptor readDescriptorOrNull(String resourceId, int version) throws Exception {
        try {
            return documentDescriptorStore.readDescriptor(resourceId, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
    }

    /**
     * Rewrites the descriptor at {@code fromVersion} to name
     * {@code fromVersion + 1}.
     */
    private void advanceDescriptor(String resourceId, int fromVersion, DocumentDescriptor descriptor, ChangeKind kind) throws Exception {
        descriptor.setLastModifiedOn(new Date());
        descriptor.setResource(withVersion(descriptor.getResource(), fromVersion + 1));
        // The baseline a later sync measures local edits against: this version came
        // from the source, so a version past it was made here.
        descriptor.setSyncedVersion(fromVersion + 1);
        // Mirrors DocumentDescriptorFilter: carrying the descriptor object forward
        // already carries ownership, and rebuilding lets a descriptor written before
        // the access index existed acquire one the first time it is touched.
        DescriptorAccess.rebuildIndex(descriptor);
        documentDescriptorStore.updateDescriptor(resourceId, fromVersion, descriptor, kind);
    }

    /**
     * Same as {@link #bumpDescriptor}, but records a failure instead of throwing.
     *
     * @return true when the descriptor now names the new version
     */
    private boolean bumpDescriptorOrFail(String resourceId, int previousVersion, String resourceType,
                                         String sourceId, String name, Outcome outcome) {
        try {
            bumpDescriptor(resourceId, previousVersion);
            return true;
        } catch (Exception e) {
            LOGGER.warnf(e, "Wrote %s '%s' but could not move its descriptor to v%d",
                    LogSanitizer.sanitize(resourceType), LogSanitizer.sanitize(resourceId), previousVersion + 1);
            outcome.failed(sourceId, resourceType, name,
                    "the new version was written but its descriptor still names v" + previousVersion
                            + ", so the deployment cannot load it: " + e.getMessage());
            return false;
        }
    }

    /**
     * The same resource URI, carrying {@code version}. Mirrors
     * {@code DocumentDescriptorFilter.createNewVersionOfResource} — a descriptor's
     * resource URI is how every reader learns which version is current.
     */
    private static URI withVersion(URI resource, int version) {
        if (resource == null) {
            return null;
        }
        String uri = resource.toString();
        uri = uri.contains("version=")
                ? uri.substring(0, uri.lastIndexOf('=') + 1) + version
                : uri + "?version=" + version;
        return URI.create(uri);
    }

    /**
     * Reorders workflows according to the specified order. Workflow IDs in
     * workflowOrder are extracted and matched against the existing workflow URIs.
     * Workflows not mentioned in the order are appended at the end.
     */
    private List<URI> reorderWorkflows(List<URI> workflows, List<String> workflowOrder) {
        Map<String, URI> uriById = new LinkedHashMap<>();
        for (URI uri : workflows) {
            IResourceId resId = RestUtilities.extractResourceId(uri);
            if (resId != null) {
                uriById.put(resId.getId(), uri);
            }
        }

        List<URI> ordered = new ArrayList<>();
        // First, add in specified order
        for (String id : workflowOrder) {
            URI uri = uriById.remove(id);
            if (uri != null) {
                ordered.add(uri);
            }
        }
        // Then append any remaining (not mentioned in order)
        ordered.addAll(uriById.values());

        return ordered;
    }

    // ==================== Utilities ====================

    private boolean isSelected(Set<String> selectedSourceIds, String sourceId) {
        return selectedSourceIds == null || selectedSourceIds.contains(sourceId);
    }

    private <T> T getStore(Class<T> clazz) {
        return CDI.current().select(clazz).get();
    }
}
