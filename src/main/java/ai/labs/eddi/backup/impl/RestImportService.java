/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.backup.IResourceSource;
import ai.labs.eddi.backup.IRestImportService;
import ai.labs.eddi.backup.impl.SourceUrlValidator.SyncSourcePolicy;
import ai.labs.eddi.backup.IZipArchive;
import ai.labs.eddi.backup.model.ImportPreview;
import ai.labs.eddi.backup.model.ImportPreview.DiffAction;
import ai.labs.eddi.engine.api.IPromotionImpactReader;
import ai.labs.eddi.engine.model.PromotionImpact;
import ai.labs.eddi.backup.model.ImportPreview.ResourceDiff;
import ai.labs.eddi.backup.model.SyncMapping;
import ai.labs.eddi.backup.model.SyncRequest;
import ai.labs.eddi.backup.model.UpgradeResult;
import ai.labs.eddi.configs.IRestVersionInfo;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.IRestConnectionStore;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.NameClaim;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Withdrawal;
import ai.labs.eddi.configs.dictionary.IDictionaryStore;
import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.output.IOutputStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.parser.IRestParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.propertysetter.IPropertySetterStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.modules.ingestion.IngestionBudgets;
import ai.labs.eddi.modules.ingestion.RagIngestionSchedules;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.configs.rules.ExistingRuleSetWrite;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.rules.IRestRuleSetStore;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.mongo.AgentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.schedule.IRestScheduleStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.health.HealthConfigValidator;
import ai.labs.eddi.engine.ratings.RatingConfigValidator;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.hitl.oversight.AgentCallOversightGuard;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.LegacyChannelAuthorPolicy;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceContext;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import ai.labs.eddi.configs.apicalls.IRestApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.rest.RestApiCallsStore;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.configs.mcpcalls.IRestMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.TemplateSyntaxMigrator;
import ai.labs.eddi.configs.output.IRestOutputStore;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseStorageGuard;
import ai.labs.eddi.configs.rag.rest.RestRagStore;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.snippets.IRestPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.propertysetter.IRestPropertySetterStore;
import ai.labs.eddi.configs.propertysetter.model.PropertySetterConfiguration;
import ai.labs.eddi.configs.dictionary.IRestDictionaryStore;
import ai.labs.eddi.configs.dictionary.model.DictionaryConfiguration;
import ai.labs.eddi.configs.hitl.HitlConfigValidation;
import ai.labs.eddi.configs.workflows.WorkflowConfigSaveValidator;
import ai.labs.eddi.modules.llm.impl.LlmConfigSaveValidator;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.modules.llm.impl.VaultReferencePlacementGuard;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.FileUtilities;
import ai.labs.eddi.utils.RestUtilities;
import ai.labs.eddi.configs.rest.RedactionMarkerGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.inject.Inject;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.BadRequestException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.bson.Document;
import org.jboss.logging.Logger;

import java.io.*;
import java.time.Duration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static ai.labs.eddi.configs.descriptors.ResourceUtilities.createDocumentDescriptor;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * @author ginccc
 */
@ApplicationScoped
@BackupConcurrencyLimited
@OrgBound
public class RestImportService extends AbstractBackupService implements IRestImportService {
    private final RagSourceIngestionService ragSourceIngestionService;

    private static final Pattern EDDI_URI_PATTERN = Pattern.compile("\"eddi://ai.labs..*?\"");
    private static final String AGENT_FILE_ENDING = ".agent.json";
    /** EDDI 5.x named the agent file {@code <id>.bot.json}. */
    private static final String LEGACY_AGENT_FILE_ENDING = ".bot.json";
    private static final List<String> AGENT_FILE_ENDINGS = List.of(AGENT_FILE_ENDING, LEGACY_AGENT_FILE_ENDING);
    private static final String DESCRIPTOR_FILE_ENDING = ".descriptor.json";
    private static final String STRATEGY_CREATE = "create";
    private static final String STRATEGY_MERGE = "merge";
    private static final String STRATEGY_UPGRADE = "upgrade";
    private static final Set<String> SUPPORTED_STRATEGIES = Set.of(STRATEGY_CREATE, STRATEGY_MERGE, STRATEGY_UPGRADE);
    /**
     * How many of the archive's schedules {@code selectedResources} left out.
     * Absent when it left out none, which is every import that does not filter.
     */
    static final String HEADER_SCHEDULES_SKIPPED = "X-Schedules-Skipped";

    /**
     * Count of warnings a create import answers with; the 201 body lists them (what
     * was dropped, what was written although it cannot work as it stands).
     */
    static final String HEADER_IMPORT_WARNINGS = "X-Import-Warnings";
    /**
     * How many of the archive's connections were not imported — because a
     * connection of that name already exists here, or because this deployment
     * refused the document. Absent when every one landed.
     */
    static final String HEADER_CONNECTIONS_SKIPPED = "X-Connections-Skipped";
    /**
     * Why the imported agent was written with {@code signInterAgentMessages} off
     * although the archive had it on: the agent it was written to cannot sign — a
     * new agent has no key yet, and a merged one keeps its own identity, whose
     * newest key is not usable. Absent when the flag was written as archived.
     */
    static final String HEADER_SIGNING_TURNED_OFF = "X-Agent-Signing-Turned-Off";

    private final Path tmpPath = Paths.get(FileUtilities.buildPath(System.getProperty("user.dir"), "tmp", "import"));
    private final IZipArchive zipArchive;
    private final IJsonSerialization jsonSerialization;

    private final IMigrationManager migrationManager;
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final TemplateSyntaxMigrator templateSyntaxMigrator;
    private final StructuralMatcher structuralMatcher;
    private final UpgradeExecutor upgradeExecutor;
    private final IScheduleStore scheduleStore;
    private final BackupMetrics metrics;

    private final ResourceAccessGuard resourceAccessGuard;
    private final SpaceContext spaceContext;

    /**
     * What this deployment accepts as a live-sync source — see
     * {@link SourceUrlValidator.SyncSourcePolicy}. Resolved once at construction
     * because it is deployment configuration, never per-request input.
     */
    private final SyncSourcePolicy syncSourcePolicy;

    /**
     * Applied to every document a live sync reads from the source — see
     * {@link RemoteApiResourceSource}. Injected through {@link #useSecretScrubber}
     * rather than the constructor, and never null: an instance built without CDI
     * still scrubs, so a missed wiring can not quietly turn a sync back into one
     * that copies the source's credentials into the preview and the target.
     */
    private UnaryOperator<String> remoteSecretScrubber = new SecretScrubber(new ObjectMapper())::scrubJson;

    private static final Logger LOGGER = Logger.getLogger(RestImportService.class);
    private static final String QUERY_SELECTED_RESOURCES = "selectedResources";
    /** Whether the agent version a merge wrote was declared compatible. */
    static final String HEADER_AGENT_COMPATIBLE = "X-Agent-Compatible";
    /** The compatibility generation of the agent version a merge wrote. */
    static final String HEADER_AGENT_COMPATIBILITY_GENERATION = "X-Agent-Compatibility-Generation";

    /** The container's configured scrubber, replacing the fail-safe default. */
    /** Field-injected; null in tests that build this service by hand. */
    private AdminActionRecorder signingAudit;

    @Inject
    void useSigningAudit(AdminActionRecorder recorder) {
        this.signingAudit = recorder;
    }

    private IDeploymentStore deploymentStore;

    /** Absent in plain unit tests: imported schedules then stay as written. */
    @Inject
    void useDeploymentStore(IDeploymentStore store) {
        this.deploymentStore = store;
    }

    @Inject
    void useSecretScrubber(SecretScrubber secretScrubber) {
        this.remoteSecretScrubber = secretScrubber::scrubJson;
    }

    /**
     * Who may write {@code ${caller:token}}. Null when built outside the container,
     * where the check is skipped. Updates go through the REST stores, which apply
     * it themselves; the direct creates below bypass them, so they apply it here.
     */
    private CallerTokenAuthorPolicy callerTokenAuthorPolicy;

    @Inject
    void useCallerTokenAuthorPolicy(CallerTokenAuthorPolicy policy) {
        this.callerTokenAuthorPolicy = policy;
    }

    /**
     * Who may assemble a workflow or agent that runs {@code ${caller:token}}. The
     * stores enforce it on every write; held here only to refuse a merge whose
     * rollback could not run. Null when built outside the container.
     */
    private CallerTokenChainPolicy callerTokenChainPolicy;

    @Inject
    void useCallerTokenChainPolicy(CallerTokenChainPolicy policy) {
        this.callerTokenChainPolicy = policy;
    }

    /**
     * Who may write restricted LLM providers, Jlama paths and content logging. Null
     * when built outside the container, where the check is skipped. Same split as
     * the caller-token policy: the REST stores apply it to updates, the direct
     * creates below apply it here.
     */
    private LlmProviderAuthorPolicy llmProviderAuthorPolicy;

    @Inject
    void useLlmProviderAuthorPolicy(LlmProviderAuthorPolicy policy) {
        this.llmProviderAuthorPolicy = policy;
    }

    /**
     * Who may write an agent's legacy {@code channels[]}. Null when built outside
     * the container, where the check is skipped.
     */
    private LegacyChannelAuthorPolicy legacyChannelAuthorPolicy;

    @Inject
    void useLegacyChannelAuthorPolicy(LegacyChannelAuthorPolicy policy) {
        this.legacyChannelAuthorPolicy = policy;
    }

    /**
     * Refuses a {@code ${vault:…}} outside a model's credential parameters. Null
     * when built outside the container, where the check is skipped (the runtime
     * check still applies). Updates go through the REST stores, which apply it; the
     * direct creates below apply it here.
     */
    private VaultReferencePlacementGuard vaultReferencePlacementGuard;

    @Inject
    void useVaultReferencePlacementGuard(VaultReferencePlacementGuard guard) {
        this.vaultReferencePlacementGuard = guard;
    }

    /**
     * Refuses an agent-originated merge that would change an existing agent's
     * {@code hitlConfig.oversight}. Null when built outside the container.
     */
    private AgentCallOversightGuard oversightGuard;

    @Inject
    void useOversightGuard(AgentCallOversightGuard guard) {
        this.oversightGuard = guard;
    }

    /**
     * Counts the conversations a promotion would let follow or pin. Null when built
     * outside the container, where previews carry no conversation impact.
     */
    private IPromotionImpactReader promotionImpactReader;

    @Inject
    void usePromotionImpactReader(IPromotionImpactReader reader) {
        this.promotionImpactReader = reader;
    }

    /**
     * Applies the knowledge-base storage rules to imported knowledge bases. Null
     * when built outside the container, where an import still gets the per-id
     * layout but the explicit-location check is skipped.
     */
    private KnowledgeBaseStorageGuard knowledgeBaseStorageGuard;

    @Inject
    void useKnowledgeBaseStorageGuard(KnowledgeBaseStorageGuard guard) {
        this.knowledgeBaseStorageGuard = guard;
    }

    /**
     * Whether the importer may use the connections an imported knowledge base's
     * sources name. Null when built outside the container, where the check is
     * skipped. Updates go through RestRagStore, which applies it; the direct
     * creates apply it here.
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

    /**
     * The outbound HTTP facade a live sync reaches the source instance through.
     * Null until injected; an instance built outside the container gets a
     * standalone one on its first sync, so construction never opens a selector.
     */
    private volatile OutboundHttp outboundHttp;

    @Inject
    void useOutboundHttp(OutboundHttp outboundHttp) {
        this.outboundHttp = outboundHttp;
    }

    private OutboundHttp outbound() {
        OutboundHttp current = outboundHttp;
        if (current == null) {
            synchronized (this) {
                current = outboundHttp;
                if (current == null) {
                    current = OutboundHttp.standalone(Duration.ofSeconds(10));
                    outboundHttp = current;
                }
            }
        }
        return current;
    }

    /**
     * The request being served — read only to tell {@code ?selectedResources=} from
     * an absent parameter, which the framework hands over as the same null. Null
     * when built outside the container (unit tests).
     */
    @Inject
    UriInfo requestUri;

    @Inject
    public RestImportService(IZipArchive zipArchive, IJsonSerialization jsonSerialization,
            IMigrationManager migrationManager,
            IDocumentDescriptorStore documentDescriptorStore, TemplateSyntaxMigrator templateSyntaxMigrator,
            StructuralMatcher structuralMatcher, UpgradeExecutor upgradeExecutor, IScheduleStore scheduleStore,
            BackupMetrics metrics, ResourceAccessGuard resourceAccessGuard, SpaceContext spaceContext,
            RagSourceIngestionService ragSourceIngestionService,
            @ConfigProperty(name = SourceUrlValidator.REQUIRE_HTTPS_PROPERTY, defaultValue = "true") boolean requireHttpsSource,
            @ConfigProperty(name = SourceUrlValidator.ALLOW_PRIVATE_PROPERTY, defaultValue = "false") boolean allowPrivateSources,
            @ConfigProperty(name = SourceUrlValidator.ALLOWED_SOURCES_PROPERTY) Optional<String> allowedSources) {
        this.syncSourcePolicy = new SyncSourcePolicy(requireHttpsSource, allowPrivateSources,
                SourceUrlValidator.parseAllowedSources(allowedSources.orElse(null)));
        this.ragSourceIngestionService = ragSourceIngestionService;
        this.metrics = metrics;
        this.resourceAccessGuard = resourceAccessGuard;
        this.spaceContext = spaceContext;
        this.zipArchive = zipArchive;
        this.jsonSerialization = jsonSerialization;
        this.migrationManager = migrationManager;
        this.documentDescriptorStore = documentDescriptorStore;
        this.templateSyntaxMigrator = templateSyntaxMigrator;
        this.structuralMatcher = structuralMatcher;
        this.upgradeExecutor = upgradeExecutor;
        this.scheduleStore = scheduleStore;
    }

    // ==================== Preview ====================

    @Override
    public ImportPreview previewImport(InputStream zippedAgentConfigFiles, String targetAgentId) {
        return redactForCaller(buildImportPreview(zippedAgentConfigFiles, targetAgentId));
    }

    /**
     * A preview as the caller may see it. {@link StructuralMatcher} reads targets
     * unredacted so that an upgrade restores the target's own credentials; an
     * administrator sees that content, anyone else the redacted copy — see
     * {@link PreviewRedaction}.
     */
    private ImportPreview redactForCaller(ImportPreview preview) {
        return resourceAccessGuard != null && resourceAccessGuard.isAdmin() ? preview : PreviewRedaction.forNonAdmin(preview);
    }

    private ImportPreview buildImportPreview(InputStream zippedAgentConfigFiles, String targetAgentId) {
        // When targetAgentId is provided, use the new structural matching pipeline
        if (targetAgentId != null && !targetAgentId.isBlank()) {
            return withConversationImpact(previewUpgrade(zippedAgentConfigFiles, targetAgentId));
        }
        // Legacy merge preview path
        File targetDir = new File(FileUtilities.buildPath(tmpPath.toString(), UUID.randomUUID().toString()));
        try {
            unzipArchive(zippedAgentConfigFiles, targetDir);
            var targetDirPath = targetDir.getPath();

            for (Path agentFilePath : singleAgentFileIn(Paths.get(targetDirPath))) {
                String agentFileString = readFile(agentFilePath);
                String agentOriginId = extractIdFromAgentFilename(agentFilePath);
                String agentName = readNameFromDescriptor(Paths.get(targetDirPath), agentOriginId);

                List<ResourceDiff> diffs = new ArrayList<>();

                // Agent itself
                ResourceDiff agentDiff = buildResourceDiff(agentOriginId, "agent", agentName);
                diffs.add(agentDiff);

                // Workflows & their extensions
                AgentConfiguration agentConfig = jsonSerialization.deserialize(agentFileString, AgentConfiguration.class);
                // Each archived workflow once, as the import itself does: re-reading and
                // re-scanning it for every repetition in the agent's list multiplied the
                // work of one stored file.
                Set<String> previewed = new HashSet<>();
                for (URI workflowUri : agentConfig.getWorkflows()) {
                    IResourceId workflowResourceId = RestUtilities.extractResourceId(workflowUri);
                    if (workflowResourceId == null || (workflowResourceId.getId() != null
                            && !previewed.add(workflowResourceId.getId() + "?version=" + workflowResourceId.getVersion())))
                        continue;

                    String workflowId = workflowResourceId.getId();
                    String workflowVersion = String.valueOf(workflowResourceId.getVersion());
                    String workflowName = readNameFromDescriptor(Paths.get(targetDirPath, workflowId, workflowVersion), workflowId);
                    diffs.add(buildResourceDiff(workflowId, "workflow", workflowName));

                    // Read workflow file to find extension URIs
                    var dir = Paths.get(FileUtilities.buildPath(targetDirPath, workflowId, workflowVersion));
                    // The import refuses such a directory; the preview must not list it.
                    requireOneWorkflowDocument(dir, workflowId, workflowVersion);
                    try (var wfStream = Files.newDirectoryStream(dir,
                            p -> p.toString().endsWith(".workflow.json") || p.toString().endsWith(".package.json"))) {
                        for (Path workflowFilePath : wfStream) {
                            String workflowFileString = readFile(workflowFilePath);
                            // Normalize legacy URIs from v5 ZIPs
                            workflowFileString = normalizeLegacyUris(workflowFileString);
                            addExtensionDiffs(diffs, workflowFileString, dir);
                        }
                    }
                }
                // Snippets (global resources, not workflow-embedded)
                addSnippetDiffs(diffs, Paths.get(targetDirPath));
                // Scheduled triggers. The agent row's targetId is the agent a merge
                // would write into, and therefore the one whose schedules an archived
                // schedule can be matched against by name.
                addScheduleDiffs(diffs, Paths.get(targetDirPath), agentDiff.targetId());

                // A merge writes the agent it matched, so the same impact question
                // applies; without a match it creates one and there is nothing running.
                PromotionImpact impact = agentDiff.targetId() != null && promotionImpactReader != null
                        ? promotionImpactReader.previewNextVersion(agentDiff.targetId())
                        : null;
                return new ImportPreview(agentOriginId, agentName, null, null, diffs).withConversationImpact(impact);
            }

            throw noAgentFileFound();
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw archiveReadFailure("Preview failed: ", e);
        } finally {
            deleteTempDirectoryQuietly(targetDir.toPath());
        }
    }

    /**
     * Unpacks an uploaded or fetched archive, answering an over-sized one with 413
     * and the limit it crossed, and a malformed one (zip-slip entry, corrupt or
     * truncated data) with 400 and the reason — never a 500, which would blame this
     * server for the archive's shape.
     */
    private void unzipArchive(InputStream archive, File targetDir) throws IOException {
        try {
            this.zipArchive.unzip(archive, targetDir);
        } catch (ZipArchive.ZipLimitExceededException e) {
            throw new WebApplicationException(e.getMessage(), Response.status(Response.Status.REQUEST_ENTITY_TOO_LARGE)
                    .entity(Map.of("error", e.getMessage()))
                    .type(MediaType.APPLICATION_JSON)
                    .build());
        } catch (ZipArchive.MalformedArchiveException e) {
            throw badArchive(e.getMessage());
        }
    }

    /**
     * What a failure while reading an unpacked archive answers: 400 when a
     * configuration file in it is not valid JSON (the archive's fault, and the
     * uploader can fix it), 500 for everything else.
     */
    static WebApplicationException archiveReadFailure(String prefix, Exception e) {
        if (deniedAccess(e)) {
            // The guard's own message ("Access denied: you do not have edit access to
            // this agent") is authored for the caller and names no id or internal.
            String message = prefix + accessDenialMessage(e);
            return new WebApplicationException(message, Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", message))
                    .type(MediaType.APPLICATION_JSON)
                    .build());
        }
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof JsonProcessingException json) {
                String detail = json.getOriginalMessage();
                if (detail != null && detail.length() > 200) {
                    detail = detail.substring(0, 200) + "…";
                }
                return badArchive("a configuration file in it is not valid JSON (" + LogSanitizer.sanitize(detail) + ")");
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return new InternalServerErrorException(prefix + e.getMessage(), e);
    }

    /** A 400 naming what is wrong with the uploaded archive. */
    private static WebApplicationException badArchive(String reason) {
        String message = "Invalid import archive: " + reason;
        return new WebApplicationException(message, Response.status(Response.Status.BAD_REQUEST)
                .entity(Map.of("error", message))
                .type(MediaType.APPLICATION_JSON)
                .build());
    }

    private void addExtensionDiffs(List<ResourceDiff> diffs, String workflowFileString, Path workflowDir)
            throws CallbackMatcher.CallbackMatcherException {

        List<URI> parserUris = carriedParserUris(workflowFileString, workflowDir);
        addDiffsForUris(diffs, parserUris, PARSER_EXT, workflowDir);
        // The dictionaries the import creates include those only a parser document
        // names, so the preview has to find them in the same place.
        addDiffsForUris(diffs, withCarried(extractResourcesUris(workflowFileString, DICTIONARY_URI_PATTERN),
                extractResourcesUris(archivedText(parserUris, PARSER_EXT, workflowDir), DICTIONARY_URI_PATTERN),
                DICTIONARY_EXT, workflowDir), DICTIONARY_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, BEHAVIOR_URI_PATTERN, BEHAVIOR_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, HTTPCALLS_URI_PATTERN, HTTPCALLS_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, LANGCHAIN_URI_PATTERN, LLM_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, PROPERTY_URI_PATTERN, PROPERTY_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, OUTPUT_URI_PATTERN, OUTPUT_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, MCPCALLS_URI_PATTERN, MCPCALLS_EXT, workflowDir);
        addDiffsForType(diffs, workflowFileString, RAG_URI_PATTERN, RAG_EXT, workflowDir);
    }

    private void addDiffsForType(List<ResourceDiff> diffs, String workflowFileString, Pattern uriPattern, String ext, Path workflowDir)
            throws CallbackMatcher.CallbackMatcherException {

        addDiffsForUris(diffs, extractResourcesUris(workflowFileString, uriPattern), ext, workflowDir);
    }

    private void addDiffsForUris(List<ResourceDiff> diffs, List<URI> uris, String ext, Path workflowDir) {
        for (URI uri : uris) {
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            if (resourceId == null)
                continue;
            String name = readNameFromDescriptor(workflowDir, resourceId.getId());
            ResourceDiff diff = buildResourceDiff(resourceId.getId(), ext, name);
            if (diff.action() == DiffAction.UPDATE
                    && !Files.exists(createResourcePath(workflowDir, resourceId.getId(), ext))) {
                // A selective archive names this config and does not carry it, and the
                // target has its own copy. The import writes nothing to it — it answers
                // the reference from that copy — so promising an UPDATE described a
                // write that never happens. Ticking or unticking the row changes
                // nothing either way; readResource keeps the local copy on a merge
                // whether or not the id is named.
                //
                // A row that matched nothing locally is left as it is: the import will
                // refuse that archive, and dressing it up as SKIP would claim the
                // reference is satisfied.
                diff = new ResourceDiff(diff.sourceId(), diff.resourceType(), diff.name(), DiffAction.SKIP,
                        diff.targetId(), diff.targetVersion(), diff.matchStrategy(), diff.sourceContent(),
                        diff.targetContent(), diff.workflowIndex());
            }
            diffs.add(diff);
        }
    }

