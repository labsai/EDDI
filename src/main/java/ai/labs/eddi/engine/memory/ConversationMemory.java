/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.audit.IAuditEntryCollector;
import ai.labs.eddi.engine.continuation.ContinuationPolicy;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionPolicy;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.TurnOrigin;

import java.time.Instant;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Objects;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * @author ginccc
 */
public class ConversationMemory implements IConversationMemory {
    /**
     * Step data key holding the conversation-property changes a turn made: for each
     * changed key its value {@code before} and {@code after} the turn (a serialized
     * {@link Property}, or {@code null} when absent). {@link #undoLastStep()}
     * reverts it and {@link #redoLastStep()} re-applies it. Stored uncommitted and
     * non-public, so the LLM never sees it.
     */
    public static final String KEY_PROPERTY_CHANGES = "properties:changes";
    private static final ObjectMapper PROPERTY_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private String conversationId;
    private final String agentId;
    /**
     * The version the next turn runs on. Not final: a conversation follows
     * compatible versions of its agent — see {@link #switchAgentVersion(Integer)}.
     */
    private Integer agentVersion;
    private Integer compatibilityGeneration;
    private Integer staleDescriptorAgentVersion;
    /** See {@link #takePreviousAgentVersion()}. Transient — never persisted. */
    private transient Integer previousAgentVersion;
    private String userId;
    private IWritableConversationStep currentStep;
    private final Stack<IConversationStep> previousSteps;
    private final Stack<IConversationStep> redoCache = new Stack<>();
    private final Stack<ConversationOutput> conversationOutputs = new Stack<>();
    private final IConversationProperties conversationProperties = new ConversationProperties(this);
    private ConversationState conversationState;
    private ResolutionPrincipal.Provenance resolutionProvenance;
    /** The origin taint (TurnOrigin), sticky once set. */
    private String origin;
    /** The tool ceiling (TurnToolCeiling), sticky and only narrowing. */
    private Set<String> toolCeiling;
    /** Whether an A2A peer started or continued this conversation; sticky. */
    private boolean a2aPeer;
    /** The email approval gate of the latest mail turn, sticky once set. */
    private Map<String, Object> emailApprovalGate;
    /** Raised by compare-and-set, so the listeners run exactly once. */
    private final transient AtomicBoolean cancelled = new AtomicBoolean();
    /**
     * Somebody asked for the stop (a cancel, not an abandon) — set before
     * {@link #cancelled}, so whoever sees the turn stopped can tell the two apart.
     */
    private final transient AtomicBoolean cancelRequested = new AtomicBoolean();
    /**
     * Called once when {@link #cancelled} is raised; see {@link #onCancel}.
     * Transient.
     */
    private final transient List<Runnable> cancelListeners = new CopyOnWriteArrayList<>();

    private static final int GATE_OPEN = 0;
    private static final int GATE_STOPPED = 1;
    private static final int GATE_CLOSED = 2;
    /**
     * Orders a scheduled stop against the commit of a pause (see
     * {@link #requestScheduledStop()}). Per turn, never persisted.
     */
    private final transient AtomicInteger scheduledStopGate = new AtomicInteger(GATE_OPEN);
    /**
     * Cluster mode: whether this turn's lease is lost; see
     * {@link #setLeaseLostCheck}.
     */
    private transient volatile BooleanSupplier leaseLostCheck;
    /** See {@link #deferUntilCommitted}. */
    private final transient AtomicReference<AfterCommit> afterCommit = new AtomicReference<>();
    /**
     * Optimistic-concurrency revision of the document this memory was loaded from.
     * See {@link IConversationMemory#getRevision()}.
     */
    private long revision = ConversationMemorySnapshot.UNVERSIONED_REVISION;
    /**
     * Step count of the document this memory was loaded from. See
     * {@link IConversationMemory#getPersistedStepCount()}.
     */
    private int persistedStepCount = ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT;
    /** Cluster fencing token of the running turn; transient. */
    private Long fenceToken;
    /** The {@code _fence} the document carried when this memory was loaded. */
    private Long storedFence;

    /** Transient — never serialized to MongoDB. Set per-turn for SSE streaming. */
    private transient ConversationEventSink eventSink;
    private transient Consumer<String> toolCallObserver;
    private transient String discussionTurnOf;
    private transient boolean cadenceTurn;

    /**
     * Transient — never serialized. The running turn's deadline, set per turn.
     */
    private transient TurnDeadline turnDeadline;
    /** Transient — when the engine gives up on the running turn; 0 = not known. */
    private transient long turnAbandonedAtEpochMs;
    /** The agent's per-conversation cost ceiling; NOT persisted. */
    private transient Double maxCostPerConversationUsd;
    /**
     * In-flight paid calls held against the ceiling; transient, never persisted.
     */
    private final transient SpendReservations spendReservations = new SpendReservations();
    private final transient TenantCostHolds tenantCostHolds = new TenantCostHolds();
    /** The agent's self-continuation settings; NOT persisted. */
    private transient ContinuationPolicy continuationPolicy = ContinuationPolicy.OFF;
    /** The outbox record of the continuation the current step decided on. */
    private PendingContinuation pendingContinuation;
    private ContinuationWithdrawal continuationWithdrawal;
    private transient volatile BooleanSupplier continuationWithdrawnCheck;
    /** See {@link #continuationCommitLock()}; never persisted. */
    private final transient ReentrantLock continuationCommitLock = new ReentrantLock();

