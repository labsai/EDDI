/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.rest;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.migration.V6RenameMigration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceFilter.ContainsIgnoreCase;
import ai.labs.eddi.datastore.IResourceFilter.NotMatching;
import ai.labs.eddi.datastore.IResourceFilter.QueryFilter;
import ai.labs.eddi.datastore.IResourceFilter.QueryFilters;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore.ResourceModifiedException;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.exception.ErrorResponses;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.ConversationTitles;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;

import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ConversationStatus;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.ThreadContext;
import ai.labs.eddi.engine.security.ConfigurationDetailAudience;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.ConversationAccessGuard.ReviewScope;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import static ai.labs.eddi.engine.exception.SneakyThrow.sneakyThrow;
import ai.labs.eddi.utils.PageBounds;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertSimpleConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.redactRawPendingToolCallsForRead;
import static ai.labs.eddi.engine.security.spaces.Subjects.escapeRegex;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RestUtilities.createURI;
import static ai.labs.eddi.utils.RestUtilities.extractResourceId;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;
import static java.lang.String.format;

/**
 * @author ginccc
 */

@ApplicationScoped
@OrgBound
public class RestConversationStore implements IRestConversationStore {
    public static final String DESCRIPTOR_TYPE = "ai.labs.conversation";

    /**
     * Conversation descriptors are written once and then updated in place, so they
     * never leave version 0 — every other read in this class hard-codes it too.
     */
    private static final int CONVERSATION_DESCRIPTOR_VERSION = 0;

    /**
     * Upper bound on how many descriptors an owner-filtered listing will scan
     * before giving up, so a caller who owns few/none of a large shared store
     * cannot turn one list request into a full-collection scan. This is the single
     * owner-scan budget in the system — the MCP {@code list_conversations} tool
     * delegates to this endpoint rather than scanning itself. Admins /
     * auth-disabled callers are not filtered and never reach this bound.
     */
    private static final int MAX_OWNER_SCAN = 500;

    /** Smallest descriptor batch of a listing past its first page. */
    private static final int SCAN_BATCH = 100;

    /** Largest descriptor batch, which a deep page reads its earlier rows in. */
    private static final int MAX_SCAN_BATCH = 1_000;

    /**
     * Deepest result a listing serves: {@code index * limit} above this is refused
     * with a 400, for every caller. A page counts off every match before it, so
     * without a ceiling one request with a huge {@code index} reads the whole
     * descriptor collection — and an admin, or anyone when authorization is
     * disabled, never reaches {@link #MAX_OWNER_SCAN}. The same ceiling the storage
     * layer puts on one query's results.
     */
    static final int MAX_RESULT_OFFSET = IResourceStorage.MAX_RESULT_LIMIT;

    /**
     * Most conversation ids a {@code conversationState} filter pushes into the
     * descriptor query. The state lives in the conversation memory, not on the
     * descriptor, so the listing reads the ids in that state off the memory store's
     * state index first and lets the descriptor query page through those alone
     * ({@link #idsInState}). A state held by more conversations than this is not
     * sparse: the listing then filters it row by row, as it always did, under
     * {@link #MAX_REJECTED_SCAN}. A set this size costs one index read on the
     * memory store and a primary-key match in each descriptor query; the
     * measurements are in the #931 changelog entry.
     */
    static final int MAX_STATE_ID_SET = IResourceStorage.MAX_RESULT_LIMIT;

    /**
     * Most descriptors a listing for a caller who sees all conversations (an admin,
     * or anyone when authorization is disabled) examines and rejects before it
     * gives up - the bound on the per-row work no query can do: a conversation
     * state too common for {@link #MAX_STATE_ID_SET}, descriptors whose
     * conversation is gone (orphans) or cannot be read, and legacy descriptors that
     * name no agent. Rows counted off for earlier pages and rows returned are not
     * charged. A listing that reaches the bound before its page is full answers 422
     * ({@link #scanBoundExceeded}) instead of returning a short page that would
     * read as the last one.
     */
    static final int MAX_REJECTED_SCAN = 10_000;

    /** Error code of a listing refused for reaching {@link #MAX_REJECTED_SCAN}. */
    static final String SCAN_BOUND_EXCEEDED = "listing_scan_bound_exceeded";

    /** Descriptor fields the listing filters on in the query. */
    private static final String FIELD_AGENT_RESOURCE = "agentResource";
    private static final String FIELD_USER_ID = "userId";
    private static final String FIELD_VIEW_STATE = "viewState";
    private static final String FIELD_GROUP_CONVERSATION_ID = "groupConversationId";

    /**
     * Matches a field holding anything but whitespace — so a {@link NotMatching} of
     * it selects a field that is absent, empty or blank, which is how the listing
     * treats "no owner" and "no agent" ({@code isNullOrEmpty}, and {@code isBlank}
     * in the access guard).
     */
    private static final String NOT_BLANK = "\\S";

    /**
     * Smallest age (in days) the deployment-wide retention sweep accepts. Zero used
     * to be legal and meant "every ended conversation, regardless of age" — one
     * query parameter away from wiping the deployment. Values below this bound are
     * rejected on the REST path and treated as "retention disabled" by the
     * scheduled sweep.
     */
    static final int MIN_RETENTION_DAYS = 1;

    /**
     * Smallest idle age the bulk end of inactive conversations accepts: zero would
     * end every open conversation in the deployment.
     */
    static final int MIN_INACTIVE_DAYS = 1;

    /** Open conversations read per batch when listing an agent's active ones. */
    private static final int ACTIVE_LISTING_BATCH_SIZE = 500;

    /**
     * Fallback actor recorded when deleting a conversation ends it and there is no
     * named caller — the HITL cancellation audit carries the actor if the
     * conversation was paused (G4). A named caller is recorded as themselves.
     */
    static final String DELETE_ACTOR = "system:delete";

    /**
     * Fallback actor for the agent-scoped bulk end ({@code POST …/end}, undeploy)
     * when there is no named caller; a named caller is recorded as themselves.
     */
    static final String BULK_END_ACTOR = "system:admin-end";

    private final IDocumentDescriptorStore documentDescriptorStore;
    private final IConversationDescriptorStore conversationDescriptorStore;
    private final IConversationMemoryStore conversationMemoryStore;
    private final IConversationService conversationService;
    private final IUserMemoryStore userMemoryStore;
    private final IRuntime runtime;
    private final ConversationAccessGuard conversationAccessGuard;
    private final ResourceAccessGuard resourceAccessGuard;
    private final Integer deleteEndedConversationsOnceOlderThanDays;
    private final Integer deleteMemoriesOlderThanDays;
    private final Instance<IAttachmentStore> attachmentStorageInstance;

    // Field-injected per the AGENTS.md metrics pattern; the SimpleMeterRegistry
    // default keeps it non-null in unit tests that construct this bean directly
    // (CDI overwrites it with the real registry in production).
    @Inject
    MeterRegistry meterRegistry = new SimpleMeterRegistry();

    /** The caller; nullable in unit tests, which are then told no detail. */
    @Inject
    SecurityIdentity identity;

    /**
     * Optional so the unit tests that construct this store directly need no vault.
     */
    @Inject
    Instance<AutoVaultedSecrets> autoVaultedSecretsInstance;

    /**
     * The permanent delete, which checks no caller; this resource checks first.
     * Field-injected like the vault above, so constructing the resource directly
     * (tests) still works — {@link #purgeService()} then builds one over the same
     * collaborators.
     * <p>
     * That hand-built service gets {@link #erasureGuard}. It cannot be reached in
     * the running application: the field is a plain {@code @Inject}, which CDI
     * always satisfies or fails startup, so only a test that constructs this
     * resource with {@code new} ever sees null.
     */
    @Inject
    ConversationPurgeService conversationPurgeService;

    /**
     * The erasure guarantee, handed to a {@link #purgeService()} built by hand. A
     * test that constructs this resource with {@code new} and leaves it null gets a
     * purge service that refuses every permanent delete, rather than one that
     * deletes without the guarantee.
     */
    ErasureGuard erasureGuard;

    /**
     * Field-injected like the other late additions, so the unit tests that build
     * this store directly need no ledger; {@code null} there means no auditing.
     */
    @Inject
    AuditLedgerService auditLedgerService;

    /**
     * Optional for the same reason; absent means no EDDI 5 migration is in play.
     */
    @Inject
    Instance<V6RenameMigration> v6RenameMigrationInstance;

    /**
     * Channel conversation mappings ({@code /v1}, Slack); optional so the unit
     * tests that construct this store directly need none. Absent means mappings are
     * not swept with their conversations.
     */
    @Inject
    Instance<IUserConversationStore> userConversationStoreInstance;

    /**
     * Lets a bulk end tear down the sub-agents of all the conversations it ended
     * from one read of the deployed agents ({@link #endActive}); optional for the
     * same reason. Absent, each end tears its own down.
     */
    @Inject
    Instance<StandaloneDynamicAgents> standaloneDynamicAgentsInstance;

    /**
     * The operator's confirmation that 6.x's retention may delete ended
     * conversations of a database that came from EDDI 5; see
     * {@link #retentionHeldForV5Migration()}.
     */
    @ConfigProperty(name = "eddi.migration.v6-rename.retention-confirmed", defaultValue = "false")
    boolean retentionConfirmed;

    /**
     * {@link #MAX_STATE_ID_SET} and {@link #MAX_REJECTED_SCAN}, as fields so a test
     * can lower them instead of writing ten thousand rows.
     */
    int maxStateIdSet = MAX_STATE_ID_SET;
    int maxRejectedScan = MAX_REJECTED_SCAN;

    private static final Logger log = Logger.getLogger(RestConversationStore.class);

