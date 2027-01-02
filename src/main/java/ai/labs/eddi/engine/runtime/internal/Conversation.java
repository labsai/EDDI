/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.TurnAuditBuffer;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.health.TurnExecutions;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationStopException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionPolicy;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionRequest;
import ai.labs.eddi.engine.memory.*;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationProperties;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.EmailReplyReview;
import ai.labs.eddi.engine.hitl.audit.EditMetrics;
import ai.labs.eddi.integrations.email.reply.EmailReplyThread;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.PropertyValues;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.ArrayList;

import static ai.labs.eddi.engine.memory.ContextUtilities.storeContextLanguageInLongTermMemory;
import static ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static ai.labs.eddi.engine.memory.MemoryKeys.INPUT;
import static ai.labs.eddi.engine.memory.MemoryKeys.INPUT_INITIAL;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * @author ginccc
 */
public class Conversation implements IConversation {
    private static final Logger LOGGER = Logger.getLogger(Conversation.class);
    private static final String KEY_USER_INFO = "userInfo";
    private static final String KEY_CONTEXT = "context";
    private static final String KEY_PROPERTIES = "properties";
    private static final String KEY_SECRET_INPUT = "secretInput";
    /** The conversation-output key the parser echoes its expressions under. */
    private static final String KEY_EXPRESSIONS_OUTPUT = "expressions";
    private static final String SECRET_INPUT_PLACEHOLDER = MemoryKeys.SECRET_INPUT_PLACEHOLDER;
    private static final String CONVERSATION_START = "CONVERSATION_START";
    private static final String CONVERSATION_END = "CONVERSATION_END";

    private final List<IExecutableWorkflow> executableWorkflows;
    private final IConversationMemory conversationMemory;
    private final IPropertiesHandler propertiesHandler;
    private final IConversation.IConversationOutputRenderer outputProvider;

    /**
     * The longTerm properties as they stood when this turn started — the baseline
     * {@link #storePropertiesPermanently(Set)} diffs against so untouched memories
     * are not rewritten on every turn. A new {@code Conversation} is built per turn
     * ({@code Agent#continueConversation}), so the constructor snapshot is exactly
     * "state at the start of this turn"; {@code init()} re-captures after the store
     * load.
     * <p>
     * <strong>The baseline alone is NOT proof of persistence.</strong> It is taken
     * from the conversation properties, which are restored from the conversation
     * document — and that document also contains longTerm values a previous turn
     * set but never wrote (HITL pause, error, cancel). Those are tracked separately
     * as {@link IConversationMemory#getPendingLongTermWrites() deferred writes} and
     * are persisted regardless of the diff.
     */
    private final Map<String, Property> longTermBaseline = new HashMap<>();

    /**
     * The longTerm properties as they were when this turn started — whether or not
     * the document they came from is trusted as persisted
     * ({@link #longTermBaseline} stays empty after a pause or an error). It tells a
     * key this turn changed from one it merely carries over, which only the first
     * may overwrite a newer stored value with.
     */
    private final Map<String, Property> longTermAtTurnStart = new HashMap<>();

    /** Serialized properties at the start of this turn — the undo baseline. */
    private Map<String, Map<String, Object>> propertiesAtTurnStart;

    /**
     * Keys of the context entries this turn's client marked {@code "secret": true}.
     * Their stored copy is replaced wholesale when the turn ends.
     */
    private final Set<String> secretContextKeys = new LinkedHashSet<>();

    /**
     * Every string form found in those entries — what is searched for in the rest
     * of the step, the properties and the audit entries, because a template may
     * have copied the value anywhere.
     */
    private final Set<String> secretContextValues = new LinkedHashSet<>();

    /**
     * The secret context entries whose whole value is a string — the only source of
     * exact-match candidates. The leaves of a secret OBJECT are not: its
     * {@code "tokenType": "Bearer"} or {@code "port": 8080} would otherwise blank
     * every equal value of the turn, loaded {@code longTerm} properties included,
     * and that loss would be persisted.
     */
    private final Set<String> secretContextStrings = new LinkedHashSet<>();

    /**
     * Shorter secret values are not searched for INSIDE other values: replacing
     * every "4711" in a turn's output would destroy it. They are still replaced
     * wherever a value IS the secret — see
     * {@link #MIN_EXACT_SCRUBBED_SECRET_CONTEXT_LENGTH}.
     */
    static final int MIN_SCRUBBED_SECRET_CONTEXT_LENGTH = 8;

    /**
     * Secret string values from this length up to
     * {@link #MIN_SCRUBBED_SECRET_CONTEXT_LENGTH} are replaced where a property,
     * datum, list element, map value or audit field equals them exactly
     * ({@link SecretValueScrubber#scrubDeepExact}). Before, a short secret — a PIN,
     * a four-digit code — copied into a property by a template was stored verbatim,
     * in {@code longTerm} user memory and the audit trail included. Only a context
     * entry whose whole value is a string qualifies (see
     * {@link #secretContextStrings}); below this length a value is not a
     * credential, and {@code true}/{@code false} are never treated as one. The same
     * floor as {@link SecretValueScrubber#MIN_SEARCHED_SECRET_INPUT_LENGTH}.
     */
    static final int MIN_EXACT_SCRUBBED_SECRET_CONTEXT_LENGTH = SecretValueScrubber.MIN_SEARCHED_SECRET_INPUT_LENGTH;

    /**
     * The raw message of this turn when the client flagged it {@code secretInput},
     * otherwise {@code null}. Tasks see the plaintext while the turn runs; when it
     * stops, {@link #scrubSecretClientInput} removes it from everything that
     * outlives the turn.
     */
    private String secretClientInput;

    /**
     * Revisions this turn has taken under {@code hitlConfig.onRejection: REVISE}. A
     * resume reads it back from the paused step's candidate, and a pause writes it
     * onto the next one, so the bound holds across pauses and reloads.
     */
    private int revisionRoundsUsed;
    /**
     * Whether this run starts a new step of an existing conversation (not a rerun,
     * not the start): only such a turn inherits the email gate's {@code everyTurn}
     * pause from the conversation (EmailApprovalGate#preRunRequested).
     */
    private boolean newTurn;
    /** Whether this run is the conversation's {@code CONVERSATION_START} turn. */
    private boolean startTurn;

    /**
     * Agent Health: the execution ids of the undone steps this turn's new step
     * discards, collected before the redo cache is dropped — see
     * {@link TurnExecutions}.
     */
    private List<String> discardedExecutions;

    /**
     * Conversation output written when a rejection revised the answer: the
     * revision's number, so templates can tell a revision from a first answer
     * ({@code {memory.current.hitlRevision}}). {@code hitlDecision} stays
     * {@code REJECTED} — it is the decision on the draft.
     */
    static final String HITL_REVISION_OUTPUT_KEY = "hitlRevision";

    /** {@code decidedBy} prefix of a decision made with a Slack button. */
    private static final String SLACK_DECIDER_PREFIX = "slack:";

    /** Counter of rejected rule pauses under REVISE, tagged by outcome. */
    static final String REVISION_METER = "eddi.hitl.revision";

    Conversation(List<IExecutableWorkflow> executableWorkflows, IConversationMemory conversationMemory, IPropertiesHandler propertiesHandler,
            IConversationOutputRenderer outputProvider) {
        this.executableWorkflows = executableWorkflows;
        this.conversationMemory = conversationMemory;
        this.propertiesHandler = propertiesHandler;
        this.outputProvider = outputProvider;
        applyUserMemoryConfig();
        captureRestoredLongTermBaseline();
    }

    /**
     * Carries the agent's user-memory configuration onto this turn's memory object.
     * <p>
     * This has to happen per turn, not per conversation. The field is not part of
     * the persisted snapshot, and every request rebuilds memory from the store — so
     * setting it only in {@link #init(Map)} meant it was present for the
     * CONVERSATION_START turn and null for every turn after it. The gate in
     * {@code ContextualToolsProvider.addUserMemoryToolIfEnabled} reads exactly that
     * field, so the {@code UserMemoryTool} was never assembled on a turn a user
     * could actually talk to. An agent with memory fully enabled could not write a
     * single memory, silently: no error, no log line, the store simply stayed at
     * zero — and the model, handed no tool, went on to state that it had saved
     * things it had not, once leaking raw tool-call syntax into user-visible
     * output. The constructor is the one point every path goes through
     * ({@code Agent#continueConversation} builds a Conversation for say, resume and
     * rerun alike).
     */
    private void applyUserMemoryConfig() {
        AgentConfiguration.UserMemoryConfig memoryConfig = propertiesHandler.getUserMemoryConfig();
        if (memoryConfig != null) {
            conversationMemory.setUserMemoryConfig(memoryConfig);
        }
        // Separate from the config: the config now arrives for every agent that
        // declares one, but only enableMemoryTools may attach the LLM memory tool.
        conversationMemory.setMemoryToolsEnabled(propertiesHandler.isMemoryToolsEnabled());
    }

    /**
     * Constructor-time baseline capture, i.e. over memory hydrated from the
     * conversation document.
     * <p>
     * The baseline must model what the USER MEMORY STORE holds, not what the
     * conversation document holds — and those two diverge whenever a turn ends
     * without {@link #postConversationLifecycleTasks()} running. A HITL pause is
     * the canonical case: {@code executeConversationStep} skips the post-tasks (so
     * nothing is upserted to {@code usermemories}), yet the AWAITING_HUMAN snapshot
     * still writes every conversation property into the conversation document. If
     * the next {@code Conversation} (built by {@code Agent#continueConversation} to
     * serve the resume) captured that document as its baseline, the diff would
     * report "unchanged" and the property would never be persisted — silently and
     * permanently lost. The same holds for a turn that ended in ERROR or was
     * interrupted.
     * <p>
     * So the document is only trusted as a persisted baseline when the previous
     * turn demonstrably completed (READY / ENDED), or when there is no previous
     * turn at all (state still {@code null} on a freshly created memory). Otherwise
     * the baseline stays empty and every longTerm property is written — the
     * pre-diff behaviour, which is safe because {@code upsert} is idempotent.
     */
    private void captureRestoredLongTermBaseline() {
        captureLongTermBaseline();
        if (conversationMemory == null) {
            return;
        }
        ConversationState restoredState = conversationMemory.getConversationState();
        if (!priorTurnPersistedLongTermProperties(restoredState)) {
            // Not trusted as persisted: only the turn-start values stay (see
            // longTermAtTurnStart).
            longTermBaseline.clear();
            LOGGER.debugf("[MEMORY] Conversation %s restored in state %s — the previous turn never ran "
                    + "storePropertiesPermanently(), so its longTerm properties are treated as unpersisted.",
                    sanitize(conversationMemory.getConversationId()), restoredState);
        }
    }

    private static boolean priorTurnPersistedLongTermProperties(ConversationState restoredState) {
        return restoredState == null
                || restoredState == ConversationState.READY
                || restoredState == ConversationState.ENDED;
    }

    /**
     * Records the current longTerm properties as the persisted baseline for this
     * turn.
     */
    private void captureLongTermBaseline() {
        longTermBaseline.clear();
        longTermAtTurnStart.clear();
        if (conversationMemory == null) {
            return;
        }
        IConversationProperties properties = conversationMemory.getConversationProperties();
        if (properties == null) {
            return;
        }
        properties.forEach((key, property) -> {
            if (property != null && property.getScope() == Scope.longTerm) {
                longTermBaseline.put(key, valueCopy(property));
            }
        });
        longTermAtTurnStart.putAll(longTermBaseline);
    }

    /**
     * An independent copy of {@code property} for the baseline. The live property
     * can be changed in place — the turn-end secret scrub rewrites its value — and
     * a baseline holding the same object would then still equal it, so the scrubbed
     * value was never written and the user-memory store kept the secret.
     */
    private static Property valueCopy(Property property) {
        return PropertyValues.copyOf(property);
    }

    @Override
    public boolean isEnded() {
        return getConversationState() == ConversationState.ENDED;
    }

    @Override
    public void endConversation() {
        setConversationState(ConversationState.ENDED);
    }

    @Override
    public IConversationMemory getConversationMemory() {
        return conversationMemory;
    }

    @Override
    public void init(Map<String, Context> context) throws LifecycleException {
        setConversationState(ConversationState.READY);

        addConversationStartAction(conversationMemory.getCurrentStep());

        // The config is applied in the constructor, which every turn goes through —
        // init() is only the first of them. Re-applying is harmless but pointless.

        // Load all user properties from usermemories (always, regardless of
        // enableMemoryTools)
        loadUserProperties(conversationMemory, context);

        startTurn = true;
        try {
            var lifecycleData = prepareLifecycleData("", context, null);
            executeConversationStep(lifecycleData, null);
        } finally {
            startTurn = false;
            TurnExecutions.stamp(conversationMemory.getCurrentStep(), discardedExecutions);
            recordAgentVersion(false);
            checkActionsForConversationEnd();
        }
    }

    private void setConversationState(ConversationState conversationState) {
        this.conversationMemory.setConversationState(conversationState);
    }

    private static void addConversationStartAction(IWritableConversationStep currentStep) {
        List<String> conversationEndArray = Collections.singletonList(CONVERSATION_START);
        currentStep.set(ACTIONS, conversationEndArray);
        currentStep.addConversationOutputList(ACTIONS.key(), conversationEndArray);
    }

    /**
     * One entry per key. A key can be visible more than once — the shared
     * {@code global} row and this agent's own {@code self} or {@code group} row are
     * different documents, and they coexist, for instance when an agent whose
     * {@code defaultVisibility} is {@code self} writes a key that an older version
     * stored globally. Each lands in the same property slot, so without a choice
     * the last one listed won — for a recall ordered by update time, the OLDER
     * value. The most specific scope wins ({@code self}, then {@code group}, then
     * {@code global}), the newest breaking a tie; the shared row itself is left
     * untouched, since other agents may still read it.
     */
    static List<UserMemoryEntry> mostSpecificPerKey(List<UserMemoryEntry> entries) {
        entries = withoutReplacedEntries(entries);
        Map<String, UserMemoryEntry> byKey = new LinkedHashMap<>();
        for (UserMemoryEntry entry : entries) {
            byKey.merge(entry.key(), entry, (kept, candidate) -> precedes(candidate, kept) ? candidate : kept);
        }
        return new ArrayList<>(byKey.values());
    }

    /**
     * Drops a {@code SUPERSEDED} entry when this reader also sees another entry for
     * its key that is not superseded — the replacement wins over scope precedence,
     * which is the point of superseding a more specific (say {@code self}) value by
     * a newer {@code global} one. A superseded entry that is the reader's ONLY
     * entry for its key is kept: Dream only supersedes where the replacement
     * reaches every reader, so this is the recall window or a changed group
     * membership hiding the replacement, and losing the fact altogether would be
     * worse than an older value.
     */
    static List<UserMemoryEntry> withoutReplacedEntries(List<UserMemoryEntry> entries) {
        if (entries.stream().noneMatch(e -> e.assessment() == UserMemoryEntry.Assessment.SUPERSEDED)) {
            return entries;
        }
        Set<String> keysWithCurrentEntry = new HashSet<>();
        for (UserMemoryEntry entry : entries) {
            if (entry.assessment() != UserMemoryEntry.Assessment.SUPERSEDED) {
                keysWithCurrentEntry.add(entry.key());
            }
        }
        return entries.stream()
                .filter(e -> e.assessment() != UserMemoryEntry.Assessment.SUPERSEDED || !keysWithCurrentEntry.contains(e.key()))
                .toList();
    }

    /**
     * Name of the conversation-scoped property listing the loaded memories that
     * Dream marked {@code CONTESTED} — another entry for the same key holds a
     * different value — as {@code key -> true}. Present only when there is at least
     * one, so {@code {#if properties.contestedMemories}} gates a "please clarify"
     * instruction, {@code {properties.contestedMemories.language}} asks about one
     * key and {@code {properties.contestedMemories.keys}} lists them. The competing
     * value is deliberately not exposed: it may be another agent's private
     * ({@code self}) memory. Rewriting a key removes it from the marker.
     */
    public static final String KEY_CONTESTED_MEMORIES = ContestedMemoryMarker.KEY;

    /**
     * Conversation property holding the user's document library cards (WP-5a.3): a
     * list of {@code {name, title, pages, savedAt}} maps, most recently saved or
     * opened first, at most the agent's {@code documents.library.maxCardsRecalled}.
     * Present only when there is at least one card and the user may have a library.
     * A designer shows it with {@code {properties.document_library}}; EDDI puts
     * nothing into a prompt by itself. A long-term memory of the same name wins,
     * with a WARN, as for {@link #KEY_CONTESTED_MEMORIES}.
     */
    public static final String KEY_DOCUMENT_LIBRARY = "document_library";

    private static boolean precedes(UserMemoryEntry a, UserMemoryEntry b) {
        int byScope = Integer.compare(scopeRank(a.visibility()), scopeRank(b.visibility()));
        if (byScope != 0) {
            return byScope < 0;
        }
        return a.updatedAt() != null && (b.updatedAt() == null || a.updatedAt().isAfter(b.updatedAt()));
    }

    private static int scopeRank(Visibility visibility) {
        if (visibility == Visibility.self) {
            return 0;
        }
        return visibility == Visibility.group ? 1 : 2;
    }