    /** Transient — never serialized to MongoDB. Set per-turn for audit capture. */
    private transient IAuditEntryCollector auditCollector;

    /**
     * Transient — never serialized to MongoDB. Set once during Conversation.init().
     */
    private transient AgentConfiguration.UserMemoryConfig userMemoryConfig;
    /**
     * Transient like the config beside it; {@code null} = derive from the config.
     */
    private transient Boolean memoryToolsEnabled;
    private transient boolean peerVerificationRequired;

    public ConversationMemory(String conversationId, String agentId, Integer agentVersion, String userId) {
        this(agentId, agentVersion, userId);
        this.conversationId = conversationId;
    }

    public ConversationMemory(String agentId, Integer agentVersion, String userId) {
        this(agentId, agentVersion);
        this.userId = userId;
    }

    public ConversationMemory(String agentId, Integer agentVersion) {
        this.agentId = agentId;
        this.agentVersion = agentVersion;
        var conversationOutput = new ConversationOutput();
        this.conversationOutputs.add(conversationOutput);
        this.currentStep = new ConversationStep(conversationOutput);
        this.previousSteps = new Stack<>();
    }

    @Override
    public IWritableConversationStep getCurrentStep() {
        return currentStep;
    }

    @Override
    public IConversationStepStack getPreviousSteps() {
        return new ConversationStepStack(previousSteps);
    }

    @Override
    public IConversationStepStack getAllSteps() {
        ConversationStepStack result = new ConversationStepStack(previousSteps);
        ((ConversationStep) currentStep).conversationStepNumber = previousSteps.size();
        result.add(currentStep);
        return result;
    }

    /**
     * Starts a new TURN. A new turn branches the history: whatever was undone is no
     * longer "next". Keeping it let a redo after undo → new message graft a step
     * from the abandoned timeline — and, with property changes recorded per step,
     * restore property values that timeline had set.
     * <p>
     * The clear lives here and NOT in {@link #startNextStep(ConversationOutput)}:
     * that overload also rebuilds the step stack when a stored conversation is
     * loaded ({@code ConversationMemoryUtilities.convertConversationMemorySnapshot}
     * restores the redo cache first), so clearing there wiped the redo history on
     * every load and every redo through the API was refused.
     * <p>
     * <b>Spend is not undone.</b> The steps dropped here carried money that was
     * really spent, and the agent's {@code maxCostPerConversationUsd} reads it from
     * the steps (every step's {@code audit:cost}). Dropping them silently made say
     * → undo → say discard the spend — an unlimited conversation behind a public
     * endpoint. So the new step inherits the abandoned timeline's total under
     * {@link MemoryKeys#AUDIT_DISCARDED_COST}. (Their tenant charge still pending
     * is not lost either: {@link #undoLastStep()} already moved it onto the step
     * that became current, which is now this new step's predecessor.)
     */
    public IConversationStep startNextStep() {
        double discardedSpend = 0.0;
        for (IConversationStep abandoned : redoCache) {
            discardedSpend += recordedSpend(abandoned);
        }
        Map<String, Double> discardedCharges = DelegationCharges.ofSteps(redoCache);
        Map<String, Double> discardedDelegationSpend = DelegationCharges.discardedSpendOf(redoCache);
        redoCache.clear();
        IConversationStep step = startNextStep(null);
        if (discardedSpend > 0.0) {
            currentStep.storeData(new Data<>(MemoryKeys.AUDIT_DISCARDED_COST, discardedSpend));
        }
        if (!discardedCharges.isEmpty()) {
            // The delegations they were charged for stay charged, too.
            currentStep.storeData(new Data<>(MemoryKeys.AUDIT_DELEGATION_CHARGES, discardedCharges));
        }
        if (!discardedDelegationSpend.isEmpty()) {
            // Nor does this turn take over their context: only whose spend it was.
            currentStep.storeData(new Data<>(MemoryKeys.AUDIT_DISCARDED_DELEGATION_SPEND, discardedDelegationSpend));
        }
        return step;
    }

    /**
     * Keep {@code TurnCostMeter}'s owed tenant charge on the current step when undo
     * or redo changes which step that is.
     * <p>
     * {@code audit:pending_cost} is read from the newest step that has one: the
     * step being settled, else the latest earlier step. Undo and redo reorder that
     * history, so a value left behind on the step they move out of the way would be
     * invisible (undo: it sits in the redo cache) or stale (redo: the restored
     * step's own value predates whatever a rerun recorded on the step it replaces).
     * Both are real money: a rerun after an undo charged an already-recovered
     * amount a second time, and a rerun's own outage charge was lost to the older
     * value of the step a redo brought back. The step moved aside always holds the
     * newest value of the two, so it is copied onto the new current step — a
     * {@code 0.0} included, which says an older charge was recovered. The undo and
     * redo writes are full replaces, so the copy is persisted.
     */
    private void carryPendingCost(IConversationStep from) {
        IData<Object> pending = from != null ? from.getData(MemoryKeys.AUDIT_PENDING_COST) : null;
        if (pending != null && pending.getResult() instanceof Number owed) {
            currentStep.storeData(new Data<>(MemoryKeys.AUDIT_PENDING_COST, owed.doubleValue()));
            // the attribution travels with the dollars, a zero marker included
            IData<Object> attribution = from.getData(MemoryKeys.AUDIT_PENDING_SPEND);
            if (attribution != null && attribution.getResult() != null) {
                currentStep.storeData(new Data<>(MemoryKeys.AUDIT_PENDING_SPEND, attribution.getResult()));
            }
        }
    }