    @Inject
    // @formatter:off
    public RestConversationStore(
            IDocumentDescriptorStore documentDescriptorStore,
            IConversationDescriptorStore conversationDescriptorStore,
            IConversationMemoryStore conversationMemoryStore,
            IConversationService conversationService,
            IUserMemoryStore userMemoryStore,
            IRuntime runtime,
            ConversationAccessGuard conversationAccessGuard,
            ResourceAccessGuard resourceAccessGuard,
            @ConfigProperty(name = "eddi.conversations.deleteEndedConversationsOnceOlderThanDays")
            Integer deleteEndedConversationsOnceOlderThanDays,
            @ConfigProperty(name = "eddi.usermemories.deleteOlderThanDays")
            Integer deleteMemoriesOlderThanDays,
            Instance<IAttachmentStore> attachmentStorageInstance) {
    // @formatter:on

        this.documentDescriptorStore = documentDescriptorStore;
        this.conversationDescriptorStore = conversationDescriptorStore;
        this.conversationMemoryStore = conversationMemoryStore;
        this.conversationService = conversationService;
        this.userMemoryStore = userMemoryStore;
        this.runtime = runtime;
        this.conversationAccessGuard = conversationAccessGuard;
        this.resourceAccessGuard = resourceAccessGuard;
        this.deleteEndedConversationsOnceOlderThanDays = deleteEndedConversationsOnceOlderThanDays;
        this.deleteMemoriesOlderThanDays = deleteMemoriesOlderThanDays;
        this.attachmentStorageInstance = attachmentStorageInstance;
    }

