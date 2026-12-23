/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.engine.cluster.ClusterArchiveStore;
import ai.labs.eddi.backup.IRestExportService;
import ai.labs.eddi.backup.IZipArchive;
import ai.labs.eddi.backup.model.ExportPreview;
import ai.labs.eddi.backup.model.ExportPreview.ExportableResource;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.rest.ConnectionReadRedactor;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.output.IOutputStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.propertysetter.IPropertySetterStore;
import ai.labs.eddi.configs.dictionary.IDictionaryStore;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import ai.labs.eddi.utils.FileUtilities;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.RestUtilities;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;

import java.io.*;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.text.MessageFormat;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * @author ginccc
 */

@ApplicationScoped
@OrgBound
public class RestExportService extends AbstractBackupService implements IRestExportService {

    /**
     * Leaves out what only the owner of a knowledge base with audience
     * {@code OWNER} may see.
     */
    private KnowledgeBaseOwnerGuard ownerGuard = new KnowledgeBaseOwnerGuard();

    @Inject
    void useOwnerGuard(KnowledgeBaseOwnerGuard guard) {
        this.ownerGuard = guard;
    }
    private final IDocumentDescriptorStore documentDescriptorStore;
    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IParserStore parserStore;
    private final IDictionaryStore regularDictionaryStore;
    private final IRuleSetStore behaviorStore;
    private final IApiCallsStore httpCallsStore;
    private final ILlmStore llmStore;
    private final IPropertySetterStore propertySetterStore;
    private final IOutputStore outputStore;
    private final IMcpCallsStore mcpCallsStore;
    private final IRagStore ragStore;
    private final IPromptSnippetStore snippetStore;
    private final IJsonSerialization jsonSerialization;
    private final IZipArchive zipArchive;
    private final SecretScrubber secretScrubber;
    private final IScheduleStore scheduleStore;
    private final Path tmpPath = Paths.get(FileUtilities.buildPath(System.getProperty("user.dir"), "tmp"));

    private static final Logger LOGGER = Logger.getLogger(RestExportService.class);

    /**
     * Sub-directory of {@code tmp/} holding finished ZIPs that are waiting to be
     * downloaded. Keeping them in their own directory is what makes
     * {@link #sweepExpiredArchives()} able to delete by age without ever looking at
     * the export scratch tree or the import staging root.
     */
    private static final String EXPORT_ARCHIVE_ROOT = "archives";

    /**
     * How long, in minutes, a finished archive is kept when
     * {@code eddi.backup.export.retention-minutes} is not a positive number. The
     * sweep deletes older archives, on a timer and before each export.
     */
    private static final int DEFAULT_ARCHIVE_RETENTION_MINUTES = 60;

    @ConfigProperty(name = "eddi.backup.export.retention-minutes", defaultValue = "60")
    int archiveRetentionMinutes;

    /**
     * Maximum number of characters of the agent name kept in the archive filename.
     */
    private static final int MAX_NAME_SLUG_LENGTH = 60;

    /**
     * Sub-directory of {@code tmp/} under which every export builds its own
     * per-request scratch tree: {@code tmp/export/<uuid>/<agentId>/<version>/}.
     * <p>
     * The scratch tree deliberately does not live at {@code tmp/<agentId>/}: that
     * directory is derived from a caller-supplied value and shares {@code tmp/}
     * with the import staging root ({@code tmp/import}) and with finished export
     * ZIPs awaiting download. Keying it on a per-request UUID means the cleanup in
     * {@code finally} can only ever remove files this very invocation created.
     */
    private static final String EXPORT_SCRATCH_ROOT = "export";

    /**
     * Separates the display slug from the machine part of an archive key. The slug
     * never contains it ({@link #slugifyForFilename} collapses runs of hyphens and
     * trims them from both ends) and neither does an agent id (hex, or a UUID's
     * single hyphens), so the part after the last occurrence is unambiguous.
     */
    private static final String ARCHIVE_KEY_SEPARATOR = "--";

    /**
     * The machine part of an archive key: {@code <agentId>-<version>-<token>}. The
     * agent id is recovered from the key rather than trusted from anywhere else, so
     * the download can be checked against the agent it exports.
     */
    private static final Pattern ARCHIVE_KEY_PATTERN = Pattern.compile("^(.+)-(\\d+)-([0-9a-f]{32})$");

    private static final SecureRandom ARCHIVE_TOKEN_RANDOM = new SecureRandom();

    private final ResourceAccessGuard resourceAccessGuard;
    private final BackupMetrics metrics;
    private final IConnectionStore connectionStore;

    /**
     * Cluster mode: shares finished archives between nodes. Field-injected so the
     * tests that build this service with {@code new} keep the single-node
     * behaviour.
     */
    @Inject
    ClusterArchiveStore clusterArchives;

    @Inject
    public RestExportService(IDocumentDescriptorStore documentDescriptorStore, IAgentStore agentStore, IWorkflowStore workflowStore,
            IParserStore parserStore, IDictionaryStore regularDictionaryStore, IRuleSetStore behaviorStore,
            IApiCallsStore httpCallsStore, ILlmStore llmStore,
            IPropertySetterStore propertySetterStore, IOutputStore outputStore, IMcpCallsStore mcpCallsStore, IRagStore ragStore,
            IPromptSnippetStore snippetStore, IJsonSerialization jsonSerialization, IZipArchive zipArchive,
            SecretScrubber secretScrubber, IScheduleStore scheduleStore, ResourceAccessGuard resourceAccessGuard,
            BackupMetrics metrics, IConnectionStore connectionStore) {
        this.metrics = metrics;
        this.resourceAccessGuard = resourceAccessGuard;
        this.connectionStore = connectionStore;
        this.documentDescriptorStore = documentDescriptorStore;
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.parserStore = parserStore;
        this.regularDictionaryStore = regularDictionaryStore;
        this.behaviorStore = behaviorStore;
        this.httpCallsStore = httpCallsStore;
        this.llmStore = llmStore;
        this.propertySetterStore = propertySetterStore;
        this.outputStore = outputStore;
        this.mcpCallsStore = mcpCallsStore;
        this.ragStore = ragStore;
        this.snippetStore = snippetStore;
        this.jsonSerialization = jsonSerialization;
        this.zipArchive = zipArchive;
        this.secretScrubber = secretScrubber;
        this.scheduleStore = scheduleStore;
    }

    /**
     * Downloads a finished archive.
     * <p>
     * <b>Checked against the agent it exports.</b> This used to serve any file in
     * {@code tmp/archives/} to any authenticated caller who named it, and the name
     * was {@code <slug>-<agentId>-<version>.zip} — every part of it readable from a
     * listing — so a complete dump of an agent somebody else had just exported sat
     * one guessable GET away for the whole retention window, with no VIEW check at
     * all. The key now carries a 128-bit random token (so it cannot be guessed) and
     * the agent id is parsed back out of it and checked for VIEW, exactly as the
     * export itself is. A name that does not have that shape is simply not an
     * archive this endpoint produced, and answers like a missing one.
     */
    @Override
    public Response getAgentZipArchive(String agentFilename) {
        try {
            agentFilename = sanitizeFileName(agentFilename);

            String exportedAgentId = agentIdOfArchive(agentFilename);
            if (exportedAgentId == null) {
                throw new FileNotFoundException(agentFilename);
            }
            resourceAccessGuard.requireAccess(exportedAgentId, AccessLevel.VIEW, "agent");

            Path archiveDir = archiveDirectory();
            Path zipFilePath = archiveDir.resolve(agentFilename).normalize();

            if (!zipFilePath.startsWith(archiveDir)) {
                throw new SecurityException("Invalid file path detected.");
            }
            if (!Files.exists(zipFilePath) && clusterArchives != null) {
                // Cluster mode: exported on another node — fetch it from the shared store.
                clusterArchives.fetch(agentFilename, zipFilePath, Duration.ofMinutes(retentionMinutes()));
            }

            return Response.ok(new BufferedInputStream(new FileInputStream(zipFilePath.toFile())))
                    .header("Content-Disposition", "attachment; filename=\"" + downloadNameOf(agentFilename) + "\"")
                    .build();
        } catch (FileNotFoundException e) {
            // An archive that is not there is a 404, not a 500. sneakyThrow'ing the
            // FileNotFoundException produced an unlogged 500 error page — easy to hit,
            // since export and download share this path and differ only by method, so
            // a mistyped or expired filename looked like a server fault.
            throw new NotFoundException("No exported archive named '" + agentFilename
                    + "'. Archives are produced by POST on this path and are kept for "
                    + retentionMinutes() + " minutes.");
        }
    }