    /**
     * Scans the snippets/ directory in the ZIP and adds preview diffs. Uses
     * name-based lookup to match existing snippets — consistent with the import
     * logic's name-based deduplication.
     */
    private void addSnippetDiffs(List<ResourceDiff> diffs, Path targetDirPath) {
        Path snippetsDir = findSnippetsDir(targetDirPath);
        if (snippetsDir == null || !Files.exists(snippetsDir)) {
            return;
        }

        try {
            // Build name→IResourceId map of existing snippets for accurate CREATE/UPDATE
            IRestPromptSnippetStore restSnippetStore = getRestResourceStore(IRestPromptSnippetStore.class);
            Map<String, IResourceId> existingByName = buildExistingSnippetNameMap(restSnippetStore);

            try (var snippetStream = Files.newDirectoryStream(snippetsDir,
                    p -> p.toString().endsWith("." + SNIPPET_EXT + ".json"))) {
                for (Path snippetFilePath : snippetStream) {
                    try {
                        String json = readFile(snippetFilePath);
                        PromptSnippet snippet = jsonSerialization.deserialize(json, PromptSnippet.class);
                        if (snippet == null || snippet.getName() == null)
                            continue;

                        String snippetName = snippet.getName();
                        // The archive id, like every other row: it is what a merge matches
                        // selectedResources against. The local id used to stand here, and
                        // a new snippet had none at all, so it could not be selected.
                        String archiveId = snippetArchiveId(snippetFilePath);
                        IResourceId existing = existingByName.get(snippetName);
                        if (existing != null) {
                            diffs.add(new ResourceDiff(archiveId, SNIPPET_EXT, snippetName,
                                    DiffAction.UPDATE, existing.getId(), existing.getVersion(),
                                    "name", null, null, -1));
                        } else {
                            diffs.add(new ResourceDiff(archiveId, SNIPPET_EXT, snippetName,
                                    DiffAction.CREATE, null, null,
                                    null, null, null, -1));
                        }
                    } catch (Exception e) {
                        LOGGER.debugf("Could not preview snippet %s: %s", snippetFilePath.getFileName(), e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not scan snippets for preview: %s", e.getMessage());
        }
    }

    /**
     * The archive's schedule files, in a stable order.
     * <p>
     * {@link Files#newDirectoryStream} yields entries in whatever order the
     * filesystem hands back, which is unspecified and differs between platforms. It
     * matters here because a name match is <em>consumed</em>: when an archive
     * carries two schedules of the same name and the target agent runs one, the
     * first file read takes the UPDATE and the second becomes a CREATE. Left to the
     * filesystem, which of the two overwrites the live schedule depends on the
     * machine the import happens to run on, and {@code previewImport} can promise
     * an outcome that {@code importAgent} then does not perform - the preview
     * exists precisely so an operator can refuse an overwrite before it happens.
     * Sorting by file name makes both passes agree and makes the same archive
     * import the same way everywhere.
     */
    private static List<Path> archivedScheduleFiles(Path schedulesDir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (var scheduleStream = Files.newDirectoryStream(schedulesDir,
                p -> p.toString().endsWith("." + SCHEDULE_EXT + ".json"))) {
            scheduleStream.forEach(files::add);
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return files;
    }

    /**
     * Lists the archive's scheduled triggers.
     * <p>
     * A schedule id belongs to the store that issued it, so it cannot be matched
     * on. What a merge does match on is the <b>name</b>, against the schedules of
     * the agent it writes into ({@link #existingScheduleIdsByName}), and it
     * overwrites what it finds — so a row promising CREATE told the operator a
     * nightly job would be added while the import was about to replace theirs. Rows
     * are therefore UPDATE where that same name lookup finds a target, with the
     * target's id, and CREATE where it does not.
     * <p>
     * Matches are consumed exactly as the import consumes them, so a second
     * archived schedule of the same name is previewed as the CREATE it will be
     * rather than as a second UPDATE onto the one target.
     *
     * @param targetAgentId
     *            the agent a merge would write into, or null when nothing on this
     *            instance matches the archived agent — then every schedule is new
     */
    private void addScheduleDiffs(List<ResourceDiff> diffs, Path targetDirPath, String targetAgentId) {
        Path schedulesDir = findArchiveDir(targetDirPath, SCHEDULES_DIR);
        if (schedulesDir == null) {
            return;
        }
        Map<String, String> existingByName = targetAgentId != null
                ? existingScheduleIdsByName(targetAgentId)
                : new LinkedHashMap<>();
        try {
            for (Path scheduleFilePath : archivedScheduleFiles(schedulesDir)) {
                try {
                    ScheduleConfiguration schedule = jsonSerialization.deserialize(
                            readFile(scheduleFilePath), ScheduleConfiguration.class);
                    if (schedule == null) {
                        continue;
                    }
                    String matchedId = existingByName.remove(schedule.getName());
                    diffs.add(matchedId != null
                            ? new ResourceDiff(schedule.getId(), SCHEDULE_EXT, schedule.getName(),
                                    DiffAction.UPDATE, matchedId, null, "name", null, null, -1)
                            : new ResourceDiff(schedule.getId(), SCHEDULE_EXT, schedule.getName(),
                                    DiffAction.CREATE, null, null, null, null, null, -1));
                } catch (Exception e) {
                    LOGGER.debugf("Could not preview schedule %s: %s", scheduleFilePath.getFileName(), e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not scan schedules for preview: %s", e.getMessage());
        }
    }

    private ResourceDiff buildResourceDiff(String originId, String resourceType, String name) {
        try {
            DocumentDescriptor desc = firstMergeTarget(documentDescriptorStore.findByOriginId(originId));
            if (desc != null) {
                IResourceId localResourceId = RestUtilities.extractResourceId(desc.getResource());
                if (localResourceId != null) {
                    return new ResourceDiff(originId, resourceType, name, DiffAction.UPDATE, localResourceId.getId(), localResourceId.getVersion(),
                            "originId", null, null, -1);
                }
            }
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            LOGGER.debug("Could not look up origin ID " + originId + ": " + e.getMessage());
        }

        // Fallback: try by resource ID directly (handles export→re-import round-trip
        // where the ZIP's resource IDs match the local resource IDs, not an originId)
        try {
            IResourceId currentId = documentDescriptorStore.getCurrentResourceId(originId);
            if (currentId != null) {
                DocumentDescriptor desc = documentDescriptorStore.readDescriptor(currentId.getId(), currentId.getVersion());
                if (isMergeTarget(desc)) {
                    IResourceId localResourceId = RestUtilities.extractResourceId(desc.getResource());
                    if (localResourceId != null) {
                        return new ResourceDiff(originId, resourceType, name, DiffAction.UPDATE, localResourceId.getId(),
                                localResourceId.getVersion(), "resourceId", null, null, -1);
                    }
                }
            }
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            LOGGER.debugf("Fallback resource ID lookup for '%s' not found: %s", originId, e.getMessage());
        }

        return new ResourceDiff(originId, resourceType, name, DiffAction.CREATE, null, null, null, null, null, -1);
    }

    private String readNameFromDescriptor(Path dir, String resourceId) {
        try {
            Path descriptorPath = Paths.get(dir.toString(), resourceId + DESCRIPTOR_FILE_ENDING);
            if (Files.exists(descriptorPath)) {
                String content = readFile(descriptorPath);
                DocumentDescriptor dd = jsonSerialization.deserialize(content, DocumentDescriptor.class);
                return dd.getName();
            }
        } catch (IOException e) {
            // ignore — name is optional
        }
        return null;
    }

    /**
     * Whether a file in the archive root is an agent config. EDDI 6 writes
     * {@code <id>.agent.json}; a genuine 5.x export writes {@code <id>.bot.json}
     * and is accepted too — the rest of the class already normalizes v5 URIs and
     * accepts the v5 {@code .package.json} workflow file, so refusing the agent
     * file alone made a v5 import a silent no-op that still answered 200.
     */
    private static boolean isAgentFile(Path path) {
        String filename = path.toString();
        return AGENT_FILE_ENDINGS.stream().anyMatch(filename::endsWith);
    }

    private static String agentFileEndingOf(Path path) {
        String filename = path.toString();
        return AGENT_FILE_ENDINGS.stream().filter(filename::endsWith).findFirst().orElse(AGENT_FILE_ENDING);
    }

    /**
     * The one agent file in the archive root, as a single-element list, or an empty
     * list when there is none.
     * <p>
     * More than one is rejected: the preview only ever described the first file it
     * enumerated while the import created every one of them, so an operator
     * approved an import of one agent and got several, with a Location header
     * pointing at whichever happened to be enumerated last.
     */
    private List<Path> singleAgentFileIn(Path archiveRoot) throws IOException {
        List<Path> agentFiles = new ArrayList<>();
        try (var directoryStream = Files.newDirectoryStream(archiveRoot, RestImportService::isAgentFile)) {
            directoryStream.forEach(agentFiles::add);
        }
        if (agentFiles.size() > 1) {
            throw new BadRequestException("The archive contains " + agentFiles.size()
                    + " agent configuration files. Import one agent per archive.");
        }
        return agentFiles;
    }

    private static BadRequestException noAgentFileFound() {
        return new BadRequestException("The archive contains no agent configuration file: expected one of "
                + String.join(", ", AGENT_FILE_ENDINGS) + " in the archive root.");
    }

    private String extractIdFromAgentFilename(Path agentFilePath) {
        String filename = agentFilePath.getFileName().toString();
        return filename.substring(0, filename.length() - agentFileEndingOf(agentFilePath).length());
    }

    // ==================== Import ====================

    @Override
    public Response importAgent(InputStream zippedAgentConfigFiles, String strategy, String selectedOriginIds,
                                String targetAgentId, String workflowOrder, Boolean compatible, Boolean allowIncomplete) {
        boolean declaredCompatible = Boolean.TRUE.equals(compatible);
        metrics.importAttempted();
        try {
            String requestedStrategy = isNullOrEmpty(strategy) ? STRATEGY_CREATE : strategy.toLowerCase(Locale.ROOT);
            if (!SUPPORTED_STRATEGIES.contains(requestedStrategy)) {
                throw new BadRequestException("Unknown strategy '" + strategy + "'. Supported: "
                        + String.join(", ", SUPPORTED_STRATEGIES) + ".");
            }

            // "upgrade" strategy → use the new structural matcher + upgrade executor
            if (STRATEGY_UPGRADE.equals(requestedStrategy)) {
                if (isNullOrEmpty(targetAgentId) || targetAgentId.isBlank()) {
                    // Falling through to the create path here produced a brand-new
                    // duplicate agent and reported 201, so a dropped query parameter
                    // silently doubled the deployment's agent list.
                    throw new BadRequestException("strategy=upgrade requires targetAgentId.");
                }
                return executeUpgradeFromZip(zippedAgentConfigFiles, targetAgentId, selectedOriginIds, workflowOrder,
                        declaredCompatible);
            }
            File targetDir = new File(FileUtilities.buildPath(tmpPath.toString(), UUID.randomUUID().toString()));

            Set<String> selectedSet = parseSelectedResources(selectedOriginIds);
            boolean isMerge = STRATEGY_MERGE.equals(requestedStrategy);

            return importAgentZipFile(zippedAgentConfigFiles, targetDir, isMerge, selectedSet, declaredCompatible,
                    Boolean.TRUE.equals(allowIncomplete));
        } catch (WebApplicationException e) {
            // 400/404 raised deliberately above (or by the upgrade path) must not be
            // repackaged as a 500 by the catch-all below.
            metrics.importFailed();
            throw e;
        } catch (ForbiddenException e) {
            // A schedule in the archive that names an agent this caller may not use
            // is a 403 they can act on. The catch-all below would report the
            // platform's own authorization refusal as a server fault.
            metrics.importFailed();
            throw e;
        } catch (IllegalArgumentException e) {
            // Config validation failure (e.g. invalid hitlConfig) → 400 via the
            // IllegalArgumentExceptionMapper, not a 500.
            metrics.importFailed();
            throw e;
        } catch (Exception e) {
            metrics.importFailed();
            LOGGER.error(e.getLocalizedMessage(), e);
            throw archiveReadFailure("", e);
        }
    }

    /**
     * {@code selectedResources} as a set: null when the parameter is absent, which
     * means everything.
     * <p>
     * A parameter that is present but names nothing is refused. It used to read as
     * "absent", so a caller that deselected every row — a Manager dialog with
     * everything unticked sends exactly that — got <em>everything</em> written,
     * including a local hotfix the operator had deliberately left out.
     *
     * @throws BadRequestException
     *             when the parameter is present and names no resource
     */
    private Set<String> parseSelectedResources(String selectedOriginIds) {
        if (selectedOriginIds == null) {
            // `?selectedResources=` arrives here as null, exactly like an absent
            // parameter — and the Manager sends it for a selection with nothing in
            // it. Only the raw query can tell the two apart.
            if (selectionParameterSent()) {
                throw emptySelection();
            }
            return null;
        }
        Set<String> selected = Arrays.stream(selectedOriginIds.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        if (selected.isEmpty()) {
            throw emptySelection();
        }
        return selected;
    }

    private boolean selectionParameterSent() {
        if (requestUri == null) {
            return false;
        }
        try {
            return requestUri.getQueryParameters().containsKey(QUERY_SELECTED_RESOURCES);
        } catch (RuntimeException outsideARequest) {
            return false;
        }
    }

    private static BadRequestException emptySelection() {
        String message = "selectedResources names no resource. Leave it out to include everything, or name at least one.";
        return new BadRequestException(message,
                Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", message))
                        .type(MediaType.APPLICATION_JSON).build());
    }

    private boolean isSelected(Set<String> selectedSet, String originId) {
        return selectedSet == null || selectedSet.contains(originId);
    }

    /**
     * Unzips and imports an agent, then guarantees two things the import itself
     * cannot: that a partial import leaves no orphaned resources behind, and that
     * the unzipped scratch directory is removed either way.
     * <p>
     * Every resource lands through its own store call, so a failure at, say, the
     * agent — the very last write — would otherwise leave all its workflows and
     * extensions permanently in the database.
     */
    private Response importAgentZipFile(InputStream zippedAgentConfigFiles, File targetDir, boolean isMerge,
                                        Set<String> selectedSet, boolean compatible, boolean allowIncomplete)
            throws IOException {

        var transaction = new ImportTransaction();
        transaction.allowIncomplete = allowIncomplete;
        // Everything an archive carries exists already (another instance, an older
        // release): the stores' save-time checks only warn — on the import and on its
        // rollback, which restores documents an earlier release may have stored.
        try {
            Response imported = LenientConfigWrite.call(() -> unpackAndImportAgent(zippedAgentConfigFiles, targetDir, isMerge, selectedSet,
                    compatible, transaction));
            confirmReliances(transaction);
            return imported;
        } catch (Throwable failure) {
            LenientConfigWrite.call(() -> {
                rollbackCreatedResources(transaction);
                return null;
            });
            throw failure;
        } finally {
            deleteTempDirectoryQuietly(targetDir.toPath());
        }
    }

    private Response unpackAndImportAgent(InputStream zippedAgentConfigFiles, File targetDir, boolean isMerge,
                                          Set<String> selectedSet, boolean compatible, ImportTransaction transaction)
            throws IOException {

        unzipArchive(zippedAgentConfigFiles, targetDir);
        var targetDirPath = targetDir.getPath();

        // The agent's own checks run before the first write of any kind. Snippets and
        // connections are global and live the moment they are written, so an archive
        // refused afterwards would already have changed what running conversations use.
        validateAgentFiles(Paths.get(targetDirPath), isMerge, selectedSet);

        // A create that would be refused for missing configurations is refused here,
        // before the first write, rather than after everything was written and then
        // rolled back.
        if (!isMerge && !transaction.allowIncomplete) {
            preScanForMissingReferences(Paths.get(targetDirPath), transaction);
        }

        // Connections are global, and the configs about to be imported reference them
        // by name — so they land first, and never over a live one. They also go before
        // the snippets: a connection being withdrawn fails the import with 409, and
        // that must happen before a merge updates a live snippet, which running
        // conversations would use until the rollback restored it.
        int connectionsNotImported = importConnections(Paths.get(targetDirPath), transaction);

        // Import snippets (global resources, not workflow-embedded). They are
        // recorded on the transaction like everything else — a snippet this import
        // created is just as much an orphan as a workflow when a later resource
        // blows up.
        importSnippets(Paths.get(targetDirPath), isMerge, selectedSet, transaction);

        URI lastAgentUri = null;
        // The generation of the agent version a merge wrote, so a script can verify
        // what
        // the declaration did without a second call.
        Integer writtenGeneration = null;
        int schedulesNotImported = 0;
        for (var agentFilePath : singleAgentFileIn(Paths.get(targetDirPath))) {
            try {
                String agentOriginId = extractIdFromAgentFilename(agentFilePath);
                String agentFileString = readFile(agentFilePath);

                // Normalize legacy eddi:// URIs from v5 ZIP exports to v6 canonical form
                agentFileString = normalizeLegacyUris(agentFileString);
                // Normalize legacy ${eddivault:...} → ${vault:...}
                agentFileString = normalizeVaultReferences(agentFileString);

                AgentConfiguration agentConfig = jsonSerialization.deserialize(agentFileString, AgentConfiguration.class);

                // Validated before anything was written: validateAgentFiles, above.

                // Each distinct workflow once. The first pass repoints every occurrence of
                // a URI, so a repeated one used to be imported again for nothing — a full
                // copy of the workflow and all its extensions per repetition, left behind
                // as orphans no agent names. "Distinct" is by resource id and version:
                // two spellings of one URI name the same archive directory.
                agentConfig.setWorkflows(sameSpellingPerResource(agentConfig.getWorkflows()));
                new LinkedHashSet<>(agentConfig.getWorkflows())
                        .forEach(workflowUri -> parseWorkflow(targetDirPath, workflowUri, agentConfig, isMerge, selectedSet, transaction));
                // Every workflow has been read: refuse an archive that names configs it
                // does not contain, unless the caller asked for an incomplete agent.
                requireCompleteArchive(transaction);

                URI newAgentUri;
                if (isMerge && isSelected(selectedSet, agentOriginId)) {
                    // Looked up before the write: afterwards a newly created agent could match.
                    URI matched = findLocalUriByOriginId(agentOriginId);
                    newAgentUri = createOrUpdateAgent(agentConfig, agentOriginId, compatible, transaction);
                    // Only an update of the matched agent wrote a version the declaration
                    // applies to; a creation (no match) did not.
                    if (sameAgent(matched, newAgentUri)) {
                        writtenGeneration = generationOf(newAgentUri);
                    }
                } else {
                    newAgentUri = createNewAgent(agentConfig, transaction);
                }

                // Schedules carry the agent id they fire, so they can only be written
                // once the agent exists — but before the descriptor bookkeeping, so a
                // failure there still rolls them back.
                schedulesNotImported += importSchedules(Paths.get(targetDirPath), newAgentUri, isMerge, selectedSet,
                        transaction);

                updateDocumentDescriptor(Paths.get(targetDirPath), buildOldAgentUri(agentFilePath), newAgentUri);

                // Set originId on the new agent's descriptor
                setOriginIdOnDescriptor(newAgentUri, agentOriginId);

                lastAgentUri = newAgentUri;
            } catch (IOException e) {
                LOGGER.error(e.getLocalizedMessage(), e);
                throw archiveReadFailure("", e);
            }
        }
        LOGGER.infof("Import complete: lastAgentUri=%s", LogSanitizer.sanitize(String.valueOf(lastAgentUri)));
        if (lastAgentUri != null) {
            // Use manual .header("Location", ...) instead of Response.created(URI)
            // because Response.created() validates the URI scheme and may strip eddi://
            // URIs
            var created = Response.status(Response.Status.CREATED)
                    .header("Location", lastAgentUri.toString());
            if (schedulesNotImported > 0) {
                // selectedResources is one flat list over every preview row, so naming
                // extension ids alone silently deselects every schedule in the archive.
                // A script that restores an agent has no reason to read this instance's
                // log, so the count travels with the answer it gets.
                created.header(HEADER_SCHEDULES_SKIPPED, schedulesNotImported);
            }
            if (writtenGeneration != null) {
                created.header(HEADER_AGENT_COMPATIBLE, compatible);
                created.header(HEADER_AGENT_COMPATIBILITY_GENERATION, writtenGeneration);
            }
            if (connectionsNotImported > 0) {
                // Same reasoning: a connection that already existed, or that this
                // deployment refused, is a decision the caller should learn from the
                // answer rather than from the server log.
                created.header(HEADER_CONNECTIONS_SKIPPED, connectionsNotImported);
            }
            if (transaction.signingTurnedOff != null) {
                // And so is a security setting the import could not carry over.
                created.header(HEADER_SIGNING_TURNED_OFF, transaction.signingTurnedOff.replaceAll("[\\r\\n]+", " "));
            }
            List<String> warnings = transaction.warnings();
            if (!warnings.isEmpty()) {
                // What was dropped, and what was written although it cannot work as it
                // stands: the 201 would otherwise say a hollow agent is fine.
                created.header(HEADER_IMPORT_WARNINGS, warnings.size());
                created.type(MediaType.APPLICATION_JSON).entity(Map.of("resourceUri", lastAgentUri.toString(), "warnings", warnings,
                        "dropped", List.copyOf(transaction.dropped)));
            }
            return created.build();
        }
        // Nothing was imported. Answering 200 with an empty resourceUri is how a
        // whole class of broken archives went unnoticed.
        throw noAgentFileFound();
    }

    /**
     * Refuses an archive whose agent a save would refuse, before the import writes
     * anything — including a merge that an agent-originated call
     * ({@code X-EDDI-Agent-Call}) would use to change an existing agent's oversight
     * ({@link #requireNoAgentOriginatedOversightChange}). An invalid HITL config,
     * Dream setting, continuation, presentation block, {@code healthConfig} or (on
     * a merge) {@code ratingConfig} used to be caught only when the agent was
     * created, after its workflows, extensions and the global snippets and
     * connections had landed, and surfaced as a 500 rather than a 400. The health
     * checks refuse only what no released build's save accepted: the field shipped
     * together with its validator. The exception is an export from a pre-release
     * build whose {@code externalRefs} name an identifier-like property (such as
     * {@code email}, {@code userId} or {@code customer_no}) without
     * {@code hashRefs}: the identifier-name list was widened before any release
     * carried the field, and such an archive is refused with a 400 naming the
     * reference.
     */
    private void validateAgentFiles(Path archiveRoot, boolean isMerge, Set<String> selectedSet) throws IOException {
        for (var agentFilePath : singleAgentFileIn(archiveRoot)) {
            String agentFileString = normalizeVaultReferences(normalizeLegacyUris(readFile(agentFilePath)));
            AgentConfiguration agentConfig = jsonSerialization.deserialize(agentFileString, AgentConfiguration.class);
            HitlConfigValidation.validate(agentConfig.getHitlConfig());
            AgentStore.validateContinuation(agentConfig);
            HealthConfigValidator.validate(agentConfig);
            String agentOriginId = extractIdFromAgentFilename(agentFilePath);
            if (!isMerge || isSelected(selectedSet, agentOriginId)) {
                // Every setting the agent write refuses (AgentStore.validateSettings —
                // the presentation blocks too), refused here before a live snippet or
                // connection is written. The rewritten workflow list is checked at the
                // write itself.
                AgentStore.validateSettings(agentConfig);
            }
            if (isMerge && isSelected(selectedSet, agentOriginId)) {
                // The merge path ends in RestAgentStore.updateAgent, which refuses an
                // invalid ratingConfig as well.
                RatingConfigValidator.validate(agentConfig);
                requireNoAgentOriginatedOversightChange(agentConfig, agentOriginId);
                requireMayMergeChannels(agentConfig, agentOriginId);
            }
        }
    }

    /** Whether both URIs name the same agent, whatever their versions. */
    private static boolean sameAgent(URI a, URI b) {
        if (a == null || b == null) {
            return false;
        }
        IResourceId left = RestUtilities.extractResourceId(a);
        IResourceId right = RestUtilities.extractResourceId(b);
        return left != null && right != null && left.getId() != null && left.getId().equals(right.getId());
    }

    /**
     * The compatibility generation of the agent version at {@code agentUri}, or
     * null when it cannot be read — reporting it is best effort and never fails the
     * import.
     */
    private Integer generationOf(URI agentUri) {
        try {
            IResourceId id = RestUtilities.extractResourceId(agentUri);
            if (id == null) {
                return null;
            }
            IResourceStore<AgentConfiguration> store = resolveStore(IAgentStore.class);
            AgentConfiguration written = store.read(id.getId(), id.getVersion());
            return written != null ? written.getCompatibilityGeneration() : null;
        } catch (Exception e) {
            LOGGER.debugf("Could not read back the generation of %s: %s", LogSanitizer.sanitize(String.valueOf(agentUri)),
                    LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * The workflow list with every URI spelled as the first one naming the same id
     * and version. Deduplicating by the URI text kept two spellings of one workflow
     * apart (a different authority, an extra query parameter), and each was then
     * imported in full — workflow and extensions — from the one archive directory
     * both resolve to.
     */
    static List<URI> sameSpellingPerResource(List<URI> workflowUris) {
        if (workflowUris == null) {
            return null;
        }
        Map<String, URI> firstSpelling = new HashMap<>();
        List<URI> canonical = new ArrayList<>(workflowUris.size());
        for (URI uri : workflowUris) {
            IResourceId resourceId = uri == null ? null : RestUtilities.extractResourceId(uri);
            canonical.add(resourceId == null || resourceId.getId() == null
                    ? uri
                    : firstSpelling.computeIfAbsent(resourceId.getId() + "?version=" + resourceId.getVersion(), key -> uri));
        }
        return canonical;
    }

    private URI buildOldAgentUri(Path agentPath) {
        String agentPathString = agentPath.toString();
        String oldAgentId = agentPathString.substring(agentPathString.lastIndexOf(File.separator) + 1,
                agentPathString.lastIndexOf(agentFileEndingOf(agentPath)));

        return URI.create(IRestAgentStore.resourceURI + oldAgentId + IRestAgentStore.versionQueryParam + "1");
    }

    private void parseWorkflow(String targetDirPath, URI workflowUri, AgentConfiguration agentConfig, boolean isMerge,
                               Set<String> selectedSet, ImportTransaction transaction) {
        try {
            IResourceId workflowResourceId = RestUtilities.extractResourceId(workflowUri);
            if (workflowResourceId == null) {
                return;
            }
            String workflowId = workflowResourceId.getId();
            String workflowVersion = String.valueOf(workflowResourceId.getVersion());

            var dir = Paths.get(FileUtilities.buildPath(targetDirPath, workflowId, workflowVersion));
            boolean[] imported = {false};
            requireOneWorkflowDocument(dir, workflowId, workflowVersion);
            try (var directoryStream = Files.newDirectoryStream(dir,
                    wfFilePath -> wfFilePath.toString().endsWith(".workflow.json") || wfFilePath.toString().endsWith(".package.json"))) {
                directoryStream.forEach(workflowFilePath -> {
                    imported[0] = true;
                    try {
                        Path workflowPath = workflowFilePath.getParent();
                        String workflowFileString = readFile(workflowFilePath);

                        // A workflow that still names its LLM step by the 5.x authority was
                        // exported by 5.x: its LLM documents get the 5.x defaults carried
                        // over (JSON mode, tools off). Decided before the URIs are normalized.
                        Set<String> v5LlmUris = legacyLlmUris(workflowFileString);

                        // Normalize legacy eddi:// URIs from v5 ZIP exports to v6 canonical form
                        workflowFileString = normalizeLegacyUris(workflowFileString);
                        // Normalize legacy ${eddivault:...} → ${vault:...}
                        workflowFileString = normalizeVaultReferences(workflowFileString);

                        // A selective archive names configs it does not carry. A merge
                        // answers those from this deployment's own copy and needs the
                        // reference to do it, so this only ever runs on a create — where
                        // there is nothing to answer them with.
                        if (!isMerge) {
                            workflowFileString = withoutUnresolvableReferences(workflowFileString, workflowPath, transaction);
                        }

                        // loading old resources, creating/updating them,
                        // updating document descriptor and replacing references in workflow config

                        // ... for parsers, read first and written last. A parser
                        // document carries its own dictionary references, so those
                        // dictionaries have to be discovered before the dictionary pass
                        // and repointed before the parser that names them is written.
                        List<URI> parserUris = carriedParserUris(workflowFileString, workflowPath);
                        List<ParserConfiguration> parserConfigs = readResources(parserUris, workflowPath, PARSER_EXT, ParserConfiguration.class,
                                isMerge);
                        // A create has no local copy to answer a dictionary a carried parser
                        // document names and the archive left out; the parser task merges the
                        // document's extensions at deploy time, so it is recorded like a
                        // workflow step's own missing reference (refused without allowIncomplete).
                        if (!isMerge) {
                            dropUnresolvableParserEntries(parserConfigs, parserUris, workflowPath, transaction);
                        }

                        // ... for dictionaries, named by the workflow's own steps or by
                        // one of those parser documents. One only a parser document names
                        // is imported when the archive carries it. A selective export may
                        // have left it out: a merge keeps the parser naming it (answered by
                        // this deployment's own copy); a create has already dropped and
                        // recorded the entry above.
                        List<URI> dictionaryUris = withCarried(extractResourcesUris(workflowFileString, DICTIONARY_URI_PATTERN),
                                extractResourcesUris(serializeForScan(parserConfigs), DICTIONARY_URI_PATTERN),
                                DICTIONARY_EXT, workflowPath);
                        List<URI> newDictionaryUris = createOrUpdateResources(
                                readResources(dictionaryUris, workflowPath, DICTIONARY_EXT, DictionaryConfiguration.class, isMerge),
                                dictionaryUris, isMerge,
                                selectedSet, this::createNewDictionaries, this::updateDictionary, transaction);

                        updateDocumentDescriptor(workflowPath, dictionaryUris, newDictionaryUris);
                        workflowFileString = replaceURIs(workflowFileString, dictionaryUris, newDictionaryUris);
                        parserConfigs = repointReferences(parserConfigs, dictionaryUris, newDictionaryUris);

                        List<URI> newParserUris = createOrUpdateResources(parserConfigs, parserUris, isMerge,
                                selectedSet, this::createNewParsers, this::updateParser, transaction);

                        updateDocumentDescriptor(workflowPath, parserUris, newParserUris);
                        workflowFileString = replaceURIs(workflowFileString, parserUris, newParserUris);

                        // ... for behavior
                        List<URI> behaviorUris = extractResourcesUris(workflowFileString, BEHAVIOR_URI_PATTERN);
                        List<URI> newBehaviorUris = createOrUpdateResources(
                                readResources(behaviorUris, workflowPath, BEHAVIOR_EXT, RuleSetConfiguration.class, isMerge),
                                behaviorUris, isMerge,
                                selectedSet, this::createNewBehaviors, this::updateBehavior, transaction);

                        updateDocumentDescriptor(workflowPath, behaviorUris, newBehaviorUris);
                        workflowFileString = replaceURIs(workflowFileString, behaviorUris, newBehaviorUris);

                        // ... for http calls
                        List<URI> httpCallsUris = extractResourcesUris(workflowFileString, HTTPCALLS_URI_PATTERN);
                        List<URI> newApiCallsUris = createOrUpdateResources(
                                readResources(httpCallsUris, workflowPath, HTTPCALLS_EXT, ApiCallsConfiguration.class, isMerge),
                                httpCallsUris, isMerge,
                                selectedSet, this::createNewApiCalls, this::updateApiCalls, transaction);

                        updateDocumentDescriptor(workflowPath, httpCallsUris, newApiCallsUris);
                        workflowFileString = replaceURIs(workflowFileString, httpCallsUris, newApiCallsUris);

                        // ... for langchain
                        List<URI> langchainUris = extractResourcesUris(workflowFileString, LANGCHAIN_URI_PATTERN);
                        List<URI> newLangchainUris = createOrUpdateResources(
                                readResources(langchainUris, workflowPath, LLM_EXT, LlmConfiguration.class, isMerge, v5LlmUris), langchainUris,
                                isMerge, selectedSet,
                                this::createNewLlm, this::updateLangchain, transaction);

                        updateDocumentDescriptor(workflowPath, langchainUris, newLangchainUris);
                        workflowFileString = replaceURIs(workflowFileString, langchainUris, newLangchainUris);

                        // ... for property
                        List<URI> propertyUris = extractResourcesUris(workflowFileString, PROPERTY_URI_PATTERN);
                        List<URI> newPropertyUris = createOrUpdateResources(
                                readResources(propertyUris, workflowPath, PROPERTY_EXT, PropertySetterConfiguration.class, isMerge),
                                propertyUris, isMerge,
                                selectedSet, this::createNewProperties, this::updateProperty, transaction);

                        updateDocumentDescriptor(workflowPath, propertyUris, newPropertyUris);
                        workflowFileString = replaceURIs(workflowFileString, propertyUris, newPropertyUris);

                        // ... for output
                        List<URI> outputUris = extractResourcesUris(workflowFileString, OUTPUT_URI_PATTERN);
                        List<URI> newOutputUris = createOrUpdateResources(
                                readResources(outputUris, workflowPath, OUTPUT_EXT, OutputConfigurationSet.class, isMerge), outputUris,
                                isMerge, selectedSet,
                                this::createNewOutputs, this::updateOutput, transaction);

                        updateDocumentDescriptor(workflowPath, outputUris, newOutputUris);
                        workflowFileString = replaceURIs(workflowFileString, outputUris, newOutputUris);

                        // ... for mcp calls
                        List<URI> mcpCallsUris = extractResourcesUris(workflowFileString, MCPCALLS_URI_PATTERN);
                        List<URI> newMcpCallsUris = createOrUpdateResources(
                                readResources(mcpCallsUris, workflowPath, MCPCALLS_EXT, McpCallsConfiguration.class, isMerge),
                                mcpCallsUris, isMerge,
                                selectedSet, this::createNewMcpCalls, this::updateMcpCalls, transaction);

                        updateDocumentDescriptor(workflowPath, mcpCallsUris, newMcpCallsUris);
                        workflowFileString = replaceURIs(workflowFileString, mcpCallsUris, newMcpCallsUris);

                        // ... for rag
                        List<URI> ragUris = extractResourcesUris(workflowFileString, RAG_URI_PATTERN);
                        List<URI> newRagUris = createOrUpdateResources(
                                readResources(ragUris, workflowPath, RAG_EXT, RagConfiguration.class, isMerge), ragUris, isMerge,
                                selectedSet,
                                this::createNewRags, this::updateRag, transaction);

                        updateDocumentDescriptor(workflowPath, ragUris, newRagUris);
                        workflowFileString = replaceURIs(workflowFileString, ragUris, newRagUris);

                        // creating updated workflow and replacing references in Agent config
                        URI newWorkflowUri;
                        if (isMerge && isSelected(selectedSet, workflowId)) {
                            newWorkflowUri = createOrUpdateWorkflow(workflowFileString, workflowId, transaction);
                        } else {
                            newWorkflowUri = createNewWorkflow(workflowFileString, transaction);
                        }

                        // Set originId on the workflow's descriptor
                        setOriginIdOnDescriptor(newWorkflowUri, workflowId);

                        updateDocumentDescriptor(workflowPath, workflowUri, newWorkflowUri);
                        agentConfig.setWorkflows(agentConfig.getWorkflows().stream().map(uri -> uri.equals(workflowUri) ? newWorkflowUri : uri)
                                .collect(Collectors.toList()));

                    } catch (IOException | CallbackMatcher.CallbackMatcherException e) {
                        LOGGER.error(e.getLocalizedMessage(), e);
                        throw archiveReadFailure("", e);
                    }
                });

            }
            if (!imported[0]) {
                // A workflow directory without a workflow document used to leave the
                // agent naming the archive's workflow URI as it was — stored without the
                // check RestAgentStore applies, so an archive could attach an existing
                // workflow of this deployment that the caller cannot read.
                throw badArchive("the archive has a directory for workflow " + workflowId + " v" + workflowVersion
                        + " but no workflow document in it");
            }

        } catch (IOException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw archiveReadFailure("", e);
        }
    }

    /**
     * Refuses a workflow directory holding more than one workflow document. Every
     * document in it used to be imported in turn, with all its extensions, although
     * only one could ever be the workflow the agent names: a handful of tiny
     * workflow files multiplied one large extension into as many stored copies.
     */
    private void requireOneWorkflowDocument(Path dir, String workflowId, String workflowVersion) throws IOException {
        int documents = 0;
        try (var directoryStream = Files.newDirectoryStream(dir,
                wfFilePath -> wfFilePath.toString().endsWith(".workflow.json") || wfFilePath.toString().endsWith(".package.json"))) {
            var documentPaths = directoryStream.iterator();
            while (documentPaths.hasNext()) {
                documentPaths.next();
                documents++;
            }
        }
        if (documents > 1) {
            throw badArchive("the archive has " + documents + " workflow documents for workflow " + workflowId + " v"
                    + workflowVersion + "; a workflow directory holds one");
        }
    }

    // ==================== Create or Update Logic ====================

    @FunctionalInterface
    private interface ResourceCreator<T> {
        List<URI> create(List<T> configs, ImportTransaction transaction);
    }

    @FunctionalInterface
    private interface ResourceUpdater<T> {
        URI update(T config, String localId, Integer localVersion, ImportTransaction transaction);
    }

    /**
     * Writes each distinct document once. Two references that resolve to the same
     * archive file — the file is named by id alone, so {@code ?version=1} and
     * {@code ?version=2} of one id are the same document — decode to one object
     * ({@link #readResources}); every reference to it is answered with the one
     * resource written for it. Writing it once per reference let a workflow of
     * version aliases multiply one archived file into as many stored copies.
     */
    private <T> List<URI> createOrUpdateResources(List<T> configs, List<URI> originUris, boolean isMerge, Set<String> selectedSet,
                                                  ResourceCreator<T> creator, ResourceUpdater<T> updater, ImportTransaction transaction) {
        Map<T, Integer> slotOf = new IdentityHashMap<>();
        int[] slots = new int[configs.size()];
        List<T> distinctConfigs = new ArrayList<>();
        List<URI> distinctOrigins = new ArrayList<>();
        for (int i = 0; i < configs.size(); i++) {
            T config = configs.get(i);
            Integer slot = config == null ? null : slotOf.get(config);
            if (slot == null) {
                slot = distinctConfigs.size();
                if (config != null) {
                    slotOf.put(config, slot);
                }
                distinctConfigs.add(config);
                distinctOrigins.add(i < originUris.size() ? originUris.get(i) : null);
            }
            slots[i] = slot;
        }
        List<URI> written = createOrUpdateDistinct(distinctConfigs, distinctOrigins, isMerge, selectedSet, creator, updater, transaction);
        if (distinctConfigs.size() == configs.size()) {
            return written;
        }
        List<URI> perReference = new ArrayList<>(configs.size());
        for (int slot : slots) {
            if (slot < written.size()) {
                perReference.add(written.get(slot));
            }
        }
        return perReference;
    }

    private <T> List<URI> createOrUpdateDistinct(List<T> configs, List<URI> originUris, boolean isMerge, Set<String> selectedSet,
                                                 ResourceCreator<T> creator, ResourceUpdater<T> updater, ImportTransaction transaction) {

        if (!isMerge) {
            // Original behavior: create everything new
            List<URI> newUris = creator.create(configs, transaction);
            // Set originId on each newly created resource
            for (int i = 0; i < originUris.size() && i < newUris.size(); i++) {
                IResourceId origId = RestUtilities.extractResourceId(originUris.get(i));
                if (origId != null) {
                    setOriginIdOnDescriptor(newUris.get(i), origId.getId());
                }
            }
            return newUris;
        }

        // Merge strategy: check each resource for existing local copy
        List<URI> resultUris = new ArrayList<>();
        for (int i = 0; i < configs.size(); i++) {
            T config = configs.get(i);
            IResourceId origResId = RestUtilities.extractResourceId(originUris.get(i));
            if (origResId == null) {
                resultUris.add(originUris.get(i));
                continue;
            }

            String originId = origResId.getId();
            // Either the caller excluded it, or the archive simply does not carry it
            // (config == null, see readResource) — a selective export writes exactly
            // that. Both mean the same thing here: keep the local copy, write nothing.
            if (config == null || !isSelected(selectedSet, originId)) {
                URI existingUri = findLocalUriByOriginId(originId);
                if (existingUri == null) {
                    // There is nothing to keep. Adding originUris.get(i) — the URI as
                    // it appeared in the SOURCE deployment — stored a workflow step
                    // pointing at a resource id that does not exist here, and the
                    // failure only surfaced later, at deployment or first turn.
                    throw new BadRequestException("The imported workflow references resource '" + originId
                            + "', which this import does not write — "
                            + (config == null
                                    ? "the archive does not carry it"
                                    : "it was left out of selectedResources")
                            + " — and this deployment has no copy of it to answer the reference with."
                            + " Include it in the import, or remove its step from the workflow.");
                }
                resultUris.add(existingUri);
                continue;
            }

            // Try to find existing local resource
            URI existingUri = findLocalUriByOriginId(originId);
            if (existingUri != null) {
                // Update existing
                IResourceId localResId = RestUtilities.extractResourceId(existingUri);
                if (localResId != null) {
                    URI updatedUri = updater.update(config, localResId.getId(), localResId.getVersion(), transaction);
                    setOriginIdOnDescriptor(updatedUri, originId);
                    resultUris.add(updatedUri);
                    continue;
                }
            }

            // No existing resource found — create new
            List<URI> created = creator.create(List.of(config), transaction);
            if (!created.isEmpty()) {
                setOriginIdOnDescriptor(created.getFirst(), originId);
                resultUris.add(created.getFirst());
            }
        }
        return resultUris;
    }

    private URI findLocalUriByOriginId(String originId) {
        try {
            // Try by originId first (standard merge path)
            DocumentDescriptor existing = firstMergeTarget(documentDescriptorStore.findByOriginId(originId));
            if (existing != null) {
                return existing.getResource();
            }
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            LOGGER.debug("Could not look up origin ID " + originId + ": " + e.getMessage());
        }

        // Fallback: try by resource ID directly (handles export→re-import round-trip
        // where the exported filename IS the resource ID, not the original originId)
        try {
            IResourceId currentId = documentDescriptorStore.getCurrentResourceId(originId);
            if (currentId != null) {
                DocumentDescriptor desc = documentDescriptorStore.readDescriptor(currentId.getId(), currentId.getVersion());
                if (isMergeTarget(desc)) {
                    return desc.getResource();
                }
            }
        } catch (IResourceStore.ResourceNotFoundException | IResourceStore.ResourceStoreException e) {
            LOGGER.debugf("Fallback resource ID lookup for '%s' not found: %s", originId, e.getMessage());
        }
        return null;
    }

    /**
     * The first descriptor of {@code candidates} a merge may write into, or
     * {@code null}.
     */
    private DocumentDescriptor firstMergeTarget(List<DocumentDescriptor> candidates) {
        if (candidates == null) {
            return null;
        }
        return candidates.stream().filter(this::isMergeTarget).findFirst().orElse(null);
    }

    /**
     * Whether a local resource found by its origin id (or by its own id) may be the
     * one a merge import updates.
     * <p>
     * The lookup itself is deployment-wide — {@code originId} is whatever id the
     * exporting instance gave the resource, and every workspace that imported the
     * same archive carries it. With workspaces enforced, matching on it alone made
     * a merge into one workspace resolve another workspace's copy and overwrite it,
     * or fail on that workspace's access check (review finding). So a candidate
     * must be one the importer may edit, and — when the importer is writing into a
     * definite space — one that lives in that space. A resource from before
     * ownership stamping (no space) is judged by the access check alone. With
     * enforcement off every caller already sees and edits everything, so nothing
     * changes there.
     */
    boolean isMergeTarget(DocumentDescriptor descriptor) {
        // A deleted resource keeps a descriptor flagged deleted, and its store refuses
        // to read it: matched as a target, the merge failed with 500 ("could not be
        // read before updating it") after touching other resources, and the preview
        // promised an update that cannot happen. It is no target; the archive's copy
        // is created anew, as the originId lookup already does.
        if (descriptor == null || descriptor.isDeleted()) {
            return false;
        }
        WorkspaceSettings settings = resourceAccessGuard != null ? resourceAccessGuard.settings() : null;
        if (settings == null || !settings.isEnforcing()) {
            return true;
        }
        if (!resourceAccessGuard.canAccess(descriptor, AccessLevel.EDIT)) {
            return false;
        }
        String targetSpace = spaceContext != null ? spaceContext.defaultWriteSpace() : null;
        String space = descriptor.getSpaceId();
        return targetSpace == null || space == null || space.isBlank() || targetSpace.equals(space);
    }

    /**
     * Refuses (403) a merge import carrying {@code X-EDDI-Agent-Call} whose agent
     * would replace an existing agent's {@code hitlConfig.oversight} with a
     * different one. The merge's agent write goes through
     * {@code RestAgentStore.updateAgent}, which refuses it too, but only after the
     * workflows and extensions were written; checked here, nothing is. An archive
     * agent with no local match is created as a new agent and is not checked.
     */
    void requireNoAgentOriginatedOversightChange(AgentConfiguration incoming, String agentOriginId) {
        if (oversightGuard == null || !oversightGuard.isAgentOriginated()) {
            return;
        }
        URI existingUri = findLocalUriByOriginId(agentOriginId);
        IResourceId localResId = existingUri != null ? RestUtilities.extractResourceId(existingUri) : null;
        if (localResId == null) {
            return;
        }
        IResourceStore<AgentConfiguration> store = resolveStore(IAgentStore.class);
        oversightGuard.requireNoOversightChange(localResId.getId(), incoming, () -> store.read(localResId.getId(), localResId.getVersion()));
    }

    /**
     * Refuses (403) a merge whose agent would change an existing agent's legacy
     * channel connectors for a caller who is no administrator — before anything is
     * written; the agent write refuses it too ({@code RestAgentStore.updateAgent}).
     * Judged on what the merge writes: a credential the export removed is the
     * stored one.
     */
    void requireMayMergeChannels(AgentConfiguration incoming, String agentOriginId) {
        if (legacyChannelAuthorPolicy == null) {
            return;
        }
        URI existingUri = findLocalUriByOriginId(agentOriginId);
        IResourceId localResId = existingUri != null ? RestUtilities.extractResourceId(existingUri) : null;
        if (localResId == null) {
            return; // created as a new agent, without them
        }
        AgentConfiguration stored;
        try {
            IResourceStore<AgentConfiguration> store = resolveStore(IAgentStore.class);
            stored = store.read(localResId.getId(), localResId.getVersion());
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
        legacyChannelAuthorPolicy.requireMayAuthor(ExistingCredentials.keepIn(incoming, stored, jsonSerialization).document(), stored);
    }

    private URI createOrUpdateAgent(AgentConfiguration agentConfiguration, String agentOriginId, boolean compatible,
                                    ImportTransaction transaction) {
        URI existingUri = findLocalUriByOriginId(agentOriginId);
        if (existingUri != null) {
            IResourceId localResId = RestUtilities.extractResourceId(existingUri);
            if (localResId != null) {
                IRestAgentStore restAgentStore = getRestResourceStore(IRestAgentStore.class);
                // The local agent keeps its own identity (updateAgent never takes one from
                // the body), so the archive's signing flag is only carried over when THAT
                // identity can sign. Otherwise the save would be refused and the whole
                // import rolled back over a setting this instance cannot honour.
                var security = agentConfiguration.getSecurity();
                if (security != null && security.isSignInterAgentMessages()) {
                    String problem = restAgentStore.signingKeyProblem(localResId.getId());
                    if (problem != null) {
                        security.setSignInterAgentMessages(false);
                        turnedSigningOff(transaction, problem);
                    }
                }
                // Breaking unless the operator declared the import compatible: an imported
                // configuration comes from elsewhere, and nobody has judged it against the
                // conversations running here until they say so.
                //
                // A failed merge's rollback writes through this same lambda, so it carries
                // the same declaration, and that is what keeps the generations consistent:
                // - breaking import: the aborted version took generation G+1 and the
                // restore takes G+2. Conversations on the original stay pinned to it, as
                // after any breaking save, and the next breaking save cannot share a
                // generation with the aborted version. Reusing G would give the latest
                // version a lower generation than the aborted import's.
                // - compatible import: nothing bumped, so the aborted version and the
                // restore both keep G. Conversations that had already followed onto the
                // aborted version follow on to the restored content; a breaking restore
                // would instead pin them to the aborted import's content.
                // Either way generations never decrease along the version chain.
                boolean signedBefore = signingAudit != null && signsNow(localResId);
                URI updated = updateTracked(IAgentStore.class, IRestAgentStore.resourceURI, localResId.getId(),
                        localResId.getVersion(), agentConfiguration,
                        (id, version, config) -> restAgentStore.updateAgent(id, version, config, compatible),
                        (id, version, config) -> restoreAgent(restAgentStore, id, version, config, compatible), transaction);
                if (signedBefore && (security == null || !security.isSignInterAgentMessages())) {
                    IResourceId written = RestUtilities.extractResourceId(updated);
                    if (written != null) {
                        recordSigningTurnedOff(written.getId(), written.getVersion(), "import-merge");
                    }
                }
                return updated;
            }
        }
        return createNewAgent(agentConfiguration, transaction);
    }

    private URI createOrUpdateWorkflow(String workflowFileString, String workflowOriginId, ImportTransaction transaction)
            throws IOException {
        URI existingUri = findLocalUriByOriginId(workflowOriginId);
        if (existingUri != null) {
            IResourceId localResId = RestUtilities.extractResourceId(existingUri);
            if (localResId != null) {
                WorkflowConfiguration workflowConfig = jsonSerialization.deserialize(workflowFileString, WorkflowConfiguration.class);
                IRestWorkflowStore restWorkflowStore = getRestResourceStore(IRestWorkflowStore.class);
                return updateTracked(IWorkflowStore.class, IRestWorkflowStore.resourceURI, localResId.getId(),
                        localResId.getVersion(), workflowConfig, restWorkflowStore::updateWorkflow, transaction);
            }
        }
        return createNewWorkflow(workflowFileString, transaction);
    }

    /**
     * A failed merge's write-back of the agent. The merge may have committed a
     * higher {@code minimumSignatureAlgorithm}, which no save lowers, and the
     * previous document signs with a key below it: replayed as it was, the store
     * would refuse all of it and leave the archive's content in place. So it goes
     * back with signing off, as the merge itself does when the local key cannot
     * sign.
     */
    private Response restoreAgent(IRestAgentStore restAgentStore, String id, Integer version, AgentConfiguration previous,
                                  boolean compatible) {
        var security = previous.getSecurity();
        boolean turnedOff = false;
        if (security != null && security.isSignInterAgentMessages()) {
            String problem = restAgentStore.signingKeyProblem(id);
            if (problem != null) {
                security.setSignInterAgentMessages(false);
                turnedOff = true;
                LOGGER.warnf("Restoring Agent '%s' after a failed import with signInterAgentMessages OFF: %s Turn it on again once"
                        + " the agent has a usable key.", LogSanitizer.sanitize(id), LogSanitizer.sanitize(problem));
            }
        }
        Response restored = restAgentStore.updateAgent(id, version, previous, compatible);
        if (turnedOff && restored != null && restored.getStatus() == 200) {
            recordSigningTurnedOff(id, version + 1, "import-rollback");
        }
        return restored;
    }

    /**
     * Whether the local agent version a merge is about to replace signs. True when
     * it cannot be read: the record is then written rather than lost.
     */
    private boolean signsNow(IResourceId agent) {
        try {
            IResourceStore<AgentConfiguration> store = resolveStore(IAgentStore.class);
            AgentConfiguration current = store.read(agent.getId(), agent.getVersion());
            return current != null && current.getSecurity() != null && current.getSecurity().isSignInterAgentMessages();
        } catch (Exception e) {
            LOGGER.debugf("Could not read agent %s before the merge: %s", LogSanitizer.sanitize(agent.getId()),
                    LogSanitizer.sanitize(e.getMessage()));
            return true;
        }
    }

    /**
     * An entry in the audit ledger's record of administrative actions: from this
     * version on the agent's audit entries carry no signature, and without this a
     * later reader could not tell that from an agent that never signed.
     */
    private void recordSigningTurnedOff(String agentId, Integer version, String cause) {
        if (signingAudit != null) {
            signingAudit.record("SIGNING_OFF", "/agentstore/agents/" + agentId, Map.of(), "RestImportService#" + cause, 200,
                    IRestAgentStore.resourceURI + agentId + "?version=" + version, null);
        }
    }

    /** An {@code IRest*Store} update, e.g. {@code IRestAgentStore::updateAgent}. */
    @FunctionalInterface
    private interface RestUpdate<T> {
        Response update(String id, Integer version, T document);
    }

    /**
     * Updates a resource that already exists here during a merge, and records on
     * the transaction how to put it back.
     * <p>
     * A merge writes into live resources. When a later write failed, the rollback
     * used to delete what the import had created and leave every update in place,
     * so a failed merge left the target agent half-promoted: its workflows and
     * extensions already carried the archive's content while the agent itself - the
     * last write - still pointed at the old versions. The compensation writes the
     * pre-import content back as a new version through the same REST bean, so
     * validation, capability registration and cache invalidation run exactly as on
     * the way in, and history is only ever appended to. (httpcalls restore through
     * a write that skips only the save-time batch checks; see
     * {@link #updateApiCalls}.)
     *
     * <p>
     * One resource can be updated more than once by a single merge — two workflows
     * sharing a dictionary or an LLM config each carry it, and each merges it. Only
     * the <em>first</em> update snapshots: the second one's "previous" is the
     * archive's own content, and restoring that would leave the import in place.
     * Later updates only move the version the single compensation restores over,
     * which is read when the compensation runs.
     * <p>
     * A first update whose pre-import content cannot be read is not attempted: it
     * would land with nothing to restore, so a later failure would leave exactly
     * this resource half-promoted. The merge fails instead, and the transaction's
     * rollback undoes what it had already written. An unreadable descriptor does
     * not stop it - the content still restores, only the descriptor's name and
     * origin id stay as the merge left them, which is logged.
     *
     * <p>
     * Where the archive has only the export placeholder of a credential, the value
     * stored here stays ({@link ExistingCredentials}).
     *
     * <p>
     * A store that refuses the update - a dictionary whose regular expression does
     * not compile, httpcalls over this deployment's batch ceiling - fails the merge
     * with the store's own answer. The resource exists here, so creating it instead
     * stored the refused document unvalidated as a second resource with the same
     * origin id, and pointed the workflow at the copy.
     *
     * @return the URI of the version the update produced, never {@code null}
     * @throws IllegalStateException
     *             when the resource's current content cannot be read before its
     *             first update in this merge
     * @throws WebApplicationException
     *             carrying the store's response when it did not answer 200, or a
     *             500 when it answered nothing or a status that is not an error
     */
    private <T> URI updateTracked(Class<?> storeClass, String resourceUri, String localId, Integer localVersion, T document,
                                  RestUpdate<T> restUpdate, ImportTransaction transaction) {
        return updateTracked(storeClass, resourceUri, localId, localVersion, document, restUpdate, restUpdate, transaction);
    }

    /**
     * {@link #updateTracked} with a separate write for the compensation, for a
     * store whose save-time checks can refuse content it already holds — see
     * {@link #updateApiCalls}.
     */
    private <T> URI updateTracked(Class<?> storeClass, String resourceUri, String localId, Integer localVersion, T imported,
                                  RestUpdate<T> restUpdate, RestUpdate<T> restoreUpdate, ImportTransaction transaction) {
        ImportTransaction.TrackedUpdate tracked = transaction.trackedUpdate(storeClass, localId);
        T previous = null;
        DocumentDescriptor previousDescriptor = null;
        if (tracked == null) {
            previous = readForRollback(storeClass, localId, localVersion);
            requireRestorable(previous, localId);
        }
        // Before the checks below, which have to see what is written. A later update of
        // the same resource takes the credentials from the original as well.
        @SuppressWarnings("unchecked")
        T existing = tracked == null ? previous : (T) tracked.original;
        var kept = ExistingCredentials.keepIn(imported, existing, jsonSerialization);
        T document = kept.document();
        if (tracked == null) {
            if (llmProviderAuthorPolicy != null) {
                // Same reasoning for restricted LLM settings: an editor may replace an
                // administrator's Bedrock config (removing it is allowed), but writing it
                // back over the import's version is a restricted setting the import's
                // version does not carry. Refuse before the first write, while nothing
                // needs rolling back.
                llmProviderAuthorPolicy.requireMayAuthor(previous, document, "existing (restorable) " + localId);
            }
            previousDescriptor = readCurrentDescriptorForRollback(localId);
            if (previousDescriptor == null) {
                LOGGER.warnf("Merge updates %s '%s' without a readable descriptor; a failed import restores its content but not its name",
                        storeClass.getSimpleName(), LogSanitizer.sanitize(localId));
            }
        }

        if (tracked != null && llmProviderAuthorPolicy != null) {
            // A later write of the same resource: the rollback writes the ORIGINAL back
            // over this one, so it must be restorable over this document too.
            llmProviderAuthorPolicy.requireMayAuthor(tracked.original, document, "existing (restorable) " + localId);
        }

        Response response = restUpdate.update(localId, localVersion, document);
        if (response == null || response.getStatus() != 200) {
            throw refusedUpdate(storeClass, localId, response);
        }
        // Only for a write the store took: a refused snippet update costs that snippet
        // alone and the import goes on. Without the version: one merge can update a
        // resource twice, and that is still one document to repair.
        transaction.addFindings(UpgradeExecutor.validatorFindings(document));
        transaction.addFindings(ImportRedactedPlaceholders.labelled(kept.findings(), resourceUri + localId));
        transaction.addFindings(redactedPlaceholders(document, Set.of(), resourceUri + localId));
        int newVersion = localVersion + 1;
        if (tracked != null) {
            tracked.latestImportedVersion = newVersion;
        } else {
            var update = transaction.recordTrackedUpdate(storeClass, localId, newVersion, previous);
            T original = previous;
            DocumentDescriptor originalDescriptor = previousDescriptor;
            transaction.recordCompensation(() -> restorePreviousVersion(storeClass, resourceUri, localId,
                    update.latestImportedVersion, original, originalDescriptor, restoreUpdate));
        }
        return URI.create(resourceUri + localId + IRestVersionInfo.versionQueryParam + newVersion);
    }

    /**
     * Refuses a merge update whose compensation could not run: it writes
     * {@code previous} back through the same REST store, which applies these checks
     * on the way in. Refused now, before anything is written, rather than leaving a
     * rollback that fails.
     */
    // Visible for testing
    void requireRestorable(Object previous, String localId) {
        if (callerTokenAuthorPolicy != null) {
            // The store refuses ${caller:token} from a non-author.
            callerTokenAuthorPolicy.requireMayRestore(previous, "resource '" + localId + "'");
        }
        if (callerTokenChainPolicy != null) {
            // The same for a workflow or agent that RUNS such a configuration: the
            // stores refuse writing it back for a non-author (CallerTokenChainPolicy).
            callerTokenChainPolicy.requireMayRestore(previous, "resource '" + localId + "'");
        }
        if (vaultReferencePlacementGuard != null) {
            // A stored document that breaks the vault-reference placement rule.
            vaultReferencePlacementGuard.requireNone(previous);
        }
        if (sourceConnectionAccess != null && previous instanceof RagConfiguration previousRag) {
            // A knowledge base whose sources name a connection the importer may not
            // use: RestRagStore.updateRag would refuse writing it back, and the failed
            // import would leave the merged version and its schedules in place.
            sourceConnectionAccess.requireMayUseAll(previousRag);
        }
        if (previous instanceof RagConfiguration previousRag) {
            // Only its owner may write an OWNER knowledge base back.
            ownerGuard.requireOwner(previousRag);
        }
    }

    private static WebApplicationException refusedUpdate(Class<?> storeClass, String localId, Response response) {
        // No consequence in the message: a refusal fails an agent import but costs a
        // snippet only itself, and the caller decides which.
        String message = "Merge update refused: " + storeClass.getSimpleName() + " '" + LogSanitizer.sanitize(localId) + "' answered "
                + (response == null ? "nothing" : response.getStatus()) + " and was not updated";
        // Logged here because the client's answer is the store's own, which does not
        // say which resource it refused.
        LOGGER.warn(message);
        // An error answer reaches the client unchanged: its body says what is wrong
        // with the document. A status that is not an error is a broken contract, and
        // must not travel as a success.
        boolean storeRefusal = response != null && response.getStatus() >= 400;
        return new WebApplicationException(message, storeRefusal ? response : Response.serverError().build());
    }

    /**
     * The content a first merge update is about to replace - what its compensation
     * writes back. Never {@code null}: a resource that cannot be read is not
     * updated at all (see {@link #updateTracked}).
     */
    private <T> T readForRollback(Class<?> storeClass, String id, Integer version) {
        T previous;
        try {
            IResourceStore<T> store = resolveStore(storeClass);
            previous = store.read(id, version);
        } catch (Exception e) {
            throw unrestorableUpdate(storeClass, id, version, e);
        }
        if (previous == null) {
            throw unrestorableUpdate(storeClass, id, version, null);
        }
        return previous;
    }

    private static IllegalStateException unrestorableUpdate(Class<?> storeClass, String id, Integer version, Exception cause) {
        // Sanitized here: the import's catch-all logs this message as it is.
        return new IllegalStateException("Merge aborted: " + storeClass.getSimpleName() + " '" + LogSanitizer.sanitize(id) + "' v"
                + version + " could not be read before updating it, so a failed import could not restore it"
                + (cause == null ? "" : " (" + LogSanitizer.sanitize(cause.getMessage()) + ")"), cause);
    }

    private DocumentDescriptor readCurrentDescriptorForRollback(String id) {
        try {
            IResourceId current = documentDescriptorStore.getCurrentResourceId(id);
            return current == null ? null : documentDescriptorStore.readDescriptor(current.getId(), current.getVersion());
        } catch (Exception e) {
            LOGGER.debugf("Could not read the descriptor of '%s' before a merge update: %s", LogSanitizer.sanitize(id),
                    LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Writes {@code previous} back over the version a failed merge produced, then
     * points the descriptor - name, description and originId included, which the
     * merge also rewrote - at the restored version. A resource someone else changed
     * in the meantime is not overwritten: the update is version-checked, the
     * conflict propagates, and the rollback loop logs it.
     */
    private <T> void restorePreviousVersion(Class<?> storeClass, String resourceUri, String id, int importedVersion, T previous,
                                            DocumentDescriptor previousDescriptor, RestUpdate<T> restUpdate) {
        Response response = restUpdate.update(id, importedVersion, previous);
        if (response == null || response.getStatus() != 200) {
            throw new IllegalStateException("restoring " + storeClass.getSimpleName() + " '" + id + "' answered "
                    + (response == null ? "nothing" : response.getStatus()));
        }
        URI restoredUri = URI.create(resourceUri + id + IRestVersionInfo.versionQueryParam + (importedVersion + 1));
        LOGGER.warnf("Import failed - restored %s '%s' to its pre-import content as %s", storeClass.getSimpleName(),
                LogSanitizer.sanitize(id), LogSanitizer.sanitize(restoredUri.toString()));
        if (previousDescriptor == null) {
            return;
        }
        try {
            IResourceId currentDescriptorId = documentDescriptorStore.getCurrentResourceId(id);
            // Only what the merge rewrote goes back. Writing the whole snapshot also put
            // back its owner, grants and visibility, so a sharing change the owner made
            // while the import ran — a revoked grant — was undone by an importer who
            // may only edit the content.
            DocumentDescriptor current = documentDescriptorStore.readDescriptor(currentDescriptorId.getId(),
                    currentDescriptorId.getVersion());
            // An edit that landed after the restore write already published a newer
            // version into this descriptor; pointing it back at the restored version
            // would hide that edit. Only a descriptor at or below the restored version is
            // this rollback's to rewrite.
            IResourceId published = current.getResource() == null ? null : RestUtilities.extractResourceId(current.getResource());
            if (published != null && published.getVersion() != null && published.getVersion() > importedVersion + 1) {
                LOGGER.warnf("Restored %s '%s', but its descriptor already names the newer version %s; left as it is",
                        storeClass.getSimpleName(), LogSanitizer.sanitize(id), published.getVersion());
                // The restored version still gets its change-log row, as advanceDescriptor
                // records a version a later write overtook: the rollback did write it.
                documentDescriptorStore.recordChange(restoredUri, ChangeKind.ROLLBACK);
                return;
            }
            applyRolledBackMetadata(current, restoredUri, previousDescriptor);
            // The restore wrote a new version through the REST bean directly, past
            // DocumentDescriptorFilter, so these writes are its only record. The
            // descriptor moves to the restored version, one version per update, as an
            // update over HTTP moves it: rewritten in place, it stayed behind its
            // resource, and the next edit over HTTP was stored and then answered with an
            // error, because the filter reads the descriptor at the resource's previous
            // version. A merge that left it further behind needs more than one step.
            int restoredVersion = importedVersion + 1;
            if (currentDescriptorId.getVersion() >= restoredVersion) {
                documentDescriptorStore.setDescriptor(currentDescriptorId.getId(), currentDescriptorId.getVersion(), current,
                        ChangeKind.ROLLBACK);
            }
            int firstStep = currentDescriptorId.getVersion();
            for (int version = firstStep; version < restoredVersion; version++) {
                if (version > firstStep) {
                    // Each catch-up step starts from the descriptor as it stands now:
                    // the one read before the loop would put back a sharing grant the
                    // owner revoked between two steps.
                    current = documentDescriptorStore.readDescriptor(currentDescriptorId.getId(), version);
                    applyRolledBackMetadata(current, restoredUri, previousDescriptor);
                }
                // One change-log row for the restore: the steps before the last only
                // catch the descriptor up and record nothing (NONE).
                ChangeKind kind = version == restoredVersion - 1 ? ChangeKind.ROLLBACK : ChangeKind.NONE;
                documentDescriptorStore.updateDescriptor(currentDescriptorId.getId(), version, current, kind);
            }
        } catch (Exception e) {
            LOGGER.warnf("Restored %s '%s' but could not restore its descriptor: %s", storeClass.getSimpleName(),
                    LogSanitizer.sanitize(id), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /** What the merge rewrote on a descriptor - and nothing of its sharing. */
    private static void applyRolledBackMetadata(DocumentDescriptor target, URI restoredUri, DocumentDescriptor previous) {
        target.setResource(restoredUri);
        target.setName(previous.getName());
        target.setDescription(previous.getDescription());
        target.setOriginId(previous.getOriginId());
        target.setSyncedVersion(previous.getSyncedVersion());
    }

    private void setOriginIdOnDescriptor(URI resourceUri, String originId) {
        try {
            IResourceId resourceId = RestUtilities.extractResourceId(resourceUri);
            if (resourceId != null) {
                // Use getCurrentResourceId to find the descriptor's actual version.
                // During merge, the resource may be at v2 but the descriptor still at v1
                // (updateDocumentDescriptor runs later). Reading at the resource version
                // would fail with ResourceNotFoundException.
                IResourceId currentDescId = documentDescriptorStore.getCurrentResourceId(resourceId.getId());
                if (currentDescId != null) {
                    DocumentDescriptor descriptor = documentDescriptorStore.readDescriptor(
                            currentDescId.getId(), currentDescId.getVersion());
                    // The version this import wrote is also the baseline a later sync
                    // measures local edits against — see DocumentDescriptor#getSyncedVersion.
                    Integer written = resourceId.getVersion();
                    if (descriptor != null && (!originId.equals(descriptor.getOriginId())
                            || !Objects.equals(written, descriptor.getSyncedVersion()))) {
                        descriptor.setOriginId(originId);
                        descriptor.setSyncedVersion(written);
                        // NONE: the import's own bookkeeping on a version recorded already.
                        documentDescriptorStore.setDescriptor(
                                currentDescId.getId(), currentDescId.getVersion(), descriptor, ChangeKind.NONE);
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Could not set originId on descriptor for " + resourceUri + ": " + e.getMessage());
        }
    }

    // ==================== Resource Creation ====================
    //
    // All create methods use direct I*Store.create() via CDI instead of going
    // through the IRest*Store layer, because what an import needs is the new id and
    // version, not an HTTP envelope to unwrap again — and because the store call
    // has no JAX-RS filters to run, which is why createResourceDirect writes the
    // DocumentDescriptor itself.
    //
    // NOT because Response.getLocation() is broken for eddi:// URIs. It is not:
    // RestWorkflowStoreCrudTest.duplicateDeepCopyWithParserDictionaries builds a
    // Response.created(eddi://...) with the real JAX-RS RuntimeDelegate and reads
    // the Location back. That claim used to sit here and in four other classes; it
    // was wrong in all five.

    /**
     * Creates a resource directly via CDI store lookup, bypassing the REST layer
     * entirely. Returns the constructed URI for the new resource.
     * <p>
     * Every creation is recorded on the {@link ImportTransaction} so a later
     * failure can delete it again.
     */
    /**
     * Clears what only the server may record. A channel integration's application
     * proof has an unkeyed digest, so an archive must not be able to carry one; an
     * imported binding proves itself at intake
     * ({@code ChannelConnectionCredentials#applicationProven}) instead.
     */
    static void dropServerRecordedFields(Object document) {
        if (document instanceof ChannelIntegrationConfiguration channel) {
            channel.setKeyProof(null);
        }
    }

    private <T> URI createResourceDirect(Class<?> storeClass, T document, String resourceUri, ImportTransaction transaction) {
        // The direct create bypasses the REST stores, so it repeats their refusal of a
        // document carrying the read-redaction marker — for the types whose
        // reads produce it; in an output set the same text is content.
        // Outside the try, like the caller-token check: a refusal must fail (and roll
        // back) the import.
        RedactionMarkerGuard.requireNoneIfRedactedType(document);
        dropServerRecordedFields(document);
        if (vaultReferencePlacementGuard != null) {
            // Outside the try too, like the checks around it.
            vaultReferencePlacementGuard.requireNone(document);
        }
        if (callerTokenAuthorPolicy != null) {
            // Outside the try: a 403 must fail the import (and roll it back), not be
            // reported as a store failure.
            callerTokenAuthorPolicy.requireMayAuthor(document, "imported");
        }
        if (llmProviderAuthorPolicy != null) {
            // A new resource: nothing stored to carry a setting over from.
            llmProviderAuthorPolicy.requireMayAuthor(document, null, "imported");
        }
        try {
            IResourceStore<T> store = resolveStore(storeClass);
            IResourceId resourceId = store.create(document);
            transaction.recordCreated(storeClass, resourceId);
            URI createdUri = RestUtilities.createURI(resourceUri, resourceId.getId(), IRestVersionInfo.versionQueryParam, resourceId.getVersion());
            // After the create, so that the warning names the document to repair.
            transaction.addFindings(redactedPlaceholders(document, Set.of(), createdUri.toString()));

            // Create the DocumentDescriptor that the DocumentDescriptorFilter would
            // normally create on a 201 response. Since we bypass the REST layer,
            // the filter never runs, so we must create it manually — including the
            // ownership stamp, or every imported resource would be unowned.
            documentDescriptorStore.createDescriptor(
                    resourceId.getId(), resourceId.getVersion(),
                    resourceAccessGuard.stampNewDescriptor(createDocumentDescriptor(createdUri)), ChangeKind.IMPORT);

            return createdUri;
        } catch (IResourceStore.ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    /** Looks up a resource store bean by its interface class. */
    @SuppressWarnings("unchecked")
    private <T> IResourceStore<T> resolveStore(Class<?> storeClass) {
        return (IResourceStore<T>) CDI.current().select(storeClass).get();
    }

    /**
     * Records that the agent is written with {@code signInterAgentMessages} off
     * although the archive had it on, and why — for the response header and the
     * log.
     */
    private static void turnedSigningOff(ImportTransaction transaction, String why) {
        transaction.signingTurnedOff = "signInterAgentMessages was turned off: " + why;
        LOGGER.warnf("Import: %s", LogSanitizer.sanitize(transaction.signingTurnedOff));
    }

    private URI createNewAgent(AgentConfiguration agentConfiguration, ImportTransaction transaction) {
        // dynamicOrigin names a conversation on the instance the ZIP came from; the
        // imported agent gets a fresh id and was provisioned by an import, not by
        // create_sub_agent here. (A merge that updates an existing agent goes
        // through RestAgentStore.updateAgent, which keeps the local marker.)
        agentConfiguration.setDynamicOrigin(null);
        // Nor, unless an administrator imports it, a legacy channel connector: like a
        // duplicate, the agent is created without it.
        if (legacyChannelAuthorPolicy != null && legacyChannelAuthorPolicy.dropFromCopy(agentConfiguration)) {
            transaction.addFindings(List.of("The agent was imported without its legacy channel connectors ('channels'): only eddi-admin may "
                    + "import those. Create a channel integration for it instead."));
        }
        // Nor does it keep the archive's identity, which is bound to the agent it was
        // exported from: the private keys are vault entries under THAT agent's id, so
        // the new agent could never sign with them, and every later save of it would
        // be refused for signing with a key it does not hold. It signs once an admin
        // generates it a key of its own and turns signing back on — as a duplicate.
        agentConfiguration.setIdentity(null);
        if (agentConfiguration.getSecurity() != null && agentConfiguration.getSecurity().isSignInterAgentMessages()) {
            agentConfiguration.getSecurity().setSignInterAgentMessages(false);
            turnedSigningOff(transaction, "the imported agent is new and has no signing key yet. Generate one with POST "
                    + "/agentstore/agents/{id}/signing-keys (eddi-admin), then turn signInterAgentMessages on.");
        }
        URI createdAgentUri = createResourceDirect(IAgentStore.class, agentConfiguration, IRestAgentStore.resourceURI, transaction);
        registerCapabilities(createdAgentUri, agentConfiguration);
        return createdAgentUri;
    }

    /**
     * Adds an imported Agent's skills to the capability index.
     *
     * <p>
     * The index has no observer mechanism: it is seeded once at startup and then
     * maintained by explicit {@code register}/{@code unregister} calls from
     * {@code RestAgentStore}. Import creates Agents through the store directly, so
     * without this an imported Agent's skills stayed invisible to
     * {@code capabilityMatch} behaviour rules and to A2A discovery until the node
     * was restarted, with no error to explain it.
     * </p>
     *
     * <p>
     * Best-effort: a discovery index that cannot be updated must not fail an import
     * whose Agent is already written.
     * </p>
     */
    private void registerCapabilities(URI createdAgentUri, AgentConfiguration agentConfiguration) {
        if (createdAgentUri == null || agentConfiguration.getCapabilities() == null || agentConfiguration.getCapabilities().isEmpty()) {
            return;
        }
        try {
            IResourceId resourceId = RestUtilities.extractResourceId(createdAgentUri);
            CDI.current().select(CapabilityRegistryService.class).get().register(resourceId.getId(), agentConfiguration);
        } catch (Exception e) {
            LOGGER.warnf("Imported Agent %s could not be added to the capability registry: %s", createdAgentUri, e.getMessage());
        }
    }

    private URI createNewWorkflow(String workflowFileString, ImportTransaction transaction) throws IOException {
        WorkflowConfiguration workflowConfig = jsonSerialization.deserialize(workflowFileString, WorkflowConfiguration.class);
        // The REST create's reference check, on the decoded workflow about to be
        // stored: a reference this import did not rewrite (a spelling the patterns do
        // not match, a parser document the archive left out) must not name a
        // configuration the caller could not have named through the API.
        WorkflowReferenceAccess.requireAccessToReferences(resourceAccessGuard, workflowConfig);
        ownerGuard.requireMayBind(workflowConfig, Set.of());
        transaction.addFindings(WorkflowConfigSaveValidator.problems(workflowConfig));
        return createResourceDirect(IWorkflowStore.class, workflowConfig, IRestWorkflowStore.resourceURI, transaction);
    }

    /**
     * The archived files behind these references, concatenated for reference
     * scanning. A file that cannot be read contributes nothing — the preview then
     * shows fewer rows, and the import, which reads the same file, reports it.
     */
    private String archivedText(List<URI> uris, String extension, Path workflowPath) {
        StringBuilder text = new StringBuilder();
        // Each file once: the file is named by id, so version aliases of one id
        // appended the same document again for every alias.
        Set<String> scanned = new HashSet<>();
        for (URI uri : uris) {
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            if (resourceId == null || resourceId.getId() == null || !scanned.add(resourceId.getId())) {
                continue;
            }
            try {
                text.append(System.lineSeparator())
                        .append(readFile(createResourcePath(workflowPath, resourceId.getId(), extension)));
            } catch (IOException e) {
                LOGGER.debugf("Could not scan %s for references: %s", LogSanitizer.sanitize(uri.toString()),
                        LogSanitizer.sanitize(e.getMessage()));
            }
        }
        return text.toString();
    }

    /**
     * The parser documents this workflow references <em>and the archive
     * carries</em>.
     * <p>
     * Parser documents only travel since the archive started exporting them; every
     * archive written before that names the document in the parser step's
     * {@code config.uri} and leaves the file out. Those archives must go on
     * importing exactly as they did — the step kept and the reference untouched —
     * rather than failing a merge that has no local copy to answer it with, or
     * losing the parser step on a create. The runtime builds the parser from the
     * step's own {@code extensions}, so that reference was never what made the
     * agent parse.
     */
    private List<URI> carriedParserUris(String workflowFileString, Path workflowPath)
            throws CallbackMatcher.CallbackMatcherException {
        return withCarried(List.of(), extractResourcesUris(workflowFileString, PARSER_URI_PATTERN), PARSER_EXT,
                workflowPath);
    }

    /**
     * {@code required}, followed by those of {@code optional} the archive carries a
     * file for and {@code required} does not already name.
     */
    private List<URI> withCarried(List<URI> required, List<URI> optional, String extension, Path workflowPath) {
        List<URI> uris = new ArrayList<>(required);
        for (URI uri : optional) {
            if (uris.contains(uri)) {
                continue;
            }
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            if (resourceId != null && resourceId.getId() != null
                    && Files.exists(createResourcePath(workflowPath, resourceId.getId(), extension))) {
                uris.add(uri);
            } else {
                LOGGER.debugf("Archive carries no %s for %s - the reference is kept as it is", extension,
                        LogSanitizer.sanitize(uri.toString()));
            }
        }
        return uris;
    }

    /**
     * Every config in the list as one string, for reference scanning only.
     * <p>
     * A parser document's dictionary references live inside its {@code extensions}
     * map, so the only way to find them with the same URI patterns the rest of this
     * class uses is to look at the document as text. A config that could not be
     * read - a merge whose archive left the file out - simply contributes nothing.
     */
    private String serializeForScan(List<?> configs) {
        if (configs == null || configs.isEmpty()) {
            return "";
        }
        StringBuilder scanned = new StringBuilder();
        for (Object config : configs) {
            if (config == null) {
                continue;
            }
            try {
                scanned.append(System.lineSeparator()).append(jsonSerialization.serialize(config));
            } catch (IOException e) {
                LOGGER.warnf("Could not scan a %s for references: %s", config.getClass().getSimpleName(),
                        LogSanitizer.sanitize(e.getMessage()));
            }
        }
        return scanned.toString();
    }

    /**
     * The same configs with every {@code oldUris.get(i)} rewritten to
     * {@code newUris.get(i)}.
     * <p>
     * Applied to parser documents once their dictionaries have been created here,
     * so the parser that lands names <em>this</em> instance's dictionaries. Without
     * it the parser arrives naming ids that exist only on the instance it came
     * from: a dangling reference for everything that loads the document, the
     * {@code /parser/{parserId}} endpoint among them.
     * <p>
     * A config that cannot be rewritten fails the import, which rolls back.
     */
    private <T> List<T> repointReferences(List<T> configs, List<URI> oldUris, List<URI> newUris) {
        if (configs == null || configs.isEmpty() || oldUris.isEmpty()) {
            return configs;
        }
        List<T> repointed = new ArrayList<>(configs.size());
        // One object per document stays one object (see readResources), so it is
        // still written once.
        Map<T, T> done = new IdentityHashMap<>();
        for (T config : configs) {
            T copy = config == null ? null : done.get(config);
            if (copy == null) {
                copy = repointReferences(config, oldUris, newUris);
                if (config != null) {
                    done.put(config, copy);
                }
            }
            repointed.add(copy);
        }
        return repointed;
    }

    @SuppressWarnings("unchecked")
    private <T> T repointReferences(T config, List<URI> oldUris, List<URI> newUris) {
        if (config == null) {
            return null;
        }
        try {
            String rewritten = replaceURIs(jsonSerialization.serialize(config), oldUris, newUris);
            return (T) jsonSerialization.deserialize(rewritten, config.getClass());
        } catch (Exception e) {
            // Failing the import, not writing the document with the source's ids: a
            // 201 for an agent whose parser names dictionaries this instance does not
            // have would report something the import did not do.
            throw new IllegalStateException("Could not repoint the references of a "
                    + config.getClass().getSimpleName() + " at this instance's copies: " + e.getMessage(), e);
        }
    }

    private List<URI> createNewParsers(List<ParserConfiguration> configs, ImportTransaction transaction) {
        return configs.stream().map(c -> createNewParser(c, transaction)).toList();
    }

    /**
     * {@code RestParserStore.createParser}'s reference check, on the repointed
     * parser about to be stored: on a merge, a dictionary the archive left out
     * keeps the archive's reference, which may name a dictionary of this deployment
     * the caller cannot read (a create has dropped such an entry).
     */
    private URI createNewParser(ParserConfiguration config, ImportTransaction transaction) {
        WorkflowReferenceAccess.requireAccessToParserReferences(resourceAccessGuard, config);
        return createResourceDirect(IParserStore.class, config, IRestParserStore.resourceURI, transaction);
    }

    private URI updateParser(ParserConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestParserStore store = getRestResourceStore(IRestParserStore.class);
        // Tracked like every other merge update. Written untracked, a merge that
        // failed after this point rolled back everything else and left the parser
        // carrying the archive's content.
        return updateTracked(IParserStore.class, IRestParserStore.resourceURI, localId, localVersion, config, store::updateParser,
                transaction);
    }

    private List<URI> createNewDictionaries(List<DictionaryConfiguration> configs, ImportTransaction transaction) {
        return configs.stream().map(c -> createResourceDirect(IDictionaryStore.class, c, IRestDictionaryStore.resourceURI, transaction)).toList();
    }

    private List<URI> createNewBehaviors(List<RuleSetConfiguration> configs, ImportTransaction transaction) {
        // An imported ruleset exists already (it was exported from a working agent):
        // a retired condition config is accepted with a WARN, as on deploy, and the
        // graph checks of a save only warn.
        return configs.stream()
                .map(c -> ExistingRuleSetWrite.call(() -> LenientConfigWrite
                        .call(() -> createResourceDirect(IRuleSetStore.class, c, IRestRuleSetStore.resourceURI, transaction))))
                .toList();
    }

    private List<URI> createNewApiCalls(List<ApiCallsConfiguration> configs, ImportTransaction transaction) {
        return configs.stream().map(c -> createResourceDirect(IApiCallsStore.class, c, IRestApiCallsStore.resourceURI, transaction)).toList();
    }

    private List<URI> createNewLlm(List<LlmConfiguration> configs, ImportTransaction transaction) {
        // An imported config exists already: the save-time checks of an LLM config only
        // warn here.
        return configs.stream().map(c -> {
            transaction.addFindings(LlmConfigSaveValidator.problems(c));
            transaction.addFindings(missingVaultReferences(c));
            return LenientConfigWrite.call(() -> createResourceDirect(ILlmStore.class, c, IRestLlmStore.resourceURI, transaction));
        }).toList();
    }

    private List<URI> createNewProperties(List<PropertySetterConfiguration> configs, ImportTransaction transaction) {
        return configs.stream()
                .map(c -> createResourceDirect(IPropertySetterStore.class, c, IRestPropertySetterStore.resourceURI, transaction)).toList();
    }

    private List<URI> createNewOutputs(List<OutputConfigurationSet> configs, ImportTransaction transaction) {
        return configs.stream()
                .map(c -> LenientConfigWrite.call(() -> createResourceDirect(IOutputStore.class, c, IRestOutputStore.resourceURI, transaction)))
                .toList();
    }

    // ==================== Resource Update (merge logic) ====================

    private URI updateDictionary(DictionaryConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestDictionaryStore store = getRestResourceStore(IRestDictionaryStore.class);
        return updateTracked(IDictionaryStore.class, IRestDictionaryStore.resourceURI, localId, localVersion, config,
                store::updateRegularDictionary, transaction);
    }

    private URI updateBehavior(RuleSetConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestRuleSetStore store = getRestResourceStore(IRestRuleSetStore.class);
        // The scope is entered inside the callback: updateTracked also calls it for
        // the compensation, which runs after this method has returned.
        return updateTracked(IRuleSetStore.class, IRestRuleSetStore.resourceURI, localId, localVersion, config,
                (id, version, document) -> ExistingRuleSetWrite
                        .call(() -> LenientConfigWrite.call(() -> store.updateRuleSet(id, version, document))),
                transaction);
    }

    /**
     * The rollback restores through {@link RestApiCallsStore#restoreApiCalls}, not
     * {@code updateApiCalls}: the content it writes back is what this deployment
     * already stored, and an {@code eddi.httpcalls.batch.max-size-ceiling} lowered
     * since it was saved would otherwise refuse it and leave the merged content in
     * place. The archive's own content still goes through {@code updateApiCalls}
     * and its ceiling.
     */
    private URI updateApiCalls(ApiCallsConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestApiCallsStore store = getRestResourceStore(IRestApiCallsStore.class);
        // Resolved when the compensation runs: a merge that never fails never needs it.
        RestUpdate<ApiCallsConfiguration> restore = (id, version, previous) -> getRestResourceStore(RestApiCallsStore.class)
                .restoreApiCalls(id, version, previous);
        return updateTracked(IApiCallsStore.class, IRestApiCallsStore.resourceURI, localId, localVersion, config, store::updateApiCalls,
                restore, transaction);
    }

    private URI updateLangchain(LlmConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestLlmStore store = getRestResourceStore(IRestLlmStore.class);
        // Entered inside the callback: updateTracked also calls it for the
        // compensation.
        return updateTracked(ILlmStore.class, IRestLlmStore.resourceURI, localId, localVersion, config,
                (id, version, document) -> LenientConfigWrite.call(() -> store.updateLlm(id, version, document)), transaction);
    }

    private URI updateProperty(PropertySetterConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestPropertySetterStore store = getRestResourceStore(IRestPropertySetterStore.class);
        return updateTracked(IPropertySetterStore.class, IRestPropertySetterStore.resourceURI, localId, localVersion, config,
                store::updatePropertySetter, transaction);
    }

    private URI updateOutput(OutputConfigurationSet config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestOutputStore store = getRestResourceStore(IRestOutputStore.class);
        return updateTracked(IOutputStore.class, IRestOutputStore.resourceURI, localId, localVersion, config,
                (id, version, document) -> LenientConfigWrite.call(() -> store.updateOutputSet(id, version, document)), transaction);
    }

    private List<URI> createNewMcpCalls(List<McpCallsConfiguration> configs, ImportTransaction transaction) {
        return configs.stream().map(c -> createResourceDirect(IMcpCallsStore.class, c, IRestMcpCallsStore.resourceURI, transaction)).toList();
    }

    private URI updateMcpCalls(McpCallsConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestMcpCallsStore store = getRestResourceStore(IRestMcpCallsStore.class);
        return updateTracked(IMcpCallsStore.class, IRestMcpCallsStore.resourceURI, localId, localVersion, config, store::updateMcpCalls,
                transaction);
    }

    private List<URI> createNewRags(List<RagConfiguration> configs, ImportTransaction transaction) {
        return configs.stream().map(config -> {
            // An archive's knowledge base carries ingestion sources, and this path
            // writes straight to the store — so none of what the REST layer does on
            // the way in happened: ids were never assigned (state and schedules then
            // key on the source NAME, and the first save in the Manager re-keys them,
            // orphaning the history), nothing was validated, and no schedule was
            // created, so a source with a cron looked scheduled and never ran.
            prepareImportedRag(config);
            // An imported knowledge base is a new one, addressed by its new id: an
            // archive's knowledge base named like a local one must not land in the
            // local one's store.
            applyStorageRulesToNewRag(config);
            ownerGuard.adopt(config);
            URI created = createResourceDirect(IRagStore.class, config, IRestRagStore.resourceURI, transaction);
            syncImportedRagSchedules(created, config, transaction);
            return created;
        }).toList();
    }

    // Visible for testing
    /** Assigns source ids and validates, exactly as the REST create does. */
    void prepareImportedRag(RagConfiguration config) {
        if (config == null) {
            return;
        }
        clampImportedChunking(config);
        clampImportedPageCaps(config);
        // Retrieval settings out of range are brought into it, and what an interactive
        // save would now refuse (an unknown store type, a host with a port, a blank
        // name …) is kept and said at WARN: the archive cannot be edited first. Done
        // whether or not there are sources — the check used to be skipped without them.
        RestRagStore.tolerateLegacySettings(config);
        RestRagStore.replaceUnusableSourceIds(config);
        // Throws on a source the engine cannot honour. Importing it instead would
        // produce a knowledge base whose runs fail for ever, and the failure would
        // only be visible in a run history nobody is watching yet.
        config.validateLenient();
        IngestionBudgets.requirePricedBudgets(config);
        // The same check RestRagStore.prepareForWrite runs, and for the same
        // reason: validate() does not look at the cron, so an archive could store
        // an expression POST /ragstore/rags refuses — and the schedule built from
        // it either cannot be armed at all or is armed and never matches, while
        // every screen shows the source as scheduled.
        RagIngestionSchedules.requireValidCrons(config);
        if (sourceConnectionAccess != null) {
            // What RestRagStore checks on a save: a source naming a connection the
            // importer may not use would copy that account's files on its schedule. A
            // 403 fails, and rolls back, the import.
            sourceConnectionAccess.requireMayUseAll(config);
        }
    }

    /**
     * Chunk settings an archive from an earlier release may carry out of the range
     * {@link RagConfiguration#validate()} now enforces are brought into it — the
     * values its ingestion already ran with — rather than failing the import: the
     * archive cannot be edited first.
     */
    private static void clampImportedChunking(RagConfiguration config) {
        Integer size = config.getChunkSize();
        Integer overlap = config.getChunkOverlap();
        if (config.clampChunkSettings()) {
            LOGGER.warnf("Knowledge base '%s': chunkSize %s / chunkOverlap %s are outside the accepted range "
                    + "and were adjusted to %d / %d", LogSanitizer.sanitize(config.getName()), size, overlap,
                    config.chunkSizeOrDefault(), config.chunkOverlapOrDefault());
        }
    }

    /**
     * A source's {@code maxBytesPerPage} above the ceiling
     * {@link RagConfiguration#validate()} now enforces is lowered to it, the value
     * the source already crawls with, rather than failing the import: an archive
     * from an earlier release cannot be edited first. Also applied to a knowledge
     * base an upgrade creates ({@code UpgradeExecutor.createExtension}).
     */
    static void clampImportedPageCaps(RagConfiguration config) {
        if (config.getSources() == null) {
            return;
        }
        for (var source : config.getSources()) {
            var settings = source == null ? null : source.getSettings();
            Long before = settings == null ? null : settings.getMaxBytesPerPage();
            if (settings != null && settings.clampMaxBytesPerPage()) {
                LOGGER.warnf("Knowledge base '%s', source '%s': maxBytesPerPage %d is above the ceiling and was set to %d",
                        LogSanitizer.sanitize(config.getName()), LogSanitizer.sanitize(source.getName()), before,
                        settings.getMaxBytesPerPage());
            }
        }
    }

    private void syncImportedRagSchedules(URI created, RagConfiguration config, ImportTransaction transaction) {
        syncImportedRagSchedules(created, config, transaction::recordCompensation);
    }

    /**
     * @param compensations
     *            where the undo goes ({@code ImportTransaction.recordCompensation})
     */
    void syncImportedRagSchedules(URI created, RagConfiguration config, Consumer<Runnable> compensations) {
        if (config.getSources() == null || config.getSources().isEmpty()) {
            return;
        }
        try {
            IResourceId resourceId = RestUtilities.extractResourceId(created);
            // A later failure deletes the knowledge base; its schedules would otherwise
            // stay behind, firing against a resource that no longer exists. Recorded
            // BEFORE the sync: it creates the schedules one source at a time, so one
            // that fails part-way has armed the earlier ones, and its exception skipped
            // a compensation recorded after it. removeSchedules goes by the
            // deterministic names and ignores those that have no schedule.
            compensations.accept(() -> ragSourceIngestionService.removeSchedules(resourceId.getId(), config));
            ragSourceIngestionService.syncSchedules(resourceId.getId(), resourceId.getVersion(), config, Set.of());
        } catch (RuntimeException e) {
            // Surfaced, never swallowed: a source with a cron that has no schedule
            // looks scheduled on every screen and never runs.
            LOGGER.errorf(e, "Imported knowledge base %s: its ingestion schedules were NOT created. Its sources "
                    + "will not run until it is saved again.", created);
        }
    }

    private URI updateRag(RagConfiguration config, String localId, Integer localVersion, ImportTransaction transaction) {
        IRestRagStore store = getRestResourceStore(IRestRagStore.class);
        // Which layout the local knowledge base stores its vectors in is a fact about
        // this deployment, not about the archive: an archive exported from another
        // instance must not move the local one to a new, empty store (or ask for the
        // refused switch back to "name"). Absent, the update keeps the stored value.
        if (config != null) {
            config.setStoreNamespace(null);
            // So is whose it is.
            config.setOwner(null);
            if (store instanceof RestRagStore local) {
                local.keepPersonalSettings(localId, localVersion, config);
            }
        }
        // The clamps run inside the write, so they cover the rollback compensation as
        // well as the update: see updateRagClamped.
        return updateTracked(IRagStore.class, IRestRagStore.resourceURI, localId, localVersion, config,
                (id, version, document) -> updateRagClamped(store, id, version, document), transaction);
    }

    /**
     * {@link RestRagStore#updateOlderConfig} with an earlier release's out-of-range
     * chunk settings and {@code maxBytesPerPage} brought into range first, because
     * the REST update validates the document as new input and would refuse them.
     * Every knowledge-base write of an import or an upgrade goes through here: the
     * merge update and the upgrade carry an archive's values, and a failed merge's
     * compensation writes back the stored document, which may have been saved above
     * the ceiling before it existed. Refused, that restore failed and the archive's
     * version stayed in place. The clamped values are the ones the source already
     * runs with ({@code maxBytesPerPageOrDefault}, {@code chunkSizeOrDefault}), so
     * nothing changes in what it does; new input through the REST store is still
     * refused above the ceiling.
     */
    static Response updateRagClamped(IRestRagStore store, String id, Integer version, RagConfiguration config) {
        if (config != null) {
            clampImportedChunking(config);
            clampImportedPageCaps(config);
        }
        // The lenient update where the store offers it: the interactive one refuses
        // what older versions accepted, and the archive cannot be edited first.
        return RestRagStore.updateOlderConfig(store, id, version, config);
    }

    /**
     * A created knowledge base is addressed by its own id — see
     * {@link KnowledgeBaseStorageGuard}.
     */
    void applyStorageRulesToNewRag(RagConfiguration config) {
        if (knowledgeBaseStorageGuard != null) {
            knowledgeBaseStorageGuard.prepareNew(config, false);
        } else if (config != null) {
            config.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        }
    }

    // ==================== Connection Import ====================

    /**
     * Creates the connections an archive carries — and only the ones this
     * deployment does not have yet.
     * <p>
     * A connection document is configuration — a name, an auth shape, vault
     * references and an allowlist — so it travels with the agent that references
     * it; without this an httpcall header reading {@code ${connection:jira}}
     * dangled after every import. Two rules keep it from being anything more:
     * <ul>
     * <li><b>Never overwrite.</b> A connection of the same name already on the
     * target is a live credential configuration, possibly with linked accounts
     * whose grants are filed under that name. The archived one is skipped whatever
     * the strategy, and the skip is counted on the response.</li>
     * <li><b>Same gate as REST.</b> The create goes through
     * {@code RestConnectionStore.createConnection}, so the structural validation,
     * the deployment checks (PER_USER and CALLER_SUPPLIED need OIDC, OAuth needs an
     * active vault) and the durable name claim all apply. A refused connection is a
     * skipped one with its reason in the log, not a failed import — the agent is
     * still worth having, and the refusal names what to fix.</li>
     * <li><b>A skip is a reliance.</b> The configs this import writes will
     * reference the connection it skipped, so it marks the connection's name claim
     * as relied on ({@link #relyOnExisting}) — provisionally, under its own token:
     * confirmed once the import landed, taken back if it rolls back. Another import
     * that created that connection and is now rolling back must withdraw the claim
     * before deleting it, and a relied-on claim cannot be withdrawn: the connection
     * stays (and is removed by the last relying import should all of them roll
     * back). A connection already being withdrawn cannot be relied on; this import
     * then fails with 409 rather than land configs referencing a name about to
     * dangle.</li>
     * </ul>
     * Grants are never in an archive, so nothing here touches them. The descriptor
     * is normally written by {@code RestConnectionStore} itself, as part of the
     * create; {@link #recordCreatedConnection} writes one only when it is missing,
     * for the same reason {@link #createResourceDirect} writes one: the filter that
     * otherwise does so runs on HTTP responses only, and a connection without a
     * descriptor is invisible to {@code ${connection:…}} resolution.
     *
     * @return how many archived connections were NOT imported
     */
    private int importConnections(Path targetDirPath, ImportTransaction transaction) {
        Path connectionsDir = findArchiveDir(targetDirPath, CONNECTIONS_DIR);
        if (connectionsDir == null || !Files.exists(connectionsDir)) {
            return 0;
        }
        int imported = 0;
        int skipped = 0;
        try (var files = Files.newDirectoryStream(connectionsDir, p -> p.toString().endsWith("." + CONNECTION_EXT + ".json"))) {
            IRestConnectionStore restConnectionStore = getRestResourceStore(IRestConnectionStore.class);
            IConnectionStore connectionStore = getRestResourceStore(IConnectionStore.class);
            IConnectionNameClaimStore nameClaims = getRestResourceStore(IConnectionNameClaimStore.class);
            // Directory order is filesystem-dependent; a fixed order keeps it reproducible
            // which connections already exist when a later one fails.
            List<Path> ordered = new ArrayList<>();
            files.forEach(ordered::add);
            ordered.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path file : ordered) {
                String name = null;
                try {
                    ConnectionConfiguration connection = jsonSerialization.deserialize(normalizeVaultReferences(readFile(file)),
                            ConnectionConfiguration.class);
                    if (connection == null || connection.getName() == null || connection.getName().isBlank()) {
                        skipped++;
                        LOGGER.warnf("Connection file %s carries no name and was not imported",
                                LogSanitizer.sanitize(String.valueOf(file.getFileName())));
                        continue;
                    }
                    name = connection.getName();
                    String tenant = ConnectionConfiguration.effectiveTenant(connection);
                    // Relied on first, whoever imports: an editor's configs reference an
                    // existing connection just as an administrator's do, and the import that
                    // created it must not roll it back from under them.
                    if (relyOnExisting(tenant, name, connectionStore, nameClaims, transaction)) {
                        skipped++;
                        LOGGER.infof("Connection '%s' already exists and was not imported: an archive never overwrites a live connection's "
                                + "credential configuration", LogSanitizer.sanitize(name));
                        continue;
                    }
                    if (resourceAccessGuard != null && !resourceAccessGuard.isAdmin()) {
                        // Creating a connection is administrator-only over REST
                        // (IRestConnectionStore is @RolesAllowed("eddi-admin")), and this
                        // in-process call does not pass through that check — so an editor's
                        // import would otherwise create what the editor could not.
                        if (!NO_CLAIM.equals(claimedConnection(tenant, name, nameClaims))) {
                            // Not free: another request's create of the name is in flight, and
                            // an editor has no create of its own to arbitrate with. Waits for it
                            // to land and relies on it, or fails with 409 — skipping would leave
                            // these configs referencing it unmarked.
                            relyOnConcurrentCreate(tenant, name, connectionStore, nameClaims, transaction);
                            skipped++;
                            LOGGER.infof("Connection '%s' was created by another request meanwhile and was not imported",
                                    LogSanitizer.sanitize(name));
                            continue;
                        }
                        skipped++;
                        LOGGER.warnf("Connection '%s' was not imported: creating connections takes eddi-admin; an administrator "
                                + "can create it, or import this archive", LogSanitizer.sanitize(name));
                        continue;
                    }
                    Response response;
                    try {
                        response = restConnectionStore.createConnection(connection);
                    } catch (WebApplicationException refused) {
                        // A 409 is the name race seen from the other side: another request
                        // created the name between the lookup above and this create. This
                        // import references it all the same, so it relies on it like any skip
                        // — or fails, but never skips unmarked.
                        if (refused.getResponse() != null && refused.getResponse().getStatus() == Response.Status.CONFLICT.getStatusCode()) {
                            relyOnConcurrentCreate(tenant, name, connectionStore, nameClaims, transaction);
                            skipped++;
                            LOGGER.infof("Connection '%s' was created by another request meanwhile and was not imported: an archive never "
                                    + "overwrites a live connection's credential configuration", LogSanitizer.sanitize(name));
                            continue;
                        }
                        throw refused;
                    }
                    checkIfCreatedResponse(response);
                    recordCreatedConnection(response, connection, connectionStore, transaction);
                    imported++;
                } catch (ConnectionImportFailure | ConnectionWithdrawnConflict e) {
                    // Not a skip: a connection WAS created and could not be accounted for,
                    // or the one this import would reference is being rolled back, so the
                    // whole import fails and the outer rollback removes what it created.
                    throw e;
                } catch (WebApplicationException e) {
                    if (e.getResponse() != null && e.getResponse().getStatus() >= 500) {
                        // An outage (the name claim could not be taken or checked), not a
                        // refusal of the document: skipping would land configs that reference
                        // a connection this import never created. The import fails and rolls
                        // back; a retry creates it.
                        throw new ConnectionImportFailure("Connection '" + name + "' could not be created (" + e.getResponse().getStatus()
                                + ": the configuration store did not answer). The import is rolled back; retry once it is reachable.", e);
                    }
                    // A 400 from validation or the deployment checks, or a 409 from the
                    // name race: the reason is the message, and the agent is still worth
                    // importing without it.
                    skipped++;
                    LOGGER.warnf("Connection '%s' from %s was refused and not imported: %s", LogSanitizer.sanitize(name),
                            LogSanitizer.sanitize(String.valueOf(file.getFileName())), LogSanitizer.sanitize(e.getMessage()));
                } catch (Exception e) {
                    skipped++;
                    LOGGER.warnf("Failed to import connection from %s: %s", LogSanitizer.sanitize(String.valueOf(file.getFileName())),
                            LogSanitizer.sanitize(e.getMessage()));
                }
            }
        } catch (IOException e) {
            LOGGER.warnf("Could not read the archive's connections: %s", LogSanitizer.sanitize(e.getMessage()));
        }
        if (imported > 0 || skipped > 0) {
            LOGGER.infof("Connections: imported %d, skipped %d", imported, skipped);
        }
        return skipped;
    }

    /**
     * Whether a connection of this name already exists and this import may
     * reference it — after marking its name claim as relied on, so the import that
     * created it cannot roll it back from under this one. {@code false}: the name
     * is free, and this import creates the connection.
     * <p>
     * The claim is the arbiter ({@link IConnectionNameClaimStore#markReliedOn}).
     * Only an atomic mark, or a connection the claim store does not arbitrate,
     * permits the skip:
     * <ul>
     * <li><b>Marked</b>: the connection stays whatever its creator does next.</li>
     * <li><b>Withdrawing</b>: its creator is rolling it back, and the document is
     * about to go. This import fails with 409 rather than reference a name that is
     * about to dangle; a create of its own would be refused while the document
     * still exists, so there is nothing better to do than to have the caller
     * retry.</li>
     * <li><b>A claim that names no connection yet</b>: a create wrote the document
     * but has not recorded it on the claim, and its import may still roll it back.
     * Not a skip: decided again after a short pause; when it stays that way, this
     * import's own create arbitrates ({@link #relyOnConcurrentCreate}): it takes
     * over the claim of a create that crashed and relies on the document, or fails
     * with 409 while that create is still in flight.</li>
     * <li><b>No claim, or a claim on another connection</b>: the name is looked up
     * again. Gone: a withdrawal just finished (it removes the descriptor before it
     * releases the claim), so the name is free. Still the same connection: one that
     * predates name claims, which no rollback removes — a rollback only removes
     * connections it created, and those always have a claim. Another connection:
     * decided again, a bounded number of times.</li>
     * </ul>
     * A claim store that cannot be written fails the import: skipping without the
     * mark would leave this import's configs referencing a connection another
     * import may still remove.
     */
    private static boolean relyOnExisting(String tenant, String name, IConnectionStore connectionStore, IConnectionNameClaimStore nameClaims,
                                          ImportTransaction transaction) {
        for (int attempt = 0; attempt < RELIANCE_ATTEMPTS; attempt++) {
            String holder = lookUpConnection(tenant, name, connectionStore);
            if (holder == null) {
                return false;
            }
            Reliance reliance;
            try {
                reliance = nameClaims.markReliedOn(tenant, name, holder, transaction.relianceToken);
            } catch (RuntimeException e) {
                throw new ConnectionImportFailure("Connection '" + name + "' already exists, but this import could not record that it relies "
                        + "on it (" + e.getClass().getSimpleName() + "), so the import that created it could still remove it. The import is "
                        + "rolled back; retry once the configuration store is reachable.", e);
            }
            switch (reliance) {
                case MARKED :
                    transaction.recordReliance(tenant, name, holder);
                    return true;
                case WITHDRAWING :
                    throw new ConnectionWithdrawnConflict("Connection '" + name + "' (id " + holder + ") is being removed again by the "
                            + "rollback of the import that created it, so this import cannot reference it. Nothing was imported; retry, and "
                            + "this import creates the connection from the archive.");
                default :
                    if (reliance == Reliance.OTHER_HOLDER) {
                        String claimed = claimedConnection(tenant, name, nameClaims);
                        if (claimed == null) {
                            // The claim names no connection yet: its create has written the
                            // document but not recorded it, and that create's import could
                            // still roll it back. Not a connection that predates claims - wait.
                            if (attempt == RELIANCE_ATTEMPTS - 1) {
                                // Still unrecorded: let this import's create arbitrate. It takes
                                // over a claim whose create crashed (and hands it to the existing
                                // document, which is then marked like any concurrent create), or
                                // is refused while that create is still in flight - a 409 either
                                // way, never a second connection and never an unmarked skip.
                                return false;
                            }
                            pauseBeforeDecidingAgain(attempt);
                            continue;
                        }
                        if (claimed.equals(holder)) {
                            // Recorded since the mark was refused: mark it now.
                            continue;
                        }
                    }
                    if (holder.equals(lookUpConnection(tenant, name, connectionStore))) {
                        return true;
                    }
            }
        }
        throw new ConnectionWithdrawnConflict("Connection '" + name + "' kept changing while this import checked it (created and removed "
                + "by other requests, or created by a request that has not finished), so this import cannot tell what it would reference. "
                + "Nothing was imported; retry.");
    }

    /**
     * Relies on the connection whose concurrent create refused this import's create
     * with 409, or fails the import — it never returns without a mark.
     * <p>
     * The name lookup reads descriptors, which the winning create writes last, so
     * on another replica it can still answer "free" while the claim already holds
     * the name. A claim alone is not a completed create: the creator records the
     * connection on the claim before it writes the descriptor, and a descriptor
     * write that fails deletes the document and releases the claim without looking
     * at reliances. So this import relies only on what the name lookup resolves
     * ({@link #relyOnExisting}), and asks again a bounded number of times while the
     * create lands; still unresolved, the import answers 409 so the caller retries.
     * A lookup or claim store that fails fails the import
     * ({@link ConnectionImportFailure}), never a skip.
     */
    private static void relyOnConcurrentCreate(String tenant, String name, IConnectionStore connectionStore,
                                               IConnectionNameClaimStore nameClaims, ImportTransaction transaction) {
        for (int attempt = 0; attempt < RELIANCE_ATTEMPTS; attempt++) {
            if (relyOnExisting(tenant, name, connectionStore, nameClaims, transaction)) {
                return;
            }
            if (attempt < RELIANCE_ATTEMPTS - 1) {
                pauseBeforeDecidingAgain(attempt);
            }
        }
        throw new ConnectionWithdrawnConflict("Another create of connection '" + name + "' is still in progress, so this import cannot tell "
                + "what it would reference. Nothing was imported; retry once that create has landed.");
    }

    /**
     * The id of the connection the name resolves to, or {@code null} when it is
     * free. A lookup that fails fails the import: the name may well be taken, and a
     * skip without a reliance would leave this import's configs referencing a
     * connection another import may still remove.
     */
    private static String lookUpConnection(String tenant, String name, IConnectionStore connectionStore) {
        try {
            return connectionStore.idOfName(tenant, name);
        } catch (Exception e) {
            throw new ConnectionImportFailure("Could not look up whether connection '" + name + "' exists (" + e.getClass().getSimpleName()
                    + "), so this import cannot tell whether it would reference a connection another import may still remove. The import is "
                    + "rolled back; retry once the configuration store is reachable.", e);
        }
    }

    /**
     * The connection id the name's claim records: {@code null} while the claim is
     * held by a create that has not yet recorded its connection (the window between
     * a create writing the document and the claim naming it); {@link #NO_CLAIM}
     * when there is no claim at all.
     */
    private static String claimedConnection(String tenant, String name, IConnectionNameClaimStore nameClaims) {
        try {
            Optional<NameClaim> claim = nameClaims.find(tenant, name);
            return claim.isPresent() ? claim.get().connectionId() : NO_CLAIM;
        } catch (RuntimeException e) {
            throw new ConnectionImportFailure("Connection '" + name + "' already exists, but this import could not read its name claim ("
                    + e.getClass().getSimpleName() + "), so it cannot tell whether the import that created it could still remove it. The "
                    + "import is rolled back; retry once the configuration store is reachable.", e);
        }
    }

    /** What {@link #claimedConnection} answers when the name has no claim. */
    private static final String NO_CLAIM = "";

    /** A short, growing pause before {@link #relyOnExisting} decides again. */
    private static void pauseBeforeDecidingAgain(int attempt) {
        try {
            Thread.sleep(RELIANCE_PAUSE_MS * (attempt + 1L));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectionWithdrawnConflict("Interrupted while waiting for a concurrent create of a connection to land. Nothing was "
                    + "imported; retry.");
        }
    }

    /** The base pause, in milliseconds, of {@link #pauseBeforeDecidingAgain}. */
    static final long RELIANCE_PAUSE_MS = 100;

    /** How often {@link #relyOnExisting} decides again on a name that changed. */
    private static final int RELIANCE_ATTEMPTS = 5;

    /**
     * Records a connection this import created — so a later failure rolls it back —
     * and makes sure it has a descriptor, without which the name never resolves.
     * <p>
     * {@code RestConnectionStore.createConnection} writes the descriptor itself,
     * inside its name lock, so the usual outcome here is finding it and doing
     * nothing. Writing one only when it is missing keeps the import self-sufficient
     * — no response filter runs on an in-process call — without ever producing a
     * second descriptor for one document.
     * <p>
     * A create this cannot account for fails the whole import rather than being
     * logged: a 201 carrying no usable {@code X-Resource-URI}, or a descriptor that
     * cannot be written. Either way a connection now exists that the import could
     * not roll back, or whose name never resolves, and reporting success over it is
     * how an import leaves one behind. The failure escapes the per-connection skip
     * so the outer rollback runs. A descriptor the store already wrote is success.
     */
    private void recordCreatedConnection(Response createResponse, ConnectionConfiguration connection, IConnectionStore connectionStore,
                                         ImportTransaction transaction) {
        if (createResponse.getStatus() != 201) {
            return;
        }
        String createdUri = createResponse.getHeaderString("X-Resource-URI");
        URI resourceUri = null;
        IResourceId resourceId = null;
        if (createdUri != null && !createdUri.isBlank()) {
            try {
                resourceUri = URI.create(createdUri);
                resourceId = RestUtilities.extractResourceId(resourceUri);
            } catch (RuntimeException e) {
                resourceId = null;
            }
        }
        if (resourceId == null || resourceId.getId() == null) {
            recordCreatedByName(connection, connectionStore, transaction);
            throw new ConnectionImportFailure("Connection '" + connection.getName() + "' was created, but the create answer carried no "
                    + "usable resource URI, so this import cannot account for it. The import is rolled back.");
        }
        transaction.recordCreatedConnection(resourceId, ConnectionConfiguration.effectiveTenant(connection), connection.getName());
        try {
            if (documentDescriptorStore.readDescriptor(resourceId.getId(), resourceId.getVersion()) != null) {
                return;
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Absent: the store could not write it, so it falls to us.
        } catch (Exception e) {
            LOGGER.warnf("Could not check whether connection %s has a descriptor: %s", LogSanitizer.sanitize(resourceId.getId()),
                    LogSanitizer.sanitize(e.getMessage()));
        }
        try {
            documentDescriptorStore.createDescriptor(resourceId.getId(), resourceId.getVersion(),
                    resourceAccessGuard.stampNewDescriptor(createDocumentDescriptor(resourceUri)), ChangeKind.IMPORT);
        } catch (Exception e) {
            throw new ConnectionImportFailure("Connection '" + connection.getName() + "' (id " + resourceId.getId() + ") was created, but its "
                    + "descriptor could not be written, so ${connection:" + connection.getName() + "} would never resolve to it. The import "
                    + "is rolled back.", e);
        }
    }

    /**
     * Records a created connection the create answer did not identify, by the name
     * it was created under, so the rollback can still remove it. The name was free
     * immediately before the create, so its holder now is normally the document
     * this request wrote — but nothing proves it: a delete and a create by others
     * in between would hand this import someone else's connection. The rollback
     * withdraws it through the claim like any other, so a connection another import
     * relies on still stays; one nobody has marked is removed.
     */
    private static void recordCreatedByName(ConnectionConfiguration connection, IConnectionStore connectionStore,
                                            ImportTransaction transaction) {
        try {
            String id = connectionStore.idOfName(ConnectionConfiguration.effectiveTenant(connection), connection.getName());
            if (id == null) {
                return;
            }
            transaction.recordCreatedConnection(new IResourceId() {
                @Override
                public String getId() {
                    return id;
                }

                @Override
                public Integer getVersion() {
                    return null;
                }
            }, ConnectionConfiguration.effectiveTenant(connection), connection.getName());
        } catch (Exception e) {
            LOGGER.errorf("Created connection '%s' could not be found by name to roll it back (%s); it may need removing by hand",
                    LogSanitizer.sanitize(connection.getName()), e.getClass().getSimpleName());
        }
    }

    /**
     * A connection this import created but cannot account for. Unlike every other
     * failure in {@link #importConnections} it is not a skip: it escapes to the
     * import's rollback, which removes the connection again.
     */
    private static final class ConnectionImportFailure extends RuntimeException {

        ConnectionImportFailure(String message) {
            super(message);
        }

        ConnectionImportFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The connection this import would reference is being rolled back by the import
     * that created it, is still being created by another request, or kept changing
     * while this one checked it. A 409 that, unlike a refused create, escapes the
     * per-connection skip: the import's own rollback removes what it created, and
     * the body is {@code {"error": "…"}}.
     */
    private static final class ConnectionWithdrawnConflict extends WebApplicationException {

        ConnectionWithdrawnConflict(String message) {
            super(message, Response.status(Response.Status.CONFLICT).entity(Map.of("error", message)).type(MediaType.APPLICATION_JSON).build());
        }
    }

    // ==================== Snippet Import ====================

    /**
     * Imports the archive's prompt snippets, matched to this deployment's snippets
     * by name.
     *
     * @param selectedSet
     *            the caller's resource selection, or null for "everything". A
     *            snippet row in the preview carries the snippet's archive id (its
     *            file name) as {@code sourceId}; the local id of the snippet it
     *            matched by name is accepted too, because that is what earlier
     *            previews put in the row. Ignoring the selection here overwrote a
     *            live snippet the operator had explicitly unticked.
     */
    private void importSnippets(Path targetDirPath, boolean isMerge, Set<String> selectedSet, ImportTransaction transaction) {
        try {
            // Look for snippets directory — could be inside the agent subdirectory
            Path snippetsDir = findSnippetsDir(targetDirPath);
            if (snippetsDir == null || !Files.exists(snippetsDir)) {
                return;
            }

            try (var snippetStream = Files.newDirectoryStream(snippetsDir,
                    p -> p.toString().endsWith("." + SNIPPET_EXT + ".json"))) {

                IRestPromptSnippetStore restSnippetStore = getRestResourceStore(IRestPromptSnippetStore.class);

                // Build a name → (id, version) map of existing snippets for name-based
                // deduplication.
                // Snippet name is the natural key (e.g., "cautious_mode") — not the MongoDB
                // document ID
                // which differs across EDDI instances.
                Map<String, IResourceId> existingSnippetsByName = buildExistingSnippetNameMap(restSnippetStore);

                int importedCount = 0;
                int skippedCount = 0;
                for (Path snippetFilePath : snippetStream) {
                    try {
                        String snippetJson = readFile(snippetFilePath);
                        PromptSnippet snippet = jsonSerialization.deserialize(snippetJson, PromptSnippet.class);
                        if (snippet == null || snippet.getName() == null)
                            continue;

                        String snippetName = snippet.getName();
                        IResourceId matched = existingSnippetsByName.get(snippetName);
                        if (!isSnippetSelected(selectedSet, snippetArchiveId(snippetFilePath), matched)) {
                            LOGGER.debugf("Snippet '%s' left out of selectedResources, skipping", LogSanitizer.sanitize(snippetName));
                            skippedCount++;
                            continue;
                        }

                        // Always check for name collision — snippets are global resources,
                        // duplicates cause unpredictable runtime behavior regardless of strategy
                        if (existingSnippetsByName.containsKey(snippetName)) {
                            if (isMerge) {
                                // Merge strategy: update existing snippet with imported content
                                IResourceId localResId = existingSnippetsByName.get(snippetName);
                                // A refused update throws and costs this snippet alone (the
                                // catch below). It never falls through to a create: that would
                                // be the duplicate name the check above exists to prevent.
                                URI updated = updateTracked(IPromptSnippetStore.class, IRestPromptSnippetStore.resourceURI,
                                        localResId.getId(), localResId.getVersion(), snippet, restSnippetStore::updateSnippet, transaction);
                                // The update ran in-process, past DocumentDescriptorFilter: move the
                                // descriptor and record the version here. A failed import restores
                                // it with the content (updateTracked's compensation rewrites the
                                // current descriptor).
                                advanceMergedDescriptor(localResId.getId(), updated);
                                // A later archive file of the same name must update the version
                                // just written: the one read before the loop is stale now, and the
                                // store refuses an update of a version that is not current.
                                existingSnippetsByName.put(snippetName, RestUtilities.extractResourceId(updated));
                                LOGGER.debugf("Updated existing snippet '%s' (id=%s, v=%d)", LogSanitizer.sanitize(snippetName),
                                        localResId.getId(), localResId.getVersion());
                                importedCount++;
                                continue;
                            } else {
                                // Create strategy: snippet already exists globally, skip to avoid duplicates
                                LOGGER.debugf("Snippet '%s' already exists, skipping (create strategy)", LogSanitizer.sanitize(snippetName));
                                skippedCount++;
                                continue;
                            }
                        }

                        // Create new snippet
                        Response createResp = restSnippetStore.createSnippet(snippet);
                        checkIfCreatedResponse(createResp);
                        recordCreatedSnippet(createResp, snippetName, transaction);
                        // checkIfCreatedResponse only logs, so a refused create gets here.
                        if (createResp.getStatus() == Response.Status.CREATED.getStatusCode()) {
                            String createdSnippet = createResp.getHeaderString("X-Resource-URI");
                            transaction.addFindings(redactedPlaceholders(snippet, Set.of(),
                                    createdSnippet != null ? createdSnippet : snippetName));
                        }
                        // Two archive files may carry one name: the second must meet the
                        // snippet just created, not create a duplicate of it.
                        rememberCreatedSnippet(existingSnippetsByName, snippetName, createResp);
                        importedCount++;
                        LOGGER.debugf("Created new snippet '%s'", LogSanitizer.sanitize(snippetName));
                    } catch (Exception e) {
                        LOGGER.warnf("Failed to import snippet from %s: %s", snippetFilePath, e.getMessage());
                    }
                }
                if (importedCount > 0 || skippedCount > 0) {
                    LOGGER.infof("Snippets: imported %d, skipped %d (already exist or not selected)", importedCount, skippedCount);
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Failed to import snippets: %s", e.getMessage());
        }
    }

    private static void rememberCreatedSnippet(Map<String, IResourceId> byName, String snippetName, Response createResponse) {
        String header = createResponse.getHeaderString("X-Resource-URI");
        if (header == null || header.isBlank()) {
            return;
        }
        try {
            IResourceId created = RestUtilities.extractResourceId(URI.create(header));
            if (created != null && created.getId() != null) {
                byName.put(snippetName, created);
            }
        } catch (IllegalArgumentException e) {
            LOGGER.debugf("Could not read the id of snippet '%s' just created: %s", LogSanitizer.sanitize(snippetName), e.getMessage());
        }
    }

    /** A snippet's id in the archive: its file name without the extension. */
    private static String snippetArchiveId(Path snippetFilePath) {
        String fileName = snippetFilePath.getFileName().toString();
        String suffix = "." + SNIPPET_EXT + ".json";
        return fileName.endsWith(suffix) ? fileName.substring(0, fileName.length() - suffix.length()) : fileName;
    }

    private static boolean isSnippetSelected(Set<String> selectedSet, String archiveId, IResourceId matchedLocal) {
        return selectedSet == null
                || selectedSet.contains(archiveId)
                || (matchedLocal != null && selectedSet.contains(matchedLocal.getId()));
    }

    /**
     * Records a snippet this import just created so a later failure can delete it
     * again — without this, {@link #rollbackCreatedResources} never sees snippets
     * and a partial import leaves them behind, contradicting the guarantee
     * {@link #importAgentZipFile} advertises.
     * <p>
     * The id is read from the {@code X-Resource-URI} header, which
     * {@code RestVersionInfo.create} sets alongside {@code Location}. Either would
     * do — {@code Response.getLocation()} works for {@code eddi://} URIs, contrary
     * to the claim that used to stand here — but the header is the one this method
     * has always read and there is no reason to move it. A snippet that was only
     * <em>updated</em> during a merge is deliberately not recorded: it already
     * existed and is not an orphan.
     */
    private void recordCreatedSnippet(Response createResponse, String snippetName, ImportTransaction transaction) {
        if (createResponse.getStatus() != 201) {
            return;
        }
        String createdUri = createResponse.getHeaderString("X-Resource-URI");
        if (createdUri == null) {
            LOGGER.warn("Created snippet carries no resource URI — it cannot be rolled back if the import fails");
            return;
        }
        IResourceId resourceId = RestUtilities.extractResourceId(URI.create(createdUri));
        transaction.recordCreated(IPromptSnippetStore.class, resourceId);
        writeSnippetDescriptor(resourceId, URI.create(createdUri), snippetName);
    }

    /**
     * Writes the descriptor for a snippet an import created.
     * <p>
     * An import creates through the store in-process, so
     * {@code DocumentDescriptorFilter} never runs, and for a snippet that is not
     * cosmetic: {@code PromptSnippetService} enumerates snippets <em>by
     * descriptor</em>, so a snippet without one never resolves in a template, and
     * the matcher lists them the same way, so the next import offers the same
     * snippet as new and writes another copy.
     * <p>
     * A failure here is logged rather than thrown: the snippet itself landed, the
     * import's other resources are fine, and rolling the whole archive back over
     * bookkeeping would be a worse outcome than a snippet the operator has to
     * re-save.
     */
    private void writeSnippetDescriptor(IResourceId resourceId, URI resourceUri, String snippetName) {
        if (resourceId == null || resourceId.getId() == null) {
            return;
        }
        try {
            // Named after the snippet: the Manager lists snippets by descriptor, and one
            // an import created showed as a blank row.
            DocumentDescriptor descriptor = createDocumentDescriptor(resourceUri);
            descriptor.setName(snippetName);
            descriptor.setSyncedVersion(resourceId.getVersion());
            documentDescriptorStore.createDescriptor(resourceId.getId(), resourceId.getVersion(),
                    resourceAccessGuard.stampNewDescriptor(descriptor), ChangeKind.IMPORT);
        } catch (Exception e) {
            LOGGER.warnf("Imported snippet %s has no descriptor, so it will not resolve in templates: %s",
                    LogSanitizer.sanitize(resourceId.getId()), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Builds a map of existing snippet names → resource IDs by loading all snippet
     * descriptors and their configs. This enables name-based deduplication during
     * import — the natural key for snippets is their {@code name} field, not the
     * MongoDB document ID.
     */
    private Map<String, IResourceId> buildExistingSnippetNameMap(IRestPromptSnippetStore restSnippetStore) {
        Map<String, IResourceId> nameMap = new LinkedHashMap<>();
        try {
            List<DocumentDescriptor> descriptors = restSnippetStore.readSnippetDescriptors("", 0, 0);
            if (descriptors == null)
                return nameMap;

            for (DocumentDescriptor descriptor : descriptors) {
                try {
                    IResourceId described = RestUtilities.extractResourceId(descriptor.getResource());
                    if (described == null || described.getId() == null)
                        continue;
                    // The snippet's current version, not the one its descriptor names: a
                    // descriptor an earlier merge left behind named an old version, and
                    // every update against it was refused as already modified.
                    IResourceId resourceId = currentResourceIdOrDescribed(IPromptSnippetStore.class, described);

                    PromptSnippet existing = restSnippetStore.readSnippet(resourceId.getId(), resourceId.getVersion());
                    if (existing != null && existing.getName() != null) {
                        nameMap.put(existing.getName(), resourceId);
                    }
                } catch (Exception e) {
                    LOGGER.debugf("Could not load snippet for dedup: %s", e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not build snippet name map: %s", e.getMessage());
        }
        return nameMap;
    }

    /**
     * The store's current id and version of the resource {@code described} names,
     * or {@code described} itself when the store cannot say.
     */
    private IResourceId currentResourceIdOrDescribed(Class<?> storeClass, IResourceId described) {
        try {
            IResourceId current = resolveStore(storeClass).getCurrentResourceId(described.getId());
            return current != null && current.getVersion() != null ? current : described;
        } catch (Exception e) {
            return described;
        }
    }

    private Path findSnippetsDir(Path targetDirPath) {
        return findArchiveDir(targetDirPath, "snippets");
    }

    /**
     * Finds a top-level archive directory such as {@code snippets/} or
     * {@code schedules/}, tolerating the extra {@code <agentId>/} and
     * {@code <agentId>/<version>/} nesting a hand-built archive can have.
     */
    private Path findArchiveDir(Path targetDirPath, String dirName) {
        // Check directly under target dir
        Path direct = Paths.get(targetDirPath.toString(), dirName);
        if (Files.exists(direct)) {
            return direct;
        }

        // Check inside agent subdirectories (the ZIP structure nests under
        // agentId/version/)
        try (var dirStream = Files.newDirectoryStream(targetDirPath, Files::isDirectory)) {
            for (Path subDir : dirStream) {
                // Look in agentId/ directory
                Path nested = Paths.get(subDir.toString(), dirName);
                if (Files.exists(nested)) {
                    return nested;
                }
                // Look in agentId/version/ directories
                try (var versionStream = Files.newDirectoryStream(subDir, Files::isDirectory)) {
                    for (Path versionDir : versionStream) {
                        Path deepNested = Paths.get(versionDir.toString(), dirName);
                        if (Files.exists(deepNested)) {
                            return deepNested;
                        }
                    }
                }
            }
        } catch (IOException e) {
            LOGGER.debugf("Error searching for %s directory: %s", dirName, e.getMessage());
        }
        return null;
    }

    // ==================== Schedule Import ====================

    /**
     * Recreates the agent's scheduled triggers from the archive's
     * {@code schedules/} directory.
     * <p>
     * Export has always written these files; nothing read them back, so restoring
     * an agent from a backup brought up an agent whose nightly jobs and heartbeats
     * had silently stopped — while the ZIP visibly contained them, which is what
     * made the gap look like a success.
     * <p>
     * <b>Every write goes through {@link IRestScheduleStore}</b>, never through
     * {@link IScheduleStore} directly. That REST bean is where the platform's
     * schedule rules live: a schedule may not run as another user unless an
     * administrator says so, a body marked as a HITL approval timeout is refused
     * for everyone, the agent's USE gate is checked, the cron expression is
     * validated and {@code nextFire} is computed. Calling the raw store meant a ZIP
     * could mint a schedule that fires conversations as any user it named, or forge
     * the very HITL timer the REST surface exists to protect — a privilege
     * escalation reachable by anyone allowed to POST an archive.
     * <p>
     * {@code agentId} is repointed at the agent this import just wrote. Fire
     * bookkeeping (claim state, retry counters, last fire), {@code nextFire},
     * {@code agentVersion} and the source deployment's tenant and persistent
     * conversation are all reset: an archived {@code nextFire} is either long past
     * (so the schedule fires during the import) or absent (so it never fires at
     * all), and a pinned {@code agentVersion} names a version the freshly created
     * agent does not have.
     * <p>
     * On a <b>merge</b> the agent is updated in place, so a schedule is matched
     * against the agent's existing schedules by name and updated rather than added.
     * Creating unconditionally meant every re-import added another copy of every
     * schedule, and a nightly consolidation ran N times per night after N
     * promotions.
     * <p>
     * A schedule that cannot be written fails the whole import rather than being
     * logged and skipped: the point of importing schedules at all is that an agent
     * restored without its nightly job looks complete and is not.
     *
     * @param selectedSet
     *            the caller's resource selection, or null for "everything" — the
     *            preview renders every schedule as a deselectable row, and ignoring
     *            the selection here created schedules the operator had explicitly
     *            unticked. It is one flat list across every row type, so a caller
     *            who names extension ids only — which is what the selective-merge
     *            examples in the docs do — excludes every schedule in the archive
     * @return how many of the archive's schedules the selection left out, so the
     *         caller can say so instead of answering a bare 201 for an agent whose
     *         nightly job is missing
     */
    private int importSchedules(Path targetDirPath, URI newAgentUri, boolean isMerge,
                                Set<String> selectedSet, ImportTransaction transaction) {
        Path schedulesDir = findArchiveDir(targetDirPath, SCHEDULES_DIR);
        if (schedulesDir == null) {
            return 0;
        }
        IResourceId agentResourceId = RestUtilities.extractResourceId(newAgentUri);
        if (agentResourceId == null || agentResourceId.getId() == null) {
            throw new InternalServerErrorException(
                    "The archive contains schedules but the imported agent URI " + newAgentUri + " carries no id.");
        }

        List<Path> scheduleFiles;
        try {
            scheduleFiles = archivedScheduleFiles(schedulesDir);
        } catch (IOException e) {
            throw new InternalServerErrorException("Could not read schedules from the archive: " + e.getMessage(), e);
        }
        if (scheduleFiles.isEmpty()) {
            return 0;
        }

        String agentId = agentResourceId.getId();
        IRestScheduleStore restScheduleStore = getRestResourceStore(IRestScheduleStore.class);
        // Mutable on purpose: a matched target id is consumed below so a second
        // archived schedule of the same name cannot land on it too.
        Map<String, String> existingByName = isMerge ? existingScheduleIdsByName(agentId) : new LinkedHashMap<>();

        int imported = 0;
        int excluded = 0;
        for (Path scheduleFilePath : scheduleFiles) {
            ScheduleConfiguration schedule;
            try {
                schedule = jsonSerialization.deserialize(readFile(scheduleFilePath), ScheduleConfiguration.class);
            } catch (Exception e) {
                throw new BadRequestException("Could not read '" + scheduleFilePath.getFileName()
                        + "' from the archive: " + e.getMessage(), e);
            }
            if (schedule == null) {
                continue;
            }
            if (!isSelected(selectedSet, schedule.getId())) {
                LOGGER.debugf("Schedule '%s' was excluded from the import", LogSanitizer.sanitize(schedule.getId()));
                excluded++;
                continue;
            }

            prepareScheduleForImport(schedule, agentId, spaceContext.currentPrincipal());

            // A merge overwrites the matched schedule in place, which is destructive
            // and — unlike a create — cannot be undone by deleting anything. Snapshot
            // it first and register the snapshot as this import's compensation, or
            // the rollback promised at the call site would restore the agent while
            // leaving the operator's live cron replaced by the archive's.
            //
            // remove, not get: schedule names are not unique per agent, and an archive
            // holding two schedules called "heartbeat" would otherwise PUT both onto
            // the same target schedule — last write wins, the other target left stale,
            // and a 201 saying it all landed. Consuming the match sends the second one
            // down the create path instead, where nothing existing is touched.
            String matchedId = existingByName.remove(schedule.getName());
            // $.id is assigned here (or by the store), whatever the archive carried; an
            // export scrubs a schedule's UUID id to the placeholder, which is harmless.
            List<String> keptTexts = List.of();
            ScheduleConfiguration overwritten = matchedId != null ? readScheduleForRollback(matchedId) : null;
            if (matchedId != null && overwritten != null) {
                final String existingId = matchedId;
                schedule.setId(existingId);
                keepOwnerOfOverwrittenSchedule(schedule, overwritten);
                keptTexts = ExistingCredentials.keepInSchedule(schedule, overwritten);
                requireScheduleWritten(restScheduleStore.updateSchedule(existingId, schedule), 200, scheduleFilePath);
                transaction.recordCompensation(() -> restoreScheduleQuietly(existingId, overwritten));
            } else {
                requireScheduleWritten(restScheduleStore.createSchedule(schedule), 201, scheduleFilePath);
                // createSchedule stamps the generated id onto the body it was given.
                String createdId = schedule.getId();
                if (createdId != null) {
                    transaction.recordCompensation(() -> deleteScheduleQuietly(createdId));
                    disableUntilDeployed(schedule, createdId, agentId, isMerge);
                }
            }
            // After the write. Schedule names are not unique, so the archive file and
            // the id the schedule has here are named as well.
            String scheduleIdentity = schedule.getName() + ", " + scheduleFilePath.getFileName() + ", " + schedule.getId();
            transaction.addFindings(ImportRedactedPlaceholders.labelled(keptTexts, scheduleIdentity));
            transaction.addFindings(redactedPlaceholders(schedule, Set.of("$.id"), scheduleIdentity));
            imported++;
        }

        if (imported > 0) {
            LOGGER.infof("Schedules: imported %d for agent %s", imported, LogSanitizer.sanitize(agentId));
        }
        if (excluded > 0) {
            // Loud on purpose, and reported back to the caller as well. selectedResources
            // is one flat list covering every kind of row the preview emits, so a caller
            // who names extension ids only — which is what the selective-merge examples
            // in the docs do — deselects every schedule in the archive by omission.
            // Restoring an agent whose nightly job is silently missing is the failure
            // this import exists to remove, so neither DEBUG nor a bare 201 will do.
            LOGGER.infof("Schedules: %d of %d in the archive were not named in selectedResources and were not"
                    + " imported for agent %s — name their ids too if you want them",
                    excluded, scheduleFiles.size(), LogSanitizer.sanitize(agentId));
        }
        return excluded;
    }

    /**
     * The agent's existing schedules, keyed by name — the only stable identity a
     * schedule has across deployments. Its id belongs to the store that issued it,
     * so it cannot be matched on.
     * <p>
     * Conversation-continuation schedules are left out for the same reason (the
     * exporter skips them, and the update guard refuses them). HITL approval
     * timeouts are left out, mirroring the export side: they are safety timers for
     * one pending approval on this deployment, named after its conversation, and
     * never part of an agent's configuration. Listed here, an archive carrying a
     * plain schedule with that name would match one and — for an admin, whom
     * {@code requireAdminForHitl} lets through — PUT over it, dropping the
     * {@code hitlType} marker and the deadline and silently disarming the pending
     * approval's ABORT/AUTO_REJECT policy. Excluded, such a name falls through to
     * the create path instead, where nothing existing is touched.
     * <p>
     * A name the agent uses twice is left out for the same reason: nothing makes a
     * schedule name unique — {@code RestScheduleStore.createSchedule} validates the
     * body, never the name — so picking one of them to overwrite would be picking
     * at random, and the loser's settings would be gone with the import still
     * answering 201.
     */
    private Map<String, String> existingScheduleIdsByName(String agentId) {
        Map<String, String> byName = new LinkedHashMap<>();
        Set<String> ambiguousNames = new LinkedHashSet<>();
        try {
            for (ScheduleConfiguration existing : scheduleStore.readSchedulesByAgentId(agentId)) {
                if (existing != null && existing.getName() != null && existing.getId() != null
                        && !HitlSchedules.isHitlTimeout(existing.getMetadata())
                        && !ConversationContinuations.isContinuationSchedule(existing.getMetadata())) {
                    if (byName.putIfAbsent(existing.getName(), existing.getId()) != null) {
                        ambiguousNames.add(existing.getName());
                    }
                }
            }
            for (String ambiguous : ambiguousNames) {
                byName.remove(ambiguous);
                LOGGER.warnf("Agent %s has more than one schedule named '%s' — an archived schedule with that"
                        + " name is imported as a new one rather than overwriting an arbitrary existing one",
                        LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(ambiguous));
            }
        } catch (Exception e) {
            // Failing closed here would refuse a merge because the store hiccuped;
            // failing open re-creates a schedule the agent already has. Neither is
            // good, but a duplicate is visible and deletable while a refused restore
            // is not, so the merge continues and says so.
            LOGGER.warnf("Could not list existing schedules of agent %s — imported schedules may duplicate"
                    + " ones already present: %s", LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(e.getMessage()));
        }
        return byName;
    }

    /**
     * Turns the schedule REST bean's answer into an import failure, preserving its
     * status so a refusal reaches the caller as the 400/403 it is instead of a 500.
     */
    private static void requireScheduleWritten(Response response, int expectedStatus, Path scheduleFilePath) {
        if (response != null && response.getStatus() == expectedStatus) {
            return;
        }
        int status = response != null ? response.getStatus() : 500;
        Object entity = response != null ? response.getEntity() : null;
        throw new WebApplicationException("Could not restore the schedule from '"
                + scheduleFilePath.getFileName() + "': "
                + (entity != null ? entity : "the schedule store answered " + status), status);
    }

    /**
     * Switches a schedule this import created off while its agent is not deployed
     * where it fires, as an undeploy does ({@code agent-undeployed}), so that the
     * next successful deploy switches it on. Left on, every fire failed until the
     * schedule dead-lettered. A schedule imported disabled is left alone, and so is
     * one of an already deployed agent (a merge). Best effort: a failure leaves the
     * schedule enabled.
     */
    private void disableUntilDeployed(ScheduleConfiguration schedule, String scheduleId, String agentId, boolean isMerge) {
        if (deploymentStore == null || !schedule.isEnabled()) {
            return;
        }
        Deployment.Environment environment = ScheduleConfiguration.resolveEnvironment(schedule.getEnvironment());
        try {
            // A new agent has never been deployed; only a merge can meet a deployed one.
            if (isMerge && isDeployed(agentId, environment)) {
                return;
            }
            scheduleStore.setScheduleEnabled(scheduleId, false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            if (enabledByAnOverlappingDeploy(scheduleId, agentId, environment)) {
                return;
            }
            LOGGER.infof("Imported schedule %s stays disabled until agent %s is deployed", LogSanitizer.sanitize(scheduleId),
                    LogSanitizer.sanitize(agentId));
        } catch (Exception e) {
            LOGGER.warnf("Could not match imported schedule %s to the deployment of agent %s: %s", LogSanitizer.sanitize(scheduleId),
                    LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * A deploy that ran while the schedule was being switched off saw it still on
     * and passed it by, so the deployment records are read again after that write.
     * The switch back on is conditional on the reason written here: a schedule a
     * user has switched off since keeps their choice. An undeploy passes a disabled
     * schedule by too, so one that lands in between is checked for afterwards.
     *
     * @return whether the schedule was left switched on
     */
    private boolean enabledByAnOverlappingDeploy(String scheduleId, String agentId, Deployment.Environment environment)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (!isDeployed(agentId, environment)
                || !scheduleStore.transitionDisabledSchedule(scheduleId, ScheduleConfiguration.DISABLED_BY_UNDEPLOY, null)) {
            return false;
        }
        if (isDeployed(agentId, environment) || !scheduleStore.readSchedule(scheduleId).isEnabled()) {
            return true;
        }
        scheduleStore.setScheduleEnabled(scheduleId, false, null, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
        return false;
    }

    private boolean isDeployed(String agentId, Deployment.Environment environment) throws IResourceStore.ResourceStoreException {
        return deploymentStore.readDeploymentInfosFromPrimary(DeploymentInfo.DeploymentStatus.deployed).stream()
                .anyMatch(info -> agentId.equals(info.getAgentId()) && info.getEnvironment() == environment);
    }

    /**
     * Repoints a schedule at the imported agent and clears everything that belonged
     * to the deployment it came from.
     * <p>
     * {@code nextFire} is cleared rather than carried over so that the REST bean
     * recomputes it from the cron expression: an archived value is either in the
     * past (the schedule fires the moment it is imported — a customer-facing
     * message, or a cost-bearing Dream consolidation, during the restore) or absent
     * (the due filter never matches and it silently never fires).
     * {@code agentVersion} goes back to 0, "latest deployed", because a version
     * pinned on the source does not exist on a freshly created agent: a Dream
     * schedule reads its agent at exactly that version
     * ({@code ScheduleFireExecutor} → {@code DreamService.processScheduledFire},
     * which only falls back to the current version when the field is 0), so every
     * fire would be rejected, retried and eventually dead-lettered.
     * <p>
     * Clearing {@code nextFire} is safe here <em>only because</em> every write on
     * this path goes through {@link IRestScheduleStore}, which arms the schedule
     * again before it is stored. Nothing in either store computes one: a creator
     * that writes to {@link IScheduleStore} directly has to arm its own schedule,
     * and one that did not — the RAG ingestion sync — stored rows that read back
     * enabled and could never be selected by {@code findDueSchedules}.
     *
     * @param importerPrincipal
     *            the authenticated importer, or {@code null} when there is none —
     *            see {@link #userIdForImport}
     */
    private static void prepareScheduleForImport(ScheduleConfiguration schedule, String newAgentId, String importerPrincipal) {
        schedule.setId(null);
        schedule.setAgentId(newAgentId);
        schedule.setAgentVersion(0);
        schedule.setNextFire(null);
        schedule.setTenantId(null);
        schedule.setUserId(userIdForImport(schedule.getUserId(), importerPrincipal));
        schedule.setPersistentConversationId(null);
        schedule.setFireStatus(FireStatus.PENDING);
        schedule.setClaimedBy(null);
        schedule.setClaimedAt(null);
        schedule.setFireId(null);
        schedule.setFailCount(0);
        schedule.setNextRetryAt(null);
        schedule.setLastFired(null);
    }

    /**
     * The identity an imported schedule is allowed to run as.
     * <p>
     * A schedule's {@code userId} is the identity every fire ACTS AS: it owns the
     * conversation the fire starts, and for a Dream consolidation it is the user
     * whose persistent memories are pruned, rewritten and deleted. That makes it
     * source-deployment state exactly like {@code tenantId} — an id minted by
     * whichever identity provider the source used, which on the target names
     * nobody, or names somebody else entirely.
     * <p>
     * It is therefore kept only when it already names the importing caller — the
     * common case, and the only one where the value is known to be right — and
     * cleared otherwise, so {@code RestScheduleStore.applyDefaults} files it under
     * the system scheduler until an operator assigns the real owner. Two deliberate
     * consequences: a non-admin can import somebody else's archive at all
     * ({@code requireOwnUserId} 403s a schedule running as another user, which made
     * every user-bound schedule un-importable for them), and a Dream schedule
     * arrives ownerless rather than bound to a stranger — it says so loudly on its
     * first fire, naming the field to set, instead of quietly consolidating the
     * memories of whoever holds that id here. Rewriting it to the importer instead
     * was rejected for the reason {@code requireOwnUserId} gives for refusing
     * rather than rewriting: a schedule that silently does something other than
     * what it says is worse than one that asks to be configured.
     * <p>
     * With no authenticated caller (authorization disabled) there is nothing to
     * compare against and none of the schedule guards apply either, so the archived
     * value is left untouched.
     *
     * @param archivedUserId
     *            the identity the archive says the schedule ran as
     * @param importerPrincipal
     *            the authenticated importer, or {@code null} when there is none
     * @return the identity to store, or {@code null} to let the schedule surface
     *         default it
     */
    private static String userIdForImport(String archivedUserId, String importerPrincipal) {
        if (archivedUserId == null || archivedUserId.isBlank()) {
            return archivedUserId; // no identity to carry over in the first place
        }
        if (importerPrincipal == null || archivedUserId.equals(importerPrincipal)) {
            return archivedUserId;
        }
        return null;
    }

    /**
     * Carries the owner of the schedule a merge is about to overwrite onto the
     * schedule replacing it, when {@link #userIdForImport} left the archived one
     * without an identity to run as.
     * <p>
     * The update is a full replace: {@code RestScheduleStore.applyDefaults} files a
     * schedule that arrives without a {@code userId} under the system scheduler, so
     * without this a re-promotion of the same agent stripped the owner an operator
     * had assigned on the target after the first import — every time. Two things
     * broke silently: Dream consolidation refuses to run as the system placeholder,
     * so the nightly job stopped after each promotion; and the placeholder is
     * exempt from the store's ownership guard, so a schedule that was
     * owner-protected became writable by every editor.
     * <p>
     * A merge updates what a schedule <em>does</em> — cron, message, agent — and
     * has no business changing who it runs as: that identity is target-deployment
     * state, assigned there, and the archive's own value has already been rejected
     * as foreign. The store's stored-owner guard runs inside the
     * {@code updateSchedule} call that follows this one, so a caller who may not
     * act on that identity is refused there, not here.
     */
    private static void keepOwnerOfOverwrittenSchedule(ScheduleConfiguration schedule, ScheduleConfiguration overwritten) {
        if (schedule.getUserId() == null || schedule.getUserId().isBlank()) {
            schedule.setUserId(overwritten.getUserId());
        }
    }

    /**
     * The stored schedule a merge is about to overwrite, so the import can put it
     * back when a later step fails.
     * <p>
     * {@code null} when it cannot be read — the caller then creates instead of
     * updating, because a schedule this import could not restore is one it must not
     * overwrite. That mirrors {@link #existingScheduleIdsByName}: a visible
     * duplicate beats an unrecoverable overwrite.
     */
    private ScheduleConfiguration readScheduleForRollback(String scheduleId) {
        try {
            return scheduleStore.readSchedule(scheduleId);
        } catch (Exception e) {
            LOGGER.warnf("Could not snapshot schedule '%s' before a merge would overwrite it — importing it as a new"
                    + " schedule instead: %s", LogSanitizer.sanitize(scheduleId), LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Puts an overwritten schedule back exactly as it was.
     * <p>
     * Deliberately through {@link IScheduleStore} rather than the REST bean the
     * import writes with: this is not a new write to be validated but the undo of
     * one. The bean would re-apply defaults and recompute {@code nextFire},
     * restoring something subtly different from what it replaced.
     */
    private void restoreScheduleQuietly(String scheduleId, ScheduleConfiguration previous) {
        try {
            scheduleStore.updateSchedule(scheduleId, previous);
        } catch (Exception e) {
            LOGGER.warnf("Rollback could not restore schedule '%s': %s",
                    LogSanitizer.sanitize(scheduleId), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    private void deleteScheduleQuietly(String scheduleId) {
        try {
            scheduleStore.deleteSchedule(scheduleId);
        } catch (Exception e) {
            LOGGER.warnf("Rollback could not delete schedule '%s': %s",
                    LogSanitizer.sanitize(scheduleId), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    // ==================== Rollback of a partial import ====================

    /**
     * Records the resources one import run created, so a failure part-way through
     * can be compensated with deletes.
     * <p>
     * An instance belongs to exactly one import run and never escapes it, which
     * keeps the service itself stateless — state lives in the call, not in the
     * singleton.
     */
    private static final class ImportTransaction {

        /**
         * A resource this import created, and the store that owns it. A connection also
         * carries the tenant and name its claim is filed under, taken at create time so
         * the rollback never has to read the document back.
         */
        private record CreatedResource(Class<?> storeClass, String id, Integer version, String connectionTenant, String connectionName) {

            CreatedResource(Class<?> storeClass, String id, Integer version) {
                this(storeClass, id, version, null, null);
            }

            boolean isConnection() {
                return connectionName != null;
            }
        }

        private final List<CreatedResource> created = new ArrayList<>();

        /**
         * What this import's provisional reliances on existing connections are filed
         * under ({@link IConnectionNameClaimStore#markReliedOn}): confirmed once it
         * landed, taken back when it rolls back.
         */
        private final String relianceToken = UUID.randomUUID().toString();

        /** A connection this import relies on, by the key of its name claim. */
        private record ReliedOn(String tenant, String name, String connectionId) {
        }

        private final Set<ReliedOn> reliances = new LinkedHashSet<>();

        void recordReliance(String tenant, String name, String connectionId) {
            reliances.add(new ReliedOn(tenant, name, connectionId));
        }

        /** The caller accepts an agent whose unresolvable steps were dropped. */
        private boolean allowIncomplete;

        /**
         * What the stores' save-time checks find in the documents this import writes
         * (they only log inside {@link LenientConfigWrite}), and the vault references
         * this instance lacks, and the export placeholders in what was written, for the
         * 201 body.
         */
        private final List<String> findings = new ArrayList<>();

        void addFindings(List<String> found) {
            found.stream().filter(finding -> !findings.contains(finding)).forEach(findings::add);
        }

        /**
         * Every reference the archive names but does not contain, as one line each —
         * the steps a create dropped.
         */
        private final List<String> dropped = new ArrayList<>();

        /**
         * What the caller should read: dropped steps first, then validation findings.
         */
        List<String> warnings() {
            List<String> all = new ArrayList<>();
            dropped.forEach(line -> all.add("dropped (not in the archive): " + line));
            all.addAll(findings);
            return all;
        }

        /**
         * A resource this import updated in place: the version its latest update
         * produced, which is where the one compensation for it restores over.
         */
        static final class TrackedUpdate {
            int latestImportedVersion;
            /** What the first update replaced — what a rollback writes back. */
            final Object original;

            TrackedUpdate(int latestImportedVersion, Object original) {
                this.latestImportedVersion = latestImportedVersion;
                this.original = original;
            }
        }

        /**
         * Keyed by store and id, so a resource merged twice keeps its first snapshot.
         */
        private final Map<String, TrackedUpdate> updated = new HashMap<>();

        TrackedUpdate trackedUpdate(Class<?> storeClass, String id) {
            return updated.get(storeClass.getName() + "/" + id);
        }

        TrackedUpdate recordTrackedUpdate(Class<?> storeClass, String id, int importedVersion, Object original) {
            var update = new TrackedUpdate(importedVersion, original);
            updated.put(storeClass.getName() + "/" + id, update);
            return update;
        }

        /**
         * Why this import wrote the agent with {@code signInterAgentMessages} off
         * although the archive had it on, or {@code null} when it did not. Reported in
         * {@link #HEADER_SIGNING_TURNED_OFF}.
         */
        private String signingTurnedOff;

        /**
         * Undo actions for things this import created that are not
         * {@code IResourceStore} resources — a schedule, for instance, lives in
         * {@link IScheduleStore} and has no version or descriptor.
         */
        private final List<Runnable> compensations = new ArrayList<>();

        /**
         * Set when a failure may have left a written configuration this transaction
         * cannot undo (an upgrade's writes): its rollback then keeps the connections it
         * created and the reliances it recorded.
         */
        private boolean referencesMayRemain;

        void recordCreated(Class<?> storeClass, IResourceId resourceId) {
            if (storeClass == null || resourceId == null || resourceId.getId() == null) {
                return;
            }
            created.add(new CreatedResource(storeClass, resourceId.getId(), resourceId.getVersion()));
        }

        /** A connection this import created, with the key of its name claim. */
        void recordCreatedConnection(IResourceId resourceId, String tenant, String name) {
            if (resourceId == null || resourceId.getId() == null || name == null) {
                return;
            }
            created.add(new CreatedResource(IConnectionStore.class, resourceId.getId(), resourceId.getVersion(), tenant, name));
        }

        void recordCompensation(Runnable undo) {
            if (undo != null) {
                compensations.add(undo);
            }
        }

        /** Newest first — compensating deletes undo creations in reverse order. */
        List<CreatedResource> createdNewestFirst() {
            List<CreatedResource> reversed = new ArrayList<>(created);
            Collections.reverse(reversed);
            return reversed;
        }

        /** Newest first, for the same reason. */
        List<Runnable> compensationsNewestFirst() {
            List<Runnable> reversed = new ArrayList<>(compensations);
            Collections.reverse(reversed);
            return reversed;
        }
    }

    /**
     * Deletes everything the failed import created, newest first, so a ZIP that
     * blows up on its last resource leaves no orphans behind.
     * <p>
     * Resources that already existed and were <em>updated</em> during a merge are
     * not deleted - they are not orphans - but their pre-import content is written
     * back by the compensations {@link #updateTracked} recorded, which run first.
     * <p>
     * Every step is guarded — a rollback failure is logged, never thrown, so it can
     * never mask the original error.
     * <p>
     * The reliances this import marked on existing connections are taken back only
     * once every reference it wrote is gone: after the compensations restored what
     * it updated and the configs it created are deleted. Taking one back can hand
     * the connection's deletion to this rollback (its creator rolled back earlier
     * and left it to the imports relying on it); with a restore or a delete that
     * failed, a config of this import could still reference it. Then the reliances
     * stay, and the connection is kept, at WARN.
     */
    private void rollbackCreatedResources(ImportTransaction transaction) {
        boolean clean = !transaction.referencesMayRemain;
        for (Runnable compensation : transaction.compensationsNewestFirst()) {
            try {
                compensation.run();
            } catch (Exception e) {
                clean = false;
                LOGGER.warnf("Rollback compensation failed: %s", LogSanitizer.sanitize(e.getMessage()));
            }
        }

        List<ImportTransaction.CreatedResource> created = transaction.createdNewestFirst();
        if (!created.isEmpty()) {
            LOGGER.warnf("Import failed — rolling back %d resource(s) created so far", created.size());
        }
        // Configurations first, connections after: a connection this import created
        // is removed only once nothing it wrote can still reference it.
        for (ImportTransaction.CreatedResource resource : created) {
            if (resource.isConnection()) {
                continue;
            }
            if (!deleteCreatedResource(resource)) {
                clean = false;
            }
            unregisterCapabilities(resource);
        }
        for (ImportTransaction.CreatedResource resource : created) {
            if (!resource.isConnection()) {
                continue;
            }
            if (clean) {
                rollbackCreatedConnection(resource);
            } else {
                LOGGER.warnf("Rollback kept connection '%s' (id %s), which this import created: a configuration it wrote could not be "
                        + "restored or deleted and may still reference ${connection:%s}. Once nothing references it, delete it by hand.",
                        LogSanitizer.sanitize(resource.connectionName()), LogSanitizer.sanitize(resource.id()),
                        LogSanitizer.sanitize(resource.connectionName()));
            }
        }

        if (clean) {
            releaseReliances(transaction);
        } else if (!transaction.reliances.isEmpty()) {
            for (ImportTransaction.ReliedOn reliance : transaction.reliances) {
                LOGGER.warnf("Rollback kept this import's reliance on connection '%s' (id %s): a configuration it wrote could not be restored "
                        + "or deleted and may still reference ${connection:%s}. The connection is kept. Once nothing references it, delete it "
                        + "by hand if it is not wanted.", LogSanitizer.sanitize(reliance.name()), LogSanitizer.sanitize(reliance.connectionId()),
                        LogSanitizer.sanitize(reliance.name()));
            }
        }
    }

    /**
     * Deletes a created resource and its descriptor. A connection's descriptor is
     * deleted only after its document is: with the document still stored, a
     * connection without a descriptor no longer resolves by name, and a retry
     * cannot create it again either ({@code RestConnectionStore} finds the live
     * document by id).
     *
     * @return whether the document itself was deleted; a descriptor that could not
     *         be is only logged
     */
    private boolean deleteCreatedResource(ImportTransaction.CreatedResource resource) {
        boolean deleted = false;
        try {
            resolveStore(resource.storeClass()).deleteAllPermanently(resource.id());
            deleted = true;
            LOGGER.debugf("Rollback deleted %s '%s' (v%s)",
                    resource.storeClass().getSimpleName(), LogSanitizer.sanitize(resource.id()), resource.version());
        } catch (Exception e) {
            LOGGER.warnf("Rollback could not delete %s '%s': %s",
                    resource.storeClass().getSimpleName(), LogSanitizer.sanitize(resource.id()), LogSanitizer.sanitize(e.getMessage()));
        }
        if (!deleted && resource.isConnection()) {
            return false;
        }
        try {
            documentDescriptorStore.deleteAllDescriptor(resource.id(), ChangeKind.ROLLBACK);
        } catch (Exception e) {
            LOGGER.warnf("Rollback could not delete descriptor of '%s': %s", LogSanitizer.sanitize(resource.id()),
                    LogSanitizer.sanitize(e.getMessage()));
        }
        return deleted;
    }

    /**
     * Rolls back a connection this import created — unless another import relies on
     * it.
     * <p>
     * Another import that found the name taken skipped its own create and wrote
     * configs referencing this one; deleting it would leave that agent with a
     * credential reference that resolves to nothing. A scan for references cannot
     * see that import's configs before they are written, so the name claim decides
     * instead: the connection is withdrawn first
     * ({@link IConnectionNameClaimStore#withdraw}), which does not happen while the
     * claim is marked as relied on, and once it has, makes every later reliance
     * fail ({@link #relyOnExisting}). Only after a successful withdrawal are the
     * document and its descriptor deleted, and then the claim is released.
     * <p>
     * A relied-on connection is left to its reliers: the claim records that this
     * import gave it up, and if every import relying on it rolls back too, the last
     * one removes it ({@link #releaseReliances}); one that landed keeps it.
     * Anything else short of a withdrawal keeps the connection and says so at WARN:
     * a claim on another connection, no claim at all (every connection this import
     * created has one, so a missing claim means the creator cannot know who else
     * references it), or a claim store that cannot be written. A delete that fails
     * after the withdrawal takes the withdrawal back, so the connection is held
     * normally again rather than stuck as being removed.
     * <p>
     * Not covered: a config written by hand, or saved through the API, that
     * references the connection while this import still runs. Nothing marks it, so
     * this rollback removes the connection from under it.
     */
    private void rollbackCreatedConnection(ImportTransaction.CreatedResource resource) {
        String id = resource.id();
        String tenant = resource.connectionTenant();
        String name = resource.connectionName();
        IConnectionNameClaimStore nameClaims;
        Withdrawal withdrawal;
        try {
            nameClaims = getRestResourceStore(IConnectionNameClaimStore.class);
            withdrawal = nameClaims.withdraw(tenant, name, id);
        } catch (Exception e) {
            LOGGER.warnf("Rollback kept connection '%s' (id %s): its name claim could not be withdrawn (%s), so whether another import relies "
                    + "on it is unknown. Delete it by hand if nothing references ${connection:%s}.", LogSanitizer.sanitize(name),
                    LogSanitizer.sanitize(id), e.getClass().getSimpleName(), LogSanitizer.sanitize(name));
            return;
        }
        if (withdrawal == Withdrawal.LEFT_TO_RELIERS) {
            LOGGER.warnf("Rollback kept connection '%s' (id %s): another import relies on it. It stays while that import runs and once it has "
                    + "landed; if that import rolls back too, it removes the connection.", LogSanitizer.sanitize(name), LogSanitizer.sanitize(id));
            return;
        }
        if (withdrawal != Withdrawal.WITHDRAWN) {
            LOGGER.warnf("Rollback kept connection '%s' (id %s): %s", LogSanitizer.sanitize(name), LogSanitizer.sanitize(id),
                    whyNotWithdrawn(nameClaims, tenant, name, id));
            return;
        }
        removeWithdrawnConnection(resource, nameClaims);
    }

    /**
     * Deletes a connection whose withdrawal the caller holds, then releases its
     * claim; a delete that fails takes the withdrawal back.
     */
    private void removeWithdrawnConnection(ImportTransaction.CreatedResource resource, IConnectionNameClaimStore nameClaims) {
        String id = resource.id();
        String tenant = resource.connectionTenant();
        String name = resource.connectionName();
        if (!deleteCreatedResource(resource)) {
            try {
                nameClaims.cancelWithdrawal(tenant, name, id);
            } catch (RuntimeException e) {
                LOGGER.warnf("Connection '%s' (id %s) could not be deleted by the rollback and stays marked as being removed (%s); imports that "
                        + "reference it are refused with 409 until it is deleted by hand.", LogSanitizer.sanitize(name), LogSanitizer.sanitize(id),
                        e.getClass().getSimpleName());
            }
            return;
        }
        try {
            nameClaims.releaseConnection(tenant, name, id);
        } catch (RuntimeException e) {
            LOGGER.warnf("Rollback deleted connection '%s' (id %s) but could not release its name claim (%s); the next create of the name takes "
                    + "it over.", LogSanitizer.sanitize(name), LogSanitizer.sanitize(id), e.getClass().getSimpleName());
        }
    }

    /**
     * Takes back the provisional reliances of an import that rolls back
     * ({@link IConnectionNameClaimStore#releaseReliance}): none of its configs
     * reference those connections any more. Where that leaves a connection whose
     * creator rolled back earlier and gave it up to its reliers, with no reliance
     * left, this import holds the withdrawal now and removes the connection in the
     * creator's place. A reliance that cannot be taken back stays — the connection
     * is kept, which is the safe side — and is logged.
     */
    private void releaseReliances(ImportTransaction transaction) {
        if (transaction.reliances.isEmpty()) {
            return;
        }
        IConnectionNameClaimStore nameClaims;
        try {
            nameClaims = getRestResourceStore(IConnectionNameClaimStore.class);
        } catch (Exception e) {
            LOGGER.warnf("Rollback could not take back this import's reliance on %d connection(s) (%s); they stay marked as relied on",
                    transaction.reliances.size(), e.getClass().getSimpleName());
            return;
        }
        for (ImportTransaction.ReliedOn reliance : transaction.reliances) {
            boolean handedOff;
            try {
                handedOff = nameClaims.releaseReliance(reliance.tenant(), reliance.name(), reliance.connectionId(), transaction.relianceToken);
            } catch (RuntimeException e) {
                LOGGER.warnf("Rollback could not take back this import's reliance on connection '%s' (id %s) (%s); it stays marked as relied on",
                        LogSanitizer.sanitize(reliance.name()), LogSanitizer.sanitize(reliance.connectionId()), e.getClass().getSimpleName());
                continue;
            }
            if (handedOff) {
                LOGGER.infof("Rollback removes connection '%s' (id %s): the import that created it rolled back and left it to the imports relying "
                        + "on it, and none is left", LogSanitizer.sanitize(reliance.name()), LogSanitizer.sanitize(reliance.connectionId()));
                removeWithdrawnConnection(new ImportTransaction.CreatedResource(IConnectionStore.class, reliance.connectionId(), null,
                        reliance.tenant(), reliance.name()), nameClaims);
            }
        }
    }

    /**
     * Makes the reliances of an import that landed permanent
     * ({@link IConnectionNameClaimStore#confirmReliance}). One that cannot be stays
     * provisional — still a reliance, so the connection is kept — and is logged.
     */
    private void confirmReliances(ImportTransaction transaction) {
        if (transaction.reliances.isEmpty()) {
            return;
        }
        IConnectionNameClaimStore nameClaims;
        try {
            nameClaims = getRestResourceStore(IConnectionNameClaimStore.class);
        } catch (Exception e) {
            LOGGER.warnf("Could not confirm this import's reliance on %d connection(s) (%s); they stay marked as relied on",
                    transaction.reliances.size(), e.getClass().getSimpleName());
            return;
        }
        for (ImportTransaction.ReliedOn reliance : transaction.reliances) {
            try {
                nameClaims.confirmReliance(reliance.tenant(), reliance.name(), reliance.connectionId(), transaction.relianceToken);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not confirm this import's reliance on connection '%s' (id %s) (%s); it stays marked as relied on",
                        LogSanitizer.sanitize(reliance.name()), LogSanitizer.sanitize(reliance.connectionId()), e.getClass().getSimpleName());
            }
        }
    }

    /** The reason, for the log, that a connection could not be withdrawn. */
    private static String whyNotWithdrawn(IConnectionNameClaimStore nameClaims, String tenant, String name, String id) {
        Optional<NameClaim> claim;
        try {
            claim = nameClaims.find(tenant, name);
        } catch (RuntimeException e) {
            return "its name claim refused the withdrawal, and could not be read to say why (" + e.getClass().getSimpleName() + ")";
        }
        if (claim.isEmpty()) {
            return "it has no name claim, so whether another import relies on it cannot be known. Delete it by hand if nothing references "
                    + "${connection:" + name + "}";
        }
        if (!id.equals(claim.get().connectionId())) {
            return "its name claim holds another connection (" + claim.get().connectionId() + ")";
        }
        return "it is already being removed";
    }

    /**
     * Takes a rolled-back Agent back out of the capability index.
     *
     * <p>
     * {@link #createNewAgent} registers an imported Agent's skills, and the index
     * is a process-local map that nothing else prunes. Without this, a ZIP that
     * created an Agent and then failed on a later resource deleted the Agent row
     * while leaving its skills in the index, so {@code findBySkill} and A2A
     * discovery answered with an agent id that no longer exists — until the next
     * restart.
     * </p>
     */
    private void unregisterCapabilities(ImportTransaction.CreatedResource resource) {
        if (!IAgentStore.class.equals(resource.storeClass())) {
            return;
        }
        try {
            CDI.current().select(CapabilityRegistryService.class).get().unregister(resource.id());
        } catch (Exception e) {
            LOGGER.warnf("Rollback could not clear the capability registration of Agent '%s': %s",
                    LogSanitizer.sanitize(resource.id()), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Removes a directory an import unzipped into. Import unpacks every ZIP into
     * {@code tmp/import/<uuid>/}; without this the tree survives every request and
     * the directory grows without bound.
     */
    private static void deleteTempDirectoryQuietly(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOGGER.debugf("Could not delete temp file %s: %s", path, e.getMessage());
                }
            });
        } catch (IOException e) {
            LOGGER.warnf("Could not clean up temp import directory %s: %s", directory, e.getMessage());
        }
    }

    // ==================== Shared helpers ====================

    private void updateDocumentDescriptor(Path directoryPath, URI oldUri, URI newUri) {
        updateDocumentDescriptor(directoryPath, Collections.singletonList(oldUri), Collections.singletonList(newUri));
    }

    private void updateDocumentDescriptor(Path directoryPath, List<URI> oldUris, List<URI> newUris) {

        IntStream.range(0, oldUris.size()).forEach(idx -> {
            try {
                URI oldUri = oldUris.get(idx);
                IResourceId oldResourceId = RestUtilities.extractResourceId(oldUri);
                if (oldResourceId != null) {
                    // Optional: the version is written either way, and an archive without
                    // its descriptor file must still move the descriptor and record the
                    // version, or the merged version has neither.
                    DocumentDescriptor zipDescriptor = readDocumentDescriptorFromFileOrNull(directoryPath, oldResourceId);

                    URI newUri = newUris.get(idx);
                    IResourceId newResourceId = RestUtilities.extractResourceId(newUri);

                    if (newResourceId != null) {
                        // Use documentDescriptorStore directly instead of the REST layer's
                        // patchDescriptor. CDI-direct resource updates bypass the
                        // DocumentDescriptorFilter, so the descriptor stays at its original
                        // version.
                        try {
                            IResourceId currentDescriptorId = documentDescriptorStore.getCurrentResourceId(newResourceId.getId());
                            if (currentDescriptorId != null && currentDescriptorId.getVersion() < newResourceId.getVersion() - 1) {
                                // An earlier save never moved it: the update below moves it by one
                                // version, so the ones it missed come first (NONE: only the
                                // version this import wrote is this import's to record).
                                URI previous = URI.create(newUri.toString().substring(0, newUri.toString().lastIndexOf('=') + 1)
                                        + (newResourceId.getVersion() - 1));
                                documentDescriptorStore.advanceDescriptor(newResourceId.getId(), previous, ChangeKind.NONE);
                                currentDescriptorId = documentDescriptorStore.getCurrentResourceId(newResourceId.getId());
                            }
                            if (currentDescriptorId != null) {
                                DocumentDescriptor existingDescriptor = documentDescriptorStore.readDescriptor(
                                        currentDescriptorId.getId(), currentDescriptorId.getVersion());
                                IResourceId described = existingDescriptor.getResource() == null
                                        ? null
                                        : RestUtilities.extractResourceId(existingDescriptor.getResource());
                                if (described != null && described.getVersion() != null
                                        && described.getVersion() > newResourceId.getVersion()) {
                                    // A save after this import's write moved the descriptor on: it stays
                                    // that save's, and only the imported version is recorded.
                                    documentDescriptorStore.recordChange(newUri, ChangeKind.IMPORT);
                                    return;
                                }

                                // Apply name/description from the ZIP's descriptor
                                if (zipDescriptor != null && zipDescriptor.getName() != null) {
                                    existingDescriptor.setName(zipDescriptor.getName());
                                }
                                if (zipDescriptor != null && zipDescriptor.getDescription() != null) {
                                    existingDescriptor.setDescription(zipDescriptor.getDescription());
                                }
                                // Update the resource URI to point to the new version
                                existingDescriptor.setResource(newUri);
                                // Only name and description are taken from the ZIP, so ownership is
                                // unchanged here — but a descriptor written before the access index
                                // existed acquires one on this write rather than staying unlistable
                                // until the backfill migration runs.
                                DescriptorAccess.rebuildIndex(existingDescriptor);

                                if (currentDescriptorId.getVersion() < newResourceId.getVersion()) {
                                    // MERGE path: descriptor version is behind the resource version
                                    // (e.g., descriptor v1 but resource v2). Use updateDescriptor to
                                    // bump the descriptor version. This prevents the
                                    // DocumentDescriptorFilter from creating a duplicate when it
                                    // sees the 201 response with the new resource version.
                                    documentDescriptorStore.updateDescriptor(
                                            currentDescriptorId.getId(), currentDescriptorId.getVersion(), existingDescriptor,
                                            ChangeKind.IMPORT);
                                } else {
                                    // CREATE path: descriptor version already matches the resource
                                    // version (both v1). Use setDescriptor for an in-place update
                                    // without archiving to history. This avoids conflicts with
                                    // subsequent setOriginIdOnDescriptor calls.
                                    // NONE: the create was recorded when the descriptor was born.
                                    documentDescriptorStore.setDescriptor(
                                            currentDescriptorId.getId(), currentDescriptorId.getVersion(), existingDescriptor,
                                            ChangeKind.NONE);
                                    if (newResourceId.getVersion() > 1) {
                                        // A merge whose version a later save's catch-up filled in, which
                                        // records nothing. Adds nothing when it is recorded already.
                                        documentDescriptorStore.recordChange(newUri, ChangeKind.IMPORT);
                                    }
                                }
                            }
                        } catch (IResourceStore.ResourceNotFoundException e) {
                            // No existing descriptor — create one for the new resource.
                            //
                            // The ZIP's descriptor is UNTRUSTED input as far as ownership goes: it
                            // was written by another deployment, where the same principal and team
                            // names mean something else, and honouring it would let a file decide
                            // who owns a resource here and who it is shared with — publishing it,
                            // or filing it under someone else's name, with none of the checks the
                            // sharing API applies. Strip that, then stamp the importing user, so
                            // an import is owned by whoever performed it.
                            DocumentDescriptor born = zipDescriptor != null
                                    ? DescriptorAccess.stripOwnership(zipDescriptor)
                                    : createDocumentDescriptor(newUri);
                            born.setResource(newUri);
                            documentDescriptorStore.createDescriptor(newResourceId.getId(), newResourceId.getVersion(),
                                    resourceAccessGuard.stampNewDescriptor(born), ChangeKind.IMPORT);
                        }
                    }
                }
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceModifiedException e) {
                LOGGER.error(e.getLocalizedMessage(), e);
            }
        });
    }

    /**
     * Moves the descriptor of a resource a merge updated in-process to the new
     * version, recording it as an {@code IMPORT}. A failure is logged: the content
     * is written, and only the listing lags.
     */
    private void advanceMergedDescriptor(String id, URI written) {
        try {
            documentDescriptorStore.advanceDescriptor(id, written, ChangeKind.IMPORT);
        } catch (Exception e) {
            LOGGER.warnf("Merged '%s' but could not move its descriptor to %s: %s", LogSanitizer.sanitize(id),
                    LogSanitizer.sanitize(String.valueOf(written)), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * The archive's descriptor of a resource, or {@code null} when the archive has
     * none or it cannot be read: it only carries the name and description.
     */
    private DocumentDescriptor readDocumentDescriptorFromFileOrNull(Path directoryPath, IResourceId resourceId) {
        try {
            return readDocumentDescriptorFromFile(directoryPath, resourceId);
        } catch (IOException e) {
            LOGGER.debugf("No readable descriptor for %s in the archive: %s", LogSanitizer.sanitize(resourceId.getId()),
                    LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    private DocumentDescriptor readDocumentDescriptorFromFile(Path workflowPath, IResourceId resourceId) throws IOException {
        Path filePath = Paths.get(FileUtilities.buildPath(workflowPath.toString(), resourceId.getId() + ".descriptor.json"));
        String oldDocumentDescriptorFile = readFile(filePath);
        return jsonSerialization.deserialize(oldDocumentDescriptorFile, DocumentDescriptor.class);
    }

    private String replaceURIs(String resourceString, List<URI> oldUris, List<URI> newUris) throws CallbackMatcher.CallbackMatcherException {
        Map<String, String> uriMap = toMap(oldUris, newUris);
        CallbackMatcher callbackMatcher = new CallbackMatcher(EDDI_URI_PATTERN);
        return callbackMatcher.replaceMatches(resourceString, matchResult -> {
            String match = matchResult.group();
            String key = match.substring(1, match.length() - 1);
            return uriMap.containsKey(key) ? "\"" + uriMap.get(key) + "\"" : null;
        });
    }

    private Map<String, String> toMap(List<URI> oldUris, List<URI> newUris) {
        Map<String, String> ret = new LinkedHashMap<>();
        for (int i = 0; i < oldUris.size(); i++) {
            ret.put(oldUris.get(i).toString(), newUris.get(i).toString());
        }
        return ret;
    }

    /**
     * Looks up a REST store bean directly through CDI.
     * <p>
     * No REST proxy is involved despite the name: the MP REST Client proxy strips
     * response headers (Location, X-Resource-URI) and runs on the Vert.x IO event
     * loop, which deadlocks during import. It therefore cannot throw
     * {@code RestInterfaceFactoryException} either — that checked exception used to
     * be declared here and propagated through a dozen signatures, telling every
     * reader a REST call was happening.
     */
    private <T> T getRestResourceStore(Class<T> clazz) {
        return CDI.current().select(clazz).get();
    }

    /** Guards against a pathological (or cyclic-looking) nested step config. */
    private static final int MAX_PRUNE_DEPTH = 10;

    /**
     * Notes every reference of a step that names a file the archive lacks, so the
     * caller learns exactly what the import could not resolve.
     */
    private void recordDropped(ImportTransaction transaction, Path workflowPath, WorkflowConfiguration.WorkflowStep step,
                               boolean wholeStep) {
        List<String> missing = new ArrayList<>();
        collectMissing(step.getConfig(), workflowPath, 0, missing);
        collectMissing(step.getExtensions(), workflowPath, 0, missing);
        String where = (workflowPath.getParent() != null ? "workflow " + workflowPath.getParent().getFileName() + " v" : "workflow v")
                + workflowPath.getFileName();
        for (String reference : missing) {
            transaction.dropped.add(where + ", step " + step.getType() + (wholeStep ? " (step dropped)" : " (entry dropped)") + ": "
                    + reference);
        }
    }

    /**
     * Removes from each carried parser document every entry naming a configuration
     * the archive does not contain — a dictionary a selective export left out — and
     * records each one, as {@link #withoutUnresolvableReferences} does for a
     * workflow step. Create only: the parser task merges the document's extensions
     * at deploy time, so the reference would name a dictionary this deployment does
     * not have. A document answering several references is handled once.
     */
    private void dropUnresolvableParserEntries(List<ParserConfiguration> parsers, List<URI> parserUris, Path workflowPath,
                                               ImportTransaction transaction) {
        Set<ParserConfiguration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        String where = (workflowPath.getParent() != null ? "workflow " + workflowPath.getParent().getFileName() + " v" : "workflow v")
                + workflowPath.getFileName();
        for (int i = 0; i < parsers.size(); i++) {
            ParserConfiguration parser = parsers.get(i);
            if (parser == null || parser.getExtensions() == null || !seen.add(parser)) {
                continue;
            }
            List<String> missing = new ArrayList<>();
            collectMissing(parser.getExtensions(), workflowPath, 0, missing);
            if (missing.isEmpty()) {
                continue;
            }
            LOGGER.warnf("Import drops %d entr(y/ies) of parser document %s: the archive does not contain them", missing.size(),
                    LogSanitizer.sanitize(String.valueOf(parserUris.get(i))));
            for (String reference : missing) {
                transaction.dropped.add(where + ", parser document " + LogSanitizer.sanitize(String.valueOf(parserUris.get(i)))
                        + " (entry dropped): " + reference);
            }
            pruneMissingEntries(parser.getExtensions(), workflowPath, 0);
        }
    }

    private void collectMissing(Object node, Path workflowPath, int depth, List<String> sink) {
        if (node == null || depth > MAX_PRUNE_DEPTH) {
            return;
        }
        if (node instanceof Map<?, ?> map) {
            if (map.get(WorkflowExtensions.KEY_URI) instanceof String uriString && isMissingFromArchive(uriString, workflowPath)) {
                sink.add(describeMissing(uriString));
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (WorkflowExtensions.KEY_URI.equals(entry.getKey()) && entry.getValue() instanceof String) {
                    continue;
                }
                // A reference the importer reads is any quoted eddi:// string of a
                // config type, not only one under a "uri" key: checked here at the
                // map's own depth, like the uri above.
                if (entry.getValue() instanceof String value) {
                    if (isMissingFromArchive(value, workflowPath)) {
                        sink.add(describeMissing(value));
                    }
                } else {
                    collectMissing(entry.getValue(), workflowPath, depth + 1, sink);
                }
            }
        } else if (node instanceof List<?> list) {
            // Elements one level down, as referencesMissingFile and pruning count them.
            list.forEach(element -> collectMissing(element, workflowPath, depth + 1, sink));
        } else if (node instanceof String value && isMissingFromArchive(value, workflowPath)) {
            sink.add(describeMissing(value));
        }
    }

    private static String describeMissing(String uriString) {
        String reference = uriString.trim();
        WorkflowExtensions.ExtensionType type = WorkflowExtensions.typeOf(URI.create(reference));
        return LogSanitizer.sanitize(reference) + (type == null ? "" : " (no ." + type.fileExtension() + ".json file in the archive)");
    }

    /**
     * Refuses a create whose archive names configurations it does not contain,
     * listing every one. An agent imported without them deploys and then cannot
     * answer (its LLM step is gone), which is worse than a refusal the operator can
     * act on; {@code allowIncomplete=true} is the explicit way to take it anyway.
     */
    private static void requireCompleteArchive(ImportTransaction transaction) {
        if (transaction.dropped.isEmpty() || transaction.allowIncomplete) {
            return;
        }
        String message = "The archive references " + transaction.dropped.size() + " configuration(s) it does not contain, so the "
                + "imported agent would be incomplete. Export the agent again with everything it uses, or pass "
                + "allowIncomplete=true to import it without those steps.";
        throw new WebApplicationException(message, Response.status(422)
                .entity(Map.of("error", message, "missing", List.copyOf(transaction.dropped), "hint", "allowIncomplete=true"))
                .type(MediaType.APPLICATION_JSON).build());
    }

    /**
     * Reads every workflow the archive's agent names, exactly as the import will
     * (legacy URIs and vault references normalized), and refuses with 422 when one
     * names a configuration the archive does not contain — before anything is
     * written. A workflow the scan cannot read is left to the import itself, which
     * reports it on its own terms.
     */
    private void preScanForMissingReferences(Path archiveRoot, ImportTransaction transaction) throws IOException {
        ImportTransaction scan = new ImportTransaction();
        for (var agentFilePath : singleAgentFileIn(archiveRoot)) {
            try {
                String agentFileString = normalizeVaultReferences(normalizeLegacyUris(readFile(agentFilePath)));
                AgentConfiguration agentConfig = jsonSerialization.deserialize(agentFileString, AgentConfiguration.class);
                if (agentConfig == null || agentConfig.getWorkflows() == null) {
                    continue;
                }
                for (URI workflowUri : new LinkedHashSet<>(sameSpellingPerResource(agentConfig.getWorkflows()))) {
                    IResourceId workflowId = RestUtilities.extractResourceId(workflowUri);
                    if (workflowId == null) {
                        continue;
                    }
                    var dir = Paths.get(FileUtilities.buildPath(archiveRoot.toString(), workflowId.getId(),
                            String.valueOf(workflowId.getVersion())));
                    if (!Files.isDirectory(dir)) {
                        continue;
                    }
                    try (var workflowFiles = Files.newDirectoryStream(dir,
                            file -> file.toString().endsWith(".workflow.json") || file.toString().endsWith(".package.json"))) {
                        for (Path workflowFilePath : workflowFiles) {
                            String workflowFileString = normalizeVaultReferences(normalizeLegacyUris(readFile(workflowFilePath)));
                            withoutUnresolvableReferences(workflowFileString, workflowFilePath.getParent(), scan);
                            List<URI> parserUris = carriedParserUris(workflowFileString, workflowFilePath.getParent());
                            dropUnresolvableParserEntries(
                                    readResources(parserUris, workflowFilePath.getParent(), PARSER_EXT, ParserConfiguration.class, false),
                                    parserUris, workflowFilePath.getParent(), scan);
                        }
                    }
                }
            } catch (IOException | CallbackMatcher.CallbackMatcherException | RuntimeException unreadable) {
                LOGGER.debugf("Pre-scan of the archive skipped a document: %s", LogSanitizer.sanitize(unreadable.getMessage()));
            }
        }
        if (!scan.dropped.isEmpty()) {
            transaction.dropped.addAll(scan.dropped);
            requireCompleteArchive(transaction);
        }
    }

    /**
     * The vault references of an imported LLM config this instance cannot resolve —
     * told only to a caller who may read secret metadata (an administrator, as for
     * {@code GET /secretstore/secrets}). Anyone else importing would otherwise
     * learn, reference by reference, whether a secret exists, in any tenant the
     * archive names.
     */
    private List<String> missingVaultReferences(LlmConfiguration config) {
        if (resourceAccessGuard == null || !resourceAccessGuard.isAdmin()) {
            return List.of();
        }
        try {
            var provider = CDI.current().select(ISecretProvider.class);
            if (provider.isUnsatisfied() || !provider.get().isAvailable()) {
                return List.of();
            }
            return ImportVaultReferences.missing(jsonSerialization.serialize(config), ImportVaultReferences.existsIn(provider.get()))
                    .stream().map(problem -> "imported LLM configuration: " + problem).toList();
        } catch (Exception e) {
            LOGGER.debugf("Could not check vault references of an imported LLM config: %s", LogSanitizer.sanitize(e.getMessage()));
            return List.of();
        }
    }

    /**
     * Where an imported document carries the export placeholder
     * {@code ${vault:REDACTED}} ({@link ImportRedactedPlaceholders}) &mdash; told
     * to every caller, for every config type: the placeholder is in the archive the
     * caller sent and names no secret of this instance. Each finding is labelled
     * with the document it is in: the transaction keeps one finding per message, so
     * two documents carrying the placeholder at the same path (two HTTP-call
     * configurations with one {@code request.path}) need different messages, or the
     * second would be dropped as a repeat of the first.
     */
    private List<String> redactedPlaceholders(Object document, Set<String> ignoredPaths, String identity) {
        if (document == null) {
            return List.of();
        }
        try {
            return ImportRedactedPlaceholders.labelled(ImportRedactedPlaceholders.findIn(document, ignoredPaths), identity);
        } catch (Exception e) {
            // Not silent: a document that could not be checked is exactly the case the
            // check exists for.
            LOGGER.warnf("Could not check an imported %s for export placeholders (${vault:REDACTED}): %s",
                    document.getClass().getSimpleName(), LogSanitizer.sanitize(e.getMessage()));
            return List.of();
        }
    }

    /** The warnings a create import answered with; empty when it had none. */
    private static List<String> importWarningsOf(Response imported) {
        if (imported.getEntity() instanceof Map<?, ?> body && body.get("warnings") instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }

    /**
     * The archived workflow with every reference this archive cannot satisfy
     * removed — for the <em>create</em> strategy only.
     * <p>
     * A selective export writes the workflow whole, references to the configs it
     * left out included, because that is what {@code strategy=merge} needs: it
     * answers such a reference from this deployment's own copy
     * ({@link #readResource} → {@link #createOrUpdateResources}), and a workflow
     * arriving without the step would instead <em>delete</em> that step from the
     * live target the merge writes to. A create has no such copy to fall back on,
     * so the step cannot be honoured and used to fail the whole import with "The
     * archive references … but does not contain …" — an instruction the operator
     * could not act on, because the product had written the archive.
     * <p>
     * Dropping it here rather than pruning on export keeps the two strategies
     * honest about their own needs, and matches what {@link ZipResourceSource}
     * already does on the upgrade path (a referenced file the archive lacks is
     * skipped, not fatal). A step whose own {@code config.uri} is missing is
     * dropped entirely; a nested reference — a parser's regular dictionaries, say —
     * has just its list entry removed, so the step itself survives. It is logged at
     * WARN, so an archive that is incomplete for any other reason says so instead
     * of quietly producing a smaller agent.
     *
     * @return the serialized workflow, and the string unchanged when nothing had to
     *         be dropped
     */
    private String withoutUnresolvableReferences(String workflowFileString, Path workflowPath, ImportTransaction transaction)
            throws IOException {
        WorkflowConfiguration workflow = jsonSerialization.deserialize(workflowFileString, WorkflowConfiguration.class);
        if (workflow == null || workflow.getWorkflowSteps() == null) {
            return workflowFileString;
        }

        List<WorkflowConfiguration.WorkflowStep> kept = new ArrayList<>();
        boolean dropped = false;
        for (WorkflowConfiguration.WorkflowStep step : workflow.getWorkflowSteps()) {
            if (step == null) {
                continue;
            }
            if (referencesMissingFile(step.getConfig(), workflowPath, 0)) {
                LOGGER.warnf("Import drops the '%s' step: the archive references a configuration it does not contain",
                        LogSanitizer.sanitize(String.valueOf(step.getType())));
                recordDropped(transaction, workflowPath, step, true);
                dropped = true;
                continue;
            }
            if (referencesMissingFile(step.getExtensions(), workflowPath, 0)) {
                recordDropped(transaction, workflowPath, step, false);
            }
            dropped |= pruneMissingEntries(step.getExtensions(), workflowPath, 0);
            kept.add(step);
        }

        if (!dropped) {
            // Serializing a workflow nothing was dropped from would rewrite every
            // archived workflow through this deployment's model on every import.
            return workflowFileString;
        }
        workflow.setWorkflowSteps(kept);
        return jsonSerialization.serialize(workflow);
    }

    /**
     * True when this node, or anything nested in it, names a file the archive
     * lacks.
     */
    private boolean referencesMissingFile(Object node, Path workflowPath, int depth) {
        if (node == null || depth > MAX_PRUNE_DEPTH) {
            return false;
        }
        if (node instanceof String value) {
            // A bare string reference, e.g. a list element: the importer reads every
            // quoted eddi:// string of a config type, not only one under "uri".
            return isMissingFromArchive(value, workflowPath);
        }
        if (node instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                // A string value is this node's own reference (the "uri" key's or any
                // other key's), checked at this depth; a container is walked.
                if (value instanceof String reference
                        ? isMissingFromArchive(reference, workflowPath)
                        : referencesMissingFile(value, workflowPath, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof List<?> list) {
            for (Object element : list) {
                if (referencesMissingFile(element, workflowPath, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Removes what names a file the archive lacks, so nothing reported as dropped
     * stays behind for the importer to read: a list entry that references one
     * anywhere inside it, and a map entry whose value is such a reference itself (a
     * string, or a map with its own missing {@code uri}). A map entry that only
     * contains one deeper is walked instead, so a list of dictionaries loses the
     * missing entry, not the whole list. True if anything went.
     */
    private boolean pruneMissingEntries(Object node, Path workflowPath, int depth) {
        if (node == null || depth > MAX_PRUNE_DEPTH) {
            return false;
        }
        boolean pruned = false;
        if (node instanceof Map<?, ?> map) {
            // A nested map's own uri sits one level down: only within the depth
            // detection reaches, or a reference it cannot see would go unreported.
            pruned = map.values().removeIf(value -> value instanceof String reference
                    ? isMissingFromArchive(reference, workflowPath)
                    : depth < MAX_PRUNE_DEPTH && value instanceof Map<?, ?> nested
                            && nested.get(WorkflowExtensions.KEY_URI) instanceof String uri && isMissingFromArchive(uri, workflowPath));
            for (Object value : map.values()) {
                pruned |= pruneMissingEntries(value, workflowPath, depth + 1);
            }
        } else if (node instanceof List<?> list) {
            pruned = list.removeIf(element -> referencesMissingFile(element, workflowPath, depth + 1));
            for (Object element : list) {
                pruned |= pruneMissingEntries(element, workflowPath, depth + 1);
            }
        }
        return pruned;
    }

    /**
     * Whether a URI names an extension config the archive does not carry. Anything
     * that is not an extension resource — a parser dictionary type, say — is never
     * dropped, and neither is a URI {@link #readResource} would reject on its own
     * account.
     */
    private boolean isMissingFromArchive(String uriString, Path workflowPath) {
        if (!uriString.trim().startsWith("eddi://")) {
            // Every string value is asked; only an eddi:// one is a reference the
            // importer reads.
            return false;
        }
        URI uri;
        IResourceId resourceId;
        try {
            // Trimmed: the workflow store trims a padded reference before it stores
            // it, so a padded name of a missing config would land as a dangling one.
            uri = URI.create(uriString.trim());
            resourceId = RestUtilities.extractResourceId(uri);
        } catch (IllegalArgumentException e) {
            return false;
        }
        WorkflowExtensions.ExtensionType type = WorkflowExtensions.typeOf(uri);
        if (type == null || resourceId == null || resourceId.getId() == null) {
            return false;
        }
        if (PARSER_EXT.equals(type.fileExtension())) {
            // Archives written before parser documents travelled carry the step and
            // not the document. Dropping the step would leave the agent unable to
            // parse any input, so such a reference is left as those archives always
            // imported it — see carriedParserUris.
            return false;
        }
        return !Files.exists(createResourcePath(workflowPath, resourceId.getId(), type.fileExtension()));
    }

    /**
     * The LLM references a workflow still spells with the 5.x authority, in their
     * normalized (v6) form. Read from the raw text, before normalization erases the
     * difference.
     */
    static Set<String> legacyLlmUris(String rawWorkflow) {
        Set<String> found = new HashSet<>();
        var matcher = Pattern.compile("\"" + Pattern.quote(LEGACY_LLM_AUTHORITY) + "[^\"]*\"").matcher(rawWorkflow);
        while (matcher.find()) {
            String quoted = normalizeLegacyUris(matcher.group());
            found.add(quoted.substring(1, quoted.length() - 1));
        }
        return found;
    }

    /**
     * Loads every config a workflow references from the unzipped archive.
     * <p>
     * A config that cannot be read fails the import with a 400 naming the file.
     * Returning null instead put that null straight into the list handed to
     * {@code store.create(...)}, so a selectively-exported ZIP — whose workflow
     * still carries the URIs of the files the export left out — died with a bare
     * NullPointerException surfaced as a 500 whose message was literally "null".
     *
     * @param isMerge
     *            whether this is a merge import, where a resource the archive does
     *            not carry is answered from the local deployment instead
     */
    private <T> List<T> readResources(List<URI> uris, Path workflowPath, String extension, Class<T> clazz,
                                      boolean isMerge) {
        return readResources(uris, workflowPath, extension, clazz, isMerge, Set.of());
    }

    /**
     * @param v5LlmUris
     *            the LLM references the workflow spelled with the 5.x authority
     *            (already normalized); only those documents are migrated with the
     *            5.x defaults ({@code LegacyDocumentMigrations#llm}), so a workflow
     *            mixing 5.x and v6 references migrates each one on its own
     */
    private <T> List<T> readResources(List<URI> uris, Path workflowPath, String extension, Class<T> clazz,
                                      boolean isMerge, Set<String> v5LlmUris) {
        // The archive file is named by id alone, so references to one id in several
        // versions (or spellings) all read the same file: it is decoded once and the
        // same object answers each of them. Decoding it per reference kept a full copy
        // per alias alive in this list, and createOrUpdateResources writes it once.
        Map<String, T> decodedById = new HashMap<>();
        List<T> resources = new ArrayList<>(uris.size());
        for (URI uri : uris) {
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            String key = resourceId == null || resourceId.getId() == null
                    ? null
                    : resourceId.getId() + "|" + v5LlmUris.contains(uri.toString());
            T resource = key == null ? null : decodedById.get(key);
            if (resource == null) {
                resource = readResource(uri, workflowPath, extension, clazz, isMerge, v5LlmUris);
                if (resource != null && key != null) {
                    decodedById.put(key, resource);
                }
            }
            resources.add(resource);
        }
        return resources;
    }

    @SuppressWarnings("unchecked")
    private <T> T readResource(URI uri, Path workflowPath, String extension, Class<T> clazz, boolean isMerge, Set<String> v5LlmUris) {
        IResourceId resourceId = RestUtilities.extractResourceId(uri);
        if (resourceId == null || resourceId.getId() == null) {
            throw new BadRequestException("The archive references '" + uri + "', which carries no resource id.");
        }

        Path resourcePath = createResourcePath(workflowPath, resourceId.getId(), extension);
        if (!Files.exists(resourcePath)) {
            if (isMerge) {
                // A merge never needs the content of a resource the archive left out:
                // createOrUpdateResources answers the reference from the local copy, or
                // fails naming it when there is none. EDDI's own selective export omits
                // the file while leaving the reference in the workflow, so rejecting it
                // here made the product refuse archives it had just written.
                //
                // Whether the caller happened to name the id makes no difference. The
                // preview lists that reference as a row, the Manager's wizard ticks
                // every row it is given and posts them all back as selectedResources,
                // so treating a named id as proof of a broken archive answered 400 to
                // the product's own default selection — while the one case that really
                // is broken, a reference nothing can answer, is caught downstream with
                // a message naming the resource.
                LOGGER.debugf("Archive omits %s for resource %s — keeping this deployment's copy",
                        resourcePath.getFileName(), resourceId.getId());
                return null;
            }
            throw new BadRequestException("The archive references '" + uri + "' but does not contain '"
                    + resourcePath.getFileName() + "'. Import it with strategy=merge to answer that"
                    + " reference from this deployment's own copy, or export the resource into the archive.");
        }

        String resourceContent;
        try {
            resourceContent = readFile(resourcePath);
            if (uri.toString().startsWith(IRestPropertySetterStore.resourceBaseType)) {
                var resourceAsMap = jsonSerialization.deserialize(resourceContent, Map.class);
                var migratedPropertySetterDocument = migrationManager.migratePropertySetter().migrate(new Document(resourceAsMap));

                if (migratedPropertySetterDocument != null) {
                    resourceContent = jsonSerialization.serialize(migratedPropertySetterDocument);
                }
            } else if (uri.toString().startsWith(IRestApiCallsStore.resourceBaseType)) {
                var resourceAsMap = jsonSerialization.deserialize(resourceContent, Map.class);
                var migratedApiCallsDocument = migrationManager.migrateApiCalls().migrate(new Document(resourceAsMap));

                if (migratedApiCallsDocument != null) {
                    resourceContent = jsonSerialization.serialize(migratedApiCallsDocument);
                }
            } else if (uri.toString().startsWith(IRestOutputStore.resourceBaseType)) {
                var resourceAsMap = jsonSerialization.deserialize(resourceContent, Map.class);
                var migratedOutputDocument = migrationManager.migrateOutput().migrate(new Document(resourceAsMap));

                if (migratedOutputDocument != null) {
                    resourceContent = jsonSerialization.serialize(migratedOutputDocument);
                }
            } else if (v5LlmUris.contains(uri.toString()) && uri.toString().startsWith(IRestLlmStore.resourceBaseType)) {
                var resourceAsMap = jsonSerialization.deserialize(resourceContent, Map.class);
                var migratedLlmDocument = migrationManager.migrateLlm().migrate(new Document(resourceAsMap));

                if (migratedLlmDocument != null) {
                    resourceContent = jsonSerialization.serialize(migratedLlmDocument);
                }
            }

            // Normalize legacy ${eddivault:...} → ${vault:...}
            resourceContent = normalizeVaultReferences(resourceContent);

            // Final pass: migrate any remaining Thymeleaf template syntax to Qute. A
            // template the converter cannot convert safely is imported unchanged
            // rather than rewritten wrongly; say so, since it renders as literal text.
            // Judged on the decoded values, not the JSON text: escaped quotes hide where
            // a double-quoted literal ends.
            String unconvertible = null;
            if (templateSyntaxMigrator.containsThymeleafSyntax(resourceContent)) {
                unconvertible = templateSyntaxMigrator.unconvertibleReasonIn(jsonSerialization.deserialize(resourceContent, Map.class));
                if (unconvertible == null) {
                    // Every decoded value passed, but migrate() judges the resource as ONE
                    // text and leaves all of it unchanged when that text is refused (the
                    // work bound counts expressions across the whole resource). Report that
                    // too, rather than import the templates unconverted without a word.
                    unconvertible = templateSyntaxMigrator.unconvertibleReason(resourceContent);
                }
            }
            if (unconvertible != null) {
                LOGGER.warnf("Importing %s with its Thymeleaf templates unconverted: %s. Convert them to Qute by hand.",
                        resourcePath.getFileName(), unconvertible);
            } else {
                String migrated = templateSyntaxMigrator.migrate(resourceContent);
                // The conversion is parsed before it is trusted: a result Qute rejects
                // fails on every render, so the original is imported instead.
                String invalid = migrated.equals(resourceContent)
                        ? null
                        : templateSyntaxMigrator.quteParseErrorIn(jsonSerialization.deserialize(migrated, Map.class));
                if (invalid != null) {
                    LOGGER.warnf("Importing %s with its Thymeleaf templates unconverted: the converted template is not valid Qute (%s). "
                            + "Convert them to Qute by hand.", resourcePath.getFileName(), invalid);
                } else {
                    resourceContent = migrated;
                }
            }

            return jsonSerialization.deserialize(resourceContent, clazz);
        } catch (Exception e) {
            // One line with the throwable attached, and no dump of the config body:
            // the file name is the diagnostic that was missing, the body is not.
            LOGGER.errorf(e, "Failed to read %s (referenced as %s)", resourcePath, uri);
            throw new BadRequestException("Could not read '" + resourcePath.getFileName()
                    + "' from the archive: " + e.getMessage(), e);
        }
    }

    private Path createResourcePath(Path workflowPath, String resourceId, String extension) {
        return Paths.get(FileUtilities.buildPath(workflowPath.toString(), resourceId + "." + extension + ".json"));
    }

    private String readFile(Path path) throws IOException {
        try (BufferedReader reader = new BufferedReader(new FileReader(path.toFile()))) {
            StringBuilder builder = new StringBuilder();
            String currentLine = reader.readLine();
            while (currentLine != null) {
                builder.append(currentLine);
                currentLine = reader.readLine();
            }

            return builder.toString();
        }
    }

    private void checkIfCreatedResponse(Response response) {
        int status = response.getStatus();
        if (status != 201) {
            LOGGER.error(String.format("Http Response Code was not 201 when attempting resource creation, but %s", status));
        }
    }

    // ==================== Upgrade (Structural) Flow ====================

    private ImportPreview previewUpgrade(InputStream zippedAgentConfigFiles, String targetAgentId) {
        // Created before the try so the finally can remove it even when unzip itself
        // fails: ZipResourceSource.close() is the only other thing that deletes the
        // tree, and an unzip that throws never reaches it.
        File targetDir = new File(FileUtilities.buildPath(tmpPath.toString(), UUID.randomUUID().toString()));
        try {
            // try-with-resources: ZipResourceSource.close() removes the unzipped tree
            try (var source = new ZipResourceSource(targetDir.toPath(), jsonSerialization)) {
                unzipArchive(zippedAgentConfigFiles, targetDir);
                return structuralMatcher.buildPreview(source, targetAgentId, true);
            }
        } catch (WebApplicationException e) {
            // A missing or unreadable target agent is a 404, not a server fault.
            throw e;
        } catch (Exception e) {
            LOGGER.error("Upgrade preview failed: " + e.getMessage(), e);
            throw archiveReadFailure("Upgrade preview failed: ", e);
        } finally {
            deleteTempDirectoryQuietly(targetDir.toPath());
        }
    }

    private Response executeUpgradeFromZip(InputStream zippedAgentConfigFiles, String targetAgentId,
                                           String selectedOriginIds, String workflowOrderString, boolean compatible) {
        // See previewUpgrade: the tree must be removable even if unzip throws.
        File targetDir = new File(FileUtilities.buildPath(tmpPath.toString(), UUID.randomUUID().toString()));
        try {
            // try-with-resources: ZipResourceSource.close() removes the unzipped tree
            try (var source = new ZipResourceSource(targetDir.toPath(), jsonSerialization)) {
                unzipArchive(zippedAgentConfigFiles, targetDir);
                Set<String> selectedSet = parseSelectedResources(selectedOriginIds);
                List<String> workflowOrder = parseWorkflowOrder(workflowOrderString);

                // Connections first, exactly as on the create and merge path: the configs
                // the upgrade writes reference them by name, and this path used to skip
                // them, so an upgraded httpcall reading ${connection:jira} could land on
                // a deployment with no jira at all. Same rules — never over an existing
                // one, a refusal is a skip — and a connection this request created is
                // removed again if the import or the upgrade throws. An upgrade that
                // completes with per-resource failures (207) keeps them: part of it
                // landed, and what landed may reference them.
                // The agent settings the upgrade would refuse are refused before the
                // connections land: a connection created here and removed again is a
                // best-effort rollback, and nothing at all is better.
                // What the check decided is held through to the write: should the target
                // agent change before the upgrade's pre-write checks (its preview, then a
                // re-read of the store right before the first write), it refuses with
                // 409 instead of writing on a decision this check never saw, and the
                // connections are rolled back below. A change after that re-read is
                // caught only at the agent write, and only when the agent's settings are
                // adopted: a 207 that keeps the connections. With the agent row SKIP the
                // newer agent keeps its own settings and gets the written workflows: no
                // agent failure, so a 201 unless another resource failed.
                var adoptionCheck = upgradeExecutor.checkAdoptedSettings(source, targetAgentId, selectedSet);

                var transaction = new ImportTransaction();
                int connectionsNotImported;
                UpgradeResult result;
                try {
                    try {
                        connectionsNotImported = importConnections(targetDir.toPath(), transaction);
                    } catch (RuntimeException e) {
                        // The upgrade has not started, so nothing it wrote can reference a
                        // connection: the rollback may remove them (claim-aware).
                        rollbackCreatedResources(transaction);
                        throw e;
                    }
                    result = upgradeExecutor.executeUpgrade(source, targetAgentId, selectedSet, workflowOrder, compatible,
                            adoptionCheck);
                } catch (RuntimeException e) {
                    // Only the 409 of a target changed before the upgrade's first write is
                    // known to have written nothing. After any other failure a workflow it
                    // wrote may reference the connections: the rollback keeps them, and the
                    // reliances it recorded.
                    if (!(e instanceof WebApplicationException conflict && conflict.getResponse() != null
                            && conflict.getResponse().getStatus() == Response.Status.CONFLICT.getStatusCode())) {
                        transaction.referencesMayRemain = true;
                    }
                    rollbackCreatedResources(transaction);
                    throw e;
                }
                // Landed, a 207 included: what landed may reference the connections it
                // relied on.
                confirmReliances(transaction);
                Response response = upgradeResponse(result);
                if (connectionsNotImported > 0) {
                    return Response.fromResponse(response).header(HEADER_CONNECTIONS_SKIPPED, connectionsNotImported).build();
                }
                return response;
            }
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.error("Upgrade from ZIP failed: " + e.getMessage(), e);
            throw archiveReadFailure("Upgrade failed: ", e);
        } finally {
            deleteTempDirectoryQuietly(targetDir.toPath());
        }
    }

    /**
     * Turns an upgrade outcome into a response the caller can act on.
     * <ul>
     * <li>207 Multi-Status - some resources failed; the body lists them. Every
     * upgrade used to answer 201 regardless, so a half-applied sync looked
     * identical to a clean one.</li>
     * <li>201 Created - everything landed and something was written.</li>
     * <li>200 OK - source and target were already identical; nothing was written
     * and no agent version was burned.</li>
     * </ul>
     * The {@code Location} header is kept on every one of them, so clients that
     * only read the header keep working.
     */
    private Response upgradeResponse(UpgradeResult result) {
        Response.ResponseBuilder builder;
        if (result.hasFailures()) {
            LOGGER.warnf("Upgrade of %s completed with %d failed resource(s)",
                    LogSanitizer.sanitize(String.valueOf(result.agentUri())), result.failures().size());
            builder = Response.status(207, "Multi-Status");
        } else {
            builder = Response.status(result.wroteAnything() ? Response.Status.CREATED : Response.Status.OK);
        }

        // Use a manual Location header instead of Response.created(URI): the latter
        // validates the URI scheme and may strip eddi:// URIs.
        if (result.agentUri() != null) {
            builder.header("Location", result.agentUri().toString());
        }
        return builder.entity(result).type(MediaType.APPLICATION_JSON).build();
    }

    private List<String> parseWorkflowOrder(String workflowOrderString) {
        if (isNullOrEmpty(workflowOrderString))
            return null;
        return Arrays.stream(workflowOrderString.split(","))
                .map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    // ==================== Live Sync Endpoints ====================

    /**
     * In development and test mode, allow HTTP for remote sync (easier local
     * testing). Elsewhere HTTPS is required unless the deployment's
     * {@link SyncSourcePolicy} relaxes it.
     * <p>
     * Read from the launch mode, not from the {@code quarkus.profile} <em>system
     * property</em>: that property is only set when someone passed
     * {@code -Dquarkus.profile=...} on the command line, so a container started the
     * normal way with {@code QUARKUS_PROFILE=dev} looked like production and
     * rejected every {@code http://} source with a message pointing at production
     * configuration.
     */
    boolean isDevMode() {
        LaunchMode mode = LaunchMode.current();
        return mode == LaunchMode.DEVELOPMENT || mode == LaunchMode.TEST;
    }

    /**
     * Applies this deployment's {@link SyncSourcePolicy} to a caller-supplied
     * source URL.
     * <p>
     * Dev and test mode still accept {@code http://} whatever the policy says, so
     * that a developer running {@code quarkus:dev} does not have to configure
     * anything. Every other relaxation is the operator's explicit decision.
     */
    private void validateSourceUrl(String sourceUrl) {
        try {
            SourceUrlValidator.validate(sourceUrl, effectiveSyncSourcePolicy());
        } catch (IllegalArgumentException e) {
            // A refused source URL is the caller's input, not a server fault. It used
            // to reach the client as a 500 with no body, which the Manager rendered as
            // "Internal Server Error" and left the operator with nothing to act on.
            throw new BadRequestException(e.getMessage(), e);
        }
    }

    /**
     * Refuses a {@code sourceAgentId} that is not an EDDI resource id. The id
     * becomes a segment of the paths read from the source, and an id such as
     * {@code ../../backup/export/x} resolved against the source URL into a GET of
     * any path there, sent with the caller's token.
     */
    private static void requireSourceAgentId(String sourceAgentId) {
        if (!RestUtilities.isValidId(sourceAgentId)) {
            String message = "sourceAgentId must be the id of an agent on the source instance: a hex resource id, or a UUID";
            throw new BadRequestException(message, Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", message))
                    .type(MediaType.APPLICATION_JSON).build());
        }
    }

    private SyncSourcePolicy effectiveSyncSourcePolicy() {
        return isDevMode()
                ? new SyncSourcePolicy(false, syncSourcePolicy.allowPrivateTargets(), syncSourcePolicy.allowedSources())
                : syncSourcePolicy;
    }

    /**
     * The SSRF policy the facade re-applies to every request sent to this source —
     * see {@link SourceUrlValidator#connectPolicy}.
     */
    private SsrfPolicy peerSsrf(String sourceUrl) {
        return SourceUrlValidator.connectPolicy(sourceUrl, effectiveSyncSourcePolicy());
    }

    @Override
    public List<DocumentDescriptor> listRemoteAgents(String sourceUrl, String sourceAuth) {
        validateSourceUrl(sourceUrl);
        try {
            return RemoteApiResourceSource.listRemoteAgentDescriptors(outbound(), sourceUrl, sourceAuth, jsonSerialization,
                    peerSsrf(sourceUrl));
        } catch (Exception e) {
            LOGGER.errorf("Failed to list remote agents from %s: %s",
                    LogSanitizer.sanitize(sourceUrl), LogSanitizer.sanitize(e.getMessage()));
            throw syncFailure("Could not list agents on " + sourceUrl, e);
        }
    }

    @Override
    public ImportPreview previewSync(String sourceUrl, String sourceAgentId, Integer sourceVersion,
                                     String targetAgentId, String sourceAuth, Boolean createNew) {
        validateSourceUrl(sourceUrl);
        try (var source = new RemoteApiResourceSource(sourceUrl, sourceAgentId, sourceVersion, sourceAuth, jsonSerialization,
                remoteSecretScrubber, outbound(), peerSsrf(sourceUrl))) {
            return redactForCaller(previewOnto(source, sourceAgentId, targetAgentId, createNew));
        } catch (WebApplicationException e) {
            // An unreadable target agent is a 404 the operator can act on.
            throw withErrorBody(e);
        } catch (Exception e) {
            LOGGER.errorf(e, "Sync preview failed for agent %s from %s",
                    LogSanitizer.sanitize(sourceAgentId), LogSanitizer.sanitize(sourceUrl));
            throw syncFailure("Sync preview failed", e);
        }
    }

    @Override
    public List<ImportPreview> previewSyncBatch(String sourceUrl, List<SyncMapping> mappings, String sourceAuth) {
        validateSourceUrl(sourceUrl);
        if (mappings == null || mappings.isEmpty()) {
            return List.of();
        }

        List<ImportPreview> previews = new ArrayList<>();
        // One response budget for the whole batch: every preview keeps its source
        // documents until the batch answers, so a budget per mapping bounded each
        // mapping but not the heap the batch holds.
        var budget = RemoteApiResourceSource.ResponseBudget.configured();
        for (SyncMapping mapping : mappings) {
            if (budget.exhausted()) {
                previews.add(new ImportPreview(mapping.sourceAgentId(), null, mapping.targetAgentId(), null, List.of(),
                        "Not previewed: this batch already read " + budget.maxBytes() + " bytes from the source ("
                                + RemoteApiResourceSource.MAX_TOTAL_RESPONSE_BYTES_PROPERTY + "); preview it in a smaller batch"));
                continue;
            }
            try (var source = new RemoteApiResourceSource(
                    sourceUrl, mapping.sourceAgentId(), mapping.sourceAgentVersion(),
                    sourceAuth, jsonSerialization, remoteSecretScrubber, outbound(), peerSsrf(sourceUrl)).sharing(budget)) {
                previews.add(redactForCaller(previewOnto(source, mapping.sourceAgentId(), mapping.targetAgentId(), mapping.createNew())));
            } catch (Exception e) {
                LOGGER.warnf(e, "Batch preview failed for agent %s", LogSanitizer.sanitize(mapping.sourceAgentId()));
                // Report the failure in its own field. Prefixing the agent NAME with
                // "Error: " made a client string-match to tell a failed row from a
                // successful one, and rendered a remote exception where a name belongs.
                previews.add(new ImportPreview(
                        mapping.sourceAgentId(), null,
                        mapping.targetAgentId(), null, List.of(), e.getMessage()));
            }
        }
        return previews;
    }

    @Override
    public Response executeSync(String sourceUrl, String sourceAgentId, Integer sourceVersion,
                                String targetAgentId, String selectedResources, String workflowOrder,
                                String sourceAuth, Boolean createNew, Boolean compatible, Boolean allowIncomplete) {
        validateSourceUrl(sourceUrl);
        requireSourceAgentId(sourceAgentId);
        Set<String> selectedSet = parseSelectedResources(selectedResources);

        String resolvedTarget;
        try {
            resolvedTarget = resolveTarget(targetAgentId, sourceAgentId, createNew);
        } catch (WebApplicationException e) {
            throw withErrorBody(e);
        }
        if (resolvedTarget == null) {
            return upgradeResponse(syncNewAgent(sourceUrl, sourceAgentId, sourceVersion, sourceAuth, selectedSet,
                    Boolean.TRUE.equals(allowIncomplete)));
        }
        targetAgentId = resolvedTarget;

        try (var source = new RemoteApiResourceSource(
                sourceUrl, sourceAgentId, sourceVersion, sourceAuth, jsonSerialization, remoteSecretScrubber, outbound(), peerSsrf(sourceUrl))) {
            List<String> wfOrder = parseWorkflowOrder(workflowOrder);

            return upgradeResponse(upgradeExecutor.executeUpgrade(source, targetAgentId, selectedSet, wfOrder,
                    Boolean.TRUE.equals(compatible)));
        } catch (WebApplicationException e) {
            throw withErrorBody(e);
        } catch (Exception e) {
            // Without the stack trace: UpgradeExecutor logged it already, and a failed
            // read of the other instance is not this deployment's fault.
            LOGGER.warnf("Sync execution failed for agent %s from %s: %s",
                    LogSanitizer.sanitize(sourceAgentId), LogSanitizer.sanitize(sourceUrl),
                    LogSanitizer.sanitize(e.getMessage()));
            throw syncFailure("Sync failed", e);
        }
    }

    /**
     * First promotion of an agent this instance does not have yet: fetch the
     * source's own export archive and import it with {@code strategy=create}.
     * <p>
     * Without this, a sync with no {@code targetAgentId} — which the API documents
     * as "create new", and which is what the Manager sends whenever it cannot match
     * a local agent by name — went straight into {@link UpgradeExecutor}, whose
     * every path assumes a target to upgrade. It read the agent {@code null},
     * answered 500, and left behind the workflow it had already created: one orphan
     * per attempt, each pointing at resource ids that only exist on the other
     * instance.
     * <p>
     * Routing it through the archive importer rather than writing a second create
     * path is deliberate — see {@link RemoteApiResourceSource#exportAgentArchive}.
     * <p>
     * {@code workflowOrder} has no meaning here and is not taken: it reorders an
     * existing agent's workflow list, and a created agent's order is the source's
     * own. {@code selectedResources} is passed on but reaches only the archive's
     * schedules and prompt snippets: {@code createOrUpdateResources} creates every
     * config in a create, by design — an agent missing the extensions its workflow
     * references would not run. A snippet or schedule left out is simply not
     * created; the preview's rows for them carry the source ids this selection is
     * matched against. To promote part of an agent, sync onto an existing one.
     *
     * @return what landed, in the same shape a sync onto an existing agent answers
     */
    private UpgradeResult syncNewAgent(String sourceUrl, String sourceAgentId, Integer sourceVersion,
                                       String sourceAuth, Set<String> selectedSet, boolean allowIncomplete) {
        metrics.upgradeAttempted();
        byte[] archive;
        try {
            archive = RemoteApiResourceSource.exportAgentArchive(outbound(), sourceUrl, sourceAgentId, sourceVersion, sourceAuth,
                    peerSsrf(sourceUrl));
        } catch (Exception e) {
            metrics.upgradeFailed();
            LOGGER.errorf(e, "Could not fetch agent %s from %s for a first-time sync",
                    LogSanitizer.sanitize(sourceAgentId), LogSanitizer.sanitize(sourceUrl));
            throw syncFailure("The source instance could not supply agent " + sourceAgentId, e);
        }

        File targetDir = new File(FileUtilities.buildPath(tmpPath.toString(), UUID.randomUUID().toString()));
        try {
            Response imported = importAgentZipFile(new ByteArrayInputStream(archive), targetDir, false, selectedSet, false,
                    allowIncomplete);
            URI createdAgentUri = locationOf(imported);
            LOGGER.infof("Sync created agent %s from %s", LogSanitizer.sanitize(String.valueOf(createdAgentUri)),
                    LogSanitizer.sanitize(sourceUrl));
            // A create writes every document in the archive, so there is nothing to
            // report as updated or skipped — and no per-resource failures either: the
            // importer rolls the whole archive back rather than leaving part of it.
            // What the import wrote differently from the source is still worth saying.
            String signingTurnedOff = imported.getHeaderString(HEADER_SIGNING_TURNED_OFF);
            List<String> warnings = new ArrayList<>();
            if (signingTurnedOff != null) {
                warnings.add(signingTurnedOff);
            }
            warnings.addAll(importWarningsOf(imported));
            UpgradeResult result = new UpgradeResult(createdAgentUri, true, 0, countImportedDocuments(archive), 0, List.of(), null, null,
                    warnings);
            metrics.upgradeCompleted(result.updated(), result.created(), result.skipped(), 0);
            return result;
        } catch (WebApplicationException e) {
            metrics.upgradeFailed();
            throw e;
        } catch (Exception e) {
            metrics.upgradeFailed();
            LOGGER.errorf(e, "First-time sync of agent %s from %s failed",
                    LogSanitizer.sanitize(sourceAgentId), LogSanitizer.sanitize(sourceUrl));
            throw syncFailure("Sync failed", e);
        }
    }

    /**
     * A sync failure the caller can read.
     * <p>
     * Two things had to change here. These used to be an
     * {@code InternalServerErrorException}, which Quarkus answers with <b>an empty
     * 500</b> — the message never left the JVM, so the commonest thing that goes
     * wrong with a sync, a source that is down or addressed wrongly, reached the
     * operator as "Internal Server Error" and nothing else. And every failure got
     * the same status, so "the other instance is unreachable" and "this instance
     * could not write" were indistinguishable.
     * <p>
     * A {@link RemoteApiResourceSource.RemoteReadException} anywhere in the cause
     * chain means the source could not be read: {@code 502 Bad Gateway}, because
     * this deployment is fine and the one it was told to read is not. Otherwise an
     * access refusal anywhere in the chain is a {@code 403}, and anything else is
     * this deployment's own failure and stays a {@code 500} — with a body.
     */
    private WebApplicationException syncFailure(String what, Exception cause) {
        String reason = cause.getMessage() == null || cause.getMessage().isBlank()
                ? cause.getClass().getSimpleName()
                : cause.getMessage();
        Response.Status status = causedByRemoteRead(cause)
                ? Response.Status.BAD_GATEWAY
                : (deniedAccess(cause) ? Response.Status.FORBIDDEN : Response.Status.INTERNAL_SERVER_ERROR);
        // The message is set explicitly as well as the entity: a batch records
        // getMessage() per row, and the Response-only constructor derives that from
        // the status ("HTTP 502 Bad Gateway"), which is exactly the row where the
        // reason matters most.
        return new WebApplicationException(what + ": " + reason,
                Response.status(status)
                        .entity(Map.of("error", what + ": " + reason))
                        .type(MediaType.APPLICATION_JSON)
                        .build());
    }

    /**
     * Whether this failure, or anything that caused it, was the access guard
     * refusing the caller. The upgrade executor and the structural matcher wrap
     * whatever they catch, so a refusal arrived here as a 500 "Upgrade failed".
     */
    static boolean deniedAccess(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ForbiddenException) {
                return true;
            }
            if (current.getCause() == current) {
                return false;
            }
        }
        return false;
    }

    private static String accessDenialMessage(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ForbiddenException && current.getMessage() != null) {
                return current.getMessage();
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return "Access denied";
    }

    /**
     * Whether this failure, or anything that caused it, was a failed remote read.
     */
    private static boolean causedByRemoteRead(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof RemoteApiResourceSource.RemoteReadException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * The {@code Location} of an import answer, as a URI.
     *
     * @throws InternalServerErrorException
     *             when the import reported success but named no agent — answering
     *             201 with a null {@code agentUri} would tell the caller an agent
     *             exists that they cannot then address.
     */
    private URI locationOf(Response response) {
        String location = response == null ? null : response.getHeaderString("Location");
        if (location == null || location.isBlank()) {
            throw new InternalServerErrorException("The agent was imported but the import named no agent URI.");
        }
        return URI.create(location);
    }

    /**
     * How many configuration documents the archive carried — what a create sync
     * reports as {@code created}.
     * <p>
     * Descriptors are not counted: they are bookkeeping for the documents beside
     * them, and counting both would report twice the number of resources the
     * operator previewed. This counts what the archive <em>carried</em> rather than
     * what the import wrote, and the two differ for the documents an import may
     * legitimately skip — a connection whose name already exists here, a snippet
     * already present under the same name, a schedule the selection left out. The
     * importer reports those skips in its own headers; the number here is the size
     * of the promotion, not a per-document receipt.
     */
    private int countImportedDocuments(byte[] archive) {
        int count = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".json") && !name.endsWith(DESCRIPTOR_FILE_ENDING)) {
                    count++;
                }
            }
        } catch (IOException e) {
            LOGGER.debugf("Could not count the documents in the imported archive: %s", LogSanitizer.sanitize(e.getMessage()));
        }
        return count;
    }

    /**
     * One mapping of a batch: an upgrade of the named target, or a first promotion
     * when the mapping names none.
     * <p>
     * The batch has to make the same choice the single-agent endpoint makes.
     * Sending every mapping into {@link UpgradeExecutor} meant a batch containing
     * one new agent — the Manager's "Create new", which it selects by default for
     * anything it cannot match by name — failed that row, and a batch of nothing
     * but new agents failed wholesale with 500.
     */
    private UpgradeResult syncOneAgent(String sourceUrl, SyncRequest request, String sourceAuth) throws Exception {
        requireSourceAgentId(request.sourceAgentId());
        if (request.selectedResources() != null && request.selectedResources().isEmpty()) {
            throw emptySelection();
        }
        String targetAgentId = resolveTarget(request.targetAgentId(), request.sourceAgentId(), request.createNew());
        if (targetAgentId == null) {
            return syncNewAgent(sourceUrl, request.sourceAgentId(), request.sourceAgentVersion(), sourceAuth,
                    request.selectedResources(), Boolean.TRUE.equals(request.allowIncomplete()));
        }
        try (var source = new RemoteApiResourceSource(
                sourceUrl, request.sourceAgentId(), request.sourceAgentVersion(),
                sourceAuth, jsonSerialization, remoteSecretScrubber, outbound(), peerSsrf(sourceUrl))) {
            return upgradeExecutor.executeUpgrade(source, targetAgentId,
                    request.selectedResources(), request.workflowOrder(), Boolean.TRUE.equals(request.compatible()));
        }
    }

    /**
     * A preview onto the named target, or onto the agent an earlier sync promoted
     * from this source. A target found that way is marked on the agent row with
     * {@code matchStrategy: "originId"}, so the operator can see why an upgrade is
     * offered where they asked for no target.
     */
    private ImportPreview previewOnto(IResourceSource source, String sourceAgentId, String targetAgentId,
                                      Boolean createNew) {
        // Here rather than in each caller: the single and the batch preview both come
        // through, and nothing has been read from the source yet.
        requireSourceAgentId(sourceAgentId);
        boolean named = !isNullOrEmpty(targetAgentId) && !targetAgentId.isBlank();
        String resolved = resolveTarget(targetAgentId, sourceAgentId, createNew);
        ImportPreview preview = structuralMatcher.buildPreview(source, resolved, true);
        if (named || resolved == null) {
            return withConversationImpact(preview);
        }
        List<ResourceDiff> resources = preview.resources().stream()
                .map(diff -> "agent".equals(diff.resourceType())
                        ? new ResourceDiff(diff.sourceId(), diff.resourceType(), diff.name(), diff.action(),
                                diff.targetId(), diff.targetVersion(), "originId", diff.sourceContent(),
                                diff.targetContent(), diff.workflowIndex())
                        : diff)
                .toList();
        return withConversationImpact(new ImportPreview(preview.sourceAgentId(), preview.sourceAgentName(), preview.targetAgentId(),
                preview.targetAgentName(), resources, preview.error(), preview.warnings()));
    }

    /**
     * Row types an import writes on their own, without creating an agent version.
     */
    private static final Set<String> STANDALONE_TYPES = Set.of(SNIPPET_EXT, SCHEDULE_EXT, CONNECTION_EXT);

    /**
     * {@code preview} with what writing the next version of its target would do to
     * the conversations running on it, whether the operator declares it compatible
     * or not — the preview is read before that choice, so it carries both answers.
     * <p>
     * Only counts are read, per deployed version — never the conversations — so a
     * preview stays cheap on an agent with many open ones. Left off when there is
     * no existing target (a new agent has nothing running), when every row is a
     * SKIP (nothing would be written, so no version is created), and when the
     * caller may not see the counts.
     */
    private ImportPreview withConversationImpact(ImportPreview preview) {
        if (promotionImpactReader == null || preview == null || preview.targetAgentId() == null) {
            return preview;
        }
        // Snippets, schedules and connections are written on their own; only a change
        // to
        // the agent, a workflow or a workflow extension makes the import write a new
        // agent
        // version, which is what the impact describes.
        boolean writesAgentVersion = preview.resources().stream()
                .filter(diff -> !STANDALONE_TYPES.contains(diff.resourceType()))
                .anyMatch(diff -> diff.action() != DiffAction.SKIP);
        if (!writesAgentVersion) {
            return preview;
        }
        return preview.withConversationImpact(promotionImpactReader.previewNextVersion(preview.targetAgentId()));
    }

    /**
     * The local agent a sync writes into: the one named, or — when none is named
     * and a copy is not explicitly asked for — the one an earlier sync or import
     * created from this source agent, recognised by the {@code originId} its
     * descriptor carries. Null means create a new agent.
     * <p>
     * "No target means create" made a sync idempotent only for a caller that
     * remembered the id of the agent its first call created. Every other caller — a
     * CI job, a script re-run after a timeout — created another full copy on each
     * call, all of them carrying the same {@code originId}.
     *
     * @throws WebApplicationException
     *             409 when more than one agent was promoted from this source and
     *             none is named: picking one would be a guess
     */
    private String resolveTarget(String targetAgentId, String sourceAgentId, Boolean createNew) {
        if (!isNullOrEmpty(targetAgentId) && !targetAgentId.isBlank()) {
            return targetAgentId;
        }
        if (Boolean.TRUE.equals(createNew) || isNullOrEmpty(sourceAgentId)) {
            return null;
        }
        List<String> promoted = agentsPromotedFrom(sourceAgentId);
        if (promoted.isEmpty()) {
            return null;
        }
        if (promoted.size() == 1) {
            return promoted.getFirst();
        }
        String message = promoted.size() + " agents here were promoted from source agent " + sourceAgentId + " ("
                + String.join(", ", promoted) + "). Name one as targetAgentId, or pass createNew=true for another copy.";
        throw new WebApplicationException(message, Response.status(Response.Status.CONFLICT)
                .entity(Map.of("error", message)).type(MediaType.APPLICATION_JSON).build());
    }

    /**
     * The live agents whose descriptor records {@code sourceAgentId} as their
     * origin. Compared exactly and restricted to agents: the store's origin lookup
     * is a pattern match, and workflows and extensions carry an originId too.
     */
    private List<String> agentsPromotedFrom(String sourceAgentId) {
        try {
            List<DocumentDescriptor> found = documentDescriptorStore.findByOriginId(sourceAgentId);
            if (found == null) {
                return List.of();
            }
            return found.stream()
                    .filter(descriptor -> sourceAgentId.equals(descriptor.getOriginId()) && !descriptor.isDeleted())
                    .filter(this::isMergeTarget)
                    .map(DocumentDescriptor::getResource)
                    .filter(uri -> uri != null && uri.toString().startsWith(IRestAgentStore.resourceURI))
                    .map(RestUtilities::extractResourceId)
                    .filter(id -> id != null && id.getId() != null)
                    .map(IResourceId::getId)
                    .distinct()
                    .toList();
        } catch (Exception e) {
            LOGGER.debugf("Could not look up agents promoted from %s: %s", LogSanitizer.sanitize(sourceAgentId),
                    LogSanitizer.sanitize(e.getMessage()));
            return List.of();
        }
    }

    /**
     * The same exception, with its message as a JSON body when it has none. JAX-RS
     * answers a bare {@code NotFoundException("...")} with an empty 404, so a
     * mistyped target agent reached the operator as a status code and nothing else.
     */
    private static WebApplicationException withErrorBody(WebApplicationException e) {
        Response response = e.getResponse();
        if (response == null || response.hasEntity() || e.getMessage() == null) {
            return e;
        }
        Response withBody = Response.status(response.getStatus()).entity(Map.of("error", e.getMessage()))
                .type(MediaType.APPLICATION_JSON).build();
        // The same type as before: callers — and the batch, which reports per row —
        // distinguish a missing target from a server fault by it.
        return switch (response.getStatus()) {
            case 400 -> new BadRequestException(e.getMessage(), withBody, e);
            case 404 -> new NotFoundException(e.getMessage(), withBody, e);
            case 500 -> new InternalServerErrorException(e.getMessage(), withBody, e);
            default -> new WebApplicationException(e.getMessage(), e, withBody);
        };
    }

    @Override
    public Response executeSyncBatch(String sourceUrl, List<SyncRequest> requests, String sourceAuth) {
        validateSourceUrl(sourceUrl);
        if (requests == null || requests.isEmpty()) {
            return Response.ok(List.of()).build();
        }

        // One entry per request, in request order, whether it succeeded or not. The
        // endpoint used to answer 200 with a list of the URIs that happened to work,
        // so a batch in which every single agent failed was indistinguishable from a
        // batch with nothing to do.
        List<BatchSyncResult> results = new ArrayList<>();
        int failed = 0;
        for (SyncRequest request : requests) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InternalServerErrorException("Batch sync was interrupted after "
                        + results.size() + " of " + requests.size() + " agent(s).");
            }
            try {
                UpgradeResult result = syncOneAgent(sourceUrl, request, sourceAuth);
                if (result.hasFailures()) {
                    failed++;
                }
                results.add(new BatchSyncResult(request.sourceAgentId(), syncedInto(result, request), result, null));
            } catch (Exception e) {
                LOGGER.warnf(e, "Batch sync failed for agent %s to %s",
                        LogSanitizer.sanitize(request.sourceAgentId()), LogSanitizer.sanitize(request.targetAgentId()));
                // Continue with the remaining agents, but keep the failure visible.
                failed++;
                results.add(new BatchSyncResult(request.sourceAgentId(), request.targetAgentId(), null, e.getMessage()));
            }
        }

        if (failed == results.size()) {
            LOGGER.errorf("Batch sync failed for all %d agent(s) from %s", failed, LogSanitizer.sanitize(sourceUrl));
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(results).type(MediaType.APPLICATION_JSON).build();
        }
        if (failed > 0) {
            return Response.status(207, "Multi-Status").entity(results).type(MediaType.APPLICATION_JSON).build();
        }
        return Response.ok(results).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * The local agent a batch entry was written into. With no target named it is
     * the one found by originId, or the one this run created — neither of which the
     * request carries — so it is read from the result, falling back to the request
     * only when the result names none.
     */
    private static String syncedInto(UpgradeResult result, SyncRequest request) {
        IResourceId written = result.agentUri() != null ? RestUtilities.extractResourceId(result.agentUri()) : null;
        return written != null && written.getId() != null ? written.getId() : request.targetAgentId();
    }

    /**
     * One agent's outcome inside a batch sync.
     *
     * @param sourceAgentId
     *            the agent that was read from the remote instance
     * @param targetAgentId
     *            the local agent it was synced into
     * @param result
     *            what the upgrade did, or null when it could not run at all
     * @param error
     *            why it could not run, or null on success
     */
    public record BatchSyncResult(String sourceAgentId, String targetAgentId, UpgradeResult result, String error) {
    }

}