    /**
     * The priced spend a step records: its own {@link MemoryKeys#AUDIT_COST} plus
     * the {@link MemoryKeys#AUDIT_DISCARDED_COST} it inherited from an abandoned
     * timeline and the {@link MemoryKeys#AUDIT_DELEGATED_COST} its delegations were
     * charged back. Non-finite and negative values count as nothing — one NaN would
     * otherwise disable every ceiling compared against the total.
     */
    public static double recordedSpend(IConversationStep step) {
        if (step == null) {
            return 0.0;
        }
        return nonNegative(step.getData(MemoryKeys.AUDIT_COST)) + nonNegative(step.getData(MemoryKeys.AUDIT_DISCARDED_COST))
                + nonNegative(step.getData(MemoryKeys.AUDIT_DELEGATED_COST));
    }

    private static double nonNegative(IData<Object> data) {
        if (data != null && data.getResult() instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue() > 0.0) {
            return n.doubleValue();
        }
        return 0.0;
    }

    IConversationStep startNextStep(ConversationOutput conversationOutput) {
        ((ConversationStep) currentStep).conversationStepNumber = previousSteps.size();
        previousSteps.push(currentStep);
        if (conversationOutput == null) {
            conversationOutput = new ConversationOutput();
        }
        conversationOutputs.push(conversationOutput);
        currentStep = new ConversationStep(conversationOutput);
        return currentStep;
    }

    @Override
    public int size() {
        return previousSteps.size() + 1;
    }

    @Override
    public void undoLastStep() {
        if (!isUndoAvailable()) {
            throw new IllegalStateException();
        }

        IConversationStep undone = currentStep;
        redoCache.push(currentStep);
        currentStep = (IWritableConversationStep) previousSteps.pop();
        conversationOutputs.pop();
        forgetPersistedStepCount();
        applyPropertyChanges(undone, true);
        carryPendingCost(undone);
        carrySettledOccurrences(undone);
        AttachmentListings.carryNumbering(undone, currentStep);
    }

    /**
     * Keeps the scheduled occurrences an undone step settled on the step that
     * becomes current ({@link MemoryKeys#SETTLED_OCCURRENCE_KEYS}).
     * <p>
     * An occurrence's retry looks for its key in the conversation's steps to tell
     * whether an earlier attempt's turn already ran. Moved to the redo cache — and
     * dropped from it by the next message — that turn was invisible to the retry,
     * which then ran the scheduled input a second time, tool calls included. The
     * step that becomes current stays in the history whatever happens next (an undo
     * of it carries the keys on down), so the record survives; the undo and redo
     * writes are full replaces, so it is persisted with them.
     */
    private void carrySettledOccurrences(IConversationStep from) {
        Set<String> carried = new LinkedHashSet<>(settledOccurrenceKeys(currentStep, false));
        if (!carried.addAll(settledOccurrenceKeys(from, true))) {
            return;
        }
        currentStep.storeData(new Data<>(MemoryKeys.SETTLED_OCCURRENCE_KEYS, new ArrayList<>(carried)));
    }

    /**
     * The occurrence keys {@code step} carries, and with {@code ownKey} the one it
     * recorded itself.
     */
    private static List<String> settledOccurrenceKeys(IConversationStep step, boolean ownKey) {
        List<String> keys = new ArrayList<>();
        if (step == null) {
            return keys;
        }
        if (ownKey) {
            IData<Object> own = step.getData(MemoryKeys.IDEMPOTENCY_KEY);
            if (own != null && own.getResult() instanceof String key && key.startsWith(MemoryKeys.OCCURRENCE_KEY_PREFIX)) {
                keys.add(key);
            }
        }
        IData<Object> carried = step.getData(MemoryKeys.SETTLED_OCCURRENCE_KEYS);
        if (carried != null && carried.getResult() instanceof Collection<?> list) {
            for (Object key : list) {
                if (key instanceof String k) {
                    keys.add(k);
                }
            }
        }
        return keys;
    }

    @Override
    public boolean isUndoAvailable() {
        return previousSteps.size() > 0;
    }

    @Override
    public boolean isRedoAvailable() {
        return redoCache.size() > 0;
    }

    @Override
    public void redoLastStep() {
        if (!isRedoAvailable()) {
            throw new IllegalStateException();
        }

        IConversationStep replaced = currentStep;
        previousSteps.push(currentStep);
        currentStep = (IWritableConversationStep) redoCache.pop();
        conversationOutputs.push(currentStep.getConversationOutput());
        applyPropertyChanges(currentStep, false);
        forgetPersistedStepCount();
        carryPendingCost(replaced);
        AttachmentListings.carryNumbering(replaced, currentStep);
    }