    /**
     * Loads user properties from the {@code usermemories} collection. This replaces
     * both the old {@code loadLongTermProperties()} (which read from the legacy
     * {@code properties} collection) and the old {@code loadUserMemories()}.
     * <p>
     * Uses {@link IUserMemoryStore#getVisibleEntries} which handles visibility
     * scoping (self + group + global). Recall order and max entries come from
     * {@link AgentConfiguration.UserMemoryConfig} if available, or sensible
     * defaults.
     */
    private void loadUserProperties(IConversationMemory memory, Map<String, Context> context) throws LifecycleException {
        IUserMemoryStore store = propertiesHandler.getUserMemoryStore();
        if (store == null)
            return;

        try {
            String userId = memory.getUserId();
            String agentId = memory.getAgentId();
            List<String> groupIds = extractGroupIds(context);

            // One authority for the defaults: the field initialisers on
            // UserMemoryConfig. There used to be a second set of constants here for the
            // absent-config case, and they disagreed — 1000 recalled entries with no
            // block, 50 with an empty one. So adding "userMemoryConfig": {...} for an
            // unrelated reason (say, to set defaultVisibility) cut recall twentyfold,
            // in a diff that does not mention maxRecallEntries. Nothing above DEBUG
            // said so, and templates for the dropped keys render empty rather than
            // failing. Constructing the defaults instead makes "no block" and "empty
            // block" provably identical.
            AgentConfiguration.UserMemoryConfig config = memory.getUserMemoryConfig();
            if (config == null) {
                config = new AgentConfiguration.UserMemoryConfig();
            }
            String recallOrder = config.getRecallOrder();
            int maxEntries = config.getMaxRecallEntries();

            // A member that requires peer verification is shown no agent text that no
            // signature covers: a group- or global-visible memory whose value another
            // agent wrote is such text. The store leaves those out before the limit.
            // A conversation no mail started is shown no entry a mail-started one wrote
            // (UserMemoryEntry#origin); the store leaves those out before the limit
            // too. A tainted conversation reads everything: it can be tainted no more.
            boolean tainted = TurnOrigin.ofConversation(memory.getOrigin(), userId) != null;
            // A conversation that answers into a discussion somebody other than its
            // starter reads (a member's, or one the work was handed to from there) is
            // given none of the user's own memories: only those shared with the group.
            // What it is told ends up in front of the other people. The store applies
            // that restriction in its query, so the recall window counts the group's
            // entries alone: a personal entry never takes the place of a group one.
            String discussionId = DiscussionAudience.idOf(context);
            boolean shared = propertiesHandler.isSharedDiscussion(discussionId);
            if (discussionId != null && !shared) {
                // Recorded with the load itself: the roster is read again before the first
                // task runs, and somebody may have joined by then.
                DiscussionAudience.markShared(memory, false);
            }
            List<UserMemoryEntry> visible;
            if (shared) {
                visible = store.getGroupEntries(userId, agentId, groupIds, recallOrder, maxEntries, tainted, memory.isPeerVerificationRequired());
            } else if (tainted) {
                visible = memory.isPeerVerificationRequired()
                        ? store.getVisibleEntriesForVerifyingReader(userId, agentId, groupIds, recallOrder, maxEntries, true)
                        : store.getVisibleEntries(userId, agentId, groupIds, recallOrder, maxEntries, true);
            } else {
                visible = memory.isPeerVerificationRequired()
                        ? store.getVisibleEntriesForVerifyingReader(userId, agentId, groupIds, recallOrder, maxEntries)
                        : store.getVisibleEntries(userId, agentId, groupIds, recallOrder, maxEntries);
            }
            List<UserMemoryEntry> entries = mostSpecificPerKey(visible);

            Map<String, Object> contested = new LinkedHashMap<>();
            for (UserMemoryEntry entry : entries) {
                if (IUserMemoryStore.isEngineKey(entry.key())) {
                    // Stored before such keys were refused (A6): loaded, it would replace
                    // the engine's own property — a planted summary_through_step hid the
                    // whole history from the model. Ignored, never deleted here.
                    LOGGER.warnf("[MEMORY] Ignoring the memory '%s' of user '%s': keys starting with '%s' belong to the engine",
                            sanitize(entry.key()), sanitize(userId), IUserMemoryStore.ENGINE_KEY_PREFIX);
                    continue;
                }
                Property prop = entryToProperty(entry);
                if (entry.assessment() == UserMemoryEntry.Assessment.CONTESTED) {
                    contested.put(entry.key(), true);
                }

                // Special handling for userInfo (needs to be stored as conversation-scoped map)
                if (KEY_USER_INFO.equals(entry.key()) && entry.value() instanceof Map<?, ?>) {
                    @SuppressWarnings("unchecked")
                    var userInfoMap = (Map<String, Object>) entry.value();
                    // Conversation-scoped, but still a recalled memory: it keeps the
                    // visibility it is stored with, so a conversation that becomes shared
                    // later can tell whether it is the group's (recordSharedDiscussion).
                    var userInfo = new Property(KEY_USER_INFO, userInfoMap, Scope.conversation);
                    userInfo.setVisibility(entry.visibility());
                    memory.getConversationProperties().put(KEY_USER_INFO, userInfo);
                } else {
                    memory.getConversationProperties().put(entry.key(), prop);
                }
            }

            if (!contested.isEmpty()) {
                Property occupant = memory.getConversationProperties().get(KEY_CONTESTED_MEMORIES);
                if (occupant != null && occupant.getScope() == Scope.longTerm) {
                    LOGGER.warnf("[MEMORY] Not exposing %d contested memories as '%s' for agent='%s': a memory of that name exists",
                            contested.size(), KEY_CONTESTED_MEMORIES, sanitize(agentId));
                } else {
                    memory.getConversationProperties().put(KEY_CONTESTED_MEMORIES,
                            new Property(KEY_CONTESTED_MEMORIES, contested, Scope.conversation));
                }
            }

            if (!entries.isEmpty()) {
                LOGGER.debugf("[MEMORY] Loaded %d user properties for user='%s', agent='%s'", entries.size(), userId, agentId);
            }

            // The library's cards are not among `visible` (the stores leave category
            // document out of a recall, so cards never take the places of memories):
            // they are loaded on their own, capped, into one property.
            // ... and none at all in a shared discussion: they describe the user's own
            // files.
            if (!shared) {
                loadDocumentCards(memory, store, userId, agentId, tainted);
            }

            // Everything just loaded came FROM the store — it is by definition already
            // persisted and must not be re-upserted at the end of this turn.
            captureLongTermBaseline();
        } catch (IResourceStore.ResourceStoreException e) {
            throw new LifecycleException("Failed to load user properties: " + e.getLocalizedMessage(), e);
        }
    }

    /**
     * Loads the user's document library cards into {@link #KEY_DOCUMENT_LIBRARY}:
     * at most the largest {@code documents.library.maxCardsRecalled} of this
     * agent's workflows, only for a user who may have a library. As for memories, a
     * conversation no mail started is shown no card a mail-started one wrote. A
     * failure costs the cards, never the conversation.
     */
    private void loadDocumentCards(IConversationMemory memory, IUserMemoryStore store, String userId, String agentId, boolean tainted) {
        int max = documentCardsRecalled();
        if (max <= 0 || !propertiesHandler.isLibraryUser()) {
            return;
        }
        try {
            List<Map<String, Object>> cards = DocumentCardWriter.recall(store, propertiesHandler.getAttachmentStore(), userId, agentId,
                    memory.isPeerVerificationRequired(), tainted, max);
            if (cards.isEmpty()) {
                return;
            }
            Property occupant = memory.getConversationProperties().get(KEY_DOCUMENT_LIBRARY);
            if (occupant != null && occupant.getScope() == Scope.longTerm) {
                LOGGER.warnf("[MEMORY] Not exposing %d document library cards as '%s' for agent='%s': a memory of that name exists",
                        cards.size(), KEY_DOCUMENT_LIBRARY, sanitize(agentId));
                return;
            }
            memory.getConversationProperties().put(KEY_DOCUMENT_LIBRARY,
                    new Property(KEY_DOCUMENT_LIBRARY, new ArrayList<Object>(cards), Scope.conversation));
        } catch (Exception e) {
            LOGGER.warnf("[MEMORY] Could not load the document library cards for agent='%s': %s", sanitize(agentId),
                    e.getClass().getSimpleName());
        }
    }

    private int documentCardsRecalled() {
        int max = 0;
        if (executableWorkflows != null) {
            for (IExecutableWorkflow workflow : executableWorkflows) {
                if (workflow != null) {
                    max = Math.max(max, workflow.documentCardsRecalled());
                }
            }
        }
        return max;
    }

    private ConversationState getConversationState() {
        return this.conversationMemory.getConversationState();
    }

    /**
     * The step results a rerun discards before re-executing: the rendered answer
     * and its quick replies.
     */
    private static final List<String> RERUN_CLEARED_RESULT_TYPES = List.of("output", "quickReplies");

    /**
     * Where a rerun restarts the pipeline — the earliest task type that can
     * <em>produce</em> what {@link #RERUN_CLEARED_RESULT_TYPES} discards.
     * <p>
     * Selective execution runs the suffix of the pipeline from the first task
     * matching any of these types, so this set and the cleared set have to agree: a
     * rerun must never clear a result it will not regenerate. Restarting at
     * {@code output} alone did exactly that on any LLM agent. The model's answer is
     * stored under {@code output} but is written by the {@code langchain} task,
     * which sits <em>before</em> the output task — so the answer was wiped,
     * {@code ai.labs.llm} never re-ran, and the output task alone had nothing left
     * to render. The turn came back 200 with {@code conversationOutputs[n].output}
     * an empty array, destroying the reply instead of retrying it — and taking it
     * out of the model's own history with it.
     * <p>
     * Restarting at {@code langchain} re-runs the model and every task after it.
     * Whatever precedes it keeps its results — in the standard workflow layout
     * ({@code AgentSetupService#createWorkflowConfig}) that is parser, behavior
     * rules, property setters and HTTP/MCP calls, so a retry does not re-fire those
     * external side effects. That is the layout, not an invariant: a workflow that
     * deliberately places {@code httpcalls} <em>after</em> its LLM step will re-run
     * those calls on a rerun, which is the same thing "re-execute the last step"
     * has always meant for whatever follows the restart point.
     * <p>
     * A rule-based agent has no {@code langchain} task, so it still restarts at
     * {@code output} and behaves exactly as before.
     */
    private static final List<String> RERUN_RESTART_TASK_TYPES = List.of("langchain", "output", "quickReplies");

    /**
     * Step data a rerun drops before re-executing that is not a rendered result:
     * the model's own claim of how the conversation went
     * ({@code report_conversation_outcome}). The rerun replaces the run that made
     * it, so the claim must come from the new run or not at all — else Agent Health
     * would record the old run's claim on the replacement turn.
     */
    private static final List<String> RERUN_CLEARED_STEP_KEYS = List.of(MemoryKeys.HEALTH_SELF_REPORTED_OUTCOME,
            MemoryKeys.RERUN_FAILED_TASKS.key());

    /**
     * Where the turn being rerun failed, per workflow id: the absolute index and
     * type of the earliest failed task, from the step's {@code taskErrors}. Set for
     * the duration of {@link #rerun} only; empty otherwise.
     */
    private Map<String, FailedTask> rerunFailedTasks = Map.of();

    /**
     * A failed task's position in its workflow, as {@code taskErrors} records it.
     */
    record FailedTask(int index, String type) {
    }

    @Override
    public void rerun(final Map<String, Context> contexts) throws ConversationNotReadyException, LifecycleException {
        // The turn being rerun failed in a task before the restart point (an httpcall,
        // an MCP call, a property setter): restart at that task too. Restarting at the
        // model alone answered without the data the failed task should have fetched,
        // reported the turn READY, and left its failure record on the step.
        // Nothing is read or cleared for a rerun that runStep refuses anyway.
        if (getConversationState() == ConversationState.EXECUTION_INTERRUPTED) {
            throw new ConversationNotReadyException(
                    "The last turn was interrupted: a rerun would repeat the turn before it, so send the message again");
        }
        // Only a turn that failed (ERROR): a turn that continued past a failed task and
        // completed keeps the ordinary restart point. Checked before anything is
        // cleared, so a refused rerun changes nothing.
        checkIfConversationInProgress();
        // The failed task is located by its position, not by its type: a workflow
        // with two tasks of one type (two httpcalls steps) must not run the first
        // again when the second failed. A failure recorded without a position (before
        // taskErrors carried one) restarts where every rerun does.
        Map<String, FailedTask> failedTasks = getConversationState() == ConversationState.ERROR ? failedTasksOfCurrentStep() : Map.of();
        // A position in a workflow this agent no longer has means nothing.
        if (!failedTasks.isEmpty()) {
            failedTasks.keySet().retainAll(executableWorkflows.stream().map(IExecutableWorkflow::getWorkflowId).collect(Collectors.toSet()));
        }
        if (failedTasks.isEmpty()) {
            runStep("", contexts, false, RERUN_CLEARED_RESULT_TYPES, RERUN_CLEARED_STEP_KEYS, RERUN_RESTART_TASK_TYPES);
            return;
        }
        clearFailureRecord();
        rerunFailedTasks = failedTasks;
        try {
            // The tasks before the failed one keep what they produced (and the workflows
            // before it are not run again), so no result type is cleared: a result is
            // dropped only when the task that wrote it runs again.
            runStep("", contexts, false, List.of(), RERUN_CLEARED_STEP_KEYS, RERUN_RESTART_TASK_TYPES);
        } finally {
            rerunFailedTasks = Map.of();
        }
    }

    /**
     * The earliest failed task per workflow that the current step records
     * ({@code taskErrors}, written by the lifecycle for every failed task). An
     * entry without a position is left out. The index is read as any number: the
     * stores hand back what their JSON mapping decoded.
     */
    private Map<String, FailedTask> failedTasksOfCurrentStep() {
        IWritableConversationStep step = conversationMemory.getCurrentStep();
        Map<String, FailedTask> failed = new HashMap<>();
        if (step == null) {
            return failed;
        }
        // The position the lifecycle recorded for every failure that stopped the turn,
        // whatever the onFailure policy left in the caller-facing digest.
        IData<List<Map<String, Object>>> recorded = step.getLatestData(MemoryKeys.RERUN_FAILED_TASKS);
        if (recorded != null && recorded.getResult() != null && !recorded.getResult().isEmpty()) {
            // Only the tasks that stopped the turn: the digest also lists a failure the
            // pipeline continued past (continueOnFailure), which is not where it stopped.
            collectFailedTasks(recorded.getResult(), failed);
            return failed;
        }
        // Legacy fallback: a turn recorded before the stop position was kept apart.
        ConversationOutput output = step.getConversationOutput();
        Object errors = output == null ? null : output.get(MemoryKeys.TASK_ERRORS);
        if (errors instanceof List<?> list) {
            collectFailedTasks(list, failed);
        }
        return failed;
    }

    private static void collectFailedTasks(List<?> entries, Map<String, FailedTask> failed) {
        for (Object error : entries) {
            if (error instanceof Map<?, ?> digest && digest.get(ILifecycleManager.KEY_FAILED_WORKFLOW_ID) instanceof String workflowId
                    && digest.get(ILifecycleManager.KEY_FAILED_TASK_INDEX) instanceof Number index && digest.get("taskType") instanceof String type
                    && !type.isBlank() && index.intValue() >= 0) {
                failed.merge(workflowId, new FailedTask(index.intValue(), type), (a, b) -> a.index() <= b.index() ? a : b);
            }
        }
    }