    /** {@code tmp/archives/}, created on demand. */
    private Path archiveDirectory() {
        return Paths.get(tmpPath.toString(), EXPORT_ARCHIVE_ROOT).toAbsolutePath().normalize();
    }

    private int retentionMinutes() {
        return archiveRetentionMinutes > 0 ? archiveRetentionMinutes : DEFAULT_ARCHIVE_RETENTION_MINUTES;
    }

    /**
     * The retention sweep {@link ExportArchiveRetentionJob} fires on a timer, so an
     * instance that stops exporting still reclaims what it already wrote. Sweeping
     * only from {@link #exportAgent} meant the last archives an instance produced
     * sat on disk until the next export — which on a deployment that exports
     * occasionally is indefinitely.
     */
    void sweepExpiredArchivesOnSchedule() {
        sweepExpiredArchives();
    }

    /**
     * Deletes finished archives older than the retention window, and the loose
     * {@code tmp/*.zip} files releases before this one left behind.
     * <p>
     * Runs both on a timer and before each export: the timer bounds an idle
     * instance, and sweeping on the way in keeps a burst of exports from
     * accumulating a retention window's worth of archives between ticks.
     * <p>
     * Failures are logged, never thrown — housekeeping must not fail an export.
     */
    private void sweepExpiredArchives() {
        Instant cutoff = Instant.now().minus(Duration.ofMinutes(retentionMinutes()));
        sweepExpiredZipsIn(archiveDirectory(), cutoff);
        // Archives used to be written straight into tmp/. Nothing ever deleted them,
        // and they are no longer downloadable either — getAgentZipArchive resolves
        // only under tmp/archives — so an instance upgraded in place would otherwise
        // keep every historical export forever.
        sweepExpiredZipsIn(tmpPath.toAbsolutePath().normalize(), cutoff);
    }