    /**
     * Undo and redo REWRITE the step history rather than extending it — undo
     * removes the last step and moves it to the redo cache, redo moves one back —
     * so the persisted step list is no longer a prefix of this memory's. Dropping
     * the baseline forces the next write down the full-document replace, which is
     * the only shape that can persist a removal or a reordering. (A redo grows the
     * count by one and would otherwise look exactly like a fresh turn.)
     */
    private void forgetPersistedStepCount() {
        this.persistedStepCount = ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT;
    }

    /**
     * The conversation properties in serialized form — the "before" side of
     * {@link #recordPropertyChanges}. Serialized rather than copied so a property
     * mutated in place during the turn still shows as a change. {@code step}-scoped
     * properties are left out: they are dropped at the end of every turn anyway.
     */
    public Map<String, Map<String, Object>> serializedProperties() {
        Map<String, Map<String, Object>> serialized = new LinkedHashMap<>();
        conversationProperties.forEach((key, property) -> {
            if (property != null && property.getScope() != Property.Scope.step) {
                serialized.put(key, PROPERTY_MAPPER.convertValue(property, MAP_TYPE));
            }
        });
        return serialized;
    }

    /**
     * Records on the current step which properties this turn changed, relative to
     * {@code before} (from {@link #serializedProperties()} at the start of the
     * turn). Undo used to pop the step and nothing else, so a slot filled by the
     * undone turn stayed filled — in the conversation and in long-term memory.
     */
    public void recordPropertyChanges(Map<String, Map<String, Object>> before) {
        if (before == null) {
            return;
        }
        Map<String, Map<String, Object>> after = serializedProperties();
        Set<String> keys = new HashSet<>(before.keySet());
        keys.addAll(after.keySet());
        Map<String, Object> changes = new LinkedHashMap<>();
        for (String key : keys) {
            Map<String, Object> was = before.get(key);
            Map<String, Object> now = after.get(key);
            if (!Objects.equals(was, now)) {
                Map<String, Object> change = new LinkedHashMap<>();
                change.put("before", was);
                change.put("after", now);
                changes.put(key, change);
            }
        }
        if (changes.isEmpty()) {
            return;
        }
        var data = new Data<Object>(KEY_PROPERTY_CHANGES, changes);
        data.setPublic(false);
        data.setCommitted(false);
        currentStep.storeData(data);
    }

    /**
     * Every property value this conversation can still bring back: the current
     * ones, plus both sides of every recorded change in the step history and the
     * redo cache — undo and redo restore those. Whatever such a value points to (an
     * auto-vaulted slot) belongs to the conversation until it is deleted.
     */
    public static List<Property> everyPropertyVersion(IConversationMemory memory) {
        List<Property> versions = new ArrayList<>(memory.getConversationProperties().values());
        List<IConversationStep> steps = new ArrayList<>();
        var all = memory.getAllSteps();
        for (int i = 0; all != null && i < all.size(); i++) {
            steps.add(all.get(i));
        }
        if (memory.getRedoCache() != null) {
            steps.addAll(memory.getRedoCache());
        }
        for (IConversationStep step : steps) {
            propertyChanges(step).values().forEach(beforeAfter -> {
                for (Property property : beforeAfter) {
                    if (property != null) {
                        versions.add(property);
                    }
                }
            });
        }
        return versions;
    }

    /**
     * The property changes recorded on {@code step}: key → {@code {before, after}}
     * as {@link Property} objects ({@code null} = absent). Empty when the step
     * recorded none.
     */
    public static Map<String, Property[]> propertyChanges(IConversationStep step) {
        Map<String, Property[]> changes = new LinkedHashMap<>();
        if (step == null) {
            return changes;
        }
        IData<Object> data = step.getLatestData(KEY_PROPERTY_CHANGES);
        if (data == null || !(data.getResult() instanceof Map<?, ?> recorded)) {
            return changes;
        }
        recorded.forEach((key, change) -> {
            if (change instanceof Map<?, ?> beforeAfter) {
                changes.put(String.valueOf(key), new Property[]{toProperty(beforeAfter.get("before")), toProperty(beforeAfter.get("after"))});
            }
        });
        return changes;
    }

    private static Property toProperty(Object serialized) {
        return serialized == null ? null : PROPERTY_MAPPER.convertValue(serialized, Property.class);
    }

    private void applyPropertyChanges(IConversationStep step, boolean revert) {
        propertyChanges(step).forEach((key, beforeAfter) -> {
            Property target = revert ? beforeAfter[0] : beforeAfter[1];
            if (target == null) {
                conversationProperties.remove(key);
            } else {
                conversationProperties.put(key, target);
            }
        });
    }

    @Override
    public ConversationState getConversationState() {
        return conversationState;
    }

    public void setConversationState(ConversationState conversationState) {
        this.conversationState = conversationState;
    }

    @Override
    public String getConversationId() {
        return conversationId;
    }

