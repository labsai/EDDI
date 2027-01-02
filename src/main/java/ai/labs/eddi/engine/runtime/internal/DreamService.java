/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.org.OrgQuotaKeys;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.engine.pricing.SpendEvent;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.modules.llm.impl.UnpricedCallPolicy;
import ai.labs.eddi.modules.llm.pricing.ModelPriceResolver;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.shared.LlmFailureClassifier;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.llm.impl.SummarizationService;
import ai.labs.eddi.modules.llm.impl.SummaryCitations;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.Collection;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Background dream consolidation service for persistent user memories. Handles
 * three maintenance tasks:
 * <ol>
 * <li><b>Prune stale</b> — remove entries not accessed in N days (zero LLM
 * cost)</li>
 * <li><b>Detect contradictions</b> — find conflicting entries and, as
 * {@code contradictionResolution} says, flag them {@code CONTESTED} or retire
 * the older as {@code SUPERSEDED} — never deleting one (see
 * {@link UserMemoryContradictions})</li>
 * <li><b>Summarize interactions</b> — compress related entries via LLM
 * consolidation</li>
 * </ol>
 *
 * <p>
 * This service operates per-user and is invoked by the schedule system when an
 * agent has {@code dream.enabled=true} in its
 * {@link AgentConfiguration.UserMemoryConfig}. Wiring is the cluster-aware
 * schedule machinery AGENTS.md prescribes — never a private scheduler: a
 * {@code ScheduleConfiguration} carrying {@link #METADATA_TYPE_KEY} =
 * {@link #METADATA_TYPE_CONSOLIDATION} in its metadata, plus the target
 * {@code agentId} and {@code userId}, is claimed by
 * {@code SchedulePollerService} and dispatched by {@code ScheduleFireExecutor}
 * to {@link #processScheduledFire}.
 *
 * <p>
 * Cost ceiling: {@code maxCostPerRun} (US dollars, estimated from token usage)
 * bounds the spend per user per cycle. The former {@code maxSummarizationCalls}
 * count is deprecated — different consolidations cost vastly different amounts,
 * so a call count is not a budget — but it is still honoured as a secondary
 * backstop for stored configurations that set it explicitly
 * ({@link AgentConfiguration.DreamConfig#isMaxSummarizationCallsSet()}),
 * because silently dropping a bound an operator wrote is worse than enforcing a
 * redundant one.
 *
 * <p>
 * Ownership: a cycle is configured by exactly one agent, so by default it only
 * acts on memories that agent wrote ({@code sourceAgentId}) — see
 * {@link AgentConfiguration.DreamConfig#isCrossAgentMaintenance()}. Otherwise
 * agent A's retention value would delete agent B's memories and A's model
 * endpoint would see B's private text.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class DreamService {

    private static final Logger LOGGER = Logger.getLogger(DreamService.class);

    /**
     * Metadata key marking a schedule as Dream-managed. Single source of truth for
     * the contract between schedule authors (REST/MCP {@code create_schedule}) and
     * the dispatcher ({@code ScheduleFireExecutor}).
     */
    public static final String METADATA_TYPE_KEY = "dreamType";
    /** Metadata value for memory-consolidation schedules. */
    public static final String METADATA_TYPE_CONSOLIDATION = "dream_consolidation";

    /**
     * Placeholder identity the schedule surface assigns when no {@code userId} is
     * supplied. Dream must never run under it: it is not a real user, so every
     * cycle would silently consolidate an empty memory set.
     * <p>
     * Public because it is the single source of truth for the literal: the fire
     * executor defaults a schedule's identity to it and the REST surface exempts it
     * from ownership checks, and three copies of the same string were drifting
     * apart.
     */
    public static final String SCHEDULER_PLACEHOLDER_USER_ID = "system:scheduler";

    /**
     * Max key length for consolidated entries (matches UserMemoryConfig.Guardrails
     * default).
     */
    static final int MAX_KEY_LENGTH = 100;
    /**
     * Max value length for consolidated entries (matches
     * UserMemoryConfig.Guardrails default).
     */
    static final int MAX_VALUE_LENGTH = 1000;
    private final IUserMemoryStore userMemoryStore;
    private final IAgentStore agentStore;
    private final SummarizationService summarizationService;
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper;

    /**
     * Charges priced consolidation calls to the tenant's monthly cost budget and
     * stops a run once that budget is spent. Field-injected so the direct
     * constructor (and its tests) is unaffected; null meters and gates nothing.
     */
    @Inject
    TenantQuotaService tenantQuotaService;

    /**
     * Receives each consolidation charge the tenant accepted; null delivers
     * nothing.
     */
    @Inject
    SpendSinks spendSinks;

    /**
     * The deploy-time vault-grant gate, re-run here because a Dream cycle is not a
     * deployment: it reads any stored agent version — a pinned, never-deployed one
     * included. The model registry checks the grant again for the agent when it
     * resolves {@code dream.parameters}; this earlier check rejects the whole cycle
     * with the deploy gate's message before any memory is read. Field-injected and
     * null-checked so tests constructing the service directly need not provide it.
     */
    @Inject
    VaultGrantGate vaultGrantGate;

    /**
     * The GDPR Art. 18 restriction flag, read before every scheduled cycle: a cycle
     * prunes, rewrites and sends the user's memories to a model, all of which a
     * restriction forbids. An {@link Instance} so the service graph stays acyclic;
     * field-injected and null-checked so tests constructing the service directly
     * need not provide it.
     */
    @Inject
    Instance<GdprComplianceService> gdprComplianceService;

    private Counter usersProcessedCounter;
    private Counter entriesPrunedCounter;
    private Counter contradictionsFoundCounter;
    private Counter contradictionsContestedCounter;
    private Counter contradictionsSupersededCounter;
    private Counter contradictionsClearedCounter;
    private Counter entriesSummarizedCounter;
    private Counter cyclesFailedCounter;
    private Counter summarizationFailedCounter;
    private Counter conflictsSkippedCounter;
    private Timer dreamDurationTimer;

    @Inject
    public DreamService(IUserMemoryStore userMemoryStore,
            IAgentStore agentStore,
            SummarizationService summarizationService,
            MeterRegistry meterRegistry,
            ObjectMapper objectMapper) {
        this.userMemoryStore = userMemoryStore;
        this.agentStore = agentStore;
        this.summarizationService = summarizationService;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void initMetrics() {
        usersProcessedCounter = meterRegistry.counter("eddi.dream.users.processed");
        entriesPrunedCounter = meterRegistry.counter("eddi.dream.entries.pruned");
        contradictionsFoundCounter = meterRegistry.counter("eddi.dream.contradictions.found");
        contradictionsContestedCounter = meterRegistry.counter("eddi.dream.contradictions.contested");
        contradictionsSupersededCounter = meterRegistry.counter("eddi.dream.contradictions.superseded");
        contradictionsClearedCounter = meterRegistry.counter("eddi.dream.contradictions.cleared");
        entriesSummarizedCounter = meterRegistry.counter("eddi.dream.entries.summarized");
        cyclesFailedCounter = meterRegistry.counter("eddi.dream.cycles.failed");
        summarizationFailedCounter = meterRegistry.counter("eddi.dream.summarization.failed");
        conflictsSkippedCounter = meterRegistry.counter("eddi.dream.conflicts.skipped");
        dreamDurationTimer = meterRegistry.timer("eddi.dream.duration");
    }

    /**
     * True if the given schedule metadata marks a Dream consolidation schedule.
     */
    public static boolean isDreamSchedule(Map<String, Object> metadata) {
        return metadata != null && METADATA_TYPE_CONSOLIDATION.equals(metadata.get(METADATA_TYPE_KEY));
    }

    /**
     * Entry point for a fired Dream schedule. Resolves the agent's
     * {@link AgentConfiguration.DreamConfig} and runs one consolidation cycle for
     * the scheduled user.
     * <p>
     * Every rejection here is logged at ERROR and returned as a failed
     * {@link DreamResult} so the caller marks the fire FAILED — a misconfigured
     * Dream schedule must be visible in the fire log and dead-letter after retries,
     * never degrade into a silent no-op.
     *
     * @param agentId
     *            the agent whose {@code userMemoryConfig.dream} block configures
     *            this cycle
     * @param agentVersion
     *            the pinned agent version, or {@code null}/{@code <= 0} for latest
     * @param userId
     *            the user whose memories to consolidate — required
     */
    public DreamResult processScheduledFire(String agentId, Integer agentVersion, String userId) {
        Instant start = Instant.now();

        if (agentId == null || agentId.isBlank()) {
            return rejected(userId, start, "Dream schedule has no agentId — cannot resolve a dream configuration.");
        }
        if (userId == null || userId.isBlank() || SCHEDULER_PLACEHOLDER_USER_ID.equals(userId)) {
            return rejected(userId, start, "Dream schedule for agent '" + agentId + "' has no real userId (got '" + userId
                    + "'). Set 'userId' on the schedule to the user whose memories should be consolidated.");
        }

        // GDPR Art. 18: a user under processing restriction keeps their data stored,
        // and nothing else happens to it — no prune, no consolidation rewrite, no LLM
        // call over it. Checked before anything is read. A skip is a successful fire,
        // not a failure: the restriction is a legal state, and a failed fire would
        // spend the schedule's retry budget and dead-letter it, so consolidation would
        // not resume once the restriction is lifted. A flag that cannot be read skips
        // the cycle as well (fail closed, see below). The check is at admission, as for
        // a conversation turn (start, say): a restriction placed while a cycle runs
        // stops the next cycle, not the one already admitted, which is a bounded
        // piece of work over one user's memories.
        // GdprComplianceService is an unconditional @ApplicationScoped bean, so under
        // CDI
        // the Instance always resolves; unresolvable means a broken bean graph, and is
        // treated like an unreadable flag. Null is only a test constructing the service
        // with new and no GDPR wiring.
        if (gdprComplianceService != null && !gdprComplianceService.isResolvable()) {
            LOGGER.warnf("[DREAM] Dream cycle of agent '%s' skipped: the GDPR processing-restriction check is not available; "
                    + "nothing was processed", LogSanitizer.sanitize(agentId));
            return new DreamResult(userId, 0, 0, 0, Duration.between(start, Instant.now()).toMillis(), 0.0, null);
        }
        if (gdprComplianceService != null) {
            try {
                if (gdprComplianceService.get().isProcessingRestricted(userId)) {
                    // No user id in this line: the GDPR code names users by pseudonym only.
                    LOGGER.debugf("[DREAM] Dream cycle of agent '%s' skipped: the user's processing is restricted (GDPR Art. 18)",
                            LogSanitizer.sanitize(agentId));
                    return new DreamResult(userId, 0, 0, 0, Duration.between(start, Instant.now()).toMillis(), 0.0, null);
                }
            } catch (RuntimeException e) {
                // Fail closed — nothing is read or processed — but as a skip, not a failed
                // fire. A failed fire walks the schedule's retry ladder (15 s, 1 min, 4 min,
                // 16 min) and then dead-letters it, where it stays until an operator re-arms
                // it: a twenty-minute store outage would switch the user's consolidation off
                // for good. Skipped, the cycle simply runs at the next cadence.
                LOGGER.warnf("[DREAM] Dream cycle of agent '%s' skipped: the GDPR processing-restriction status could not be read (%s); "
                        + "nothing was processed, the next scheduled cycle tries again", LogSanitizer.sanitize(agentId),
                        LogSanitizer.sanitize(describe(e)));
                return new DreamResult(userId, 0, 0, 0, Duration.between(start, Instant.now()).toMillis(), 0.0, null);
            }
        }

        AgentConfiguration agentConfiguration;
        int version;
        try {
            version = agentVersion != null && agentVersion > 0
                    ? agentVersion
                    : currentVersionOf(agentId);
            if (version <= 0) {
                // getCurrentResourceId returns null on PostgreSQL for an agent with no
                // deployed version (GroupConversationService documents the same). Left
                // implicit it became an NPE whose message is null, so the operator-facing
                // reason read "Could not read agent 'x': null" — the one string that has
                // to be actionable, since every rejection here explains a misconfigured
                // Dream schedule.
                return rejected(userId, start, "Agent '" + agentId + "' has no current version — deploy it before scheduling a dream cycle, "
                        + "or pin an explicit agentVersion on the schedule.");
            }
            agentConfiguration = agentStore.read(agentId, version);
        } catch (Exception e) {
            LOGGER.errorf(e, "[DREAM] Could not read agent '%s' (version=%s) for a scheduled dream cycle", LogSanitizer.sanitize(agentId),
                    agentVersion);
            return rejected(userId, start, "Could not read agent '" + agentId + "': " + describe(e));
        }

        if (agentConfiguration == null) {
            return rejected(userId, start, "Agent '" + agentId + "' not found — cannot run dream consolidation.");
        }

        var memoryConfig = agentConfiguration.getUserMemoryConfig();
        var dreamConfig = memoryConfig != null ? memoryConfig.getDream() : null;
        if (dreamConfig == null || !dreamConfig.isEnabled()) {
            return rejected(userId, start, "Agent '" + agentId + "' has dream consolidation disabled "
                    + "(userMemoryConfig.dream.enabled=false or absent), but a dream schedule fired for it.");
        }

        if (vaultGrantGate != null) {
            var grantCheck = vaultGrantGate.check(agentId, version);
            if (grantCheck.blocked()) {
                return rejected(userId, start, grantCheck.toFailure(agentId, version).message()
                        + " The dream cycle was not started.");
            }
            if (!grantCheck.ungranted().isEmpty()) {
                // warn mode: the cycle runs, but operators trialling the gate
                // (docs/secrets-vault.md)
                // look for this line before switching to enforce.
                LOGGER.warnf("[DREAM] %s Dream cycle allowed (eddi.vault.grant-enforcement=warn); set it to 'enforce' to block.",
                        LogSanitizer.sanitize(grantCheck.toFailure(agentId, version).message()));
            }
        }

        return process(userId, agentId, dreamConfig);
    }

    private DreamResult rejected(String userId, Instant start, String reason) {
        LOGGER.errorf("[DREAM] %s", LogSanitizer.sanitize(reason));
        cyclesFailedCounter.increment();
        return new DreamResult(userId, 0, 0, 0, Duration.between(start, Instant.now()).toMillis(), 0.0, reason);
    }

    /**
     * Restrict a user's memory set to what the firing agent is entitled to
     * maintain.
     * <p>
     * {@code getAllEntries(userId)} is deliberately agent-unscoped (its documented
     * use case is admin/export), but every knob this cycle obeys —
     * {@code pruneStaleAfterDays}, the grouping strategy, the consolidation model
     * and its endpoint — comes from one agent's {@code userMemoryConfig.dream}.
     * Acting on the whole set would let agent A delete agent B's memories under a
     * retention value B's owner never configured, and hand B's {@code self}-scoped
     * text to A's provider. So the default keeps the same ownership rule
     * {@code UserMemoryTool.evictableEntries()} applies before it evicts: an entry
     * belongs to the agent whose id is its {@code sourceAgentId}, and nothing else
     * is touched. Entries without a {@code sourceAgentId} have no owner and are
     * therefore left alone as well.
     * <p>
     * {@code crossAgentMaintenance=true} opts back into whole-set maintenance for a
     * dedicated housekeeping agent — the cross-agent consolidation
     * {@code preserveAgentProvenance=false} describes.
     */
    private static List<UserMemoryEntry> scopeToOwningAgent(List<UserMemoryEntry> entries, String agentId,
                                                            AgentConfiguration.DreamConfig dreamConfig) {
        // GDPR bookkeeping is never maintained, whatever the scope. The Art. 18 flag
        // has no owning agent, so whole-set maintenance used to include it: a stale
        // prune deleted it — lifting a legal restriction with no admin involved and
        // no audit entry — and a consolidation could rewrite it.
        // Engine keys (conversation:*) are not memories either: the store refuses them,
        // so a consolidation over one would fail, and they are never loaded (A6).
        entries = entries.stream().filter(entry -> !IUserMemoryStore.isRefusedWriteKey(entry.key())).toList();
        // A document library's memory cards are the library's: metadata kept in step
        // with the document, never pruned, merged or rewritten by a consolidation.
        entries = entries.stream().filter(entry -> !isDocumentCard(entry)).toList();
        if (dreamConfig.isCrossAgentMaintenance()) {
            return entries;
        }

        List<UserMemoryEntry> owned = entries.stream()
                .filter(entry -> agentId != null && agentId.equals(entry.sourceAgentId()))
                .toList();

        int foreign = entries.size() - owned.size();
        if (foreign > 0) {
            LOGGER.infof("[DREAM] Skipping %d of %d memory entries not owned by agent '%s' — set "
                    + "userMemoryConfig.dream.crossAgentMaintenance=true if this agent is meant to maintain "
                    + "the user's memories across agents.", foreign, entries.size(), LogSanitizer.sanitize(agentId));
        }
        return owned;
    }

    /**
     * A document library's memory card (WP-5a.3): its key or its category says so.
     */
    static boolean isDocumentCard(UserMemoryEntry entry) {
        return UserMemoryWriteRules.isDocumentCardKey(entry.key()) || UserMemoryWriteRules.isDocumentCategory(entry.category());
    }

    /**
     * Process dream consolidation for a specific user's memories. Called by
     * {@link #processScheduledFire} when a Dream schedule fires.
     *
     * @param userId
     *            the user whose memories to consolidate
     * @param agentId
     *            the agent whose {@code dreamConfig} governs this cycle — also the
     *            ownership boundary: unless
     *            {@link AgentConfiguration.DreamConfig#isCrossAgentMaintenance()},
     *            only memories this agent wrote are touched
     * @param dreamConfig
     *            the dream configuration from the agent
     * @return a summary of what was done
     */
    public DreamResult process(String userId, String agentId, AgentConfiguration.DreamConfig dreamConfig) {
        Instant start = Instant.now();
        int pruned = 0;
        int contradictions = 0;
        int summarized = 0;
        double estimatedCost = 0.0;
        String summarizationError = null;
        var conflicts = new AtomicInteger();

        try {
            LOGGER.infof("[DREAM] Starting dream cycle for user='%s', agent='%s'", LogSanitizer.sanitize(userId), LogSanitizer.sanitize(agentId));

            // Load entries once — shared across pruning and contradiction detection.
            // The unscoped set is kept for contradiction detection (read-only); every
            // phase that CHANGES entries works on the agent-scoped view.
            List<UserMemoryEntry> userEntries = userMemoryStore.getAllEntries(userId);
            List<UserMemoryEntry> allEntries = scopeToOwningAgent(userEntries, agentId, dreamConfig);

            // 1. Prune stale entries (deterministic, zero LLM cost)
            if (dreamConfig.getPruneStaleAfterDays() > 0) {
                pruned = pruneStaleEntries(userId, allEntries, dreamConfig.getPruneStaleAfterDays(), conflicts);
            }

            // After pruning, reload once — shared by contradiction detection and
            // summarization
            if (pruned > 0) {
                userEntries = userMemoryStore.getAllEntries(userId);
            }
            List<UserMemoryEntry> currentEntries = pruned > 0 ? scopeToOwningAgent(userEntries, agentId, dreamConfig) : allEntries;

            // 2. Detect contradictions. Unlike pruning and summarization, detection may
            // look past this agent's own entries: the contradiction that matters most
            // is the one the docs lead with — agent A stored "English", agent B stored
            // "German" — and the ownership scope made it undetectable by default.
            // Reading is safe because no foreign value is logged or sent anywhere, and
            // only keys this agent itself holds are considered. Resolution WRITES only
            // inside the agent-scoped set, exactly like pruning.
            // A tainted entry (UserMemoryEntry#origin) takes no part: it must not mark an
            // untainted one contested, nor be weighed against it.
            if (dreamConfig.isDetectContradictions()) {
                var outcome = resolveContradictions(userId, untainted(userEntries), untainted(currentEntries), agentId, dreamConfig,
                        conflicts);
                contradictions = outcome.found();
                if (outcome.written() > 0) {
                    userEntries = userMemoryStore.getAllEntries(userId);
                    currentEntries = scopeToOwningAgent(userEntries, agentId, dreamConfig);
                }
            }

            // 3. Summarize interactions (LLM-driven consolidation). Contested and
            // superseded entries are held back: merging a disputed value into a summary
            // would pick a winner after all, and consolidating a superseded one would
            // bring the retired value back. Tainted entries are held back too: a summary
            // built with one would be tainted, and so hide every untainted fact it merged
            // from the conversations no mail started.
            if (dreamConfig.isSummarizeInteractions()) {
                var outcome = summarizeInteractions(userId, agentId, acceptedOnly(untainted(currentEntries)), dreamConfig, conflicts);
                summarized = outcome.entriesReduced();
                estimatedCost = outcome.estimatedCostUsd();
                summarizationError = outcome.error();
            }

            usersProcessedCounter.increment();
            var duration = Duration.between(start, Instant.now());
            dreamDurationTimer.record(duration);

            if (summarizationError != null) {
                cyclesFailedCounter.increment();
                LOGGER.errorf("[DREAM] Completed WITH ERRORS for user='%s': pruned=%d, contradictions=%d, summarized=%d, "
                        + "conflictsSkipped=%d, estimatedCost=$%.4f, duration=%dms, error=%s", LogSanitizer.sanitize(userId), pruned,
                        contradictions, summarized, conflicts.get(), estimatedCost, duration.toMillis(), summarizationError);
            } else {
                LOGGER.infof("[DREAM] Completed for user='%s': pruned=%d, contradictions=%d, summarized=%d, conflictsSkipped=%d, "
                        + "estimatedCost=$%.4f, duration=%dms", LogSanitizer.sanitize(userId), pruned, contradictions, summarized, conflicts.get(),
                        estimatedCost, duration.toMillis());
            }

            return new DreamResult(userId, pruned, contradictions, summarized, duration.toMillis(), estimatedCost, summarizationError,
                    conflicts.get());

        } catch (Exception e) {
            cyclesFailedCounter.increment();
            LOGGER.errorf(e, "[DREAM] Failed for user='%s'", LogSanitizer.sanitize(userId));
            return new DreamResult(userId, pruned, contradictions, summarized, Duration.between(start, Instant.now()).toMillis(), estimatedCost,
                    describe(e), conflicts.get());
        }
    }

    /**
     * Remove entries that haven't been written in the specified number of days.
     * This is a deterministic operation with zero LLM cost.
     * <p>
     * The delete is conditional on the entry's {@code updatedAt}: an entry the
     * user's conversation rewrote after the cycle read it is no longer stale, and
     * deleting it by id removed the fresh fact. Such an entry is skipped and
     * counted in {@code conflicts}.
     */
    private int pruneStaleEntries(String userId, List<UserMemoryEntry> allEntries, int staleAfterDays, AtomicInteger conflicts) {
        Instant cutoff = Instant.now().minus(Duration.ofDays(staleAfterDays));

        int pruned = 0;
        for (UserMemoryEntry entry : allEntries) {
            if (entry.updatedAt() != null && entry.updatedAt().isBefore(cutoff)) {
                try {
                    if (!userMemoryStore.deleteEntryIfUnchanged(entry.id(), entry.updatedAt())) {
                        recordConflict(conflicts, userId, "entry '" + LogSanitizer.sanitize(entry.key())
                                + "' was written after this cycle read it; not pruned");
                        continue;
                    }
                    pruned++;
                    entriesPrunedCounter.increment();
                } catch (Exception e) {
                    LOGGER.warnf("[DREAM] Failed to prune entry '%s' for user '%s': %s", entry.key(), LogSanitizer.sanitize(userId), e.getMessage());
                }
            }
        }

        if (pruned > 0) {
            LOGGER.infof("[DREAM] Pruned %d stale entries (>%d days) for user='%s'", pruned, staleAfterDays, LogSanitizer.sanitize(userId));
        }

        return pruned;
    }

    /**
     * Outcome of the contradiction phase.
     *
     * @param found
     *            contradictions detected (adjacent same-key pairs that disagree)
     * @param written
     *            assessments this cycle wrote — non-zero means the entries changed
     *            and later phases must re-read them
     */
    record ContradictionOutcome(int found, int written) {
    }

    /**
     * Detect contradictory entries — the same key holding different values — and
     * resolve them as {@code contradictionResolution} says. Key-based; semantic
     * (LLM) detection is future work.
     * <p>
     * Only keys the firing agent itself holds are considered unless
     * {@code crossAgentMaintenance} — so agent A's cycle reports A's "language"
     * disagreeing with B's, but never a disagreement between B and C that A has no
     * stake in. Assessments are written only onto {@code writable}, the same
     * agent-scoped set pruning works on: by default A flags its own entry, not B's.
     * Each write is a compare-and-set on {@code updatedAt}; one that loses to a
     * concurrent write counts as a conflict. Values are logged at DEBUG only:
     * another agent's {@code self} memory is not this cycle's to write into an INFO
     * log.
     */
    private ContradictionOutcome resolveContradictions(String userId, List<UserMemoryEntry> entries, List<UserMemoryEntry> writable,
                                                       String agentId, AgentConfiguration.DreamConfig dreamConfig, AtomicInteger conflicts) {
        var resolution = contradictionResolution(dreamConfig, agentId);
        Set<String> writableIds = writable.stream().map(UserMemoryEntry::id).filter(Objects::nonNull).collect(Collectors.toSet());
        var plan = UserMemoryContradictions.plan(entries, writableIds, agentId, dreamConfig.isCrossAgentMaintenance(), resolution);

        for (var contradiction : plan.contradictions()) {
            UserMemoryEntry previous = contradiction.previous();
            UserMemoryEntry entry = contradiction.entry();
            contradictionsFoundCounter.increment();
            LOGGER.infof("[DREAM] Contradiction found for user='%s', key='%s' between agents '%s' (%s) and '%s' (%s)",
                    LogSanitizer.sanitize(userId), LogSanitizer.sanitize(entry.key()), LogSanitizer.sanitize(previous.sourceAgentId()),
                    previous.visibility(), LogSanitizer.sanitize(entry.sourceAgentId()), entry.visibility());
            LOGGER.debugf("[DREAM] Contradiction values for key='%s': '%s' vs '%s'", LogSanitizer.sanitize(entry.key()), previous.value(),
                    entry.value());
        }

        int written = 0;
        for (var change : plan.changes()) {
            UserMemoryEntry entry = change.entry();
            try {
                if (!userMemoryStore.setAssessmentIfUnchanged(entry.id(), change.assessment(), change.supersededBy(), entry.updatedAt())) {
                    recordConflict(conflicts, userId, "entry '" + LogSanitizer.sanitize(entry.key())
                            + "' was written after this cycle read it; not marked " + change.assessment());
                    continue;
                }
                written++;
                switch (change.assessment()) {
                    case CONTESTED -> contradictionsContestedCounter.increment();
                    case SUPERSEDED -> contradictionsSupersededCounter.increment();
                    case ACCEPTED -> contradictionsClearedCounter.increment();
                }
                LOGGER.infof("[DREAM] Memory '%s' of user='%s' (agent '%s', %s) is now %s%s", LogSanitizer.sanitize(entry.key()),
                        LogSanitizer.sanitize(userId), LogSanitizer.sanitize(entry.sourceAgentId()), entry.visibility(), change.assessment(),
                        change.supersededBy() != null ? " (superseded by entry '" + LogSanitizer.sanitize(change.supersededBy()) + "')" : "");
            } catch (Exception e) {
                LOGGER.warnf("[DREAM] Failed to mark memory '%s' of user '%s' %s: %s", LogSanitizer.sanitize(entry.key()),
                        LogSanitizer.sanitize(userId), change.assessment(), e.getMessage());
            }
        }

        return new ContradictionOutcome(plan.contradictions().size(), written);
    }

    /**
     * The configured strategy; an unknown value is warned about and treated as the
     * default, {@code keep_newest} — a typo must not start rewriting memories under
     * a strategy nobody chose, and must not stop detection either.
     */
    private static UserMemoryContradictions.Resolution contradictionResolution(AgentConfiguration.DreamConfig dreamConfig, String agentId) {
        String configured = dreamConfig.getContradictionResolution();
        var resolution = UserMemoryContradictions.Resolution.fromConfig(configured);
        if (resolution == null) {
            LOGGER.warnf("[DREAM] Agent '%s' sets userMemoryConfig.dream.contradictionResolution='%s', which is not one of [%s]; "
                    + "using '%s' (detect and log only).", LogSanitizer.sanitize(agentId), LogSanitizer.sanitize(configured),
                    UserMemoryContradictions.Resolution.allowedValues(), UserMemoryContradictions.Resolution.KEEP_NEWEST.configValue());
            return UserMemoryContradictions.Resolution.KEEP_NEWEST;
        }
        return resolution;
    }

    /**
     * The entries no mail-started conversation wrote
     * ({@link UserMemoryEntry#isTainted()}).
     */
    private static List<UserMemoryEntry> untainted(List<UserMemoryEntry> entries) {
        if (entries.stream().noneMatch(UserMemoryEntry::isTainted)) {
            return entries;
        }
        return entries.stream().filter(e -> !e.isTainted()).toList();
    }

    /** The entries no contradiction holds back from consolidation. */
    private static List<UserMemoryEntry> acceptedOnly(List<UserMemoryEntry> entries) {
        if (entries.stream().allMatch(e -> e.assessment() == UserMemoryEntry.Assessment.ACCEPTED)) {
            return entries;
        }
        return entries.stream().filter(e -> e.assessment() == UserMemoryEntry.Assessment.ACCEPTED).toList();
    }

    /**
     * Outcome of the summarization phase.
     *
     * @param entriesReduced
     *            net number of entries removed by consolidation
     * @param estimatedCostUsd
     *            estimated dollar spend of this phase
     * @param error
     *            {@code null} on success; a human-readable cause when the phase was
     *            aborted, so the caller can fail the schedule fire instead of
     *            reporting a silent no-op
     */
    record SummarizationOutcome(int entriesReduced, double estimatedCostUsd, String error) {
    }

    /**
     * Summarize related interactions using LLM-driven consolidation. Groups entries
     * by the configured strategy, calls the LLM to distill each group, and
     * atomically replaces originals with consolidated entries.
     *
     * <p>
     * Safety guarantees:
     * <ul>
     * <li>New entries are inserted BEFORE originals are deleted</li>
     * <li>If insert fails, originals are preserved</li>
     * <li>If LLM returns empty/garbage, the group is skipped</li>
     * <li>If LLM returns as many entries as the input or more, the group is
     * skipped; an answer above {@code summarizeTargetEntries} is kept whole, never
     * truncated</li>
     * <li>A consolidated entry whose key lands on one of the group's originals
     * overwrites it in place and that original is NOT deleted afterwards; a key
     * that would land on a memory outside the group skips the group untouched</li>
     * <li>Consolidated entries sharing a key are merged, not overwritten</li>
     * <li>Cost bounded by {@code maxCostPerRun} (estimated from token usage), plus
     * the deprecated {@code maxSummarizationCalls} when a config sets it</li>
     * <li>A <em>permanent</em> LLM failure (auth, endpoint, unknown model) aborts
     * the phase and is reported, never swallowed</li>
     * <li>A <em>transient</em> LLM failure (rate limit, timeout, 5xx) skips its
     * group and is logged, but does not fail the cycle — see
     * {@link #isTransientLlmFailure}</li>
     * </ul>
     */
    private SummarizationOutcome summarizeInteractions(String userId, String agentId,
                                                       List<UserMemoryEntry> entries,
                                                       AgentConfiguration.DreamConfig config, AtomicInteger conflicts) {
        int totalConsolidated = 0;
        int llmCallsMade = 0;
        int transientFailures = 0;
        double estimatedCostAccumulated = 0.0;

        // 1. Build groups
        Map<String, List<UserMemoryEntry>> groups = buildGroups(entries, config);

        for (var group : groups.entrySet()) {
            List<UserMemoryEntry> groupEntries = group.getValue();

            // Skip groups below threshold
            if (groupEntries.size() < config.getSummarizeMinEntries()) {
                continue;
            }

            // Respect cost ceiling (soft cap: checked before each call, so the
            // last call may push total slightly over — this is by design, since
            // we cannot know output cost before the call). This dollar budget is
            // the primary ceiling, because a call count says nothing about spend.
            if (estimatedCostAccumulated >= config.getMaxCostPerRun()) {
                LOGGER.infof("[DREAM] Cost ceiling ($%.4f >= $%.2f) reached for user='%s' " +
                        "after %d calls", estimatedCostAccumulated, config.getMaxCostPerRun(), LogSanitizer.sanitize(userId), llmCallsMade);
                break;
            }

            // Deprecated secondary backstop: a stored configuration that explicitly
            // sets maxSummarizationCalls asked for a hard call ceiling, and silently
            // dropping it would let "at most 3 calls" turn into hundreds under the
            // dollar budget alone. Configs that never set it are bounded by
            // maxCostPerRun only — the field's default value caps nothing.
            if (config.isMaxSummarizationCallsSet() && llmCallsMade >= config.getMaxSummarizationCalls()) {
                LOGGER.warnf("[DREAM] Legacy call ceiling maxSummarizationCalls=%d reached for user='%s' "
                        + "after $%.4f of an allowed $%.2f. This field is deprecated — configure maxCostPerRun "
                        + "instead, which bounds actual spend.",
                        config.getMaxSummarizationCalls(), LogSanitizer.sanitize(userId), estimatedCostAccumulated, config.getMaxCostPerRun());
                break;
            }

            // The tenant's monthly cost budget, asked like the LLM task and tool-call
            // gates ask it. A spent budget (or a quota store that cannot answer) ends
            // the phase exactly as maxCostPerRun does — not a failed cycle.
            if (tenantBudgetSpent(userId)) {
                break;
            }

            // 2. Build content: JSON array of entries. With citeSources each entry is
            // numbered ("ref") and the model is asked to cite those numbers.
            boolean cite = config.isCiteSources();
            String content = cite ? buildCitedEntriesJson(groupEntries) : buildEntriesJson(groupEntries);
            String instructions = consolidationInstructions(config, groupEntries.size()) + (cite ? CITATION_INSTRUCTIONS : "");

            // 3. Call LLM. Dream is a background job with no parent LLM task to
            // inherit credentials from, so the model parameters come from the
            // agent's dream config (finding I1/F13). A PERMANENT failure is almost
            // always a configuration fault that would repeat for every remaining
            // group — abort the phase, log at ERROR and report it upward so the
            // schedule fire is marked FAILED, instead of leaving Dream to look
            // like it ran and simply found nothing to do. A TRANSIENT failure
            // (rate limit, timeout, 5xx) is not a fault of the configuration and
            // must not be reported as a failed fire: three of them in a row would
            // exhaust the schedule's retry budget and dead-letter the user's dream
            // schedule for good over what is typically a minutes-long provider blip.
            if (UnpricedCallPolicy.check(PriceOverride.ofUnlessNegative(config.getInputPricePer1M(), config.getOutputPricePer1M(),
                    "userMemoryConfig.dream of agent " + LogSanitizer.sanitize(agentId)), config.getLlmProvider(), config.getLlmModel(), null,
                    config.getMaxCostPerRun() > 0, "dream") != null) {
                LOGGER.warnf("[DREAM] Consolidation for user %s skipped: the model is unpriced and strict pricing refuses it",
                        LogSanitizer.sanitize(userId));
                break;
            }
            SummarizationService.SummarizationResult llmResult;
            // Counted before the call: one that fails may have been billed all the same.
            llmCallsMade++;
            try {
                llmResult = summarizationService.summarizeWithUsage(
                        content, instructions,
                        config.getLlmProvider(), config.getLlmModel(),
                        config.getParameters(), SecretAccess.agent(agentId));
            } catch (Exception e) {
                summarizationFailedCounter.increment();
                if (isTransientLlmFailure(e)) {
                    transientFailures++;
                    LOGGER.warnf(e, "[DREAM] Memory consolidation LLM call failed transiently for user='%s', group='%s' "
                            + "(provider=%s, model=%s). Original entries are preserved; skipping this group and continuing. "
                            + "The cycle is NOT marked failed, so a provider blip cannot dead-letter the dream schedule.",
                            userId, group.getKey(), config.getLlmProvider(), config.getLlmModel());
                    continue;
                }
                LOGGER.errorf(e, "[DREAM] Memory consolidation LLM call failed for user='%s', group='%s' "
                        + "(provider=%s, model=%s, configured parameter keys=%s). Original entries are preserved and "
                        + "consolidation is ABORTED for this cycle. If this is an authentication or endpoint error, set the "
                        + "credentials on the agent under userMemoryConfig.dream.parameters (e.g. \"apiKey\": \"${vault:my-key}\") "
                        + "— a background dream cycle has no parent LLM task to inherit them from.",
                        LogSanitizer.sanitize(userId), LogSanitizer.sanitize(group.getKey()), config.getLlmProvider(), config.getLlmModel(),
                        parameterKeys(config));
                return new SummarizationOutcome(totalConsolidated, estimatedCostAccumulated,
                        "Memory consolidation LLM call failed (" + config.getLlmProvider() + "/" + config.getLlmModel() + "): "
                                + e.getMessage());
            }
            estimatedCostAccumulated += runCost(llmResult, content.length(), config.getInputPricePer1M(), config.getOutputPricePer1M());
            meterTenantCost(llmResult, content.length(), config);

            // 4. Parse response (handles markdown fences, validates output). Two
            // consolidated entries with the same key would upsert onto the same
            // document, the second silently overwriting the first — so they are
            // merged here, never dropped. With citeSources the citation check reads the
            // objects as the model wrote them, BEFORE the merge: merging unions their
            // sources, so an object citing nothing (or the wrong entry) would
            // otherwise borrow a sibling's citations and pass.
            List<ConsolidatedEntry> parsed = cite
                    ? parseCitedConsolidatedEntries(llmResult.summary())
                    : parseConsolidatedEntries(llmResult.summary());
            List<ConsolidatedEntry> consolidated = mergeDuplicateKeys(parsed);

            if (consolidated.isEmpty()) {
                LOGGER.warnf("[DREAM] Summarization returned empty/invalid result for " +
                        "user='%s', group='%s'. Preserving original entries.", LogSanitizer.sanitize(userId), LogSanitizer.sanitize(group.getKey()));
                continue;
            }

            // 4b. citeSources: every consolidated entry must cite the originals it came
            // from, and every number it states must appear in them verbatim. The
            // originals are deleted below, so by default a failing group is skipped.
            if (cite) {
                SummaryCitations.Result check = checkCitations(parsed, groupEntries);
                String outcome = SummaryCitations.OUTCOME_PASSED;
                if (!check.valid()) {
                    var policy = SummaryCitations.OnValidationFailure.parse(config.getOnValidationFailure(),
                            SummaryCitations.OnValidationFailure.fallback_to_previous);
                    LOGGER.warnf("[DREAM] Consolidation of group '%s' for user='%s' failed the citation check (%d problem(s)); "
                            + "onValidationFailure=%s", LogSanitizer.sanitize(group.getKey()), LogSanitizer.sanitize(userId),
                            check.problems().size(), policy);
                    // The problems quote the model's text and the user's memory keys: content,
                    // so DEBUG only, sanitised and capped.
                    LOGGER.debugf("[DREAM] Citation problems for group '%s': %s", LogSanitizer.sanitize(group.getKey()),
                            LogSanitizer.sanitize(check.describe()));
                    outcome = policy == SummaryCitations.OnValidationFailure.keep ? SummaryCitations.OUTCOME_KEPT : SummaryCitations.OUTCOME_FALLBACK;
                    // A retry is a consolidation call like any other: bounded by the same
                    // three ceilings, and its cost counts toward maxCostPerRun.
                    if (policy == SummaryCitations.OnValidationFailure.retry_once && estimatedCostAccumulated < config.getMaxCostPerRun()
                            && !(config.isMaxSummarizationCallsSet() && llmCallsMade >= config.getMaxSummarizationCalls())
                            && !tenantBudgetSpent(userId)) {
                        llmCallsMade++;
                        try {
                            var second = summarizationService.summarizeWithUsage(content, instructions + citationRetryFeedback(check),
                                    config.getLlmProvider(), config.getLlmModel(), config.getParameters(), SecretAccess.agent(agentId));
                            estimatedCostAccumulated += runCost(second, content.length(), config.getInputPricePer1M(),
                                    config.getOutputPricePer1M());
                            meterTenantCost(second, content.length(), config);
                            List<ConsolidatedEntry> retriedParsed = parseCitedConsolidatedEntries(second.summary());
                            List<ConsolidatedEntry> retried = mergeDuplicateKeys(retriedParsed);
                            if (!retried.isEmpty() && checkCitations(retriedParsed, groupEntries).valid()) {
                                consolidated = retried;
                                outcome = SummaryCitations.OUTCOME_RETRIED;
                            }
                        } catch (Exception e) {
                            summarizationFailedCounter.increment();
                            if (isGrantRefusal(e)) {
                                // The grant was narrowed after the first call: permanent, so the
                                // phase fails. The groups already consolidated stay done (#1179).
                                LOGGER.errorf("[DREAM] Citation retry for user='%s', group='%s' was refused a vault secret; "
                                        + "consolidation is ABORTED for this cycle", LogSanitizer.sanitize(userId),
                                        LogSanitizer.sanitize(group.getKey()));
                                return new SummarizationOutcome(totalConsolidated, estimatedCostAccumulated,
                                        "Memory consolidation citation retry was refused a vault secret (" + config.getLlmProvider() + "/"
                                                + config.getLlmModel() + "): " + e.getMessage());
                            }
                            // Otherwise the first call of this group succeeded, so this is no
                            // configuration fault to abort the phase over: the group is skipped.
                            LOGGER.warnf("[DREAM] Citation retry for user='%s', group='%s' failed (%s). Original entries are preserved.",
                                    LogSanitizer.sanitize(userId), LogSanitizer.sanitize(group.getKey()), e.getClass().getSimpleName());
                        }
                    }
                }
                SummaryCitations.count(meterRegistry, SummaryCitations.SOURCE_DREAM, outcome);
                if (SummaryCitations.OUTCOME_FALLBACK.equals(outcome)) {
                    continue;
                }
            }

            // 5. Validate: consolidated must be fewer than originals
            if (consolidated.size() >= groupEntries.size()) {
                LOGGER.warnf("[DREAM] LLM returned %d entries (>= %d originals). " +
                        "Skipping group '%s'.", consolidated.size(), groupEntries.size(), LogSanitizer.sanitize(group.getKey()));
                continue;
            }

            // 5b. An answer made only of originals repeated verbatim merged nothing, so
            // it may only drop originals that were exact duplicates of what it kept.
            // Seen live: a small model "consolidated" four coffee preferences by
            // returning three of them unchanged, and "no sugar" was gone. Refuse that.
            if (verbatimSubsetDroppingFacts(consolidated, groupEntries)) {
                LOGGER.warnf("[DREAM] Consolidation of group '%s' for user='%s' repeated %d of %d originals verbatim and "
                        + "dropped the rest, which were not duplicates. Skipping the group.", LogSanitizer.sanitize(group.getKey()),
                        LogSanitizer.sanitize(userId), consolidated.size(), groupEntries.size());
                continue;
            }

            // 5c. A consolidated key in the document library's namespace would create or
            // overwrite a memory card, which only the library writes.
            if (consolidated.stream().anyMatch(c -> UserMemoryWriteRules.isDocumentCardKey(c.key()))) {
                LOGGER.warnf("[DREAM] Consolidation of group '%s' for user='%s' named a key starting with '%s', which belongs to the "
                        + "document library. Skipping the group.", LogSanitizer.sanitize(group.getKey()), LogSanitizer.sanitize(userId),
                        UserMemoryWriteRules.DOCUMENT_CARD_KEY_PREFIX);
                continue;
            }

            // 6. summarizeTargetEntries is communicated to the model in the prompt
            // (consolidationInstructions). An answer above it is NOT truncated: the
            // originals are deleted below, so cutting the list would silently throw
            // away facts the model preserved. More entries than the target but fewer
            // than the originals is still a reduction, and it is kept whole.
            int target = Math.max(1, config.getSummarizeTargetEntries());
            if (consolidated.size() > target) {
                LOGGER.debugf("[DREAM] Group '%s' consolidated to %d entries (target %d) — kept whole, never truncated.",
                        LogSanitizer.sanitize(group.getKey()), consolidated.size(), target);
            }

            // 7. SAFETY: Insert new entries FIRST
            // Derive provenance from the group. Visibility is the most restrictive
            // of the originals and is NEVER widened (finding G8): a self-scoped
            // memory belongs to exactly one agent, so it may only ever be merged
            // with entries of that same agent — buildGroups guarantees that by
            // splitting self-scoped groups per sourceAgentId.
            Visibility mergedVisibility = mostRestrictiveVisibility(groupEntries);
            Set<String> distinctAgents = groupEntries.stream()
                    .map(UserMemoryEntry::sourceAgentId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            // A merge of several agents' entries is the housekeeping agent's own model
            // text. Credited to the first original, it read as the user's (no owner) or
            // as that agent's, and a reader that requires peer verification loaded the
            // other agents' unsigned facts with it.
            String sourceAgent = distinctAgents.size() == 1
                    ? distinctAgents.iterator().next()
                    : distinctAgents.isEmpty() ? null : agentId;
            // Who wrote the merged text goes by who wrote the originals' values, not by
            // who owns them: a user's global key an agent overwrote keeps the user as
            // owner, and a merge of it written as no agent's passed that agent's text to
            // every verifying reader as the user's.
            Set<String> distinctWriters = groupEntries.stream()
                    .map(UserMemoryEntry::lastWriterAgentId)
                    .filter(id -> id != null && !id.isBlank())
                    .collect(Collectors.toSet());
            String writer = distinctWriters.size() == 1
                    ? distinctWriters.iterator().next()
                    : distinctWriters.isEmpty() ? null : agentId;
            // Defence in depth: should a future grouping change ever hand us a
            // self-scoped group spanning several agents, skip it rather than
            // widen it — a privacy boundary must fail closed.
            if (distinctAgents.size() > 1 && mergedVisibility == Visibility.self) {
                LOGGER.errorf("[DREAM] Refusing to merge self-scoped entries from %d agents for user='%s', "
                        + "group='%s' — that would expose one agent's private memories to the others.",
                        distinctAgents.size(), LogSanitizer.sanitize(userId), LogSanitizer.sanitize(group.getKey()));
                continue;
            }

            // A consolidated entry is written with an UPSERT, so its key decides which
            // existing document it lands on. Models naturally reuse an original's key
            // ("coffee" for a merged coffee preference), and the upsert then overwrites
            // that original in place — which the previous "delete every original"
            // step went on to delete as well, wiping the consolidated entry with it.
            // Resolve every target up front: an original may be reused (and is then
            // exempt from deletion); anything OUTSIDE this group — another category,
            // another agent's global entry — must not be touched, so the group is
            // skipped instead.
            Map<String, UserMemoryEntry> originalsById = groupEntries.stream()
                    .filter(e -> e.id() != null)
                    .collect(Collectors.toMap(UserMemoryEntry::id, e -> e, (a, b) -> a, LinkedHashMap::new));
            Map<String, UserMemoryEntry> reusedOriginals = new LinkedHashMap<>();
            String collidingKey;
            String changedOriginal;
            try {
                List<UserMemoryEntry> userEntries = userMemoryStore.getAllEntries(userId);
                // The model consolidated the values this cycle read before the LLM call,
                // which takes seconds. An original the conversation rewrote (or deleted)
                // since then carries a fact the consolidation never saw: writing the
                // consolidation over it, or deleting it afterwards, would lose that fact.
                changedOriginal = firstChangedSince(groupEntries, userEntries);
                collidingKey = null;
                for (var entry : consolidated) {
                    UserMemoryEntry existing = findUpsertTarget(userEntries, entry.key(), mergedVisibility, sourceAgent);
                    if (existing == null) {
                        continue;
                    }
                    if (existing.id() != null && originalsById.containsKey(existing.id())) {
                        reusedOriginals.put(existing.id(), existing);
                    } else {
                        collidingKey = entry.key();
                        break;
                    }
                }
            } catch (Exception e) {
                LOGGER.warnf("[DREAM] Could not resolve consolidation targets for user='%s', group='%s': %s. Originals preserved.",
                        LogSanitizer.sanitize(userId), LogSanitizer.sanitize(group.getKey()), e.getMessage());
                continue;
            }
            if (changedOriginal != null) {
                recordConflict(conflicts, userId, "group '" + LogSanitizer.sanitize(group.getKey()) + "': entry '"
                        + LogSanitizer.sanitize(changedOriginal) + "' changed during the LLM call; the group is skipped untouched");
                continue;
            }
            if (collidingKey != null) {
                LOGGER.warnf("[DREAM] Consolidated key '%s' for user='%s', group='%s' would overwrite a memory outside this group. "
                        + "Skipping the group — nothing was changed.", LogSanitizer.sanitize(collidingKey), LogSanitizer.sanitize(userId),
                        LogSanitizer.sanitize(group.getKey()));
                continue;
            }

            Instant earliestCreated = groupEntries.stream()
                    .map(UserMemoryEntry::createdAt)
                    .filter(Objects::nonNull)
                    .min(Instant::compareTo).orElse(Instant.now());
            // Merge groupIds from all originals to preserve group-scoped reachability
            List<String> mergedGroupIds = groupEntries.stream()
                    .map(UserMemoryEntry::groupIds)
                    .filter(Objects::nonNull)
                    .flatMap(Collection::stream)
                    .distinct()
                    .collect(Collectors.toList());

            // Ids of documents this cycle CREATED (to delete on rollback) and of
            // originals it OVERWROTE in place (to restore on rollback, and to keep
            // when the originals are deleted).
            List<String> createdIds = new ArrayList<>();
            Set<String> overwrittenOriginalIds = new LinkedHashSet<>();
            try {
                for (var entry : consolidated) {
                    // Derived from every original in the group: tainted when any of them is
                    // (UserMemoryEntry#origin), so a consolidation cannot launder one.
                    var consolidatedEntry = new UserMemoryEntry(
                            null, userId, entry.key(), entry.value(),
                            groupEntries.getFirst().category(),
                            mergedVisibility, sourceAgent, mergedGroupIds,
                            "dream-consolidation", false, 0,
                            earliestCreated, Instant.now(), writer).withOrigin(UserMemoryEntry.originOf(groupEntries));
                    var toWrite = cite ? consolidatedEntry.withSourceEntryIds(sourceEntryIds(entry, groupEntries)) : consolidatedEntry;
                    // An entry that reuses an original is meant to overwrite it. Any other
                    // entry must be new: the collision check above ran before this write,
                    // so a memory a conversation, REST or MCP created with this key in the
                    // meantime would otherwise be overwritten — and, not being one of the
                    // originals, never restored by the rollback. insertIfAbsent refuses
                    // atomically instead.
                    boolean reusesOriginal = reusedOriginals.values().stream().anyMatch(o -> entry.key().equals(o.key()));
                    if (!reusesOriginal) {
                        String id = userMemoryStore.insertIfAbsent(toWrite);
                        if (id == null) {
                            throw new IllegalStateException("a memory with key '" + LogSanitizer.sanitize(entry.key())
                                    + "' appeared outside this group while consolidating");
                        }
                        createdIds.add(id);
                        continue;
                    }
                    // Overwrite the original in place only if it is still the version the
                    // model consolidated — a compare-and-set on updatedAt, never a blind
                    // upsert onto whatever is stored under that id by now.
                    UserMemoryEntry reused = reusedOriginals.values().stream().filter(o -> entry.key().equals(o.key())).findFirst()
                            .orElseThrow();
                    UserMemoryEntry snapshot = originalsById.getOrDefault(reused.id(), reused);
                    if (!userMemoryStore.replaceIfUnchanged(reused.id(), toWrite, snapshot.updatedAt())) {
                        throw new ConsolidationConflictException(entry.key());
                    }
                    overwrittenOriginalIds.add(reused.id());
                }
            } catch (ConsolidationConflictException e) {
                recordConflict(conflicts, userId, "group '" + LogSanitizer.sanitize(group.getKey()) + "': entry '"
                        + LogSanitizer.sanitize(e.key) + "' changed before the consolidation could replace it; rolled back");
                rollback(createdIds, overwrittenOriginalIds, reusedOriginals);
                continue;
            } catch (Exception e) {
                LOGGER.warnf("[DREAM] Failed to insert consolidated entries for " +
                        "user='%s', group='%s': %s. Rolling back %d insert(s) and restoring %d overwritten original(s).",
                        LogSanitizer.sanitize(userId), LogSanitizer.sanitize(group.getKey()), e.getMessage(), createdIds.size(),
                        overwrittenOriginalIds.size());
                rollback(createdIds, overwrittenOriginalIds, reusedOriginals);
                continue; // Insert failed → don't delete anything
            }

            // 8. Delete originals (only after ALL inserts succeeded) — except those
            // that now HOLD a consolidated entry: deleting them would delete the
            // consolidation itself.
            int actualDeleted = 0;
            for (var original : groupEntries) {
                if (original.id() != null && overwrittenOriginalIds.contains(original.id())) {
                    continue;
                }
                try {
                    // Conditional: an original rewritten since the cycle read it holds a fact
                    // the consolidation does not contain. Keeping it leaves a duplicate the
                    // next cycle reconciles; deleting it would lose the fact for good.
                    if (!userMemoryStore.deleteEntryIfUnchanged(original.id(), original.updatedAt())) {
                        recordConflict(conflicts, userId, "entry '" + LogSanitizer.sanitize(original.key())
                                + "' was written during consolidation; kept");
                        continue;
                    }
                    actualDeleted++;
                } catch (Exception e) {
                    LOGGER.warnf("[DREAM] Failed to delete original entry '%s': %s. " +
                            "Duplicate may remain until next dream cycle.",
                            original.id(), e.getMessage());
                }
            }

            // Track actual reduction (not intent) for accurate metrics: entries
            // removed minus entries newly created. Reused originals are neither.
            int reduced = actualDeleted - createdIds.size();
            if (reduced > 0) {
                totalConsolidated += reduced;
                entriesSummarizedCounter.increment(reduced);
            }
        }

        if (transientFailures > 0) {
            LOGGER.warnf("[DREAM] %d of %d groups were skipped for user='%s' after transient LLM failures — "
                    + "they are retried on the next dream cycle.", transientFailures, groups.size(), LogSanitizer.sanitize(userId));
        }

        return new SummarizationOutcome(totalConsolidated, estimatedCostAccumulated, null);
    }

    /**
     * Transient-failure signatures in an exception message — throttling, timeouts
     * and server-side 5xx, which resolve on their own. A deliberately simpler,
     * message-only counterpart of {@code RetryConfiguration.isRetryableError}
     * (which classifies through {@code LlmFailureClassifier} and is what
     * {@code CascadingModelExecutor} uses).
     */
    private static final Pattern TRANSIENT_LLM_FAILURE = Pattern.compile(
            "timeout|timed out|rate limit|too many requests|429|50[234]|529|overloaded|temporarily unavailable",
            Pattern.CASE_INSENSITIVE);

    /**
     * Whether a vault grant refusal is anywhere in {@code throwable}'s cause chain
     * (bounded, as in {@link #isTransientLlmFailure}).
     */
    static boolean isGrantRefusal(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 10; depth++, current = current.getCause()) {
            // A secret that is changing (a rotation or a grant edit settling) is a
            // temporary invalidation conflict, though it extends the refusal type: not a
            // refusal. See isSecretChanging.
            if (current instanceof SecretResolver.SecretNotGrantedException && !(current instanceof SecretResolver.SecretChangingException)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * Whether a secret that was being rotated, or whose grant was being edited, is
     * anywhere in {@code throwable}'s cause chain: the conflict is temporary, and
     * the next attempt reads the settled secret.
     */
    static boolean isSecretChanging(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < 10; depth++, current = current.getCause()) {
            if (current instanceof SecretResolver.SecretChangingException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * Whether an LLM failure is transient (retry later succeeds) rather than a
     * permanent configuration fault (bad credentials, wrong endpoint, unknown
     * model). Only the latter should fail the schedule fire, because a FAILED fire
     * consumes the schedule's dead-letter budget.
     * <p>
     * {@link UnknownHostException} is deliberately NOT transient, though it sits
     * beside the ones that are. A hostname that does not resolve is a wrong
     * endpoint — the very example this javadoc gives for "permanent" — so treating
     * it as transient made every cycle skip its groups and report SUCCESS forever:
     * the schedule never retried, never dead-lettered, and the operator never
     * learned the endpoint was misconfigured. The classifier contradicted its own
     * stated contract.
     * <p>
     * {@link ConnectException} stays transient by contrast: the host resolved and
     * refused, which is what a restarting or briefly unreachable service looks
     * like.
     */
    static boolean isTransientLlmFailure(Throwable throwable) {
        if (isGrantRefusal(throwable)) {
            // A vault grant refusal is configuration, never a blip — even when the
            // secret's name, quoted by a wrapping exception's message, contains "429"
            // or "timeout". So the whole chain is checked before any message (#1179).
            return false;
        }
        if (isSecretChanging(throwable)) {
            // Settled by the next cycle, before any message is matched: the name
            // quoted in its message must not decide either way.
            return true;
        }
        Throwable current = throwable;
        // Bounded walk — a self-referential cause chain must not spin forever.
        for (int depth = 0; current != null && depth < 10; depth++, current = current.getCause()) {
            if (current instanceof SocketTimeoutException || current instanceof TimeoutException || current instanceof ConnectException) {
                return true;
            }
            if (LlmFailureClassifier.isDroppedConnection(current)) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && TRANSIENT_LLM_FAILURE.matcher(message).find()) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * The configured model parameter <i>keys</i> — never the values, which hold
     * credentials. Used to make a failure diagnosable without leaking secrets.
     */
    private static String parameterKeys(AgentConfiguration.DreamConfig config) {
        var parameters = config.getParameters();
        return parameters == null || parameters.isEmpty() ? "<none configured>" : parameters.keySet().toString();
    }

    /**
     * Upper-bound input price, USD per 1M tokens, used when the dream config does
     * not name its model's price: the list price of the most expensive input tier
     * among the mainstream hosted models Dream is configured with (Claude Opus).
     */
    static final double UPPER_BOUND_INPUT_PRICE_PER_1M = 15.0;

    /** Upper-bound output price, USD per 1M tokens — see above (Claude Opus). */
    static final double UPPER_BOUND_OUTPUT_PRICE_PER_1M = 75.0;

    /**
     * Characters per token assumed when the provider reports no usage. Three, not
     * the usual four: four is an English-prose average, and JSON, code and most
     * other languages pack fewer characters into a token — an estimate that is
     * meant to bound spend must not be the one that undercounts.
     */
    static final int CHARS_PER_TOKEN_LOWER_BOUND = 3;

    /**
     * The same estimate with the upper-bound prices — for callers and tests that
     * hold no dream config.
     */
    static double estimateCost(SummarizationService.SummarizationResult result, int inputContentLength) {
        return estimateCost(result, inputContentLength, null, null);
    }

    /**
     * Estimate the dollar cost of one consolidation call, for the
     * {@code maxCostPerRun} budget.
     * <p>
     * Input and output tokens are priced separately, at the model's own prices when
     * the dream config names them
     * ({@code inputPricePer1M}/{@code outputPricePer1M}) and otherwise at
     * {@link #UPPER_BOUND_INPUT_PRICE_PER_1M} /
     * {@link #UPPER_BOUND_OUTPUT_PRICE_PER_1M}. The previous flat "$0.01 per 1K
     * tokens, conservative" was not conservative: output tokens of the default
     * model already cost more than that, and a run on a premium model spent two to
     * seven times what the budget believed — so the ceiling meant to stop a run
     * stopped it late. An unpriced estimate now errs high, which only ends a run
     * early.
     * <p>
     * Without reported usage, tokens are estimated from the characters sent and
     * received at {@link #CHARS_PER_TOKEN_LOWER_BOUND} characters per token, priced
     * at the input rate for the prompt and the output rate for the answer.
     *
     * @param result
     *            the LLM result with token usage
     * @param inputContentLength
     *            length of the input text sent to the LLM
     * @param inputPricePer1M
     *            the model's input price, or null/out of range for the upper bound
     * @param outputPricePer1M
     *            the model's output price, or null/out of range for the upper bound
     */
    static double estimateCost(SummarizationService.SummarizationResult result, int inputContentLength, Double inputPricePer1M,
                               Double outputPricePer1M) {
        double inputRate = (isPrice(inputPricePer1M) ? inputPricePer1M : UPPER_BOUND_INPUT_PRICE_PER_1M) / 1_000_000.0;
        double outputRate = (isPrice(outputPricePer1M) ? outputPricePer1M : UPPER_BOUND_OUTPUT_PRICE_PER_1M) / 1_000_000.0;

        if (result.totalTokens() > 0) {
            return result.inputTokens() * inputRate + result.outputTokens() * outputRate;
        }

        int outputLength = result.summary() != null ? result.summary().length() : 0;
        double inputTokens = Math.ceil((double) inputContentLength / CHARS_PER_TOKEN_LOWER_BOUND);
        double outputTokens = Math.ceil((double) outputLength / CHARS_PER_TOKEN_LOWER_BOUND);
        return inputTokens * inputRate + outputTokens * outputRate;
    }

    /**
     * What a call counts against the ceiling of its run: {@link #estimateCost}, and
     * never less than what is billed for it ({@link #pricedCost}), which the
     * catalog may price above the upper bounds.
     */
    static double runCost(SummarizationService.SummarizationResult result, int inputContentLength, Double inputPricePer1M,
                          Double outputPricePer1M) {
        return Math.max(estimateCost(result, inputContentLength, inputPricePer1M, outputPricePer1M),
                pricedCost(result, inputContentLength, inputPricePer1M, outputPricePer1M));
    }

    /** Whether a price is set and within the range a configuration may charge. */
    private static boolean isPrice(Double pricePer1M) {
        return pricePer1M != null && !ConfiguredPrices.isOutOfRange(pricePer1M);
    }

    /**
     * True when the tenant's monthly cost budget no longer allows a model call
     * ({@link TenantQuotaService#checkCostBudget}, the same gate LLM tasks and tool
     * calls ask). Logged; the caller ends the summarization phase.
     */
    private boolean tenantBudgetSpent(String userId) {
        if (tenantQuotaService == null) {
            return false;
        }
        QuotaCheckResult check = tenantQuotaService.checkCostBudget(OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId()));
        if (check.allowed()) {
            return false;
        }
        LOGGER.warnf("[DREAM] Stopping consolidation for user='%s': %s", LogSanitizer.sanitize(userId), check.reason());
        return true;
    }

    /**
     * Charge one consolidation call to the tenant's monthly cost counter — at the
     * dream config's own prices only. {@link #estimateCost} substitutes upper-bound
     * prices for an unpriced model, which is right for ending a run early and wrong
     * for billing: the tenant counter holds priced spend only, exactly as for
     * conversation turns, so an unpriced dream config meters $0 and writes nothing.
     * Never throws — the call already happened.
     * <p>
     * <b>A charge the store could not record is carried, not dropped.</b> A
     * conversation turn keeps it on its step ({@code audit:pending_cost}); a dream
     * run has no conversation, so it is kept in {@link #pendingTenantCost} and
     * added to the next priced consolidation charge. That carry is node-local and
     * in-process: a restart before the store recovers loses it, which
     * {@code docs/tenant-quotas.md} says.
     */
    private void meterTenantCost(SummarizationService.SummarizationResult llmResult, int inputContentLength,
                                 AgentConfiguration.DreamConfig config) {
        if (tenantQuotaService == null) {
            return;
        }
        double cost = pricedCost(llmResult, inputContentLength, config.getInputPricePer1M(), config.getOutputPricePer1M());
        if (!(cost > 0.0) || !Double.isFinite(cost)) {
            return;
        }
        double charge = cost + pendingTenantCost.getAndSet(0.0);
        try {
            QuotaCheckResult result = tenantQuotaService.recordCost(OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId()), charge);
            if (result.accountingUnavailable()) {
                pendingTenantCost.accumulateAndGet(charge, Double::sum);
                LOGGER.warnf("[DREAM] Could not charge $%.6f of consolidation to the tenant cost budget — quota accounting unavailable; "
                        + "carried to the next consolidation charge", charge);
            }
            meterRegistry.counter("eddi.tenant.cost.metering", "outcome",
                    result.accountingUnavailable() ? "unavailable" : result.allowed() ? "recorded" : "over_budget").increment();
            if (!result.accountingUnavailable() && spendSinks != null) {
                spendSinks.fire(new SpendEvent(OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId()), null, null, null, null, null, null,
                        SpendEvent.Kind.DREAM,
                        "dream", charge, 0, llmResult != null ? llmResult.inputTokens() : 0, llmResult != null ? llmResult.outputTokens() : 0,
                        Instant.now()));
            }
        } catch (RuntimeException e) {
            pendingTenantCost.accumulateAndGet(charge, Double::sum);
            meterRegistry.counter("eddi.tenant.cost.metering", "outcome", "error").increment();
            LOGGER.errorf(e, "[DREAM] Could not charge $%.6f of consolidation to the tenant cost budget — carried to the next charge", charge);
        }
    }

    /**
     * Consolidation spend not yet recorded on the tenant's monthly counter because
     * the quota store could not answer; see {@link #meterTenantCost}. Shared by
     * every dream run on this node — the counter is one per tenant, and all of them
     * charge the default tenant.
     */
    private final AtomicReference<Double> pendingTenantCost = new AtomicReference<>(0.0);

    /** Test hook: the consolidation charge still waiting to be recorded. */
    double pendingTenantCost() {
        return pendingTenantCost.get();
    }

    /**
     * The billable cost of one consolidation call: {@link #estimateCost} at the
     * configured prices, with an unconfigured (null, negative or out-of-range)
     * price counting $0 rather than the upper bound. Both unpriced: $0.
     */
    static double pricedCost(SummarizationService.SummarizationResult result, int inputContentLength, Double configuredInput,
                             Double configuredOutput) {
        // Negative is this document's "not set"; the other price stays.
        Double inputPricePer1M = ConfiguredPrices.unlessNegative(configuredInput);
        Double outputPricePer1M = ConfiguredPrices.unlessNegative(configuredOutput);
        // One price out of range voids both, as PriceOverride does.
        boolean usable = !ConfiguredPrices.isOutOfRange(inputPricePer1M) && !ConfiguredPrices.isOutOfRange(outputPricePer1M);
        boolean inputPriced = usable && inputPricePer1M != null;
        boolean outputPriced = usable && outputPricePer1M != null;
        if (!(inputPriced && outputPriced) && result != null && result.usage() != null) {
            // a missing price is completed from the catalog, as everywhere else
            return ModelPriceResolver
                    .price(PriceOverride.ofUnlessNegative(inputPriced ? inputPricePer1M : null, outputPriced ? outputPricePer1M : null),
                            result.usage())
                    .usd();
        }
        if (!inputPriced && !outputPriced) {
            return 0.0;
        }
        return estimateCost(result, inputContentLength, inputPriced ? inputPricePer1M : 0.0, outputPriced ? outputPricePer1M : 0.0);
    }

    /**
     * Build entry groups according to the configured grouping strategy.
     * <p>
     * Whatever the strategy, the result is post-processed by
     * {@link #splitSelfScopedGroupsByAgent} so a {@code self}-scoped memory is
     * never merged with another agent's memories.
     */
    private Map<String, List<UserMemoryEntry>> buildGroups(
                                                           List<UserMemoryEntry> entries,
                                                           AgentConfiguration.DreamConfig config) {

        if ("all".equals(config.getSummarizeGroupBy())) {
            // Single group
            return partitionByReadership(Map.of("all", new ArrayList<>(entries)));
        }

        // Default: group by category (null-safe — legacy entries may lack category)
        Map<String, List<UserMemoryEntry>> byCategory = entries.stream()
                .collect(Collectors.groupingBy(
                        e -> e.category() != null ? e.category() : "fact"));

        if (!config.isPreserveAgentProvenance()) {
            return partitionByReadership(byCategory);
        }

        // Sub-group by agent within each category
        Map<String, List<UserMemoryEntry>> result = new LinkedHashMap<>();
        for (var catGroup : byCategory.entrySet()) {
            catGroup.getValue().stream()
                    .collect(Collectors.groupingBy(e -> e.sourceAgentId() != null ? e.sourceAgentId() : "unknown"))
                    .forEach((agentId, agentEntries) -> result.put(catGroup.getKey() + ":" + agentId, agentEntries));
        }
        return partitionByReadership(result);
    }

    /**
     * The readership boundaries a consolidation must not cross: {@code self}
     * memories per agent ({@link #splitSelfScopedGroupsByAgent}), then
     * {@code group} memories per group set
     * ({@link #splitGroupScopedGroupsByGroupIds}).
     */
    private static Map<String, List<UserMemoryEntry>> partitionByReadership(Map<String, List<UserMemoryEntry>> groups) {
        return splitGroupScopedGroupsByGroupIds(splitSelfScopedGroupsByAgent(groups));
    }

    /**
     * A {@code group}-scoped memory is readable by agents in its groups only. A
     * consolidated entry is stamped with the union of its originals' group ids, so
     * merging a group-A fact with a group-B fact made the A fact readable in B. A
     * bucket whose most restrictive visibility is {@code group} is therefore split
     * by each entry's normalised group-id set; entries that are not group-scoped
     * (global ones) stay together in their own part, so nothing is widened and the
     * union on each part is exactly that part's set.
     */
    static Map<String, List<UserMemoryEntry>> splitGroupScopedGroupsByGroupIds(Map<String, List<UserMemoryEntry>> groups) {
        Map<String, List<UserMemoryEntry>> result = new LinkedHashMap<>();
        for (var group : groups.entrySet()) {
            List<UserMemoryEntry> groupEntries = group.getValue();
            if (groupEntries.isEmpty() || mostRestrictiveVisibility(groupEntries) != Visibility.group) {
                result.put(group.getKey(), groupEntries);
                continue;
            }
            Map<String, List<UserMemoryEntry>> byReaders = groupEntries.stream()
                    .collect(Collectors.groupingBy(DreamService::readershipKey, LinkedHashMap::new, Collectors.toList()));
            if (byReaders.size() <= 1) {
                result.put(group.getKey(), groupEntries);
                continue;
            }
            LOGGER.infof("[DREAM] Group '%s' holds memories of %d different group readerships — consolidating each "
                    + "separately so no group-scoped memory is widened.", LogSanitizer.sanitize(group.getKey()), byReaders.size());
            byReaders.forEach((readers, part) -> result.put(group.getKey() + ":groups[" + readers + "]", part));
        }
        return result;
    }

    /**
     * Global and group-scoped entries never share a key, not even a group entry
     * with no group ids: a global entry can carry the group ids of the conversation
     * it was written in, and in one part with a reader-less group entry the union
     * stamped those ids onto the reader-less fact.
     */
    private static String readershipKey(UserMemoryEntry entry) {
        if (entry.visibility() != Visibility.group) {
            return "global";
        }
        return entry.groupIds() == null
                ? "group:"
                : "group:" + entry.groupIds().stream().filter(Objects::nonNull).distinct().sorted()
                        .collect(Collectors.joining(","));
    }

    /**
     * Privacy boundary (finding G8): a {@code self}-scoped memory is readable only
     * by the agent that wrote it. Consolidating one into a shared entry would
     * either lose it for its owner or — as the previous implementation did by
     * upgrading the merged visibility to {@code global} — expose it to every other
     * agent. Since {@code summarizeGroupBy} defaults to {@code "category"} and
     * {@code preserveAgentProvenance} defaults to {@code false}, cross-agent
     * grouping was the default path, so that widening was the default behaviour.
     * <p>
     * Any group whose most restrictive visibility is {@code self} is therefore
     * split per {@code sourceAgentId}, producing one consolidated entry per
     * contributing agent, each keeping {@code self} and its own provenance. Groups
     * that are already {@code group}- or {@code global}-scoped are left untouched —
     * they were shared to begin with. Entries without a {@code sourceAgentId} are
     * kept in their own bucket rather than folded into an arbitrary agent's.
     */
    private static Map<String, List<UserMemoryEntry>> splitSelfScopedGroupsByAgent(
                                                                                   Map<String, List<UserMemoryEntry>> groups) {
        Map<String, List<UserMemoryEntry>> result = new LinkedHashMap<>();
        for (var group : groups.entrySet()) {
            List<UserMemoryEntry> groupEntries = group.getValue();
            if (groupEntries.isEmpty() || mostRestrictiveVisibility(groupEntries) != Visibility.self) {
                result.put(group.getKey(), groupEntries);
                continue;
            }

            Map<String, List<UserMemoryEntry>> byAgent = groupEntries.stream()
                    .collect(Collectors.groupingBy(e -> e.sourceAgentId() != null ? e.sourceAgentId() : "unknown",
                            LinkedHashMap::new, Collectors.toList()));
            if (byAgent.size() <= 1) {
                result.put(group.getKey(), groupEntries);
                continue;
            }

            LOGGER.infof("[DREAM] Group '%s' holds self-scoped memories from %d agents — consolidating each agent "
                    + "separately so no private memory is widened.", LogSanitizer.sanitize(group.getKey()), byAgent.size());
            byAgent.forEach((agentId, agentEntries) -> result.put(group.getKey() + ":" + agentId, agentEntries));
        }
        return result;
    }

    /**
     * One entry of the model's consolidation answer: a key/value pair and the refs
     * it cites.
     */
    record ConsolidatedEntry(String key, String value, List<Integer> sources) {

        /**
         * {@code sources} are the refs the entry cites ({@code citeSources} only); an
         * element the model wrote that is no ref is kept as {@code null}, so the check
         * can name it.
         */
        ConsolidatedEntry {
            sources = sources == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(sources));
        }

        ConsolidatedEntry(String key, String value) {
            this(key, value, List.of());
        }
    }

    /**
     * Appended to the consolidation instructions when {@code citeSources} is on.
     */
    static final String CITATION_INSTRUCTIONS = "\n\nEvery input entry has a numeric \"ref\". Every object in your answer must also "
            + "carry \"sources\": the refs of the input entries it consolidates, for example "
            + "[{\"key\": \"...\", \"value\": \"...\", \"sources\": [0, 2]}]. "
            + "Copy every number exactly as it appears in its sources: the same digits, separators, sign and percent sign. "
            + "Do not round, convert, add up or otherwise compute numbers. "
            + "Where the sources are ambiguous or do not say, write \"unclear in source\" instead of guessing.";

    /**
     * Appended to the instructions of a {@code retry_once} consolidation call. It
     * restates the Dream answer contract: the rolling summary's feedback asks for
     * cited bullet points, which a model can follow with prose that this parser
     * rejects, wasting the paid retry.
     */
    static String citationRetryFeedback(SummaryCitations.Result result) {
        return "\n\nYour previous answer failed the citation check:\n" + result.describe()
                + "Answer again with only the JSON array: [{\"key\": \"...\", \"value\": \"...\", \"sources\": [0, 2]}]. "
                + "Every object must carry \"sources\" with the refs of the input entries it consolidates, and every number in "
                + "\"value\" must appear exactly as written in the entries it cites. Do not add any text outside the JSON array.";
    }

    /**
     * The {@code citeSources} check of a group's answer: each consolidated entry
     * against the originals it cites, by ref. A source's text is its key and value,
     * as the model was given them.
     * <p>
     * Pass the parsed answer, not {@link #mergeDuplicateKeys}' output: each object
     * must be backed by its own sources. Once two objects sharing a key are merged,
     * either one's numbers are checked against the union of both citation lists.
     * Checking every object on its own also covers the merged entry, whose values
     * and sources are just the two objects' values and sources combined.
     */
    static SummaryCitations.Result checkCitations(List<ConsolidatedEntry> consolidated, List<UserMemoryEntry> originals) {
        List<String> sourceTexts = originals.stream().map(o -> o.key() + ": " + o.value()).toList();
        List<String> problems = new ArrayList<>();
        for (ConsolidatedEntry entry : consolidated) {
            problems.addAll(SummaryCitations.checkConsolidatedEntry(entry.key(), entry.value(), entry.sources(), sourceTexts).problems());
        }
        return new SummaryCitations.Result(problems);
    }

    /**
     * The ids a consolidated entry records: those of the originals it cites, refs
     * that exist only; every original of the group when that leaves none (an answer
     * kept under {@code onValidationFailure: keep}) — the group is still where the
     * entry came from.
     */
    static List<String> sourceEntryIds(ConsolidatedEntry entry, List<UserMemoryEntry> originals) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (Integer ref : entry.sources()) {
            if (ref != null && ref >= 0 && ref < originals.size() && originals.get(ref).id() != null) {
                ids.add(originals.get(ref).id());
            }
        }
        if (ids.isEmpty()) {
            originals.stream().map(UserMemoryEntry::id).filter(Objects::nonNull).forEach(ids::add);
        }
        return new ArrayList<>(ids);
    }

    /**
     * {@link #parseConsolidatedEntries} for a {@code citeSources} answer, which
     * carries a {@code sources} array the plain parser (a list of string maps)
     * would reject. Key and value are read as the plain parser reads them — scalars
     * as text, and any object or array there rejects the whole answer. Other fields
     * are ignored.
     */
    List<ConsolidatedEntry> parseCitedConsolidatedEntries(String llmResponse) {
        String array = jsonArrayOf(llmResponse);
        if (array == null) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(array);
            if (root == null || !root.isArray()) {
                return List.of();
            }
            List<ConsolidatedEntry> result = new ArrayList<>();
            for (JsonNode node : root) {
                if (!node.isObject() || node.path("key").isContainerNode() || node.path("value").isContainerNode()) {
                    return List.of();
                }
                String key = scalarText(node.get("key"));
                String value = scalarText(node.get("value"));
                if (key == null || key.isBlank() || value == null || value.isBlank()) {
                    continue;
                }
                result.add(new ConsolidatedEntry(truncate(key.strip(), MAX_KEY_LENGTH), value.strip(), refs(node.get("sources"))));
            }
            return result;
        } catch (Exception e) {
            // The parser's message quotes the model's answer, i.e. user content: DEBUG
            // only.
            LOGGER.warnf("[DREAM] Failed to parse LLM consolidation response (%s)", e.getClass().getSimpleName());
            LOGGER.debugf("[DREAM] Parse failure detail: %s", LogSanitizer.sanitize(cap(e.getMessage())));
            return List.of();
        }
    }

    private static String scalarText(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    /**
     * The cited refs; an element that is not a small non-negative integer is null.
     */
    private static List<Integer> refs(JsonNode sources) {
        if (sources == null || sources.isNull()) {
            return List.of();
        }
        List<Integer> refs = new ArrayList<>();
        Iterable<JsonNode> items = sources.isArray() ? sources : List.of(sources);
        for (JsonNode ref : items) {
            if (ref.isIntegralNumber() && ref.canConvertToInt()) {
                refs.add(ref.intValue());
            } else if (ref.isTextual() && ref.textValue().strip().matches("\\d{1,9}")) {
                refs.add(Integer.parseInt(ref.textValue().strip()));
            } else {
                refs.add(null);
            }
        }
        return refs;
    }

    /** The JSON array in a model answer, fences and surrounding text removed. */
    private static String jsonArrayOf(String llmResponse) {
        if (llmResponse == null || llmResponse.isBlank()) {
            return null;
        }
        String cleaned = llmResponse.strip();
        if (cleaned.startsWith("```")) {
            int firstNewline = cleaned.indexOf('\n');
            int lastFence = cleaned.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                cleaned = cleaned.substring(firstNewline + 1, lastFence).strip();
            }
        }
        int start = cleaned.indexOf('[');
        int end = cleaned.lastIndexOf(']');
        return start < 0 || end <= start ? null : cleaned.substring(start, end + 1);
    }

    /**
     * Parse the LLM consolidation response into structured entries. Handles
     * markdown fences ({@code ```json ... ```}) and extracts the JSON array;
     * anything unparseable yields an empty list, which the caller treats as "keep
     * the originals".
     */
    List<ConsolidatedEntry> parseConsolidatedEntries(String llmResponse) {
        if (llmResponse == null || llmResponse.isBlank()) {
            return List.of();
        }

        // Strip markdown fences: ```json ... ``` or ``` ... ```
        String cleaned = llmResponse.strip();
        if (cleaned.startsWith("```")) {
            int firstNewline = cleaned.indexOf('\n');
            int lastFence = cleaned.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                cleaned = cleaned.substring(firstNewline + 1, lastFence).strip();
            }
        }

        // Extract JSON array if surrounded by other text
        int start = cleaned.indexOf('[');
        int end = cleaned.lastIndexOf(']');
        if (start < 0 || end <= start) {
            return List.of();
        }
        cleaned = cleaned.substring(start, end + 1);

        try {
            var entries = objectMapper.readValue(cleaned,
                    new TypeReference<List<Map<String, String>>>() {
                    });
            return entries.stream()
                    .filter(m -> m.containsKey("key") && m.containsKey("value"))
                    .filter(m -> m.get("key") != null && !m.get("key").isBlank())
                    .filter(m -> m.get("value") != null && !m.get("value").isBlank())
                    .map(m -> new ConsolidatedEntry(
                            truncate(m.get("key").strip(), MAX_KEY_LENGTH),
                            m.get("value").strip()))
                    .toList();
        } catch (Exception e) {
            LOGGER.warnf("[DREAM] Failed to parse LLM consolidation response: %s",
                    e.getMessage());
            return List.of();
        }
    }

    /**
     * The consolidation instructions for one group: the configured (or default)
     * prompt plus the size bounds. {@code summarizeTargetEntries} used to be
     * enforced only AFTER the call, by truncating the model's answer — the model
     * was never told the number, so a faithful answer with one entry too many lost
     * a fact. It is part of the request instead, and nothing is truncated.
     */
    static String consolidationInstructions(AgentConfiguration.DreamConfig config, int originalCount) {
        int target = Math.max(1, config.getSummarizeTargetEntries());
        String prompt = config.getSummarizationPrompt();
        if (prompt == null || prompt.isBlank()) {
            prompt = AgentConfiguration.DreamConfig.DEFAULT_SUMMARIZATION_PROMPT;
        }
        return prompt + "\n\nYou are given " + originalCount + " entries. Consolidate them into at most "
                + target + " entr" + (target == 1 ? "y" : "ies")
                + ", and in any case fewer than " + originalCount + ". Every important detail must survive in some entry.";
    }

    /**
     * True when every consolidated entry is an original repeated verbatim and at
     * least one left-out original holds a value none of them repeats: such an
     * answer merged nothing, and deleting that original would lose the fact.
     */
    static boolean verbatimSubsetDroppingFacts(List<ConsolidatedEntry> consolidated, List<UserMemoryEntry> originals) {
        boolean allVerbatim = consolidated.stream().allMatch(c -> originals.stream()
                .anyMatch(o -> c.key().equals(o.key()) && c.value().equals(String.valueOf(o.value()))));
        if (!allVerbatim) {
            return false;
        }
        Set<String> keptValues = consolidated.stream().map(c -> normalized(c.value())).collect(Collectors.toSet());
        return originals.stream().anyMatch(o -> !keptValues.contains(normalized(String.valueOf(o.value()))));
    }

    private static String normalized(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Collapses consolidated entries that share a key into one, joining their
     * values. They would otherwise upsert onto the same document, the later one
     * silently overwriting the earlier.
     * <p>
     * Nothing is truncated. A value over {@link #MAX_VALUE_LENGTH} — from the
     * model, or from joining two values — returns an empty list, which the caller
     * treats as "keep the originals": cutting it would lose the tail's facts while
     * the originals are deleted anyway.
     */
    static List<ConsolidatedEntry> mergeDuplicateKeys(List<ConsolidatedEntry> entries) {
        // StringBuilder accumulation with the length checked on every append: merging
        // by string concatenation copied the whole prefix per duplicate (quadratic in
        // a response full of repeated keys) and only checked the cap at the end.
        Map<String, StringBuilder> byKey = new LinkedHashMap<>();
        Map<String, LinkedHashSet<Integer>> sourcesByKey = new HashMap<>();
        for (ConsolidatedEntry entry : entries) {
            String value = entry.value() == null ? "" : entry.value();
            StringBuilder merged = byKey.get(entry.key());
            if (merged == null) {
                merged = new StringBuilder(value);
                byKey.put(entry.key(), merged);
            } else if (!value.contentEquals(merged)) {
                merged.append("; ").append(value);
            }
            sourcesByKey.computeIfAbsent(entry.key(), k -> new LinkedHashSet<>()).addAll(entry.sources());
            if (merged.length() > MAX_VALUE_LENGTH) {
                LOGGER.warnf("[DREAM] A consolidated value exceeds %d characters; keeping the originals rather than cutting it.",
                        MAX_VALUE_LENGTH);
                return List.of();
            }
        }
        return byKey.entrySet().stream()
                .map(e -> new ConsolidatedEntry(e.getKey(), e.getValue().toString(), new ArrayList<>(sourcesByKey.get(e.getKey())))).toList();
    }

    /**
     * The existing entry an upsert of {@code key} with the given visibility and
     * owner would overwrite, or {@code null} when it would insert. Mirrors the
     * stores' upsert identity: one shared document per {@code (userId, key)} for
     * {@code global}; one document per {@code (userId, key, sourceAgentId)} among
     * the non-global entries otherwise.
     */
    static UserMemoryEntry findUpsertTarget(List<UserMemoryEntry> userEntries, String key, Visibility visibility, String sourceAgentId) {
        for (UserMemoryEntry existing : userEntries) {
            if (!Objects.equals(key, existing.key())) {
                continue;
            }
            boolean existingIsGlobal = existing.visibility() == Visibility.global;
            boolean sameIdentity = visibility == Visibility.global
                    ? existingIsGlobal
                    : !existingIsGlobal && Objects.equals(sourceAgentId, existing.sourceAgentId());
            if (sameIdentity) {
                return existing;
            }
        }
        return null;
    }

    /**
     * The key of the first entry of {@code snapshot} that is gone from, or carries
     * a different {@code updatedAt} in, {@code current}; null when none changed.
     */
    static String firstChangedSince(List<UserMemoryEntry> snapshot, List<UserMemoryEntry> current) {
        Map<String, UserMemoryEntry> currentById = new HashMap<>();
        for (UserMemoryEntry entry : current) {
            if (entry.id() != null) {
                currentById.put(entry.id(), entry);
            }
        }
        for (UserMemoryEntry original : snapshot) {
            if (original.id() == null) {
                continue;
            }
            UserMemoryEntry now = currentById.get(original.id());
            if (now == null || !Objects.equals(now.updatedAt(), original.updatedAt())) {
                return original.key();
            }
        }
        return null;
    }

    /**
     * Counts a write Dream skipped because the memory changed under it — the user's
     * newer fact wins over the consolidation of an older one.
     */
    private void recordConflict(AtomicInteger conflicts, String userId, String what) {
        conflicts.incrementAndGet();
        conflictsSkippedCounter.increment();
        LOGGER.infof("[DREAM] Skipped for user='%s' to keep a concurrent write: %s", LogSanitizer.sanitize(userId), what);
    }

    /**
     * A reused original changed between the precheck and the compare-and-set that
     * was to replace it.
     */
    private static final class ConsolidationConflictException extends Exception {
        private final String key;

        ConsolidationConflictException(String key) {
            super("memory '" + key + "' changed during consolidation", null, false, false);
            this.key = key;
        }
    }

    /**
     * Undoes a partially written consolidation: deletes the documents it created
     * and writes back the originals it had overwritten in place.
     */
    private void rollback(List<String> createdIds, Set<String> overwrittenOriginalIds, Map<String, UserMemoryEntry> reusedOriginals) {
        for (String createdId : createdIds) {
            if (createdId == null) {
                continue;
            }
            try {
                userMemoryStore.deleteEntry(createdId);
            } catch (Exception rollbackEx) {
                LOGGER.warnf("[DREAM] Rollback delete failed for '%s': %s", createdId, rollbackEx.getMessage());
            }
        }
        for (String originalId : overwrittenOriginalIds) {
            UserMemoryEntry original = reusedOriginals.get(originalId);
            try {
                userMemoryStore.upsert(original);
            } catch (Exception rollbackEx) {
                LOGGER.errorf("[DREAM] Rollback could not restore overwritten original '%s' (key='%s'): %s", originalId,
                        LogSanitizer.sanitize(original.key()), rollbackEx.getMessage());
            }
        }
    }

    /**
     * Determine the most restrictive visibility from a group of entries. Order:
     * self (most restrictive) > group > global (least restrictive).
     */
    static Visibility mostRestrictiveVisibility(List<UserMemoryEntry> entries) {
        boolean hasSelf = entries.stream().anyMatch(e -> e.visibility() == Visibility.self);
        if (hasSelf)
            return Visibility.self;
        boolean hasGroup = entries.stream().anyMatch(e -> e.visibility() == Visibility.group);
        if (hasGroup)
            return Visibility.group;
        return Visibility.global;
    }

    /**
     * Build a JSON array string from memory entries for the LLM prompt. Uses the
     * injected {@link ObjectMapper} for proper serialization.
     */
    /**
     * {@link #buildEntriesJson} with each entry numbered by its position — the ref
     * a {@code citeSources} answer cites. Small integers rather than the stored
     * ids: a model copies {@code 2} reliably, an ObjectId much less so.
     */
    private String buildCitedEntriesJson(List<UserMemoryEntry> entries) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ref", i);
            item.put("key", entries.get(i).key());
            item.put("value", String.valueOf(entries.get(i).value()));
            list.add(item);
        }
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(list);
        } catch (Exception e) {
            LOGGER.warnf("[DREAM] Failed to serialize entries to JSON (%s)", e.getClass().getSimpleName());
            LOGGER.debugf("[DREAM] Serialization failure detail: %s", LogSanitizer.sanitize(cap(e.getMessage())));
            var sb = new StringBuilder("[");
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                sb.append("{\"ref\": ").append(i).append(", \"key\": \"").append(escapeJson(entry.key())).append("\", \"value\": \"")
                        .append(escapeJson(String.valueOf(entry.value()))).append("\"}");
                if (i < entries.size() - 1)
                    sb.append(",");
            }
            sb.append("]");
            return sb.toString();
        }
    }

    private String buildEntriesJson(List<UserMemoryEntry> entries) {
        var list = entries.stream()
                .map(e -> Map.of("key", e.key(), "value", String.valueOf(e.value())))
                .toList();
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(list);
        } catch (Exception e) {
            LOGGER.warnf("[DREAM] Failed to serialize entries to JSON: %s", e.getMessage());
            // Fallback: manual construction for resilience
            var sb = new StringBuilder("[");
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                sb.append("{\"key\": \"").append(escapeJson(entry.key()))
                        .append("\", \"value\": \"").append(escapeJson(String.valueOf(entry.value())))
                        .append("\"}");
                if (i < entries.size() - 1)
                    sb.append(",");
            }
            sb.append("]");
            return sb.toString();
        }
    }

    /**
     * Escape a string for safe inclusion in a JSON value. Uses Jackson's
     * {@link JsonStringEncoder} for complete RFC 8259 compliance (handles all
     * control characters, unicode, etc.).
     */
    static String escapeJson(String text) {
        if (text == null)
            return "";
        return new String(JsonStringEncoder.getInstance().quoteAsString(text));
    }

    /** Truncate a string to maxLength, appending "…" if truncated. */
    static String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength - 1) + "…";
    }

    /**
     * A never-null, always-informative description of a failure.
     * <p>
     * {@code DreamResult.isSuccess()} is {@code error == null}, and
     * {@link Throwable#getMessage()} is null for plenty of real exceptions
     * (NullPointerException among them) — so passing the raw message through made a
     * crashed cycle report itself as a SUCCESSFUL one, and the schedule's failure
     * bookkeeping never ran.
     */
    private static String describe(Throwable e) {
        String message = e.getMessage();
        return (message == null || message.isBlank()) ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + ": " + message;
    }

    /**
     * Current version of an agent, or {@code -1} when it has none. Isolated so the
     * null {@code getCurrentResourceId} contract is handled in one place rather
     * than surfacing as an NPE at the call site.
     */
    private int currentVersionOf(String agentId) throws Exception {
        var currentId = agentStore.getCurrentResourceId(agentId);
        return currentId == null || currentId.getVersion() == null ? -1 : currentId.getVersion();
    }

    /**
     * Result of a dream consolidation cycle.
     *
     * @param estimatedCostUsd
     *            estimated LLM spend of this cycle — reported on the schedule fire
     *            log so the dollar budget is observable
     * @param error
     *            {@code null} on success; otherwise the cause, which the schedule
     *            dispatcher turns into a FAILED fire
     * @param conflictsSkipped
     *            prunes, overwrites and deletes skipped because the memory was
     *            written after the cycle read it — the newer fact is kept
     */
    public record DreamResult(String userId, int entriesPruned, int contradictionsFound, int entriesSummarized, long durationMs,
            double estimatedCostUsd, String error, int conflictsSkipped) {

        /**
         * The shape before {@code conflictsSkipped}, reported as 0.
         */
        public DreamResult(String userId, int entriesPruned, int contradictionsFound, int entriesSummarized, long durationMs,
                double estimatedCostUsd, String error) {
            this(userId, entriesPruned, contradictionsFound, entriesSummarized, durationMs, estimatedCostUsd, error, 0);
        }

        public boolean isSuccess() {
            return error == null;
        }
    }

    /** At most 300 characters of a diagnostic message, null-safe. */
    private static String cap(String message) {
        return message != null && message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }
}