    private void sweepExpiredZipsIn(Path directory, Instant cutoff) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var archives = Files.list(directory)) {
            archives.filter(Files::isRegularFile)
                    .filter(archive -> archive.getFileName().toString().endsWith(".zip"))
                    .forEach(archive -> {
                        try {
                            if (Files.getLastModifiedTime(archive).toInstant().isBefore(cutoff)) {
                                Files.deleteIfExists(archive);
                                LOGGER.debugf("Deleted expired export archive %s", archive.getFileName());
                            }
                        } catch (IOException e) {
                            LOGGER.debugf("Could not evaluate export archive %s: %s", archive, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            LOGGER.warnf("Could not sweep expired export archives in %s: %s", directory, e.getMessage());
        }
    }

    @Override
    public Response exportAgent(String agentId, Integer agentVersion, String selectedResourceIds,
                                String selectedSnippetIds, String selectedScheduleIds) {
        Path scratchRoot = null;
        metrics.exportAttempted();
        try {
            // Validate agentId early before any path construction (CodeQL
            // java/path-injection)
            sanitizePathComponent(agentId, "agentId");

            // Export reads the agent AND every configuration it references, straight from
            // the stores — so without this it is a complete read of any agent by id, which
            // is exactly the capability workspaces exist to remove. VIEW, because exporting
            // is reading: it is what a recipient of a shared agent is entitled to do.
            resourceAccessGuard.requireAccess(agentId, AccessLevel.VIEW, "agent");

            // Parse selective export filter — null means "export all"
            Set<String> selectedIds = parseSelectedResourceIds(selectedResourceIds);
            Set<String> selectedSnippets = parseTypedSelection(selectedSnippetIds);
            Set<String> selectedSchedules = parseTypedSelection(selectedScheduleIds);

            AgentConfiguration agentConfig = agentStore.read(agentId, agentVersion);

            // Everything below is written into a scratch tree owned by this request
            // alone, so the cleanup in `finally` cannot touch a concurrent export,
            // the import staging root, or a ZIP awaiting download.
            scratchRoot = createExportScratchRoot();
            // Scrubbed like every other document in the archive. The agent carries
            // credentials of its own — a Dream job's model apiKey, a legacy channel's
            // bot token — and was the one document written as stored.
            Path agentPath = writeDirAndDocument(agentId, agentVersion,
                    secretScrubber.scrubJson(serializeStored(agentConfig, "the agent " + agentId)), scratchRoot, AGENT_EXT);
            Map<IResourceId, WorkflowConfiguration> workflowConfigurations = readConfigs(workflowStore, agentConfig.getWorkflows());

            DocumentDescriptor agentDocumentDescriptor = writeDocumentDescriptor(agentPath, agentId, agentVersion);

            // Collect all serialized extension configs to scan for snippet references
            List<String> allExtensionConfigs = new ArrayList<>();
            // And every archived config, for connection references.
            List<String> connectionScanConfigs = new ArrayList<>();

            for (IResourceId resourceId : workflowConfigurations.keySet()) {
                WorkflowConfiguration workflowConfig = workflowConfigurations.get(resourceId);
                String workflowConfigString = serializeStored(workflowConfig, "the workflow " + resourceId.getId());
                // The references the workflow's steps make were vetted when it was
                // written; anything else the text scan below turns up was not.
                Set<String> vettedIds = WorkflowReferenceAccess.referencedIds(workflowConfig);
                // The workflow is archived exactly as this deployment has it, including
                // the reference to a config the selection is about to leave out. It is
                // the importer, the only side that knows the strategy, that decides what
                // to do with a reference it cannot resolve: a merge answers it from the
                // target's own copy, a create drops the step
                // (RestImportService#withoutUnresolvableReferences).
                //
                // Pruning the step here instead made every selective archive a
                // step-deletion on the promotion flow it exists for: strategy=merge PUTs
                // the archived workflow over the target's, so the target's own LLM and
                // output steps vanished when someone promoted just the behaviour rules.
                // The copy written is scrubbed; the references are found on the
                // original. A step's free-form config map can hold a credential as
                // easily as an extension can.
                Path workflowPath = writeDirAndDocument(resourceId.getId(), resourceId.getVersion(),
                        secretScrubber.scrubJson(workflowConfigString), agentPath, WORKFLOW_EXT);
                writeDocumentDescriptor(workflowPath, resourceId.getId(), resourceId.getVersion());

                // Parsers first: a parser document carries its own dictionary
                // references, and those dictionaries have to be found before the
                // dictionary pass runs — a parser whose dictionaries stayed behind
                // reaches the target pointing at ids that only exist on this instance.
                Map<IResourceId, String> parserConfigs = convertConfigsToString(
                        readExistingConfigs(parserStore, discovered(workflowConfigString, PARSER_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, parserConfigs, PARSER_EXT, selectedIds);

                // The workflow's dictionaries must exist, as every extension it names
                // must. One only a parser document names is carried when it exists:
                // the pipeline never loads that document, so a dictionary it names
                // having been deleted must not block the backup.
                List<URI> workflowDictionaryUris = discovered(workflowConfigString, DICTIONARY_URI_PATTERN, vettedIds);
                Map<IResourceId, Object> dictionaries = new LinkedHashMap<>(
                        readConfigs(regularDictionaryStore, workflowDictionaryUris));
                dictionaries.putAll(readExistingConfigs(regularDictionaryStore,
                        requireViewOnUnvetted(parserOnlyUris(parserConfigs, workflowDictionaryUris, DICTIONARY_URI_PATTERN), vettedIds)));
                Map<IResourceId, String> dictionaryConfigs = convertConfigsToString(dictionaries, selectedIds);
                writeSelectedConfigs(workflowPath, dictionaryConfigs, DICTIONARY_EXT, selectedIds);

                Map<IResourceId, String> behaviorConfigs = convertConfigsToString(
                        readConfigs(behaviorStore, discovered(workflowConfigString, BEHAVIOR_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, behaviorConfigs, BEHAVIOR_EXT, selectedIds);

                Map<IResourceId, String> httpCallsConfigs = convertConfigsToString(
                        readConfigs(httpCallsStore, discovered(workflowConfigString, HTTPCALLS_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, httpCallsConfigs, HTTPCALLS_EXT, selectedIds);

                Map<IResourceId, String> llmConfigs = convertConfigsToString(
                        readConfigs(llmStore, discovered(workflowConfigString, LANGCHAIN_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, llmConfigs, LLM_EXT, selectedIds);

                Map<IResourceId, String> propertyConfigs = convertConfigsToString(
                        readConfigs(propertySetterStore, discovered(workflowConfigString, PROPERTY_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, propertyConfigs, PROPERTY_EXT, selectedIds);

                Map<IResourceId, String> outputConfigs = convertConfigsToString(
                        readConfigs(outputStore, discovered(workflowConfigString, OUTPUT_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, outputConfigs, OUTPUT_EXT, selectedIds);

                Map<IResourceId, String> mcpConfigs = convertConfigsToString(
                        readConfigs(mcpCallsStore, discovered(workflowConfigString, MCPCALLS_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, mcpConfigs, MCPCALLS_EXT, selectedIds);

                Map<IResourceId, String> ragConfigs = convertConfigsToString(
                        readConfigs(ragStore, discovered(workflowConfigString, RAG_URI_PATTERN, vettedIds)), selectedIds);
                writeSelectedConfigs(workflowPath, ragConfigs, RAG_EXT, selectedIds);

                // Collect serialized configs for snippet reference scanning
                // Only scan configs that were actually selected for export
                allExtensionConfigs.add(workflowConfigString);
                collectSelectedConfigs(allExtensionConfigs, llmConfigs, selectedIds);
                collectSelectedConfigs(allExtensionConfigs, httpCallsConfigs, selectedIds);
                collectSelectedConfigs(allExtensionConfigs, propertyConfigs, selectedIds);
                collectSelectedConfigs(allExtensionConfigs, outputConfigs, selectedIds);

                // Every config the archive carries is scanned for ${connection:…}: a
                // reference can sit in an httpcall header, an mcpcalls or A2A apiKey, or
                // anywhere an author put one — and only the selected copies count, or a
                // deselected config would still pull its connection into the archive.
                connectionScanConfigs.add(workflowConfigString);
                for (Map<IResourceId, String> configs : List.of(dictionaryConfigs, behaviorConfigs, httpCallsConfigs, llmConfigs,
                        propertyConfigs, outputConfigs, mcpConfigs, ragConfigs)) {
                    collectSelectedConfigs(connectionScanConfigs, configs, selectedIds);
                }
            }

            // Export only snippets actually referenced by the exported configs — and,
            // when the caller made a snippet selection, only the ones it kept. The
            // preview renders snippet rows as deselectable, so ignoring the selection
            // here put back exactly the deployment-specific prompt text a user had
            // unticked.
            Set<String> referencedSnippetNames = extractReferencedSnippetNames(allExtensionConfigs);
            exportSnippets(agentPath, referencedSnippetNames, selectedSnippets);

            // Export schedules for this agent, likewise filtered only by the caller's
            // own schedule selection.
            exportSchedules(agentId, agentPath, selectedSchedules);

            // Export the connections the archived configs reference, so an httpcall
            // header reading ${connection:jira} does not dangle after import.
            exportConnections(agentPath, connectionScanConfigs);

            sweepExpiredArchives();
            Path archiveDir = Files.createDirectories(archiveDirectory());
            String zipFilename = prepareZipFilename(agentDocumentDescriptor, agentId, agentVersion);
            String targetZipPath = FileUtilities.buildPath(archiveDir.toString(), zipFilename);
            this.zipArchive.createZip(agentPath.toString(), targetZipPath, tmpPath);
            if (clusterArchives != null) {
                // Cluster mode: the download may reach another node.
                clusterArchives.publish(zipFilename, Paths.get(targetZipPath), Duration.ofMinutes(retentionMinutes()));
            }
            return Response.ok().location(URI.create("/backup/export/" + zipFilename)).build();
        } catch (RuntimeException e) {
            metrics.exportFailed();
            throw e;
        } catch (IResourceStore.ResourceNotFoundException e) {
            metrics.exportFailed();
            throw sneakyThrow(e);
        } catch (IResourceStore.ResourceStoreException | IOException | CallbackMatcher.CallbackMatcherException e) {
            metrics.exportFailed();
            throw sneakyThrow(e);
        } finally {
            // The ZIP is built at this point, so the loose files it was built from
            // are no longer needed. Without this every export permanently adds a
            // scratch tree under tmp/.
            deleteExportScratchTree(scratchRoot);
        }
    }

    /**
     * Creates the scratch directory this export writes into:
     * {@code tmp/export/<uuid>/}. A fresh UUID per request keeps concurrent exports
     * — including two versions of the same agent — fully disjoint.
     */
    private Path createExportScratchRoot() throws IOException {
        Path scratchRoot = Paths.get(tmpPath.toString(), EXPORT_SCRATCH_ROOT, UUID.randomUUID().toString());
        return Files.createDirectories(scratchRoot).toAbsolutePath().normalize();
    }

    /**
     * Removes the per-request scratch tree created by
     * {@link #createExportScratchRoot()}. Only a directory this invocation created
     * is ever passed in — a caller-supplied agentId never reaches this method — so
     * cleanup cannot delete the import staging root, a finished ZIP awaiting
     * download, or a concurrent export's files. {@code null} means the export
     * failed before any scratch tree existed, so there is nothing to remove.
     * <p>
     * Failures are logged, never thrown — cleanup must not turn a successful export
     * into an error response.
     */
    private void deleteExportScratchTree(Path scratchRoot) {
        if (scratchRoot == null) {
            return;
        }

        Path exportRoot = Paths.get(tmpPath.toString(), EXPORT_SCRATCH_ROOT).toAbsolutePath().normalize();
        Path scratchDir = scratchRoot.toAbsolutePath().normalize();

        // Defense in depth: never recursively delete anything that is not a
        // directory strictly below tmp/export/.
        if (!scratchDir.startsWith(exportRoot) || scratchDir.equals(exportRoot) || !Files.isDirectory(scratchDir)) {
            return;
        }

        try (var paths = Files.walk(scratchDir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOGGER.debugf("Could not delete export temp file %s: %s", path, e.getMessage());
                }
            });
        } catch (IOException e) {
            LOGGER.warnf("Could not clean up export temp directory %s: %s", scratchDir, e.getMessage());
        }
    }

    @Override
    public ExportPreview previewExport(String agentId, Integer agentVersion) {
        try {
            sanitizePathComponent(agentId, "agentId");

            // Export reads the agent AND every configuration it references, straight from
            // the stores — so without this it is a complete read of any agent by id, which
            // is exactly the capability workspaces exist to remove. VIEW, because exporting
            // is reading: it is what a recipient of a shared agent is entitled to do.
            resourceAccessGuard.requireAccess(agentId, AccessLevel.VIEW, "agent");

            AgentConfiguration agentConfig = agentStore.read(agentId, agentVersion);
            DocumentDescriptor agentDescriptor = documentDescriptorStore.readDescriptor(agentId, agentVersion);
            String agentName = agentDescriptor != null ? agentDescriptor.getName() : null;

            List<ExportableResource> resources = new ArrayList<>();

            // Agent itself (always required)
            resources.add(new ExportableResource(agentId, agentVersion, "agent", agentName, null, -1, true));

            // Walk workflows
            Map<IResourceId, WorkflowConfiguration> workflowConfigs = readConfigs(workflowStore, agentConfig.getWorkflows());
            int wfIndex = 0;
            for (Map.Entry<IResourceId, WorkflowConfiguration> wfEntry : workflowConfigs.entrySet()) {
                IResourceId wfResId = wfEntry.getKey();
                WorkflowConfiguration wfConfig = wfEntry.getValue();
                String wfId = wfResId.getId();
                DocumentDescriptor wfDescriptor = documentDescriptorStore.readDescriptor(wfId, wfResId.getVersion());
                String wfName = wfDescriptor != null ? wfDescriptor.getName() : null;

                // Workflow skeleton (always required)
                resources.add(new ExportableResource(wfId, wfResId.getVersion(), "workflow", wfName, null, wfIndex, true));

                // Walk extensions within this workflow
                String wfJson = jsonSerialization.serialize(wfConfig);
                addExtensionResources(resources, wfJson, wfId, WorkflowReferenceAccess.referencedIds(wfConfig));

                wfIndex++;
            }

            // Snippets
            List<String> allExtensionConfigs = new ArrayList<>();
            for (WorkflowConfiguration wfConfig : workflowConfigs.values()) {
                String wfJson = jsonSerialization.serialize(wfConfig);
                allExtensionConfigs.add(wfJson);
                // Also scan extension content for snippet refs
                addExtensionContentForSnippetScan(allExtensionConfigs, wfJson, WorkflowReferenceAccess.referencedIds(wfConfig));
            }
            Set<String> referencedSnippetNames = extractReferencedSnippetNames(allExtensionConfigs);
            // Emit the snippet's real resource id, like every other row: the
            // selection filter compares resource ids, so a row keyed by name could
            // never be matched by a client echoing it back.
            Map<String, IResourceId> snippetIdsByName = resolveSnippetIdsByName(referencedSnippetNames);
            for (String snippetName : referencedSnippetNames) {
                IResourceId snippetId = snippetIdsByName.get(snippetName);
                resources.add(new ExportableResource(
                        snippetId != null ? snippetId.getId() : snippetName,
                        snippetId != null ? snippetId.getVersion() : null,
                        "snippet", snippetName, null, -1, false));
            }

            // Scheduled triggers. They were written into every archive but appeared in
            // no preview, so an operator could not see what a restore would bring back.
            addScheduleResources(resources, agentId);

            return new ExportPreview(agentId, agentName, agentVersion, resources);

        } catch (Exception e) {
            LOGGER.error("Export preview failed: " + e.getMessage(), e);
            throw sneakyThrow(e);
        }
    }

    private void addExtensionResources(List<ExportableResource> resources, String wfJson,
                                       String parentWorkflowId, Set<String> vettedIds) {
        addExtensionResourcesForType(resources, wfJson, PARSER_URI_PATTERN, PARSER_EXT, parentWorkflowId, vettedIds);
        // A row for every dictionary the export writes — the ones a parser document
        // names included. Without them a selective export, which posts back exactly
        // the rows it was shown, left those dictionaries out of the archive.
        addExtensionResourcesForType(resources, wfJson + parserDocumentsText(wfJson), DICTIONARY_URI_PATTERN,
                "regulardictionary", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, BEHAVIOR_URI_PATTERN, "behavior", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, HTTPCALLS_URI_PATTERN, "httpcalls", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, LANGCHAIN_URI_PATTERN, "langchain", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, PROPERTY_URI_PATTERN, "property", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, OUTPUT_URI_PATTERN, "output", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, MCPCALLS_URI_PATTERN, "mcpcalls", parentWorkflowId, vettedIds);
        addExtensionResourcesForType(resources, wfJson, RAG_URI_PATTERN, "rag", parentWorkflowId, vettedIds);
    }

    private void addExtensionResourcesForType(List<ExportableResource> resources, String wfJson,
                                              Pattern uriPattern, String typeLabel, String parentWorkflowId,
                                              Set<String> vettedIds) {
        List<URI> uris;
        try {
            uris = extractResourcesUris(wfJson, uriPattern);
        } catch (Exception e) {
            LOGGER.debugf("Could not extract %s resources from workflow: %s", typeLabel, e.getMessage());
            return;
        }
        // Outside the try: a refusal must fail the preview, not be logged and skipped.
        requireViewOnUnvetted(uris, vettedIds);
        try {
            for (URI uri : uris) {
                IResourceId resId = RestUtilities.extractResourceId(uri);
                if (resId == null)
                    continue;
                DocumentDescriptor desc = null;
                try {
                    desc = documentDescriptorStore.readDescriptor(resId.getId(), resId.getVersion());
                } catch (Exception ignored) {
                }
                String name = desc != null ? desc.getName() : null;
                resources.add(new ExportableResource(resId.getId(), resId.getVersion(), typeLabel, name, parentWorkflowId, -1, false));
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not extract %s resources from workflow: %s", typeLabel, e.getMessage());
        }
    }

    private void addExtensionContentForSnippetScan(List<String> allConfigs, String wfJson, Set<String> vettedIds) {
        try {
            // readConfigs already loaded every value; iterating keySet() and reading
            // each resource a second time doubled the datastore round-trips of an
            // interactive preview for no benefit.
            collectSerializedConfigs(allConfigs, llmStore, wfJson, LANGCHAIN_URI_PATTERN, vettedIds);
            collectSerializedConfigs(allConfigs, httpCallsStore, wfJson, HTTPCALLS_URI_PATTERN, vettedIds);
            collectSerializedConfigs(allConfigs, propertySetterStore, wfJson, PROPERTY_URI_PATTERN, vettedIds);
            collectSerializedConfigs(allConfigs, outputStore, wfJson, OUTPUT_URI_PATTERN, vettedIds);
        } catch (ForbiddenException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.debugf("Could not scan extension content for snippets: %s", e.getMessage());
        }
    }

    private void collectSerializedConfigs(List<String> allConfigs, IResourceStore<?> store,
                                          String wfJson, Pattern uriPattern, Set<String> vettedIds)
            throws Exception {
        for (Object config : readConfigs(store, discovered(wfJson, uriPattern, vettedIds)).values()) {
            allConfigs.add(jsonSerialization.serialize(config));
        }
    }

    /**
     * The URIs the pattern finds in a workflow's text, each one the workflow's
     * steps do not name checked for {@code VIEW} first.
     * <p>
     * Export finds a workflow's dependencies by scanning its whole serialized form,
     * while the authoring-time check ({@code RestWorkflowStore}) vets only the
     * references its steps make: {@code config.uri} and each extension's. A URI in
     * any other field of a step's free-form {@code config} map was stored unchecked
     * and then exported in full, so an editor could pull another space's private
     * configuration into the archive of an agent they own. The vetted references
     * stay exempt on purpose: {@code VIEW} on an agent covers the graph beneath it,
     * which a share that did not cascade still has to be able to export.
     */
    private List<URI> discovered(String workflowJson, Pattern uriPattern, Set<String> vettedIds)
            throws CallbackMatcher.CallbackMatcherException {
        return requireViewOnUnvetted(extractResourcesUris(workflowJson, uriPattern), vettedIds);
    }

    private List<URI> requireViewOnUnvetted(List<URI> uris, Set<String> vettedIds) {
        for (URI uri : uris) {
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            if (resourceId != null && !vettedIds.contains(resourceId.getId())) {
                resourceAccessGuard.requireAccess(resourceId.getId(), AccessLevel.VIEW,
                        "configuration an exported workflow names outside its steps");
            }
        }
        return uris;
    }

    /**
     * Resolves the resource id of each referenced snippet by name, using the same
     * access-scoped descriptor sweep the export itself performs.
     * <p>
     * When several snippets share a name, the one kept is the one a template
     * renders: {@code PromptSnippetService} walks the same listing and lets a later
     * entry replace an earlier one, so this does too. Keeping the first instead
     * exported a different snippet from the one the agent actually runs with.
     */
    private Map<String, IResourceId> resolveSnippetIdsByName(Set<String> referencedNames) {
        Map<String, IResourceId> byName = new LinkedHashMap<>();
        if (referencedNames.isEmpty()) {
            return byName;
        }
        try {
            List<DocumentDescriptor> descriptors = documentDescriptorStore.readDescriptors(
                    "ai.labs.snippet", "", 0, IDescriptorStore.NO_LIMIT, false, resourceAccessGuard.listingScope());
            if (descriptors == null) {
                return byName;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                // Listed is not readable: a listing admits a snippet the caller may
                // only USE, and its content is not theirs to carry away.
                if (!resourceAccessGuard.canAccess(descriptor, AccessLevel.VIEW)) {
                    continue;
                }
                try {
                    IResourceId resourceId = RestUtilities.extractResourceId(descriptor.getResource());
                    if (resourceId == null) {
                        continue;
                    }
                    PromptSnippet snippet = snippetStore.read(resourceId.getId(), resourceId.getVersion());
                    if (snippet != null && referencedNames.contains(snippet.getName())) {
                        byName.put(snippet.getName(), resourceId);
                    }
                } catch (Exception e) {
                    LOGGER.debugf("Could not resolve snippet id for preview: %s", e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Could not list snippet descriptors for preview: %s", e.getMessage());
        }
        return byName;
    }

    /**
     * Builds the archive's filename, which doubles as the key of the download URL.
     * <p>
     * The name is slugified, not percent-encoded: {@code URLEncoder} produced
     * {@code M%C3%BCller+Bot-...zip}, JAX-RS percent-decoded the path parameter
     * back on the way in, and {@link #sanitizeFileName(String)} then rejected both
     * the decoded {@code ü} and the literal {@code %} — so an agent whose name had
     * any non-ASCII character exported successfully into an archive that could
     * never be downloaded.
     */
    private String prepareZipFilename(DocumentDescriptor agentDocumentDescriptor, String agentId, Integer agentVersion) {
        String zipFilename = "";
        if (agentDocumentDescriptor != null && !isNullOrEmpty(agentDocumentDescriptor.getName())) {
            String slug = slugifyForFilename(agentDocumentDescriptor.getName());
            if (!slug.isEmpty()) {
                zipFilename = slug + ARCHIVE_KEY_SEPARATOR;
            }
        }
        zipFilename += agentId + "-" + agentVersion + "-" + newArchiveToken() + ".zip";
        return zipFilename;
    }

    /** 128 random bits, hex — what makes an archive key unguessable. */
    private static String newArchiveToken() {
        byte[] bytes = new byte[16];
        ARCHIVE_TOKEN_RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * The agent id an archive key names, or {@code null} when the name is not a key
     * {@link #prepareZipFilename} produces (including keys written before the token
     * was added, which are no longer downloadable).
     */
    static String agentIdOfArchive(String filename) {
        if (filename == null || !filename.endsWith(".zip")) {
            return null;
        }
        String stem = filename.substring(0, filename.length() - ".zip".length());
        int separator = stem.lastIndexOf(ARCHIVE_KEY_SEPARATOR);
        String key = separator >= 0 ? stem.substring(separator + ARCHIVE_KEY_SEPARATOR.length()) : stem;
        Matcher matcher = ARCHIVE_KEY_PATTERN.matcher(key);
        return matcher.matches() ? matcher.group(1) : null;
    }

    /**
     * The name a browser should save an archive under: the key without its token,
     * and with the slug separator folded back to a single hyphen —
     * {@code My-Agent-<agentId>-<version>.zip}, the name archives always had.
     */
    static String downloadNameOf(String filename) {
        String stem = filename.substring(0, filename.length() - ".zip".length());
        int tokenStart = stem.lastIndexOf('-');
        return stem.substring(0, tokenStart).replace(ARCHIVE_KEY_SEPARATOR, "-") + ".zip";
    }

    /**
     * Reduces a display name to the character class the download endpoint accepts
     * ({@code [A-Za-z0-9_.+-]}). Accents are folded rather than dropped, so "Müller
     * Bot" becomes "Muller-Bot" instead of "Mller-Bot".
     */
    static String slugifyForFilename(String name) {
        // NFKD splits "ü" into "u" plus a combining diaeresis; the mark has to be
        // dropped, not replaced, or the fold produces "Mu-ller" instead of "Muller".
        String folded = Normalizer.normalize(name, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "");
        String slug = folded.replaceAll("[^A-Za-z0-9_.-]+", "-");
        slug = slug.replaceAll("-{2,}", "-");
        slug = slug.replaceAll("^[-.]+", "").replaceAll("-+$", "");
        if (slug.length() > MAX_NAME_SLUG_LENGTH) {
            slug = slug.substring(0, MAX_NAME_SLUG_LENGTH).replaceAll("-+$", "");
        }
        return slug;
    }

    private Map<IResourceId, String> convertConfigsToString(Map<IResourceId, ?> configurationMap) {
        return convertConfigsToString(configurationMap, null);
    }

    /**
     * @param selectedIds
     *            the caller's selection, or {@code null} for a full export. A
     *            configuration the selection leaves out is not written, so one that
     *            cannot be serialized is dropped with a warning instead of failing
     *            the export; a selected one (or any, in a full export) still fails
     *            it.
     */
    private Map<IResourceId, String> convertConfigsToString(Map<IResourceId, ?> configurationMap, Set<String> selectedIds) {
        Map<IResourceId, String> converted = new LinkedHashMap<>();
        for (Map.Entry<IResourceId, ?> e : configurationMap.entrySet()) {
            try {
                if (e.getValue() instanceof RagConfiguration knowledgeBase) {
                    ownerGuard.hideFromOthers(knowledgeBase);
                    // User ids. Like a descriptor's ownership, they do not travel.
                    knowledgeBase.setOwner(null);
                    KnowledgeBaseOwnerGuard.forgetMediaAcknowledger(knowledgeBase);
                }
                String json = jsonSerialization.serialize(e.getValue());
                // Scrub secrets before export (defense-in-depth)
                converted.put(e.getKey(), secretScrubber.scrubJson(json));
            } catch (IOException ex) {
                if (selectedIds != null && !selectedIds.contains(e.getKey().getId())) {
                    LOGGER.warnf("Configuration %s could not be serialized; it is not selected for export, so it is left out: %s",
                            LogSanitizer.sanitize(e.getKey().getId()), ex.getMessage());
                    continue;
                }
                // An empty string used to go into the archive as the config's content.
                LOGGER.error(ex.getLocalizedMessage(), ex);
                // The stored document itself cannot be written out: a data problem with
                // that resource, not a server fault.
                throw exportIncomplete("the configuration " + e.getKey().getId() + ", which could not be serialized", 422);
            }
        }
        return converted;
    }

    /**
     * A stored agent, workflow, schedule or prompt snippet document as JSON. One
     * that cannot be serialized is a problem with that resource, answered like an
     * extension configuration that cannot be ({@link #convertConfigsToString}):
     * 422, naming it.
     */
    private String serializeStored(Object document, String what) {
        try {
            return jsonSerialization.serialize(document);
        } catch (IOException e) {
            LOGGER.error(e.getLocalizedMessage(), e);
            throw exportIncomplete(what + ", which could not be serialized", 422);
        }
    }

    /**
     * The failure of an export that could not include something: a 500 (a store or
     * file system failure).
     */
    static WebApplicationException exportIncomplete(String what) {
        return exportIncomplete(what, Response.Status.INTERNAL_SERVER_ERROR.getStatusCode());
    }

    /**
     * The failure of an export that could not include something. The archive is not
     * produced at all: a ZIP that looks complete and is not restores as an agent
     * that cannot answer. The message is stable and carries no exception text; the
     * cause is in the log.
     *
     * @param status
     *            422 when a stored resource is the problem (the message names it),
     *            500 for a store or file system failure
     */
    static WebApplicationException exportIncomplete(String what, int status) {
        String message = "Export failed: the archive could not include " + what + ", so no archive was produced. "
                + "See the server log for the cause.";
        return new WebApplicationException(message, Response.status(status).entity(Map.of("error", message)).type(MediaType.APPLICATION_JSON)
                .build());
    }

    private void writeConfigs(Path path, Map<IResourceId, String> configs, String fileExtension) {
        configs.forEach((resourceId, value) -> {
            String filename = MessageFormat.format("{0}.{1}.json", resourceId.getId(), fileExtension);
            Path filePath = Paths.get(path.toString(), filename);
            try {
                deleteFileIfExists(filePath);
                try (BufferedWriter writer = Files.newBufferedWriter(filePath)) {
                    writer.write(value);
                }
            } catch (IOException e) {
                LOGGER.error(e.getLocalizedMessage(), e);
                throw exportIncomplete("the " + fileExtension + " configuration " + resourceId.getId());
            }
            try {
                writeDocumentDescriptor(path, resourceId.getId(), resourceId.getVersion());
            } catch (IResourceStore.ResourceNotFoundException e) {
                // The descriptor is the config's name and description, not its content:
                // a config without one (a row lost, a document written around the API)
                // still exports, as it always did, and imports under a generated name.
                LOGGER.warnf("Exporting %s configuration %s without a descriptor: none was found", fileExtension,
                        LogSanitizer.sanitize(resourceId.getId()));
            } catch (IOException | IResourceStore.ResourceStoreException e) {
                LOGGER.error(e.getLocalizedMessage(), e);
                throw exportIncomplete("the descriptor of the " + fileExtension + " configuration " + resourceId.getId());
            }
        });
    }

    /**
     * Writes only configs whose resource ID is in the selection set. If
     * {@code selectedIds} is null, all configs are written (full export).
     */
    private void writeSelectedConfigs(Path path, Map<IResourceId, String> configs,
                                      String fileExtension, Set<String> selectedIds) {
        if (selectedIds == null) {
            writeConfigs(path, configs, fileExtension);
            return;
        }
        Map<IResourceId, String> filtered = configs.entrySet().stream()
                .filter(e -> selectedIds.contains(e.getKey().getId()))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        writeConfigs(path, filtered, fileExtension);
    }

    /**
     * Collects config values for snippet reference scanning, respecting the
     * selection filter. If {@code selectedIds} is null, all values are collected.
     */
    private void collectSelectedConfigs(List<String> target, Map<IResourceId, String> configs,
                                        Set<String> selectedIds) {
        if (selectedIds == null) {
            target.addAll(configs.values());
            return;
        }
        configs.entrySet().stream()
                .filter(e -> selectedIds.contains(e.getKey().getId()))
                .map(Map.Entry::getValue)
                .forEach(target::add);
    }

    /**
     * Parses a comma-separated list of resource IDs from the query parameter.
     * Returns {@code null} if the input is null or blank (meaning "export all").
     */
    private Set<String> parseSelectedResourceIds(String selectedResourceIds) {
        if (isNullOrEmpty(selectedResourceIds) || selectedResourceIds.isBlank()) {
            return null;
        }
        return splitIds(selectedResourceIds);
    }

    /**
     * Parses the selection of a resource type that {@code selectedResources} never
     * carried — snippets, whose preview row used to be keyed by name rather than by
     * resource id, and schedules, which appeared in no preview at all.
     * <p>
     * Filtering those two by {@code selectedResources} turned every selective
     * export from a client built against the previous contract into a silent
     * partial backup: such a client sends a set holding neither a snippet resource
     * id nor a schedule id, so the archive came out with no snippets and no
     * schedules — invisible until a restore came up with its cron jobs gone.
     * <p>
     * Hence three states rather than two: an <em>absent</em> parameter
     * ({@code null}) means "no selection was expressed for this type" and exports
     * all of it, while a <em>present</em> parameter filters — including a
     * present-but-empty one, which is how a client says "none of them".
     *
     * @return {@code null} when the parameter was absent, otherwise the (possibly
     *         empty) set of selected resource ids
     */
    private Set<String> parseTypedSelection(String selectedIds) {
        if (selectedIds == null) {
            return null;
        }
        return splitIds(selectedIds);
    }

    private Set<String> splitIds(String csv) {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Path writeDirAndDocument(String documentId, Integer documentVersion, String configurationString, Path tmpPath, String fileExtension)
            throws IOException {
        // Validate path components to prevent path injection (CodeQL
        // java/path-injection)
        sanitizePathComponent(documentId, "documentId");

        Path dir = Files.createDirectories(Paths.get(tmpPath.toString(), documentId, String.valueOf(documentVersion))).normalize();
        if (!dir.toAbsolutePath().startsWith(tmpPath.toAbsolutePath())) {
            throw new IOException("Path traversal detected in documentId");
        }

        String filename = MessageFormat.format("{0}.{1}.json", documentId, fileExtension);
        Path filePath = Paths.get(dir.toString(), filename);
        deleteFileIfExists(filePath);
        Path agentConfigFilePath = Files.createFile(filePath);
        try (BufferedWriter writer = Files.newBufferedWriter(agentConfigFilePath)) {
            writer.write(configurationString);
        }

        return dir;
    }

    private DocumentDescriptor writeDocumentDescriptor(Path path, String documentId, Integer documentVersion)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException, IOException {
        DocumentDescriptor documentDescriptor = documentDescriptorStore.readDescriptorWithHistory(documentId, documentVersion);
        String filename = MessageFormat.format("{0}.descriptor.json", documentId);
        Path filePath = Paths.get(path.toString(), filename);
        deleteFileIfExists(filePath);
        // Ownership does not travel between deployments: principal and team names mean
        // something else — or nothing — on the receiving side, and writing them into a
        // file that leaves the deployment discloses them. See
        // DescriptorAccess.stripOwnership. Stripped on the copy that is written, not on
        // the object returned, which callers still use to name the exported resource.
        try (BufferedWriter writer = Files.newBufferedWriter(filePath)) {
            writer.write(jsonSerialization.serialize(DescriptorAccess.stripOwnership(copyForExport(documentDescriptor))));
        }

        return documentDescriptor;
    }

    /**
     * A copy of the descriptor to write into the archive, so stripping ownership
     * from the exported form cannot alter the object the caller goes on to use.
     */
    private static DocumentDescriptor copyForExport(DocumentDescriptor source) {
        if (source == null) {
            // The descriptor store can answer null; serialising that wrote "null" into the
            // archive before this method existed, and still does. Not this method's
            // business to change.
            return null;
        }
        DocumentDescriptor copy = new DocumentDescriptor();
        copy.setResource(source.getResource());
        copy.setName(source.getName());
        copy.setDescription(source.getDescription());
        copy.setOriginId(source.getOriginId());
        copy.setCreatedOn(source.getCreatedOn());
        copy.setLastModifiedOn(source.getLastModifiedOn());
        copy.setCreatedBy(source.getCreatedBy());
        copy.setLastModifiedBy(source.getLastModifiedBy());
        copy.setDeleted(source.isDeleted());
        return copy;
    }

    private static <T> Map<IResourceId, T> readConfigs(IResourceStore<T> store, List<URI> configUris)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        Map<IResourceId, T> ret = new LinkedHashMap<>();
        Set<String> read = new HashSet<>();
        for (URI uri : configUris) {
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            // Each resource once. IResourceId has no value equality, so the map kept a
            // full copy per reference: an agent naming one workflow a thousand times
            // read, held and archived it a thousand times.
            if (resourceId.getId() == null || read.add(identityOf(resourceId))) {
                ret.put(resourceId, store.read(resourceId.getId(), resourceId.getVersion()));
            }
        }

        return ret;
    }

    private static String identityOf(IResourceId resourceId) {
        return resourceId.getId() + "?version=" + resourceId.getVersion();
    }

    /**
     * Like {@link #readConfigs}, but a reference to a document that no longer
     * exists is skipped instead of failing the export.
     * <p>
     * Used for parser documents only. The pipeline builds its parser from the
     * workflow step itself and never loads the document, so an agent can run for
     * years with its parser step naming one that is gone — and every agent imported
     * from an archive written before parser documents travelled does exactly that,
     * because the step kept the source instance's id. Refusing to export such an
     * agent would turn a harmless dangling reference into one that blocks every
     * backup and every promotion of it.
     */
    private static <T> Map<IResourceId, T> readExistingConfigs(IResourceStore<T> store, List<URI> configUris)
            throws IResourceStore.ResourceStoreException {
        Map<IResourceId, T> ret = new LinkedHashMap<>();
        Set<String> read = new HashSet<>();
        for (URI uri : configUris) {
            IResourceId resourceId = RestUtilities.extractResourceId(uri);
            if (resourceId.getId() != null && !read.add(identityOf(resourceId))) {
                continue;
            }
            try {
                ret.put(resourceId, store.read(resourceId.getId(), resourceId.getVersion()));
            } catch (IResourceStore.ResourceNotFoundException e) {
                LOGGER.infof("Not exporting %s: it no longer exists, and the workflow's reference to it is kept as it is",
                        LogSanitizer.sanitize(uri.toString()));
            }
        }
        return ret;
    }

    private void deleteFileIfExists(Path path) throws IOException {
        if (Files.exists(path)) {
            Files.delete(path);
        }
    }

    private static String sanitizeFileName(String agentFilename) {
        if (agentFilename == null || agentFilename.isEmpty()) {
            throw new BadRequestException("Filename is empty.");
        }

        if (!agentFilename.matches("^[a-zA-Z0-9_.+\\-]+$")) {
            throw new BadRequestException("Filename contains invalid characters.");
        }

        return agentFilename;
    }

    /**
     * Validates that a string used as a path component does not contain directory
     * traversal sequences or path separators (CodeQL java/path-injection).
     */
    private static void sanitizePathComponent(String value, String paramName) {
        if (value == null || value.isEmpty()) {
            throw new BadRequestException(paramName + " must not be empty");
        }
        if (value.contains("..") || value.contains("/") || value.contains("\\")) {
            throw new BadRequestException(paramName + " contains invalid path characters");
        }
    }

    /**
     * Scans serialized config strings for {@code snippets.<name>} template
     * references.
     *
     * @return set of snippet names referenced by any config
     */
    private Set<String> extractReferencedSnippetNames(List<String> configStrings) {
        return SnippetReferences.namesIn(configStrings);
    }

    /**
     * The URIs the given parser documents name that the workflow does not.
     * <p>
     * A dictionary can be referenced either inline from a parser <em>step</em> — in
     * which case it is already in the workflow JSON — or from a parser
     * <em>document</em> the step points at. Scanning only the workflow found the
     * first kind and missed the second.
     */
    private List<URI> parserOnlyUris(Map<IResourceId, String> parserConfigs, List<URI> workflowUris, Pattern uriPattern)
            throws CallbackMatcher.CallbackMatcherException {
        if (parserConfigs == null || parserConfigs.isEmpty()) {
            return List.of();
        }
        List<URI> uris = new ArrayList<>(
                extractResourcesUris(String.join(System.lineSeparator(), parserConfigs.values()), uriPattern));
        uris.removeAll(workflowUris);
        return uris;
    }

    /**
     * The parser documents a workflow names, as text to scan for references; one
     * that cannot be read contributes nothing.
     */
    private String parserDocumentsText(String wfJson) {
        try {
            return String.join(System.lineSeparator(), convertConfigsToString(
                    readExistingConfigs(parserStore, extractResourcesUris(wfJson, PARSER_URI_PATTERN))).values());
        } catch (Exception e) {
            LOGGER.debugf("Could not read the parser documents of a workflow for the preview: %s", e.getMessage());
            return "";
        }
    }

    /**
     * Exports only snippets whose {@code name} is in the referenced set. If the
     * referenced set is empty, no snippets are exported.
     *
     * @param selectedSnippetIds
     *            the caller's snippet selection, or {@code null} when it expressed
     *            none — see {@link #parseTypedSelection(String)}
     */
    private void exportSnippets(Path agentPath, Set<String> referencedNames, Set<String> selectedSnippetIds) {
        // An empty selection asks for no snippets: nothing to read, so nothing to fail.
        if (referencedNames.isEmpty() || selectedSnippetIds != null && selectedSnippetIds.isEmpty()) {
            return;
        }

        // One per name — the one the agent's templates render. Writing every snippet
        // that shared a name put several in the archive, and the importer kept
        // whichever it happened to read first.
        Map<String, IResourceId> rendered = resolveSnippetIdsByName(referencedNames);
        try {
            // Scoped: this sweeps every snippet in the deployment and the export only
            // filters by referenced NAME afterwards, so an unscoped listing would let an
            // agent that names a snippet pull in a colleague's snippet of the same name.
            List<DocumentDescriptor> descriptors = documentDescriptorStore.readDescriptors(
                    "ai.labs.snippet", "", 0, IDescriptorStore.NO_LIMIT, false, resourceAccessGuard.listingScope());
            if (descriptors == null || descriptors.isEmpty()) {
                return;
            }

            Path snippetsDir = Files.createDirectories(Paths.get(agentPath.toString(), "snippets"));
            int exportedCount = 0;
            // A snippet that cannot be read fails the export only when it may be one the
            // agent uses: the sweep reads every snippet in the scope, most of them
            // unrelated, and one of those failing must not abort the backup.
            List<URI> unreadable = new ArrayList<>();
            Set<String> accountedNames = new HashSet<>();
            for (DocumentDescriptor descriptor : descriptors) {
                // VIEW, as GET /snippetstore requires: the listing scope admits a
                // snippet shared for USE only, whose text must not leave in an archive.
                if (!resourceAccessGuard.canAccess(descriptor, AccessLevel.VIEW)) {
                    continue;
                }
                try {
                    URI resourceUri = descriptor.getResource();
                    IResourceId resourceId = RestUtilities.extractResourceId(resourceUri);
                    if (resourceId == null)
                        continue;

                    PromptSnippet snippet;
                    try {
                        snippet = snippetStore.read(resourceId.getId(), resourceId.getVersion());
                    } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                        LOGGER.warnf("Could not read snippet %s while exporting: %s", resourceUri, e.getMessage());
                        unreadable.add(resourceUri);
                        continue;
                    }
                    if (snippet == null || snippet.getName() == null)
                        continue;

                    // Only export snippets actually referenced by this agent...
                    if (!referencedNames.contains(snippet.getName())) {
                        continue;
                    }
                    // ...the one of each name that is rendered...
                    IResourceId renderedId = rendered.get(snippet.getName());
                    if (renderedId != null && !renderedId.getId().equals(resourceId.getId())) {
                        continue;
                    }
                    // ...and, when the caller expressed a snippet selection, only
                    // those it kept.
                    if (selectedSnippetIds != null && !selectedSnippetIds.contains(resourceId.getId())) {
                        accountedNames.add(snippet.getName());
                        continue;
                    }

                    String json = serializeStored(snippet, "the prompt snippet " + resourceId.getId());
                    json = secretScrubber.scrubJson(json);
                    String filename = resourceId.getId() + "." + SNIPPET_EXT + ".json";
                    Path filePath = Paths.get(snippetsDir.toString(), filename);
                    deleteFileIfExists(filePath);
                    try (BufferedWriter writer = Files.newBufferedWriter(filePath)) {
                        writer.write(json);
                    }

                    // Write descriptor
                    String descriptorFilename = resourceId.getId() + ".descriptor.json";
                    Path descriptorPath = Paths.get(snippetsDir.toString(), descriptorFilename);
                    deleteFileIfExists(descriptorPath);
                    try (BufferedWriter writer = Files.newBufferedWriter(descriptorPath)) {
                        // Same reason as writeDocumentDescriptor: ownership does not travel.
                        writer.write(jsonSerialization.serialize(DescriptorAccess.stripOwnership(copyForExport(descriptor))));
                    }
                    accountedNames.add(snippet.getName());
                    exportedCount++;
                } catch (IResourceStore.ResourceNotFoundException e) {
                    LOGGER.debugf("Snippet descriptor references missing resource: %s", descriptor.getResource());
                }
            }
            // Every referenced name exported (or deselected): the unreadable ones were not
            // the agent's. Otherwise one of them may be, and the archive would lack it.
            if (!unreadable.isEmpty() && !accountedNames.containsAll(referencedNames)) {
                LOGGER.errorf("Could not read snippet(s) %s, and the agent's snippets %s were not all found", unreadable, referencedNames);
                throw exportIncomplete("the prompt snippets the agent uses");
            }
            if (exportedCount > 0) {
                LOGGER.infof("Exported %d snippet(s) (referenced: %s)", exportedCount, referencedNames);
            }
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to export snippets: %s", e.getMessage());
            throw exportIncomplete("the prompt snippets the agent uses");
        }
    }

    /**
     * Every {@code ${connection:…}} reference in the archived configs, in
     * first-seen order.
     */
    static Set<ConnectionReference> extractConnectionReferences(List<String> configStrings) {
        Set<ConnectionReference> references = new LinkedHashSet<>();
        for (String config : configStrings) {
            if (config == null || config.isEmpty()) {
                continue;
            }
            // The linear scanner, not the regex: CONNECTION_PATTERN backtracks over the
            // rest of the text from every unterminated "${connection:", so a config
            // full of them cost quadratic CPU per export.
            for (ReferenceScanner.Match match : ConnectionReference.findAll(config)) {
                try {
                    references.add(ConnectionReference.of(match));
                } catch (IllegalArgumentException e) {
                    LOGGER.debugf("Skipping an unparseable connection reference in an exported config: %s",
                            LogSanitizer.sanitize(e.getMessage()));
                }
            }
        }
        return references;
    }

    /**
     * Writes the connections the archived configs reference into
     * {@code connections/}, so that {@code ${connection:jira}} in an httpcall
     * header still names something after the archive is imported elsewhere.
     * <p>
     * A connection <em>document</em> only. It carries references
     * ({@code ${vault:…}}) and public identifiers, never a resolved secret, and it
     * is scrubbed on the way out like every other config as a second line of
     * defence. Grants — the tokens — live in a different store with a different
     * lifecycle and are never in an archive; a user links their account again on
     * the target.
     * <p>
     * Default-tenant references only, matching what the write path accepts today. A
     * reference that names no existing connection is logged rather than fatal: the
     * archive is still worth having, and the import side will say the same thing
     * when the reference dangles there.
     * <p>
     * That is the only failure skipped. A store, serialization, scrubbing or file
     * failure propagates, so {@code exportAgent} fails and removes its scratch
     * tree: swallowing it produced a ZIP silently missing a connection its configs
     * reference, which is a broken archive that looks like a good one.
     */
    private void exportConnections(Path agentPath, List<String> configStrings) throws IResourceStore.ResourceStoreException, IOException {
        Set<ConnectionReference> references = extractConnectionReferences(configStrings);
        if (references.isEmpty()) {
            return;
        }
        Path connectionsDir = null;
        int exported = 0;
        for (ConnectionReference reference : references) {
            if (!ConnectionReference.DEFAULT_TENANT.equals(reference.tenantId())) {
                LOGGER.warnf("Not exporting %s: only default-tenant connections are exported",
                        LogSanitizer.sanitize(reference.toReferenceString()));
                continue;
            }
            String id = connectionStore.idOfName(reference.tenantId(), reference.name());
            // Authorised against the connection itself. The agent's own workflows and
            // extension configs are covered by the VIEW check on the agent; a connection
            // is a separately owned resource the agent merely names, so naming one in a
            // config must not be a way to read it. Checked only for a connection that
            // exists — there is nothing to authorise for one that does not, and that
            // case is skipped below.
            if (id != null) {
                resourceAccessGuard.requireAccess(id, AccessLevel.VIEW, "connection");
            }
            ConnectionConfiguration connection = id == null ? null : connectionStore.readByName(reference.tenantId(), reference.name());
            if (connection == null) {
                LOGGER.warnf("The agent references %s but no such connection exists; the reference will dangle on import",
                        LogSanitizer.sanitize(reference.toReferenceString()));
                continue;
            }
            if (connectionsDir == null) {
                connectionsDir = Files.createDirectories(Paths.get(agentPath.toString(), CONNECTIONS_DIR));
            }
            // The editor read's redaction first: a record stored before the write
            // path required references can still hold a literal password or client
            // secret in a field whose name the generic scrubber does not recognise
            // (passwordRef), and GET /connectionstore never shows it.
            String json = secretScrubber.scrubJson(jsonSerialization.serialize(ConnectionReadRedactor.redactLegacyLiterals(connection)));
            Path filePath = Paths.get(connectionsDir.toString(), id + "." + CONNECTION_EXT + ".json");
            deleteFileIfExists(filePath);
            try (BufferedWriter writer = Files.newBufferedWriter(filePath)) {
                writer.write(json);
            }
            exported++;
        }
        if (exported > 0) {
            LOGGER.infof("Exported %d connection(s) (referenced: %s)", exported,
                    LogSanitizer.sanitize(references.stream().map(ConnectionReference::toReferenceString).toList().toString()));
        }
    }

    /**
     * Whether the caller may carry this schedule out in an archive or see it in the
     * preview: the schedule listing's owner rule. A schedule that runs as a real
     * user is that user's — another user's dream schedule would otherwise leave
     * with its {@code userId}, message and cron in the ZIP, although the listing
     * hides it. Unowned (system) schedules go with the agent, as before, and an
     * administrator exports everything. The importer re-stamps {@code userId}
     * anyway, so nothing an import needs is lost.
     */
    private boolean mayExportSchedule(ScheduleConfiguration schedule) {
        String userId = schedule.getUserId();
        if (ScheduleOwnerScope.isShared(userId) || resourceAccessGuard.isAdmin()) {
            return true;
        }
        return userId.equals(resourceAccessGuard.currentPrincipal());
    }

    /**
     * A HITL approval-timeout schedule or the pending next turn of a
     * self-continuing conversation: runtime state of one conversation on this
     * deployment, which never belongs in an archive.
     */
    private static boolean isConversationRuntimeSchedule(ScheduleConfiguration schedule) {
        return schedule != null && (HitlSchedules.isHitlTimeout(schedule.getMetadata())
                || ConversationContinuations.isContinuationSchedule(schedule.getMetadata()));
    }

    /**
     * Lists the agent's scheduled triggers as deselectable preview rows. Failure to
     * read them is not failure to preview: the rest of the preview is still useful.
     */
    private void addScheduleResources(List<ExportableResource> resources, String agentId) {
        try {
            for (ScheduleConfiguration schedule : scheduleStore.readSchedulesByAgentId(agentId)) {
                if (schedule == null || schedule.getId() == null || isConversationRuntimeSchedule(schedule) || !mayExportSchedule(schedule)) {
                    continue;
                }
                resources.add(new ExportableResource(schedule.getId(), null, SCHEDULE_EXT,
                        schedule.getName(), null, -1, false));
            }
        } catch (Exception e) {
            LOGGER.warnf("Could not list schedules of agent %s for the export preview: %s", agentId, e.getMessage());
        }
    }

    /**
     * Writes the agent's scheduled triggers into the archive.
     *
     * @param selectedScheduleIds
     *            the caller's schedule selection, or {@code null} when it expressed
     *            none — see {@link #parseTypedSelection(String)}
     */
    private void exportSchedules(String agentId, Path agentPath, Set<String> selectedScheduleIds) {
        if (selectedScheduleIds != null && selectedScheduleIds.isEmpty()) {
            // The caller selected no schedule: nothing to read, so a schedule store that
            // cannot answer must not fail an export that asked for none.
            return;
        }
        try {
            List<ScheduleConfiguration> schedules = scheduleStore.readSchedulesByAgentId(agentId);
            if (schedules.isEmpty()) {
                return;
            }

            Path schedulesDir = Files.createDirectories(Paths.get(agentPath.toString(), SCHEDULES_DIR));
            int exported = 0;
            for (ScheduleConfiguration schedule : schedules) {
                // A HITL approval timeout is a safety timer for one pending approval
                // on THIS deployment, not part of the agent's configuration. The
                // import surface refuses to mint one for anybody — including admins —
                // so writing it into the archive only produced a backup that could
                // not be restored.
                if (isConversationRuntimeSchedule(schedule)) {
                    continue;
                }
                if (!mayExportSchedule(schedule)) {
                    continue;
                }
                // When the caller expressed a schedule selection, only the ones it
                // kept.
                if (selectedScheduleIds != null && !selectedScheduleIds.contains(schedule.getId())) {
                    continue;
                }
                exported++;
                // A schedule that cannot be serialized is a problem with that schedule
                // (422, naming it), not a server fault.
                String json = serializeStored(schedule, "the schedule " + schedule.getId());
                json = secretScrubber.scrubJson(json);
                String filename = schedule.getId() + "." + SCHEDULE_EXT + ".json";
                Path filePath = Paths.get(schedulesDir.toString(), filename);
                deleteFileIfExists(filePath);
                try (BufferedWriter writer = Files.newBufferedWriter(filePath)) {
                    writer.write(json);
                }
            }
            LOGGER.infof("Exported %d schedule(s) for Agent %s", exported, agentId);
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to export schedules for Agent %s: %s", agentId, e.getMessage());
            throw exportIncomplete("the agent's schedules");
        }
    }
}