    @Override
    public String getAgentId() {
        return agentId;
    }

    @Override
    public String getUserId() {
        return this.userId;
    }

    @Override
    public ResolutionPrincipal.Provenance getResolutionProvenance() {
        return this.resolutionProvenance;
    }

    @Override
    public void setResolutionProvenance(ResolutionPrincipal.Provenance provenance) {
        this.resolutionProvenance = provenance;
    }

    @Override
    public String getOrigin() {
        return this.origin;
    }

    @Override
    public void setOrigin(String origin) {
        this.origin = TurnOrigin.sticky(this.origin, origin);
    }

    @Override
    public Map<String, Object> getEmailApprovalGate() {
        return this.emailApprovalGate;
    }

    @Override
    public void setEmailApprovalGate(Map<String, Object> gate) {
        if (gate != null) {
            this.emailApprovalGate = new LinkedHashMap<>(gate);
        }
    }

    @Override
    public Set<String> getToolCeiling() {
        return this.toolCeiling;
    }

    @Override
    public boolean isA2aPeer() {
        return this.a2aPeer;
    }

    @Override
    public void setA2aPeer(boolean a2aPeer) {
        this.a2aPeer = this.a2aPeer || a2aPeer;
    }

    @Override
    public void setToolCeiling(Set<String> toolCeiling) {
        this.toolCeiling = TurnToolCeiling.intersect(this.toolCeiling, toolCeiling);
    }

    @Override
    public Integer getAgentVersion() {
        return agentVersion;
    }

    @Override
    public Integer getCompatibilityGeneration() {
        return compatibilityGeneration;
    }

    @Override
    public void setCompatibilityGeneration(Integer compatibilityGeneration) {
        this.compatibilityGeneration = compatibilityGeneration;
    }

    @Override
    public Integer getStaleDescriptorAgentVersion() {
        return staleDescriptorAgentVersion;
    }

    @Override
    public void setStaleDescriptorAgentVersion(Integer staleDescriptorAgentVersion) {
        this.staleDescriptorAgentVersion = staleDescriptorAgentVersion;
    }

    @Override
    public void switchAgentVersion(Integer agentVersion) {
        if (Objects.equals(this.agentVersion, agentVersion)) {
            return;
        }
        // Keep the version the turn STARTED from if it is switched twice before the
        // step records it, so the recorded change says where the conversation was.
        if (previousAgentVersion == null) {
            previousAgentVersion = this.agentVersion;
        }
        this.agentVersion = agentVersion;
    }

    @Override
    public Integer takePreviousAgentVersion() {
        Integer previous = previousAgentVersion;
        previousAgentVersion = null;
        return previous;
    }

    @Override
    public long getRevision() {
        return revision;
    }

    @Override
    public void setRevision(long revision) {
        this.revision = revision;
    }

    @Override
    public int getPersistedStepCount() {
        return persistedStepCount;
    }

    @Override
    public void setPersistedStepCount(int persistedStepCount) {
        this.persistedStepCount = persistedStepCount;
    }

    @Override
    public Long getFenceToken() {
        return fenceToken;
    }

    @Override
    public void setFenceToken(Long fenceToken) {
        this.fenceToken = fenceToken;
    }

    @Override
    public Long getStoredFence() {
        return storedFence;
    }

    @Override
    public void setStoredFence(Long storedFence) {
        this.storedFence = storedFence;
    }

    public List<ConversationOutput> getConversationOutputs() {
        return conversationOutputs;
    }

    @Override
    public IConversationProperties getConversationProperties() {
        return conversationProperties;
    }

    @Override
    public Stack<IConversationStep> getRedoCache() {
        return redoCache;
    }

    @Override
    public ConversationEventSink getEventSink() {
        return eventSink;
    }

    @Override
    public Consumer<String> getToolCallObserver() {
        return toolCallObserver;
    }

    @Override
    public void setToolCallObserver(Consumer<String> toolCallObserver) {
        this.toolCallObserver = toolCallObserver;
    }

    @Override
    public String getDiscussionTurnOf() {
        return discussionTurnOf;
    }

    @Override
    public boolean isCadenceTurn() {
        return cadenceTurn;
    }

    @Override
    public void setDiscussionTurn(String groupConversationId, boolean cadenceTurn) {
        this.discussionTurnOf = groupConversationId;
        this.cadenceTurn = cadenceTurn;
    }

    @Override
    public TurnDeadline getTurnDeadline() {
        return turnDeadline;
    }

    @Override
    public void setTurnDeadline(TurnDeadline turnDeadline) {
        this.turnDeadline = turnDeadline;
    }

    @Override
    public OptionalLong getTurnAbandonedAtEpochMs() {
        return turnAbandonedAtEpochMs > 0 ? OptionalLong.of(turnAbandonedAtEpochMs) : OptionalLong.empty();
    }

    @Override
    public void setTurnAbandonedAtEpochMs(long epochMs) {
        this.turnAbandonedAtEpochMs = epochMs;
    }

    @Override
    public OptionalDouble getConversationCostCeilingUsd() {
        return maxCostPerConversationUsd != null ? OptionalDouble.of(maxCostPerConversationUsd) : OptionalDouble.empty();
    }

