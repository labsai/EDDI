/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.cluster.ClusterMessageSigner;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IEvidenceSheetStore;
import ai.labs.eddi.configs.groups.ISharedArtifactStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.EvidenceSheet;
import ai.labs.eddi.configs.groups.model.SharedArtifact;
import ai.labs.eddi.configs.groups.mongo.GroupConversationStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.oauth.IOAuthStateStore;
import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.IConversationCheckpointStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.OwedMemoryWriter;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.UnaryOperator;

/**
 * Orchestrates GDPR-compliant data operations across all stores.
 * <p>
 * <strong>Deletion:</strong> Cascades erasure across all stores containing user
 * PII. User memories and conversations are permanently deleted. Audit ledger
 * rows are kept, but their content is redacted and the user id pseudonymized
 * ({@link AuditLedgerService#eraseUser}); database logs are pseudonymized.
 * <p>
 * <strong>Export:</strong> Aggregates all user data into a single
 * JSON-serializable bundle (GDPR Art. 15/20 — Right of Access / Data
 * Portability).
 * <p>
 * <strong>Restriction (Art. 18):</strong> {@link #isProcessingRestricted} reads
 * the store on every call by default — the verdict is <em>not</em> cached
 * unless a deployment opts in with {@link #RESTRICTION_CACHE_TTL_PROPERTY}. The
 * cache is node-local and has no cross-node invalidation, so a cached "not
 * restricted" is exactly what would let a second replica keep processing a user
 * who has just been restricted elsewhere. Caching is a single-node /
 * conversation-affinity optimisation, not a default.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class GdprComplianceService {

    private static final Logger LOGGER = Logger.getLogger(GdprComplianceService.class);

    private final IUserMemoryStore userMemoryStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final IUserConversationStore userConversationStore;
    private final IDatabaseLogs databaseLogs;
    private final IAuditStore auditStore;
    private final AuditLedgerService auditLedgerService;
    private final Instance<IAttachmentStore> attachmentStorageInstance;
    private final IHitlToolJournalStore hitlToolJournalStore;
    private final IConversationDescriptorStore conversationDescriptorStore;
    private final IConversationCheckpointStore checkpointStore;
    private final Instance<GroupConversationStore> groupConversationStoreInstance;
    private final Instance<ISharedArtifactStore> sharedArtifactStoreInstance;
    /**
     * Set by CDI; {@code null} in tests that build the service by hand, which skips
     * evidence sheets.
     */
    private Instance<IEvidenceSheetStore> evidenceSheetStoreInstance;

    @Inject
    void setEvidenceSheetStore(Instance<IEvidenceSheetStore> evidenceSheetStore) {
        this.evidenceSheetStoreInstance = evidenceSheetStore;
    }
    private final IScheduleStore scheduleStore;
    private final Instance<AutoVaultedSecrets> autoVaultedSecretsInstance;
    private final ICache<String, UserConversation> userConversationCache;
    /**
     * Null in the older test seams, and unresolvable where no backend provides it.
     */
    private final Instance<IConnectionGrantStore> connectionGrantStoreInstance;
    /**
     * Null in the older test seams, and unresolvable where no backend provides it.
     */
    private final Instance<IOAuthStateStore> oauthStateStoreInstance;
    private final Iterable<UserErasureParticipant> erasureParticipants;
    /**
     * Art. 18 restriction flags, short-TTL — <strong>off unless a deployment
     * switches it on</strong>. {@code isProcessingRestricted} is called at
     * conversation start and on every {@code say}/{@code sayStreaming}, so an
     * uncached lookup is a store round trip per turn on the hottest path in the
     * system — to read a flag only an admin endpoint ever changes. That is the
     * whole case for caching, and it is only sound on one node (or with
     * conversation affinity), which is why it is opt-in. Both admin endpoints
     * invalidate the entry explicitly, so the TTL is only a backstop for another
     * cluster node's write.
     * <p>
     * <strong>Null unless caching is switched on, which is not the default</strong>
     * — see {@link #RESTRICTION_CACHE_TTL_PROPERTY}. Every access goes through
     * {@link #cachedRestriction}, {@link #publishRestriction},
     * {@link #offerUnrestricted} or {@link #forgetRestriction}, so the disabled
     * case is handled in one place rather than at each call site.
     */
    private final ICache<String, Boolean> restrictionCache;

    /**
     * Stores that joined erasure and export by registering an
     * {@link IGdprParticipant} bean. Field-injected so the constructor every test
     * builds this service with stays as it is; null in those tests, which means "no
     * participants".
     */
    @Inject
    Instance<IGdprParticipant> participantInstances;

    /**
     * Cluster mode: stops the user's work on the other nodes and purges dead
     * letters. Field-injected; null in tests built with {@code new}.
     */
    @Inject
    IClusterRpc clusterRpc;

    /**
     * Cluster mode: seals the user-id hash of the cluster stop (B5) when a cluster
     * signing key is configured. Field-injected; null in tests.
     */
    @Inject
    Instance<ClusterMessageSigner> clusterSigner;

    /**
     * How long the cluster stop waits for every other node (B5): its own budget,
     * not the 2 s NATS request timeout every other RPC shares — an erasure is rare
     * and a node busy with a GC pause must still be counted.
     */
    @ConfigProperty(name = "eddi.cluster.gdpr-stop-timeout", defaultValue = "10s")
    Duration clusterStopTimeout = Duration.ofSeconds(10);

    @Inject
    IConversationCoordinator conversationCoordinator;

    /**
     * The erasure guarantee for rows written asynchronously (alert events, and any
     * other {@code AsyncErasureWriter}): tombstones before the deletes, a drain
     * barrier in the stop step, verification in the participants. Field-injected;
     * null in tests built with {@code new}, which then run without it.
     */
    @Inject
    ErasureGuard erasureGuard;

    /**
     * Stored allowances of delegations between conversations. Field-injected; null
     * when the service is built by hand.
     */
    @Inject
    Instance<DelegationLedger> delegationLedger;

    /**
     * The keyed pseudonym for database logs, log lines and compliance records (L9).
     * Field-injected; null in tests built with {@code new}, which then get the
     * unsalted {@link AuditHmac#pseudonymFor} they were written against.
     */
    @Inject
    GdprPseudonymizer pseudonymizer;

    /**
     * Group configurations, read by the export to tell a discussion's human members
     * from its agents (their ids are masked in the subject's bundle).
     * Field-injected and lazy; null in tests built with {@code new}, which fall
     * back to the transcript heuristics of {@link ThirdPartyIdentifiers}.
     */
    @Inject
    Instance<IAgentGroupStore> agentGroupStore;

    /**
     * The durable record of erased people that projections rebuilt from the audit
     * ledger consult (approval analytics). Field-injected; null in tests built with
     * {@code new}.
     */
    @Inject
    ErasedSubjects erasedSubjects;

    private String pseudonymFor(String userId) {
        return pseudonymizer != null ? pseudonymizer.pseudonymFor(userId) : AuditHmac.pseudonymFor(userId);
    }

    @Inject
    public GdprComplianceService(IUserMemoryStore userMemoryStore,
            IConversationMemoryStore conversationMemoryStore,
            IUserConversationStore userConversationStore,
            IDatabaseLogs databaseLogs,
            IAuditStore auditStore,
            AuditLedgerService auditLedgerService,
            Instance<IAttachmentStore> attachmentStorageInstance,
            IHitlToolJournalStore hitlToolJournalStore,
            IConversationDescriptorStore conversationDescriptorStore,
            IConversationCheckpointStore checkpointStore,
            Instance<GroupConversationStore> groupConversationStoreInstance,
            Instance<ISharedArtifactStore> sharedArtifactStoreInstance,
            IScheduleStore scheduleStore,
            Instance<IConnectionGrantStore> connectionGrantStoreInstance,
            Instance<IOAuthStateStore> oauthStateStoreInstance,
            Instance<UserErasureParticipant> erasureParticipants,
            Instance<AutoVaultedSecrets> autoVaultedSecretsInstance,
            ICacheFactory cacheFactory,
            @ConfigProperty(name = RESTRICTION_CACHE_TTL_PROPERTY,
                            defaultValue = RESTRICTION_CACHE_TTL_DEFAULT) long restrictionCacheTtlSeconds) {
        this(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore, auditLedgerService,
                attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, connectionGrantStoreInstance,
                oauthStateStoreInstance, (Iterable<UserErasureParticipant>) erasureParticipants, autoVaultedSecretsInstance, cacheFactory,
                restrictionCacheTtlSeconds);
    }

    /**
     * Test seam with the collaborators the erasure cascade gained later: the grant
     * store (null when absent) and the in-flight-work participants as a plain
     * iterable, so a test needs no CDI {@code Instance} for them.
     */
    GdprComplianceService(IUserMemoryStore userMemoryStore,
            IConversationMemoryStore conversationMemoryStore,
            IUserConversationStore userConversationStore,
            IDatabaseLogs databaseLogs,
            IAuditStore auditStore,
            AuditLedgerService auditLedgerService,
            Instance<IAttachmentStore> attachmentStorageInstance,
            IHitlToolJournalStore hitlToolJournalStore,
            IConversationDescriptorStore conversationDescriptorStore,
            IConversationCheckpointStore checkpointStore,
            Instance<GroupConversationStore> groupConversationStoreInstance,
            Instance<ISharedArtifactStore> sharedArtifactStoreInstance,
            IScheduleStore scheduleStore,
            Instance<IConnectionGrantStore> connectionGrantStoreInstance,
            Instance<IOAuthStateStore> oauthStateStoreInstance,
            Iterable<UserErasureParticipant> erasureParticipants,
            ICacheFactory cacheFactory,
            long restrictionCacheTtlSeconds) {
        this(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore, auditLedgerService,
                attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, connectionGrantStoreInstance,
                oauthStateStoreInstance, erasureParticipants, null, cacheFactory, restrictionCacheTtlSeconds);
    }

    /**
     * Test seam with every collaborator: the grant store, the in-flight-work
     * participants as a plain iterable, and the auto-vaulted secret cleaner (null
     * when absent, which skips that erasure step).
     */
    GdprComplianceService(IUserMemoryStore userMemoryStore,
            IConversationMemoryStore conversationMemoryStore,
            IUserConversationStore userConversationStore,
            IDatabaseLogs databaseLogs,
            IAuditStore auditStore,
            AuditLedgerService auditLedgerService,
            Instance<IAttachmentStore> attachmentStorageInstance,
            IHitlToolJournalStore hitlToolJournalStore,
            IConversationDescriptorStore conversationDescriptorStore,
            IConversationCheckpointStore checkpointStore,
            Instance<GroupConversationStore> groupConversationStoreInstance,
            Instance<ISharedArtifactStore> sharedArtifactStoreInstance,
            IScheduleStore scheduleStore,
            Instance<IConnectionGrantStore> connectionGrantStoreInstance,
            Instance<IOAuthStateStore> oauthStateStoreInstance,
            Iterable<UserErasureParticipant> erasureParticipants,
            Instance<AutoVaultedSecrets> autoVaultedSecretsInstance,
            ICacheFactory cacheFactory,
            long restrictionCacheTtlSeconds) {
        this.connectionGrantStoreInstance = connectionGrantStoreInstance;
        this.oauthStateStoreInstance = oauthStateStoreInstance;
        this.erasureParticipants = erasureParticipants == null ? List.of() : erasureParticipants;
        this.userMemoryStore = userMemoryStore;
        this.conversationMemoryStore = conversationMemoryStore;
        this.userConversationStore = userConversationStore;
        this.databaseLogs = databaseLogs;
        this.auditStore = auditStore;
        this.auditLedgerService = auditLedgerService;
        this.attachmentStorageInstance = attachmentStorageInstance;
        this.hitlToolJournalStore = hitlToolJournalStore;
        this.conversationDescriptorStore = conversationDescriptorStore;
        this.checkpointStore = checkpointStore;
        this.groupConversationStoreInstance = groupConversationStoreInstance;
        this.sharedArtifactStoreInstance = sharedArtifactStoreInstance;
        this.scheduleStore = scheduleStore;
        this.autoVaultedSecretsInstance = autoVaultedSecretsInstance;
        this.userConversationCache = cacheFactory.getCache(USER_CONVERSATION_CACHE_NAME);
        this.restrictionCache = restrictionCacheTtlSeconds <= 0
                ? null
                : cacheFactory.getCache(RESTRICTION_CACHE_NAME, Duration.ofSeconds(restrictionCacheTtlSeconds));
        if (this.restrictionCache == null) {
            LOGGER.infof("[GDPR] Art. 18 restriction caching is off (%s=%d); every check reads the store.",
                    RESTRICTION_CACHE_TTL_PROPERTY, restrictionCacheTtlSeconds);
        }
    }

    /**
     * Test seam for the shape before connection grants, erasure participants and
     * the auto-vaulted secret cleanup — none is present.
     */
    GdprComplianceService(IUserMemoryStore userMemoryStore,
            IConversationMemoryStore conversationMemoryStore,
            IUserConversationStore userConversationStore,
            IDatabaseLogs databaseLogs,
            IAuditStore auditStore,
            AuditLedgerService auditLedgerService,
            Instance<IAttachmentStore> attachmentStorageInstance,
            IHitlToolJournalStore hitlToolJournalStore,
            IConversationDescriptorStore conversationDescriptorStore,
            IConversationCheckpointStore checkpointStore,
            Instance<GroupConversationStore> groupConversationStoreInstance,
            Instance<ISharedArtifactStore> sharedArtifactStoreInstance,
            IScheduleStore scheduleStore,
            ICacheFactory cacheFactory,
            long restrictionCacheTtlSeconds) {
        this(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore, auditLedgerService,
                attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore, checkpointStore,
                groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore, null, null, List.of(), null, cacheFactory,
                restrictionCacheTtlSeconds);
    }

    /**
     * Test seam: the shipped default (caching off), without a running
     * configuration.
     */
    GdprComplianceService(IUserMemoryStore userMemoryStore,
            IConversationMemoryStore conversationMemoryStore,
            IUserConversationStore userConversationStore,
            IDatabaseLogs databaseLogs,
            IAuditStore auditStore,
            AuditLedgerService auditLedgerService,
            Instance<IAttachmentStore> attachmentStorageInstance,
            IHitlToolJournalStore hitlToolJournalStore,
            IConversationDescriptorStore conversationDescriptorStore,
            IConversationCheckpointStore checkpointStore,
            Instance<GroupConversationStore> groupConversationStoreInstance,
            Instance<ISharedArtifactStore> sharedArtifactStoreInstance,
            IScheduleStore scheduleStore,
            ICacheFactory cacheFactory) {
        this(userMemoryStore, conversationMemoryStore, userConversationStore, databaseLogs, auditStore,
                auditLedgerService, attachmentStorageInstance, hitlToolJournalStore, conversationDescriptorStore,
                checkpointStore, groupConversationStoreInstance, sharedArtifactStoreInstance, scheduleStore,
                cacheFactory, RESTRICTION_CACHE_TTL_DEFAULT_SECONDS);
    }

    /**
     * Name of the short-TTL cache behind {@link #isProcessingRestricted}.
     * <p>
     * Public because its sizing lives in {@code CacheFactory.CACHE_SIZES} under
     * this exact string and {@code CacheFactoryTest} asserts the two still meet: a
     * rename here with the map left alone silently drops the cache back to the
     * 1,000 default, which nothing else would report.
     */
    public static final String RESTRICTION_CACHE_NAME = "gdprProcessingRestrictions";

    /**
     * How long a restriction verdict may be reused without re-reading the store, in
     * seconds. <strong>0 — the default — switches the cache off entirely</strong>,
     * so every check reads the store.
     * <p>
     * The cache is node-local and there is no cross-node invalidation, so a
     * <em>negative</em> verdict cached here is the one thing that can let a
     * restricted user keep being processed: node A applies the Art. 18 restriction
     * and evicts its own entry, while node B goes on answering "not restricted"
     * from cache until the TTL expires — and, for the same reason, keeps answering
     * from cache through a store outage instead of failing closed. Explicit
     * invalidation in {@code restrictProcessing}/{@code unrestrictProcessing}
     * closes that window on the node that served the admin call only.
     * <p>
     * That fail-open window is why the shipped default is 0 rather than a short
     * TTL: a default has to be safe on every topology, and on a multi-replica
     * deployment a cached {@code false} suspends a legal control for the length of
     * the TTL. The cost of the default is one indexed lookup per turn.
     * <p>
     * Setting it above 0 is an <em>explicit single-node or conversation-affinity
     * optimisation</em>: it says "every turn of a conversation, and every admin
     * call, reaches the same node", which is what makes the explicit invalidation
     * sufficient. Do not set it on a cluster without affinity until cluster-wide
     * invalidation exists.
     */
    static final String RESTRICTION_CACHE_TTL_PROPERTY = "eddi.gdpr.restriction-cache-ttl-seconds";

    /**
     * Default for {@link #RESTRICTION_CACHE_TTL_PROPERTY}, as MicroProfile needs a
     * String. Zero: no verdict is cached unless a deployment asks for it.
     * <p>
     * Kept as a pair with {@link #RESTRICTION_CACHE_TTL_DEFAULT_SECONDS} rather
     * than parsed at runtime. A {@code @ConfigProperty} default has to be a
     * compile-time String constant, but the CDI-free constructor below needs the
     * number, and {@code Long.parseLong} on a literal is a parse that can only ever
     * succeed - noise that a reader and a static analyser both have to reason
     * about. {@code GdprComplianceServiceTest#theTwoDefaultConstantsAgree} fails if
     * the two ever drift.
     */
    static final String RESTRICTION_CACHE_TTL_DEFAULT = "0";

    /** The numeric half of {@link #RESTRICTION_CACHE_TTL_DEFAULT}. */
    static final long RESTRICTION_CACHE_TTL_DEFAULT_SECONDS = 0L;

    /**
     * Name of the Caffeine cache {@code RestUserConversationStore} reads managed
     * conversation mappings through. Erasure deletes from the store directly, so
     * without an explicit invalidation the REST API kept serving the deleted
     * mapping — the cache has no TTL, so "indefinitely" is literal.
     */
    static final String USER_CONVERSATION_CACHE_NAME = "userConversations";

    /**
     * Cache key format used by {@code RestUserConversationStore}. Duplicated rather
     * than shared because the erasure cascade must not depend on a REST resource;
     * the two are pinned together by
     * {@code GdprComplianceServiceTest.deleteUserData_invalidatesCachedConversationMappings},
     * which drives a real {@code CacheFactory} and a real
     * {@code RestUserConversationStore} so a divergence in the key format shows up
     * as a stale mapping still being served after erasure.
     */
    private static String userConversationCacheKey(String intent, String userId) {
        return intent + "::" + userId;
    }

    /**
     * Execute a full GDPR erasure cascade for a user.
     * <p>
     * Order of operations:
     * <ol>
     * <li>Record the durable erasure tombstones of the user and their conversations
     * ({@link ErasureGuard})</li>
     * <li>Make this node's audit ledger write the user's pseudonym from here on,
     * then signal the user's in-flight turns and group discussions to stop (see
     * {@link UserErasureParticipant}) — on every other node too in cluster mode —
     * and pass the drain barrier of the async writers on each node</li>
     * <li>Delete all persistent user memories</li>
     * <li>Delete all binary attachments for user conversations and group
     * discussions, and purge the conversations' dead letters</li>
     * <li>Delete all HITL tool execution journal entries for user
     * conversations</li>
     * <li>Delete and verify the async writers' rows of the user's conversations
     * ({@link ErasureGuard#eraseConversationRows})</li>
     * <li>Delete all conversation descriptors</li>
     * <li>Delete all conversation memory checkpoints</li>
     * <li>Delete the vault slots holding the user's {@code scope: "secret"}
     * property values</li>
     * <li>Delete all conversation memory snapshots (kept, and the step reported as
     * failed, while any earlier per-conversation step is incomplete)</li>
     * <li>Delete all managed conversation mappings (and invalidate their
     * cache)</li>
     * <li>Delete all group conversation transcripts</li>
     * <li>Delete all shared artifacts owned by the user</li>
     * <li>Delete all schedules owned by the user</li>
     * <li>Invalidate pending OAuth authorization flows, then delete all OAuth
     * connection grants of the user</li>
     * <li>Re-sweep user memories written while the cascade ran</li>
     * <li>Pseudonymize database log entries</li>
     * <li>Redact the content of the user's audit ledger entries and pseudonymize
     * their user id (content is kept under
     * {@code eddi.audit.erasure-mode=pseudonymize}), then pseudonymize any rows
     * left under the raw id</li>
     * <li>Run every registered {@link IGdprParticipant}, in {@code order()}</li>
     * <li>Require no pending removal of the user's async-written rows to be left,
     * of any writer ({@link ErasureGuard#verifyNoPendingRemovals})</li>
     * </ol>
     * <p>
     * Conversation IDs are resolved once, after the user memories are deleted and
     * before the first per-conversation step, and reused by every per-conversation
     * step. The attachment, journal, descriptor and checkpoint deletions run
     * <em>before</em> the conversation snapshots are deleted because they are found
     * through the conversation IDs that the bulk delete removes.
     *
     * @param userId
     *            the user to erase
     * @return result with per-store deletion/pseudonymization counts
     */
    public GdprDeletionResult deleteUserData(String userId) {
        rejectReservedPrincipal(userId);
        String pseudonym = pseudonymFor(userId);
        LOGGER.infof("[GDPR] Starting erasure cascade for pseudonym '%s'", pseudonym);

        // Every step below is allowed to fail without aborting the cascade — but a
        // failure must be visible in the response, or an admin files an Art. 17
        // request as fulfilled while the data is still there.
        var failedSteps = new ArrayList<String>();

        // 00. Durable tombstones of the user and of each of their conversations,
        // BEFORE anything below deletes or stops: an asynchronous writer whose work was
        // queued before this point — on any node — refuses to write the row, or removes
        // it again, once it sees them (ErasureGuard). Not best effort: a failure here
        // is
        // a failed step, because nothing then stops a late write from recreating data.
        // The conversations tombstoned here, before the drain barrier of step 0; one
        // listed later (3b) has its tombstone written after that barrier.
        List<String> tombstonedConversations = List.of();
        if (erasureGuard != null) {
            List<String> listed = List.of();
            try {
                listed = conversationMemoryStore.getConversationIdsByUserId(userId);
            } catch (Exception e) {
                recordFailure(failedSteps, "erasureTombstone", e, pseudonym);
            }
            try {
                erasureGuard.tombstoneUser(userId, listed);
                // Only once written: a conversation whose tombstone failed counts as late
                // in 3b, which drains again for it.
                tombstonedConversations = listed;
            } catch (Exception e) {
                recordFailure(failedSteps, "erasureTombstone", e, pseudonym);
            }
        }

        // 0a. From here on this node's audit ledger writes the user's pseudonym, not
        // their id. Work cancelled below can still flush audit entries while it
        // unwinds, and entries may already be queued; both would otherwise land after
        // step 7a/7b has pseudonymised the stored rows, carrying the raw id.
        try {
            auditLedgerService.markUserErased(userId);
        } catch (Exception e) {
            recordFailure(failedSteps, "auditRewrite", e, pseudonym);
        }

        // 0c. Record the erasure durably and cluster-wide before anything is erased. A
        // projection rebuilt from the audit ledger later (approval analytics) re-reads
        // entries this cascade does not rewrite — one names its decider while it is
        // filed under another user — and consults this record so that it does not put
        // the erased identity back. Written first so a rebuild running concurrently,
        // or an erasure that fails half-way, is still covered; written again just
        // before the participants (8a) to cover decisions made while the cascade ran.
        Instant erasureStarted = Instant.now();
        recordErasedSubject(userId, erasureStarted, failedSteps, pseudonym);

        // 0. Stop the user's in-flight work on this node BEFORE deleting anything. A
        // turn still running wrote its longTerm properties back to user memory at
        // teardown, and a running group discussion wrote its document on every phase,
        // so the data this cascade removed came back seconds after it reported success.
        // Work on another replica is covered by the stores refusing to recreate a
        // deleted conversation or discussion, and by the memory re-sweep at the end.
        int inFlightWorkStopped = 0;
        for (UserErasureParticipant participant : erasureParticipants) {
            try {
                inFlightWorkStopped += participant.stopInFlightWork(userId);
            } catch (Exception e) {
                recordFailure(failedSteps, participant.erasureStepName(), e, pseudonym);
            }
        }
        // 0-drain. The drain barrier on this node: wait until the async writers
        // finished
        // the work they had queued before the tombstones existed. Work queued later is
        // refused by the tombstones, so once this returns nothing can still write a
        // guarded row of the user here. A writer that does not drain in time fails the
        // step: its queued work could still land after the deletes below.
        // Whether the drain barrier is unconfirmed anywhere (this node or another): a
        // queued write may then still land, and its self-removal can leave a pending
        // removal that names only a conversation. The snapshots are what a re-run
        // finds those conversations by, so they are kept (4c).
        boolean drainUnconfirmed = false;
        if (erasureGuard != null) {
            List<String> undrained = erasureGuard.drainLocal();
            if (!undrained.isEmpty()) {
                drainUnconfirmed = true;
                recordFailure(failedSteps, "asyncWriteDrain",
                        new IllegalStateException("async writer(s) " + undrained + " did not drain in time — retry the erasure"), pseudonym);
            }
        }
        // 0b. Cluster mode: the same stop on every other node, where the user's turns
        // and discussions may be running. The user travels as a hash. A node that does
        // not answer marks the step incomplete (its running work still cannot recreate
        // what is deleted below — the stores refuse to resurrect a deleted
        // conversation — but it can still flush audit entries after the sweep).
        if (clusterRpc != null && clusterRpc.isClustered()) {
            try {
                // One fresh read for both the wait and the verdict (B5): the scatter used to
                // stop at a presence count cached for 3 s and the verdict compared a fresh one,
                // so a node that had just joined or left made the step fail, or wait,
                // spuriously. By id, not by count: a node that joins meanwhile answers too,
                // and must not stand in for one of these that did not.
                Set<String> expectedPeers = clusterRpc.expectedPeerIds();
                // Each node also drains its async writers before it answers (up to
                // eddi.gdpr.drain-timeout), so the wait covers both.
                Duration wait = erasureGuard == null ? clusterStopTimeout : clusterStopTimeout.plus(erasureGuard.drainTimeout());
                var replies = clusterRpc.callAllAwaiting(IClusterRpc.GDPR_STOP, clusterStopRequest(userId), wait, expectedPeers);
                List<String> unconfirmed = expectedPeers.stream().filter(node -> !replies.containsKey(node)).sorted().toList();
                if (!unconfirmed.isEmpty()) {
                    // A node that did not answer may still be running the user's work and
                    // flush it (audit entries, memory) after the sweeps below. The cascade
                    // goes on, but must not report a clean erasure.
                    drainUnconfirmed |= erasureGuard != null;
                    recordFailure(failedSteps, "clusterStop", new IllegalStateException(unconfirmed.size() + " of " + expectedPeers.size()
                            + " node(s) did not confirm the stop (" + String.join(", ", unconfirmed) + ") — retry the erasure"), pseudonym);
                }
                for (var reply : replies.entrySet()) {
                    if (reply.getValue().get("stopped") instanceof Number stopped) {
                        inFlightWorkStopped += stopped.intValue();
                    }
                    if (reply.getValue().get("error") != null) {
                        // A node could not stop all of the user's work: the cascade still runs,
                        // but reports the step incomplete rather than a clean erasure.
                        drainUnconfirmed |= erasureGuard != null && !Boolean.TRUE.equals(reply.getValue().get("drained"));
                        recordFailure(failedSteps, "clusterStop",
                                new IllegalStateException("node " + reply.getKey() + ": " + reply.getValue().get("error")), pseudonym);
                    } else if (erasureGuard != null && !Boolean.TRUE.equals(reply.getValue().get("drained"))) {
                        // A node that stopped the work but did not confirm the drain barrier
                        // (an older release, mid rolling upgrade) may still write a queued
                        // guarded row after the deletes below.
                        drainUnconfirmed = true;
                        recordFailure(failedSteps, "clusterStop", new IllegalStateException(
                                "node " + reply.getKey() + " did not confirm that its async writers drained — retry the erasure"), pseudonym);
                    }
                    // A clean reply from a node of an older release that lacks one of this
                    // node's stop steps (the log buffer rewrite, say): it still holds or may
                    // still persist the user's raw id there, so the stop is not complete.
                    List<String> missingSteps = stopStepsMissingFrom(reply.getValue(), erasureParticipants);
                    if (!missingSteps.isEmpty()) {
                        recordFailure(failedSteps, "clusterStop", new IllegalStateException("node " + reply.getKey()
                                + " did not confirm the stop step(s) " + missingSteps
                                + " (a node of an older release, mid rolling upgrade) — re-run the erasure once every node is upgraded"),
                                pseudonym);
                    }
                }
                LOGGER.infof("[GDPR] Cluster stop answered by node(s) %s [%s]", replies.keySet(), pseudonym);
            } catch (RuntimeException e) {
                drainUnconfirmed |= erasureGuard != null;
                recordFailure(failedSteps, "clusterStop", e, pseudonym);
            }
        }
        if (inFlightWorkStopped > 0) {
            LOGGER.infof("[GDPR] Signalled %d in-flight turns/discussions to stop [%s]", inFlightWorkStopped, pseudonym);
        }

        // 1. Delete user memories
        long memoriesDeleted = 0;
        try {
            long countedMemories = userMemoryStore.countEntries(userId);
            userMemoryStore.deleteAllForUser(userId);
            // Assigned only once the delete returned: assigning before it made the
            // response claim N memories deleted when the delete had thrown and zero
            // were.
            memoriesDeleted = countedMemories;
            LOGGER.infof("[GDPR] Deleted %d user memory entries [%s]",
                    memoriesDeleted, pseudonym);
        } catch (Exception e) {
            recordFailure(failedSteps, "userMemories", e, pseudonym);
        }

        // 1b. Drop any cached Art. 18 restriction verdict. The flag lives in the
        // store the step above has just emptied, so a cached "restricted" verdict is
        // now wrong.
        //
        // Its own try, and its own step name, for the reason step 5b below has one:
        // folded into the try above, an eviction that threw after the delete had
        // succeeded left memoriesDeleted at 0 and named "userMemories" as the failed
        // step — the response reporting an erasure that did happen as one that did
        // not, and sending a DPO to re-run a cascade whose memory half was done.
        try {
            forgetRestriction(userId);
        } catch (Exception e) {
            recordFailure(failedSteps, "restrictionCache", e, pseudonym);
        }

        // 2. Delete attachments for all user conversations
        long attachmentsDeleted = 0;

        // Resolve conversation IDs once — needed by steps 2 to 4b-bis.
        // Must happen BEFORE the bulk snapshot delete (step 4c) which removes
        // the documents that getConversationIdsByUserId queries.
        List<String> conversationIds = List.of();
        boolean conversationLookupFailed = false;
        try {
            conversationIds = conversationMemoryStore.getConversationIdsByUserId(userId);
        } catch (Exception e) {
            conversationLookupFailed = true;
            recordFailure(failedSteps, "conversationIdLookup", e, pseudonym);
        }

        // 1c. The user's group discussions and the member conversations they created
        // own attachment blobs too: a discussion's shared files are stored under the
        // group conversation's id, not under any conversation
        // getConversationIdsByUserId
        // returns. Resolved now, while the documents that name them still exist (step
        // 5c deletes them), and erased with the conversations' own blobs in step 2.
        Set<String> blobOwnerIds = new LinkedHashSet<>(conversationIds);
        // The ids only the group documents record. If listing them fails, or a blob
        // delete under one of them fails, step 5c keeps the documents (as 4c keeps
        // the snapshots on an incomplete vault sweep): deleting the one record of an
        // owner id would leave the retry this result asks for unable to reach the
        // blobs.
        Set<String> groupBlobOwnerIds = new LinkedHashSet<>();
        boolean groupBlobCleanupIncomplete = false;
        try {
            for (GroupConversation gc : groupConversationsOf(userId, Integer.MAX_VALUE).owned()) {
                groupBlobOwnerIds.add(gc.getId());
                if (gc.getMemberConversationIds() != null) {
                    groupBlobOwnerIds.addAll(gc.getMemberConversationIds().values());
                }
            }
            blobOwnerIds.addAll(groupBlobOwnerIds);
        } catch (Exception e) {
            groupBlobCleanupIncomplete = true;
            recordFailure(failedSteps, "groupConversationAttachments", e, pseudonym);
        }

        // The per-conversation loops below wrap EACH conversation in its own try.
        // With the try outside the loop, the first conversation whose attachment
        // (or journal, or descriptor, or checkpoint) delete threw ended the sweep:
        // every remaining conversation kept the PII the cascade exists to remove,
        // and the response still looked plausible. The export path in this class
        // already isolates per conversation for exactly this reason.
        // A conversation whose blobs could not be removed keeps its snapshot (4c):
        // the snapshot is what lists it under the user, so deleting it would leave a
        // retry with no id to find the orphaned blobs by — and a clean report.
        boolean attachmentCleanupIncomplete = false;
        // The same for every other per-conversation record the sweeps below reach by
        // conversation id — dead letters, journal, descriptors, checkpoints: one that
        // failed to delete keeps the snapshots (4c), or a retry finds no id to reach
        // it by and reports a clean erasure.
        boolean dependentCleanupIncomplete = false;
        try {
            if (attachmentStorageInstance.isResolvable()) {
                var attachmentStorage = attachmentStorageInstance.get();
                for (String convId : blobOwnerIds) {
                    try {
                        attachmentsDeleted += attachmentStorage.deleteByConversation(convId);
                    } catch (Exception e) {
                        if (groupBlobOwnerIds.contains(convId)) {
                            groupBlobCleanupIncomplete = true;
                        } else {
                            attachmentCleanupIncomplete = true;
                        }
                        recordFailure(failedSteps, "attachments", e, pseudonym);
                    }
                }
                if (attachmentsDeleted > 0) {
                    LOGGER.infof("[GDPR] Deleted %d attachments across %d conversations [%s]",
                            attachmentsDeleted, blobOwnerIds.size(), pseudonym);
                }
            }
        } catch (Exception e) {
            if (!groupBlobOwnerIds.isEmpty()) {
                groupBlobCleanupIncomplete = true;
            }
            attachmentCleanupIncomplete = true;
            recordFailure(failedSteps, "attachments", e, pseudonym);
        }

        // 2b. Remove the dead letters of the user's conversations: a dead letter
        // carries the failed turn's input (in cluster mode on the shared stream every
        // node reads).
        if (conversationCoordinator != null) {
            int deadLettersPurged = 0;
            for (String convId : conversationIds) {
                try {
                    deadLettersPurged += conversationCoordinator.purgeDeadLetters(convId);
                } catch (Exception e) {
                    dependentCleanupIncomplete = true;
                    recordFailure(failedSteps, "deadLetters", e, pseudonym);
                }
            }
            if (deadLettersPurged > 0) {
                LOGGER.infof("[GDPR] Purged %d dead letter(s) [%s]", deadLettersPurged, pseudonym);
            }
        }

        // 3. Delete HITL tool execution journal entries for user conversations.
        // Must run BEFORE the conversations themselves are deleted (step 4c), since
        // the journal entries reference conversation ids.
        long journalEntriesDeleted = 0;
        for (String convId : conversationIds) {
            try {
                journalEntriesDeleted += hitlToolJournalStore.deleteByConversationId(convId);
            } catch (Exception e) {
                dependentCleanupIncomplete = true;
                recordFailure(failedSteps, "hitlToolJournal", e, pseudonym);
            }
        }
        if (journalEntriesDeleted > 0) {
            LOGGER.infof("[GDPR] Deleted %d HITL tool journal entries [%s]",
                    journalEntriesDeleted, pseudonym);
        }

        // 3b. The async writers' rows of the user's conversations (ErasureGuard), for
        // a row that carries the conversation but no reference to the user — the
        // writers' participants (step 8) find only the rows that name the user. Runs
        // after the drain barrier of step 0 and, like the journal above, before the
        // snapshots are deleted: they are how a re-run finds these conversations
        // again, so a failure keeps them.
        if (erasureGuard != null && !conversationIds.isEmpty()) {
            try {
                // The ids were listed again after step 00: a conversation created in
                // between has no tombstone yet, and one is written before its rows go.
                erasureGuard.tombstoneConversations(conversationIds);
                // Its tombstone postdates the drain of step 0, so a write admitted before it
                // — a row that names only that conversation, which no user tombstone
                // refuses — may still be queued. Drain again, everywhere, before its rows
                // are counted; only when there is such a conversation.
                Set<String> lateConversations = new LinkedHashSet<>(conversationIds);
                lateConversations.removeAll(tombstonedConversations);
                if (!lateConversations.isEmpty()) {
                    List<String> undrained = erasureGuard.drainEverywhere(lateConversations.size());
                    if (!undrained.isEmpty()) {
                        dependentCleanupIncomplete = true;
                        recordFailure(failedSteps, "asyncWriteConversations", new IllegalStateException(lateConversations.size()
                                + " conversation(s) started during the erasure could not be drained: " + String.join("; ", undrained)),
                                pseudonym);
                    }
                }
                Map<String, String> notErased = erasureGuard.eraseConversationRows(conversationIds);
                if (!notErased.isEmpty()) {
                    dependentCleanupIncomplete = true;
                    recordFailure(failedSteps, "asyncWriteConversations", new IllegalStateException(
                            notErased.size() + " conversation(s) still hold asynchronously written rows: " + notErased.values().iterator().next()),
                            pseudonym);
                }
            } catch (Exception e) {
                dependentCleanupIncomplete = true;
                recordFailure(failedSteps, "asyncWriteConversations", e, pseudonym);
            }
        }

        // 4a. Delete conversation descriptors (must run BEFORE or alongside
        // the snapshot delete so the ids are still available)
        long descriptorsDeleted = 0;
        for (String convId : conversationIds) {
            try {
                conversationDescriptorStore.deleteAllDescriptor(convId);
                descriptorsDeleted++;
            } catch (Exception e) {
                dependentCleanupIncomplete = true;
                recordFailure(failedSteps, "conversationDescriptors", e, pseudonym);
            }
        }
        if (descriptorsDeleted > 0) {
            LOGGER.infof("[GDPR] Deleted %d conversation descriptors [%s]",
                    descriptorsDeleted, pseudonym);
        }

        // 4b. Delete conversation memory checkpoints.
        // A MemoryCheckpoint carries a copy of the conversation properties — the
        // same PII the conversation holds — so an erasure that stopped at the
        // snapshots left a full copy of it behind.
        long checkpointsDeleted = 0;
        for (String convId : conversationIds) {
            try {
                checkpointsDeleted += checkpointStore.deleteByConversationId(convId);
            } catch (Exception e) {
                dependentCleanupIncomplete = true;
                recordFailure(failedSteps, "conversationCheckpoints", e, pseudonym);
            }
        }
        if (checkpointsDeleted > 0) {
            LOGGER.infof("[GDPR] Deleted %d conversation checkpoints [%s]",
                    checkpointsDeleted, pseudonym);
        }

        // 4b-0. Delete the stored allowances of the user's conversations' delegations,
        // and settle those of delegations to them (from their steps, so before the
        // snapshots go). They hold conversation ids and amounts.
        if (delegationLedger != null && delegationLedger.isResolvable()) {
            for (String convId : conversationIds) {
                try {
                    delegationLedger.get().conversationDeleted(convId);
                } catch (Exception e) {
                    dependentCleanupIncomplete = true;
                    recordFailure(failedSteps, "delegationAllowances", e, pseudonym);
                }
            }
        }

        // 4b-bis. Delete the vault slots holding the user's scope:"secret" property
        // values. Each auto-vaulted write owns its own slot, named after a hash of
        // the user (AutoVaultedSecrets), so the default tenant is swept for them —
        // together with any other tenant the user's conversations point into, which
        // is why this runs BEFORE the snapshots that name those tenants are gone.
        // Every property version counts — the undo history can point into a tenant
        // the current properties no longer name.
        long autoVaultedSecretsDeleted = 0;
        boolean vaultCleanupIncomplete = false;
        if (autoVaultedSecretsInstance != null && autoVaultedSecretsInstance.isResolvable()) {
            Set<String> tenants = new LinkedHashSet<>();
            for (String convId : conversationIds) {
                try {
                    var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(convId);
                    if (snapshot != null) {
                        ConversationMemory.everyPropertyVersion(ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot)).stream()
                                .map(AutoVaultedSecrets::tenantOf)
                                .filter(Objects::nonNull)
                                .forEach(tenants::add);
                    }
                } catch (Exception e) {
                    vaultCleanupIncomplete = true;
                    recordFailure(failedSteps, "autoVaultedSecrets", e, pseudonym);
                }
            }
            try {
                autoVaultedSecretsDeleted = autoVaultedSecretsInstance.get().deleteForUser(userId, tenants);
                if (autoVaultedSecretsDeleted > 0) {
                    LOGGER.infof("[GDPR] Deleted %d auto-vaulted secrets [%s]", autoVaultedSecretsDeleted, pseudonym);
                }
            } catch (Exception e) {
                vaultCleanupIncomplete = true;
                recordFailure(failedSteps, "autoVaultedSecrets", e, pseudonym);
            }
        }

        // 4c. Delete conversation memory snapshots — unless the vault step above is
        // incomplete. A snapshot is the only record of a custom tenant its secrets
        // live in; deleting it now would leave a retry of this erasure unable to
        // find them, while keeping it lets the retry finish the job. The result
        // reports the step as failed either way. The same holds for attachments: the
        // snapshot is the record that names a conversation whose blobs are still there.
        long conversationsDeleted = 0;
        if (vaultCleanupIncomplete) {
            recordFailure(failedSteps, "conversations",
                    new IllegalStateException("kept until their vault secrets are erased — retry the erasure"), pseudonym);
        } else if (attachmentCleanupIncomplete) {
            recordFailure(failedSteps, "conversations",
                    new IllegalStateException("kept until their attachments are erased — retry the erasure"), pseudonym);
        } else if (dependentCleanupIncomplete) {
            recordFailure(failedSteps, "conversations",
                    new IllegalStateException("kept until their dependent records are erased — retry the erasure"), pseudonym);
        } else if (drainUnconfirmed) {
            // A write still queued somewhere may land after this cascade, and a failed
            // self-removal of a row that names only the conversation is a pending removal
            // the user's last check does not count. A re-run finds it through these
            // conversations, so keep them until a drain is confirmed everywhere.
            recordFailure(failedSteps, "conversations",
                    new IllegalStateException("kept until every node confirmed its async writers drained — retry the erasure"), pseudonym);
        } else if (conversationLookupFailed) {
            // The ids that the journal, descriptor, checkpoint and attachment sweeps above
            // work
            // from could not be read, so those sweeps did nothing. The snapshots are the
            // only
            // record a retry can find them through: keep them.
            recordFailure(failedSteps, "conversations",
                    new IllegalStateException("kept because the conversation ids could not be listed — retry the erasure"), pseudonym);
        } else {
            try {
                conversationsDeleted = conversationMemoryStore
                        .deleteConversationsByUserId(userId);
                LOGGER.infof("[GDPR] Deleted %d conversations [%s]",
                        conversationsDeleted, pseudonym);
            } catch (Exception e) {
                recordFailure(failedSteps, "conversations", e, pseudonym);
            }
        }

        // 5. Delete managed conversation mappings.
        // The intents are read FIRST: the cache is keyed by intent+userId, and once
        // the rows are gone there is no way left to work out which keys to evict.
        // If the intents cannot be read, the rows are kept: deleting them would lose
        // the only record of which cache keys still serve the erased mappings, and a
        // retry would then find nothing to evict and report success.
        long mappingsDeleted = 0;
        List<String> mappedIntents = List.of();
        boolean mappedIntentsKnown = false;
        try {
            mappedIntents = userConversationStore.getAllForUser(userId).stream()
                    .map(UserConversation::getIntent)
                    .filter(Objects::nonNull)
                    .toList();
            mappedIntentsKnown = true;
        } catch (Exception e) {
            recordFailure(failedSteps, "conversationMappingIntents", e, pseudonym);
        }

        if (mappedIntentsKnown) {
            try {
                mappingsDeleted = userConversationStore.deleteAllForUser(userId);
                LOGGER.infof("[GDPR] Deleted %d conversation mappings [%s]",
                        mappingsDeleted, pseudonym);
            } catch (Exception e) {
                recordFailure(failedSteps, "conversationMappings", e, pseudonym);
            }
        } else {
            recordFailure(failedSteps, "conversationMappings",
                    new IllegalStateException("kept until their cache keys can be read — retry the erasure"), pseudonym);
        }

        // 5b. Evict the mappings from the read-through cache.
        // Deleting straight from the store bypassed it entirely, and the cache has
        // no TTL — so readUserConversation kept serving erased data for as long as
        // the process lived.
        try {
            for (String intent : mappedIntents) {
                userConversationCache.remove(userConversationCacheKey(intent, userId));
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "conversationMappingCache", e, pseudonym);
        }

        // 5c. Delete group conversation transcripts. A GroupConversation stores the
        // user's id next to the verbatim discussion transcript — unless step 1c/2
        // left group blobs behind: the documents are the only record of the ids those
        // blobs are stored under, so they stay until a retry has erased the blobs.
        long groupConversationsDeleted = 0;
        if (groupBlobCleanupIncomplete) {
            recordFailure(failedSteps, "groupConversations",
                    new IllegalStateException("kept until their attachments are erased — retry the erasure"), pseudonym);
        } else {
            try {
                if (groupConversationStoreInstance.isResolvable()) {
                    groupConversationsDeleted = groupConversationStoreInstance.get().deleteAllForUser(userId);
                    if (groupConversationsDeleted > 0) {
                        LOGGER.infof("[GDPR] Deleted %d group conversations [%s]",
                                groupConversationsDeleted, pseudonym);
                    }
                }
            } catch (Exception e) {
                recordFailure(failedSteps, "groupConversations", e, pseudonym);
            }
        }

        // 5c2. Delete shared artifacts (I17). Artifacts carry ownerUserId (the
        // owning discussion's user) precisely so this sweep works even when the
        // parent discussion document is already gone.
        long sharedArtifactsDeleted = 0;
        try {
            if (sharedArtifactStoreInstance.isResolvable()) {
                sharedArtifactsDeleted = sharedArtifactStoreInstance.get().deleteAllForUser(userId);
                if (sharedArtifactsDeleted > 0) {
                    LOGGER.infof("[GDPR] Deleted %d shared artifacts [%s]",
                            sharedArtifactsDeleted, pseudonym);
                }
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "sharedArtifacts", e, pseudonym);
        }

        // 5c3. Delete evidence sheets created by the user's discussions. A sheet is
        // owned by a group, not by the discussion, so only this sweep reaches it.
        long evidenceSheetsDeleted = 0;
        try {
            if (evidenceSheetStoreInstance != null && evidenceSheetStoreInstance.isResolvable()) {
                evidenceSheetsDeleted = evidenceSheetStoreInstance.get().deleteAllForUser(userId);
                if (evidenceSheetsDeleted > 0) {
                    LOGGER.infof("[GDPR] Deleted %d evidence sheets [%s]", evidenceSheetsDeleted, pseudonym);
                }
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "evidenceSheets", e, pseudonym);
        }

        // 5d. Delete schedules owned by the user. Left behind, they keep firing new
        // conversations under the erased identity — recreating the data forever.
        long schedulesDeleted = 0;
        try {
            schedulesDeleted = scheduleStore.deleteSchedulesByUserId(userId);
            if (schedulesDeleted > 0) {
                LOGGER.infof("[GDPR] Deleted %d schedules [%s]", schedulesDeleted, pseudonym);
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "schedules", e, pseudonym);
        }

        // 5e0. Invalidate the user's pending OAuth authorization flows FIRST. A state
        // carries the principal the grant will be bound to, so a callback completing
        // after this cascade would mint a fresh grant — a new live refresh token —
        // for the erased identity.
        try {
            var stateStore = oauthStateStoreInstance != null && oauthStateStoreInstance.isResolvable() ? oauthStateStoreInstance.get() : null;
            if (stateStore != null) {
                stateStore.deleteByPrincipal(userId);
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "oauthStates", e, pseudonym);
        }

        // 5e. Delete OAuth connection grants. Each holds a live refresh token for the
        // user's account at a third party; left behind, it stayed a working credential
        // for an erased identity. Every tenant: a principal is not tenant-scoped here,
        // any more than the conversations above are.
        long connectionGrantsDeleted = 0;
        try {
            var grantStore = connectionGrantStore();
            if (grantStore != null) {
                connectionGrantsDeleted = grantStore.deleteAllByPrincipal(userId);
                if (connectionGrantsDeleted > 0) {
                    LOGGER.infof("[GDPR] Deleted %d connection grants [%s]", connectionGrantsDeleted, pseudonym);
                }
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "connectionGrants", e, pseudonym);
        }

        // 5f. Re-sweep user memories. Step 0 only signals: a turn already inside a
        // tool call (UserMemoryTool writes during the turn) or a turn on another
        // replica can still land a write between step 1 and here. Idempotent and
        // cheap, so it always runs; its count is not added to memoriesDeleted, which
        // reports what the user had when the erasure started.
        try {
            userMemoryStore.deleteAllForUser(userId);
            if (erasureGuard != null) {
                // An owed memory that could not be withdrawn is a memory still to remove.
                // No row count: a turn may write between the delete and the count.
                erasureGuard.verifyUserErased(OwedMemoryWriter.NAME, userId, () -> 0);
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "userMemoriesResweep", e, pseudonym);
        }

        // 6. Pseudonymize database logs (not deleted — operational data)
        long logsPseudonymized = 0;
        try {
            logsPseudonymized = databaseLogs.pseudonymizeByUserId(userId, pseudonym);
            LOGGER.infof("[GDPR] Pseudonymized %d log entries [%s]",
                    logsPseudonymized, pseudonym);
        } catch (Exception e) {
            recordFailure(failedSteps, "databaseLogs", e, pseudonym);
        }

        // 7a. Redact the audit ledger. The rows are retained (EU AI Act
        // record-keeping),
        // but not with this user's prompts, responses and tool calls in them: the
        // ledger flushes its write queue first — entries still queued used to land
        // after this step and be missed — then replaces each row's content with a
        // redaction marker and re-signs the rows that verified. Skipped under
        // eddi.audit.erasure-mode=pseudonymize.
        long auditPseudonymized = 0;
        long auditRedacted = 0;
        try {
            AuditLedgerService.ErasureResult redaction = auditLedgerService.eraseUser(userId);
            if (redaction != null) {
                auditRedacted = redaction.redacted();
                auditPseudonymized += redaction.pseudonymized();
                if (!redaction.complete()) {
                    recordFailure(failedSteps, "auditRedaction",
                            new IllegalStateException(redaction.failed() + " audit entries could not be redacted"), pseudonym);
                }
                LOGGER.infof("[GDPR] Redacted %d audit entries (%d re-signed, %d kept unverified) [%s]", auditRedacted, redaction.resealed(),
                        redaction.keptUnverified(), pseudonym);
            }
        } catch (Exception e) {
            recordFailure(failedSteps, "auditRedaction", e, pseudonym);
        }

        // 7b. Pseudonymize what is left in the audit ledger under the raw id — every
        // row in pseudonymize mode, the rows the redaction could not reach otherwise.
        try {
            // Deliberately the unsalted form, not `pseudonym`: the rows this blanket
            // update reaches are the v1-v4 and unsigned ones (the store gives v5 rows the
            // keyed pseudonym of the key that signed them first), and a v3/v4 row signs
            // exactly this token — any other value would stop it verifying. In the
            // default redact mode step 7a has already moved every row it could reach to
            // the keyed pseudonym.
            // The rows hold the id in the store's form (PostgreSQL replaces NUL and
            // unpaired surrogates), and so does what their HMAC covers: the pseudonym is
            // derived from that form, or a matched row would stop verifying.
            UnaryOperator<String> storableText = auditStore.storableText();
            String storedUserId = storableText == null ? userId : storableText.apply(userId);
            long remaining = auditStore.pseudonymizeByUserId(storedUserId, AuditHmac.pseudonymFor(storedUserId));
            auditPseudonymized += remaining;
            LOGGER.infof("[GDPR] Pseudonymized %d audit entries [%s]",
                    auditPseudonymized, pseudonym);
        } catch (Exception e) {
            recordFailure(failedSteps, "auditLedger", e, pseudonym);
        }

        // 8. Self-contained stores that registered themselves — the user directory,
        // workspace notifications, the email ledger. They need no ordering against the
        // steps above, but one among themselves: a participant that finds rows by the
        // person's email address reads it from the user directory, which erases that
        // address and so runs LAST. When any earlier step failed — a participant or a
        // step of the cascade above (clusterStop, auditRedaction, ...) — the LAST ones
        // are kept and reported as failed: erasing the directory entry now would leave
        // the re-run nothing to find those rows by (the same reason step 4c keeps the
        // snapshots until a retry), and would change who owns an address-shaped id
        // between the run and its retry: with the account gone, the retry would read
        // the id as an address the operator named and reach that address's email
        // ledger, suppression entries and email identities, which the first run kept
        // because an account had that id. The same holds while a removal is still
        // outstanding: the erasure is repeated to see whether anything is left, so
        // they are kept then too, and named in `outstanding` rather than as failed.
        // 8a. Record the erasure again, now, before the participants pseudonymise the
        // stored rows: a decision made while the cascade ran is covered by this time,
        // and a projection that inserts such a row either re-checks after this write
        // (and scrubs it) or inserted before it (and the participant's pass reaches
        // it).
        recordErasedSubject(userId, Instant.now(), failedSteps, pseudonym);

        Map<String, Long> additionalDeleted = new LinkedHashMap<>();
        Map<String, Object> participantBases = new LinkedHashMap<>();
        List<String> notices = new ArrayList<>();
        List<String> reviewItems = new ArrayList<>();
        List<String> outstanding = new ArrayList<>();
        boolean finalRecordWritten = false;
        for (IGdprParticipant participant : participants()) {
            if (participant.order() >= IGdprParticipant.LAST && !finalRecordWritten) {
                // 8b and 9, ahead of the participants that erase what a retry resolves the
                // id by (the user directory): a failure is then a failed step that keeps
                // them, so a retry still finds the account and never reads the id as an
                // address the operator named.
                recordErasedSubject(userId, Instant.now(), failedSteps, pseudonym);
                verifyNoPendingRemovals(userId, failedSteps, pseudonym);
                finalRecordWritten = true;
            }
            if (participant.order() >= IGdprParticipant.LAST && !failedSteps.isEmpty()) {
                recordFailure(failedSteps, participant.name(),
                        new IllegalStateException("kept until " + List.copyOf(failedSteps) + " succeed; retry the erasure"), pseudonym);
                continue;
            }
            if (participant.order() >= IGdprParticipant.LAST && !outstanding.isEmpty()) {
                outstanding.add(participant.name() + KEPT_WHILE_OUTSTANDING);
                continue;
            }
            // Read before the erase: the basis may come from a record the erase removes.
            collectAuditBasis(participant, userId, participantBases, pseudonym);
            collectNotices(participant, userId, IGdprParticipant.Operation.ERASURE, notices, pseudonym);
            try {
                IGdprParticipant.Erased erased = participant.eraseReporting(userId);
                long removed = erased.removed();
                additionalDeleted.put(participant.name(), removed);
                erased.outstanding().forEach(item -> outstanding.add(participant.name() + ": " + item));
                if (removed > 0) {
                    LOGGER.infof("[GDPR] %s: %d records [%s]", participant.name(), removed, pseudonym);
                }
            } catch (Exception e) {
                if (e instanceof IGdprParticipant.PartlyErasedException partly) {
                    // Both are true: the step has to be repeated, and this is owed as well.
                    partly.outstanding().forEach(item -> outstanding.add(participant.name() + ": " + item));
                }
                recordFailure(failedSteps, participant.name(), e, pseudonym);
                continue;
            }
            // Its own step: the count above stands whatever happens here, and a list
            // that could not be read is reported as such, never as an empty one.
            try {
                List<String> kept = participant.reviewItems(userId);
                if (kept != null) {
                    reviewItems.addAll(kept);
                }
            } catch (Exception e) {
                recordFailure(failedSteps, participant.name() + REVIEW_ITEMS_STEP, e, pseudonym);
            }
        }
        // 8b. And once more after the participants: they pseudonymise every stored row
        // of the person whatever its time, so a decision stamped after 8a is rewritten
        // here too. Recording the person only up to 8a left such a row out of the
        // record, and a rebuild that re-inserts it would store the raw id the
        // participant had just removed. (A decision stamped by a node whose clock runs
        // ahead of this one by more than the cascade takes is still outside it.)
        // Written once, ahead of the LAST participants when there are any (see the
        // loop above), so that its failure also keeps them.
        if (!finalRecordWritten) {
            recordErasedSubject(userId, Instant.now(), failedSteps, pseudonym);
        }

        // 9. The erasure guarantee's last check: no pending removal of the user is
        // left, whatever writer recorded it — also one of a writer that has no
        // participant, or is no longer deployed (each participant checks only its
        // own writer's).
        if (!finalRecordWritten) {
            verifyNoPendingRemovals(userId, failedSteps, pseudonym);
        }

        // Reported beside the participants' counts; the record has no component of its
        // own.
        if (evidenceSheetStoreInstance != null && evidenceSheetStoreInstance.isResolvable()) {
            additionalDeleted.put("evidenceSheets", evidenceSheetsDeleted);
        }

        var result = new GdprDeletionResult(userId, memoriesDeleted,
                conversationsDeleted, mappingsDeleted, logsPseudonymized,
                auditPseudonymized, attachmentsDeleted, journalEntriesDeleted,
                checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, autoVaultedSecretsDeleted, failedSteps, Instant.now(), additionalDeleted,
                auditRedacted, notices, reviewItems, outstanding);

        if (result.complete()) {
            LOGGER.infof("[GDPR] Erasure cascade complete [%s]: "
                    + "memories=%d, conversations=%d, checkpoints=%d, mappings=%d, "
                    + "groupConversations=%d, sharedArtifacts=%d, schedules=%d, connectionGrants=%d, logs=%d, audit=%d",
                    pseudonym, memoriesDeleted, conversationsDeleted, checkpointsDeleted,
                    mappingsDeleted, groupConversationsDeleted, sharedArtifactsDeleted, schedulesDeleted,
                    connectionGrantsDeleted, logsPseudonymized, auditPseudonymized);
        } else {
            LOGGER.errorf("[GDPR] Erasure cascade INCOMPLETE [%s] — failed steps: %s, outstanding: %s. "
                    + "memories=%d, conversations=%d, checkpoints=%d, mappings=%d, "
                    + "groupConversations=%d, sharedArtifacts=%d, schedules=%d, connectionGrants=%d, logs=%d, audit=%d",
                    pseudonym, result.failedSteps(), result.outstanding(), memoriesDeleted, conversationsDeleted, checkpointsDeleted,
                    mappingsDeleted, groupConversationsDeleted, sharedArtifactsDeleted, schedulesDeleted,
                    connectionGrantsDeleted, logsPseudonymized, auditPseudonymized);
        }

        // Write compliance event to immutable audit ledger
        var auditDetails = new LinkedHashMap<String, Object>();
        auditDetails.put("memoriesDeleted", memoriesDeleted);
        auditDetails.put("attachmentsDeleted", attachmentsDeleted);
        auditDetails.put("journalEntriesDeleted", journalEntriesDeleted);
        auditDetails.put("checkpointsDeleted", checkpointsDeleted);
        auditDetails.put("conversationsDeleted", conversationsDeleted);
        auditDetails.put("mappingsDeleted", mappingsDeleted);
        auditDetails.put("groupConversationsDeleted", groupConversationsDeleted);
        auditDetails.put("sharedArtifactsDeleted", sharedArtifactsDeleted);
        auditDetails.put("evidenceSheetsDeleted", evidenceSheetsDeleted);
        auditDetails.put("schedulesDeleted", schedulesDeleted);
        auditDetails.put("connectionGrantsDeleted", connectionGrantsDeleted);
        auditDetails.put("autoVaultedSecretsDeleted", autoVaultedSecretsDeleted);
        auditDetails.put("inFlightWorkStopped", inFlightWorkStopped);
        auditDetails.put("logsPseudonymized", logsPseudonymized);
        auditDetails.put("auditPseudonymized", auditPseudonymized);
        auditDetails.put("auditRedacted", auditRedacted);
        additionalDeleted.forEach((participant, removed) -> auditDetails.put(countKey(participant), removed));
        auditDetails.putAll(participantBases);
        if (!notices.isEmpty()) {
            auditDetails.put("notices", List.copyOf(notices));
        }
        if (!reviewItems.isEmpty()) {
            // The number only: an item names a document, whose name can name the person,
            // and a ledger entry cannot be corrected later.
            auditDetails.put("reviewItemsCount", reviewItems.size());
        }
        if (!outstanding.isEmpty()) {
            auditDetails.put("outstandingCount", outstanding.size());
        }
        auditDetails.put("complete", result.complete());
        auditDetails.put("failedSteps", result.failedSteps());
        // The record ErasedSubjects falls back on for an erasure it holds no row of.
        submitComplianceAuditEntry(AuditLedgerService.GDPR_ERASURE_EVENT, pseudonym, auditDetails);

        return result;
    }

    /**
     * Follows the name of a participant kept because removals are still
     * outstanding.
     */
    static final String KEPT_WHILE_OUTSTANDING = ": kept on purpose until the removals listed here are made, because a repeated "
            + "erasure decides by it which mail data belongs to this account. Repeat the erasure once they are made; that removes it.";

    /** Appended to a participant's name when its review items cannot be read. */
    static final String REVIEW_ITEMS_STEP = "ReviewItems";

    /**
     * The compliance entry's key of a participant's count: {@code <name>Deleted},
     * or the name itself when it already says what happened to the records
     * ({@code teamDocumentsRetained} is not a deletion).
     */
    static String countKey(String participant) {
        return participant.endsWith("Deleted") || participant.endsWith("Retained") ? participant : participant + "Deleted";
    }

    /**
     * Adds {@code participant}'s {@link IGdprParticipant#auditBasis} under
     * {@code <name>Basis} when it has one. Optional detail of the compliance entry:
     * a failure is logged and leaves it out, it never fails the step.
     */
    private static void collectAuditBasis(IGdprParticipant participant, String userId, Map<String, Object> bases, String pseudonym) {
        try {
            Map<String, Object> basis = participant.auditBasis(userId);
            if (basis != null && !basis.isEmpty()) {
                bases.put(participant.name() + "Basis", basis);
            }
        } catch (Exception e) {
            LOGGER.warnf("[GDPR] Could not record the basis of %s [%s]: %s", participant.name(), pseudonym, e.getMessage());
        }
    }

    /**
     * The ids the current configuration of group {@code groupId} lists as
     * {@code HUMAN} members, which the export masks in that group's transcripts.
     * The configuration may only add masks: it describes the group as it is now,
     * not as it was during the discussion, so its AGENT entries are not read at all
     * — an agent is recognised only from what the stored discussion recorded
     * ({@link ThirdPartyIdentifiers}). Empty when there is no group store, no such
     * group any more, or it cannot be read; the export never fails for it.
     */
    Set<String> configuredHumanMembers(String groupId) {
        if (groupId == null || agentGroupStore == null || !agentGroupStore.isResolvable()) {
            return Set.of();
        }
        try {
            IAgentGroupStore store = agentGroupStore.get();
            IResourceStore.IResourceId current = store.getCurrentResourceId(groupId);
            AgentGroupConfiguration config = current == null ? null : store.read(groupId, current.getVersion());
            if (config == null || config.getMembers() == null) {
                return Set.of();
            }
            Set<String> humans = new HashSet<>();
            for (GroupMember member : config.getMembers()) {
                if (member != null && member.agentId() != null && member.memberType() == MemberType.HUMAN) {
                    humans.add(member.agentId());
                }
            }
            return humans;
        } catch (Exception e) {
            LOGGER.debugf("[GDPR] Group configuration %s not readable for the export: %s", LogSanitizer.sanitize(groupId), e.getMessage());
            return Set.of();
        }
    }

    /**
     * Adds {@code participant}'s {@link IGdprParticipant#notices} to
     * {@code notices}, each prefixed with the participant's name. A failure is
     * logged and adds nothing.
     */
    private static void collectNotices(IGdprParticipant participant, String userId, IGdprParticipant.Operation operation, List<String> notices,
                                       String pseudonym) {
        try {
            List<String> found = participant.notices(userId, operation);
            if (found != null) {
                for (String notice : found) {
                    notices.add(participant.name() + ": " + notice);
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("[GDPR] Could not read the notices of %s [%s]: %s", participant.name(), pseudonym, e.getMessage());
        }
    }

    /** Writes the erased-subject record; a failure marks the erasure incomplete. */
    private void verifyNoPendingRemovals(String userId, List<String> failedSteps, String pseudonym) {
        if (erasureGuard == null) {
            return;
        }
        try {
            erasureGuard.verifyNoPendingRemovals(userId);
        } catch (Exception e) {
            recordFailure(failedSteps, "asyncWritePending", e, pseudonym);
        }
    }

    private void recordErasedSubject(String userId, Instant at, List<String> failedSteps, String pseudonym) {
        if (erasedSubjects == null) {
            return;
        }
        try {
            erasedSubjects.record(userId, at);
        } catch (Exception e) {
            if (!failedSteps.contains("erasedSubjectRecord")) {
                recordFailure(failedSteps, "erasedSubjectRecord", e, pseudonym);
            }
        }
    }

    private List<IGdprParticipant> participants() {
        if (participantInstances == null) {
            return List.of();
        }
        List<IGdprParticipant> found = new ArrayList<>();
        participantInstances.forEach(found::add);
        found.sort(Comparator.comparingInt(IGdprParticipant::order));
        return found;
    }

    /**
     * Whether a row is the restriction as {@link #restrictProcessing} writes it:
     * the key, the value {@code true}, and no source agent. Every agent-originated
     * write stamps a source agent, and rows forged through REST or MCP before the
     * reserved-key guard existed could carry the {@code gdpr} category but not an
     * empty source agent (MCP requires one; a REST forgery would have to guess this
     * shape exactly, and new ones are now refused at the store).
     */
    static boolean isAdminRestrictionRow(UserMemoryEntry row) {
        return RESTRICTION_KEY.equals(row.key()) && row.sourceAgentId() == null && "true".equals(String.valueOf(row.value()));
    }

    /**
     * Principals that are not people. {@code __service__} owns every tenant's
     * service-bound connection grants: "erasing" it would delete them all and
     * disconnect every agent that uses a service connection, and exporting it would
     * hand out the list of them. {@code gdpr-erased} is what a node that hears of
     * an erasure only by hash writes into the in-memory log store: erasing it would
     * rewrite every entry of every user erased that way under one new pseudonym.
     * Refused as a caller error.
     * <p>
     * {@code mailbox:<address>} owns a dedicated mailbox's grant on a
     * {@code MAILBOX} connection. A dedicated mailbox is not a person, and erasing
     * it would silently unlink the mailbox and stop its email integration; an
     * administrator unlinks it deliberately with {@code POST
     * /connections/{name}/mailbox-grants/unlink} instead.
     */
    public static boolean isReservedPrincipal(String userId) {
        return ConnectionResolver.SERVICE_PRINCIPAL.equals(userId) || BoundedLogStore.REMOTE_ERASURE_MARKER.equals(userId)
                || (userId != null && userId.regionMatches(true, 0, MailboxGrants.PRINCIPAL_PREFIX, 0, MailboxGrants.PRINCIPAL_PREFIX.length()));
    }

    private static void rejectReservedPrincipal(String userId) {
        if (isReservedPrincipal(userId)) {
            throw new IllegalArgumentException("'" + userId + "' is a reserved system principal, not a user; it cannot be erased or exported");
        }
    }

    /** The grant store, or null where this deployment has none. */
    private IConnectionGrantStore connectionGrantStore() {
        return connectionGrantStoreInstance != null && connectionGrantStoreInstance.isResolvable() ? connectionGrantStoreInstance.get() : null;
    }

    /**
     * Log a failed cascade step and record its name for the result.
     * <p>
     * Recorded once per step even when a per-conversation loop fails repeatedly —
     * the caller needs to know <em>which</em> category is incomplete, not how many
     * conversations were affected.
     * <p>
     * The <em>stack trace</em> is logged once per step too, for the same reason.
     * These calls sit inside per-conversation loops, so a user with 5,000
     * conversations during a store outage produced 20,000 ERROR stack traces for
     * one erasure request and buried the single line that matters. Repeats are
     * still reported — at WARN, with the cause's message — so nothing goes
     * unrecorded; only the identical trace is not repeated.
     *
     * @return whether this call logged the full stack trace (true on the first
     *         failure of a step) — so a test can assert the dedup without scraping
     *         the log
     */
    static boolean recordFailure(List<String> failedSteps, String step, Exception e, String pseudonym) {
        if (failedSteps.contains(step)) {
            LOGGER.warnf("[GDPR] Failed step '%s' again [%s]: %s", step, pseudonym, e.getMessage());
            return false;
        }
        LOGGER.errorf(e, "[GDPR] Failed step '%s' [%s]", step, pseudonym);
        failedSteps.add(step);
        return true;
    }

    /**
     * The conversation's descriptor for export — the live one, else the archived
     * copy a soft delete leaves (it still holds the title) — or null when neither
     * can be read. A missing descriptor only drops the title from the entry; the
     * conversation itself is still exported.
     */
    private ConversationDescriptor exportableDescriptor(String conversationId) {
        if (conversationDescriptorStore == null) {
            return null;
        }
        try {
            // Live first, then the history collection a soft delete archives into.
            return conversationDescriptorStore.readDescriptorWithHistory(conversationId, 0);
        } catch (Exception e) {
            LOGGER.debugf("[GDPR] No descriptor for conversation %s; exported without a title", conversationId);
            return null;
        }
    }

    /**
     * Export all user data (GDPR Art. 15/20).
     *
     * @param userId
     *            the user whose data to export
     * @return a JSON-serializable bundle of all user data
     */
    public UserDataExport exportUserData(String userId) {
        rejectReservedPrincipal(userId);
        String pseudonym = pseudonymFor(userId);
        LOGGER.infof("[GDPR] Starting data export [%s]", pseudonym);

        // An export that read personal data leaves a ledger entry whatever happens
        // after the first read: an exception escaping the assembly (a participant
        // listing that throws, an Error) used to skip the entry, because it was
        // written at the end. It records what was gathered up to that point, the
        // participants' bases included, and whether the bundle was handed out.
        Map<String, Object> exportDetails = new LinkedHashMap<>();
        boolean assembled = false;
        try {
            UserDataExport export = assembleExport(userId, pseudonym, exportDetails);
            assembled = true;
            return export;
        } finally {
            exportDetails.put("outcome", assembled ? "completed" : "aborted");
            submitComplianceAuditEntry("GDPR_EXPORT", pseudonym, exportDetails);
        }
    }

    /**
     * The body of {@link #exportUserData}; fills {@code exportDetails} for the
     * compliance entry the caller writes.
     */
    private UserDataExport assembleExport(String userId, String pseudonym, Map<String, Object> exportDetails) {
        // Sections a store error left empty or short. Named in the bundle and in the
        // audit entry: an empty section otherwise reads as "nothing held".
        var failedCategories = new LinkedHashSet<String>();

        // 1. User memories
        var memories = new ArrayList<UserMemoryEntry>();
        try {
            memories.addAll(userMemoryStore.getAllEntries(userId));
        } catch (Exception e) {
            failedCategories.add("memories");
            LOGGER.errorf(e, "[GDPR] Failed to export memories [%s]", pseudonym);
        }

        // Resolved ONCE and reused by the conversation and attachment blocks below.
        // Both used to call getConversationIdsByUserId separately, which is a second
        // full lookup for the same list.
        List<String> conversationIds = List.of();
        try {
            conversationIds = conversationMemoryStore.getConversationIdsByUserId(userId);
        } catch (Exception e) {
            failedCategories.add("conversations");
            // Attachments are found through the conversations.
            failedCategories.add("attachments");
            LOGGER.errorf(e, "[GDPR] Failed to resolve conversation ids for export [%s]", pseudonym);
        }

        // 2. Conversation snapshots (lightweight export)
        var conversations = new ArrayList<UserDataExport.ConversationExportEntry>();
        // Each snapshot is a full document load and the whole bundle is assembled in
        // memory on the request thread, so a cap, like the one that already bounds the
        // audit
        // entries, bounds these. A user with thousands of conversations otherwise held
        // a JAX-RS worker for minutes and produced a response measured in hundreds of
        // megabytes.
        // Residue, deliberately not fixed here: *which* conversations survive the cap
        // is whatever order the store returned. MongoDB's natural order is not
        // insertion order, so a truncated bundle is an arbitrary 200 of 1,200 rather
        // than the oldest or the newest. The bundle says it is truncated and gives the
        // total, which is what makes the response honest; making the subset itself
        // predictable needs an ordered projection in both conversation stores.
        int totalConversations = conversationIds.size();
        int exportable = Math.min(totalConversations, CONVERSATION_EXPORT_LIMIT);
        // Reported in the bundle, not only in the log: a subject access request that
        // silently omits 200 of 1,200 conversations while answering 200 OK is the
        // same misreporting the erasure half of this class answers 207 for.
        boolean conversationsTruncated = totalConversations > CONVERSATION_EXPORT_LIMIT;
        if (conversationsTruncated) {
            LOGGER.warnf("[GDPR] User has %d conversations; exporting the first %d and marking the bundle truncated [%s]",
                    totalConversations, CONVERSATION_EXPORT_LIMIT, pseudonym);
        }
        // A snapshot this loop cannot load is a conversation missing from the bundle,
        // and it used to be missing silently: logged at WARN and dropped, while
        // conversationsTruncated — the only completeness signal — stayed false. A DPO
        // handed the data subject an Art. 15 bundle the code knew was short. The ids
        // are collected so the bundle can name what it lost, and they count against
        // UserDataExport.complete() the same way the cap does; conversationsTruncated
        // stays the cap's own signal and is not overloaded with this.
        var failedConversationIds = new ArrayList<String>();
        for (var convId : conversationIds.subList(0, exportable)) {
            try {
                var snapshot = conversationMemoryStore
                        .loadConversationMemorySnapshot(convId);
                if (snapshot != null) {
                    // The agent's credentials are not the person's data.
                    ConversationMemoryUtilities.redactRecordedRequests(snapshot);
                    // The title is derived conversation content, so it travels with the
                    // conversation it names (and is erased with its descriptor).
                    ConversationDescriptor descriptor = exportableDescriptor(convId);
                    conversations.add(new UserDataExport.ConversationExportEntry(
                            convId,
                            snapshot.getAgentId(),
                            snapshot.getAgentVersion(),
                            snapshot.getConversationState(),
                            RestrictedTaskErrors.withholdIn(snapshot),
                            descriptor != null ? descriptor.getTitle() : null,
                            descriptor != null && descriptor.isPinned()));
                } else {
                    // The id came from this same store moments ago, so an absent
                    // document is a conversation lost between the two reads, not an
                    // empty one — indistinguishable from a load failure to the reader
                    // of the bundle, and reported as such.
                    failedConversationIds.add(convId);
                    LOGGER.warnf("[GDPR] Conversation %s vanished between id lookup and export [%s]",
                            convId, pseudonym);
                }
            } catch (Exception e) {
                failedConversationIds.add(convId);
                LOGGER.warnf("[GDPR] Skipping conversation %s during export: %s",
                        convId, e.getMessage());
            }
        }

        // 3. Managed conversation mappings
        var managedConversations = new ArrayList<UserConversation>();
        try {
            managedConversations.addAll(userConversationStore.getAllForUser(userId));
        } catch (Exception e) {
            failedCategories.add("managedConversations");
            LOGGER.errorf(e, "[GDPR] Failed to export managed conversations [%s]",
                    pseudonym);
        }
        // 4. Audit entries (capped at 10,000 to avoid excessive export size)
        boolean auditEntriesTruncated = false;
        var auditExportEntries = new ArrayList<UserDataExport.AuditExportEntry>();
        try {
            // One more than the cap, so a full page tells "exactly the cap" from "more".
            var auditEntries = auditStore.getEntriesByUserId(userId, 0, AUDIT_EXPORT_LIMIT + 1);
            auditEntriesTruncated = auditEntries.size() > AUDIT_EXPORT_LIMIT;
            for (var ae : auditEntries.subList(0, Math.min(auditEntries.size(), AUDIT_EXPORT_LIMIT))) {
                auditExportEntries.add(new UserDataExport.AuditExportEntry(
                        ae.conversationId(), ae.agentId(), ae.taskType(),
                        ae.durationMs(), ae.llmDetail(), ae.timestamp()));
            }
        } catch (Exception e) {
            failedCategories.add("auditEntries");
            LOGGER.errorf(e, "[GDPR] Failed to export audit entries [%s]",
                    pseudonym);
        }

        // 4b. Group discussions the user started (Art. 15/20 — erased as theirs by
        // step 5c of the cascade, so exported as theirs too), capped like the
        // conversations and reported as truncated when the cap bites.
        var groupConversationEntries = new ArrayList<UserDataExport.GroupConversationExportEntry>();
        boolean groupConversationsTruncated = false;
        Set<String> blobOwnerIds = new LinkedHashSet<>(conversationIds);
        // One configuration read per group, however many of its discussions the user
        // started.
        Map<String, Set<String>> configuredHumans = new HashMap<>();
        try {
            GroupConversationsPage page = groupConversationsOf(userId, GROUP_CONVERSATION_EXPORT_LIMIT);
            groupConversationsTruncated = page.truncated();
            for (GroupConversation gc : page.owned()) {
                Set<String> humans = configuredHumans.computeIfAbsent(gc.getGroupId(), this::configuredHumanMembers);
                groupConversationEntries.add(new UserDataExport.GroupConversationExportEntry(gc.getId(), gc.getGroupId(),
                        gc.getState() != null ? gc.getState().name() : null, gc.getOriginalQuestion(),
                        ThirdPartyIdentifiers.transcriptFor(gc, userId, humans),
                        gc.getCreated(), gc.getLastModified()));
                blobOwnerIds.add(gc.getId());
                if (gc.getMemberConversationIds() != null) {
                    blobOwnerIds.addAll(gc.getMemberConversationIds().values());
                }
            }
            if (groupConversationsTruncated) {
                LOGGER.warnf("[GDPR] User has more than %d group conversations; the bundle is marked truncated [%s]",
                        GROUP_CONVERSATION_EXPORT_LIMIT, pseudonym);
            }
        } catch (Exception e) {
            failedCategories.add("groupConversations");
            LOGGER.errorf(e, "[GDPR] Failed to export group conversations [%s]", pseudonym);
        }

        // 4c. Shared artifacts of the user's discussions (I17), with their history.
        var sharedArtifactEntries = new ArrayList<UserDataExport.SharedArtifactExportEntry>();
        boolean sharedArtifactsTruncated = false;
        try {
            if (sharedArtifactStoreInstance != null && sharedArtifactStoreInstance.isResolvable()) {
                // One more than the cap, so a full page tells "exactly the cap" from "more".
                List<SharedArtifact> artifacts = sharedArtifactStoreInstance.get().listAllForUser(userId, SHARED_ARTIFACT_EXPORT_LIMIT + 1);
                if (artifacts != null) {
                    sharedArtifactsTruncated = artifacts.size() > SHARED_ARTIFACT_EXPORT_LIMIT;
                    for (SharedArtifact a : artifacts.subList(0, Math.min(artifacts.size(), SHARED_ARTIFACT_EXPORT_LIMIT))) {
                        sharedArtifactEntries.add(new UserDataExport.SharedArtifactExportEntry(a.getId(), a.getGroupConversationId(),
                                a.getName(), a.getType() != null ? a.getType().name() : null, a.getStatus() != null ? a.getStatus().name() : null,
                                a.getVersion(), a.getContent(), a.getHistory(), a.getCreatedAt(), a.getUpdatedAt()));
                    }
                }
            }
        } catch (Exception e) {
            failedCategories.add("sharedArtifacts");
            LOGGER.errorf(e, "[GDPR] Failed to export shared artifacts [%s]", pseudonym);
        }

        // 4d. Evidence sheets the user's discussions created.
        var evidenceSheetEntries = new ArrayList<UserDataExport.EvidenceSheetExportEntry>();
        boolean evidenceSheetsTruncated = false;
        try {
            if (evidenceSheetStoreInstance != null && evidenceSheetStoreInstance.isResolvable()) {
                List<EvidenceSheet> sheets = evidenceSheetStoreInstance.get().listAllForUser(userId, SHARED_ARTIFACT_EXPORT_LIMIT + 1);
                if (sheets != null) {
                    evidenceSheetsTruncated = sheets.size() > SHARED_ARTIFACT_EXPORT_LIMIT;
                    for (EvidenceSheet s : sheets.subList(0, Math.min(sheets.size(), SHARED_ARTIFACT_EXPORT_LIMIT))) {
                        evidenceSheetEntries.add(new UserDataExport.EvidenceSheetExportEntry(s.getId(), s.getOwnerGroupId(), s.getTitle(),
                                s.getStatus().name(), s.getVersion(), s.getClaims(), s.getCreatedAt(), s.getUpdatedAt()));
                    }
                }
            }
        } catch (Exception e) {
            failedCategories.add("evidenceSheets");
            LOGGER.errorf(e, "[GDPR] Failed to export evidence sheets [%s]", pseudonym);
        }

        // 5. Attachment metadata (no bytes — the payload is fetched via the
        // download API; portability requires the metadata, not the blobs). The
        // inventory covers the blobs of the user's group discussions and of the
        // member conversations those created, which erasure deletes as well.
        var attachmentEntries = new ArrayList<UserDataExport.AttachmentExportEntry>();
        try {
            if (attachmentStorageInstance.isResolvable()) {
                var store = attachmentStorageInstance.get();
                for (var convId : blobOwnerIds) {
                    try {
                        for (var a : store.listByConversation(convId)) {
                            attachmentEntries.add(new UserDataExport.AttachmentExportEntry(
                                    convId, a.storageRef(), a.filename(), a.mimeType(), a.sizeBytes()));
                        }
                    } catch (Exception e) {
                        // Isolate per conversation so one bad lookup doesn't truncate
                        // the whole export (mirrors the conversation-snapshot block above).
                        failedCategories.add("attachments");
                        LOGGER.warnf("[GDPR] Skipping attachments for conversation %s during export: %s",
                                convId, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            failedCategories.add("attachments");
            LOGGER.errorf(e, "[GDPR] Failed to export attachment metadata [%s]", pseudonym);
        }

        // 6. Linked OAuth accounts — metadata only. The entity carries token
        // ciphertext, so the fields are copied out one by one rather than serialised.
        var connectionGrants = new ArrayList<UserDataExport.ConnectionGrantExportEntry>();
        try {
            var grantStore = connectionGrantStore();
            if (grantStore != null) {
                for (ConnectionGrant grant : grantStore.findAllByPrincipal(userId)) {
                    connectionGrants.add(new UserDataExport.ConnectionGrantExportEntry(grant.getTenantId(), grant.getConnectionName(),
                            grant.statusName(), grant.getScopes() == null ? List.of() : List.copyOf(grant.getScopes()),
                            grant.getCreatedAt(), grant.getUpdatedAt(), grant.getLastRefreshAt(), grant.getExpiresAt()));
                }
            }
        } catch (Exception e) {
            failedCategories.add("connectionGrants");
            LOGGER.errorf(e, "[GDPR] Failed to export connection grants [%s]", pseudonym);
        }

        LOGGER.infof("[GDPR] Export complete [%s]: memories=%d, "
                + "conversations=%d of %d, truncated=%s, failedConversations=%d, managedConversations=%d, "
                + "auditEntries=%d, attachments=%d",
                pseudonym, memories.size(), conversations.size(), totalConversations, conversationsTruncated,
                failedConversationIds.size(), managedConversations.size(), auditExportEntries.size(),
                attachmentEntries.size());

        // The compliance event for the immutable audit ledger (written by the caller).
        // conversationsFailed is part of the record because the ledger entry is the
        // evidence that this export happened: an entry saying 998 of 1,000 were
        // exported with nothing to explain the two is a discrepancy nobody can
        // account for after the fact.
        exportDetails.put("memoriesExported", memories.size());
        exportDetails.put("conversationsExported", conversations.size());
        exportDetails.put("totalConversations", totalConversations);
        exportDetails.put("conversationsTruncated", conversationsTruncated);
        exportDetails.put("conversationsFailed", failedConversationIds.size());
        exportDetails.put("managedConversationsExported", managedConversations.size());
        exportDetails.put("auditEntriesExported", auditExportEntries.size());
        exportDetails.put("auditEntriesTruncated", auditEntriesTruncated);
        exportDetails.put("attachmentsExported", attachmentEntries.size());
        exportDetails.put("connectionGrantsExported", connectionGrants.size());
        exportDetails.put("groupConversationsExported", groupConversationEntries.size());
        exportDetails.put("groupConversationsTruncated", groupConversationsTruncated);
        exportDetails.put("sharedArtifactsExported", sharedArtifactEntries.size());
        exportDetails.put("sharedArtifactsTruncated", sharedArtifactsTruncated);
        exportDetails.put("evidenceSheetsExported", evidenceSheetEntries.size());
        exportDetails.put("evidenceSheetsTruncated", evidenceSheetsTruncated);
        exportDetails.put("failedCategories", List.copyOf(failedCategories));

        Map<String, Object> additionalData = new LinkedHashMap<>();
        List<String> notices = new ArrayList<>();
        for (IGdprParticipant participant : participants()) {
            // Straight into the details: an export aborted further on still records
            // the bases gathered up to then.
            collectAuditBasis(participant, userId, exportDetails, pseudonym);
            collectNotices(participant, userId, IGdprParticipant.Operation.EXPORT, notices, pseudonym);
            if (!notices.isEmpty()) {
                // Into the details as they come, like the bases: a later participant that
                // aborts the export must not drop the notices already gathered.
                exportDetails.put("notices", List.copyOf(notices));
            }
            try {
                Object held = participant.export(userId);
                if (held != null) {
                    additionalData.put(participant.name(), held);
                }
            } catch (Exception e) {
                LOGGER.errorf(e, "[GDPR] Failed to export %s [%s]", participant.name(), pseudonym);
                // Named in the bundle rather than left out of it: an absent section reads
                // as "nothing held", which a DPO answering an access request cannot tell
                // apart from a store that failed.
                additionalData.put(participant.name(), UserDataExport.EXPORT_FAILED);
            }
        }
        return new UserDataExport(userId, Instant.now(), memories,
                conversations, managedConversations, auditExportEntries, attachmentEntries,
                totalConversations, conversationsTruncated, failedConversationIds, connectionGrants, additionalData,
                groupConversationEntries, groupConversationsTruncated, sharedArtifactEntries, sharedArtifactsTruncated,
                List.copyOf(failedCategories), notices, auditEntriesTruncated, evidenceSheetEntries, evidenceSheetsTruncated);
    }

    // === Right to Restriction of Processing (GDPR Art. 18) ===

    private static final String RESTRICTION_KEY = IUserMemoryStore.RESERVED_KEY_PREFIX + "processing_restricted";

    /**
     * Category the restriction row is written under.
     * {@link #isProcessingRestricted} honours only rows in it: the reserved-key
     * guard in {@code IUserMemoryStore} stops new forgeries, but a deployment may
     * already hold a row an LLM wrote through {@code rememberFact} before that
     * guard existed, and such a row carries the model's category ({@code fact},
     * {@code preference}, ...), never this one.
     */
    static final String RESTRICTION_CATEGORY = "gdpr";
    private static final int AUDIT_EXPORT_LIMIT = 10_000;

    /**
     * Cap on conversation snapshots in one export bundle — the counterpart of
     * {@link #AUDIT_EXPORT_LIMIT}, which already bounded the audit half of the same
     * response while the conversation half was unbounded.
     */
    static final int CONVERSATION_EXPORT_LIMIT = 1_000;

    /** Cap on group discussions in one export bundle — same reasoning as above. */
    static final int GROUP_CONVERSATION_EXPORT_LIMIT = 1_000;

    /** Cap on shared artifacts in one export bundle. */
    static final int SHARED_ARTIFACT_EXPORT_LIMIT = 1_000;

    /**
     * Upper bound on listing pages, so a pathological store cannot spin forever.
     */
    private static final int MAX_GROUP_LISTING_PASSES = 1_000;

    /**
     * The user's group discussions, at most {@code cap} of them.
     *
     * @param owned
     *            the discussions, newest first
     * @param truncated
     *            whether more exist than {@code cap}
     */
    record GroupConversationsPage(List<GroupConversation> owned, boolean truncated) {
    }

    /**
     * Pages through the group-conversation store for the user's discussions,
     * stopping at {@code cap}. Empty when the store is not available.
     *
     * @throws Exception
     *             when the store cannot be read — the caller reports the step
     */
    GroupConversationsPage groupConversationsOf(String userId, int cap) throws Exception {
        if (groupConversationStoreInstance == null || !groupConversationStoreInstance.isResolvable()) {
            return new GroupConversationsPage(List.of(), false);
        }
        var store = groupConversationStoreInstance.get();
        List<GroupConversation> owned = new ArrayList<>();
        // The store reads every row of a page in full before it returns, so an export
        // (cap 1,000) asks for one row past its cap — enough to tell "exactly the cap"
        // from "more" — rather than the storage maximum. Erasure (no cap) keeps the
        // full page.
        int pageSize = cap >= IResourceStorage.MAX_RESULT_LIMIT ? IResourceStorage.MAX_RESULT_LIMIT : cap + 1;
        int skip = 0;
        for (int pass = 0; pass < MAX_GROUP_LISTING_PASSES; pass++) {
            var page = store.listAllForUser(userId, skip, pageSize);
            if (page == null || page.scanned() == 0) {
                return new GroupConversationsPage(owned, false);
            }
            for (GroupConversation gc : page.owned()) {
                if (owned.size() == cap) {
                    return new GroupConversationsPage(owned, true);
                }
                owned.add(gc);
            }
            if (page.scanned() < pageSize) {
                return new GroupConversationsPage(owned, false);
            }
            skip += page.scanned();
        }
        throw new IllegalStateException("Group conversation listing did not finish after " + MAX_GROUP_LISTING_PASSES + " pages");
    }

    /**
     * Restrict processing for a user (GDPR Art. 18). Data is preserved but new
     * conversations and message processing are blocked.
     *
     * @param userId
     *            the user whose processing to restrict
     */
    public void restrictProcessing(String userId) {
        String pseudonym = pseudonymFor(userId);
        LOGGER.infof("[GDPR] Processing restriction applied [%s]", pseudonym);

        try {
            var entry = new UserMemoryEntry(
                    null, userId, RESTRICTION_KEY, "true",
                    RESTRICTION_CATEGORY, Property.Visibility.global, null,
                    List.of(), null, false, 0,
                    Instant.now(), Instant.now());
            // A legacy agent-owned row under the key (forged before the reserved-key
            // guard existed) would survive the write below: the global upsert keeps an
            // existing row's sourceAgentId, and isAdminRestrictionRow refuses any row
            // that has one — the restriction reported success and was never enforced.
            // Such rows are never a valid restriction, so they go first.
            for (UserMemoryEntry row : userMemoryStore.getAllEntries(userId)) {
                if (RESTRICTION_KEY.equals(row.key()) && row.id() != null && row.sourceAgentId() != null) {
                    userMemoryStore.deleteEntry(row.id());
                }
            }
            // The reserved write path: the ordinary upsert refuses _gdpr_ keys, which is
            // what stops a model or a REST caller from forging or overwriting this row.
            userMemoryStore.upsertReserved(entry);
            publishRestriction(userId, true);
        } catch (Exception e) {
            // Drop any cached verdict rather than leaving a stale "not restricted"
            // in place after a half-applied write.
            forgetRestriction(userId);
            LOGGER.errorf(e, "[GDPR] Failed to restrict processing [%s]",
                    pseudonym);
            throw new RuntimeException("Failed to restrict processing", e);
        }

        submitComplianceAuditEntry("GDPR_RESTRICT", pseudonym, Map.of());
    }

    /**
     * Remove processing restriction for a user. Restores normal conversation
     * processing.
     *
     * @param userId
     *            the user whose restriction to lift
     */
    public void unrestrictProcessing(String userId) {
        String pseudonym = pseudonymFor(userId);
        LOGGER.infof("[GDPR] Processing restriction removed [%s]", pseudonym);

        try {
            // EVERY row under the key, not the first one getByKey happens to return. A
            // global row is unique per (userId, key), but self/group rows are keyed per
            // agent, so an older deployment can hold several — the admin's row plus rows
            // a model forged through rememberFact before the reserved-key guard existed.
            // Deleting one of them left the others behind: the user an admin had just
            // released stayed locked out, and the release had been audited as done.
            for (UserMemoryEntry row : userMemoryStore.getAllEntries(userId)) {
                if (RESTRICTION_KEY.equals(row.key()) && row.id() != null) {
                    userMemoryStore.deleteEntry(row.id());
                }
            }
            // Publish the lift, do not merely forget it. Where caching is switched
            // on, a cached "true" that outlives the removal keeps answering
            // "restricted" for the whole TTL on this node, so a user an admin has just
            // cleared keeps receiving 403 "Processing is restricted for this user
            // (GDPR Art. 18)" on every turn — a false legal statement about someone
            // who is no longer restricted.
            publishRestriction(userId, false);
        } catch (Exception e) {
            forgetRestriction(userId);
            LOGGER.errorf(e, "[GDPR] Failed to unrestrict processing [%s]",
                    pseudonym);
            throw new RuntimeException("Failed to unrestrict processing", e);
        }

        submitComplianceAuditEntry("GDPR_UNRESTRICT", pseudonym, Map.of());
    }

    /**
     * The cluster stop's request. The user travels as the SHA-256 of their id —
     * sealed with the cluster signing key when one is configured (B5): a plain hash
     * of an e-mail address is reversible by dictionary for anyone who reads NATS.
     */
    private Map<String, Object> clusterStopRequest(String userId) {
        String hash = KvKeys.sha256(userId);
        Map<String, Object> request = new LinkedHashMap<>();
        // Tells the other nodes that this erasure wrote tombstones first; a node that
        // receives a stop without it knows the erasure runs on a node without the
        // guarantee and says so (see ClusterControlHandlers).
        if (erasureGuard != null) {
            request.put(TOMBSTONED, true);
        }
        // This node's own stop steps: a peer that runs one this node lacks knows the
        // coordinator is of an older release, whose own copy of what that step
        // rewrites (its log buffer, say) is not reached, and answers with an error.
        List<String> localSteps = new ArrayList<>();
        for (UserErasureParticipant participant : erasureParticipants) {
            if (participant.erasureStepName() != null) {
                localSteps.add(participant.erasureStepName());
            }
        }
        request.put(STOP_STEPS, localSteps);
        // The id as the audit store holds it, when that differs: a peer's queued audit
        // entries carry that form (see UserErasureParticipant#noteStoredUserIdHash).
        UnaryOperator<String> storableText = auditStore != null ? auditStore.storableText() : null;
        String storedUserId = storableText == null ? userId : storableText.apply(userId);
        String storedHash = storedUserId.equals(userId) ? null : KvKeys.sha256(storedUserId);
        if (clusterSigner != null && clusterSigner.isResolvable()) {
            String sealed = clusterSigner.get().seal(hash);
            String storedSealed = storedHash == null ? null : clusterSigner.get().seal(storedHash);
            if (sealed != null && (storedHash == null || storedSealed != null)) {
                request.put("userIdSealed", sealed);
                if (storedSealed != null) {
                    request.put("storedUserIdSealed", storedSealed);
                }
                return request;
            }
        }
        request.put("userIdHash", hash);
        if (storedHash != null) {
            request.put("storedUserIdHash", storedHash);
        }
        return request;
    }

    /**
     * Key of the {@code gdpr-stop} request saying the erasing node wrote erasure
     * tombstones before it.
     */
    public static final String TOMBSTONED = "tombstoned";

    /**
     * Key of the {@code gdpr-stop} request listing the erasing node's own stop
     * steps, and of the reply listing the
     * {@link UserErasureParticipant#erasureStepName stop steps} the answering node
     * ran — or tried to: a step that failed is listed too, and reported in the
     * reply's {@code error}. A node of an older release answers without one of this
     * node's steps (without the key at all, before it existed); its reply is
     * otherwise clean, so this list is how the erasing node tells it from a node
     * that ran them.
     */
    public static final String STOP_STEPS = "stopSteps";

    /**
     * This node's stop steps that {@code reply} does not list as run on the
     * answering node; empty when it ran all of them (or more, a newer release).
     * Also read the other way round by a peer, on the {@code gdpr-stop} request:
     * the peer's steps that the erasing node does not run.
     */
    public static List<String> stopStepsMissingFrom(Map<String, Object> reply, Iterable<UserErasureParticipant> local) {
        Set<String> ran = new HashSet<>();
        if (reply != null && reply.get(STOP_STEPS) instanceof Collection<?> listed) {
            listed.forEach(step -> ran.add(String.valueOf(step)));
        }
        Set<String> missing = new TreeSet<>();
        if (local != null) {
            for (UserErasureParticipant participant : local) {
                String step = participant.erasureStepName();
                if (step != null && !ran.contains(step)) {
                    missing.add(step);
                }
            }
        }
        return List.copyOf(missing);
    }

    /**
     * Drop a cached restriction verdict. Null-safe because it is called from catch
     * blocks, where throwing would replace the failure being reported (Caffeine
     * rejects a null key outright).
     */
    private void forgetRestriction(String userId) {
        if (userId != null && restrictionCache != null) {
            restrictionCache.remove(userId);
        }
    }

    /**
     * The published verdict for a user, or null when nothing is published — which
     * is always the case while caching is switched off, so the caller reads the
     * store every time.
     */
    private Boolean cachedRestriction(String userId) {
        return restrictionCache == null ? null : restrictionCache.get(userId);
    }

    /** Force a verdict into the cache, if there is one. */
    private void publishRestriction(String userId, boolean restricted) {
        if (restrictionCache != null) {
            restrictionCache.put(userId, restricted);
        }
    }

    /**
     * Offer "not restricted" without displacing a restriction another writer
     * already published; returns the value that ends up published, or null when
     * caching is off and the caller should simply use its own store read.
     */
    private Boolean offerUnrestricted(String userId) {
        // A read-through fill (the store said "not restricted"): not announced to the
        // other
        // nodes, which would otherwise evict their copy on every miss here. A
        // "restricted"
        // observation is still published with put, so it reaches every node at once.
        return restrictionCache == null ? null : restrictionCache.fillIfAbsent(userId, false);
    }

    /**
     * Check if processing is restricted for a user.
     * <p>
     * <strong>By default this reads the store on every call.</strong>
     * {@link #RESTRICTION_CACHE_TTL_PROPERTY} defaults to 0, so no verdict is
     * cached: a restriction applied on any node takes effect on every node at once,
     * and a store outage always raises
     * {@link ProcessingRestrictionUnavailableException} rather than being absorbed
     * by a cached verdict. The cost is one indexed lookup per turn — this runs at
     * conversation start and again on every {@code say}/{@code sayStreaming}, which
     * is the hottest path in the system, to read a flag only an admin endpoint ever
     * changes.
     * <p>
     * A deployment that is a single node, or a cluster with conversation affinity,
     * may buy that lookup back by setting the property above 0. The cache is then
     * node-local, and {@link #restrictProcessing} and {@link #unrestrictProcessing}
     * publish through it so the node serving the admin call applies the change on
     * the very next turn.
     * <p>
     * With caching on, a miss publishes the value read from the store
     * <em>monotonically toward restriction</em>: a {@code true} overwrites whatever
     * is cached, a {@code false} is only offered and yields to any value already
     * there. This method is not the only writer — concurrent misses publish too —
     * so neither a plain {@code put} nor a plain {@code putIfAbsent} is safe on its
     * own; see the comment at the publish site. The caller always gets a value that
     * is at least as restrictive as its own store read.
     *
     * @param userId
     *            the user to check
     * @return true if a processing restriction is in effect
     * @throws ProcessingRestrictionUnavailableException
     *             if the flag cannot be read at all. Still fail-closed — the caller
     *             must not process the turn — but reported as the availability
     *             failure it is rather than as a restriction nobody applied.
     */
    public boolean isProcessingRestricted(String userId) {
        if (userId == null) {
            // Nothing to look up and nothing to cache — Caffeine rejects a null key
            // outright, so this must not reach the cache.
            return false;
        }
        Boolean cached = cachedRestriction(userId);
        if (cached != null) {
            return cached;
        }
        try {
            // Only a row in the gdpr category counts, and every such row is considered.
            // getByKey returned the first row under the key whatever its category, so a
            // model that called rememberFact("_gdpr_processing_restricted", "true")
            // locked its own user out with a GDPR 403 that no admin had applied; and a
            // forged "false" row that happened to sort first hid a real restriction.
            boolean restricted = userMemoryStore.getEntriesByCategory(userId, RESTRICTION_CATEGORY).stream()
                    .anyMatch(GdprComplianceService::isAdminRestrictionRow);
            // Publish monotonically toward restriction: within one TTL window a
            // "restricted" observation always wins, whoever else is writing.
            //
            // This read is not atomic with restrictProcessing, and it is not the only
            // writer either — two concurrent misses of this very method also publish.
            // A plain put loses an administrative restriction applied mid-read (T1
            // reads false, an admin writes the row and publishes true, T1 overwrites
            // it with the stale false and the node processes a restricted user for
            // the whole TTL). A plain putIfAbsent loses the opposite way,
            // which is worse: T2 misses and publishes false, T1 misses, reads true
            // from the store, and its putIfAbsent is refused — so T1 would return the
            // sibling's false and process a turn its OWN read said must be blocked.
            //
            // So: a true is forced into the cache and returned; a false is only
            // offered, and yields to whatever is already published (which may be a
            // restriction from restrictProcessing or from a concurrent reader).
            // Erring toward "restricted" for at most one TTL is the safe direction
            // for an Art. 18 legal control — an unrestrictProcessing that loses this
            // race delays a release by up to one TTL, while the other direction processes
            // data
            // that must not be processed.
            if (restricted) {
                publishRestriction(userId, true);
                return true;
            }
            Boolean published = offerUnrestricted(userId);
            return published != null ? published : false;
        } catch (Exception e) {
            // Still fail-closed — the turn does not proceed — but no longer
            // fail-dishonest. Returning true here told the user "Processing is
            // restricted for this user (GDPR Art. 18)" with a 403 whenever the store
            // hiccuped, which is a false statement about them and hides the outage
            // from 5xx-based monitoring.
            LOGGER.errorf("[GDPR] Failed to check processing restriction for user " +
                    "(blocking processing): %s", e.getMessage());
            throw new ProcessingRestrictionUnavailableException(
                    "Cannot determine processing-restriction status right now; the request was not processed", e);
        }
    }

    /**
     * Submit a compliance-relevant event to the immutable audit ledger. These
     * entries use the "compliance" task type and have no conversation context —
     * they represent administrative data operations.
     */
    private void submitComplianceAuditEntry(String eventType, String pseudonym,
                                            Map<String, Object> details) {
        try {
            var output = new LinkedHashMap<String, Object>(details);
            output.put("pseudonym", pseudonym);

            var entry = new AuditEntry(
                    UUID.randomUUID().toString(),
                    null, // no conversation
                    null, // no agent
                    null, // no version
                    pseudonym, // pseudonymized userId
                    null, // no environment
                    0, // no step
                    "ai.labs.compliance",
                    "compliance",
                    0, // no task index
                    0, // no duration
                    Map.of("eventType", eventType),
                    output,
                    null, // no LLM detail
                    null, // no tool calls
                    List.of(eventType),
                    0.0,
                    Instant.now(),
                    null // HMAC computed by AuditLedgerService
                    , null);
            auditLedgerService.submit(entry);
        } catch (Exception e) {
            // Never let audit logging failure break the GDPR operation
            LOGGER.warnf("[GDPR] Failed to write %s audit entry: %s",
                    eventType, e.getMessage());
        }
    }

}