    @Override
    public List<ConversationDescriptor> readConversationDescriptors(Integer index, Integer limit, String filter, String conversationId,
                                                                    String agentId, Integer agentVersion, ConversationState conversationState,
                                                                    ConversationDescriptor.ViewState viewState, Boolean mine,
                                                                    Boolean excludeGroupMembers) {
        // A negative index or a limit above the deployment-wide page ceiling is
        // refused, not normalised (this used to clamp the limit silently at 100 and
        // turn a negative index into 0): a client that asked for more than a page can
        // hold must not mistake the truncated page for the whole. Checked on the
        // caller's values, before the defaults below fill in what was left out.
        PageBounds.require(index, limit);
        // Sanitize pagination parameters to prevent overflow (CodeQL: integer-overflow)
        if (index == null) {
            index = 0;
        }
        if (limit == null || limit < 1) {
            limit = 20;
        }
        if ((long) index * limit > MAX_RESULT_OFFSET) {
            throw new BadRequestException(format("index * limit must not exceed %d. To reach older conversations, narrow the "
                    + "listing with agentId, conversationState or filter.", MAX_RESULT_OFFSET));
        }

        // `index` is a page of RESULTS: page n is the (n*limit)th to the
        // ((n+1)*limit - 1)th conversation that passes every filter. It used to be a
        // page of DESCRIPTORS, read from descriptor page `index` onward and filtered
        // afterwards, so a filtered page could run past `limit` (it added whole
        // descriptor pages) and page n+1 repeated rows page n had already read from
        // the descriptor pages after its own.
        //
        // The filters that are plain descriptor fields — agent, view state and, for
        // a non-admin, owner — are pushed into the query (listingRestrictions), so
        // the descriptors read are mostly results. The rest can only be decided from
        // the conversation memory: the conversation state, whether the memory still
        // exists (orphans), and the owner or agent of a legacy descriptor that does
        // not record them. Those are checked here, and the matches that belong to
        // earlier pages are counted off.
        //
        // The cost per descriptor page is two queries: the descriptor page, and one
        // projected read of the candidates' listing fields (loadListingSummaries) —
        // no conversation is loaded in full, and an agent's name is read once per
        // listing. Page n also reads past the rows of the pages before it, in batches
        // of up to MAX_SCAN_BATCH (see scanSize), and never past MAX_RESULT_OFFSET
        // of them — not (n+1)*limit document loads.
        //
        // Owner-scoping: a non-admin caller may only enumerate their own
        // conversations. Admins (and any caller when authorization is disabled) see
        // all — resolved once, up front, so the per-row check is skipped entirely on
        // that path. The scan is bounded by MAX_OWNER_SCAN so a caller who owns
        // few/none of a large shared store cannot force a full-collection scan. The
        // budget counts the descriptors this page examined, not the matches it
        // counted off for earlier pages: those are the caller's own conversations,
        // and charging them would put a caller's older conversations out of reach.
        //
        // `mine` narrows any caller, an admin included, to the conversations they own:
        // a client choosing one to continue must not be handed somebody else's.
        // Without a named caller, or with authorization disabled, there is no owner
        // to narrow to, and it does nothing. excludeGroupMembers=true leaves out the
        // member threads a group discussion started (their descriptor records a
        // groupConversationId).
        final boolean withoutMembers = Boolean.TRUE.equals(excludeGroupMembers);
        final boolean seesAllConversations = conversationAccessGuard.seesAllConversations();
        final String onlyOwner = Boolean.TRUE.equals(mine) ? conversationAccessGuard.ownConversationsOwner() : null;
        // Whether the caller may have anything to review with the agent asked for,
        // decided once per listing rather than once per row.
        final Map<String, Boolean> maintained = new HashMap<>();
        final List<QueryFilters> restrictions = listingRestrictions(seesAllConversations, onlyOwner, withoutMembers, agentId,
                agentVersion, viewState);
        final long matchesToSkip = (long) index * limit;
        if (conversationState != null) {
            // The state filter, pushed into the query as the set of ids in that state
            // (see MAX_STATE_ID_SET). The per-row check below still compares every
            // row's state, so the set only ever narrows what is read.
            List<String> idsInState = idsInState(conversationState);
            if (idsInState != null) {
                if (idsInState.isEmpty()) {
                    return new LinkedList<>();
                }
                restrictions.add(new QueryFilters(List.of(QueryFilter.idIn(idsInState))));
            }
        }
        // Descriptors are read in pages of `limit` for the first result page, the one
        // almost every request asks for. A later page has earlier pages' rows to count
        // off first, so it reads in batches sized to that work (SCAN_BATCH to
        // MAX_SCAN_BATCH). Every batch makes the database walk past the batches before
        // it again (skip = batch * size), so small batches made a deep page quadratic;
        // at the MAX_RESULT_OFFSET ceiling this is about 11 batches, not 101. One
        // listing keeps one size, which is all the descriptor store's index arithmetic
        // needs.
        final int scanSize = index == 0
                ? limit
                : (int) Math.min(MAX_SCAN_BATCH, Math.max(SCAN_BATCH, matchesToSkip + limit));

        try {
            List<ConversationDescriptor> conversationDescriptors;
            List<ConversationDescriptor> retConversationDescriptors = new LinkedList<>();
            // Agent display names, read once per agent version rather than once per row.
            Map<String, String> agentNames = new HashMap<>();
            String textFilter = filter;
            int descriptorPage = 0;
            long skippedMatches = 0;
            long scannedDescriptors = 0;
            long rejectedDescriptors = 0;
            int orphanedDescriptors = 0;
            boolean pageFull = false;

            do {
                conversationDescriptors = readConversationDescriptors(descriptorPage, scanSize, textFilter, restrictions);
                if (seesAllConversations && descriptorPage == 0 && !isNullOrEmpty(textFilter) && conversationDescriptors.isEmpty()
                        && searchMatchesNothing(textFilter, restrictions, onlyOwner)) {
                    // A search that matches no conversation at all lists everything
                    // instead — decided once, on the first descriptor page, so every
                    // result page of the listing agrees on which rows it is paging through.
                    // Only for a caller who sees every conversation: see searchMatchesNothing.
                    textFilter = null;
                    conversationDescriptors = readConversationDescriptors(descriptorPage, scanSize, null, restrictions);
                }

                // 1. What the descriptor alone decides — no conversation is read for a
                // row this rejects.
                List<ConversationDescriptor> candidates = new ArrayList<>();
                List<String> candidateIds = new ArrayList<>();
                for (var conversationDescriptor : conversationDescriptors) {
                    // The scan budget is checked per batch (the loop condition), never
                    // mid-batch: which rows of a batch are counted off for earlier pages —
                    // and so exempt from the budget — is only known after the batch's
                    // summary read, and stopping mid-batch would let the next batch start
                    // after rows nobody examined. A batch may therefore run past the
                    // budget by its own size; its foreign rows cost no conversation read, except
                    // those of an agent the caller reviews.
                    scannedDescriptors++;
                    String candidateId = recordedOwnerAdmits(conversationDescriptor, seesAllConversations, onlyOwner, withoutMembers,
                            agentId, maintained);
                    if (candidateId != null) {
                        candidates.add(conversationDescriptor);
                        candidateIds.add(candidateId);
                    } else {
                        rejectedDescriptors++;
                    }
                }

                // 2. One projected read for the page's candidates, instead of a full
                // conversation load per row.
                Set<String> unreadable = new HashSet<>();
                Map<String, ConversationListingSummary> summaries = readListingSummaries(candidateIds, unreadable);

                // For the rows that are somebody else's, which of their steps the caller
                // may review: one more projected read, and none for a caller who lists only
                // their own.
                Set<String> foreign = seesAllConversations ? Set.of() : foreignConversations(candidates, candidateIds, summaries);
                Map<String, ReviewScope> reviewScopes = foreign.isEmpty() || isNullOrEmpty(agentId)
                        ? Map.of()
                        : conversationAccessGuard.reviewScopes(agentId, foreign);

                // 3. What only the conversation decides, row by row in listing order.
                for (int i = 0; i < candidates.size(); i++) {
                    var conversationDescriptor = candidates.get(i);
                    var summary = summaries.get(candidateIds.get(i));
                    if (summary == null && unreadable.contains(candidateIds.get(i))) {
                        rejectedDescriptors++;
                        continue;
                    }
                    if (summary == null) {
                        // A descriptor whose conversation memory is gone is an orphan:
                        // there is no conversation to open, so it is not listed. 5.x left
                        // many of these behind, and once the v6 rename gives them an
                        // agentResource they would otherwise surface in by-agent listings.
                        orphanedDescriptors++;
                        rejectedDescriptors++;
                        continue;
                    }
                    if (!conversationAdmits(conversationDescriptor, summary, seesAllConversations, agentId, maintained, agentVersion,
                            conversationState, viewState)) {
                        rejectedDescriptors++;
                        continue;
                    }
                    if (foreign.contains(candidateIds.get(i))
                            && !showToReviewer(conversationDescriptor, reviewScopes.get(candidateIds.get(i)))) {
                        rejectedDescriptors++;
                        continue;
                    }

                    if (skippedMatches < matchesToSkip) {
                        // A result of an earlier page — counted off, and not charged
                        // against the scan budget.
                        skippedMatches++;
                        continue;
                    }

                    fillAgentName(conversationDescriptor, summary, agentNames);
                    retConversationDescriptors.add(conversationDescriptor);
                    if (retConversationDescriptors.size() >= limit) {
                        // Stop at `limit` exactly, mid-page: the rest of this descriptor
                        // page belongs to the next result page.
                        pageFull = true;
                        break;
                    }
                }

                if (descriptorPage < Integer.MAX_VALUE) {
                    descriptorPage++;
                } else {
                    break; // prevent integer overflow
                }
                // Bound the back-fill. A caller who sees only their own conversations has
                // the owner-scan budget; a caller who sees all of them is bounded by the
                // rows it rejected (maxRejectedScan), and reports reaching that bound
                // below rather than returning a short page as if it were the last.
            } while (!pageFull && !conversationDescriptors.isEmpty()
                    && (seesAllConversations
                            ? rejectedDescriptors < maxRejectedScan
                            : scannedDescriptors - skippedMatches < MAX_OWNER_SCAN));

            // A batch shorter than scanSize was the last one: nothing was left to read,
            // so a short page is the complete answer. A full one may have more behind it.
            if (seesAllConversations && !pageFull && conversationDescriptors.size() == scanSize
                    && rejectedDescriptors >= maxRejectedScan
                    // A full batch can be the very last one: look one batch ahead (descriptors
                    // only, no summary read) so a store that ends exactly here is not refused.
                    && !readConversationDescriptors(descriptorPage, scanSize, textFilter, restrictions).isEmpty()) {
                // More descriptors remain and the page is not full: the rows found are
                // not the whole page, and saying so is the only honest answer.
                meterRegistry.counter("eddi.conversations.listing.scan_bound_exceeded").increment();
                throw scanBoundExceeded(rejectedDescriptors, retConversationDescriptors.size(), limit);
            }

            // Observability: a non-admin listing that stopped on the scan budget with
            // fewer than `limit` results may have owned conversations beyond what was
            // scanned (the List return type can't signal that truncation to the
            // caller). Count it so a persistently-truncated user is not invisible.
            if (!seesAllConversations && retConversationDescriptors.size() < limit
                    && scannedDescriptors - skippedMatches >= MAX_OWNER_SCAN) {
                meterRegistry.counter("eddi.conversations.listing.owner_scan_exhausted").increment();
            }

            if (orphanedDescriptors > 0) {
                meterRegistry.counter("eddi.conversations.listing.orphaned_descriptors").increment(orphanedDescriptors);
                log.debug(format("Left %d orphaned conversation descriptor(s) out of the listing.", orphanedDescriptors));
            }

            return retConversationDescriptors;

        } catch (ResourceStoreException | ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public List<ConversationDescriptor> searchConversations(String query, Integer index, Integer limit) {
        PageBounds.require(index, limit);
        String text = ConversationTitles.requireValidSearchQuery(query);
        if (index == null) {
            index = 0;
        }
        if (limit == null || limit < 1) {
            limit = 20;
        }
        if ((long) index * limit > MAX_RESULT_OFFSET) {
            throw new BadRequestException(format("index * limit must not exceed %d. Search with more of the title instead.",
                    MAX_RESULT_OFFSET));
        }

        // "My conversations": the caller's own, for an administrator too. The owner is
        // an exact match in the query, so the page the store returns is a page of
        // results — no foreign row is read, so there is no owner-scan budget and no
        // back-fill as in the listing. A legacy descriptor that records no owner is
        // not searched: it predates titles (v5.1.6 started recording owners).
        // With authorization off there is no owner: every caller sees everything.
        final boolean authorizationEnabled = conversationAccessGuard.authorizationEnabled();
        final String caller = authorizationEnabled ? conversationAccessGuard.callerActor(null) : null;
        final boolean seesAllConversations = conversationAccessGuard.seesAllConversations();
        List<QueryFilters> restrictions = new ArrayList<>();
        if (caller != null) {
            restrictions.add(new QueryFilters(List.of(QueryFilter.exact(FIELD_USER_ID, caller))));
        } else if (authorizationEnabled) {
            // No named caller and authorization on: nobody to scope to, nothing to find.
            return List.of();
        }
        // Titles only — see IRestConversationStore#searchConversations for why.
        restrictions.add(new QueryFilters(List.of(new QueryFilter(ConversationDescriptor.FIELD_TITLE, new ContainsIgnoreCase(text)))));

        try {
            // A page of results is a page of rows that can be opened, so rows with no
            // readable memory (orphans) are counted out before the offset is applied:
            // descriptor batches are read until the page is full or the matches end,
            // and an empty page therefore always means "no more matches".
            final long toSkip = (long) index * limit;
            long skipped = 0;
            List<ConversationDescriptor> results = new ArrayList<>(limit);
            Map<String, String> agentNames = new HashMap<>();
            for (int descriptorPage = 0; results.size() < limit && (long) descriptorPage * limit <= MAX_RESULT_OFFSET; descriptorPage++) {
                List<ConversationDescriptor> matches = conversationDescriptorStore.readDescriptors(DESCRIPTOR_TYPE, null, descriptorPage, limit,
                        false, restrictions);
                List<ConversationDescriptor> candidates = new ArrayList<>();
                List<String> candidateIds = new ArrayList<>();
                for (var descriptor : matches) {
                    // The query is the scope; this is the authority, as in the listing — a
                    // row that is not the caller's is never returned, whatever the store did.
                    if (caller != null && !caller.equals(descriptor.getUserId())) {
                        continue;
                    }
                    String id = searchableConversationId(descriptor);
                    if (id == null) {
                        continue;
                    }
                    candidates.add(descriptor);
                    candidateIds.add(id);
                }

                Set<String> unreadable = new HashSet<>();
                Map<String, ConversationListingSummary> summaries = readListingSummaries(candidateIds, unreadable);
                for (int i = 0; i < candidates.size() && results.size() < limit; i++) {
                    var summary = summaries.get(candidateIds.get(i));
                    // No memory: an orphan (or unreadable) — nothing to open, so not listed.
                    if (summary == null) {
                        continue;
                    }
                    var descriptor = candidates.get(i);
                    if (!conversationAdmits(descriptor, summary, seesAllConversations, null, null, null, null, null)) {
                        continue;
                    }
                    if (skipped < toSkip) {
                        skipped++;
                        continue;
                    }
                    fillAgentName(descriptor, summary, agentNames);
                    results.add(descriptor);
                }
                if (matches.size() < limit) {
                    break;
                }
            }
            return results;
        } catch (ResourceStoreException | ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * The ids of the conversations in {@code state}, read off the memory store's
     * state index - or {@code null} when the listing has to filter the state row by
     * row instead: more than {@link #MAX_STATE_ID_SET} conversations are in it, or
     * the read failed. Either way nothing is left out: {@code null} only means the
     * descriptor query is not narrowed.
     * <p>
     * The set is read once, before the first descriptor page, so every batch of the
     * listing pages through the same rows. A conversation that enters the state
     * after that read is not on this listing, as with any listing read while
     * conversations change; one that leaves it is rejected by the per-row check,
     * which reads the state again.
     */
    private List<String> idsInState(ConversationState state) {
        try {
            List<String> ids = conversationMemoryStore.findConversationIdsByState(state, maxStateIdSet + 1);
            if (ids == null || ids.size() > maxStateIdSet) {
                return null;
            }
            return ids;
        } catch (Exception e) {
            log.warn(format("Could not read the conversations in state %s; filtering the listing row by row: %s", state,
                    sanitize(e.getMessage())));
            return null;
        }
    }

    /**
     * The conversation id a search match names, or {@code null} for a row that
     * cannot be opened: no resource, or one that does not parse. A corrupt row
     * costs only itself, never the page.
     */
    private static String searchableConversationId(ConversationDescriptor descriptor) {
        if (descriptor.getResource() == null) {
            return null;
        }
        try {
            var resourceId = extractResourceId(descriptor.getResource());
            return resourceId == null ? null : resourceId.getId();
        } catch (IllegalArgumentException e) {
            log.warn(format("Skipping a search match with an unparsable resource (%s)", descriptor.getResource()));
            return null;
        }
    }

    /**
     * The 422 a listing answers when it rejected {@link #MAX_REJECTED_SCAN}
     * descriptors without filling its page - explicit, so neither a client nor an
     * agent mistakes the rows found so far for the complete page.
     */
    static WebApplicationException scanBoundExceeded(long rejected, int found, int limit) {
        String message = format("The listing examined and rejected %d conversations without filling the page (%d of %d found) "
                + "and stopped there: more conversations remain unexamined, so a shorter page would not be the complete "
                + "answer. Narrow the listing with agentId, agentVersion or filter, or ask for a shallower page.", rejected, found,
                limit);
        return new WebApplicationException(Response.status(422)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(ErrorResponses.body(SCAN_BOUND_EXCEEDED, message))
                .build());
    }

    /**
     * The checks the descriptor alone can make: it names a conversation, it records
     * {@code onlyOwner} as its owner when the listing asked for the caller's own
     * ({@code mine}), and — for a non-admin — the owner it records is the caller,
     * or the caller maintains its agent (which of its turns they may review, if
     * any, is decided once the conversations are read). Every conversation since
     * v5.1.6 records its owner on the descriptor, so a foreign row is rejected here
     * without its conversation ever being read; a legacy row with no recorded owner
     * is decided in {@link #conversationAdmits}, once the conversation supplies its
     * owner. A fully unowned (null both ways) conversation is listed to
     * administrators only, matching ConversationAccessGuard.
     *
     * @return the conversation's id, or {@code null} when the row is not listed
     */
    private String recordedOwnerAdmits(ConversationDescriptor conversationDescriptor, boolean seesAllConversations, String onlyOwner,
                                       boolean withoutMembers, String agentId, Map<String, Boolean> maintained) {
        try {
            URI resourceUri = conversationDescriptor.getResource();
            var conversationResourceId = extractResourceId(resourceUri);
            if (conversationResourceId == null || conversationResourceId.getId() == null) {
                log.warn(format("conversationResourceId was null, this should never happen. (%s)", resourceUri));
                return null;
            }

            if (withoutMembers && !isNullOrEmpty(conversationDescriptor.getGroupConversationId())) {
                return null;
            }

            String recordedOwner = conversationDescriptor.getUserId();
            if (onlyOwner != null && !onlyOwner.equals(recordedOwner)) {
                return null;
            }
            if (!seesAllConversations && !recordsNoOwner(recordedOwner)
                    && !conversationAccessGuard.canAccessConversation(recordedOwner)
                    && !maintains(conversationDescriptor.getAgentResource(), agentId, maintained)) {
                return null;
            }
            return conversationResourceId.getId();
        } catch (Exception e) {
            // Skip individual corrupted descriptors gracefully
            log.debug(format("Skipping descriptor due to error: %s", sanitize(e.getMessage())));
            return null;
        }
    }

    /**
     * The listing fields of a page's candidates, in one read. If that read fails,
     * the ids are read one at a time, so one conversation the store cannot read
     * costs only its own row — not the page, and not the listing. Such an id is
     * added to {@code unreadable}, so it is not mistaken for an orphan.
     */
    private Map<String, ConversationListingSummary> readListingSummaries(List<String> conversationIds, Set<String> unreadable) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        try {
            return conversationMemoryStore.loadListingSummaries(conversationIds);
        } catch (Exception batchFailure) {
            Map<String, ConversationListingSummary> summaries = new HashMap<>();
            for (String conversationId : conversationIds) {
                try {
                    summaries.putAll(conversationMemoryStore.loadListingSummaries(List.of(conversationId)));
                } catch (Exception e) {
                    unreadable.add(conversationId);
                    log.warn(format("Skipping descriptor due to error: %s", sanitize(e.getMessage())));
                }
            }
            return summaries;
        }
    }

    /**
     * Fills the descriptor from its conversation and makes the checks only the
     * conversation can answer: the owner of a legacy descriptor that records none,
     * the agent of one that names none, and the conversation's state — which lives
     * in the conversation, not on the descriptor, so it cannot be pushed into the
     * query. The agent and view-state checks repeat what the query already narrowed
     * to; they stay the authority.
     */
    private boolean conversationAdmits(ConversationDescriptor conversationDescriptor, ConversationListingSummary summary,
                                       boolean seesAllConversations, String agentId, Map<String, Boolean> maintained, Integer agentVersion,
                                       ConversationState conversationState, ConversationDescriptor.ViewState viewState) {
        try {
            boolean ownerRecorded = !recordsNoOwner(conversationDescriptor.getUserId());
            if (!ownerRecorded) {
                // fallback for older conversations pre v5.1.6
                conversationDescriptor.setUserId(summary.userId());
            }
            conversationDescriptor.setEnvironment(summary.environment());
            conversationDescriptor.setConversationStepSize(summary.conversationStepCount());
            conversationDescriptor.setConversationState(summary.conversationState());
            if (conversationDescriptor.getAgentResource() == null && !isNullOrEmpty(summary.agentId())) {
                // A descriptor an earlier 6.x rewrote without its v5 botResource (see
                // V6RenameMigration's backfill) names no agent; the conversation does.
                // Without this it is missing from every per-agent listing.
                conversationDescriptor.setAgentResource(summary.agentVersion() == null
                        ? createURI(IRestAgentStore.resourceURI, summary.agentId())
                        : createURI(IRestAgentStore.resourceURI, summary.agentId(), IRestAgentStore.versionQueryParam,
                                summary.agentVersion()));
            }

            // Legacy safety net: the descriptor recorded no owner; the conversation
            // has now supplied it (pre-v5.1.6 fallback), so check it — the same way
            // as for a recorded owner: the caller's own, or one whose agent
            // they maintain (supplied above from the conversation when the
            // descriptor named none).
            if (!seesAllConversations && !ownerRecorded
                    && !conversationAccessGuard.canAccessConversation(conversationDescriptor.getUserId())
                    && !maintains(conversationDescriptor.getAgentResource(), agentId, maintained)) {
                return false;
            }

            // Agent filtering uses the agentResource URI (which contains
            // the agent's ID), NOT the conversation's resource URI.
            if (!isNullOrEmpty(agentId)) {
                URI agentResourceUri = conversationDescriptor.getAgentResource();
                var agentResourceId = agentResourceUri != null ? extractResourceId(agentResourceUri) : null;
                if (agentResourceId == null || !agentId.equals(agentResourceId.getId())) {
                    return false;
                }

                if (!isNullOrEmpty(agentVersion) && !agentVersion.equals(agentResourceId.getVersion())) {
                    return false;
                }
            }

            if (!isNullOrEmpty(conversationState) && !conversationState.equals(conversationDescriptor.getConversationState())) {
                return false;
            }

            return isNullOrEmpty(viewState) || viewState.equals(conversationDescriptor.getViewState());
        } catch (Exception e) {
            // Skip individual corrupted descriptors gracefully
            log.debug(format("Skipping descriptor due to error: %s", sanitize(e.getMessage())));
            return false;
        }
    }

    /**
     * Names the agent of a returned row whose descriptor carries no agent name —
     * only rows that are returned, and each agent version once per listing.
     */
    private void fillAgentName(ConversationDescriptor conversationDescriptor, ConversationListingSummary summary,
                               Map<String, String> agentNames) {
        if (!isNullOrEmpty(conversationDescriptor.getAgentName()) || isNullOrEmpty(summary.agentId())) {
            return;
        }
        String key = summary.agentId() + "?version=" + summary.agentVersion();
        String agentName = agentNames.computeIfAbsent(key, ignored -> {
            try {
                String name = documentDescriptorStore.readDescriptor(summary.agentId(), summary.agentVersion()).getName();
                return name == null ? "" : name;
            } catch (Exception e) {
                log.warn(format("Resource referenced in descriptor does not exist (anymore) [%s, %s]. Ignoring this resource.",
                        sanitize(summary.agentId()), summary.agentVersion()));
                return "";
            }
        });
        if (!agentName.isEmpty()) {
            conversationDescriptor.setAgentName(agentName);
        }
    }

    /**
     * The listing filters that are plain descriptor fields, as query groups — so
     * the descriptor store pages through candidates rather than through every
     * conversation. Each group admits a superset of what
     * {@link #conversationAdmits} accepts, never less: that check still runs on
     * every row and stays the authority.
     * <ul>
     * <li><b>Agent</b> — the descriptor names this agent, or names no agent at all:
     * a descriptor an earlier 6.x rewrote without its agent gets it from the
     * conversation in {@link #conversationAdmits}. With a version, the version too,
     * when the descriptor's agentResource carries one.</li>
     * <li><b>Owner</b> (non-admins) — the caller, or no recorded owner (a
     * pre-v5.1.6 conversation, whose owner comes from its memory). When an agent is
     * named, pushed only for a caller who does not maintain it: a maintainer may
     * review conversations they do not own (see {@link #maintains}), and the agent
     * group narrows the query instead. With {@code onlyOwner} ({@code mine}) it is
     * that owner exactly, for every caller and with or without an agent.</li>
     * <li><b>Group members</b> ({@code excludeGroupMembers}) — no recorded
     * {@code groupConversationId}.</li>
     * <li><b>View state</b> — equality; a descriptor without one never
     * matched.</li>
     * </ul>
     * The conversation state is not here: it lives in the conversation memory, not
     * on the descriptor, and is pushed into the query as a set of ids
     * ({@link #idsInState}).
     */
    private List<QueryFilters> listingRestrictions(boolean seesAllConversations, String onlyOwner, boolean withoutMembers,
                                                   String agentId, Integer agentVersion, ConversationDescriptor.ViewState viewState) {
        List<QueryFilters> restrictions = new LinkedList<>();
        if (!isNullOrEmpty(agentId)) {
            // With a version, the descriptor names that version: agentResource is
            // ".../agents/<id>?version=<n>". One whose URI carries no version is left
            // to the per-row check, like one that names no agent.
            String agentPattern = isNullOrEmpty(agentVersion)
                    ? "/" + escapeRegex(agentId) + "(\\?|$)"
                    : "/" + escapeRegex(agentId) + "(\\?(.*&)?version=" + agentVersion + "(&|$)|$)";
            restrictions.add(new QueryFilters(QueryFilters.ConnectingType.OR, List.of(
                    new QueryFilter(FIELD_AGENT_RESOURCE, agentPattern),
                    new QueryFilter(FIELD_AGENT_RESOURCE, new NotMatching(NOT_BLANK)))));
        }
        if (onlyOwner != null || isNullOrEmpty(agentId)) {
            restrictions.addAll(ownerScope(seesAllConversations, onlyOwner));
        } else if (!seesAllConversations && !conversationAccessGuard.mayReviewAgent(agentId)) {
            // A caller who cannot review this agent lists only their own
            // conversations, so the query says so. Without it, the first page held
            // every owner's matches: a search matching only somebody else's
            // conversation came back empty (rows rejected one by one), while one
            // matching nobody's fell back to the unfiltered listing — an existence
            // oracle over other users' ids and conversation ids.
            restrictions.addAll(ownerScope(false, null));
        }
        if (withoutMembers) {
            restrictions.add(new QueryFilters(List.of(new QueryFilter(FIELD_GROUP_CONVERSATION_ID, new NotMatching(NOT_BLANK)))));
        }
        if (viewState != null) {
            restrictions.add(new QueryFilters(List.of(QueryFilter.exact(FIELD_VIEW_STATE, viewState.name()))));
        }
        return restrictions;
    }

    /**
     * Whether the search finds no conversation at all — the only case in which the
     * listing drops it and lists everything. Asked only for a caller who sees every
     * conversation (an administrator, or any caller with authorization off). The
     * listing's own filters are pushed into its query, so its first page also comes
     * back empty when the search does match, only outside them ("Billing" within
     * another agent's conversations); that listing is empty, as it was before the
     * filters moved into the query. With {@code mine} the check is confined to that
     * owner's conversations.
     * <p>
     * Every other caller never falls back: a search that finds nothing they may be
     * listed returns an empty page. Deciding "matches nothing" for them meant
     * looking at rows they may not see — first the whole store, then the legacy
     * rows whose owner only their memory names, then a bounded scan of the rows the
     * listing would reject — and each time whether the listing came back empty or
     * unfiltered told them whether such a row matched: an existence oracle over
     * other users' and other agents' conversations. Any capped scan leaves one
     * (enough rejected matches ahead of an admitted one), so the fallback is gone
     * for them instead.
     */
    private boolean searchMatchesNothing(String textFilter, List<QueryFilters> restrictions, String onlyOwner)
            throws ResourceStoreException, ResourceNotFoundException {
        if (restrictions.isEmpty()) {
            return true;
        }
        return readConversationDescriptors(0, 1, textFilter, ownerScope(true, onlyOwner)).isEmpty();
    }

    /**
     * Whether a descriptor's {@code userId} records no owner: null, empty or only
     * whitespace. The one definition of a legacy row, shared by the owner query
     * (which matches a userId without a non-whitespace character,
     * {@link #NOT_BLANK}) and the per-row checks. Two definitions let a
     * whitespace-only owner be legacy to the query and owned to the checks.
     */
    static boolean recordsNoOwner(String userId) {
        return userId == null || userId.isBlank();
    }

    /**
     * The conversations a caller may list regardless of any listing filter: their
     * own, plus the legacy ones that record no owner (their owner is decided per
     * row from memory). Empty — everything — for a caller who sees all. With
     * {@code onlyOwner} ({@code mine}), exactly that owner's, whoever the caller
     * is.
     */
    private List<QueryFilters> ownerScope(boolean seesAllConversations, String onlyOwner) {
        if (onlyOwner != null) {
            return List.of(new QueryFilters(List.of(QueryFilter.exact(FIELD_USER_ID, onlyOwner))));
        }
        if (seesAllConversations) {
            return List.of();
        }
        String caller = conversationAccessGuard.callerActor(null);
        if (caller == null) {
            return List.of();
        }
        return List.of(new QueryFilters(QueryFilters.ConnectingType.OR, List.of(
                QueryFilter.exact(FIELD_USER_ID, caller),
                new QueryFilter(FIELD_USER_ID, new NotMatching(NOT_BLANK)))));
    }

    private List<ConversationDescriptor> readConversationDescriptors(Integer index, Integer limit, String filter,
                                                                     List<QueryFilters> restrictions)
            throws ResourceStoreException, ResourceNotFoundException {

        return conversationDescriptorStore.readDescriptors(DESCRIPTOR_TYPE, filter, index, limit, false, restrictions);
    }

    /**
     * Whether a conversation the caller does not own may still be a candidate
     * because they maintain its agent and a version of it has review enabled. Only
     * when the listing asks for one agent: a reviewer browsing "all conversations"
     * would otherwise have every agent's access checked for every row of the store.
     * It is listed only if one of its steps is open to review —
     * {@link #showToReviewer}.
     */
    private boolean maintains(URI agentResource, String agentIdFilter, Map<String, Boolean> cache) {
        if (isNullOrEmpty(agentIdFilter) || agentResource == null) {
            return false;
        }
        var resourceId = extractResourceId(agentResource);
        if (resourceId == null || !agentIdFilter.equals(resourceId.getId())) {
            return false;
        }
        return cache.computeIfAbsent(agentIdFilter, conversationAccessGuard::mayReviewAgent);
    }

    /**
     * The candidates whose owner — the descriptor's, or for a legacy one the
     * conversation's — is not the caller.
     */
    private Set<String> foreignConversations(List<ConversationDescriptor> candidates, List<String> candidateIds,
                                             Map<String, ConversationListingSummary> summaries) {
        Set<String> foreign = new HashSet<>();
        for (int i = 0; i < candidates.size(); i++) {
            var summary = summaries.get(candidateIds.get(i));
            String recordedOwner = candidates.get(i).getUserId();
            String owner = !recordsNoOwner(recordedOwner) || summary == null ? recordedOwner : summary.userId();
            if (!conversationAccessGuard.canAccessConversation(owner)) {
                foreign.add(candidateIds.get(i));
            }
        }
        return foreign;
    }

    /**
     * Whether somebody else's conversation is listed to a reviewer, and if so with
     * what: a row whose conversation also has steps the reviewer may not read loses
     * its title, which is written from the conversation, and counts only the steps
     * they can open.
     */
    private static boolean showToReviewer(ConversationDescriptor conversationDescriptor, ReviewScope scope) {
        if (scope == null) {
            return false;
        }
        if (!scope.complete()) {
            conversationDescriptor.setTitle(null);
            conversationDescriptor.setTitleSource(null);
            conversationDescriptor.setConversationStepSize(scope.stepIndexes().size());
        }
        return true;
    }

    @Override
    public ConversationMemorySnapshot readRawConversationLog(String conversationId) {
        checkNotNull(conversationId, "conversationId");
        // Owner-or-admin, the same gate RestAgentEngine/RestAttachmentUpload apply.
        // Without it any authenticated caller could read any conversation by id — the
        // raw surface returns the full memory document, properties included. NOT
        // opened to conversation review: those properties include the person's
        // long-term memory, facts from other conversations and other agents, which a
        // maintainer reviewing this agent has no business reading. Reviewers read the
        // simple log below, which shows them the dialogue only.
        conversationAccessGuard.requireConversationOwner(conversationId);

        try {
            // Redact the pause machinery before returning: the pending tool-call batch
            // goes down to names-only, and a revision candidate (onRejection: REVISE)
            // loses its frozen request. This raw-read surface must NOT leak the
            // unredacted tool arguments, the frozen LLM transcript of a paused
            // conversation or the compiled system prompt — see
            // redactRawPendingToolCallsForRead, its single redaction point.
            // requireSnapshot, not the raw load: a missing conversation returned null
            // here, which JAX-RS renders as 204 No Content — indistinguishable from a
            // conversation that exists and happens to be empty.
            var snapshot = redactRawPendingToolCallsForRead(requireSnapshot(conversationId));
            // Which vault references the agent uses, and the compiled system prompt
            // (audit:compiled_prompt, which a paused turn still holds): the agent's
            // configuration, so for its administrators and the editors who may view it.
            // An owner who only chats reads neither, also with workspaces off. The errors
            // before stripAuditData, which removes the record strip() judges entries by.
            if (!ConfigurationDetailAudience.of(identity, resourceAccessGuard).sees(snapshot.getAgentId())) {
                RestrictedTaskErrors.strip(snapshot);
                ConversationMemoryUtilities.stripAuditData(snapshot);
            }
            return snapshot;
        } catch (ResourceStoreException | ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    @Override
    public SimpleConversationMemorySnapshot readSimpleConversationLog(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                                      List<String> returningFields) {
        checkNotNull(conversationId, "conversationId");
        checkNotNull(returnDetailed, "returnDetailed");
        checkNotNull(returnCurrentStepOnly, "returnCurrentStepOnly");
        var access = conversationAccessGuard.requireConversationRead(conversationId);
        boolean review = access != null && access.review();

        try {
            // A reviewing maintainer sees what was said, not what EDDI holds about the
            // person: no detailed view (model traces, raw tool data), and none of the
            // conversation's properties, which carry the user's long-term memory. And of
            // what was said, only the turns that ran on a version with review enabled: cut
            // before the projection, so nothing it derives (error, cost, the current step)
            // comes from a withheld turn.
            var stored = requireSnapshot(conversationId);
            ReviewScope scope = review ? conversationAccessGuard.retainReviewableSteps(stored) : null;
            var snapshot = convertSimpleConversationMemory(stored, review ? false : returnDetailed,
                    returnCurrentStepOnly);
            if (review) {
                snapshot.setConversationProperties(null);
                if (scope != null && !scope.complete()) {
                    // The lists are shorter than the conversation: say where each step stood,
                    // or a rating of step 7 would be read as one of the seventh step shown.
                    List<Integer> indexes = scope.stepIndexes();
                    snapshot.setReviewedStepIndexes(returnCurrentStepOnly ? List.of(indexes.getLast()) : indexes);
                    snapshot.setWithheldStepCount(scope.withheld());
                }
            }
            return ConfigurationDetailAudience.of(identity, resourceAccessGuard).render(snapshot);

        } catch (ResourceStoreException | ResourceNotFoundException e) {
            throw sneakyThrow(e);
        }
    }

    /**
     * The snapshot, or a 404 — never a {@code null} for the caller to dereference.
     *
     * <p>
     * {@code loadConversationMemorySnapshot} answers {@code null} for a
     * conversation that is not there, and the read paths went straight on to call
     * {@code getEnvironment()} on it. So a deleted or mistyped conversation id
     * produced a {@link NullPointerException}, which reached the client as
     * {@code 500 Internal Server Error} plus an error id — from endpoints whose own
     * {@code @APIResponse} promised a 404, and which the troubleshooting
     * documentation tells people to call precisely when something has already gone
     * wrong.
     * </p>
     *
     * <p>
     * Throws the checked {@code ResourceNotFoundException} rather than
     * {@code ConversationNotFoundException}, which {@code ConversationService}'s
     * twin uses: both read endpoints here already declare it on
     * {@link IRestConversationStore}, so this is the contract they publish. Both
     * map to 404.
     * </p>
     */
    private ConversationMemorySnapshot requireSnapshot(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {
        var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        if (snapshot == null) {
            throw new ResourceNotFoundException(
                    String.format("No conversation found! (conversationId=%s)", sanitize(conversationId)));
        }
        return snapshot;
    }

    @Override
    public ConversationDescriptor patchConversation(String conversationId, ConversationPatch patch)
            throws ResourceStoreException, ResourceNotFoundException {
        checkNotNull(conversationId, "conversationId");
        // A write, so the strict owner check of the delete path: the owner or an admin,
        // never a reviewer, and a legacy descriptor's owner resolved from its memory.
        conversationAccessGuard.requireConversationOwnerStrict(conversationId, id -> {
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(id);
            return snapshot != null ? snapshot.getUserId() : null;
        });
        if (patch == null || patch.title() == null && patch.pinned() == null) {
            throw new BadRequestException("Give a title, a pinned flag, or both");
        }
        String title = patch.title() == null ? null : ConversationTitles.requireValidOwnerTitle(patch.title());
        // Only the live descriptor: a soft-deleted conversation has none, and is not
        // renamed through its archived copy.
        if (!conversationDescriptorStore.writeOwnerEdit(conversationId, title, patch.pinned())) {
            throw new NotFoundException(format("No conversation found! (conversationId=%s)", sanitize(conversationId)));
        }
        return conversationDescriptorStore.readDescriptor(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
    }

    @Override
    public void deleteConversationLog(String conversationId, Boolean deletePermanently)
            throws ResourceStoreException, ResourceNotFoundException {
        checkNotNull(conversationId, "conversationId");
        // Deletion is irreversible, so the gate runs before anything is touched —
        // the soft-delete path included, which still removes the conversation from
        // every listing. Strict variant: a legacy conversation with no recorded
        // owner is refused to a non-admin here, rather than deletable by any token.
        // A pre-v5.1.6 descriptor without a userId resolves its owner from the
        // snapshot (the same fallback the listing uses), so
        // the recorded owner can still delete their own legacy conversation.
        if (deletePermanently) {
            // The delete itself lives outside the REST layer, so this resource exposes
            // no unchecked purge.
            conversationAccessGuard.requireConversationOwnerForPermanentDelete(conversationId);
            purgeService().purge(conversationId);
        } else {
            conversationAccessGuard.requireConversationOwnerStrict(conversationId, id -> {
                var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(id);
                return snapshot != null ? snapshot.getUserId() : null;
            });
            softDelete(conversationId);
        }
    }

    /**
     * Ends the conversation and retires its descriptor, so the conversation
     * disappears from every listing while its memory snapshot and attachments stay
     * on the server.
     *
     * <p>
     * This branch used to do <em>nothing at all</em>. A comment claimed a
     * {@code DocumentDescriptorInterceptor} would mark the descriptor deleted
     * "regardless of whether it has been permanently deleted or not", but no such
     * interceptor exists anywhere in the code base — so {@code DELETE
     * /conversationstore/conversations/{id}} (whose {@code deletePermanently}
     * defaults to {@code false}) answered 204 and left the row untouched, still
     * {@code "deleted": false} and still listed. The Manager's delete dialog
     * describes exactly the behaviour implemented here and then reports
     * "Conversation deleted", so the honest-looking answer was the wrong one: users
     * saw a success toast next to a conversation that was still there.
     * </p>
     *
     * <p>
     * {@code deleteDescriptor} archives the descriptor into its history collection
     * with {@code deleted=true} and drops the live row, which is what the
     * {@code includeDeleted=false} listings filter on. The snapshot itself is
     * deliberately kept — that is the whole distinction from the permanent path,
     * and it is what lets the retention sweep and GDPR erasure still find the data.
     * </p>
     *
     * <p>
     * The conversation is <strong>ended first</strong>. A deleted conversation left
     * READY stayed drivable — {@code POST /agents/{id}} still ran turns on it — and
     * stayed in {@code getActiveConversations}, whose descriptor read then failed
     * and broke undeploy-with-end for the whole agent. Ending goes through
     * {@link IConversationService#endConversation(String, String)}, so a paused
     * conversation's approval is resolved (timer disarmed, bookmark cleared,
     * cancellation audited) and an in-flight turn is told not to write back.
     * </p>
     */
    private void softDelete(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        var state = conversationMemoryStore.getConversationState(conversationId);
        if (state != null && state != ConversationState.ENDED) {
            conversationService.endConversation(conversationId, conversationAccessGuard.callerActor(DELETE_ACTOR));
            markDescriptorEnded(conversationId);
        }
        try {
            conversationDescriptorStore.deleteDescriptor(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
            log.info(format("Conversation has been deleted (conversationId=%s)", sanitize(conversationId)));
        } catch (ResourceModifiedException e) {
            // The descriptor moved under us — surface it rather than reporting a
            // deletion that did not happen.
            throw new ResourceStoreException(
                    format("Could not delete conversation %s: its descriptor was modified concurrently", sanitize(conversationId)), e);
        }
    }

    /**
     * Records ENDED on the live descriptor, if there is one. A conversation whose
     * descriptor was already retired (soft-deleted) or never written is ended on
     * its snapshot alone — that is not an error for a bulk end.
     */
    private void markDescriptorEnded(String conversationId) {
        // A single field update: a whole-descriptor rewrite here could undo an owner's
        // rename or pin made between its read and its write.
        if (!conversationDescriptorStore.markEnded(conversationId)) {
            log.debug(format("No live descriptor to mark ENDED for conversation %s", sanitize(conversationId)));
        }
    }

    /**
     * The ended-conversation retention sweep; {@link ConversationRetentionJobs}
     * fires it.
     */
    public void deleteEndedConversationsOlderThanXDays() {
        if (deleteEndedConversationsOnceOlderThanDays == null || deleteEndedConversationsOnceOlderThanDays < MIN_RETENTION_DAYS) {
            log.debugf("Ended-conversation retention sweep disabled (deleteEndedConversationsOnceOlderThanDays < %d)", MIN_RETENTION_DAYS);
            return;
        }

        if (retentionHeldForV5Migration()) {
            runtime.submitCallable(() -> {
                try {
                    long eligible = countEndedConversationsOlderThan(deleteEndedConversationsOnceOlderThanDays);
                    log.warnf("Ended-conversation retention sweep held: this database comes from EDDI 5, which kept ended "
                            + "conversations for ever. With deleteEndedConversationsOnceOlderThanDays=%d the sweep would "
                            + "permanently delete %d ended conversation(s). It deletes nothing until you decide: keep them with "
                            + "EDDI_CONVERSATIONS_DELETEENDEDCONVERSATIONSONCEOLDERTHANDAYS=-1, or let the retention apply with "
                            + "EDDI_MIGRATION_V6_RENAME_RETENTION_CONFIRMED=true.", deleteEndedConversationsOnceOlderThanDays, eligible);
                } catch (Exception e) {
                    log.warnf("Ended-conversation retention sweep held for a database from EDDI 5; could not count what it would "
                            + "delete: %s", e.toString());
                }
                return null;
            }, ThreadContext.getResources());
            return;
        }

        runtime.submitCallable(() -> {
            try {
                var amountOfEndedConversations = permanentlyDeleteEndedConversationLogs(deleteEndedConversationsOnceOlderThanDays);

                if (amountOfEndedConversations > 0) {
                    log.info(format("Successfully deleted %s conversations, which were older than %s days", amountOfEndedConversations,
                            deleteEndedConversationsOnceOlderThanDays));
                }
            } catch (ResourceStoreException | ResourceNotFoundException e) {
                log.error(e.getLocalizedMessage(), e);
            }
            return null;
        }, ThreadContext.getResources());
    }

    /**
     * Whether the retention sweep must delete nothing because the database comes
     * from EDDI 5 and the operator has not confirmed 6.x's retention.
     *
     * <p>
     * EDDI 5 shipped {@code deleteEndedConversationsOnceOlderThanDays=-1}; 6.x
     * ships 365, and this sweep has no initial delay. So the first boot on 6.x
     * permanently deleted every ended conversation older than a year, before anyone
     * had a chance to notice the default had changed. A hold that lasted only for
     * the process that migrated was not enough: a second replica, or the same pod
     * rescheduled minutes later, is a boot nobody decided on. The hold therefore
     * lasts until {@code eddi.migration.v6-rename.retention-confirmed=true} (or the
     * retention is switched off with -1); see
     * {@link V6RenameMigration#holdsRetention()}.
     * </p>
     */
    boolean retentionHeldForV5Migration() {
        if (retentionConfirmed || v6RenameMigrationInstance == null || !v6RenameMigrationInstance.isResolvable()) {
            return false;
        }
        return v6RenameMigrationInstance.get().holdsRetention();
    }

    /**
     * How many ended conversations with a live descriptor were last modified before
     * the retention cut-off — what the sweep would delete, give or take the
     * soft-deleted ones it ages on their archived descriptor.
     */
    long countEndedConversationsOlderThan(int days) throws ResourceStoreException {
        var cutOff = Date.from(Instant.now().minus(Duration.ofDays(days)));
        long eligible = 0;
        for (var conversationId : conversationMemoryStore.getEndedConversationIds()) {
            try {
                var descriptor = documentDescriptorStore.readDescriptor(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
                if (descriptor != null && descriptor.getLastModifiedOn() != null && descriptor.getLastModifiedOn().before(cutOff)) {
                    eligible++;
                }
            } catch (ResourceNotFoundException e) {
                // no live descriptor: not counted
            }
        }
        return eligible;
    }

    /**
     * The user-memory retention sweep; {@link ConversationRetentionJobs} fires it.
     */
    void cleanupOldUserMemories() {
        if (deleteMemoriesOlderThanDays == null || deleteMemoriesOlderThanDays <= 0) {
            return; // Disabled
        }

        runtime.submitCallable(() -> {
            try {
                long deleted = userMemoryStore.deleteOlderThan(deleteMemoriesOlderThanDays);
                if (deleted > 0) {
                    log.infof("User memory retention: deleted %d entries older than %d days",
                            deleted, deleteMemoriesOlderThanDays);
                }
            } catch (Exception e) {
                log.error("User memory retention cleanup failed", e);
            }
            return null;
        }, ThreadContext.getResources());
    }

    @Override
    public Integer permanentlyDeleteEndedConversationLogs(Integer deleteOlderThanDays)
            throws ResourceStoreException, ResourceNotFoundException {

        if (deleteOlderThanDays == null || deleteOlderThanDays < MIN_RETENTION_DAYS) {
            throw new BadRequestException(
                    "deleteOlderThanDays must be at least " + MIN_RETENTION_DAYS
                            + " — a smaller value would permanently delete every ended conversation in the deployment");
        }

        int amountOfEndedConversations = 0;
        var deleteOlderThanThisDate = Date.from(Instant.now().minus(Duration.ofDays(deleteOlderThanDays)));
        var endedConversationIds = conversationMemoryStore.getEndedConversationIds();

        // First decide what goes, then give all of it the erasure guarantee in one
        // pass — one tombstone write and one drain barrier on every node, then the
        // delete and verification of each conversation's async-written rows (alert
        // events) — and only then delete. A conversation the guarantee could not be
        // given for is kept, whole, for the next run, as a failed vault or dependent
        // delete keeps it below. (An orphaned snapshot has no age to go by, so "ended
        // long ago, nothing can still be queued" would not cover it.)
        Map<String, ArchiveRetention> toDelete = new LinkedHashMap<>();
        for (var endedConversationId : endedConversationIds) {
            try {
                var descriptor = documentDescriptorStore.readDescriptor(endedConversationId, CONVERSATION_DESCRIPTOR_VERSION);
                if (descriptor.getLastModifiedOn().before(deleteOlderThanThisDate)) {
                    toDelete.put(endedConversationId, null);
                }
            } catch (ResourceNotFoundException e) {
                // No live descriptor. A soft-deleted conversation still has its
                // archived one and ages out on the same schedule as everything else —
                // soft delete now ends the conversation, so without this every
                // soft-deleted conversation would be purged on the very next sweep,
                // however recently it was active. Only a snapshot with no descriptor
                // at all (live or archived) is an orphan to remove straight away.
                var archive = archiveRetention(endedConversationId, deleteOlderThanThisDate);
                if (archive != ArchiveRetention.WITHIN_RETENTION) {
                    toDelete.put(endedConversationId, archive);
                }
            }
        }
        Map<String, String> notErased = purgeService().eraseAsyncWrittenData(toDelete.keySet());

        for (var entry : toDelete.entrySet()) {
            var endedConversationId = entry.getKey();
            if (notErased.containsKey(endedConversationId)) {
                continue; // kept for the next run; the reason was logged
            }
            var archive = entry.getValue();
            if (archive == null) {
                if (!deleteAutoVaultedSecretsForConversation(endedConversationId)) {
                    continue; // kept, with its secret references, for the next run
                }
                // The dependent data before anything that makes the conversation
                // findable: the descriptors and the snapshot are what the next run
                // (and a user erasure) find it by, so a failed delete keeps them.
                if (!deleteDependentDataForConversation(endedConversationId)) {
                    continue;
                }
                deleteChannelMappingsForConversation(endedConversationId);
                documentDescriptorStore.deleteAllDescriptor(endedConversationId, ChangeKind.NONE); // a conversation, not configuration
                conversationDescriptorStore.deleteAllDescriptor(endedConversationId);
                conversationMemoryStore.deleteConversationMemorySnapshot(endedConversationId);
                amountOfEndedConversations++;
            } else {
                // The vault slots go first: the snapshot about to be deleted holds the
                // only references to them.
                if (!deleteAutoVaultedSecretsForConversation(endedConversationId) || !deleteDependentDataForConversation(endedConversationId)) {
                    continue;
                }
                conversationDescriptorStore.deleteAllDescriptor(endedConversationId);
                conversationMemoryStore.deleteConversationMemorySnapshot(endedConversationId);
                if (archive == ArchiveRetention.EXPIRED) {
                    // A soft-deleted conversation that aged out: an ordinary retention
                    // deletion, counted as one.
                    amountOfEndedConversations++;
                    log.debug(format("Deleted soft-deleted conversation past retention (id=%s)", sanitize(endedConversationId)));
                } else {
                    log.debug(format("Cleaned up orphaned conversation memory without descriptor (id=%s)", sanitize(endedConversationId)));
                }
            }
        }

        return amountOfEndedConversations;
    }

    /** Where a conversation without a live descriptor stands against retention. */
    private enum ArchiveRetention {
        /** No archived descriptor either: an orphaned snapshot. */
        NO_ARCHIVE,
        /** Soft-deleted, last modified on or after the cut-off: keep for now. */
        WITHIN_RETENTION,
        /** Soft-deleted and past retention (or of unknown age): delete. */
        EXPIRED
    }

    private ArchiveRetention archiveRetention(String conversationId, Date deleteOlderThanThisDate) throws ResourceStoreException {
        ConversationDescriptor archived;
        try {
            archived = conversationDescriptorStore.readDescriptorWithHistory(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
        } catch (ResourceNotFoundException e) {
            archived = null;
        }
        if (archived == null) {
            return ArchiveRetention.NO_ARCHIVE;
        }
        // An archive with no date cannot be aged, and the conversation is both ended
        // and deleted — it is not kept forever on that account.
        if (archived.getLastModifiedOn() != null && !archived.getLastModifiedOn().before(deleteOlderThanThisDate)) {
            return ArchiveRetention.WITHIN_RETENTION;
        }
        return ArchiveRetention.EXPIRED;
    }

    @Override
    public List<ConversationStatus> getActiveConversations(String agentId, Integer agentVersion)
            throws ResourceStoreException, ResourceNotFoundException {
        checkNotNull(agentId, "agentId");
        // agentVersion is optional: absent means every version of the agent. It was
        // mandatory and a bare GET answered 400 "Argument must not be null", although
        // "which conversations of this agent are still open" is the question an
        // operator asks before undeploying — across versions, not for one.

        // Agent-scoped: the ids of every user's open conversations with this agent are
        // an operator's view of that agent, so they take the same EDIT access undeploy
        // (which ends them all) takes. Before this, any authenticated caller could
        // list them, and an id is all the per-conversation endpoints are keyed on.
        resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");

        List<ConversationStatus> conversationStatuses = new LinkedList<>();

        // Projected, in batches: never the conversations themselves. This listing used
        // to load every open conversation in full, which ran a JVM with tens of
        // thousands of open conversations out of heap.
        String afterConversationId = null;
        while (true) {
            var batch = conversationMemoryStore.loadOpenConversationActivity(agentId, agentVersion, afterConversationId, ACTIVE_LISTING_BATCH_SIZE);
            if (batch.isEmpty()) {
                break;
            }
            for (var activity : batch) {
                ConversationStatus conversationStatus = new ConversationStatus();
                String conversationId = activity.conversationId();
                conversationStatus.setConversationId(conversationId);
                conversationStatus.setAgentId(agentId);
                conversationStatus.setAgentVersion(agentVersion != null ? agentVersion : activity.agentVersion());
                conversationStatus.setConversationState(activity.conversationState());
                conversationStatus.setLastInteraction(lastInteractionOf(conversationId));
                conversationStatuses.add(conversationStatus);
            }
            afterConversationId = batch.getLast().conversationId();
        }

        return conversationStatuses;
    }

    /**
     * Ends idle {@code READY} conversations in the database — see
     * {@link IRestConversationStore#endInactiveConversations}. The only work here
     * is validation, the store call and the audit entry.
     */
    @Override
    public Response endInactiveConversations(Integer inactiveForDays, String agentId, boolean dryRun) {
        if (inactiveForDays == null || inactiveForDays < MIN_INACTIVE_DAYS) {
            throw new BadRequestException("inactiveForDays is required and must be at least " + MIN_INACTIVE_DAYS
                    + " — a smaller value would end every open conversation in the deployment");
        }
        String agent = isNullOrEmpty(agentId) ? null : agentId;
        Instant idleSince = Instant.now().minus(Duration.ofDays(inactiveForDays));
        String actor = conversationAccessGuard.callerActor(BULK_END_ACTOR);
        long count;
        try {
            count = conversationMemoryStore.endIdleConversations(idleSince, agent, IConversationService.END_REASON_IDLE, dryRun);
        } catch (ResourceStoreException e) {
            throw sneakyThrow(e);
        }
        log.info(format("%s %d conversation(s) idle for more than %d day(s)%s (by %s)", dryRun ? "Dry run: would end" : "Ended", count,
                inactiveForDays, agent == null ? "" : " of agent " + sanitize(agent), sanitize(actor)));
        auditEndInactive(actor, inactiveForDays, agent, dryRun, count);

        var result = new LinkedHashMap<String, Object>();
        result.put("count", count);
        result.put("dryRun", dryRun);
        return Response.ok(result, MediaType.APPLICATION_JSON).build();
    }

    /**
     * Records the bulk end in the audit ledger — a deployment-wide mutation that
     * ends other people's conversations must be attributable. Never fails the
     * operation: the conversations are already ended.
     */
    private void auditEndInactive(String actor, int inactiveForDays, String agentId, boolean dryRun, long count) {
        if (auditLedgerService == null || !auditLedgerService.isEnabled()) {
            return;
        }
        try {
            var output = new LinkedHashMap<String, Object>();
            output.put("eventType", "conversations.end-inactive");
            output.put("actor", actor);
            output.put("inactiveForDays", inactiveForDays);
            output.put("agentId", agentId);
            output.put("dryRun", dryRun);
            output.put("count", count);
            output.put("endReason", IConversationService.END_REASON_IDLE);
            auditLedgerService.submit(new AuditEntry(UUID.randomUUID().toString(), null, agentId, null, actor, null, 0, "ai.labs.admin", "admin", 0,
                    0, Map.of("eventType", "conversations.end-inactive"), output, null, null, List.of("conversations.end-inactive"), 0.0,
                    Instant.now(), null, null));
        } catch (Exception e) {
            log.warn(format("Could not audit the bulk end of inactive conversations: %s", sanitize(e.getMessage())));
        }
    }

    /**
     * The descriptor's last-modified date, falling back to the archived descriptor
     * of a soft-deleted conversation, else {@code null}. A conversation that was
     * soft-deleted while still open (before soft delete ended it) has no live
     * descriptor, and reading one threw — which failed the whole listing, and with
     * it undeploy-with-end for the agent.
     */
    private Date lastInteractionOf(String conversationId) throws ResourceStoreException {
        try {
            return conversationDescriptorStore.readDescriptor(conversationId, CONVERSATION_DESCRIPTOR_VERSION).getLastModifiedOn();
        } catch (ResourceNotFoundException e) {
            try {
                return conversationDescriptorStore.readDescriptorWithHistory(conversationId, CONVERSATION_DESCRIPTOR_VERSION)
                        .getLastModifiedOn();
            } catch (ResourceNotFoundException notArchivedEither) {
                return null;
            }
        }
    }

    /**
     * The end reasons a caller may record. A closed list rather than free text: the
     * reason is stored on the conversation and shown to its user by clients, so it
     * must be a code they know, never caller-supplied prose.
     */
    static final Set<String> ACCEPTED_END_REASONS = Set.of(IConversationService.END_REASON_AGENT_VERSION_RETIRED,
            IConversationService.END_REASON_AGENT_DELETED);

    /**
     * Ends the listed conversations. Only the conversation ids are read from the
     * request: which agent a conversation belongs to and which state it is in come
     * from the server.
     *
     * <p>
     * The request's {@code conversationState} used to decide whether the HITL-aware
     * end ran. A paused conversation sent as {@code READY} skipped it — leaving the
     * timeout armed, the bookmark set and no cancellation audited — and any
     * conversation sent as {@code AWAITING_HUMAN} wrote a forged
     * {@code hitl.approval} cancellation to the audit trail. Every conversation now
     * goes through {@link IConversationService#endConversation(String, String)},
     * which reads the previous state itself, and a terminated approval is
     * attributed to the calling principal.
     * </p>
     *
     * <p>
     * <strong>Authorization is all-or-nothing:</strong> every conversation's agent
     * is checked for EDIT access before any conversation is ended, so a list that
     * mixes agents the caller may and may not edit is refused with 403 and nothing
     * changes. (The EDIT check is only enforced with workspaces on —
     * {@code eddi.workspaces.enabled=true}; otherwise the role on the interface is
     * the whole gate, exactly as for undeploy.)
     * </p>
     *
     * <p>
     * <strong>Ending is per conversation and continues on error.</strong> An
     * unknown or already ENDED id is skipped. If ending one conversation fails, the
     * rest are still ended and the response is a 500 whose body lists what was
     * {@code ended}, {@code skipped} and {@code failed}; otherwise it is a 200 with
     * the same body. Recording ENDED on the descriptor is best-effort — the listing
     * re-derives the state from the snapshot — so it is logged, not failed.
     * </p>
     *
     * <p>
     * State and agent are read without loading the memory snapshot: the state
     * through the state projection, the agent from the conversation descriptor
     * (live or archived). Only a conversation with no descriptor at all falls back
     * to the snapshot.
     * </p>
     */
    @Override
    public Response endActiveConversations(List<ConversationStatus> conversationStatuses, String endReason) {
        return endActive(conversationStatuses, endReason, false);
    }

    /**
     * {@link #endActiveConversations}, leaving every conversation that is paused
     * for a human ({@code AWAITING_HUMAN}) as it is, including one that pauses
     * while this runs: each end is
     * {@link IConversationService#endConversationUnlessAwaitingHuman}, a
     * compare-and-set on the state. Not an endpoint; the agent delete calls it
     * ({@code ResourceInUseGuard.endOpenConversations}). A conversation left alone
     * is reported under {@code skipped}.
     */
    public Response endActiveConversationsLeavingPaused(List<ConversationStatus> conversationStatuses, String endReason) {
        return endActive(conversationStatuses, endReason, true);
    }

    private Response endActive(List<ConversationStatus> conversationStatuses, String endReason, boolean leavePaused) {
        if (conversationStatuses == null) {
            throw new BadRequestException("A list of conversations to end is required");
        }
        final String reason = isNullOrEmpty(endReason) ? null : endReason;
        if (reason != null && !ACCEPTED_END_REASONS.contains(reason)) {
            throw new BadRequestException("Unknown endReason; accepted: " + String.join(", ", ACCEPTED_END_REASONS));
        }
        String actor = conversationAccessGuard.callerActor(BULK_END_ACTOR);
        try {
            Set<String> checkedAgents = new HashSet<>();
            List<String> toEnd = new LinkedList<>();
            List<String> skipped = new LinkedList<>();
            for (ConversationStatus conversationStatus : conversationStatuses) {
                String conversationId = conversationStatus == null ? null : conversationStatus.getConversationId();
                if (isNullOrEmpty(conversationId)) {
                    continue;
                }

                ConversationState state = conversationMemoryStore.getConversationState(conversationId);
                if (state == null) {
                    log.debug(format("Skipping unknown conversation %s in bulk end", sanitize(conversationId)));
                    skipped.add(conversationId);
                    continue;
                }
                String agentId = agentIdOf(conversationId);
                if (checkedAgents.add(String.valueOf(agentId))) {
                    resourceAccessGuard.requireAccess(agentId, AccessLevel.EDIT, "agent");
                }
                if (state == ConversationState.ENDED || leavePaused && state == ConversationState.AWAITING_HUMAN) {
                    skipped.add(conversationId);
                } else {
                    toEnd.add(conversationId);
                }
            }

            List<String> ended = new LinkedList<>();
            List<String> failed = new LinkedList<>();
            // Each end tears down its conversation's standalone sub-agents, and finding
            // those by origin reads every deployed agent. Batched, the reads happen once,
            // after the last end, for all the conversations ended here.
            Runnable endAll = () -> endEach(toEnd, leavePaused, actor, reason, ended, skipped, failed);
            if (standaloneDynamicAgentsInstance != null && standaloneDynamicAgentsInstance.isResolvable()) {
                standaloneDynamicAgentsInstance.get().batchCleanups(endAll);
            } else {
                endAll.run();
            }

            var result = new LinkedHashMap<String, List<String>>();
            result.put("ended", ended);
            result.put("skipped", skipped);
            result.put("failed", failed);
            var status = failed.isEmpty() ? Response.Status.OK : Response.Status.INTERNAL_SERVER_ERROR;
            return Response.status(status).entity(result).type(MediaType.APPLICATION_JSON).build();
        } catch (ResourceStoreException e) {
            throw sneakyThrow(e);
        }
    }

    private void endEach(List<String> toEnd, boolean leavePaused, String actor, String reason, List<String> ended, List<String> skipped,
                         List<String> failed) {
        for (String conversationId : toEnd) {
            try {
                if (leavePaused) {
                    // The state read above is advisory; the compare-and-set inside decides.
                    if (!conversationService.endConversationUnlessAwaitingHuman(conversationId, actor, reason)) {
                        skipped.add(conversationId);
                        continue;
                    }
                } else if (reason == null) {
                    conversationService.endConversation(conversationId, actor);
                } else {
                    conversationService.endConversation(conversationId, actor, reason);
                }
            } catch (RuntimeException e) {
                log.error(format("Could not end conversation %s in bulk end", sanitize(conversationId)), e);
                failed.add(conversationId);
                continue;
            }
            ended.add(conversationId);
            try {
                markDescriptorEnded(conversationId);
            } catch (RuntimeException e) {
                log.warn(format("Conversation %s was ended but its descriptor could not be marked ENDED: %s",
                        sanitize(conversationId), sanitize(e.getMessage())));
            }
            log.info(format("conversation (%s) has been set to ENDED", sanitize(conversationId)));
        }
    }

    /**
     * The injected purge service, or one built from this resource's own stores when
     * none was injected.
     */
    private ConversationPurgeService purgeService() {
        if (conversationPurgeService != null) {
            return conversationPurgeService;
        }
        var handBuilt = new ConversationPurgeService(conversationMemoryStore, conversationDescriptorStore, conversationService,
                autoVaultedSecretsInstance, attachmentStorageInstance);
        handBuilt.useErasureGuard(erasureGuard);
        return handBuilt;
    }

    /**
     * Deletes the vault slots the conversation's {@code scope: "secret"} properties
     * point to — every version, including those only its undo history and redo
     * cache still reference. Each auto-vaulted write owns its own slot (see
     * {@link AutoVaultedSecrets}), so once the conversation is gone nothing can
     * resolve them any more — left in place they would be orphaned plaintext
     * credentials. Must run BEFORE the snapshot is deleted: the snapshot is where
     * the references live.
     * <p>
     * This is not best effort. A snapshot deleted after a failed vault delete takes
     * the only record of the slot names with it, and neither a retry nor a GDPR
     * erasure could find them again (a custom tenant is named only there).
     *
     * @return {@code false} when the slots could not be deleted — the caller must
     *         then keep the conversation so the cleanup can be retried
     */
    private boolean deleteAutoVaultedSecretsForConversation(String conversationId) {
        return purgeService().deleteAutoVaultedSecrets(conversationId);
    }

    /**
     * The agent a conversation belongs to, from its descriptor (live, else
     * archived), falling back to the memory snapshot only when it has neither.
     */
    private String agentIdOf(String conversationId) throws ResourceStoreException {
        ConversationDescriptor descriptor;
        try {
            descriptor = conversationDescriptorStore.readDescriptor(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
        } catch (ResourceNotFoundException e) {
            descriptor = null;
        }
        if (descriptor == null) {
            try {
                descriptor = conversationDescriptorStore.readDescriptorWithHistory(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
            } catch (ResourceNotFoundException e) {
                descriptor = null;
            }
        }
        if (descriptor != null && descriptor.getAgentResource() != null) {
            var agentResourceId = extractResourceId(descriptor.getAgentResource());
            if (agentResourceId != null && !isNullOrEmpty(agentResourceId.getId())) {
                return agentResourceId.getId();
            }
        }
        try {
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            return snapshot == null ? null : snapshot.getAgentId();
        } catch (ResourceNotFoundException e) {
            return null;
        }
    }

    /**
     * Delete the channel mappings ({@code (intent, userId)} rows of
     * {@link IUserConversationStore}) that point at a conversation the retention
     * sweep is deleting. Nothing else removes them: a {@code /v1} client that sends
     * no chat id and no history opens a new conversation — and a new mapping — per
     * distinct message, and the sweep deleted the conversations but left every row.
     * Runs before the descriptor is deleted, because the descriptor names the owner
     * whose mappings are read. Best effort: a mapping left behind is stale, not
     * wrong — the next message of that chat finds its conversation gone and
     * replaces it.
     */
    void deleteChannelMappingsForConversation(String conversationId) {
        if (userConversationStoreInstance == null || !userConversationStoreInstance.isResolvable()) {
            return;
        }
        try {
            ConversationDescriptor descriptor = conversationDescriptorStore.readDescriptor(conversationId, CONVERSATION_DESCRIPTOR_VERSION);
            String userId = descriptor == null ? null : descriptor.getUserId();
            if (isNullOrEmpty(userId)) {
                return;
            }
            IUserConversationStore mappings = userConversationStoreInstance.get();
            for (UserConversation mapping : mappings.getAllForUser(userId)) {
                if (conversationId.equals(mapping.getConversationId())) {
                    mappings.deleteUserConversationIfMatches(mapping.getIntent(), userId, conversationId);
                }
            }
        } catch (Exception e) {
            log.warn(format("Failed to delete the channel mappings of conversation %s: %s",
                    sanitize(conversationId), sanitize(e.getMessage())));
        }
    }

    /**
     * Attachments, memory checkpoints and HITL tool-journal entries - the same
     * cascade a permanent delete runs. Checkpoints hold copies of the
     * conversation's properties; the sweep used to delete the snapshot without
     * them, which also removed the only record a later user erasure could find them
     * by.
     *
     * @return false when any of them could not be deleted
     */
    private boolean deleteDependentDataForConversation(String conversationId) {
        return purgeService().deleteDependentData(conversationId);
    }
}