    @Override
    public void setConversationCostCeilingUsd(Double maxCostPerConversationUsd) {
        this.maxCostPerConversationUsd = maxCostPerConversationUsd;
    }

    @Override
    public SpendReservations getSpendReservations() {
        return spendReservations;
    }

    @Override
    public TenantCostHolds getTenantCostHolds() {
        return tenantCostHolds;
    }

    @Override
    public ContinuationPolicy getContinuationPolicy() {
        return continuationPolicy != null ? continuationPolicy : ContinuationPolicy.OFF;
    }

    @Override
    public void setContinuationPolicy(ContinuationPolicy continuationPolicy) {
        this.continuationPolicy = continuationPolicy != null ? continuationPolicy : ContinuationPolicy.OFF;

    }

    @Override
    public ReentrantLock continuationCommitLock() {
        return continuationCommitLock;
    }

    @Override
    public ContinuationWithdrawal getContinuationWithdrawal() {
        return continuationWithdrawal;
    }

    @Override
    public void setContinuationWithdrawal(ContinuationWithdrawal continuationWithdrawal) {
        this.continuationWithdrawal = continuationWithdrawal;
    }

    @Override
    public boolean isContinuationWithdrawn() {
        BooleanSupplier check = continuationWithdrawnCheck;
        return check != null && check.getAsBoolean();
    }

    @Override
    public void setContinuationWithdrawnCheck(BooleanSupplier continuationWithdrawnCheck) {
        this.continuationWithdrawnCheck = continuationWithdrawnCheck;
    }

    @Override
    public PendingContinuation getPendingContinuation() {
        return pendingContinuation;
    }

    @Override
    public void setPendingContinuation(PendingContinuation pendingContinuation) {
        this.pendingContinuation = pendingContinuation;
    }

    @Override
    public void setEventSink(ConversationEventSink eventSink) {
        this.eventSink = eventSink;
    }

    @Override
    public IAuditEntryCollector getAuditCollector() {
        return auditCollector;
    }

    @Override
    public void setAuditCollector(IAuditEntryCollector auditCollector) {
        this.auditCollector = auditCollector;
    }

    @Override
    public AgentConfiguration.UserMemoryConfig getUserMemoryConfig() {
        return userMemoryConfig;
    }

    @Override
    public void setUserMemoryConfig(AgentConfiguration.UserMemoryConfig config) {
        this.userMemoryConfig = config;
    }

    @Override
    public boolean isMemoryToolsEnabled() {
        return memoryToolsEnabled != null ? memoryToolsEnabled : userMemoryConfig != null;
    }

    @Override
    public void setMemoryToolsEnabled(boolean memoryToolsEnabled) {
        this.memoryToolsEnabled = memoryToolsEnabled;
    }

    @Override
    public boolean isPeerVerificationRequired() {
        return peerVerificationRequired;
    }

    @Override
    public void setPeerVerificationRequired(boolean peerVerificationRequired) {
        this.peerVerificationRequired = peerVerificationRequired;
    }

    /**
     * Transient — never serialized to MongoDB. Set once during Conversation.init().
     */
    private transient AgentConfiguration.MemoryPolicy memoryPolicy;

    @Override
    public AgentConfiguration.MemoryPolicy getMemoryPolicy() {
        return memoryPolicy;
    }

    @Override
    public void setMemoryPolicy(AgentConfiguration.MemoryPolicy memoryPolicy) {
        this.memoryPolicy = memoryPolicy;
    }

    @Override
    public void setCancelled(boolean cancelled) {
        raiseCancel(cancelled, true);
    }

    @Override
    public void abandon() {
        raiseCancel(true, false);
    }

