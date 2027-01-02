/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.migration;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.ChannelConnector;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.IRestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore.LegacyConnector;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.ResourceUtilities;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceVisibility;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.configs.migration.model.MigrationLog;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.VaultGrantGate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import static ai.labs.eddi.configs.IRestVersionInfo.versionQueryParam;
import static ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus.deployed;
import static ai.labs.eddi.utils.RestUtilities.createURI;
import static ai.labs.eddi.utils.RestUtilities.extractResourceId;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.util.*;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * One-shot startup migration: converts legacy {@link ChannelConnector} entries
 * embedded in {@link AgentConfiguration#getChannels()} into standalone
 * {@link ChannelIntegrationConfiguration} documents.
 * <p>
 * Follows the same flag-based pattern as {@link V6RenameMigration}: checks a
 * {@code MigrationLogStore} flag on startup and runs only once.
 * <p>
 * Since Slack channel support was introduced as a preview feature with very few
 * users, this migration is intentionally simple. It creates one
 * {@code ChannelIntegrationConfiguration} per unique {@code channelId}, merging
 * multiple agents targeting the same channel into a multi-target config.
 *
 * <h3>Every created channel gets its descriptor</h3> The router, the REST
 * listings and this migration's own duplicate check all find channel
 * configurations by listing {@code ai.labs.channel} descriptors, and nothing
 * writes one for an in-process create ({@code DocumentDescriptorFilter} runs
 * only for HTTP responses). The first version of this migration wrote none: its
 * channels were invisible, the router kept routing through the legacy
 * connectors, and a re-run after a partial failure created every channel again.
 * The completion flag was therefore renamed, so a deployment that finished that
 * first run migrates once more and gets visible configurations. The documents
 * the first run created stay where they are, unreferenced: no API lists or
 * reads them, and removing them would need a scan of the raw collection for
 * nothing a user can reach.
 *
 * <h3>Who may keep what they had</h3> A connector could be deployed without the
 * identity rules of the channel API, so converting it blindly would launder a
 * Slack identity its owner may not use into a supported integration. Only what
 * production served is converted: the highest version recorded as deployed
 * there. A connector whose author may know its signing secret and that shares
 * its Slack identity with something its agent's owner may not edit, or that
 * names a secret its agent is not granted, is not converted. Once the migration
 * is complete the router serves no connector without an administrator's
 * approval ({@link LegacyConnectorApprovals}), so neither is it served.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class ChannelConnectorMigration {

    private static final Logger LOGGER = Logger.getLogger(ChannelConnectorMigration.class);
    /**
     * {@code -v2}: the first run, recorded as
     * {@code channel-connector-migration-complete}, wrote no descriptors.
     */
    static final String MIGRATION_KEY = "channel-connector-migration-v2-complete";

    /**
     * Trigger keywords reserved by the router — migration must not generate these.
     */
    private static final Set<String> RESERVED_TRIGGERS = Set.of("help");

    private final IDeploymentStore deploymentStore;
    private final IAgentStore agentStore;
    private final IChannelIntegrationStore channelStore;
    private final IDocumentDescriptorStore descriptorStore;
    private final IMigrationLogStore migrationLogStore;
    private final ChannelTypeRegistry channelTypes;

    /** Outside CDI (tests): the built-in channel types only. */
    public ChannelConnectorMigration(IDeploymentStore deploymentStore,
            IAgentStore agentStore,
            IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IMigrationLogStore migrationLogStore) {
        this(deploymentStore, agentStore, channelStore, descriptorStore, migrationLogStore, ChannelTypeRegistry.builtIns());
    }

    @Inject
    public ChannelConnectorMigration(IDeploymentStore deploymentStore,
            IAgentStore agentStore,
            IChannelIntegrationStore channelStore,
            IDocumentDescriptorStore descriptorStore,
            IMigrationLogStore migrationLogStore,
            ChannelTypeRegistry channelTypes) {
        this.channelTypes = channelTypes != null ? channelTypes : ChannelTypeRegistry.builtIns();
        this.deploymentStore = deploymentStore;
        this.agentStore = agentStore;
        this.channelStore = channelStore;
        this.descriptorStore = descriptorStore;
        this.migrationLogStore = migrationLogStore;
    }

    /**
     * Run the channel connector migration if not already applied. Called from
     * {@code AgentDeploymentManagement.autoDeployAgents()}.
     */
    public void runIfNeeded() {
        // Due again however this run ends, a log that cannot be read included, unless
        // it is done.
        retryAt = System.currentTimeMillis() + RETRY_AFTER_MS;
        if (migrationLogStore.readMigrationLog(MIGRATION_KEY) != null) {
            retryAt = NO_RETRY;
            LOGGER.debug("Channel connector migration already applied — skipping");
            return;
        }

        LOGGER.info("Starting channel connector migration...");

        try {
            // Recorded as EDDI's own change, not an anonymous one.
            int[] result = ConfigChangeContext.supply(ChangeContext.system("ChannelConnectorMigration",
                    "Moved an agent's legacy channel connector to a channel integration"), this::migrateConnectors); // [created, failed, skipped]
            int created = result[0];
            int failed = result[1];
            int skipped = result[2];
            LOGGER.infof("Channel connector migration complete: %d created, %d failed, %d skipped (already existed)",
                    created, failed, skipped);

            if (failed > 0) {
                LOGGER.errorf("Channel connector migration had %d failure(s) — "
                        + "will retry in a few minutes. Check the log lines above for details.", failed);
                return; // Don't set flag so it retries
            }
        } catch (Exception e) {
            LOGGER.error("Channel connector migration failed — will retry in a few minutes", e);
            return; // Don't set flag so it retries
        }

        migrationLogStore.createMigrationLog(new MigrationLog(MIGRATION_KEY));
        retryAt = NO_RETRY;
    }

    private static final long NO_RETRY = Long.MAX_VALUE;
    static final long RETRY_AFTER_MS = 10 * 60_000L;
    /** When a run of this node that did not complete is due again. */
    volatile long retryAt = NO_RETRY;

    /**
     * Whether the last run on this node left something undecided and is due again.
     * Asked by the deployment sweep, which then runs it under the cluster lease.
     */
    public boolean isRetryDue() {
        return System.currentTimeMillis() >= retryAt;
    }

    private int[] migrateConnectors() {
        // Group connectors by channelType:channelId
        var channelGroups = new LinkedHashMap<String, List<ConnectorEntry>>();

        List<DeploymentInfo> statuses;
        try {
            statuses = deploymentStore.readDeploymentInfos(deployed);
        } catch (Exception e) {
            LOGGER.warn("Failed to read deployment infos for channel migration", e);
            throw new RuntimeException("Cannot read deployment infos", e);
        }
        for (var status : servedInProduction(statuses)) {
            String agentId = status.getAgentId();
            AgentConfiguration agentConfig;
            try {
                agentConfig = agentStore.read(agentId, status.getAgentVersion());
            } catch (Exception e) {
                LOGGER.warnf("Skipping agent %s during channel migration: %s", agentId, e.getMessage());
                continue;
            }
            if (agentConfig == null || agentConfig.getChannels() == null) {
                continue;
            }
            // Outside the skip above, deliberately: a descriptor that cannot be read aborts
            // the run (see readAgentDescriptor).
            DocumentDescriptor agentDescriptor = readAgentDescriptor(agentId, status.getAgentVersion());
            for (var connector : agentConfig.getChannels()) {
                if (connector.getType() == null || connector.getConfig() == null) {
                    continue;
                }
                String channelId = connector.getConfig().get("channelId");
                if (channelId == null || channelId.isBlank()) {
                    continue;
                }
                String channelType = connector.getType().toString().toLowerCase(Locale.ROOT);
                String groupKey = channelType + ":" + channelId;
                channelGroups.computeIfAbsent(groupKey, k -> new ArrayList<>())
                        .add(new ConnectorEntry(connector, agentId, status.getAgentVersion(), channelType, agentDescriptor));
            }
        }

        // Pre-load existing channel configs to avoid creating duplicates on retry.
        // channelStore.create() generates a new UUID every time, so re-running
        // after partial failure would accumulate duplicate configs without this check.
        var existingKeys = loadExistingChannelKeys();

        int created = 0;
        int skipped = 0;
        int failed = 0;
        List<LegacyConnector> connectors = channelGroups.values().stream().flatMap(List::stream).filter(entry -> "slack".equals(entry.channelType()))
                .map(entry -> new LegacyConnector(entry.agentId(), entry.connector().getConfig())).toList();
        for (var entry : channelGroups.entrySet()) {
            // Skip if a config for this channelType:channelId already exists
            if (existingKeys.contains(entry.getKey())) {
                skipped++;
                LOGGER.debugf("  Skipping %s — config already exists", entry.getKey());
                continue;
            }
            var entries = new ArrayList<ConnectorEntry>();
            boolean undecided = false;
            for (ConnectorEntry candidate : entry.getValue()) {
                try {
                    Optional<Refusal> refusal = refusalOf(candidate, connectors);
                    if (refusal.isEmpty()) {
                        entries.add(candidate);
                    } else {
                        logNotMigrated(candidate, entry.getKey(), refusal.get().why(), refusal.get().remedy());
                    }
                } catch (RuntimeException e) {
                    undecided = true;
                    LOGGER.errorf("  It could not be checked whether the legacy channel connector of agent %s for %s may be migrated - not "
                            + "migrated, it is tried again in a few minutes. Until then it is served only if its signing secret is a secret of "
                            + "the shared vault: %s", sanitize(candidate.agentId()), sanitize(entry.getKey()), sanitize(e.getMessage()));
                }
            }
            if (undecided) {
                failed++;
                continue;
            }
            // The one 6.7 served comes first and gives the integration its
            // credentials, its default target and its owner: the router of 6.7 listed
            // the agents by the last modification of the deployed version and the
            // oldest one won. The server stamps that time, so an author can lose the
            // channel by it but not take it. The id only breaks a tie.
            entries.sort(Comparator.comparingLong(ConnectorEntry::lastModified).thenComparing(ConnectorEntry::agentId));
            for (var others = entries.listIterator(Math.min(1, entries.size())); others.hasNext();) {
                ConnectorEntry other = others.next();
                if (enforcing() && !(ownerRights.ownerMayEdit(other.agentId(), entries.get(0).agentId())
                        && ownerRights.ownerMayEdit(entries.get(0).agentId(), other.agentId()))) {
                    others.remove();
                    logNotMigrated(other, entry.getKey(), "names the channel that agent " + entries.get(0).agentId()
                            + " of another owner had before", "add the agent as a target of the channel's integration, or give that integration up");
                }
            }
            if (entries.isEmpty()) {
                skipped++;
                continue;
            }

            // Warn on credential divergence across agents sharing the same channel
            warnOnCredentialDivergence(entry.getKey(), entries);

            var first = entries.get(0);
            String channelId = first.connector().getConfig().get("channelId");
            String channelType = first.channelType();
            String unregistered = unregisteredTypeWarning(channelTypes, channelType, channelId);
            if (unregistered != null) {
                LOGGER.warn(unregistered);
            }

            var config = new ChannelIntegrationConfiguration();
            config.setName(channelType + " — " + channelId);
            config.setChannelType(channelType);
            // Clean platformConfig: only carry channel-level credentials
            // (channelId, botToken, signingSecret), not per-connector fields like groupId
            var cleanedPlatformConfig = new HashMap<String, String>();
            var rawConfig = first.connector().getConfig();
            for (String credKey : List.of("channelId", "botToken", "signingSecret")) {
                if (rawConfig.containsKey(credKey)) {
                    cleanedPlatformConfig.put(credKey, rawConfig.get(credKey));
                }
            }
            config.setPlatformConfig(cleanedPlatformConfig);

            var targets = new ArrayList<ChannelTarget>();
            var usedNames = new HashSet<String>();

            for (var ce : entries) {
                var target = new ChannelTarget();
                String baseName = slugify(ce.agentName() != null ? ce.agentName() : ce.agentId());
                String targetName = baseName;
                int counter = 2;
                while (!usedNames.add(targetName)) {
                    targetName = baseName + "-" + counter++;
                }
                target.setName(targetName);
                target.setType(ChannelTarget.TargetType.AGENT);
                target.setTargetId(ce.agentId());

                String groupId = ce.connector().getConfig().get("groupId");
                if (groupId != null && !groupId.isBlank()) {
                    target.setType(ChannelTarget.TargetType.GROUP);
                    target.setTargetId(groupId);
                }

                // Only assign trigger if it's not a reserved keyword
                if (!RESERVED_TRIGGERS.contains(targetName)) {
                    target.setTriggers(List.of(targetName));
                } else {
                    LOGGER.warnf("  Skipping reserved trigger '%s' for target in channel %s:%s",
                            targetName, channelType, channelId);
                    target.setTriggers(List.of());
                }
                targets.add(target);
            }

            config.setTargets(targets);
            config.setDefaultTargetName(targets.get(0).getName());

            IResourceStore.IResourceId createdId;
            try {
                createdId = channelStore.create(config);
            } catch (Exception e) {
                failed++;
                LOGGER.warnf("  Failed to create config for %s:%s — %s", channelType, channelId, e.getMessage());
                continue;
            }
            try {
                descriptorStore.createDescriptor(createdId.getId(), createdId.getVersion(),
                        channelDescriptor(createdId, config, first.agentDescriptor()), ChangeKind.CREATE);
                created++;
                // WARN: the one place that says which integrations nobody created by hand.
                LOGGER.warnf("  Migrated channel %s:%s (%d targets) to channel integration %s '%s', owned by %s - check that its owner may serve "
                        + "this Slack workspace", sanitize(channelType), sanitize(channelId), targets.size(), createdId.getId(),
                        sanitize(config.getName()), ownerOf(first));
            } catch (Exception e) {
                // Without its descriptor the config is invisible to the router and to the
                // duplicate check, so the next run would create it again: undo it instead.
                failed++;
                LOGGER.warnf("  Failed to write the descriptor for %s:%s — %s", channelType, channelId, e.getMessage());
                removeCreatedChannel(createdId);
            }
        }

        return new int[]{created, failed, skipped};
    }

    /**
     * What the router served: the highest version of each agent recorded as
     * deployed to production. A row without an environment is an old production
     * one.
     */
    private static Collection<DeploymentInfo> servedInProduction(List<DeploymentInfo> recorded) {
        Map<String, DeploymentInfo> served = new LinkedHashMap<>();
        for (DeploymentInfo info : recorded) {
            if (info.getAgentId() != null && info.getAgentVersion() != null
                    && (info.getEnvironment() == null || info.getEnvironment() == Deployment.Environment.production)) {
                served.merge(info.getAgentId(), info, (a, b) -> a.getAgentVersion() >= b.getAgentVersion() ? a : b);
            }
        }
        return served.values();
    }

    private static void logNotMigrated(ConnectorEntry entry, String channel, String why, String what) {
        String owner = ownerOf(entry);
        LOGGER.errorf("  The legacy channel connector of agent %s (owned by %s) for %s is NOT migrated and not served: it %s. To settle it, %s, or "
                + "create a channel integration with platformConfig.teamId for the channel", sanitize(entry.agentId()), owner, sanitize(channel),
                sanitize(why), sanitize(what));
    }

    private static String ownerOf(ConnectorEntry entry) {
        return entry.agentDescriptor() == null || entry.agentDescriptor().getOwnerId() == null
                ? "nobody"
                : "'" + sanitize(entry.agentDescriptor().getOwnerId()) + "'";
    }

    /** Field-injected so the constructors keep their shape; null in tests. */
    @Inject
    LegacyConnectorApprovals approvals;

    @Inject
    ChannelApproverAuthority ownerRights;

    @Inject
    WorkspaceSettings workspaceSettings;

    @Inject
    VaultGrantChecker vaultGrantChecker;

    @Inject
    SecretResolver secretResolver;

    /** Looked up late: it reaches the deployments through the channel router. */
    @Inject
    Instance<RestChannelIntegrationStore> channelRules;

    private boolean enforcing() {
        return workspaceSettings != null && workspaceSettings.isEnforcing();
    }

    /**
     * Why {@code entry} must not become an integration, or empty when it may.
     * <p>
     * What decides is who knows the signing secret, since whoever does can name any
     * user of the workspace. A connector whose signing secret only administrators
     * know is converted: its author cannot forge anything with it, and sharing one
     * Slack app through the vault is no conflict. Any other one is refused when its
     * author could still move it to another workspace, approved or not, or when it
     * shares a Slack identity with something its owner may not edit.
     *
     * @throws RuntimeException
     *             when that cannot be told right now
     */
    private Optional<Refusal> refusalOf(ConnectorEntry entry, List<LegacyConnector> connectors) {
        Map<String, String> settings = entry.connector().getConfig();
        boolean judged = enforcing() && "slack".equals(entry.channelType());
        if (judged && approvals.canChangeWorkspace(settings)) {
            return Optional.of(new Refusal("has a signing secret its author may know and a bot token whose value its author can change, and with "
                    + "it the Slack workspace",
                    "move the bot token to a secret an administrator stores in the shared vault and have an "
                            + "administrator deploy the agent with approveChannels=true"));
        }
        if (approvals != null && approvals.isApproved(entry.agentId(), settings)) {
            return Optional.empty();
        }
        Optional<String> ungranted = ungrantedSecretOf(entry.agentId(), settings);
        String deploy = "deploy version " + entry.agentVersion() + " of the agent as an administrator with approveChannels=true to put the "
                + "connector into service";
        if (ungranted.isPresent() || !judged || approvals.signedByAdministratorsSecret(settings)) {
            return ungranted.map(why -> new Refusal(why, deploy));
        }
        return channelRules.get()
                .legacyConnectorConflict(new LegacyConnector(entry.agentId(), settings), connectors,
                        otherId -> ownerRights.ownerMayEdit(entry.agentId(), otherId))
                .map(other -> new Refusal("has a signing secret its author may know and shares its Slack identity with " + other
                        + ", which the owner of the agent may not edit", deploy));
    }

    /** Why a connector is not migrated, and what settles it. */
    private record Refusal(String why, String remedy) {
    }

    /**
     * The integration's secrets are resolved outside the agent grants, so a secret
     * the agent is not granted must not get there by the conversion. Follows
     * {@code eddi.vault.grant-enforcement}, as what served the connector did.
     */
    private Optional<String> ungrantedSecretOf(String agentId, Map<String, String> settings) {
        var mode = secretResolver == null ? VaultGrantGate.Mode.ENFORCE : secretResolver.grantEnforcement();
        if (vaultGrantChecker == null || mode == VaultGrantGate.Mode.OFF) {
            return Optional.empty();
        }
        List<String> credentials = Stream.of("botToken", "signingSecret").map(settings::get).filter(Objects::nonNull).toList();
        for (var restricted : vaultGrantChecker.findAgentRestrictedReferences(credentials)) {
            if (!restricted.unverifiable() && restricted.grantedAgents().contains(agentId)) {
                continue;
            }
            if (mode == VaultGrantGate.Mode.WARN) {
                LOGGER.warnf("  Agent %s is not granted a vault secret its legacy channel connector names: %s. Migrated anyway "
                        + "(eddi.vault.grant-enforcement=warn)", sanitize(agentId), sanitize(restricted.reference()));
            } else if (restricted.unverifiable()) {
                throw new IllegalStateException("the grant of a secret it names could not be read");
            } else {
                return Optional.of("names the vault secret " + restricted.reference() + ", which the agent is not granted");
            }
        }
        return Optional.empty();
    }

    /**
     * The WARN for a legacy connector whose type no registered channel type has, or
     * {@code null} when it is registered.
     * <p>
     * Such a connector is copied as written: the legacy connector was not routed
     * either, and guessing a type ({@code eddi://ai.labs.channel.slack} to
     * {@code slack}) would change the integration's routing key behind the
     * operator's back. But the integration routes nothing, which used to go unsaid:
     * the log said "Migrated channel" and nothing else.
     */
    static String unregisteredTypeWarning(ChannelTypeRegistry registry, String channelType, String channelId) {
        if (registry.find(channelType).isPresent()) {
            return null;
        }
        return "  Channel " + sanitize(channelType) + ":" + sanitize(channelId) + " uses channel type '" + sanitize(channelType)
                + "', which no registered channel type has (registered: " + registry.ids() + "). The integration is created as "
                + "it was declared but routes nothing until its channelType is corrected (PUT /channelstore/channels/{id}).";
    }

    private record ConnectorEntry(ChannelConnector connector, String agentId, Integer agentVersion,
            String channelType, DocumentDescriptor agentDescriptor) {

        /** When the deployed version was last modified; unknown counts as latest. */
        long lastModified() {
            return agentDescriptor == null || agentDescriptor.getLastModifiedOn() == null
                    ? Long.MAX_VALUE
                    : agentDescriptor.getLastModifiedOn().getTime();
        }

        /** The agent's display name, or {@code null} when it has none. */
        String agentName() {
            if (agentDescriptor == null || agentDescriptor.getName() == null || agentDescriptor.getName().isBlank()) {
                return null;
            }
            return agentDescriptor.getName();
        }
    }

    /**
     * The descriptor of a migrated channel: named like the configuration, and owned
     * and filed like the agent it routes to by default, so whoever could see that
     * agent sees its channel.
     * <p>
     * The agent's visibility is copied only when it is {@code private}. Any wider
     * one becomes {@code space}, the default for a new resource: a channel holds
     * the bot's credentials, and an agent published or opened to the organisation
     * <em>to talk to</em> does not make its channel configuration something
     * everyone should read. Grants are not copied, for the same reason. An agent
     * without a descriptor, or without an owner, leaves the channel unowned, as
     * legacy data — which is what that agent is too.
     */
    private static DocumentDescriptor channelDescriptor(IResourceStore.IResourceId createdId,
                                                        ChannelIntegrationConfiguration config, DocumentDescriptor agentDescriptor) {
        var descriptor = ResourceUtilities.createDocumentDescriptor(createURI(
                IRestChannelIntegrationStore.resourceURI, createdId.getId(), versionQueryParam, createdId.getVersion()));
        descriptor.setName(config.getName());
        if (agentDescriptor != null) {
            descriptor.setOwnerId(agentDescriptor.getOwnerId());
            descriptor.setSpaceId(agentDescriptor.getSpaceId());
            descriptor.setVisibility(agentDescriptor.resourceVisibility() == ResourceVisibility.privateAccess
                    ? ResourceVisibility.privateAccess.wireName()
                    : ResourceVisibility.space.wireName());
        }
        return DescriptorAccess.rebuildIndex(descriptor);
    }

    private void removeCreatedChannel(IResourceStore.IResourceId createdId) {
        try {
            channelStore.deleteAllPermanently(createdId.getId());
        } catch (Exception e) {
            LOGGER.errorf(e, "  Channel config %s has no descriptor and could not be removed again; it is unreachable "
                    + "through every API and can be deleted from the channel collection by hand.", createdId.getId());
        }
    }

    /**
     * Load all existing channel integration configs and return their
     * {@code channelType:channelId} keys. Used to detect duplicates on retry.
     * <p>
     * A listing that fails aborts the run, which then retries on the next start:
     * carrying on without the keys would create a second config for every channel
     * that already has one.
     */
    private Set<String> loadExistingChannelKeys() {
        var keys = new HashSet<String>();
        try {
            var descriptors = descriptorStore.readDescriptors(
                    "ai.labs.channel", "", 0, IDescriptorStore.NO_LIMIT, false);
            for (var descriptor : descriptors) {
                try {
                    var resId = extractResourceId(
                            descriptor.getResource());
                    if (resId == null || resId.getId() == null)
                        continue;
                    var config = channelStore.read(resId.getId(), resId.getVersion());
                    if (config != null && config.getChannelType() != null
                            && config.getPlatformConfig() != null) {
                        String chId = config.getPlatformConfig().get("channelId");
                        if (chId != null && !chId.isBlank()) {
                            keys.add(config.getChannelType().toLowerCase(Locale.ROOT)
                                    + ":" + chId);
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debugf("Skipping descriptor during duplicate check: %s",
                            e.getMessage());
                }
            }
        } catch (Exception e) {
            // Only the listing itself lands here; one unreadable config is skipped above.
            throw new IllegalStateException("Cannot list the existing channel configs, so duplicates cannot be ruled out", e);
        }
        return keys;
    }

    /**
     * Read an agent's document descriptor, for its name and its ownership. Returns
     * {@code null} when the agent has none, which makes its channel unowned like
     * the agent itself.
     * <p>
     * A read that fails is not an agent without an owner, and treating it as one
     * would open the channel to everyone under the default legacy policy. It aborts
     * the run instead, which then retries on the next start. Skipping only that
     * agent would not do: a channel it shares would be created without its target,
     * and the retry would skip that channel as already migrated.
     */
    private DocumentDescriptor readAgentDescriptor(String agentId, Integer version) {
        try {
            return descriptorStore.readDescriptor(agentId, version);
        } catch (IResourceStore.ResourceNotFoundException e) {
            LOGGER.debugf("Agent %s has no descriptor; its channel is migrated unowned", agentId);
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("Cannot read the descriptor of agent " + agentId
                    + ", so the owner of its channel is unknown", e);
        }
    }

    /**
     * Slugify a name for use as a target name / trigger keyword.
     */
    private static String slugify(String input) {
        String slug = input.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-|-$", "");
        // Fallback: if input was all special chars (emoji, etc.), use a prefix
        return slug.isEmpty() ? "target" : slug;
    }

    /**
     * Log WARN if agents sharing the same channelId have divergent credentials, so
     * operators can reconcile manually after migration.
     */
    private void warnOnCredentialDivergence(String groupKey, List<ConnectorEntry> entries) {
        if (entries.size() < 2)
            return;
        String refBotToken = entries.get(0).connector().getConfig().get("botToken");
        String refSigning = entries.get(0).connector().getConfig().get("signingSecret");

        var divergentAgents = new ArrayList<String>();
        for (int i = 1; i < entries.size(); i++) {
            var cfg = entries.get(i).connector().getConfig();
            if (!Objects.equals(refBotToken, cfg.get("botToken"))
                    || !Objects.equals(refSigning, cfg.get("signingSecret"))) {
                divergentAgents.add(entries.get(i).agentId());
            }
        }
        if (!divergentAgents.isEmpty()) {
            LOGGER.warnf("  CREDENTIAL DIVERGENCE for %s — agents %s have different "
                    + "botToken/signingSecret than %s. Only the first agent's credentials "
                    + "will be used. Please reconcile manually after migration.",
                    groupKey, divergentAgents, entries.get(0).agentId());
        }
    }
}