    /**
     * Removes the failure the rerun is about to retry: the {@code taskErrors}
     * output and, under strict write, the {@code task_failed_<id>} actions. Left in
     * place they kept saying the turn failed after it succeeded, and the next
     * turn's rules still saw the failure actions.
     */
    private void clearFailureRecord() {
        IWritableConversationStep step = conversationMemory.getCurrentStep();
        // Removed, not reset: a reset leaves an empty list, which still reads as
        // "this turn reported task errors" to a client that checks for the key.
        ConversationOutput output = step.getConversationOutput();
        if (output != null) {
            output.remove(MemoryKeys.TASK_ERRORS);
        }
        // The full texts belong to those entries, by position: gone together, and
        // kept together by a rerun that keeps the entries.
        step.removeData(MemoryKeys.RESTRICTED_TASK_ERRORS.key());
        IData<List<String>> actions = step.getLatestData(MemoryKeys.ACTIONS);
        if (actions != null && actions.getResult() != null && actions.getResult().stream().anyMatch(Conversation::isFailureAction)) {
            List<String> kept = actions.getResult().stream().filter(action -> !isFailureAction(action)).toList();
            var replaced = new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(kept));
            replaced.setPublic(actions.isPublic());
            step.storeData(replaced);
        }
        // injectFailureAction also appended the action to the conversation output,
        // which
        // is what the returned "actions" list reads: a retry that adds no action would
        // otherwise still report the failure it has just handled.
        if (output != null && output.get(MemoryKeys.ACTIONS.key()) instanceof List<?> outputActions
                && outputActions.stream().anyMatch(action -> action instanceof String name && isFailureAction(name))) {
            List<Object> keptOutput = outputActions.stream().filter(action -> !(action instanceof String name && isFailureAction(name)))
                    .collect(Collectors.toCollection(ArrayList::new));
            if (keptOutput.isEmpty()) {
                output.remove(MemoryKeys.ACTIONS.key());
            } else {
                output.put(MemoryKeys.ACTIONS.key(), keptOutput);
            }
        }
    }

    private static boolean isFailureAction(String action) {
        return action != null && action.startsWith(TASK_FAILED_ACTION_PREFIX);
    }

    /**
     * The prefix of the action the lifecycle adds for a failed task under strict
     * write.
     */
    static final String TASK_FAILED_ACTION_PREFIX = "task_failed_";

    @Override
    public void say(final String message, final Map<String, Context> contexts) throws LifecycleException, ConversationNotReadyException {
        runStep(message, contexts, true, new LinkedList<>(), List.of(), new LinkedList<>());
    }

    /**
     * @param clearedResultTypes
     *            task-type results to drop from the current step before executing
     * @param clearedStepKeys
     *            further step data to drop from the current step before executing
     * @param restartTaskTypes
     *            the pipeline restarts at the first task matching one of these;
     *            empty means "run every task"
     */
    private void runStep(String message, Map<String, Context> contexts, boolean startNewStep,
                         List<String> clearedResultTypes, List<String> clearedStepKeys, List<String> restartTaskTypes)
            throws ConversationNotReadyException, LifecycleException {

        // No rerun after an interruption: an interrupted turn usually stored no step,
        // so the current one is the turn before it.
        // Refused at admission too (ConversationService); this is the backstop for a
        // state that changed while the rerun was queued.
        if (!startNewStep && getConversationState() == ConversationState.EXECUTION_INTERRUPTED) {
            throw new ConversationNotReadyException(
                    "The last turn was interrupted: a rerun would repeat the turn before it, so send the message again");
        }
        // Auto-recover from transient interrupted state
        if (getConversationState() == ConversationState.EXECUTION_INTERRUPTED) {
            LOGGER.infof("Auto-recovering conversation %s from EXECUTION_INTERRUPTED",
                    conversationMemory.getConversationId());
            setConversationState(ConversationState.READY);
        }

        checkIfConversationInProgress();

        // A step the email gate rejected keeps its input away from every model: a rerun
        // would rebuild the request from that very step, with no new approval asked.
        // The sender's next mail is a new step and is gated on its own.
        if (!startNewStep && conversationMemory.getCurrentStep() != null && conversationMemory.getCurrentStep()
                .getData(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + EmailApprovalGate.WITHHELD_BY) != null) {
            throw new ConversationNotReadyException("The last step was rejected by the email approval gate and cannot be re-run.");
        }

        var stepBefore = conversationMemory.getCurrentStep();
        try {
            setConversationState(ConversationState.IN_PROGRESS);
            newTurn = startNewStep;

            if (startNewStep) {
                // What a stopped turn kept for its rerun (keepStepPropertiesForRerun) ends
                // here, with the turn it belonged to.
                var failedStep = conversationMemory.getCurrentStep();
                if (failedStep != null && failedStep.getData(MemoryKeys.RERUN_FAILED_TASKS.key()) != null) {
                    removeOldInvalidProperties();
                }
                startNextStep();
                // The turn's starting point for undo — see recordPropertyChanges.
                propertiesAtTurnStart = conversationMemory instanceof ConversationMemory cm ? cm.serializedProperties() : null;
            }
            clearedStepKeys.forEach(conversationMemory.getCurrentStep()::removeData);
            var lifecycleData = prepareLifecycleData(message, contexts, clearedResultTypes);
            executeConversationStep(lifecycleData, restartTaskTypes);

        } catch (LifecycleException.LifecycleInterruptedException e) {
            setConversationState(ConversationState.EXECUTION_INTERRUPTED);
            throw e;
        } catch (Exception e) {
            setConversationState(ConversationState.ERROR);
            throw new LifecycleException(e.getLocalizedMessage(), e);
        } finally {
            // Recorded last, after the pipeline, so a step's existing data keeps its
            // positions — detailed snapshots are read by index — and on every run: a
            // rerun re-executes the step, possibly on another version than the first.
            TurnExecutions.stamp(conversationMemory.getCurrentStep(), discardedExecutions);
            // Still the step from before: a rerun — or a turn that failed before it got
            // its own step, which must not pass the older one off as new either.
            recordAgentVersion(conversationMemory.getCurrentStep() == stepBefore);
            checkActionsForConversationEnd();

            if (getConversationState() == ConversationState.IN_PROGRESS) {
                setConversationState(ConversationState.READY);
            }

            if (outputProvider != null) {
                outputProvider.renderOutput(conversationMemory);
            }
        }
    }

    private void checkIfConversationInProgress() throws ConversationNotReadyException {
        if (getConversationState() == ConversationState.IN_PROGRESS) {
            throw new ConversationNotReadyException("Conversation is currently IN_PROGRESS! Please try again later!");
        }
        if (getConversationState() == ConversationState.AWAITING_HUMAN) {
            throw new ConversationNotReadyException("Conversation is AWAITING_HUMAN approval. Use the /resume endpoint.");
        }
    }

    private void postConversationLifecycleTasks() throws IResourceStore.ResourceStoreException {
        if (propertiesAtTurnStart != null && conversationMemory instanceof ConversationMemory cm) {
            // After the step-scope cleanup (the turn's finally block, see
            // clearStepScopedPropertiesUnlessPaused), so only what outlives the turn is
            // recorded.
            // A turn completed through a HITL resume runs in a new Conversation without
            // this snapshot and records nothing — undo then leaves its properties as
            // they are, which is the behaviour every turn had before.
            cm.recordPropertyChanges(propertiesAtTurnStart);
        }
        // Cluster mode (A1): the user-memory upsert is NOT fenced — only the
        // conversation snapshot is — so it is the one write a node that can no longer
        // trust its lease must not make: another node may already run this
        // conversation's next turn. Asked of the lease itself, right before the write,
        // rather than of the cancel flag its lost-callback raises, which can arrive
        // later. The owed writes are already recorded on the memory
        // (recordPendingLongTermWrites), so they are not lost: the turn that commits
        // next writes them.
        if (conversationMemory.isLeaseLost()) {
            LOGGER.warnf("Not writing the long-term properties of conversation %s: this node's lease on it is lost",
                    conversationMemory.getConversationId());
            return;
        }
        commitLongTermPropertiesAfterTheTurn();
    }

    /**
     * Writes the turn's long-term properties to the user memory store — but only
     * once the turn itself is stored (A5).
     * <p>
     * They used to be written here, inside the pipeline, before the conversation
     * write; when that write then failed (a document over MongoDB's 16 MB, a
     * PostgreSQL data error, a fence, a conflict) the turn did not exist, yet the
     * memories it set did. Now the write is handed to the turn's committer
     * ({@link IConversationMemory#deferUntilCommitted}), which runs it right after
     * a successful store (every path that stores a turn does, see
     * {@code ConversationStepRunner#commitDeferredWork}). The stored document still
     * names the keys owed ({@code pendingLongTermWrites}, recorded on every exit of
     * the turn): if the write fails, or the node dies before it, the next turn
     * finds them and writes them — upserts are idempotent. After a successful write
     * the committer clears them. A memory that cannot defer (none in production) is
     * written at once, as before.
     */
    private void commitLongTermPropertiesAfterTheTurn() throws IResourceStore.ResourceStoreException {
        if (propertiesHandler.getUserMemoryStore() == null) {
            return;
        }
        Set<String> owed = new LinkedHashSet<>(conversationMemory.getPendingLongTermWrites());
        if (!conversationMemory.deferUntilCommitted(() -> {
            if (conversationMemory.isLeaseLost()) {
                LOGGER.warnf("Not writing the long-term properties of conversation %s: this node's lease on it is lost",
                        conversationMemory.getConversationId());
                return;
            }
            storePropertiesPermanently(owed);
        })) {
            storePropertiesPermanently(owed);
            return;
        }
        // The keys this turn rewrites are no longer contested (the write records them
        // as ACCEPTED); decided now so the stored document agrees. A make-up write is
        // not: the store may still refuse it (the slot changed or was removed), and
        // then
        // nothing was accepted, so the marker is lifted only when the write confirms it
        // (see storePropertiesPermanently). The owed markers stay in the stored
        // document
        // until the write has succeeded (S5).
        Set<String> rewritten = longTermKeysToWrite(owed);
        rewritten.removeIf(key -> isMakeUp(owed, key, conversationMemory.getConversationProperties().get(key)));
        liftContestedMarkers(rewritten);
    }

    /**
     * Whether the write of {@code key} is a make-up write: owed by an earlier turn
     * and not changed by this one.
     */
    private boolean isMakeUp(Set<String> owed, String key, Property property) {
        return owed.contains(key) && property != null && property.equals(longTermAtTurnStart.get(key));
    }

    /**
     * The longTerm properties {@link #storePropertiesPermanently} writes: those
     * changed since the baseline or owed by an earlier turn, except the keys the
     * user memory store refuses.
     */
    private Set<String> longTermKeysToWrite(Set<String> owed) {
        Set<String> keys = new LinkedHashSet<>();
        conversationMemory.getConversationProperties().forEach((key, property) -> {
            if (property != null && property.getScope() == Scope.longTerm && !IUserMemoryStore.isRefusedWriteKey(key)
                    && (owed.contains(key) || !property.equals(longTermBaseline.get(key)))) {
                keys.add(key);
            }
        });
        return keys;
    }

    /**
     * Records which agent version runs the current step, and — on the first step
     * after the conversation moved to another compatible version — where it moved
     * from. See {@link MemoryKeys#AGENT_VERSION}.
     *
     * @param existingStep
     *            whether the step was there before this run, so that it may hold
     *            what an earlier version was told
     */
    private void recordAgentVersion(boolean existingStep) {
        Integer agentVersion = conversationMemory.getAgentVersion();
        if (agentVersion == null) {
            return;
        }
        var currentStep = conversationMemory.getCurrentStep();
        List<Integer> ranBefore = existingStep ? versionsBeforeRerun(currentStep, agentVersion) : List.of();
        currentStep.set(MemoryKeys.AGENT_VERSION, agentVersion);
        Integer previousVersion = conversationMemory.takePreviousAgentVersion();
        if (previousVersion != null) {
            currentStep.set(MemoryKeys.AGENT_VERSION_CHANGE, Map.of("from", previousVersion, "to", agentVersion));
        }
        if (!ranBefore.isEmpty()) {
            currentStep.set(MemoryKeys.AGENT_VERSIONS_BEFORE_RERUN, ranBefore);
        }
    }

    /**
     * The versions other than {@code agentVersion} an existing step belongs to:
     * those it ran on, and the one it was written to when the conversation moved on
     * it, which a further move is about to overwrite. See
     * {@link MemoryKeys#AGENT_VERSIONS_BEFORE_RERUN}.
     */
    private static List<Integer> versionsBeforeRerun(IConversationMemory.IConversationStep step, Integer agentVersion) {
        Set<Integer> versions = new LinkedHashSet<>();
        IData<List<Integer>> earlier = step.getLatestData(MemoryKeys.AGENT_VERSIONS_BEFORE_RERUN);
        if (earlier != null && earlier.getResult() != null) {
            versions.addAll(earlier.getResult());
        }
        IData<Map<String, Integer>> move = step.getLatestData(MemoryKeys.AGENT_VERSION_CHANGE);
        if (move != null && move.getResult() != null && move.getResult().get("from") != null) {
            versions.add(move.getResult().get("from"));
        }
        IData<Integer> last = step.getLatestData(MemoryKeys.AGENT_VERSION);
        versions.add(last == null || last.getResult() == null ? MemoryKeys.UNKNOWN_AGENT_VERSION : last.getResult());
        versions.remove(agentVersion);
        return new ArrayList<>(versions);
    }

    /**
     * Drops the {@code step}-scoped properties at the end of a turn — every end,
     * not just a clean one.
     * <p>
     * This used to run only from {@link #postConversationLifecycleTasks()}, which a
     * turn that fails (ERROR), is cancelled or is abandoned never reaches. The
     * snapshot of that turn is still persisted, step properties included, so a
     * value documented as "cleared at the end of the turn" survived into the next
     * turn's {@code {properties.x}} and behaviour-rule matching after any error.
     * <p>
     * A HITL pause is the one exit that keeps them: the step is not over, and the
     * resume continues the same pipeline, whose later tasks may read what an
     * earlier task set.
     */
    private void clearStepScopedPropertiesUnlessPaused(boolean paused) {
        if (!paused && !keepStepPropertiesForRerun()) {
            removeOldInvalidProperties();
        }
    }

    /**
     * A turn that stopped at a recorded task keeps its step-scoped properties: a
     * rerun restarts at that task, and a request template of the task may read what
     * an earlier property setter of the same turn set, which the rerun does not run
     * again. A new turn drops them before it starts ({@link #runStep}), so they
     * never reach another turn.
     */
    private boolean keepStepPropertiesForRerun() {
        var step = conversationMemory.getCurrentStep();
        // Not asked of the state: on the say path it turns ERROR only after this runs.
        return step != null && step.getData(MemoryKeys.RERUN_FAILED_TASKS.key()) != null;
    }

    private void startNextStep() {
        clearStaleToolPauseState();
        discardedExecutions = TurnExecutions.executionIdsOf(conversationMemory.getRedoCache());
        ((ConversationMemory) conversationMemory).startNextStep();
    }

    /**
     * Stale-batch hygiene (Step 6): at the start of each fresh turn, defensively
     * clear any leftover tool-pause state that is not backed by an active
     * AWAITING_HUMAN pause. Guards against a crash that persisted a pending batch
     * without the pause committing, and against future code paths that error after
     * the gate trips. WARN only when a stale batch is actually dropped.
     */
    private void clearStaleToolPauseState() {
        if (getConversationState() == ConversationState.AWAITING_HUMAN) {
            return; // a legitimate pause owns this state
        }
        if (conversationMemory.getHitlPendingToolCalls() != null || conversationMemory.getHitlPauseType() != null) {
            LOGGER.warnf("Clearing stale HITL tool-pause state at turn start for conversation %s (not AWAITING_HUMAN)",
                    sanitize(conversationMemory.getConversationId()));
            conversationMemory.setHitlPendingToolCalls(null);
            conversationMemory.setHitlPauseType(null);
            conversationMemory.setHitlResumeDecision(null);
        }
    }

    private List<IData<?>> prepareLifecycleData(String message, Map<String, Context> contexts, List<String> taskTypeResultsToBeRemoved) {

        List<IData<Context>> contextData = createContextData(contexts);
        List<IData<?>> lifecycleData = new LinkedList<>(contextData);

        storeContextLanguageInLongTermMemory(contexts, conversationMemory);

        IWritableConversationStep currentStep = conversationMemory.getCurrentStep();
        addContextToConversationOutput(currentStep, contextData);
        removedTaskTypeResultsFromPreviousRuns(currentStep, taskTypeResultsToBeRemoved);

        // Extract attachments from context (attachment_0, attachment_1, etc.),
        // resolve stored-blob metadata (owner/grant authorized) and enforce the
        // per-turn cap. Failures surface as attachments:errors — never silent.
        var parsedAttachments = AttachmentContextExtractor.extractAttachments(contexts);
        if (!parsedAttachments.isEmpty()) {
            var extraction = AttachmentContextExtractor.resolveAndGuard(
                    parsedAttachments, propertiesHandler.getAttachmentStore(),
                    conversationMemory.getConversationId(), propertiesHandler.getMaxAttachmentsPerTurn(),
                    propertiesHandler.getAttachmentPartResolver(conversationMemory));

            // Supplied attachments replace a rerun's earlier ones, even when every one is
            // refused: a refused replacement must not leave the previous run's file, or its
            // notes, readable by this run's tasks. Overwritten by exact key, since
            // removeData is a prefix match and would also drop attachments:shared etc.
            boolean replacesEarlier = currentStep.getData(MemoryKeys.ATTACHMENTS.key()) != null
                    || currentStep.getData(MemoryKeys.ATTACHMENT_ERRORS.key()) != null;
            if (!extraction.errors().isEmpty() || replacesEarlier) {
                extraction.errors().forEach(err -> LOGGER.warnv("Attachment issue in conversation {0}: {1}",
                        conversationMemory.getConversationId(), sanitize(err)));
                var errorData = new Data<>(MemoryKeys.ATTACHMENT_ERRORS.key(), extraction.errors());
                errorData.setPublic(false);
                currentStep.storeData(errorData);
            }
            if (!extraction.attachments().isEmpty() || replacesEarlier) {
                var data = new Data<>(MemoryKeys.ATTACHMENTS.key(), extraction.attachments());
                data.setPublic(true);
                currentStep.storeData(data);
            }
            // The text extracted from the earlier run's files goes with them: the history
            // and the conversation log read it from this step, so a replacement whose files
            // are refused (or yield no text) would otherwise still hand it to the model.
            if (currentStep.getData(MemoryKeys.ATTACHMENT_EXTRACTS.key()) != null) {
                var extracts = new Data<List<String>>(MemoryKeys.ATTACHMENT_EXTRACTS.key(), List.of());
                extracts.setPublic(false);
                currentStep.storeData(extracts);
            }
        }

        boolean isSecretInput = isSecretInputFlagged(contexts);
        secretClientInput = isSecretInput && !isNullOrEmpty(message) && !message.isBlank() ? message : null;
        storeUserInputInMemory(message, lifecycleData, isSecretInput);
        return lifecycleData;
    }

    private void removedTaskTypeResultsFromPreviousRuns(IWritableConversationStep currentStep, List<String> taskTypeResultsToBeRemoved) {

        if (!isNullOrEmpty(taskTypeResultsToBeRemoved)) {
            taskTypeResultsToBeRemoved.forEach(type -> {
                currentStep.removeData(type);
                currentStep.resetConversationOutput(type);
            });
            if (taskTypeResultsToBeRemoved.contains(MemoryKeys.OUTPUT_PREFIX)) {
                // Positions in the list just dropped.
                currentStep.removeConversationOutput(MemoryKeys.HITL_NARRATION_OUTPUT_KEY);
            }
        }
    }

    private void addContextToConversationOutput(IWritableConversationStep currentStep, List<IData<Context>> contextData) {

        if (!contextData.isEmpty()) {
            // The output is returned to the client and may be streamed before the turn
            // ends, so a secret entry never enters it — unlike the step datum, which
            // must hold the live value until the pipeline has run.
            List<IData<Context>> visible = contextData.stream()
                    .map(datum -> isSecretContextKey(datum.getKey())
                            ? new Data<>(datum.getKey(), secretContextPlaceholder())
                            : datum)
                    .toList();
            var context = ConversationMemoryUtilities.prepareContext(visible);
            currentStep.addConversationOutputMap(KEY_CONTEXT, context);
        }
    }

    /**
     * Check if the client flagged this input as a secret via the context map. The
     * client sends: {@code { "secretInput": { "type": "string", "value": "true" }
     * }}
     */
    private static boolean isSecretInputFlagged(Map<String, Context> contexts) {
        if (contexts == null || !contexts.containsKey(KEY_SECRET_INPUT)) {
            return false;
        }
        Context secretCtx = contexts.get(KEY_SECRET_INPUT);
        return secretCtx != null && "true".equals(String.valueOf(secretCtx.getValue()));
    }

    private void storeUserInputInMemory(String message, List<IData<?>> lifecycleData, boolean isSecretInput) {
        IData<?> initialData;
        IWritableConversationStep currentStep = conversationMemory.getCurrentStep();
        if (!"".equals(message.trim())) {
            // The actual plaintext flows through lifecycle data so PropertySetterTask
            // can vault it. But the conversation output (persisted + returned to client)
            // is scrubbed when the client marks the input as secret.
            initialData = new Data<>(INPUT_INITIAL.key(), message);
            initialData.setPublic(true);
            lifecycleData.add(initialData);

            String displayValue = isSecretInput ? SECRET_INPUT_PLACEHOLDER : message;
            currentStep.addConversationOutputString(INPUT.key(), displayValue);
        }
    }

    private void executeConversationStep(List<IData<?>> lifecycleData, List<String> lifecycleTaskTypes)
            throws LifecycleException {
        boolean paused = false;
        // Audit entries are held until the whole turn has run: only then is it known
        // whether a later task vaulted the input as a secret (see TurnAuditBuffer).
        TurnAuditBuffer auditBuffer = TurnAuditBuffer.install(conversationMemory);
        try {
            executeWorkflows(lifecycleData, lifecycleTaskTypes);
            // The answer exists: a streaming client that leaves from now on must not
            // cancel (and so discard) a turn that is only being stored.
            var eventSink = conversationMemory.getEventSink();
            if (eventSink != null) {
                eventSink.onGenerationFinished();
            }
        } catch (ConversationStopException unused) {
            // STOP_CONVERSATION ends the conversation, but a reply it still owes waits
            // for its review first; the decision ends the conversation.
            try {
                pauseForReplyReviewIfAsked(true);
                endConversation();
            } catch (ConversationPauseException review) {
                pauseConversation(review);
                paused = true;
            }
        } catch (ConversationPauseException e) {
            if (conversationMemory.isCancelled()) {
                // A cancel that landed while the pausing task ran wins over the
                // pause — the caller was told CANCELLED; committing a pause here
                // would park the conversation AWAITING_HUMAN despite the cancel.
                endConversation();
            } else {
                pauseConversation(e);
                paused = true;
            }
        } finally {
            // First, so nothing below — the audit flush, the longTerm write, the
            // stored snapshot, the rendered output — sees a secret context value.
            scrubSecretContextValues();
            // Also before the audit flush: TurnAuditBuffer redacts the recorded user
            // input exactly when input:initial reads as the placeholder.
            Set<String> secretInputForms = scrubSecretClientInput();
            clearStepScopedPropertiesUnlessPaused(paused);
            if (auditBuffer != null) {
                auditBuffer.addSecretInputForms(secretInputForms);
                boolean handedOver = auditBuffer.flush(conversationMemory, searchableSecretContextValues(), exactSecretContextValues());
                // The ledger owns the prompt and the model response now; the stored step
                // keeps no second copy. A paused turn keeps them: it resumes from this step.
                if (handedOver && !paused) {
                    TurnAuditBuffer.releaseLedgerOwnedEvidence(conversationMemory);
                }
            }
            // BEFORE the persist decision below, and on every exit including the
            // exception path: note which longTerm properties this turn changed. If the
            // turn does not reach storePropertiesPermanently (pause / error / cancel)
            // the marker travels with the conversation document and the next completed
            // turn writes them. Without it the write is lost forever — the next turn's
            // baseline comes from the same document and therefore already contains the
            // un-persisted value.
            recordPendingLongTermWrites();
            // A pause has already kept what it needs (persistRevisionCandidate).
            conversationMemory.setHitlRevisionCandidate(null);
        }
        // A turn whose outcome is discarded must not commit its side effects.
        // ConversationService discards the snapshot of a cancelled or abandoned turn,
        // and the longTerm write only happens once the snapshot is stored (see
        // commitLongTermPropertiesAfterTheTurn) — this guard also keeps such a turn
        // from deferring one: the same "a failed turn must not persist partial state"
        // rule the ERROR path already follows.
        if (!paused && !isTurnDiscarded()) {
            try {
                postConversationLifecycleTasks();
            } catch (IResourceStore.ResourceStoreException e) {
                throw new LifecycleException(e.getLocalizedMessage(), e);
            }
        }
    }

    /**
     * True when this turn's result will be thrown away, so its side effects outside
     * the conversation snapshot must not be committed either.
     * <p>
     * Two independent abort signals reach a running turn, and only one of them is a
     * flag on the memory:
     * <ul>
     * <li>a cooperative <em>cancel</em> ({@code /cancel}, client disconnect) sets
     * {@code conversationMemory.setCancelled(true)}; the pipeline observes it and
     * the snapshot is discarded;</li>
     * <li>the runtime watchdog <em>abandons</em> a turn that exceeded
     * {@code agentTimeoutInSeconds} by interrupting the pipeline thread —
     * {@code BaseRuntime.AbandonableFuture#cancel} only sets its own
     * {@code abandoned} flag and interrupts, it never sets the memory's cancel flag
     * — and routes the late completion to {@code onFailure}, so the conversation
     * document is never stored.</li>
     * </ul>
     * Only the first was checked here, so an interrupt that landed during the last
     * task of the last workflow (a short in-memory task such as output or
     * templating; interruptibly-blocking tasks throw instead) left the pipeline
     * returning normally and this turn's changed longTerm properties upserted into
     * {@code usermemories} for a turn whose conversation document was then thrown
     * away. Narrow race, pre-existing; the interrupt flag is only read here, never
     * cleared, so the runtime still sees it.
     */
    private boolean isTurnDiscarded() {
        return conversationMemory.isCancelled() || Thread.currentThread().isInterrupted();
    }

    private void checkActionsForConversationEnd() {
        if (EmailReplyReview.pending(conversationMemory)) {
            // A reply waits for review (pauseForReplyReviewIfAsked): ending now would
            // leave a pause no one can decide and drop the reply. The decision's resume
            // runs this check again and ends the conversation then.
            return;
        }
        IData<List<String>> actionData = conversationMemory.getCurrentStep().getLatestData(ACTIONS);
        if (actionData != null) {
            List<String> result = actionData.getResult();
            if (result != null && result.contains(CONVERSATION_END)) {
                endConversation();
            }
        }
    }

    /**
     * Drops the {@code step}-scoped properties at the end of a turn.
     * <p>
     * Removes in place rather than {@code clear()} + {@code putAll(surviving)}: the
     * re-put mirrored every surviving property into the step data and conversation
     * output AGAIN, once per turn, which is the quadratic term in a long
     * conversation's document growth. In-place removal is only safe because
     * {@code ConversationProperties#toMap()} is derived from the map instead of
     * being maintained as a parallel structure.
     */
    private void removeOldInvalidProperties() {
        IConversationProperties conversationProperties = conversationMemory.getConversationProperties();
        IWritableConversationStep currentStep = conversationMemory.getCurrentStep();
        conversationProperties.entrySet().removeIf(entry -> {
            Property property = entry.getValue();
            if (property == null) {
                return true;
            }
            if (property.getScope() != Scope.step) {
                return false;
            }
            dropMirroredProperty(currentStep, entry.getKey(), property.getName());
            return true;
        });
    }

    /**
     * Drops a step-scoped property's mirrored conversation-output entry.
     * <p>
     * {@code ConversationProperties} mirrors step-scoped properties into the
     * current step's conversation output so {@code {memory.current.properties.X}}
     * resolves DURING the turn that set them. Removing the mirror here — before the
     * step is persisted — keeps them out of the conversation document and out of
     * the next turn's {@code {memory.last.properties.X}}, which is what "cleared at
     * the end of the turn" has to mean for the projection as well as for the live
     * map.
     */
    private static void dropMirroredProperty(IWritableConversationStep currentStep, String key, String propertyName) {
        if (currentStep == null || currentStep.getConversationOutput() == null) {
            return;
        }
        Object mirrored = currentStep.getConversationOutput().get(KEY_PROPERTIES);
        if (mirrored instanceof Map<?, ?> mirroredProperties) {
            // The mirror is keyed on the property NAME; the map key is removed as
            // well because the two can differ.
            if (propertyName != null) {
                mirroredProperties.remove(propertyName);
            }
            if (key != null) {
                mirroredProperties.remove(key);
            }
        }
    }

    /**
     * Persists the longTerm properties that actually CHANGED during this turn to
     * the {@code usermemories} collection.
     * <p>
     * Visibility is applied at the persistence boundary:
     * <ul>
     * <li>If the property has explicit visibility → use it</li>
     * <li>If the property has no visibility (null) → the agent's
     * {@code userMemoryConfig.defaultVisibility}, else {@code global} (matches
     * legacy flat properties behavior)</li>
     * <li>A {@code group} property in a conversation that belongs to no group is
     * stored as {@code self} (see
     * {@link ConversationGroups#persistedVisibility})</li>
     * </ul>
     * <p>
     * <strong>Why the diff matters:</strong> every entry recalled at conversation
     * init is tagged {@code longTerm}, so upserting all of them each turn refreshed
     * {@code updatedAt} on memories nobody touched. That degenerated
     * {@code recallOrder: "most_recent"} into "everything is recent" and made
     * {@code deleteOlderThan} retention unable to ever expire anything for an
     * active user. Only differing values are written now.
     * <p>
     * A property set during a turn that FAILS before the post-conversation tasks
     * run is not persisted by THAT turn — the same deliberate choice the resume
     * path already makes (it skips this method on ERROR so a failed turn cannot
     * upsert partial state). The write is not lost though: the failed turn records
     * the key in {@link IConversationMemory#getPendingLongTermWrites()}, which
     * travels with the conversation document, and the next turn that completes
     * cleanly writes it even though the value now equals its baseline.
     */
    private void storePropertiesPermanently(Set<String> owed) throws IResourceStore.ResourceStoreException {
        storePropertiesPermanently(owed, null);
    }

    /**
     * @param only
     *            the keys to write, all of them owed by an earlier turn, outside
     *            the commit of a turn; {@code null} for a turn's own write, which
     *            considers every property
     */
    private void storePropertiesPermanently(Set<String> owed, Set<String> only) throws IResourceStore.ResourceStoreException {
        IUserMemoryStore store = propertiesHandler.getUserMemoryStore();
        if (store == null)
            return;

        String userId = conversationMemory.getUserId();
        String agentId = conversationMemory.getAgentId();
        String conversationId = conversationMemory.getConversationId();
        // Every value this conversation writes carries its taint, so a conversation no
        // mail started is not shown it (UserMemoryEntry#origin).
        String origin = TurnOrigin.ofConversation(conversationMemory.getOrigin(), userId);

        AgentConfiguration.UserMemoryConfig config = conversationMemory.getUserMemoryConfig();

        // Writes owed by an earlier turn that never reached this method. They are
        // indistinguishable from "unchanged" by value, so they are driven by the
        // marker instead. Entries are removed one by one as the store accepts them,
        // and whatever is left is written back — a store failure halfway through the
        // loop therefore retries only the keys that were not written.
        Set<String> pending = new LinkedHashSet<>(owed);
        // The groups this conversation belongs to — a group-visible property must
        // carry them, or no reader (the writer included) can ever match it.
        List<String> groupIds = ConversationGroups.resolveGroupIds(conversationMemory, propertiesHandler.getGroupMembershipCheck());
        // Whether somebody other than the user reads what this turn produced, as the
        // turn recorded it when it started. What an earlier turn owes was not produced
        // in such a turn (recordPendingLongTermWrites).
        boolean sharedDiscussion = only == null && Boolean.TRUE.equals(DiscussionAudience.markedShared(conversationMemory));
        Set<String> stillOwed = new HashSet<>();
        Set<String> written = new LinkedHashSet<>();
        Map<String, Long> owedSince = new LinkedHashMap<>(conversationMemory.getPendingLongTermWritesSince());
        // Read once, and only when a make-up write needs it (rare): see
        // isNewerElsewhere.
        List<UserMemoryEntry> stored = null;
        try {
            for (Map.Entry<String, Property> propertyEntry : conversationMemory.getConversationProperties().entrySet()) {
                Property property = propertyEntry.getValue();
                if (property == null || property.getScope() != Scope.longTerm || (only != null && !only.contains(propertyEntry.getKey()))) {
                    continue;
                }
                if (UserMemoryWriteRules.isDocumentCardKey(propertyEntry.getKey())) {
                    // A document library's memory card is the library's: a property setter
                    // naming such a key must not create or overwrite one.
                    if (!property.equals(longTermBaseline.get(propertyEntry.getKey()))) {
                        LOGGER.warnf("Not persisting longTerm property '%s' of conversation %s: keys starting with '%s' belong to the "
                                + "document library", sanitize(propertyEntry.getKey()), sanitize(conversationId),
                                UserMemoryWriteRules.DOCUMENT_CARD_KEY_PREFIX);
                    }
                    pending.remove(propertyEntry.getKey());
                    continue;
                }
                if (IUserMemoryStore.isRefusedWriteKey(propertyEntry.getKey())) {
                    // GDPR bookkeeping (the Art. 18 flag is loaded like any global entry)
                    // and the engine's own conversation:* properties are never written
                    // back from a turn: the store refuses them, and a property setter
                    // naming such a key would otherwise fail every turn of the agent
                    // instead of just this one write.
                    if (!property.equals(longTermBaseline.get(propertyEntry.getKey()))) {
                        LOGGER.warnf("Not persisting longTerm property '%s' of conversation %s: keys starting with '%s' or '%s' are "
                                + "reserved for GDPR bookkeeping and the engine", sanitize(propertyEntry.getKey()), sanitize(conversationId),
                                IUserMemoryStore.RESERVED_KEY_PREFIX, IUserMemoryStore.ENGINE_KEY_PREFIX);
                    }
                    pending.remove(propertyEntry.getKey());
                    continue;
                }
                boolean writeOwed = pending.contains(propertyEntry.getKey());
                if (!writeOwed && property.equals(longTermBaseline.get(propertyEntry.getKey()))) {
                    // Unchanged since the turn started AND nothing owed — already
                    // persisted, skip the write.
                    continue;
                }
                // Apply visibility at persistence boundary only
                Visibility vis = ConversationGroups.persistedVisibility(property, config, groupIds);
                boolean makeUp = writeOwed && isMakeUp(owed, propertyEntry.getKey(), property);
                if (sharedDiscussion && vis != Visibility.group && makeUp) {
                    // Owed by a turn only the user read, and storeOwedBeforeSharing could not
                    // write it: the conversation keeps the property, so it stays owed.
                    stillOwed.add(propertyEntry.getKey());
                    continue;
                }
                if (sharedDiscussion && vis != Visibility.group) {
                    // What was said in a discussion other people take part in is not
                    // written into its starter's own memories: a later private chat would
                    // read somebody else's words as the user's. Shared with the group, it
                    // is stored.
                    LOGGER.debugf("[MEMORY] Not persisting longTerm property '%s' of conversation %s: it answers into a discussion "
                            + "other people read, and the property is not shared with the group", sanitize(propertyEntry.getKey()),
                            sanitize(conversationId));
                    propertiesHandler.countLongTermWrite("skipped_shared_discussion");
                    pending.remove(propertyEntry.getKey());
                    continue;
                }
                if (makeUp) {
                    // A make-up write: owed by an earlier turn (its write failed, or the node
                    // stopped before it), not changed in this one. The value may have been
                    // written since by another conversation of this user — then that newer
                    // value stands (F4). A key this turn changed keeps last-writer-wins.
                    if (stored == null) {
                        stored = store.getAllEntries(userId);
                    }
                    if (isNewerElsewhere(stored, propertyEntry.getKey(), property, vis, groupIds, agentId,
                            owedSince.get(propertyEntry.getKey()))) {
                        LOGGER.infof("[MEMORY] Not making up the owed write of '%s' in conversation %s: the stored value is newer or "
                                + "already the same", sanitize(propertyEntry.getKey()), sanitize(conversationId));
                        propertiesHandler.countLongTermWrite("skipped_newer");
                        pending.remove(propertyEntry.getKey());
                        continue;
                    }
                }
                if (vis == Visibility.self && property.getVisibility() == Visibility.group) {
                    LOGGER.debugf("[MEMORY] longTerm property '%s' has group visibility but conversation '%s' belongs to no group — "
                            + "storing it as self.", sanitize(propertyEntry.getKey()), sanitize(conversationId));
                }
                // Written also by an agent that requires peer verification over a global
                // value another agent last wrote, which it was not shown: the property may
                // be a fact the user just gave it, and the write makes it the value's
                // writer, so the agent is shown the value again.
                UserMemoryEntry entry = UserMemoryEntry.fromProperty(property, userId, agentId, conversationId, vis, groupIds).withOrigin(origin);
                if (makeUp) {
                    // Only if the slot still holds what was read (null: it was empty): a value
                    // another conversation wrote between the read and this write is newer
                    // than the owed one, so it stands — a plain upsert here overwrote it. An
                    // entry deleted in between (by the user, retention) stays deleted. An
                    // empty slot says nothing about an erasure of the user, so the writer
                    // asks for one before and after it fills it. The slot is looked up by the
                    // entry's own key, the one the store checks.
                    OwedMemoryWriter.Outcome outcome = writeOwed(store, entry, slotEntry(stored, entry.key(), vis, agentId),
                            owedSince.get(propertyEntry.getKey()));
                    if (outcome != OwedMemoryWriter.Outcome.WRITTEN) {
                        boolean erased = outcome == OwedMemoryWriter.Outcome.ERASED;
                        LOGGER.infof("[MEMORY] Not making up the owed write of '%s' in conversation %s: %s", sanitize(propertyEntry.getKey()),
                                sanitize(conversationId),
                                erased
                                        ? "its user's data was erased since"
                                        : "the stored entry changed or was removed after it was read");
                        propertiesHandler.countLongTermWrite(erased ? "skipped_erased" : "skipped_newer");
                        pending.remove(propertyEntry.getKey());
                        continue;
                    }
                } else {
                    store.upsert(entry);
                }
                pending.remove(propertyEntry.getKey());
                written.add(propertyEntry.getKey());
            }
            // Every live longTerm property has been considered, so a leftover marker
            // refers to a property that no longer exists — there is nothing to write.
            if (only == null) {
                pending.retainAll(stillOwed);
            }
        } finally {
            conversationMemory.setPendingLongTermWrites(pending);
            owedSince.keySet().retainAll(pending);
            conversationMemory.setPendingLongTermWritesSince(owedSince);
            liftContestedMarkers(written);
        }

        // The turn's writes are now the new baseline — a resume that persists twice
        // within the same Conversation must not rewrite them a second time.
        if (only == null) {
            captureLongTermBaseline();
        }
    }

    private OwedMemoryWriter.Outcome writeOwed(IUserMemoryStore store, UserMemoryEntry entry, UserMemoryEntry expected, Long changedAt)
            throws IResourceStore.ResourceStoreException {
        OwedMemoryWriter writer = propertiesHandler.getOwedMemoryWriter();
        if (writer != null) {
            return writer.write(entry, expected, changedAt != null ? Instant.ofEpochMilli(changedAt) : null);
        }
        return store.upsertIfUnchanged(entry, expected) ? OwedMemoryWriter.Outcome.WRITTEN : OwedMemoryWriter.Outcome.SLOT_CHANGED;
    }

    @Override
    public boolean storeOwedMemories() throws IResourceStore.ResourceStoreException {
        Set<String> owed = new LinkedHashSet<>(conversationMemory.getPendingLongTermWrites());
        if (owed.isEmpty() || propertiesHandler.getUserMemoryStore() == null) {
            return false;
        }
        storePropertiesPermanently(owed, owed);
        return true;
    }

    /**
     * Writes the user's own memories an earlier turn still owes, before a turn
     * other people read begins: that turn neither sees nor writes them, and what it
     * sets under the same key is not the user's. The rules of every make-up write
     * apply.
     *
     * @return the keys that could not be written; the store's failure is logged
     */
    private Set<String> storeOwedBeforeSharing(List<String> groupIds) {
        if (propertiesHandler.getUserMemoryStore() == null || conversationMemory.isLeaseLost()) {
            return Set.of();
        }
        Set<String> owed = new LinkedHashSet<>(conversationMemory.getPendingLongTermWrites());
        Set<String> personal = new LinkedHashSet<>(owed);
        personal.removeIf(key -> !isPersonalMemory(conversationMemory.getConversationProperties().get(key), groupIds));
        if (personal.isEmpty()) {
            return Set.of();
        }
        try {
            storePropertiesPermanently(owed, personal);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.warnf(e, "Could not write the long-term memories conversation %s owes its user before other people read it",
                    sanitize(conversationMemory.getConversationId()));
        }
        personal.retainAll(conversationMemory.getPendingLongTermWrites());
        return personal;
    }

    /**
     * Whether {@code property} is a memory of the user's own: the visibility it is
     * stored with counts, not the one written on it. One without a visibility of
     * its own takes the agent's defaultVisibility, and is the group's when that
     * says so.
     */
    private boolean isPersonalMemory(Property property, List<String> groupIds) {
        return property != null && property.getScope() == Scope.longTerm
                && ConversationGroups.persistedVisibility(property, conversationMemory.getUserMemoryConfig(), groupIds) != Visibility.group;
    }

    /**
     * Whether an owed make-up write of {@code key} must not be made: the user
     * memory store already holds this value, or a value updated after this
     * conversation changed the key ({@code changedAt}; a marker without a time
     * counts as old). Only the entry the write would replace is compared — the
     * global one for a global write, this agent's own otherwise. "Already holds
     * this value" means the same value with the same visibility (and, for a
     * {@code group} write, the same groups): a row with the right value that the
     * owed write would move from {@code self} to {@code group} is not yet written,
     * since its intended readers still cannot see it, and neither is a matching row
     * that is not {@code ACCEPTED}, since the write would accept it.
     */
    static boolean isNewerElsewhere(List<UserMemoryEntry> stored, String key, Property property, Visibility visibility,
                                    List<String> groupIds, String agentId, Long changedAt) {
        if (stored == null) {
            return false;
        }
        long since = changedAt != null ? changedAt : 0L;
        UserMemoryEntry entry = slotEntry(stored, key, visibility, agentId);
        if (entry != null) {
            // Scalars are compared as text (the stores decode numbers to whatever type
            // they like); lists and maps as decoded values, since ["a, b"] and
            // ["a", "b"] print alike.
            Object owedValue = PropertyValues.valueOf(property);
            boolean container = owedValue instanceof Collection<?> || owedValue instanceof Map<?, ?>
                    || entry.value() instanceof Collection<?> || entry.value() instanceof Map<?, ?>;
            boolean sameValue = container
                    ? Objects.equals(entry.value(), owedValue)
                    : String.valueOf(entry.value()).equals(String.valueOf(owedValue));
            // The write would also leave the row ACCEPTED: a matching row that is still
            // CONTESTED (or SUPERSEDED) is not yet what the write would store, so it is
            // only skipped for being newer, like any other row.
            if (sameValue && sameDestination(entry, visibility, groupIds) && entry.assessment() == UserMemoryEntry.Assessment.ACCEPTED) {
                return true;
            }
            return entry.updatedAt() != null && entry.updatedAt().toEpochMilli() > since;
        }
        return false;
    }

    /**
     * The entry among {@code stored} that a write of {@code key} with
     * {@code visibility} by {@code agentId} replaces — the shared global one for a
     * global write, the agent's own non-global one otherwise (the stores' upsert
     * identity) — or {@code null} if there is none.
     */
    static UserMemoryEntry slotEntry(List<UserMemoryEntry> stored, String key, Visibility visibility, String agentId) {
        if (stored == null) {
            return null;
        }
        for (UserMemoryEntry entry : stored) {
            if (entry == null || !key.equals(entry.key())) {
                continue;
            }
            boolean sameSlot = visibility == Visibility.global
                    ? entry.visibility() == Visibility.global
                    : entry.visibility() != Visibility.global && Objects.equals(agentId, entry.sourceAgentId());
            if (sameSlot) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Whether {@code entry} already sits where an owed write of {@code visibility}
     * would put it: the same visibility and, for {@code group}, the same groups in
     * any order.
     */
    private static boolean sameDestination(UserMemoryEntry entry, Visibility visibility, List<String> groupIds) {
        if (entry.visibility() != visibility) {
            return false;
        }
        if (visibility != Visibility.group) {
            return true;
        }
        Set<String> owedGroups = groupIds != null ? new HashSet<>(groupIds) : Set.of();
        Set<String> storedGroups = entry.groupIds() != null ? new HashSet<>(entry.groupIds()) : Set.of();
        return owedGroups.equals(storedGroups);
    }

    /**
     * A key written back to the store is a new statement of the fact, which the
     * store records as {@code ACCEPTED} — so it is no longer contested in this
     * conversation either. The {@code rememberFact} tool lifts its own writes the
     * same way, as it makes them.
     */
    private void liftContestedMarkers(Set<String> writtenKeys) {
        ContestedMemoryMarker.lift(conversationMemory.getConversationProperties(), writtenKeys);
    }

    /**
     * Marks every longTerm property that differs from this turn's baseline as a
     * write the user-memory store is still owed, unioned with whatever was already
     * owed. Called on EVERY exit of a turn (see
     * {@link #executeConversationStep}/{@link #resume}) — on the clean path
     * {@link #commitLongTermPropertiesAfterTheTurn} hands the marker to the write
     * that runs once the turn is stored and clears it; on a pause/error/cancel it
     * survives on the conversation document and the next completed turn honours it.
     */
    private void recordPendingLongTermWrites() {
        if (conversationMemory == null) {
            return;
        }
        IConversationProperties properties = conversationMemory.getConversationProperties();
        if (properties == null) {
            return;
        }
        Set<String> pending = new LinkedHashSet<>(conversationMemory.getPendingLongTermWrites());
        Map<String, Long> since = new LinkedHashMap<>(conversationMemory.getPendingLongTermWritesSince());
        long now = System.currentTimeMillis();
        // What a turn other people read sets for its user alone is never written
        // (storePropertiesPermanently), so it is not owed either: a later turn could
        // not tell it from what the user said in private.
        boolean shared = Boolean.TRUE.equals(DiscussionAudience.markedShared(conversationMemory));
        List<String> groupIds = shared
                ? ConversationGroups.resolveGroupIds(conversationMemory, propertiesHandler.getGroupMembershipCheck())
                : List.of();
        properties.forEach((key, property) -> {
            if (shared && isPersonalMemory(property, groupIds)) {
                if (!isMakeUp(pending, key, property)) {
                    pending.remove(key);
                }
                return;
            }
            if (property != null && property.getScope() == Scope.longTerm && !property.equals(longTermBaseline.get(key))) {
                pending.add(key);
                // When this conversation changed it: a later make-up write yields to a
                // value another conversation wrote after this time (F4). A key this turn
                // merely carries over (the baseline is empty after a pause or an error)
                // keeps the time it was first owed. A key that becomes owed only because
                // the baseline is empty — this conversation never changed it, or changed
                // it in a turn whose write already landed — gets no time: it counts as
                // old, so any value the store holds for it stands and it is written only
                // when the store has none. Stamping "now" on it would let this
                // conversation's stale copy overwrite a value another conversation (or
                // an admin edit) stored while this one was paused.
                if (!property.equals(longTermAtTurnStart.get(key))) {
                    since.put(key, now);
                }
            }
        });
        since.keySet().retainAll(pending);
        conversationMemory.setPendingLongTermWrites(pending);
        conversationMemory.setPendingLongTermWritesSince(since);
    }

    /**
     * Extracts groupId(s) from the conversation context map.
     * GroupConversationService puts "groupId" in the context when creating member
     * conversations.
     */
    private static List<String> extractGroupIds(Map<String, Context> context) {
        if (context == null)
            return List.of();
        Context groupCtx = context.get("groupId");
        if (groupCtx != null && groupCtx.getValue() != null) {
            return List.of(String.valueOf(groupCtx.getValue()));
        }
        return List.of();
    }

    private static Property entryToProperty(UserMemoryEntry entry) {
        Object value = entry.value();
        // A stored number comes back as whatever the backend decodes it to — a Double
        // or a Long from MongoDB, any Number from PostgreSQL's JSON — and used to
        // fall through to toString() here, so a longTerm price became a string.
        Property prop = PropertyValues.toProperty(entry.key(), value, Scope.longTerm);
        if (prop == null) {
            prop = new Property(entry.key(), value != null ? value.toString() : null, Scope.longTerm);
        }
        prop.setVisibility(entry.visibility());
        return prop;
    }

    /** Spend and usage records the secret-context scrub leaves alone. */
    private static final Set<String> ACCOUNTING_KEYS = Set.of(MemoryKeys.AUDIT_COST, MemoryKeys.AUDIT_METERED_COST,
            MemoryKeys.AUDIT_PENDING_COST, MemoryKeys.AUDIT_DISCARDED_COST, MemoryKeys.AUDIT_DELEGATED_COST, MemoryKeys.AUDIT_DELEGATION_CHARGES,
            MemoryKeys.AUDIT_DISCARDED_DELEGATION_SPEND, MemoryKeys.AUDIT_TOKEN_USAGE);

    private boolean isSecretContextKey(String dataKey) {
        return dataKey.startsWith(KEY_CONTEXT + ":") && secretContextKeys.contains(dataKey.substring(KEY_CONTEXT.length() + 1));
    }

    private static Context secretContextPlaceholder() {
        var placeholder = new Context(Context.ContextType.string, MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
        placeholder.setSecret(true);
        return placeholder;
    }

    /**
     * The short secret values replaced only where a value equals them whole — see
     * {@link #MIN_EXACT_SCRUBBED_SECRET_CONTEXT_LENGTH}.
     */
    private List<String> exactSecretContextValues() {
        return secretContextStrings.stream()
                .filter(value -> value.length() >= MIN_EXACT_SCRUBBED_SECRET_CONTEXT_LENGTH && value.length() < MIN_SCRUBBED_SECRET_CONTEXT_LENGTH)
                .filter(value -> !"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value))
                .toList();
    }

    /** The secret values worth searching for, longest first. */
    private List<String> searchableSecretContextValues() {
        return secretContextValues.stream()
                .filter(value -> value.length() >= MIN_SCRUBBED_SECRET_CONTEXT_LENGTH)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    /**
     * Removes this turn's secret context values from everything that outlives the
     * turn: the context entries themselves (replaced wholesale), the conversation
     * properties (a property instruction may have stored the value;
     * {@code longTerm} ones would otherwise be written to the user memory store),
     * and every other datum of the step and its conversation output (a template may
     * have copied the value there).
     * <p>
     * Runs when the pipeline stops for any reason — completed, stopped, paused or
     * failed. A tool-call pause persists its pending batch (the model's arguments,
     * the transcript, the request previews), so that is scrubbed too. Tasks that
     * run after a HITL resume therefore see the placeholder — including a resumed
     * tool call whose arguments carried the value: a secret context value lives for
     * the request that carried it, not longer.
     * <p>
     * Objects the plain walk cannot enter (output items, records) are scrubbed
     * through their JSON form and replaced by the scrubbed tree, which is stored
     * and returned exactly as the object would have been — see
     * {@link SecretValueScrubber#scrubDeep}.
     */
    private void scrubSecretContextValues() {
        if (secretContextKeys.isEmpty()) {
            return;
        }
        var step = conversationMemory.getCurrentStep();
        if (step == null) {
            return;
        }
        List<String> needles = searchableSecretContextValues();
        List<String> exact = exactSecretContextValues();
        boolean anythingToFind = !needles.isEmpty() || !exact.isEmpty();

        // Properties first: their step mirrors hold the same Property objects, which
        // must be clean before those mirrors are checked below.
        IConversationProperties properties = conversationMemory.getConversationProperties();
        if (properties != null && anythingToFind) {
            properties.values().stream().filter(Objects::nonNull).forEach(property -> scrubProperty(property, needles, exact));
        }

        PendingToolCallBatch pendingToolCalls = conversationMemory.getHitlPendingToolCalls();
        if (pendingToolCalls != null && anythingToFind) {
            PendingToolCallBatch cleaned = needles.isEmpty()
                    ? null
                    : SecretValueScrubber.scrubTyped(pendingToolCalls, PendingToolCallBatch.class, needles, MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
            PendingToolCallBatch current = cleaned != null ? cleaned : pendingToolCalls;
            PendingToolCallBatch exactCleaned = exact.isEmpty()
                    ? null
                    : SecretValueScrubber.scrubTypedExact(current, PendingToolCallBatch.class, exact, MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
            if (exactCleaned != null) {
                cleaned = exactCleaned;
            }
            if (cleaned != null) {
                conversationMemory.setHitlPendingToolCalls(cleaned);
            }
        }

        for (IData<?> datum : step.getAllElements()) {
            @SuppressWarnings("unchecked")
            var writable = (IData<Object>) datum;
            if (isSecretContextKey(datum.getKey())) {
                writable.setResult(secretContextPlaceholder());
                writable.setPossibleResults(null);
                continue;
            }
            if (ACCOUNTING_KEYS.contains(datum.getKey())) {
                // Numbers EDDI computed, never text a caller supplied — and the secret
                // values are the caller's: a secret "0.0042" equal to the turn's cost
                // turned audit:cost into a placeholder string, which metering and the
                // budget checks then read as no spend at all.
                continue;
            }
            Object cleaned = scrubSecretsFrom(datum.getResult(), needles, exact);
            if (cleaned != null) {
                writable.setResult(cleaned);
            }
            if (scrubSecretsFrom(writable.getPossibleResults(), needles, exact) instanceof List<?> cleanedPossible) {
                writable.setPossibleResults(castList(cleanedPossible));
            }
        }

        var conversationOutput = step.getConversationOutput();
        if (conversationOutput != null) {
            for (var entry : conversationOutput.entrySet()) {
                Object cleaned = scrubSecretsFrom(entry.getValue(), needles, exact);
                if (cleaned != null) {
                    entry.setValue(cleaned);
                }
            }
        }
    }

    /**
     * Removes the plaintext of a turn the client flagged {@code secretInput} from
     * everything that outlives the turn, on every exit (completed, stopped, paused,
     * failed).
     * <p>
     * {@code storeUserInputInMemory} writes the placeholder to the displayed
     * {@code input}, but the parser — the first task of practically every workflow
     * — overwrites that entry with the normalized plaintext, and
     * {@code input:initial} was never masked at all. Only a {@code scope:"secret"}
     * property scrubbed them, so for any other agent the secret stayed in the
     * stored step, the audit ledger, and every snapshot and streamed {@code done}
     * frame that carries the turn's output. The display {@code input} is therefore
     * re-asserted here, and its contract is "the masked display copy": a client may
     * rely on it reading {@link MemoryKeys#SECRET_INPUT_PLACEHOLDER} for a secret
     * turn.
     * <p>
     * Replaced wholesale: {@code input:initial}, {@code input:normalized}, the
     * displayed {@code input}, and the parsed forms derived from the secret.
     * Searched for (raw and normalized, from
     * {@link SecretValueScrubber#MIN_SEARCHED_SECRET_INPUT_LENGTH} characters —
     * deliberately lower than the context-value floor, and deliberately not zero):
     * every other datum of the step and its conversation output — a template may
     * have echoed the input. Deliberately NOT touched: conversation properties and
     * their step mirrors. A property that captured the input
     * ({@code {memory.current.input}}) is the agent designer's explicit choice —
     * the wizard pattern hands it to a later turn — and {@code scope:"secret"} is
     * how a designer asks for it to be vaulted.
     * <p>
     * Forms shorter than the floor are searched for too, but only where they stand
     * as a whole token (no letter or digit directly before or after), and only in
     * values, never map keys ({@link SecretValueScrubber#scrubDeepTokens}): a PIN
     * copied into a reply is removed, while the same digits inside a longer number
     * or a field named like the secret are left alone.
     * <p>
     * A task that runs after a HITL resume of this turn sees the placeholder, as it
     * does for a secret context value.
     *
     * @return the plaintext forms found (raw and normalized), for the audit
     *         redaction; empty when the turn was not flagged secret
     */
    private Set<String> scrubSecretClientInput() {
        String raw = secretClientInput;
        if (raw == null) {
            return Set.of();
        }
        var step = conversationMemory.getCurrentStep();
        if (step == null) {
            return Set.of(raw);
        }
        Set<String> plaintexts = new LinkedHashSet<>();
        plaintexts.add(raw);
        plaintexts.add(raw.trim());
        for (IData<?> datum : step.getAllElements()) {
            if (MemoryKeys.INPUT_NORMALIZED.key().equals(datum.getKey()) && datum.getResult() instanceof String normalized) {
                plaintexts.add(normalized);
            }
        }
        // The client-input floor, not the context-value one: see
        // SecretValueScrubber#MIN_SEARCHED_SECRET_INPUT_LENGTH for why it is four.
        List<String> needles = plaintexts.stream()
                .filter(value -> value.length() >= SecretValueScrubber.MIN_SEARCHED_SECRET_INPUT_LENGTH)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        // Shorter forms: whole tokens only (see above).
        List<String> tokens = plaintexts.stream()
                .filter(value -> !value.isBlank() && value.length() < SecretValueScrubber.MIN_SEARCHED_SECRET_INPUT_LENGTH)
                .toList();
        boolean searched = !needles.isEmpty() || !tokens.isEmpty();

        // A tool-call pause persists its batch: the transcript the model saw
        // (built from the display input, which the parser had overwritten with
        // the normalized text), the gated call's arguments, and the redacted
        // arguments an approver is shown. A resume replays and executes from it,
        // so it is scrubbed like the step — the resumed turn sees the placeholder.
        PendingToolCallBatch pendingToolCalls = conversationMemory.getHitlPendingToolCalls();
        if (pendingToolCalls != null && searched) {
            PendingToolCallBatch cleaned = needles.isEmpty()
                    ? null
                    : SecretValueScrubber.scrubTyped(pendingToolCalls, PendingToolCallBatch.class, needles, SECRET_INPUT_PLACEHOLDER);
            PendingToolCallBatch current = cleaned != null ? cleaned : pendingToolCalls;
            PendingToolCallBatch tokenCleaned = tokens.isEmpty()
                    ? null
                    : SecretValueScrubber.scrubTypedTokens(current, PendingToolCallBatch.class, tokens, SECRET_INPUT_PLACEHOLDER);
            if (tokenCleaned != null) {
                cleaned = tokenCleaned;
            }
            if (cleaned != null) {
                conversationMemory.setHitlPendingToolCalls(cleaned);
            }
        }

        for (IData<?> datum : step.getAllElements()) {
            @SuppressWarnings("unchecked")
            var writable = (IData<Object>) datum;
            String key = datum.getKey();
            if (INPUT_INITIAL.key().equals(key) || MemoryKeys.INPUT_NORMALIZED.key().equals(key)) {
                writable.setResult(SECRET_INPUT_PLACEHOLDER);
                writable.setPossibleResults(null);
            } else if (MemoryKeys.EXPRESSIONS_PARSED.key().equals(key)) {
                writable.setResult("");
                writable.setPossibleResults(null);
            } else if (MemoryKeys.EXPRESSIONS_MATCHES.key().equals(key) || MemoryKeys.INTENTS.key().equals(key)
                    || MemoryKeys.PROPERTIES_EXTRACTED.key().equals(key)) {
                writable.setResult(List.of());
                writable.setPossibleResults(null);
            } else if (searched && !key.startsWith(KEY_PROPERTIES + ":") && !ACCOUNTING_KEYS.contains(key)) {
                // Accounting records are numbers the engine wrote, not client text: a
                // secret that happens to read "0.125" must not turn a recorded cost into
                // a placeholder every spend reader then skips.
                Object cleaned = scrubSecretInputFrom(datum.getResult(), needles, tokens);
                if (cleaned != null) {
                    writable.setResult(cleaned);
                }
                if (scrubSecretInputFrom(writable.getPossibleResults(), needles, tokens) instanceof List<?> cleanedPossible) {
                    writable.setPossibleResults(castList(cleanedPossible));
                }
            }
        }

        step.removeConversationOutput(KEY_EXPRESSIONS_OUTPUT);
        step.removeConversationOutput(MemoryKeys.INTENTS.key());
        var conversationOutput = step.getConversationOutput();
        if (conversationOutput != null && searched) {
            for (var entry : conversationOutput.entrySet()) {
                if (INPUT.key().equals(entry.getKey()) || KEY_PROPERTIES.equals(entry.getKey())) {
                    continue;
                }
                Object cleaned = scrubSecretInputFrom(entry.getValue(), needles, tokens);
                if (cleaned != null) {
                    entry.setValue(cleaned);
                }
            }
        }
        step.resetConversationOutput(INPUT.key());
        step.addConversationOutputString(INPUT.key(), SECRET_INPUT_PLACEHOLDER);
        return plaintexts;
    }

    /**
     * {@code value} with the secret-input forms removed — {@code needles} verbatim,
     * {@code tokens} as whole tokens in values only — or {@code null} when it
     * carries none of them.
     */
    private static Object scrubSecretInputFrom(Object value, List<String> needles, List<String> tokens) {
        Object cleaned = needles.isEmpty() ? null : SecretValueScrubber.scrubDeep(value, needles, SECRET_INPUT_PLACEHOLDER);
        Object current = cleaned != null ? cleaned : value;
        Object tokenCleaned = tokens.isEmpty() ? null : SecretValueScrubber.scrubDeepTokens(current, tokens, SECRET_INPUT_PLACEHOLDER);
        return tokenCleaned != null ? tokenCleaned : cleaned;
    }

    /**
     * {@code value} with the secrets replaced — {@code needles} wherever they
     * occur, {@code exact} only where a value is one of them — or {@code null} when
     * it carries none.
     */
    private static Object scrubSecretsFrom(Object value, List<String> needles, List<String> exact) {
        Object cleaned = needles.isEmpty() ? null : SecretValueScrubber.scrubDeep(value, needles, MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
        Object current = cleaned != null ? cleaned : value;
        Object exactCleaned = exact.isEmpty() ? null : SecretValueScrubber.scrubDeepExact(current, exact, MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
        return exactCleaned != null ? exactCleaned : cleaned;
    }

    private static void scrubProperty(Property property, List<String> needles, List<String> exact) {
        if (scrubSecretsFrom(property.getValueString(), needles, exact) instanceof String cleaned) {
            property.setValueString(cleaned);
        }
        if (scrubSecretsFrom(property.getValueObject(), needles, exact) instanceof Map<?, ?> cleaned) {
            property.setValueObject(castMap(cleaned));
        }
        if (scrubSecretsFrom(property.getValueList(), needles, exact) instanceof List<?> cleaned) {
            property.setValueList(castList(cleaned));
        }
        // A number property that IS the short secret (a PIN stored as valueInt).
        if (property.getValueInt() != null && exact.contains(String.valueOf(property.getValueInt()))) {
            property.setValueInt(null);
            property.setValueString(MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> castList(List<?> list) {
        return (List<Object>) list;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    /**
     * Marks {@code key} as a secret context entry of this turn: its stored copy is
     * replaced wholesale and every string form of its value is scrubbed when the
     * turn stops. Shared by the say path and a HITL resume that re-supplies the
     * value, so both redact through exactly the same lists.
     */
    private void registerSecretContext(String key, Context entry) {
        secretContextKeys.add(key);
        SecretValueScrubber.collectPlaintexts(entry.getValue(), secretContextValues);
        if (entry.getValue() instanceof String text) {
            secretContextStrings.add(text);
        }
    }

    /**
     * Puts the secret context a HITL resume re-supplied back in front of the
     * resumed tasks. The paused turn stored each such entry as
     * {@link MemoryKeys#SECRET_CONTEXT_PLACEHOLDER}; here the live value replaces
     * it in the step datum that templates, rules and httpcalls read, and the key is
     * registered so the turn's end scrubs it like a say turn's. The request layer
     * already refused entries that are not secret or were not secret when paused;
     * this re-checks and skips anything else rather than inject it.
     */
    private void injectResumeSecretContext(Map<String, Context> supplied) {
        if (supplied == null || supplied.isEmpty()) {
            return;
        }
        var step = conversationMemory.getCurrentStep();
        for (var entry : supplied.entrySet()) {
            Context live = entry.getValue();
            if (live == null || !Boolean.TRUE.equals(live.getSecret())) {
                continue;
            }
            IData<Context> stored = step.getData(KEY_CONTEXT + ":" + entry.getKey());
            if (stored == null || stored.getResult() == null || !Boolean.TRUE.equals(stored.getResult().getSecret())
                    || !MemoryKeys.SECRET_CONTEXT_PLACEHOLDER.equals(stored.getResult().getValue())) {
                continue;
            }
            stored.setResult(live);
            registerSecretContext(entry.getKey(), live);
        }
    }

    private List<IData<Context>> createContextData(Map<String, Context> context) {
        List<IData<Context>> contextData = new LinkedList<>();
        secretContextKeys.clear();
        secretContextValues.clear();
        secretContextStrings.clear();
        if (context != null) {
            for (String key : context.keySet()) {
                Context entry = context.get(key);
                if (entry != null && Boolean.TRUE.equals(entry.getSecret())) {
                    registerSecretContext(key, entry);
                }
                // Persisted copy is scrubbed of inline base64 payloads; the live payload
                // has already been captured into ATTACHMENTS memory for this turn.
                Context persistedCopy = AttachmentContextExtractor.scrubInlinePayload(key, context.get(key));
                // No possibleResults: the two-argument constructor repeats the value there
                // as a one-element list, which nothing reads for a context entry and which
                // stored every context value twice in the step (and a third time in the
                // turn's output, the copy clients read).
                contextData.add(new Data<>(KEY_CONTEXT + ":" + key, persistedCopy, List.of()));
            }
        }
        return contextData;
    }

    private void executeWorkflows(List<IData<?>> data, List<String> lifecycleTaskTypes)
            throws LifecycleException, ConversationStopException, ConversationPauseException {
        boolean first = true;
        boolean reachedFailedWorkflow = false;
        for (IExecutableWorkflow executableWorkflow : executableWorkflows) {
            var step = conversationMemory.getCurrentStep();
            step.setCurrentWorkflowId(executableWorkflow.getWorkflowId());
            // The first workflow gets the supplied data as given — a rerun's step still
            // holds the previous run's context, which a new value must replace. After
            // that, a datum an earlier workflow's task replaced stays replaced:
            // re-storing the original put back the plaintext input a scope:secret
            // instruction had just vaulted and scrubbed, and the step was persisted
            // with it.
            boolean keepReplacements = !first;
            data.stream().filter(Objects::nonNull).forEach(datum -> {
                IData<?> current = keepReplacements ? step.getData(datum.getKey()) : null;
                step.storeData(current != null ? current : datum);
            });
            if (first) {
                // The gate a mail turn carries is recorded on the conversation, so its
                // later turns without one (a self-continuation, a scheduled check-back)
                // are gated as it was (EmailApprovalGate#of).
                EmailApprovalGate.record(conversationMemory, data);
                recordSharedDiscussion();
                pauseBeforeRunIfEmailGateAsks(data, executableWorkflow.getWorkflowId());
            }
            first = false;
            ILifecycleManager lifecycleManager = executableWorkflow.getLifecycleManager();
            String workflowId = executableWorkflow.getWorkflowId();
            FailedTask failed = workflowId == null ? null : rerunFailedTasks.get(workflowId);
            if (failed != null) {
                lifecycleManager.rerunFromFailedTask(conversationMemory, failed.index(), failed.type(), lifecycleTaskTypes);
                reachedFailedWorkflow = true;
            } else if (reachedFailedWorkflow) {
                // The failure stopped the turn before this workflow started: it has run
                // nothing yet, so it runs in full, not from the output restart point.
                lifecycleManager.executeLifecycle(conversationMemory, new LinkedList<>());
            } else if (!rerunFailedTasks.isEmpty()) {
                // A workflow before the one that failed completed in the failed turn.
                continue;
            } else {
                lifecycleManager.executeLifecycle(conversationMemory, lifecycleTaskTypes);
            }
        }
        pauseForReplyReviewIfAsked();
    }

    /**
     * Records, once the turn's context is on its step, whether somebody other than
     * the conversation's user reads what this turn produces
     * ({@link DiscussionAudience#markShared}); nothing for a turn with no
     * discussion. Everything that decides what the turn is offered reads this mark,
     * so the discussion is read once per turn.
     * <p>
     * A member's conversation that became shared after it loaded its user's
     * memories (a person joined the discussion later) gives them up here: the
     * {@code longTerm} properties that are not shared with the group, and the
     * document library cards. Member conversations only: a conversation of the
     * user's own that a delegation continues keeps its properties for the turns the
     * user sends themselves.
     */
    private void recordSharedDiscussion() {
        String discussionId = DiscussionAudience.idOf(conversationMemory);
        if (discussionId == null) {
            return;
        }
        boolean shared = propertiesHandler.isSharedDiscussion(discussionId);
        DiscussionAudience.markShared(conversationMemory, shared);
        if (!shared) {
            return;
        }
        List<String> groupIds = ConversationGroups.resolveGroupIds(conversationMemory, propertiesHandler.getGroupMembershipCheck());
        Set<String> unwritten = storeOwedBeforeSharing(groupIds);
        if (!ConversationGroups.hasContext(conversationMemory, "context:groupConversationId")) {
            return;
        }
        if (!unwritten.isEmpty()) {
            // Their values leave the conversation below, so no later turn can make them up.
            Set<String> pending = new LinkedHashSet<>(conversationMemory.getPendingLongTermWrites());
            pending.removeAll(unwritten);
            conversationMemory.setPendingLongTermWrites(pending);
            unwritten.forEach(key -> propertiesHandler.countLongTermWrite("dropped_shared_discussion"));
            LOGGER.warnf("[MEMORY] %d long-term memories conversation %s owed its user are lost: they could not be written before other "
                    + "people took part in the discussion", unwritten.size(), sanitize(conversationMemory.getConversationId()));
        }
        var properties = conversationMemory.getConversationProperties();
        List<String> personal = new ArrayList<>();
        for (Map.Entry<String, Property> entry : properties.entrySet()) {
            Property property = entry.getValue();
            if (property == null) {
                continue;
            }
            boolean ownMemory = isPersonalMemory(property, groupIds);
            // What init recalled from the user's memories into a property of another
            // scope: userInfo (unless it is the group's) and the library's cards.
            boolean recalledUserInfo = KEY_USER_INFO.equals(entry.getKey()) && property.getVisibility() != Visibility.group;
            if (ownMemory || recalledUserInfo || KEY_DOCUMENT_LIBRARY.equals(entry.getKey())) {
                personal.add(entry.getKey());
            }
        }
        personal.forEach(key -> {
            properties.remove(key);
            longTermBaseline.remove(key);
        });
        // ... and the marker that names the contested ones among them.
        ContestedMemoryMarker.lift(properties, personal);
        if (!personal.isEmpty()) {
            LOGGER.debugf("[MEMORY] Conversation %s answers into a discussion other people read: %d of its user's own memories are no "
                    + "longer available to it", sanitize(conversationMemory.getConversationId()), personal.size());
        }
    }

    /**
     * Reply review (email plan v3 §8.2): a mail turn the email channel armed
     * ({@link EmailReplyReview#armed}) pauses once its whole pipeline has run and
     * before the channel queues the reply — a RULE pause after the last workflow,
     * with the draft (the whole text the reply would carry) on the step. Its
     * decision runs no task ({@link #decideReplyReview}). A turn with nothing to
     * send does not wait.
     */
    private void pauseForReplyReviewIfAsked() throws ConversationPauseException {
        pauseForReplyReviewIfAsked(false);
    }

    /**
     * As {@link #pauseForReplyReviewIfAsked()}; {@code endAfter} when the turn
     * stopped the conversation ({@code STOP_CONVERSATION}): the decision ends it.
     */
    private void pauseForReplyReviewIfAsked(boolean endAfter) throws ConversationPauseException {
        if (executableWorkflows.isEmpty() || !EmailReplyReview.armed(conversationMemory)) {
            return;
        }
        var step = conversationMemory.getCurrentStep();
        if (step.getData(EmailReplyReview.MARKER) != null || step.getData(EmailReplyReview.DECISION_KEY) != null) {
            return;
        }
        var outputs = conversationMemory.getConversationOutputs();
        String draft = outputs == null || outputs.isEmpty() ? "" : EmailReplyThread.replyText(outputs, outputs.size() - 1);
        if (draft.isBlank()) {
            return;
        }
        step.storeData(new Data<>(EmailReplyReview.MARKER, EmailReplyReview.marker(draft, endAfter)));
        // What the email channel reads: no notice to the sender, no reply yet.
        step.addConversationOutputString(EmailReplyReview.OUTPUT_KEY, EmailReplyReview.PENDING);
        String lastWorkflowId = executableWorkflows.get(executableWorkflows.size() - 1).getWorkflowId();
        throw new ConversationPauseException(lastWorkflowId, -1, EmailReplyReview.reasonOf(conversationMemory),
                ConversationPauseException.PauseOrigin.RULE);
    }

    /**
     * What later turns read of an edited reply is what was sent. The draft was
     * every output the reply joins ({@link EmailReplyThread#replyText}: for a
     * conversation's first mail, what {@code CONVERSATION_START} said too), and the
     * edit replaces all of it: the mail step's output becomes the approver's text —
     * the conversation output {@code output} (what the model's history and the
     * conversation log are built from) and the {@code output} datum
     * ({@code {memory.last.output}}) — and the earlier outputs of that range lose
     * theirs, as does every {@code output:text:*} item. Otherwise the model, or a
     * later unreviewed reply (under {@code firstContact} or {@code external}),
     * could repeat what the reviewer removed.
     */
    private void replaceReplyOutputWithEdit(IWritableConversationStep step, String edited) {
        clearOutput(step);
        step.addConversationOutputList(MemoryKeys.OUTPUT_PREFIX, List.of(edited));
        var outputData = new Data<>(MemoryKeys.OUTPUT_PREFIX, List.of(edited));
        outputData.setPublic(true);
        step.storeData(outputData);
        var steps = conversationMemory.getAllSteps();
        int count = steps.size();
        if (count < 2 || steps.get(0) != step) {
            return;
        }
        // Forward order (0 = oldest), the same outputs replyText reads.
        List<IConversationMemory.IConversationStep> forward = new ArrayList<>(count);
        List<ConversationOutput> outputs = new ArrayList<>(count);
        for (int i = count - 1; i >= 0; i--) {
            forward.add(steps.get(i));
            outputs.add(steps.get(i).getConversationOutput());
        }
        for (int i = EmailReplyThread.replyStart(outputs, count - 1); i < count - 1; i++) {
            if (forward.get(i) instanceof IWritableConversationStep earlier) {
                clearOutput(earlier);
            }
        }
    }

    /**
     * Drops what a step said: its {@code output} and {@code output:text:*}
     * conversation outputs and data.
     */
    private static void clearOutput(IWritableConversationStep step) {
        var conversationOutput = step.getConversationOutput();
        if (conversationOutput != null) {
            for (String key : new ArrayList<>(conversationOutput.keySet())) {
                if (key != null && (key.equals(MemoryKeys.OUTPUT_PREFIX) || key.startsWith(MemoryKeys.OUTPUT_PREFIX + ":text:"))) {
                    step.removeConversationOutput(key);
                }
            }
            // Positions in the list just dropped.
            step.removeConversationOutput(MemoryKeys.HITL_NARRATION_OUTPUT_KEY);
        }
        for (String key : new ArrayList<>(step.getAllKeys())) {
            if (key != null && (key.equals(MemoryKeys.OUTPUT_PREFIX) || key.startsWith(MemoryKeys.OUTPUT_PREFIX + ":text:"))) {
                step.removeData(key);
            }
        }
    }

    /**
     * The decision of a reply review: nothing of the pipeline runs again. An
     * approval records {@link EmailReplyReview#APPROVED}, or with a changed
     * {@code editedAnswer} {@link EmailReplyReview#EDITED}; either way the text
     * approved is recorded as {@link EmailReplyReview#TEXT_OUTPUT_KEY}, which is
     * the only text the email channel then sends — the approval is bound to it, so
     * a later rerun of the step, which re-renders its output but keeps the
     * decision, cannot put unreviewed text into the reply. A rejection (an expiry
     * too) records {@link EmailReplyReview#REJECTED}, and nothing is sent. The edit
     * is data: never a template, a property or a model message; the step keeps
     * digests and sizes of both texts.
     */
    private void decideReplyReview(HitlDecision decision, IWritableConversationStep step, IData<Object> marker) {
        String draft = EmailReplyReview.draftOf(marker.getResult());
        step.removeData(EmailReplyReview.MARKER);
        // A candidate the agent's own review policy kept is not what this pause
        // reviews: the whole reply is.
        takeRevisionCandidate(step);
        String outcome;
        var record = new LinkedHashMap<String, Object>();
        if (decision.getVerdict() == HitlDecision.HitlVerdict.APPROVED) {
            String edited = decision.getEditedAnswer();
            if (edited != null && !edited.equals(draft)) {
                outcome = EmailReplyReview.EDITED;
                step.addConversationOutputString(EmailReplyReview.TEXT_OUTPUT_KEY, edited);
                replaceReplyOutputWithEdit(step, edited);
                // The draft stays in the step's own decision record (never in the audit
                // ledger, which keeps digests): what the model wrote, for the reviewer.
                record.put("draft", draft);
                record.put("originalSha256", EditMetrics.sha256Hex(draft));
                record.put("editedSha256", EditMetrics.sha256Hex(edited));
                record.put("originalChars", draft == null ? 0 : draft.codePointCount(0, draft.length()));
                record.put("editedChars", edited.codePointCount(0, edited.length()));
            } else {
                outcome = EmailReplyReview.APPROVED;
                if (draft != null && !draft.isBlank()) {
                    // The approval is bound to the text approved: a rerun keeps the decision
                    // but renders the step's output again, which nobody approved.
                    step.addConversationOutputString(EmailReplyReview.TEXT_OUTPUT_KEY, draft);
                }
            }
        } else {
            outcome = EmailReplyReview.REJECTED;
        }
        record.put("decision", outcome);
        if (decision.getDecidedBy() != null) {
            record.put("decidedBy", decision.getDecidedBy());
        }
        step.storeData(new Data<>(EmailReplyReview.DECISION_KEY, record));
        step.addConversationOutputString(EmailReplyReview.OUTPUT_KEY, outcome);
        clearHitlStatusMarker(step);
        clearHitlBookmark();
        stripPauseAction(step);
        if (EmailReplyReview.endsAfter(marker.getResult())) {
            // The turn had stopped the conversation (STOP_CONVERSATION).
            endConversation();
        }
        LOGGER.infof("Reply review of conversation '%s' decided: %s", sanitize(conversationMemory.getConversationId()), outcome);
    }

    /**
     * The email approval gate's pause before the agent runs (email plan v3 §8.1,
     * {@code firstContact} / {@code everyTurn}): once the turn's input and context
     * are on the step and before its first task — for a new conversation before
     * {@code CONVERSATION_START}, so nothing of the agent runs and no model is
     * called. A RULE pause on the first workflow at task index {@code -1}: the
     * resume continues at index 0, i.e. runs the whole turn. The marker tells the
     * resume (and the timeout bookmark) that this was the email gate's pause.
     */
    private void pauseBeforeRunIfEmailGateAsks(List<IData<?>> data, String firstWorkflowId) throws ConversationPauseException {
        EmailApprovalGate.Policy gate = EmailApprovalGate.preRunRequested(conversationMemory, data, newTurn);
        if (gate == null) {
            return;
        }
        // The marker says whether the held turn is the conversation's start: a rejected
        // start ends the conversation (rejectBeforeRun).
        conversationMemory.getCurrentStep()
                .storeData(new Data<>(EmailApprovalGate.PRE_RUN_MARKER, startTurn
                        ? EmailApprovalGate.PRE_RUN_START
                        : EmailApprovalGate.INHERITED_PRE_RUN_REASON.equals(gate.pauseReason())
                                ? EmailApprovalGate.PRE_RUN_INHERITED
                                : Boolean.TRUE));
        String reason = gate.pauseReason() != null && !gate.pauseReason().isBlank() ? gate.pauseReason() : EmailApprovalGate.DEFAULT_PRE_RUN_REASON;
        throw new ConversationPauseException(firstWorkflowId, -1, reason, ConversationPauseException.PauseOrigin.RULE);
    }

    /**
     * Public output key + value for the transient RULE-pause awaiting-approval
     * marker.
     */
    private static final String HITL_STATUS_OUTPUT_KEY = "hitl:status";
    private static final String HITL_STATUS_AWAITING = "awaiting_approval";

    /**
     * Removes the transient {@code hitl:status=awaiting_approval} marker (both the
     * step Data and the conversation-output entry) on resume, so a resolved turn no
     * longer advertises "awaiting approval" to state-aware clients. Only RULE
     * pauses ever write it, so this is a no-op for TOOL_CALL pauses.
     */
    private void clearHitlStatusMarker(IWritableConversationStep currentStep) {
        currentStep.removeData(HITL_STATUS_OUTPUT_KEY);
        currentStep.removeConversationOutput(HITL_STATUS_OUTPUT_KEY);
    }

    private void pauseConversation(ConversationPauseException e) {
        setConversationState(ConversationState.AWAITING_HUMAN);
        conversationMemory.setHitlPausedWorkflowId(e.getPausedWorkflowId());
        conversationMemory.setHitlPausedAbsoluteTaskIndex(e.getPausedAbsoluteTaskIndex());
        conversationMemory.setHitlPausedAt(Instant.now());
        conversationMemory.setHitlPauseReason(e.getPauseReason());
        conversationMemory.setHitlPauseType(e.getPauseOrigin().name());
        if (e.getPauseOrigin() == ConversationPauseException.PauseOrigin.TOOL_CALL) {
            // End-user visibility: a tool pause aborts the turn BEFORE the output /
            // templating tasks run, so without this the chat client renders NOTHING
            // for the paused turn. Mirror the REJECTED path's Data/output pattern.
            String pending = resolvePendingMessage(conversationMemory);
            // The model's own narration of what it is about to do goes AHEAD of the
            // placeholder — see PendingToolCallBatch#interimText. Without it a resumed
            // (non-streamed) turn's second approval arrived with no explanation at all,
            // and even a streamed one lost the explanation on reload.
            var outputs = new ArrayList<String>(2);
            var batch = conversationMemory.getHitlPendingToolCalls();
            String interim = batch != null ? batch.getInterimText() : null;
            if (interim != null && !interim.isBlank() && !interim.equals(pending)) {
                outputs.add(interim);
            }
            outputs.add(pending);
            var step = conversationMemory.getCurrentStep();
            if (outputs.size() > 1) {
                // Which item of the output list is narration. Only the placeholder behind it
                // is ever removed, so the position stays right.
                var written = step.getConversationOutput() == null ? null : step.getConversationOutput().get(MemoryKeys.OUTPUT_PREFIX);
                step.addConversationOutputList(MemoryKeys.HITL_NARRATION_OUTPUT_KEY, List.of(written instanceof List<?> items ? items.size() : 0));
            }
            // The Data twin must ACCUMULATE, exactly as the output list does: a turn
            // may pause several times, and each pause's explanation is a permanent
            // part of the record — retrospectively, the admin must be able to see
            // everything the model said it was doing. Replacing the twin (as a bare
            // storeData would) kept only the latest pause's text in the detailed
            // step view while the output list kept them all, and two channels that
            // disagree is exactly the class of bug the surgical placeholder drop
            // exists to prevent.
            var accumulated = new ArrayList<Object>();
            IData<?> previous = step.getData(MemoryKeys.OUTPUT_PREFIX);
            if (previous != null && previous.getResult() instanceof List<?> prior) {
                accumulated.addAll(prior);
            }
            accumulated.addAll(outputs);
            var pendingData = new Data<>(MemoryKeys.OUTPUT_PREFIX, accumulated);
            pendingData.setPublic(true);
            step.storeData(pendingData);
            step.addConversationOutputList(MemoryKeys.OUTPUT_PREFIX, List.copyOf(outputs));
        } else {
            // A RULE pause must never carry a stale tool batch (e.g. the gate tripped
            // earlier in the same turn on a path that recovered) — belt and braces.
            clearToolPauseState();
            // clearToolPauseState() also nulls the pause type stamped a few lines up, which
            // left every rule pause reporting hitlPauseType=null while tool pauses said
            // TOOL_CALL — clients branching on the type could not recognise a rule pause.
            conversationMemory.setHitlPauseType(e.getPauseOrigin().name());
            // A RULE pause aborts the turn BEFORE the output/templating tasks run, so
            // the paused step would otherwise commit an EMPTY conversationOutput and a
            // client that renders turns from the output list shows a blank bubble.
            // Emit a public hitl:status marker (framework plan §6.4) so state-aware
            // clients can render an "awaiting approval" indicator. It is removed on
            // resume (clearHitlStatusMarker) so the resolved turn no longer advertises
            // "awaiting approval" — the marker is transient to the paused state.
            var statusData = new Data<>(HITL_STATUS_OUTPUT_KEY, HITL_STATUS_AWAITING);
            statusData.setPublic(true);
            conversationMemory.getCurrentStep().storeData(statusData);
            conversationMemory.getCurrentStep().addConversationOutputString(HITL_STATUS_OUTPUT_KEY, HITL_STATUS_AWAITING);
            persistRevisionCandidate(e);
        }
        conversationMemory.setHitlRevisionCandidate(null);
        // Computed when the pause is committed (ConversationHitlService
        // #populateHitlTimeoutBookmark), after the turn's secret scrub has rewritten
        // the batch: a hash taken here would cover arguments the store never sees.
        conversationMemory.setHitlPlanHash(null);
    }

    /**
     * {@code onRejection: REVISE}: keeps the answer under review with the pause, so
     * a rejection with a note can have it revised — even days later on another
     * node. Kept as step data (see {@link HitlRevisionCandidate#STEP_KEY}): the
     * finally of the turn scrubs secret input and context from it with the rest of
     * the step. Only an answer from an earlier task of the paused workflow
     * qualifies; a transcript over the size cap was never recorded, and the pause
     * then simply has nothing to revise.
     */
    private void persistRevisionCandidate(ConversationPauseException e) {
        HitlRevisionCandidate candidate = conversationMemory.getHitlRevisionCandidate();
        HitlRevisionPolicy policy = conversationMemory.getHitlRevisionPolicy();
        if (candidate == null || policy == null) {
            return;
        }
        // Kept for a revision (needs the frozen request) or for an approver's edit
        // (needs only the draft).
        boolean revisable = policy.revise() && candidate.getTranscriptJson() != null;
        if (!revisable && !policy.captureDraft()) {
            return;
        }
        if (!answerPrecedesPause(candidate, e.getPausedWorkflowId(), e.getPausedAbsoluteTaskIndex())) {
            return;
        }
        candidate.setRoundsUsed(revisionRoundsUsed);
        conversationMemory.getCurrentStep().storeData(new Data<>(HitlRevisionCandidate.STEP_KEY, candidate.toMap()));
    }

    /**
     * Reads the revision candidate a RULE pause kept, and removes it from the step:
     * whatever the decision, it has served its purpose once the pause is decided.
     */
    private HitlRevisionCandidate takeRevisionCandidate(IWritableConversationStep step) {
        IData<?> stored = step.getData(HitlRevisionCandidate.STEP_KEY);
        if (stored == null) {
            return null;
        }
        step.removeData(HitlRevisionCandidate.STEP_KEY);
        return HitlRevisionCandidate.fromMap(stored.getResult());
    }

    /**
     * {@code onRejection: REVISE} for a rejected RULE pause: when the decision
     * carries a human's note and the pause kept an answer to revise, the model
     * revises it with the note and the pipeline continues from the task after the
     * model's — so the revision passes the same rules, and a rule that paused on
     * the draft pauses again on the revision.
     *
     * @return {@code true} when the revision ran and the pipeline continued; on
     *         {@code false} the caller applies the rejection exactly as under SKIP
     */
    private boolean tryReviseRejectedAnswer(HitlDecision decision, HitlRevisionCandidate candidate, IWritableConversationStep step)
            throws LifecycleException, ConversationStopException, ConversationPauseException {
        HitlRevisionPolicy policy = conversationMemory.getHitlRevisionPolicy();
        if (policy == null || !policy.revise()) {
            return false;
        }
        // A Slack button writes its own attribution as the note ("Decided via Slack by
        // U123"): that is not a reviewer's request, and a button cannot carry one.
        boolean buttonDecision = decision.getDecidedBy() != null && decision.getDecidedBy().startsWith(SLACK_DECIDER_PREFIX);
        String note = decision.getNote() != null && !buttonDecision ? decision.getNote().trim() : "";
        String pausedWorkflowId = conversationMemory.getHitlPausedWorkflowId();
        int pausedIndex = conversationMemory.getHitlPausedAbsoluteTaskIndex();
        int roundsUsed = candidate != null ? candidate.getRoundsUsed() : 0;
        IExecutableWorkflow workflow = null;
        String unavailable;
        if (note.isEmpty()) {
            unavailable = "no_note";
        } else if (decision.getDecidedBy() != null && decision.getDecidedBy().startsWith("system:")) {
            // A timeout or a group never writes a revision request: only a human does.
            unavailable = "automated";
        } else if (candidate == null || candidate.getTranscriptJson() == null || !answerPrecedesPause(candidate, pausedWorkflowId, pausedIndex)
                || (workflow = findWorkflow(candidate.getWorkflowId())) == null) {
            unavailable = "no_answer";
        } else if (roundsUsed >= policy.maxRevisionsPerTurn()) {
            unavailable = "exhausted";
        } else {
            unavailable = null;
        }
        if (unavailable != null) {
            recordRevisionOutcome(step, unavailable, roundsUsed);
            return false;
        }

        int round = roundsUsed + 1;
        clearHitlStatusMarker(step);
        clearHitlBookmark();
        stripPauseAction(step);
        step.setCurrentWorkflowId(workflow.getWorkflowId());
        boolean revised = workflow.getLifecycleManager().reviseAnswerAt(conversationMemory, candidate.getLifecycleIndex(),
                new HitlRevisionRequest(candidate, note, round));
        if (!revised) {
            recordRevisionOutcome(step, "failed", roundsUsed);
            return false;
        }
        revisionRoundsUsed = round;
        recordRevisionOutcome(step, "revised", round);

        step.addConversationOutputString(HITL_REVISION_OUTPUT_KEY, String.valueOf(round));

        // Everything after the model's task ran on the draft, so it runs again on the
        // revision: the rest of the answer's workflow, then every later workflow.
        boolean found = false;
        for (IExecutableWorkflow executable : executableWorkflows) {
            String wfId = executable.getWorkflowId();
            conversationMemory.getCurrentStep().setCurrentWorkflowId(wfId);
            if (!found) {
                if (wfId.equals(candidate.getWorkflowId())) {
                    found = true;
                    executable.getLifecycleManager().executeLifecycleFromIndex(conversationMemory, candidate.getLifecycleIndex() + 1);
                }
            } else {
                executable.getLifecycleManager().executeLifecycle(conversationMemory, null);
            }
        }
        pauseForReplyReviewIfAsked();
        return true;
    }

    /**
     * "Approve with edits" ({@code hitlConfig.review.allowAnswerEdits}): the
     * approver's text replaces the draft (see {@link ReviewerEditStep}). When the
     * engine refuses it — an output guardrail blocked it, or the configuration
     * changed since the pause — the human's decision stands but cannot be applied:
     * the turn pauses again, on the same task and the unchanged draft, with a new
     * pause id.
     */
    private void applyReviewerEdit(HitlDecision decision, HitlRevisionCandidate candidate, IWritableConversationStep step)
            throws LifecycleException, ConversationPauseException {
        HitlRevisionPolicy policy = conversationMemory.getHitlRevisionPolicy();
        String pausedWorkflowId = conversationMemory.getHitlPausedWorkflowId();
        int pausedIndex = conversationMemory.getHitlPausedAbsoluteTaskIndex();
        IExecutableWorkflow workflow = policy != null && policy.captureDraft() && candidate != null && candidate.getDraft() != null
                && answerPrecedesPause(candidate, pausedWorkflowId, pausedIndex) ? findWorkflow(candidate.getWorkflowId()) : null;
        var outcome = ReviewerEditStep.apply(conversationMemory, step, workflow, candidate, decision, policy != null && policy.screenEdits());
        step.setCurrentWorkflowId(pausedWorkflowId);
        if (!outcome.applied()) {
            conversationMemory.setHitlRevisionCandidate(candidate);
            clearHitlStatusMarker(step);
            throw new ConversationPauseException(pausedWorkflowId, pausedIndex, conversationMemory.getHitlPauseReason(),
                    ConversationPauseException.PauseOrigin.RULE);
        }
    }

    /**
     * Whether the answer was given before the pause in pipeline order: earlier in
     * the paused workflow, or in a workflow that runs before it.
     */
    private boolean answerPrecedesPause(HitlRevisionCandidate candidate, String pausedWorkflowId, int pausedIndex) {
        if (candidate.getLifecycleIndex() < 0 || candidate.getWorkflowId() == null || pausedWorkflowId == null) {
            return false;
        }
        if (candidate.getWorkflowId().equals(pausedWorkflowId)) {
            return candidate.getLifecycleIndex() < pausedIndex;
        }
        int answerPosition = -1;
        int pausePosition = -1;
        for (int i = 0; i < executableWorkflows.size(); i++) {
            String wfId = executableWorkflows.get(i).getWorkflowId();
            if (candidate.getWorkflowId().equals(wfId) && answerPosition < 0) {
                answerPosition = i;
            }
            if (pausedWorkflowId.equals(wfId) && pausePosition < 0) {
                pausePosition = i;
            }
        }
        return answerPosition >= 0 && pausePosition >= 0 && answerPosition < pausePosition;
    }

    private IExecutableWorkflow findWorkflow(String workflowId) {
        for (IExecutableWorkflow executable : executableWorkflows) {
            if (executable.getWorkflowId().equals(workflowId)) {
                return executable;
            }
        }
        return null;
    }

    /**
     * Records what a rejection did under REVISE, in the step (the HITL record of
     * the turn) and as {@value #REVISION_METER}.
     */
    private void recordRevisionOutcome(IWritableConversationStep step, String outcome, int round) {
        step.storeData(new Data<>(HitlRevisionCandidate.OUTCOME_STEP_KEY, Map.of("outcome", outcome, "round", round)));
        Metrics.counter(REVISION_METER, "outcome", outcome).increment();
        LOGGER.infof("HITL rejection under onRejection=REVISE for conversation '%s': %s (revision %d)",
                sanitize(conversationMemory.getConversationId()), outcome, round);
    }

    /**
     * Default end-user pending message used when the agent config does not supply a
     * {@code toolApprovals.pendingMessage} <b>and</b> the gated call names are
     * unknown (a legacy batch, or one whose calls carry no tool name).
     */
    private static final String DEFAULT_PENDING_MESSAGE = "This action requires human approval before it can proceed. "
            + "You will receive the result once a reviewer decides.";

    /** Matches a rendered default carrying the repeat-pause ordinal suffix. */
    private static final Pattern ORDINAL_SUFFIX = Pattern.compile(
            "^(.*) \\(approval \\d+ this turn\\)$", Pattern.DOTALL);

    /**
     * Default pending message when the gated call names ARE known — the normal
     * case.
     * <p>
     * Naming them is what makes a multi-pause turn legible. A turn may pause up to
     * {@code maxPausesPerTurn} times (default 3), and every pause writes this
     * message into the same step's output while the previous one is dropped on
     * resume. With a constant sentence, deciding a batch and landing on the very
     * next pause re-rendered a bubble with byte-identical text — which reads as "I
     * approved it and nothing happened". The gated tool is the thing that actually
     * changed between the two, so it is the thing the message says.
     */
    private static final String DEFAULT_PENDING_MESSAGE_WITH_TOOLS = "I need your approval before I can run {toolNames}. "
            + "You will receive the result once a reviewer decides.";

    /**
     * Resolves the end-user-facing pending message for a tool pause: the governing
     * {@code toolApprovals.rules} entry's {@code pendingMessage} if it set one,
     * else {@code toolApprovals.pendingMessage}, with {@code {toolNames}}
     * substituted from the pending batch's gated call names, falling back to
     * {@link #DEFAULT_PENDING_MESSAGE_WITH_TOOLS} (or, with no names to show,
     * {@link #DEFAULT_PENDING_MESSAGE}).
     * <p>
     * Must stay deterministic from the persisted batch alone —
     * {@code dropPendingApprovalPlaceholder} recomputes this exact string on resume
     * to remove it, so a value that varied between the two calls would leave the
     * placeholder stranded in the resolved turn's output.
     */
    private String resolvePendingMessage(IConversationMemory memory) {
        return resolvePendingMessage(memory.getHitlPendingToolCalls(), memory.getAgentToolApprovalsConfig());
    }

    /**
     * {@link #resolvePendingMessage(IConversationMemory)} from the pending batch
     * and the agent-level tool-approval config alone, so a reader of a stored
     * conversation (the email channel's pause notice) can recognise the placeholder
     * without the live memory.
     *
     * @param batch
     *            the pending tool-call batch, or null
     * @param agentToolApprovals
     *            the agent-level {@code toolApprovals}, used when the batch carries
     *            no effective config (a legacy batch), or null
     */
    public static String resolvePendingMessage(PendingToolCallBatch batch, ToolApprovalsConfig agentToolApprovals) {
        String template = null;
        // Fix #1: prefer the task-scoped effective config that ACTUALLY gated this
        // batch (persisted by ToolApprovalGateSupport.buildPendingBatch) over the
        // agent-level
        // default. A legacy batch (null effective config) or a null batch falls back to
        // the agent-level config exactly as before.
        var cfg = batch != null && batch.getEffectiveToolApprovals() != null
                ? batch.getEffectiveToolApprovals()
                : agentToolApprovals;
        var rule = batch != null ? batch.getEffectiveRule() : null;
        // isBlank, not isNullOrEmpty (which is isEmpty-only): a whitespace-only
        // pendingMessage would otherwise be used verbatim and render as an empty
        // bubble instead of falling back to the scalar or the default.
        if (rule != null && rule.getPendingMessage() != null && !rule.getPendingMessage().isBlank()) {
            template = rule.getPendingMessage();
        } else if (cfg != null && !isNullOrEmpty(cfg.getPendingMessage())) {
            template = cfg.getPendingMessage();
        }
        String names = "";
        if (batch != null && batch.getCalls() != null) {
            names = batch.getCalls().stream()
                    .map(c -> c.getToolName())
                    .filter(Objects::nonNull)
                    .distinct()
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
        }
        // Resolved AFTER the names, because which default applies depends on whether
        // there are any. A configured template is used as-is either way — an operator
        // who wrote their own wording keeps it, with or without {toolNames} in it.
        boolean usedDefault = template == null;
        if (usedDefault) {
            template = names.isBlank() ? DEFAULT_PENDING_MESSAGE : DEFAULT_PENDING_MESSAGE_WITH_TOOLS;
        }
        String rendered = template.replace("{toolNames}", names);
        // Naming the tool made pauses on DIFFERENT tools distinguishable; a turn
        // that pauses twice on the SAME tool (approve → the call fails → the model
        // retries with fixed arguments) still rendered byte-identical text, which
        // reads as a duplicated bubble — or a dead Approve button. The batch's own
        // pause ordinal disambiguates. It is persisted WITH the batch, so the
        // resume-time recomputation in dropPendingApprovalPlaceholder reads the
        // identical value — the determinism that placeholder-dropping requires.
        // Only the built-in default gains the suffix: a configured template is the
        // operator's wording, kept verbatim. First pauses (and legacy batches,
        // whose ordinal is 0) stay clean.
        int pauseOrdinal = batch != null ? batch.getPauseCountThisTurn() : 0;
        if (usedDefault && pauseOrdinal >= 2) {
            rendered += " (approval " + pauseOrdinal + " this turn)";
        }
        return rendered;
    }

    /**
     * Every string {@link #pauseConversation} may have written as the pending
     * placeholder for the CURRENT batch — under this build or a previous one. First
     * entry is what this build writes; the rest are legacy renderings.
     * <p>
     * Exists because the determinism argument ("recompute the exact string on
     * resume") silently assumed pause and resume run the same build. Two releases
     * changed the DEFAULT wording — the tool-named default, then the repeat-pause
     * ordinal — so a conversation paused under the previous build recomputes a
     * string that is not in its output list, the removal no-ops, and the resolved
     * turn renders [stale placeholder, answer]: the exact artifact those changes
     * exist to kill, once per in-flight pause on the first post-upgrade resume.
     * There is no schema migration for conversation output, so the resume path
     * itself must recognise its predecessors' wording.
     * <p>
     * Only DEFAULT renderings accumulate variants — a configured
     * {@code pendingMessage} has never been rewritten by a release, so it stays a
     * single candidate. (An operator editing their template between pause and
     * resume strands the placeholder exactly as before; that is config drift, not a
     * version boundary, and predates all of this.)
     */
    private List<String> pendingPlaceholderCandidates(IConversationMemory memory) {
        return pendingPlaceholderCandidates(memory.getHitlPendingToolCalls(), memory.getAgentToolApprovalsConfig());
    }

    /**
     * {@link #pendingPlaceholderCandidates(IConversationMemory)} from the pending
     * batch and the agent-level tool-approval config alone (see
     * {@link #resolvePendingMessage(PendingToolCallBatch, ToolApprovalsConfig)}).
     */
    public static List<String> pendingPlaceholderCandidates(PendingToolCallBatch batch, ToolApprovalsConfig agentToolApprovals) {
        String current = resolvePendingMessage(batch, agentToolApprovals);
        var candidates = new ArrayList<String>();
        candidates.add(current);

        var cfg = batch != null && batch.getEffectiveToolApprovals() != null
                ? batch.getEffectiveToolApprovals()
                : agentToolApprovals;
        var rule = batch != null ? batch.getEffectiveRule() : null;
        boolean configured = (rule != null && rule.getPendingMessage() != null && !rule.getPendingMessage().isBlank())
                || (cfg != null && !isNullOrEmpty(cfg.getPendingMessage()));
        if (!configured) {
            // Pre-ordinal build: the tool-named default without the suffix. The
            // ordinal itself predates the suffix (it was persisted for cap
            // enforcement), so a repeat pause persisted by that build re-reads
            // its ordinal today and gains a suffix the stored text never had.
            var suffix = ORDINAL_SUFFIX.matcher(current);
            if (suffix.matches()) {
                candidates.add(suffix.group(1));
            }
            // Pre-tool-named build: the constant, regardless of names.
            if (!candidates.contains(DEFAULT_PENDING_MESSAGE)) {
                candidates.add(DEFAULT_PENDING_MESSAGE);
            }
        }
        return candidates;
    }

    /**
     * Removes the pending-approval placeholder that {@link #pauseConversation}
     * added to the current step on a TOOL_CALL pause — and ONLY the placeholder, so
     * the resumed step keeps everything the model said it was doing (the interim
     * narration written ahead of the placeholder, and every earlier pause's
     * narration in a multi-pause turn) and gains the final answer.
     * <p>
     * Identification: the placeholder is the exact string produced by
     * {@link #resolvePendingMessage} (or a previous build's rendering — see
     * {@link #pendingPlaceholderCandidates}), deterministic from the still-present
     * pending batch. It is always the TRAILING element the latest pause appended,
     * so the LAST occurrence of a candidate is the one removed — never the first,
     * which on a mixed list could be an earlier output or a piece of narration that
     * happens to equal a candidate string. Applied identically to both channels:
     * the {@code "output"} conversation-output list and its mirror public
     * step-{@code Data<>} under the bare {@code "output"} key (surfaced in detailed
     * step-data snapshots via {@code startsWith("output")}). The Data twin is
     * overwritten with the stripped list on that EXACT key — not
     * {@code removeData}, whose {@code startsWith} semantics would also wipe an
     * earlier task's {@code output:text:*} data in a multi-task step.
     */
    private void dropPendingApprovalPlaceholder(IWritableConversationStep currentStep) {
        List<String> candidates = pendingPlaceholderCandidates(conversationMemory);

        // Output list: drop the LAST candidate occurrence only.
        Object rawList = currentStep.getConversationOutput().get(MemoryKeys.OUTPUT_PREFIX);
        if (rawList instanceof List<?> outputList) {
            int idx = lastCandidateIndex(outputList, candidates);
            if (idx >= 0) {
                outputList.remove(idx);
            }
        }

        // Data twin: same rule, written back on the exact key.
        IData<?> outputData = currentStep.getData(MemoryKeys.OUTPUT_PREFIX);
        if (outputData != null && outputData.getResult() instanceof List<?> stored) {
            int idx = lastCandidateIndex(stored, candidates);
            if (idx >= 0) {
                var kept = new ArrayList<Object>(stored);
                kept.remove(idx);
                var stripped = new Data<>(MemoryKeys.OUTPUT_PREFIX, kept);
                stripped.setPublic(true);
                currentStep.storeData(stripped);
            }
        }
    }

    /**
     * Index of the last element that IS one of the candidate strings, or -1. Object
     * equality on purpose: the placeholder is stored as a plain String, and a
     * rendered {@code TextOutputItem} whose text merely reads the same must not be
     * mistaken for it.
     */
    private static int lastCandidateIndex(List<?> items, List<String> candidates) {
        for (int i = items.size() - 1; i >= 0; i--) {
            Object item = items.get(i);
            if (item instanceof String text && candidates.contains(text)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Nulls the transient tool-pause state on the live memory (pause type, pending
     * batch, in-JVM resume decision). Distinct from {@link #clearHitlBookmark()},
     * which owns only the eight bookmark fields — this must NOT touch those.
     */
    private void clearToolPauseState() {
        conversationMemory.setHitlPauseType(null);
        conversationMemory.setHitlPendingToolCalls(null);
        conversationMemory.setHitlResumeDecision(null);
    }

    @Override
    public void resume(HitlDecision decision)
            throws LifecycleException, ConversationNotReadyException {
        if (getConversationState() != ConversationState.AWAITING_HUMAN) {
            throw new ConversationNotReadyException("Not in AWAITING_HUMAN state");
        }
        TurnAuditBuffer auditBuffer = TurnAuditBuffer.install(conversationMemory);
        // Taken off the decision at once: the decision is stashed on memory and handed
        // to events, and the values must live only in this turn's secret lists.
        Map<String, Context> resumeSecretContext = decision.getContext();
        decision.setContext(null);
        try {
            setConversationState(ConversationState.IN_PROGRESS);
            injectResumeSecretContext(resumeSecretContext);
            // Somebody may have joined the discussion while the turn waited: what the
            // resumed turn is offered, and what it keeps of its user's own memories,
            // follows the roster as it is now.
            recordSharedDiscussion();

            // Store decision in step data (internal — not template-visible via colon keys)
            conversationMemory.getCurrentStep().storeData(new Data<>("hitl:decision_verdict", decision.getVerdict().name()));
            if (decision.getNote() != null)
                conversationMemory.getCurrentStep().storeData(new Data<>("hitl:decision_note", decision.getNote()));
            if (decision.getDecidedBy() != null)
                conversationMemory.getCurrentStep().storeData(new Data<>("hitl:decision_by", decision.getDecidedBy()));
            // The plan this decision was admitted against, for the audit entries of the
            // tasks the resume runs (LifecycleManager#buildAuditEntry reads it).
            if (conversationMemory.getHitlPlanHash() != null)
                conversationMemory.getCurrentStep().storeData(new Data<>(MemoryKeys.HITL_PLAN_HASH.key(), conversationMemory.getHitlPlanHash()));

            // Decision visibility (Phase 1b): make verdict accessible in templates
            // and behavior rules. ConversationOutput → {memory.current.hitlDecision},
            // property → {properties.hitlVerdict} for next-turn behavior rule matching.
            var currentStep = conversationMemory.getCurrentStep();
            currentStep.addConversationOutputString("hitlDecision", decision.getVerdict().name());
            if (decision.getNote() != null) {
                currentStep.addConversationOutputString("hitlDecisionNote", decision.getNote());
            }
            var props = conversationMemory.getConversationProperties();
            props.put("hitlVerdict",
                    new Property("hitlVerdict", decision.getVerdict().name(), Scope.conversation));

            // TOOL_CALL pauses re-enter the SAME task (same index) on BOTH verdicts:
            // APPROVED runs the approved calls, and REJECTED is turned by LlmTask into
            // synthetic tool-rejection results so the model can still answer the user
            // gracefully (Task 9). Only RULE pauses short-circuit on REJECTED.
            boolean toolPause = "TOOL_CALL".equals(conversationMemory.getHitlPauseType());

            // Reply review (pauseForReplyReviewIfAsked): the whole turn has run, so the
            // decision only says what the email channel sends.
            IData<Object> replyReviewMarker = toolPause ? null : currentStep.getData(EmailReplyReview.MARKER);
            if (replyReviewMarker != null) {
                decideReplyReview(decision, currentStep, replyReviewMarker);
                return;
            }

            // The email gate's pause before the agent ran (pauseBeforeRunIfEmailGateAsks):
            // nothing of the turn has run, so there is no draft to revise or edit. A
            // rejection answers with the target's rejectedReply (none in trigger mode);
            // an approval runs the whole turn from its first task.
            IData<Object> emailPreRunMarker = toolPause ? null : currentStep.getData(EmailApprovalGate.PRE_RUN_MARKER);
            boolean emailPreRun = emailPreRunMarker != null;
            if (emailPreRun) {
                currentStep.removeData(EmailApprovalGate.PRE_RUN_MARKER);
                if (decision.getVerdict() == HitlDecision.HitlVerdict.REJECTED) {
                    rejectBeforeRun(currentStep, EmailApprovalGate.PRE_RUN_START.equals(emailPreRunMarker.getResult()));
                    return;
                }
                // The pre-run decision under its own key: hitlDecision is rewritten by every
                // later resume of this step (a tool pause of the approved turn), and the
                // mail channel must still read this approval as the one of the mail.
                currentStep.addConversationOutputString(EmailApprovalGate.REJECTED_OUTPUT_KEY, EmailApprovalGate.APPROVED_OUTPUT_VALUE);
                decision.setEditedAnswer(null);
            }

            // onRejection: REVISE — the answer a rule pause kept for revision. Taken
            // off the step on every decision; its round count carries over to any
            // later pause of this turn.
            HitlRevisionCandidate revisionCandidate = takeRevisionCandidate(currentStep);
            revisionRoundsUsed = revisionCandidate != null ? revisionCandidate.getRoundsUsed() : 0;

            if (decision.getVerdict() == HitlDecision.HitlVerdict.REJECTED && !toolPause
                    && tryReviseRejectedAnswer(decision, revisionCandidate, currentStep)) {
                return;
            }

            if (decision.getVerdict() == HitlDecision.HitlVerdict.REJECTED && !toolPause) {
                String rejectionMessage = "This action was rejected by a human reviewer."
                        + (decision.getNote() != null ? " Reason: " + decision.getNote() : "");
                // Public step data for snapshot consumers + ConversationOutput so
                // log generation and UIs (which read conversationOutputs["output"])
                // actually render the rejection feedback.
                var rejectionData = new Data<>(MemoryKeys.OUTPUT_PREFIX, List.of(rejectionMessage));
                rejectionData.setPublic(true);
                currentStep.storeData(rejectionData);
                currentStep.addConversationOutputList(MemoryKeys.OUTPUT_PREFIX, List.of(rejectionMessage));
                clearHitlBookmark();
                // The step's ACTIONS data still contains PAUSE_CONVERSATION from the
                // paused turn — strip it (as the APPROVED path does) so a later
                // rerun/undo of this step can never re-trigger the gate from stale
                // action data.
                stripPauseAction(currentStep);
                return;
            }

            // review.allowAnswerEdits: an approval with an edited answer replaces the
            // draft before the remaining tasks run; a refused edit pauses again.
            if (!toolPause && decision.getEditedAnswer() != null) {
                applyReviewerEdit(decision, revisionCandidate, currentStep);
            }

            String pausedWorkflowId = conversationMemory.getHitlPausedWorkflowId();
            // RULE pauses resume AFTER the paused task (the rule already evaluated;
            // +1 = backward compat). TOOL_CALL pauses resume AT the paused task so
            // LlmTask re-enters the same LLM turn and consumes the pending batch.
            int resumeFromIndex = conversationMemory.getHitlPausedAbsoluteTaskIndex() + (toolPause ? 0 : 1);
            // Stash the decision on the live memory BEFORE clearing the bookmark so
            // LlmTask.executeResume (reached at the same index) can consume it. The
            // pending batch + pauseType survive clearHitlBookmark() — that method only
            // owns the eight bookmark fields — and are cleared by LlmTask after
            // consumption (Task 9) or by the finally safety-net below.
            if (toolPause) {
                conversationMemory.setHitlResumeDecision(decision);
                // Fix #2: a TOOL_CALL resume re-enters the SAME step at the SAME task
                // index, so LlmTask.executeResume APPENDS the final answer to the same
                // "output" conversation-output list that pauseConversation seeded with
                // the pending-approval placeholder. addConversationOutputList never
                // replaces, so without this the turn would render
                // [placeholder, finalAnswer]. Drop the placeholder now — BEFORE the
                // pipeline re-enters — so the resumed step renders ONLY the final answer
                // (on both the APPROVED and the REJECTED-tool graceful-answer paths).
                // The placeholder is still shown while AWAITING_HUMAN; only this resume
                // removes it. We recompute the exact same string via resolvePendingMessage
                // (deterministic: the batch + its effective config are still on memory,
                // see PendingToolCallBatch#effectiveToolApprovals) and remove ONLY that
                // value, so an earlier task's legitimate output in a multi-task step is
                // preserved.
                dropPendingApprovalPlaceholder(currentStep);
            }
            // Drop the transient RULE-pause awaiting-approval marker so the resolved
            // turn does not keep advertising "awaiting approval". No-op for TOOL_CALL
            // pauses (which never write it); if the resume re-pauses, pauseConversation
            // re-adds it.
            clearHitlStatusMarker(currentStep);
            clearHitlBookmark();

            // Belt-and-braces for Blocker #1: strip PAUSE_CONVERSATION from the
            // step's ACTIONS data before re-entering the pipeline. The primary
            // fix is the delta-based check in LifecycleManager; this ensures
            // stale actions can never re-trigger even if the delta check is
            // bypassed by a code path that doesn't snapshot actionsBefore.
            stripPauseAction(currentStep);

            boolean foundPaused = false;
            for (IExecutableWorkflow workflow : executableWorkflows) {
                String wfId = workflow.getWorkflowId();
                conversationMemory.getCurrentStep().setCurrentWorkflowId(wfId);
                if (!foundPaused) {
                    if (wfId.equals(pausedWorkflowId)) {
                        foundPaused = true;
                        workflow.getLifecycleManager().executeLifecycleFromIndex(conversationMemory, resumeFromIndex);
                    }
                } else {
                    workflow.getLifecycleManager().executeLifecycle(conversationMemory, null);
                }
            }
            if (!foundPaused) {
                LOGGER.warnf("Resume: pausedWorkflowId '%s' not found in executable workflows", pausedWorkflowId);
                setConversationState(ConversationState.ERROR);
                throw new LifecycleException("Paused workflow '" + pausedWorkflowId + "' no longer exists (config drift)");
            }
            // The turn ran to its end after an earlier pause (a tool call, the email
            // gate before the agent ran): its reply waits for review now.
            pauseForReplyReviewIfAsked();
            // The answer exists, as in executeConversationStep: a streaming client that
            // leaves from now on must not cancel (and so discard) a turn that is only
            // being stored — its approved tool calls have already run.
            var eventSink = conversationMemory.getEventSink();
            if (eventSink != null) {
                eventSink.onGenerationFinished();
            }
        } catch (ConversationStopException unused) {
            try {
                pauseForReplyReviewIfAsked(true);
                endConversation();
            } catch (ConversationPauseException review) {
                pauseConversation(review);
            }
        } catch (ConversationPauseException e) {
            if (conversationMemory.isCancelled()) {
                endConversation(); // cancel wins over a re-pause (see executeConversationStep)
            } else {
                pauseConversation(e);
            }
        } catch (Exception e) {
            setConversationState(ConversationState.ERROR);
            throw new LifecycleException(e.getLocalizedMessage(), e);
        } finally {
            // First, as on the say path: nothing below — the audit flush, the longTerm
            // write, the stored snapshot, the rendered output — may see the value.
            scrubSecretContextValues();
            boolean evidenceHandedOver = auditBuffer != null
                    && auditBuffer.flush(conversationMemory, searchableSecretContextValues(), exactSecretContextValues());
            checkActionsForConversationEnd();
            ConversationState finalState = getConversationState();
            // The ledger owns the prompt and the model response now; a turn that paused
            // again keeps them in the step it resumes from.
            if (evidenceHandedOver && finalState != ConversationState.AWAITING_HUMAN) {
                TurnAuditBuffer.releaseLedgerOwnedEvidence(conversationMemory);
            }
            if (finalState == ConversationState.IN_PROGRESS)
                setConversationState(ConversationState.READY);
            clearStepScopedPropertiesUnlessPaused(finalState == ConversationState.AWAITING_HUMAN);
            // Tool-pause safety-net: the batch normally survives clearHitlBookmark()
            // until LlmTask consumes it and clears it. But on any exit where LlmTask
            // did NOT consume it — config drift, a degraded path, an error, or simply
            // a lifecycle that never reached the paused LlmTask — a stale batch would
            // linger on memory and poison the next turn's resume-mode detection. If the
            // batch is still present and this was NOT a fresh re-pause (AWAITING_HUMAN),
            // clear it. A fresh re-pause legitimately re-arms the batch, so leave it.
            // The pause type too: a RULE pause carries no batch but does carry
            // hitlPauseType=RULE, and leaving it on a READY conversation made the next
            // turn log "clearing stale HITL tool-pause state" for every conversation
            // that ever passed a rule gate.
            if ((conversationMemory.getHitlPendingToolCalls() != null || conversationMemory.getHitlPauseType() != null)
                    && finalState != ConversationState.AWAITING_HUMAN) {
                clearToolPauseState();
            }
            conversationMemory.setHitlRevisionCandidate(null);
            // Same contract as the say path: note the owed writes BEFORE deciding
            // whether to persist, so a re-pause / ERROR / cancel carries them to the
            // next turn instead of dropping them.
            recordPendingLongTermWrites();
            // Persist long-term properties only on a clean outcome. Skip on a
            // re-pause (AWAITING_HUMAN — the pause is not the end of the turn), on
            // ERROR, and on a discarded turn (cancelled, or abandoned by the watchdog
            // that guards the resume exactly like the say path) — mirroring
            // executeConversationStep, so a failed, cancelled or abandoned resume does
            // not upsert partial/inconsistent property state into the user memory
            // store.
            if (finalState != ConversationState.AWAITING_HUMAN && finalState != ConversationState.ERROR
                    && !isTurnDiscarded()) {
                try {
                    postConversationLifecycleTasks();
                } catch (IResourceStore.ResourceStoreException ex) {
                    LOGGER.error("post-conversation tasks on resume failed", ex);
                }
            }
            if (outputProvider != null)
                outputProvider.renderOutput(conversationMemory);
        }
    }

    /**
     * A rejected email pre-run pause: the turn ends without running, answered with
     * the target's {@code rejectedReply} when it has one, and marked so the email
     * reply path sends that text rather than a generic one.
     * <p>
     * A rejected <em>start</em> — the conversation was held before
     * {@code CONVERSATION_START} — also ends the conversation: its start never ran,
     * so it must not stay READY for a later mail of the thread (or the sender's
     * correlation) to continue as if it had. The next mail starts a fresh one.
     */
    private void rejectBeforeRun(IWritableConversationStep currentStep, boolean heldStart) {
        EmailApprovalGate.Policy gate = EmailApprovalGate.of(conversationMemory);
        String reply = gate != null ? gate.rejectedReply() : null;
        if (reply != null && !reply.isBlank()) {
            var rejectionData = new Data<>(MemoryKeys.OUTPUT_PREFIX, List.of(reply));
            rejectionData.setPublic(true);
            currentStep.storeData(rejectionData);
            currentStep.addConversationOutputList(MemoryKeys.OUTPUT_PREFIX, List.of(reply));
        }
        currentStep.addConversationOutputString(EmailApprovalGate.REJECTED_OUTPUT_KEY, EmailApprovalGate.REJECTED_OUTPUT_VALUE);
        // A person (or the expiry) kept this turn's input away from the agent, so no
        // later turn may hand it to a model as history either: the step is withheld
        // exactly like an input a guardrail refused (the LLM history, the rolling
        // summary and the recall tool all read this flag).
        currentStep.storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + EmailApprovalGate.WITHHELD_BY, Boolean.TRUE));
        clearHitlStatusMarker(currentStep);
        clearHitlBookmark();
        if (heldStart) {
            endConversation();
        }
    }

    private void clearHitlBookmark() {
        conversationMemory.setHitlPausedWorkflowId(null);
        conversationMemory.setHitlPausedAbsoluteTaskIndex(-1);
        conversationMemory.setHitlPausedAt(null);
        conversationMemory.setHitlPauseReason(null);
        conversationMemory.setHitlTimeoutPolicy(null);
        conversationMemory.setHitlApprovalTimeout(null);
        conversationMemory.setHitlApprovalContext(null);
        conversationMemory.setHitlPlanHash(null);
    }

    /**
     * Strips the PAUSE_CONVERSATION action from the step's ACTIONS data.
     * Belt-and-braces for Blocker #1: even if the delta-based check in
     * LifecycleManager is bypassed, the stale action is no longer present.
     */
    private void stripPauseAction(IConversationMemory.IWritableConversationStep step) {
        IData<List<String>> actionData = step.getLatestData(ACTIONS.key());
        if (actionData == null)
            return;
        List<String> actions = actionData.getResult();
        if (actions != null && actions.contains(IConversation.PAUSE_CONVERSATION)) {
            List<String> cleaned = new ArrayList<>(actions);
            cleaned.remove(IConversation.PAUSE_CONVERSATION);
            IData<List<String>> replacement = new Data<>(ACTIONS.key(), cleaned);
            step.storeData(replacement);
        }
    }
}