    /**
     * Sets the flag and, when it goes up, wakes the waiting calls; only a cancel
     * someone asked for ({@code announce}) tells the event sink — a turn the
     * watchdog or a lost lease abandons is not "cancelled" to its client.
     */
    private void raiseCancel(boolean cancel, boolean announce) {
        if (!cancel) {
            cancelled.set(false);
            cancelRequested.set(false);
            return;
        }
        // First, so a completion that sees the flag also sees why; announced once.
        boolean firstRequest = announce && cancelRequested.compareAndSet(false, true);
        if (!cancelled.compareAndSet(false, true)) {
            // Already stopped (an abandon, say): this request still reaches the stream.
            if (firstRequest) {
                announce();
            }
            return;
        }
        // Event-driven, so a streamed model call waiting on the provider stops at
        // once rather than at its next poll.
        for (Runnable listener : cancelListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                // A listener must not keep the cancel from reaching the others.
            }
        }
        if (firstRequest) {
            announce();
        }
    }

    private void announce() {
        ConversationEventSink sink = eventSink;
        if (sink != null) {
            try {
                sink.onCancelRequested();
            } catch (RuntimeException e) {
                // The flags above are what the pipeline and the completion act on.
            }
        }
    }

    @Override
    public boolean isCancelRequested() {
        return cancelRequested.get();
    }

    @Override
    public AutoCloseable onCancel(Runnable listener) {
        // One-shot per registration: a raise between the add and the check below would
        // otherwise run the listener from the list AND here.
        AtomicBoolean fired = new AtomicBoolean();
        Runnable once = () -> {
            if (fired.compareAndSet(false, true)) {
                listener.run();
            }
        };
        cancelListeners.add(once);
        if (cancelled.get()) {
            once.run();
        }
        return () -> cancelListeners.remove(once);
    }

    @Override
    public boolean isCancelled() {
        return cancelled.get() || isLeaseLost();
    }

    @Override
    public boolean requestScheduledStop() {
        if (scheduledStopGate.compareAndSet(GATE_OPEN, GATE_STOPPED)) {
            setCancelled(true);
            return true;
        }
        return scheduledStopGate.get() == GATE_STOPPED;
    }

    @Override
    public boolean closeToScheduledStop() {
        return scheduledStopGate.compareAndSet(GATE_OPEN, GATE_CLOSED) || scheduledStopGate.get() == GATE_CLOSED;
    }

    @Override
    public void setLeaseLostCheck(BooleanSupplier leaseLost) {
        this.leaseLostCheck = leaseLost;
    }

    @Override
    public boolean deferUntilCommitted(AfterCommit action) {
        afterCommit.set(action);
        return true;
    }

    @Override
    public AfterCommit takeAfterCommit() {
        return afterCommit.getAndSet(null);
    }

    @Override
    public boolean isLeaseLost() {
        BooleanSupplier check = leaseLostCheck;
        return check != null && check.getAsBoolean();
    }

    /**
     * Deferred user-memory writes. {@code transient} only exempts the field from
     * Java serialization of this live object — it IS persisted, via
     * {@code ConversationMemoryUtilities} onto {@code ConversationMemorySnapshot}
     * (same mechanism as the HITL bookmark below).
     */
    private transient Set<String> pendingLongTermWrites = new LinkedHashSet<>();

    @Override
    public Set<String> getPendingLongTermWrites() {
        return pendingLongTermWrites;
    }

    @Override
    public void setPendingLongTermWrites(Set<String> keys) {
        this.pendingLongTermWrites = keys == null ? new LinkedHashSet<>() : new LinkedHashSet<>(keys);
    }

    /**
     * See {@link IConversationMemory#getPendingLongTermWritesSince()}; persisted
     * like the keys.
     */
    private transient Map<String, Long> pendingLongTermWritesSince = new LinkedHashMap<>();

    @Override
    public Map<String, Long> getPendingLongTermWritesSince() {
        return pendingLongTermWritesSince;
    }

    @Override
    public void setPendingLongTermWritesSince(Map<String, Long> since) {
        this.pendingLongTermWritesSince = since == null ? new LinkedHashMap<>() : new LinkedHashMap<>(since);
    }

    @Override
    public void assignConversationId(String conversationId) {
        if (this.conversationId == null) {
            this.conversationId = conversationId;
        }
    }

    // === HITL pause bookmark ===
    // The `transient` keyword only exempts these fields from Java serialization of
    // this LIVE object — they ARE persisted: ConversationMemoryUtilities copies
    // them onto ConversationMemorySnapshot, which is what gets stored in the DB
    // and restored on load. Clearing them here without persisting the snapshot
    // does NOT clear the stored bookmark (that's what clearHitlBookmark on the
    // store is for).

    private transient String hitlPausedWorkflowId;
    private transient int hitlPausedAbsoluteTaskIndex = -1;
    private transient Instant hitlPausedAt;
    private transient String hitlPauseReason;
    private transient HitlTimeoutPolicy hitlTimeoutPolicy;
    private transient String hitlApprovalTimeout;
    // Tool-level HITL: discriminator (null/"RULE"/"TOOL_CALL") + the interrupted
    // tool-call batch. Persisted via ConversationMemorySnapshot like the bookmark.
    private transient String hitlPauseType;
    private transient PendingToolCallBatch hitlPendingToolCalls;
    // Approval-card context rendered at pause commit; persisted like the bookmark.
    private transient RenderedApprovalContext hitlApprovalContext;
    // The current pause's plan hash (HitlPlanHash); persisted like the bookmark.
    private transient String hitlPlanHash;
    // The agent-level tool-approval config, carried onto memory at conversation
    // start; NOT persisted (re-resolved from the pinned agent config each turn).
    private transient ToolApprovalsConfig agentToolApprovalsConfig;
    // The human decision being applied during an in-JVM resume; NOT persisted.
    private transient HitlDecision hitlResumeDecision;

    @Override
    public String getHitlPausedWorkflowId() {
        return hitlPausedWorkflowId;
    }

    @Override
    public void setHitlPausedWorkflowId(String workflowId) {
        this.hitlPausedWorkflowId = workflowId;
    }

    @Override
    public int getHitlPausedAbsoluteTaskIndex() {
        return hitlPausedAbsoluteTaskIndex;
    }

    @Override
    public void setHitlPausedAbsoluteTaskIndex(int index) {
        this.hitlPausedAbsoluteTaskIndex = index;
    }

    @Override
    public Instant getHitlPausedAt() {
        return hitlPausedAt;
    }

    @Override
    public void setHitlPausedAt(Instant pausedAt) {
        this.hitlPausedAt = pausedAt;
    }

    @Override
    public String getHitlPauseReason() {
        return hitlPauseReason;
    }

    @Override
    public void setHitlPauseReason(String reason) {
        this.hitlPauseReason = reason;
    }

    @Override
    public HitlTimeoutPolicy getHitlTimeoutPolicy() {
        return hitlTimeoutPolicy;
    }

    @Override
    public void setHitlTimeoutPolicy(HitlTimeoutPolicy policy) {
        this.hitlTimeoutPolicy = policy;
    }

    @Override
    public String getHitlApprovalTimeout() {
        return hitlApprovalTimeout;
    }

    @Override
    public void setHitlApprovalTimeout(String timeout) {
        this.hitlApprovalTimeout = timeout;
    }

    @Override
    public String getHitlPauseType() {
        return hitlPauseType;
    }

    @Override
    public void setHitlPauseType(String pauseType) {
        this.hitlPauseType = pauseType;
    }

    @Override
    public PendingToolCallBatch getHitlPendingToolCalls() {
        return hitlPendingToolCalls;
    }

    @Override
    public void setHitlPendingToolCalls(PendingToolCallBatch batch) {
        this.hitlPendingToolCalls = batch;
    }

    @Override
    public RenderedApprovalContext getHitlApprovalContext() {
        return hitlApprovalContext;
    }

    @Override
    public void setHitlApprovalContext(RenderedApprovalContext context) {
        this.hitlApprovalContext = context;
    }

    @Override
    public String getHitlPlanHash() {
        return hitlPlanHash;
    }

    @Override
    public void setHitlPlanHash(String planHash) {
        this.hitlPlanHash = planHash;
    }

    @Override
    public ToolApprovalsConfig getAgentToolApprovalsConfig() {
        return agentToolApprovalsConfig;
    }

    @Override
    public void setAgentToolApprovalsConfig(ToolApprovalsConfig config) {
        this.agentToolApprovalsConfig = config;
    }

    @Override
    public HitlDecision getHitlResumeDecision() {
        return hitlResumeDecision;
    }

    @Override
    public void setHitlResumeDecision(HitlDecision decision) {
        this.hitlResumeDecision = decision;
    }

    // onRejection: REVISE — the turn's policy and its latest revisable answer.
    // Neither is persisted from here (see HitlRevisionCandidate#STEP_KEY).
    private transient HitlRevisionPolicy hitlRevisionPolicy;
    private transient HitlRevisionCandidate hitlRevisionCandidate;

    @Override
    public HitlRevisionPolicy getHitlRevisionPolicy() {
        return hitlRevisionPolicy;
    }

    @Override
    public void setHitlRevisionPolicy(HitlRevisionPolicy policy) {
        this.hitlRevisionPolicy = policy;
    }

    @Override
    public HitlRevisionCandidate getHitlRevisionCandidate() {
        return hitlRevisionCandidate;
    }

    @Override
    public void setHitlRevisionCandidate(HitlRevisionCandidate candidate) {
        this.hitlRevisionCandidate = candidate;
    }

    public static final class ConversationStepStack implements IConversationStepStack {
        private final List<IConversationStep> conversationSteps = new ArrayList<>();

        public ConversationStepStack(List<IConversationStep> steps) {
            conversationSteps.addAll(steps);
        }

        @Override
        public <T> IData<T> getLatestData(String key) {
            for (int i = conversationSteps.size() - 1; i >= 0; --i) {
                IConversationStep step = conversationSteps.get(i);
                if (step.getData(key) != null) {
                    return step.getData(key);
                }
            }
            return null;
        }

        @Override
        public <T> IData<T> getLatestData(MemoryKey<T> key) {
            return getLatestData(key.key());
        }

        @Override
        public <T> List<List<IData<T>>> getAllData(String prefix) {
            List<List<IData<T>>> allData = new LinkedList<>();

            for (int i = conversationSteps.size() - 1; i >= 0; i--) {
                IConversationStep step = conversationSteps.get(i);
                List<IData<T>> dataList = step.getAllData(prefix);
                if (!dataList.isEmpty()) {
                    allData.add(dataList);
                }
            }

            return allData;
        }

        @Override
        public <T> List<IData<T>> getAllLatestData(String prefix) {
            return conversationSteps.stream().map((IConversationStep conversationStep) -> conversationStep.<T>getLatestData(prefix)).toList();
        }

        @Override
        public <T> List<IData<T>> getExactDataPerStep(String key) {
            return conversationSteps.stream().map((IConversationStep conversationStep) -> conversationStep.<T>getData(key)).toList();
        }

        @Override
        public int size() {
            return conversationSteps.size();
        }

        @Override
        public IConversationStep get(int index) {
            return conversationSteps.get(conversationSteps.size() - index - 1);
        }

        @Override
        public IConversationStep peek() {
            return conversationSteps.get(conversationSteps.size() - 1);
        }

        public void addAll(List<IConversationStep> conversationSteps) {
            this.conversationSteps.addAll(conversationSteps);
        }

        public void add(IConversationStep step) {
            this.conversationSteps.add(step);
        }
    }
}
