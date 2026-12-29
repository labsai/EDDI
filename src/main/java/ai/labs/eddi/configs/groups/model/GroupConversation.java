/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.TurnOrigin;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Transcript record for a group conversation. Persisted with a single-version
 * model by {@code GroupConversationStore}, directly on {@code IResourceStorage}
 * (DB-agnostic: MongoDB or PostgreSQL).
 *
 * @author ginccc
 */
public class GroupConversation {
    /**
     * Current document shape this code understands (Wave 0, F6). Bump whenever a
     * Wave adds a field resume-time logic depends on, and register that version's
     * migration in {@code GroupConversationSchemaMigrations}.
     * <p>
     * Version 4 — the 2026-08 group-features release shape, carrying BOTH
     * resume-critical additions that ship together: {@code runtimePhases} (I12 — a
     * facilitator-diverged phase list a resume must honor; an older pod would
     * mis-index every bookmark into the config's list) and {@code negotiationState}
     * (I11 — an older pod re-saving a paused document would drop the proposals,
     * signed acceptances and concession ledger). No migration entry for either: v3
     * documents have neither field and Jackson defaults them correctly (identity
     * hop).
     * <p>
     * {@code tornDownAgentIds} also rides v4 rather than forcing a v5 — a
     * DELIBERATE call against this comment's own "bump whenever a Wave adds a
     * resume-consumed field" rule, recorded here so it reads as decided rather than
     * missed. It is persisted and resume-consumed (the tracking merge consults it
     * after a HITL resume), but it fails soft in every skew direction: a legacy
     * document defaults to an empty set (identity hop, no migration), and an older
     * pod re-saving a paused document drops the tombstones — after which the worst
     * outcome is a torn-down agent re-occupying a
     * {@code maxCreatedAgentsPerDiscussion} slot and terminal cleanup retrying a
     * deletion that 404s harmlessly. Contrast {@code runtimePhases}, where the same
     * skew mis-indexes resume bookmarks — corruption, not conservatism. A version
     * bump signals "an old pod must not touch this document"; this field does not
     * earn that.
     * <p>
     * Version 5 — {@code teamBudgetState} (F6, team budgets). Unlike the tombstones
     * it does not fail soft: an older pod re-saving a paused document drops what
     * the run has already charged to its team, so the resume would meter the run
     * from a fresh state. The bump makes such a pod refuse the document instead. No
     * migration entry: a v4 document has no state and Jackson leaves it null, which
     * is what an unbudgeted run carries (identity hop).
     * <p>
     * Version 6 — {@code inheritedMaxTurns}: the turn cap a nested discussion's
     * resumed leg runs under. Resume-consumed and not soft: an older pod would
     * resume the child under its own configured limit, ignoring the inherited cap,
     * and re-saving the document would drop the field. The bump makes it refuse.
     * Identity hop: a v5 document has none, which is a top-level discussion's
     * value.
     * <p>
     * Also v6 (same release, no released deployment reads v6 yet):
     * {@code requiresGroupLease} and {@code closedFromState}, both read by team
     * cadence runs. An older pod re-saving a cadence run would drop the lease
     * requirement and run a resumed leg lease-free, so the cadence could hand its
     * tasks to the next run while that leg still works; v6 makes every released
     * deployment (v5) refuse the document instead. Identity hop for both: a v5
     * document is no cadence run of this shape and was not closed by this code.
     * <p>
     * {@code taskList.tasks[].attachments} (WP 3.1, a task's resolved file parts)
     * takes no version of its own, deliberately, on the tombstones' reasoning: it
     * fails soft, so it rides whatever version is current (v6 now) and needs no
     * bump. A document written before the field reads an empty list (identity hop).
     * A pod that predates the field and re-saves a paused document drops it, after
     * which the task runs as it did before the field existed — its member gets the
     * discussion's files, which every member may read anyway. That does not corrupt
     * the document.
     */
    // v4: the 2026-08 release shape — adds I11's negotiationState, I12's
    // runtimePhases, I6's pausedRepeatSliceBase and the teardown tombstone set
    // (tornDownAgentIds), all resume-consumed. No migration entries needed:
    // Jackson defaults each on legacy documents to its pre-v4 behavior
    // (null / null / -1 / empty set).
    // v5: PendingHumanInput.detail and ResumePoint kind TIE_BREAK (human
    // tie-breaks,
    // human task-force tasks), both resume-consumed — an older pod resolving one
    // would re-run the vote's last repeat. Identity hop: a null detail is the
    // pre-v5 speaking turn.
    // Also v5 (same release): teamBudgetState (team budgets). Identity hop as well.
    // v7: attachmentSelectors (the stored files and parts a resume rebuilds).
    // Resume-consumed and not soft: a pod that does not know the field re-saves a
    // paused document without it, and the resumed leg then drops the files passed
    // by reference and rebuilds a part as the whole file — for this pod too, since
    // the list is gone. The bump makes such a pod refuse the document. Identity
    // hop: a v6 document has no list and rebuilds as it did before.
    // v8: delegated (delegate_to_group). Resume-consumed: chargesTeamBudget()
    // decides team-budget metering on every leg, so a pod that drops the flag
    // would stop charging the target team. Identity hop: a v7 document was never
    // delegated and reads false. Also v8: inheritedShareDepth(Max), the file hop
    // state members inherit; resume-consumed, null reads as no files handed on.
    // v9: memberShares (the member-share ledger and its count). Resume-consumed: a
    // pod that drops it loses pending deliveries and resets the share cap. Not
    // folded into v8, although no release has v8 either: v8 builds without the
    // field are deployed from main, and only a higher version makes them refuse.
    // MemberShare's hop fields are part of v9: no v9 build without them was
    // released.
    // Identity hop: a v8 document has none.
    // v10: a2aPeer. Resume-consumed: a pod that drops it re-saves a peer's
    // discussion unmarked, and the members it starts afterwards get the delegating
    // user's document library. Not folded into v9, although no release has v9
    // either: v9 builds without the field are deployed from main, and only a higher
    // version makes them refuse. Identity hop: a v9 document has no mark.
    // v11: emailApprovalGate. Resume-consumed: a pod that drops it re-saves a
    // gated discussion without its gate, and the member turns after the resume run
    // their calls ungated. Not folded into v10, although no release has v10 either:
    // v10 builds without the field are deployed from main, and only a higher
    // version makes them refuse. Not an identity hop: a v10 document has no gate,
    // and the discussion of a team cadence a mail started gets the fail-closed one.
    // v12: no new field; only a discussion that carries emailApprovalGate claims it
    // (requiredSchemaVersion), so v12 without a gate means the gate was lost. v11
    // cannot say that: builds from main stamped it on every new discussion. One
    // without a gate claims v11, not v10: v10 means that the hop above is still
    // due.
    // v13: originGroupConversationId. Resume-consumed: a pod that drops it re-saves
    // a nested or delegated discussion without the link to the discussion it came
    // from, and its members are then judged without that discussion's human
    // members. Also v13 (same release): followUpDepth, the check-back chain a
    // discussion was started in; a pod that drops it lets the members start the
    // count again. Only a discussion that carries one of the two claims the
    // version (requiredSchemaVersion), so every other document stays readable by a
    // v12 build. Identity hop: an older document was started from none, by no
    // check-back.
    public static final int CURRENT_SCHEMA_VERSION = 13;
    /**
     * The version only a discussion started from another one
     * ({@link #getOriginGroupConversationId()}) or in a check-back chain
     * ({@link #getFollowUpDepth()}) claims.
     */
    public static final int ORIGIN_DISCUSSION_SCHEMA_VERSION = 13;
    /**
     * The version only a discussion with an email approval gate claims, so a
     * document at it without one has lost its gate ({@link #hasLostEmailGate()}). A
     * later version that ungated documents claim too needs another mark for that.
     */
    public static final int EMAIL_GATE_SCHEMA_VERSION = 12;
    /**
     * The version of a discussion without an email approval gate. A later bump that
     * concerns every document raises this one too.
     */
    public static final int UNGATED_SCHEMA_VERSION = 11;
    /**
     * The version a stored document claims when its JSON carries no
     * {@code schemaVersion} key — i.e. it was written before F6 existed, which is
     * every pre-F6 production document. Jackson runs the no-arg constructor and
     * leaves the field initialiser standing either way, so the initialiser cannot
     * distinguish "absent" from "current": it MUST be this legacy floor, and the
     * single creation point ({@code GroupConversationService}) stamps
     * {@link #requiredSchemaVersion()} explicitly. Initialising the field to
     * CURRENT instead made key-less documents claim the current version and
     * {@code prepareForResume}'s ladder run zero iterations on exactly the
     * documents it exists for.
     */
    public static final int LEGACY_SCHEMA_VERSION = 1;

    /**
     * Speaker id prefix of a reviewer's transcript entry (a SYNTHESIS edit made
     * while approving a phase); the reviewer's id follows. Written by
     * {@code GroupReviewEditor} and read back by the GDPR export, which keeps the
     * subject's own edit as theirs.
     */
    public static final String REVIEWER_SPEAKER_PREFIX = "hitl:";
    /**
     * The shape this specific document was last written in. Checked before a
     * resume: newer than {@link #CURRENT_SCHEMA_VERSION} refuses (this deployment
     * predates the document), older runs registered migrations forward. A pause can
     * sit in storage for days — long enough for a deploy to land in between — so
     * this is the group side's document-shape guard, alongside the existing
     * per-resume config-drift check (bookmarked phase vs. current config) that
     * guards a different axis. See {@code GroupConversationSchemaMigrations}.
     */
    private int schemaVersion = LEGACY_SCHEMA_VERSION;
    private String id;
    private String groupId;
    private String userId;
    private GroupConversationState state;
    private String originalQuestion;
    /**
     * The question driving the CURRENT run's phases. Equals
     * {@link #originalQuestion} for the initial round; a continuation round sets it
     * to the follow-up question so an HITL resume re-runs the remaining phases with
     * the right question. Kept separate from {@code originalQuestion} (which the UI
     * renders as the conversation title) so continuations don't rewrite that title.
     * {@code null} on legacy documents — resume falls back to
     * {@code originalQuestion}.
     */
    private String resumeQuestion;
    private List<TranscriptEntry> transcript = Collections.synchronizedList(new ArrayList<>());
    private Map<String, String> memberConversationIds = new ConcurrentHashMap<>();
    /**
     * Maps agentId → displayName for all group members. Populated at discussion
     * start.
     */
    // ConcurrentHashMap for the same reason the three lists below are
    // copy-on-write: Jackson walks this map unguarded on every persist, and
    // RecruitAgentTool now writes it from a member-turn thread. A plain
    // LinkedHashMap here re-opens the ConcurrentModificationException that
    // turns a successful discussion into a FAILED one.
    private Map<String, String> memberDisplayNames = new ConcurrentHashMap<>();
    /**
     * Per-conversation dollar-cost attribution (Wave 0, F5): attribution key → that
     * conversation's cumulative tracked cost. The invariant is <b>one key = one
     * conversation</b> (recording is by replacement, which is only idempotent under
     * that reading), so keys are NOT uniformly agent ids: an ordinary member's key
     * is its agentId, a separate-conversation turn uses its conversation key (I2's
     * {@code __convergence_judge}, I4's {@code __dissent__*}), and a nested GROUP
     * member's children are keyed {@code agentId:childConversationId} — each turn
     * of a GROUP member is a fresh child discussion, and a per-agent key would
     * replace child N−1's whole spend with child N's. Consumers wanting a member's
     * total must sum matching keys; {@link #totalCost} is always the sum of
     * everything. Thread-safe: PARALLEL phases accumulate from multiple member
     * turns concurrently.
     */
    private Map<String, Double> memberCosts = new ConcurrentHashMap<>();
    /**
     * Sum of {@link #memberCosts}, recomputed by {@code GroupCostLedger} on every
     * update.
     */
    // volatile: written under memberCosts' monitor by parallel member turns, but
    // read
    // unsynchronized by enforceCeiling/wouldExceedCeiling on the orchestrator
    // thread.
    // Without it there is no happens-before edge, so a ceiling can silently fail to
    // fire after a PARALLEL batch — and a non-volatile 64-bit read may tear (JLS
    // 17.7).
    private volatile double totalCost;
    private int currentPhaseIndex;
    private String currentPhaseName;
    private String synthesizedAnswer;
    /**
     * Typed outcome of the discussion (Wave 0, F3) — verdict, vote, agreement or
     * award. {@code null} until a decision-producing feature (I3 verdicts, I11
     * agreements, I14 votes, I18 awards) sets it, so it stays {@code null} for a
     * discussion where none of those ran. {@link #synthesizedAnswer} is always
     * prose; {@code decision} is the structured form of a conclusion when one of
     * those features ran.
     */
    private DecisionRecord decision;
    /**
     * How the <em>latest</em> round ended (see {@link DiscussionOutcome}) — a
     * continued discussion reports its last round, not the discussion as a whole: a
     * round 3 that failed during an outage is {@code FAILED} here while the state
     * stays {@code COMPLETED} because round 1 answered. {@code null} while a round
     * runs, after a cancel, and on documents written before this field existed.
     */
    private DiscussionOutcome outcome;
    /**
     * A short stable code saying why {@link #outcome} is not {@code ANSWERED} — or,
     * next to {@code ANSWERED}, that the round was cut short on its way to its
     * answer ({@code TURN_LIMIT_REACHED}, {@code COST_CEILING_REACHED}). The codes
     * are listed in {@code DiscussionOutcomes}.
     */
    private String outcomeReason;
    /**
     * How many rounds ended {@code ANSWERED}. {@code null} on documents written
     * before it existed (see {@link #hasAnsweredRound()}); new discussions start at
     * 0. Decides whether a failed round ends the discussion (only if none
     * answered).
     */
    private Integer answeredRounds;
    /**
     * The turns a parent discussion had left when it ran this nested one as a GROUP
     * member's turn; the child runs under {@code min(own maxTurns, this)}.
     * {@code null} for a top-level discussion. Persisted like
     * {@link #inheritedCostCeiling}: it belongs to the run.
     */
    private Integer inheritedMaxTurns;
    /**
     * File-share hop state of the files {@code delegate_to_group} handed to this
     * discussion (and, passed on, its sub-groups): the hops they have travelled and
     * the ceiling they arrived with. Every member turn is given them, so a member's
     * share policy starts from them instead of from 0 under its own limit.
     * {@code null}: no files were handed on. Resume-consumed (schema 8).
     */
    private Integer inheritedShareDepth;
    private Integer inheritedShareDepthMax;
    /**
     * The running leg's turn counter and its current cap — runtime only, never
     * persisted. Lets a nested GROUP member's turn hand the parent's remaining
     * budget to its child and charge the child's turns back.
     */
    @JsonIgnore
    private transient AtomicInteger legTurnCounter;
    @JsonIgnore
    private transient volatile int legMaxTurns;
    /**
     * The negotiation's proposals + concession ledger (I11). {@code null} until the
     * first PROPOSAL/BARGAIN phase produces state; persisted with the document so a
     * pause/resume keeps the table as it stood.
     */
    private NegotiationState negotiation;
    /**
     * Cross-team handoff state of this discussion: the lineage a cadence stamped,
     * the per-run cap ledger and a bounded record of what was handed off.
     * {@code null} until something needs it; an old document reads as hop 0.
     */
    private HandoffRunState handoffState;
    private int depth;
    /**
     * True for a discussion a {@code delegate_to_group} call started: it runs at
     * depth &gt; 0 but has no parent discussion paying for it, so it is admitted
     * against, capped by and charged to its own team like a root discussion. A
     * GROUP member's nested discussion leaves this false and stays inside its
     * parent's budget.
     */
    private boolean delegated;
    /**
     * The origin taint ({@code TurnOrigin}: {@code email} or {@code feed}) of the
     * discussion, or {@code null}: a mail or a feed, or a turn one of them started,
     * started it. Every member conversation and nested discussion it starts
     * inherits it (email plan v3 §5.3). An old document reads as untainted.
     */
    private String origin;
    /**
     * The email approval gate ({@code EmailApprovalGate}, its sticky form) every
     * member turn and nested discussion runs under, or {@code null} for none: set
     * when the team cadence that started the discussion carries one, because a turn
     * a mail started added or edited it. Resume-consumed (schema 11; schema 12
     * marks the discussions that have it).
     */
    private Map<String, Object> emailApprovalGate;
    /**
     * Whether a conversation an A2A peer reached delegated this discussion: every
     * member conversation and nested discussion is then a peer's too, and gets no
     * document library. Resume-consumed (schema 10).
     */
    private boolean a2aPeer;
    /**
     * Whether the discussion was started, or continued, from work that runs with
     * the person's credentials withheld ({@code CallerTokenChainPolicy}): its
     * member turns then do too, also after a resume by somebody else. Without a
     * schema version of its own: a node of the version before it drops it with the
     * first write, for good, and the discussion is then judged by its group alone,
     * as before.
     */
    private boolean credentialsWithheld;
    /**
     * The discussion this one was started from: the parent of a nested sub-group's
     * discussion, or the discussion a {@code delegate_to_group} call came out of
     * (made by a member, or by a conversation a member handed work to). What this
     * discussion produces goes back there, so that discussion's HUMAN members count
     * among this one's audience ({@code DiscussionAudience}). {@code null}: started
     * from none — also every document stored before the field existed. Read on
     * every member turn and resume-consumed (schema 13).
     */
    private String originGroupConversationId;
    /**
     * Which check-back in a row ({@code schedule_followup}) the turn that started
     * this discussion was; every member turn carries it, so a member's own booking
     * counts on from it ({@code CheckBackChain}). {@code null}: no check-back led
     * here - also every document stored before the field existed. Resume-consumed
     * (schema 13).
     */
    private Integer followUpDepth;
    /** Current discussion round (1-based). Incremented by continueDiscussion(). */
    private int round = 1;

    /**
     * Index into {@link #transcript} where the CURRENT round's entries begin.
     * <p>
     * A continuation re-runs every phase from index 0 against a transcript that
     * still holds the previous round's entries, and a transcript entry carries no
     * round of its own — only a phase index, which repeats each round. So "the
     * latest SYNTHESIS" is ambiguous across rounds unless something marks where
     * this round started. Without it, a round whose synthesis produced nothing
     * (judge undeployed, timed out, abstained, or the cost ceiling fired) silently
     * adopted the PREVIOUS round's conclusion: the verdict, the dissents raised
     * against it, and the answer itself, all reported as this round's, for a
     * question this round never answered.
     * <p>
     * Zero for a first round, which is exactly "the whole transcript".
     */
    private int roundStartTranscriptIndex;

    public int getRoundStartTranscriptIndex() {
        return roundStartTranscriptIndex;
    }

    public void setRoundStartTranscriptIndex(int roundStartTranscriptIndex) {
        this.roundStartTranscriptIndex = roundStartTranscriptIndex;
    }

    /**
     * The phase list the CURRENT round actually runs (I12), persisted only once a
     * facilitator move diverges it from the config's phases — a CALL_VOTE insertion
     * or an EXTEND_PHASE repeat bump. {@code null} means the config is
     * authoritative, which is every discussion without a facilitator intervention.
     * <p>
     * Load-bearing across a pause: every resume path (approval, human turn, crash
     * recovery) must execute and drift-check against THIS list when it is set —
     * resolving the config's phases instead would mis-index the bookmark into a
     * list the pause was not taken against. Schema version 4 guards exactly that
     * (see {@link #CURRENT_SCHEMA_VERSION}). Cleared when a round completes: a
     * facilitator's insertions are one-off by design, so a continuation round
     * starts from the config again.
     */
    private List<AgentGroupConfiguration.DiscussionPhase> runtimePhases;

    /**
     * Executed non-CONTINUE facilitator moves so far (I12) — the counter
     * {@code FacilitatorConfig.maxMovesPerDiscussion} caps. Persisted so a
     * pause/resume cannot refill the budget. Rejected attempts never increment it.
     */
    private int facilitatorMoveCount;

    /**
     * EXTEND_PHASE count per phase index (I12), capped at 2 per phase. Keyed by the
     * phase's index rendered as a string (document maps key by string). Safe under
     * CALL_VOTE insertions: insertions land at {@code currentPhase + 1}, so an
     * index that already carries a count (current or earlier) never shifts, and
     * later phases have no counts yet. Cleared with {@link #runtimePhases} when the
     * round completes.
     */
    private Map<String, Integer> facilitatorExtensions = new ConcurrentHashMap<>();

    public List<AgentGroupConfiguration.DiscussionPhase> getRuntimePhases() {
        return runtimePhases;
    }

    public void setRuntimePhases(List<AgentGroupConfiguration.DiscussionPhase> runtimePhases) {
        this.runtimePhases = runtimePhases;
    }

    public int getFacilitatorMoveCount() {
        return facilitatorMoveCount;
    }

    public void setFacilitatorMoveCount(int facilitatorMoveCount) {
        this.facilitatorMoveCount = facilitatorMoveCount;
    }

    /**
     * Read-only view — mutation goes through {@link #recordFacilitatorExtension}
     * and {@link #clearFacilitatorExtensions}, so the caps cannot be edited behind
     * the conversation's back.
     */
    public Map<String, Integer> getFacilitatorExtensions() {
        return Collections.unmodifiableMap(facilitatorExtensions);
    }

    /** EXTEND_PHASE count for one phase index (I12). */
    public int facilitatorExtensionCount(int phaseIdx) {
        return facilitatorExtensions.getOrDefault(String.valueOf(phaseIdx), 0);
    }

    public void recordFacilitatorExtension(int phaseIdx) {
        facilitatorExtensions.merge(String.valueOf(phaseIdx), 1, Integer::sum);
    }

    public void clearFacilitatorExtensions() {
        facilitatorExtensions.clear();
    }

    public void setFacilitatorExtensions(Map<String, Integer> facilitatorExtensions) {
        this.facilitatorExtensions = facilitatorExtensions != null
                ? new ConcurrentHashMap<>(facilitatorExtensions)
                : new ConcurrentHashMap<>();
    }

    /**
     * Rolling summary of transcript entries {@code [0, summaryUpToIndex)} for
     * FULL-scope windowed rendering (I9), extended incrementally at phase
     * boundaries by {@code GroupContextBuilder.updateWindowSummary}. A derived view
     * only — the transcript itself is never modified. {@code null} until windowing
     * first summarizes; legacy documents deserialize to exactly that state and
     * simply start summarizing at the next boundary, so this is additive and needs
     * no {@code CURRENT_SCHEMA_VERSION} bump.
     */
    private String transcriptSummary;
    /** Exclusive raw-transcript index {@link #transcriptSummary} covers through. */
    private int summaryUpToIndex;
    /**
     * The ANONYMOUS-scope twin of {@link #transcriptSummary}, built from
     * "Anonymous"-labelled input so an ANONYMOUS phase's summary can never leak
     * attribution (no de-anonymization). Kept separately rather than reusing the
     * FULL summary, which contains real speaker names.
     */
    private String anonymousTranscriptSummary;
    /**
     * Exclusive raw-transcript index {@link #anonymousTranscriptSummary} covers
     * through.
     */
    private int anonymousSummaryUpToIndex;

    public String getTranscriptSummary() {
        return transcriptSummary;
    }

    public void setTranscriptSummary(String transcriptSummary) {
        this.transcriptSummary = transcriptSummary;
    }

    public int getSummaryUpToIndex() {
        return summaryUpToIndex;
    }

    public void setSummaryUpToIndex(int summaryUpToIndex) {
        this.summaryUpToIndex = summaryUpToIndex;
    }

    public String getAnonymousTranscriptSummary() {
        return anonymousTranscriptSummary;
    }

    public void setAnonymousTranscriptSummary(String anonymousTranscriptSummary) {
        this.anonymousTranscriptSummary = anonymousTranscriptSummary;
    }

    public int getAnonymousSummaryUpToIndex() {
        return anonymousSummaryUpToIndex;
    }

    public void setAnonymousSummaryUpToIndex(int anonymousSummaryUpToIndex) {
        this.anonymousSummaryUpToIndex = anonymousSummaryUpToIndex;
    }

    /**
     * agentId &rarr; that member's current one-line stance, for the overview
     * dashboard's "who thinks what" band. Recomputed at phase boundaries by
     * {@code StanceSummaryEngine}.
     * <p>
     * Derived state, not source of truth: every stance is reproducible from the
     * transcript, nothing in the discussion reads it back, and a resume that found
     * it empty would simply refill it at the next boundary. That is why its arrival
     * does <b>not</b> bump {@link #CURRENT_SCHEMA_VERSION} — the bump rule at the
     * top of this class is scoped to fields "resume-time logic depends on", and a
     * display projection is the case that rule excludes. An older pod re-saving one
     * of these documents drops the stances and loses nothing but a cache.
     */
    private Map<String, MemberStance> memberStances = new ConcurrentHashMap<>();

    /**
     * Read-only view, mirroring {@link #getMemberDisplayNames()} — write through
     * {@link #putMemberStance}.
     * <p>
     * A live unmodifiable <em>view</em> rather than a copy: the backing map is
     * concurrent, so iterating the view is safe, and a snapshot would let a caller
     * that held it read stale stances without any hint that it had.
     */
    public Map<String, MemberStance> getMemberStances() {
        return Collections.unmodifiableMap(memberStances);
    }

    public void setMemberStances(Map<String, MemberStance> memberStances) {
        this.memberStances = memberStances == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(memberStances);
    }

    /**
     * Records one member's stance. The single write path, because
     * {@link #getMemberStances()} returns an unmodifiable view.
     */
    public void putMemberStance(String agentId, MemberStance stance) {
        if (agentId == null || stance == null) {
            return;
        }
        this.memberStances.put(agentId, stance);
    }

    /**
     * One member's current position in one line.
     *
     * @param text
     *            the stance, already trimmed to the configured maximum length
     * @param coveredContributions
     *            how many of THIS member's own stance-bearing entries the stance
     *            reflects. A boundary skips a member whose stored stance already
     *            covers all of them, which is the difference between one summarizer
     *            call per member per discussion and one per member per phase.
     *            <p>
     *            Deliberately not the transcript length: keyed to that, any member
     *            speaking invalidated every member's stance, so a six-member
     *            discussion paid for six calls at every boundary and "a member who
     *            stayed silent costs nothing" was never true
     * @param llmGenerated
     *            {@code true} when a configured summarizer wrote it, {@code false}
     *            when it is lead-sentence extraction. Surfaced to the UI because an
     *            extracted line is the member's own words and a generated one is a
     *            paraphrase — presenting a paraphrase as a quote would be a
     *            misattribution
     * @param updated
     *            when it was computed
     */
    public record MemberStance(String text, int coveredContributions, boolean llmGenerated, Instant updated) {
    }
    private SharedTaskList taskList;
    /** Agents dynamically added during the discussion (recruited or created). */
    private List<AgentGroupConfiguration.GroupMember> dynamicMembers = new CopyOnWriteArrayList<>();
    /** Agent IDs created during this discussion (for lifecycle cleanup). */
    // CopyOnWriteArrayList, not synchronizedList: these three are iterated without
    // a monitor by Jackson every time the loop persists the whole document, and by
    // cleanup on teardown, while member turns and the recruit/task tools append to
    // them. synchronizedList makes each add atomic but does NOT make unguarded
    // iteration safe — a concurrent add throws ConcurrentModificationException out
    // of conversationStore.update, which executeDiscussion's catch-all converts
    // into a FAILED discussion. All three are small (agent ids, roster additions)
    // and append-mostly, so copy-on-write's per-write copy is the right trade;
    // the transcript deliberately stays synchronizedList because it grows large
    // enough that copying on every entry would be quadratic.
    private List<String> createdAgentIds = new CopyOnWriteArrayList<>();

    /**
     * Agents recruited into this discussion at runtime (I7).
     * <p>
     * Deliberately NOT merged into {@link #createdAgentIds}: that list drives
     * {@code cleanupEphemeralAgents}, which undeploys what the discussion created.
     * A recruit is a pre-existing agent this discussion borrowed, so undeploying it
     * would take it away from every other conversation using it. Two lists because
     * they mean two different things at teardown.
     */
    private List<String> recruitedAgentIds = new CopyOnWriteArrayList<>();

    /**
     * Member ids that were asked for a human member's turn in this discussion —
     * recorded when the discussion pauses for one ({@link #setPendingHumanInput})
     * or skips one ({@link #recordHumanMember}). A transcript entry does not carry
     * its speaker's member type, and a human turn can be written with any entry
     * type, so this is what lets a GDPR export mask a person's entries even after a
     * continuation, run under a configuration that changed since, has started a
     * member conversation for the same id. Copy-on-write for the reason the agent
     * lists above are.
     * <p>
     * {@code null} means <em>no record</em>: a document written before the field
     * existed, whose human turns were never recorded. It stays null — recording
     * into it later would make a partial history look complete — and the export
     * then trusts no agent evidence for that discussion. A discussion created from
     * now on starts with an empty list ({@link #startHumanMemberRecord}), which the
     * persisted JSON keeps as {@code []} (only null is omitted), so an empty record
     * and a missing one stay distinguishable on MongoDB and PostgreSQL alike.
     */
    private List<String> humanMemberIds;
    /** Agent IDs explicitly retained by the creating agent (skip cleanup). */
    private Set<String> retainedAgentIds = ConcurrentHashMap.newKeySet();
    /**
     * Agent IDs torn down during this discussion — a tombstone, not a log.
     * <p>
     * {@code propagateDynamicAgentTracking} folds each member turn's
     * {@code dynamic:created_agent_ids} snapshot into {@link #createdAgentIds}, and
     * those snapshots are per-member and can arrive stale: member B's turn can
     * carry a created list that still names an agent member A tore down between the
     * two. Without a tombstone the id is simply re-added, so it keeps occupying a
     * {@code maxCreatedAgentsPerDiscussion} slot and terminal cleanup keeps
     * retrying its deletion. This set is consulted on every merge, so a teardown is
     * final regardless of which order the snapshots land in.
     */
    private Set<String> tornDownAgentIds = ConcurrentHashMap.newKeySet();
    private int pausedAtPhaseIndex = -1;
    private int pausedTurnCount = 0;
    /**
     * Transcript index where the PAUSED repeat's entries begin (I6), or {@code -1}.
     * A human turn pauses MID-repeat, after other speakers already appended this
     * repeat's entries — the resumed leg recomputing "size at top of repeat" would
     * slice only what came AFTER the pause, so the convergence check (and every
     * later consumer of the repeat slice) silently loses the pre-pause
     * contributions. Persisted with the pause, consumed exactly once with the
     * speaker bookmark. {@code -1} on legacy documents keeps the old recompute.
     */
    private int pausedRepeatSliceBase = -1;

    public int getPausedRepeatSliceBase() {
        return pausedRepeatSliceBase;
    }

    public void setPausedRepeatSliceBase(int pausedRepeatSliceBase) {
        this.pausedRepeatSliceBase = pausedRepeatSliceBase;
    }
    private String pausedPhaseName;
    private Instant pausedAt;
    private String pauseId;
    private HitlPauseType hitlPauseType;
    /** Human-readable reason for the pause (from HITL gate). */
    private String hitlPauseReason;
    /**
     * Where inside a SEQUENTIAL phase's speaker list a pause landed (Wave 0, F2).
     * {@code null} for {@code PHASE} and {@code TASK} pauses, which land at a
     * phase/task boundary, never mid-speaker-list. I6's HUMAN_TURN pauses are the
     * producer: they pause ON a specific speaker within a running phase; see
     * {@link ResumePoint}'s own Javadoc (and its {@code HUMAN_TURN_PARALLEL}
     * carve-out) for the resume semantics.
     */
    private ResumePoint resumePoint;
    /**
     * The human member's turn an {@code AWAITING_HUMAN_INPUT} pause is waiting on
     * (I6). Non-null exactly while the state is AWAITING_HUMAN_INPUT.
     */
    private PendingHumanInput pendingHumanInput;
    /** Timeout policy copied from config at pause time (Phase 6d). */
    private HitlTimeoutPolicy hitlTimeoutPolicy;
    /**
     * Approval timeout duration (ISO-8601) copied from config at pause time (Phase
     * 6d).
     */
    private String hitlApprovalTimeout;
    /**
     * The approval-card context rendered once when the current pause was committed
     * ({@code hitlConfig.approvalContext}); {@code null} when none is configured.
     * Display only: nothing resume-time depends on it, so it does <b>not</b> bump
     * {@link #CURRENT_SCHEMA_VERSION} — an older pod re-saving the document drops
     * it and loses nothing but the card text. Cleared with the pause bookmark.
     */
    private RenderedApprovalContext hitlApprovalContext;
    /**
     * Fingerprint of the task state at the previous TASK-granularity pause (#4). A
     * resume that re-pauses at the SAME phase with an identical fingerprint made no
     * progress — the discussion is failed instead of re-pausing, guaranteeing
     * termination of the pause→approve→pause loop. Null until the first TASK pause;
     * cleared on successful completion.
     */
    private String hitlLastPauseFingerprint;
    /**
     * I1: the cost ceiling fired under {@code SYNTHESIZE_NOW} in this round, so
     * only SYNTHESIS phases still run. Persisted because a synthesis phase that
     * requires approval pauses the run: the resumed leg must keep skipping the
     * remaining work phases (and their approval gates) instead of starting over
     * with the skip-ahead off. Cleared on completion and at a round's start.
     */
    private boolean costCeilingSkipAhead;
    private Instant created;
    private Instant lastModified;

    /**
     * Transient reference to the group's dynamic agent configuration. Set by
     * {@code GroupConversationService.executeDiscussion()} at the start of a
     * discussion so that {@code executeAgentTurn()} can pass it to member agents
     * via context. Never persisted to MongoDB or serialized to REST.
     */
    @JsonIgnore
    private transient AgentGroupConfiguration.DynamicAgentConfig dynamicAgentConfig;

    /**
     * Transient: the group configuration the running leg executes, as the group
     * store returned it. Set by
     * {@code GroupConversationService.executeDiscussion()} (and by a tie-break
     * resume before its moderator turn), because a leg keeps executing the
     * configuration it loaded whatever is saved meanwhile, and
     * {@code CallerTokenChainPolicy} has to judge the version a member turn really
     * runs. {@code null} outside a leg. Never persisted or serialized.
     */
    @JsonIgnore
    private transient volatile AgentGroupConfiguration governingConfig;

    /**
     * Transient attachments for this discussion. Set at fan-out by
     * {@code GroupConversationService} — inline files are materialized into the
     * blob store (owned by this group conversation) and each member conversation is
     * granted access. Not persisted to the transcript document; the blobs live in
     * {@code IAttachmentStore} bound to this conversation's id.
     */
    @JsonIgnore
    private transient List<Attachment> attachments;

    /**
     * The stored files of {@link #attachments}, in order, each with the part a
     * member is sent ({@code pages}, {@code unit}, {@code split}; none for a whole
     * file). Persisted, unlike the list itself, so that a discussion resumed after
     * a HITL pause rebuilds the same files and the same parts: the files it was
     * passed by reference as well as its own uploads, and a part never as the whole
     * file. URL attachments are not listed and are not rebuilt. {@code null} — a
     * document written before the field — rebuilds only the files the discussion
     * owns, as before.
     */
    private List<AttachmentSelector> attachmentSelectors;

    /**
     * The files members shared with this discussion through {@code shareWithGroup}
     * (WP 3.4), in the order they were shared, each with the member conversations
     * it has been delivered to. One list serves the per-discussion cap (its size),
     * the duplicate check and delivery: a member started before a file was shared
     * is given it on its next turn, and only once. Each file is also appended to
     * {@link #attachments} and {@link #attachmentSelectors}, so a member that
     * starts later, or a resumed leg, gets it like any other discussion file.
     * <p>
     * Written only on the live instance, under its monitor, and persisted by the
     * loop's own running-discussion write, like the task list. It requires schema
     * version 9: a pod that does not know it would re-save a paused document
     * without it, losing the pending deliveries and the share count, so the bump
     * makes such a pod refuse the document. The files themselves stay in
     * {@link #attachmentSelectors}, so members that start later would still get
     * them. {@code null} or empty: nothing was shared.
     */
    private List<MemberShare> memberShares;

    /**
     * Set by a phase executor (I1) when a turn/wave observes
     * {@code getTotalCost() > protocol.maxCostPerDiscussion()}, naming the policy
     * that fired. Read back by {@code executeDiscussion}'s own phase loop right
     * after the phase-execution call returns, then cleared — a same-leg, read-once
     * signal, exactly like {@link #resumePoint}, not a persisted fact about the
     * discussion. {@code null} means no ceiling has fired (the common case, and the
     * only possible value while {@code maxCostPerDiscussion} is unset).
     */
    @JsonIgnore
    private transient AgentGroupConfiguration.ProtocolConfig.CostPolicy costCeilingOutcome;

    /**
     * One accepted artifact write (I17), queued by the artifact tools on the LIVE
     * instance and drained by {@code MemberTurnExecutor} after the turn to fire the
     * {@code artifact_updated} event. This indirection exists because tools have no
     * listener reference — {@code ToolAssemblyContext} carries none — while the
     * turn executor does. Transient and concurrent: PARALLEL phases run members
     * (and so their tools) concurrently.
     */
    public record ArtifactChange(String artifactId, String name, String type, long version, String editorAgentId,
            String status, boolean created) {
    }

    @JsonIgnore
    private final transient Queue<ArtifactChange> pendingArtifactChanges = new ConcurrentLinkedQueue<>();

    /**
     * Serializes the drain HANDOFF over {@link #pendingArtifactChanges}. The queue
     * itself is safe, but two PARALLEL turns ending together would split it between
     * their drains and could then publish v2's event before v1's. The mutex is held
     * only around the drain and the publisher flag — never across the listener
     * callbacks, so a slow SSE client cannot block other turns' end-of-turn drains.
     * See {@code MemberTurnExecutor#announceArtifactChanges}.
     */
    @JsonIgnore
    private final transient Object artifactAnnounceMutex = new Object();

    /** The monitor {@code MemberTurnExecutor} serializes announce passes on. */
    @JsonIgnore
    public Object artifactAnnounceMutex() {
        return artifactAnnounceMutex;
    }

    /**
     * Whether a thread is currently PUBLISHING drained artifact changes. Guarded by
     * {@link #artifactAnnounceMutex} (never read or written outside it) — this flag
     * is what lets the mutex be released during the listener callbacks themselves:
     * the active publisher keeps looping over late arrivals, and every other thread
     * hands off and leaves instead of blocking on a slow SSE client. Deliberately
     * not {@code isX}-named: runtime coordination state, invisible to Jackson.
     */
    private transient boolean artifactAnnouncePublishing;

    @JsonIgnore
    public boolean artifactAnnouncePublishing() {
        return artifactAnnouncePublishing;
    }

    @JsonIgnore
    public void artifactAnnouncePublishing(boolean publishing) {
        this.artifactAnnouncePublishing = publishing;
    }

    /** Queues an accepted artifact write for the turn executor to announce. */
    @JsonIgnore
    public void queueArtifactChange(ArtifactChange change) {
        if (change != null) {
            pendingArtifactChanges.add(change);
        }
    }

    /** Drains queued artifact writes — each drained exactly once. */
    @JsonIgnore
    public List<ArtifactChange> drainArtifactChanges() {
        List<ArtifactChange> drained = new ArrayList<>();
        ArtifactChange change;
        while ((change = pendingArtifactChanges.poll()) != null) {
            drained.add(change);
        }
        return drained;
    }

    /**
     * The discussion's shared artifacts (I17), populated at READ time by
     * {@code GroupConversationService.readGroupConversation} from the artifact
     * store — never persisted with this document (artifacts have their own
     * collection; see {@link SharedArtifact}). Serialized when populated so REST's
     * status payload and MCP's {@code read_group_conversation} both carry it;
     * {@code READ_ONLY} because a stored copy must never be trusted back. Mirrors
     * the {@code availableActions} idiom.
     */
    @JsonIgnore
    private transient List<SharedArtifact> artifacts;

    @JsonProperty(value = "artifacts", access = JsonProperty.Access.READ_ONLY)
    public List<SharedArtifact> getArtifacts() {
        return artifacts;
    }

    @JsonIgnore
    public void setArtifacts(List<SharedArtifact> artifacts) {
        this.artifacts = artifacts;
    }

    /**
     * A parent discussion's remaining cost budget at the moment it dispatched this
     * nested one (I1), or a cadence run's {@code maxCostPerRun} (I13), or
     * {@code null} for an unconstrained top-level discussion. The discussion runs
     * under {@code min(own configured ceiling, this)} — see
     * {@code GroupConversationService.effectiveCostCeiling}.
     * <p>
     * PERSISTED (final-review finding): this was transient, so every HITL
     * pause/resume re-read the document and silently DROPPED the ceiling — a
     * cadence discussion whose group config had no ceiling of its own resumed with
     * unlimited spend after one human approval. The ceiling is a property of the
     * RUN, and the run survives pauses.
     */
    private Double inheritedCostCeiling;

    /**
     * A leg of this discussion may run only while it holds its group lease
     * ({@code g.<id>}) in a cluster — never in the degraded, lease-free mode a NATS
     * outage otherwise allows. Set for team cadence runs: the cadence hands a run's
     * backlog tasks to the next run only once no leg of it is running, and the
     * lease is how another node tells. A leg that ran without it could still be
     * working after the lease service recovered and reported nobody holding it.
     * <p>
     * PERSISTED, like {@link #inheritedCostCeiling}: it is a property of the run,
     * and a resume after a HITL pause re-reads the document.
     *
     * @since 6.8.0
     */
    private boolean requiresGroupLease;

    /**
     * For a team cadence run: the team space ({@code team:<path>}) whose document
     * library the run may read, or {@code null} for none. Engine state: set once by
     * {@code TeamCadenceService} before the run starts, when the group is filed in
     * that space and the cadence's creator is an administrator or in that team as
     * far as the server knows then. The space and not a yes, so that a group filed
     * elsewhere while the run is paused does not take the answer with it. It says
     * nothing else about the creator's teams, since the discussion is returned to
     * its owner by the API.
     * <p>
     * PERSISTED, like {@link #requiresGroupLease}: a run goes on after a phase was
     * approved, from the stored document. No schema version of its own: a pod that
     * drops the field makes the rest of the run go without team documents.
     *
     * @since 6.8.0
     */
    private String cadenceLibrarySpace;

    /**
     * The state a {@link GroupConversationState#CLOSED CLOSED} discussion was in
     * when it was closed — one of the ended states close accepts — or {@code null}
     * for any other state and for a document closed before this was recorded.
     * Written in the same conditional write that sets {@code CLOSED}.
     * <p>
     * A team cadence run that an operator closes before its claim is settled is
     * written back from this: {@code CLOSED} alone does not say whether the run
     * completed (its verified and approved tasks stay done) or failed (they return
     * to the backlog by the stopped-run rule).
     *
     * @since 6.8.0
     */
    private GroupConversationState closedFromState;

    /**
     * What this root discussion has charged to its team's monthly budget and the
     * ceiling that follows (F6); {@code null} for nested children (their parent
     * pays) and for documents written before the feature. Persisted for the same
     * reason as {@link #inheritedCostCeiling}: it belongs to the run, which
     * survives pauses.
     */
    private TeamBudgetState teamBudgetState;

    /**
     * A single entry in the discussion transcript. Each entry records one agent's
     * contribution during a specific phase.
     *
     * @param speakerAgentId
     *            the agent that produced this entry
     * @param speakerDisplayName
     *            human-readable name
     * @param content
     *            the agent's response text
     * @param phaseIndex
     *            which phase produced this (0-indexed)
     * @param phaseName
     *            human-readable phase name, e.g. "Peer Critique"
     * @param type
     *            entry classification
     * @param timestamp
     *            when the entry was created
     * @param errorReason
     *            error detail if type is ERROR or SKIPPED
     * @param targetAgentId
     *            who this entry addresses (for CRITIQUE), null if broadcast
     * @param signature
     *            Base64-encoded signature if the agent has
     *            {@code signInterAgentMessages=true}, null otherwise
     * @param signatureNonce
     *            UUID nonce for replay protection (null if unsigned)
     * @param signatureTimestampMs
     *            epoch milliseconds when the envelope was signed (null if unsigned)
     * @param signatureKeyVersion
     *            version of the signing key used (null if unsigned)
     * @param signatureRound
     *            the discussion round ({@link GroupConversation#getRound()}) the
     *            signature binds the entry to (null if unsigned)
     * @param outcome
     *            how the turn that produced this entry ended — see
     *            {@link TurnOutcome}. Never null once constructed: an entry stored
     *            before this field existed (or built through one of the shorter
     *            constructors) gets {@link TurnOutcome#derivedFrom its type's}
     *            reading. Only an {@link TurnOutcome#ANSWERED} entry carries
     *            content: any other outcome forces {@code content} to null, so no
     *            reader of the transcript can quote a failed turn as something the
     *            member said.
     */
    public record TranscriptEntry(String speakerAgentId, String speakerDisplayName, String content, int phaseIndex, String phaseName,
            TranscriptEntryType type, Instant timestamp, String errorReason, String targetAgentId, String signature,
            String signatureNonce, Long signatureTimestampMs, Integer signatureKeyVersion, Integer signatureRound,
            TurnOutcome outcome) {

        public TranscriptEntry {
            if (outcome == null) {
                // A failed turn stored before outcomes existed carried this text as its
                // "answer"; it reads as what it was.
                outcome = LEGACY_FAILURE_PLACEHOLDER.equals(content) ? TurnOutcome.FAILED : TurnOutcome.derivedFrom(type);
            }
            if (outcome != TurnOutcome.ANSWERED) {
                content = null;
            }
        }

        /**
         * Constructor without the outcome: it is derived from the type (see
         * {@link TurnOutcome#derivedFrom}).
         */
        public TranscriptEntry(String speakerAgentId, String speakerDisplayName, String content, int phaseIndex, String phaseName,
                TranscriptEntryType type, Instant timestamp, String errorReason, String targetAgentId, String signature,
                String signatureNonce, Long signatureTimestampMs, Integer signatureKeyVersion, Integer signatureRound) {
            this(speakerAgentId, speakerDisplayName, content, phaseIndex, phaseName, type, timestamp, errorReason, targetAgentId,
                    signature, signatureNonce, signatureTimestampMs, signatureKeyVersion, signatureRound, null);
        }

        /**
         * An entry for a member turn that produced no answer: no content, the given
         * outcome, and a short stable {@code reason} (never provider or driver text —
         * that belongs in the server log).
         */
        public static TranscriptEntry notAnswered(String speakerAgentId, String speakerDisplayName, int phaseIndex, String phaseName,
                                                  TranscriptEntryType type, TurnOutcome outcome, String reason, String targetAgentId) {
            return new TranscriptEntry(speakerAgentId, speakerDisplayName, null, phaseIndex, phaseName, type, Instant.now(), reason,
                    targetAgentId, null, null, null, null, null, outcome);
        }

        /**
         * Whether this entry is a usable contribution: the turn
         * {@link TurnOutcome#ANSWERED answered} and left content. An abstention is
         * answered but has no content, so it is not one.
         */
        public boolean answered() {
            return outcome == TurnOutcome.ANSWERED && content != null;
        }

        /**
         * Backward-compatible constructor without any signature fields.
         */
        public TranscriptEntry(String speakerAgentId, String speakerDisplayName, String content, int phaseIndex, String phaseName,
                TranscriptEntryType type, Instant timestamp, String errorReason, String targetAgentId) {
            this(speakerAgentId, speakerDisplayName, content, phaseIndex, phaseName,
                    type, timestamp, errorReason, targetAgentId, null, null, null, null, null);
        }

        /**
         * Backward-compatible constructor with signature only (no envelope data).
         */
        public TranscriptEntry(String speakerAgentId, String speakerDisplayName, String content, int phaseIndex, String phaseName,
                TranscriptEntryType type, Instant timestamp, String errorReason, String targetAgentId, String signature) {
            this(speakerAgentId, speakerDisplayName, content, phaseIndex, phaseName,
                    type, timestamp, errorReason, targetAgentId, signature, null, null, null, null);
        }

        /**
         * Check whether this entry has full envelope data (signature + nonce +
         * timestamp) suitable for cryptographic verification.
         */
        public boolean hasEnvelopeData() {
            return signature != null && signatureNonce != null && signatureTimestampMs != null;
        }
    }

    /**
     * How a member turn ended — the value every consumer of the transcript checks
     * before treating an entry as a position (a peer's prompt, a vote, a stance,
     * the convergence judge, the synthesized answer). Only {@link #ANSWERED}
     * entries carry content.
     */
    public enum TurnOutcome {
        /** The member answered (an abstention is an answer too: it has no content). */
        ANSWERED,
        /**
         * The turn did not run by design: the agent is not deployed, a HUMAN member in
         * an automated sub-round, a member pause the group cannot honour, the turn or
         * depth limit.
         */
        SKIPPED,
        /**
         * The turn ran and failed: the provider or pipeline failed (the member's
         * conversation ended in ERROR without output), an exception, a nested
         * discussion without an answer. Counts against {@code protocol.onAgentFailure}.
         */
        FAILED,
        /** The turn ran out of {@code protocol.agentTimeoutSeconds}. */
        TIMED_OUT;

        /**
         * The reading of an entry that carries no outcome — stored before this field
         * existed, or built without one: {@code SKIPPED} entries were skipped,
         * {@code ERROR} entries failed, everything else answered.
         */
        public static TurnOutcome derivedFrom(TranscriptEntryType type) {
            if (type == TranscriptEntryType.SKIPPED) {
                return SKIPPED;
            }
            if (type == TranscriptEntryType.ERROR) {
                return FAILED;
            }
            return ANSWERED;
        }
    }

    /**
     * How a discussion round ended, next to its {@link GroupConversationState}: a
     * {@code COMPLETED} discussion is not necessarily an answered one. {@code null}
     * on documents written before this field existed, and while a round runs, is
     * paused or was cancelled.
     */
    public enum DiscussionOutcome {
        /** The round produced its answer (a synthesis, or a decision record). */
        ANSWERED,
        /**
         * The round ran to its end without an answer — the synthesis failed or never
         * ran (turn limit, cost ceiling). State stays {@code COMPLETED}; the reason
         * says why.
         */
        NO_ANSWER,
        /**
         * Member turns failed and nobody answered, or the run failed with an error, a
         * gate timed out. State is {@code FAILED} when no round of the discussion ever
         * answered; a later round that fails leaves it {@code COMPLETED}, so it can be
         * continued.
         */
        FAILED
    }

    public enum TranscriptEntryType {
        QUESTION, OPINION, CRITIQUE, REVISION, CHALLENGE, DEFENSE, ARGUMENT, REBUTTAL, SYNTHESIS, ERROR, SKIPPED,
        /** Task plan output from the PLAN phase. */
        PLAN,
        /** Task execution result from the EXECUTE phase. */
        TASK_RESULT,
        /** Verification assessment from the VERIFY phase. */
        VERIFICATION,
        /** User-to-member or member-to-user follow-up exchange between rounds. */
        FOLLOW_UP,
        /**
         * A speaker declined to add anything new this round (I4). Peer-hidden — see
         * {@code GroupContextBuilder#filterByScope}'s visibility matrix (Wave 0, F4).
         */
        ABSTAINED,
        /**
         * A member's recorded disagreement with a synthesis (I4). Peer-visible.
         */
        DISSENT,
        /**
         * A convergence judge's agreement-score result (I2). Peer-hidden.
         */
        CONVERGENCE,
        /**
         * A facilitator's bounded intervention (I12). Peer-hidden.
         */
        FACILITATION,
        /**
         * A cast ballot (I14). Peer-hidden while its own phase is still running (blind
         * ballot); visible once that phase completes.
         */
        VOTE,
        /**
         * A negotiation offer (I11). Peer-visible.
         */
        PROPOSAL,
        /**
         * A negotiation counter-offer or concession (I11). Peer-visible.
         */
        BARGAIN,
        /**
         * A human group member's contribution (I6). Peer-visible.
         */
        HUMAN_INPUT,
        /**
         * Retrospective phase output, feeding group memory (I8). Peer-visible.
         */
        RETRO,
        /**
         * A bid for a task assignment (I18). Peer-hidden while its own phase is still
         * running (blind bid); visible once that phase completes.
         */
        BID
    }

    /**
     * A pause landing inside a running SEQUENTIAL phase's speaker list, rather than
     * at a phase boundary (Wave 0, F2). Lets a resume skip the speakers that
     * already ran before the pause instead of re-running the whole phase.
     * <p>
     * <b>PARALLEL phases never produce one of these.</b> A parallel phase fans
     * every speaker out at once and joins at the end; there is no "speaker N of the
     * batch already ran, N+1 didn't" state to bookmark — a parallel resume always
     * re-runs the entire fan-out from the paused snapshot. That is idempotent by
     * design (each member turn is independent and the results only join once, at
     * the end), so re-running members that "already" produced a transcript entry
     * before the pause is not a correctness problem the way it would be for a
     * stateful sequential turn order — it is simply redundant LLM calls, which a
     * future optimization could avoid but this feature does not need to.
     *
     * @param phaseIdx
     *            the phase this pause happened inside — matched against
     *            {@code executeDiscussion}'s current phase before the speaker
     *            offset is honored, so a resume of a <em>different</em> phase (or
     *            of a discussion whose phase list changed underneath it) never
     *            misapplies a stale offset
     * @param repeatIdx
     *            which repeat of that phase (phases with {@code repeats() > 1}) the
     *            pause landed on. Only the repeat matching this value gets the
     *            {@code speakerIdx} offset — earlier repeats of the <em>same</em>
     *            phase are not skipped and replay from their own first speaker, the
     *            same way a phase-level ({@code
     *            HitlPauseType.TASK}) resume already replays a whole phase from its
     *            first speaker. A producer that pauses mid-repeat on a phase with
     *            {@code repeats() > 1} accepts that replay; a repeat-level start
     *            offset would avoid it but is outside this feature.
     * @param speakerIdx
     *            index into the phase's resolved speaker list of the speaker the
     *            pause landed on; on resume, speakers before this index are skipped
     *            rather than re-run
     * @param pauseKind
     *            which kind of mid-phase pause this bookmark records. For most
     *            kinds it is a pure observability tag (resume logic keys off this
     *            record's mere presence), with ONE exception:
     *            {@link #RESUME_KIND_HUMAN_TURN_PARALLEL} tells the resumed leg
     *            that {@code speakerIdx} indexes the phase's HUMAN-only sublist and
     *            that the agent fan-out already ran — the parallel executor then
     *            skips straight to the remaining human turns instead of re-running
     *            the fan-out (the sole carve-out from the "PARALLEL never honors a
     *            bookmark" rule above; see I6)
     */
    public record ResumePoint(int phaseIdx, int repeatIdx, int speakerIdx, String pauseKind) {
    }

    /** {@link ResumePoint#pauseKind()} of a sequential HUMAN member turn (I6). */
    public static final String RESUME_KIND_HUMAN_TURN = "HUMAN_TURN";

    /**
     * {@link ResumePoint#pauseKind()} of a HUMAN turn in a PARALLEL phase (I6):
     * {@code speakerIdx} indexes the phase's human-only sublist, and the resumed
     * leg must NOT re-run the agent fan-out.
     */
    public static final String RESUME_KIND_HUMAN_TURN_PARALLEL = "HUMAN_TURN_PARALLEL";

    /**
     * {@link ResumePoint#pauseKind()} of a tied vote waiting for its human decider
     * ({@code tiePolicy: HUMAN_DECIDES}). The bookmark names the finished VOTE
     * phase; the resolution resumes at the phase after it (or at the vote phase's
     * own approval gate), never inside it.
     */
    public static final String RESUME_KIND_TIE_BREAK = "TIE_BREAK";

    /**
     * The one turn a paused {@code AWAITING_HUMAN_INPUT} discussion is waiting on
     * (I6). Persisted with the document so the prompt survives a restart and the
     * approval/inbox surfaces can display exactly what the member was asked.
     *
     * @param memberId
     *            the HUMAN member's {@code agentId} — the human principal id;
     *            submissions must come from this principal (or an admin)
     * @param displayName
     *            the member's display name, for transcript attribution and UI
     * @param phaseIdx
     *            phase the turn belongs to (matches the {@link ResumePoint})
     * @param repeatIdx
     *            repeat of that phase
     * @param speakerIdx
     *            the member's index — into the phase's resolved speaker list for
     *            sequential turns, into the human-only sublist for parallel ones
     * @param entryType
     *            {@link TranscriptEntryType} name the submitted content is recorded
     *            as — captured at pause time so a config edit while paused cannot
     *            re-type the entry (a human OPINION is an OPINION)
     * @param renderedPrompt
     *            the phase input rendered for this member exactly as an agent would
     *            have received it — what the UI shows the human
     * @param onTimeout
     *            the group's {@code humanMemberConfig.onTimeout} policy name at
     *            pause time (SKIP_TURN or ABORT) — bookmarked so crash recovery
     *            re-arms the same policy the pause promised, config edits
     *            notwithstanding
     * @param requestedAt
     *            when the turn was requested
     * @param detail
     *            what kind of answer is asked for when it is not a plain speaking
     *            turn — a tie-break among options, or a task-force task.
     *            {@code null} (every document written before it existed) is a
     *            speaking turn or a facilitator escalation, as before
     */
    public record PendingHumanInput(String memberId, String displayName, int phaseIdx, int repeatIdx, int speakerIdx,
            String entryType, String renderedPrompt, String onTimeout, Instant requestedAt, HumanRequestDetail detail) {

        /** A plain speaking turn (no detail). */
        public PendingHumanInput(String memberId, String displayName, int phaseIdx, int repeatIdx, int speakerIdx,
                String entryType, String renderedPrompt, String onTimeout, Instant requestedAt) {
            this(memberId, displayName, phaseIdx, repeatIdx, speakerIdx, entryType, renderedPrompt, onTimeout, requestedAt, null);
        }
    }

    /**
     * The negotiation's working state (I11): open/superseded proposals and the
     * concession ledger. Persisted with the document — the ledger is the record,
     * quoted back into every bargaining turn (accountability is the anti-sycophancy
     * mechanism) and into the outcome.
     * <p>
     * Lists are copy-on-write for the same reason the roster lists are: Jackson
     * walks them unguarded on every persist while a turn may append.
     */
    public static class NegotiationState {

        private List<Proposal> proposals = new CopyOnWriteArrayList<>();
        private List<Concession> concessions = new CopyOnWriteArrayList<>();

        /**
         * Concessions parsed after the ledger reached its cap
         * ({@code negotiationConfig.maxLedgerConcessions}) and therefore not recorded.
         * Counted so the outcome can say the ledger is incomplete rather than present a
         * truncated one as the whole record. Additive: a document stored without it
         * reads as 0.
         */
        private int droppedConcessions;

        /**
         * Read-only view — all mutation goes through {@link #addProposal},
         * {@link #replaceProposal} and {@link #addConcession}, so the table cannot be
         * edited behind the state's back.
         */
        public List<Proposal> getProposals() {
            return Collections.unmodifiableList(proposals);
        }

        public void setProposals(List<Proposal> proposals) {
            this.proposals = proposals != null ? new CopyOnWriteArrayList<>(proposals) : new CopyOnWriteArrayList<>();
        }

        /** Read-only view — see {@link #getProposals}. */
        public List<Concession> getConcessions() {
            return Collections.unmodifiableList(concessions);
        }

        public void setConcessions(List<Concession> concessions) {
            this.concessions = concessions != null ? new CopyOnWriteArrayList<>(concessions) : new CopyOnWriteArrayList<>();
        }

        public void addProposal(Proposal proposal) {
            proposals.add(proposal);
        }

        /** In-place status/signature transition; a no-op if {@code oldOne} is gone. */
        public void replaceProposal(Proposal oldOne, Proposal newOne) {
            int idx = proposals.indexOf(oldOne);
            if (idx >= 0) {
                proposals.set(idx, newOne);
            }
        }

        public void addConcession(Concession concession) {
            concessions.add(concession);
        }

        public int getDroppedConcessions() {
            return droppedConcessions;
        }

        public void setDroppedConcessions(int droppedConcessions) {
            this.droppedConcessions = Math.max(0, droppedConcessions);
        }

        /** Records {@code count} concessions the full ledger could not take. */
        public void recordDroppedConcessions(int count) {
            if (count > 0) {
                droppedConcessions += count;
            }
        }
    }

    /**
     * One proposal on the negotiation table (I11).
     *
     * @param id
     *            stable id ("p1", "p2", …) — what a BARGAIN turn's {@code accept}
     *            names
     * @param byAgentId
     *            the proposer (implicitly the first acceptor of their own terms)
     * @param round
     *            the phase repeat the proposal was made in
     * @param terms
     *            the proposal's terms — a String in v1, deliberately untyped
     * @param status
     *            OPEN or SUPERSEDED (the proposer made a newer proposal or accepted
     *            another one); no code path sets any other status
     * @param acceptedBy
     *            agent ids that accepted these terms
     * @param acceptanceEntryIndices
     *            agentId → absolute transcript index of that agent's accepting
     *            entry. The signed transcript entries ARE the co-signatures — no
     *            new crypto; these indices are what the AGREEMENT decision quotes
     *            in {@code tally.signedAcceptances}
     */
    public record Proposal(String id, String byAgentId, int round, String terms, String status,
            List<String> acceptedBy, Map<String, Integer> acceptanceEntryIndices) {
    }

    /** Proposal status: still on the table. */
    public static final String PROPOSAL_OPEN = "OPEN";
    /** Proposal status: replaced by the proposer's own newer proposal. */
    public static final String PROPOSAL_SUPERSEDED = "SUPERSEDED";

    /**
     * One ledger line (I11): what an agent gave up, and what they received in
     * return — every concession must name its counterpart; that structure is what
     * stops sycophantic instant-agreement.
     */
    public record Concession(String byAgentId, int round, String gaveUp, String inReturnFor, String refProposalId) {
    }

    /**
     * What kind of conclusion a {@link DecisionRecord} represents (Wave 0, F3).
     */
    public enum DecisionType {
        /** A debate judged to a winner (I3). */
        VERDICT,
        /** A tallied ballot (I14). */
        VOTE,
        /** A negotiated compromise both sides accepted (I11). */
        AGREEMENT,
        /** A task/turn awarded by bid (I18). */
        AWARD,
        /** No structured decision was produced — prose-only conclusion. */
        NONE
    }

    /**
     * One member's recorded disagreement with a decision (Wave 0, F3).
     *
     * @param agentId
     *            the dissenting member
     * @param displayName
     *            human-readable name, for display without a roster lookup
     * @param position
     *            the member's own short statement of where they disagree
     */
    public record Dissent(String agentId, String displayName, String position) {
    }

    /**
     * Typed outcome of a discussion, or of one decision-producing phase within it
     * (Wave 0, F3). The conclusion every discussion produces is
     * {@link #synthesizedAnswer}, which is always prose — callers that want to
     * branch on a winner, a tally, or a vote count have to parse it. This is the
     * structured alternative, populated by whichever decision-producing feature ran
     * (I3 verdicts, I11 agreements, I14 votes, I18 awards); {@code null} until one
     * of those has run.
     * <p>
     * A parse failure in the producing feature's own judgment/tally step must never
     * fail the discussion — the convention each of those features follows is to
     * fall back to {@code type=NONE} with {@link #raw} set to the unparsed text,
     * rather than to leave {@link GroupConversation#getDecision()} {@code null} and
     * lose the source material.
     *
     * @param type
     *            what kind of decision this is
     * @param outcome
     *            human-readable one-liner summarizing the result, for display
     *            without interpreting {@link #tally}
     * @param winner
     *            the winning side/option/agent, if this decision has one;
     *            {@code null} for a tie, a non-competitive agreement, or
     *            {@code type=NONE}
     * @param tally
     *            nullable structured detail specific to {@link #type} — option to
     *            weight for {@code VOTE}, side to score for {@code VERDICT}, bidder
     *            to bid for {@code AWARD}
     * @param dissents
     *            members who disagreed with this decision; empty (never
     *            {@code null}) when nobody dissented or dissent-recording is off
     * @param method
     *            free-text tag naming the mechanism that produced this decision,
     *            e.g. {@code "debate-judgment"}, {@code "majority"},
     *            {@code "approval"}, {@code "negotiation"}, {@code "arbitration"},
     *            {@code "bid-award"} — not an enum, since new methods are expected
     *            to be added by later features without touching this record
     * @param decidedAtPhase
     *            name of the phase that produced this decision
     * @param raw
     *            the unparsed source text the producing feature judged/tallied,
     *            kept for audit even when {@link #type} is {@code NONE} because
     *            parsing failed
     */
    public record DecisionRecord(DecisionType type, String outcome, String winner, Map<String, Object> tally, List<Dissent> dissents,
            String method, String decidedAtPhase, String raw) {
    }

    public enum GroupConversationState {
        CREATED, IN_PROGRESS, SYNTHESIZING, COMPLETED, FAILED,
        /**
         * A human rejected the discussion's recommendation at a HITL gate.
         * <p>
         * Deliberately NOT {@link #FAILED}. A rejection is a recorded human decision
         * and the product's whole selling point; rendering it as "Failed" told the
         * operator the system had broken when in fact it had done exactly what it was
         * asked. Terminal, closeable, and treated as FAILED everywhere that asks "may
         * this still run?" — the difference is what it MEANS, not what it permits.
         * <p>
         * Documents written before this state existed carry {@link #FAILED} for a
         * rejection and are left alone: nothing in them distinguishes the two, so a
         * migration could only guess.
         */
        REJECTED,
        /** Discussion was cancelled before completion — HITL foundation (Phase 9b). */
        CANCELLED,
        /** Paused for human approval — HITL foundation (Phase 9b). */
        AWAITING_APPROVAL,
        /**
         * Paused because a HUMAN group member's turn is up (I6). Deliberately NOT
         * {@link #AWAITING_APPROVAL}: approval endpoints must never accept free text,
         * and an inbox must be able to tell "approve/reject this" from "you're up".
         * Resolved only by {@code submitHumanInput} (or its timeout policy) — never by
         * the approve/resume surface.
         */
        AWAITING_HUMAN_INPUT,
        /**
         * Terminal — member conversations ended, ephemeral agents cleaned up, no
         * further follow-ups.
         */
        CLOSED
    }

    public enum HitlPauseType {
        PHASE, TASK,
        /**
         * A HUMAN group member's turn (I6) — see
         * {@link GroupConversationState#AWAITING_HUMAN_INPUT}.
         */
        HUMAN_TURN
    }

    // --- Getters/Setters ---

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(int schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    /**
     * The lowest version this document may claim: what an older pod has to
     * understand to touch it without losing a field a resume reads.
     */
    public int requiredSchemaVersion() {
        if (originGroupConversationId != null || followUpDepth != null) {
            return ORIGIN_DISCUSSION_SCHEMA_VERSION;
        }
        return emailApprovalGate != null ? EMAIL_GATE_SCHEMA_VERSION : UNGATED_SCHEMA_VERSION;
    }

    /**
     * Whether an older pod re-saved this gated discussion and dropped its gate: it
     * keeps the version it read but not the field it does not know. Its members
     * would run ungated, so it must not go on. One saved at version 11 cannot be
     * told from a discussion that never had a gate, so it is not recognised.
     */
    public boolean hasLostEmailGate() {
        return schemaVersion == EMAIL_GATE_SCHEMA_VERSION && emailApprovalGate == null;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public GroupConversationState getState() {
        return state;
    }

    public void setState(GroupConversationState state) {
        this.state = state;
    }

    public String getOriginalQuestion() {
        return originalQuestion;
    }

    public void setOriginalQuestion(String originalQuestion) {
        this.originalQuestion = originalQuestion;
    }

    public String getResumeQuestion() {
        return resumeQuestion;
    }

    public void setResumeQuestion(String resumeQuestion) {
        this.resumeQuestion = resumeQuestion;
    }

    public List<TranscriptEntry> getTranscript() {
        return transcript;
    }

    public void setTranscript(List<TranscriptEntry> transcript) {
        this.transcript = transcript != null
                ? Collections.synchronizedList(new ArrayList<>(transcript))
                : Collections.synchronizedList(new ArrayList<>());
    }

    public Map<String, String> getMemberConversationIds() {
        return memberConversationIds;
    }

    public void setMemberConversationIds(Map<String, String> memberConversationIds) {
        this.memberConversationIds = memberConversationIds != null
                ? new ConcurrentHashMap<>(memberConversationIds)
                : new ConcurrentHashMap<>();
    }

    public Map<String, Double> getMemberCosts() {
        return memberCosts;
    }

    public void setMemberCosts(Map<String, Double> memberCosts) {
        this.memberCosts = memberCosts != null ? new ConcurrentHashMap<>(memberCosts) : new ConcurrentHashMap<>();
    }

    public double getTotalCost() {
        return totalCost;
    }

    public void setTotalCost(double totalCost) {
        this.totalCost = totalCost;
    }

    public int getCurrentPhaseIndex() {
        return currentPhaseIndex;
    }

    public void setCurrentPhaseIndex(int currentPhaseIndex) {
        this.currentPhaseIndex = currentPhaseIndex;
    }

    public String getCurrentPhaseName() {
        return currentPhaseName;
    }

    public void setCurrentPhaseName(String currentPhaseName) {
        this.currentPhaseName = currentPhaseName;
    }

    public String getSynthesizedAnswer() {
        return synthesizedAnswer;
    }

    public void setSynthesizedAnswer(String synthesizedAnswer) {
        // A discussion stored before outcomes existed may hold the old failure
        // placeholder as its answer; it never was one.
        this.synthesizedAnswer = LEGACY_FAILURE_PLACEHOLDER.equals(synthesizedAnswer) ? null : synthesizedAnswer;
    }

    /**
     * The text earlier versions stored in place of a member turn whose conversation
     * ended in ERROR without output ("K1" of the November 2026 review): signed and
     * kept as an OPINION/SYNTHESIS, quoted to peers and taken as the synthesized
     * answer. Recognised on read only — a stored entry carrying it without an
     * {@code outcome} reads as FAILED without content, a stored
     * {@code synthesizedAnswer} equal to it as no answer. Nothing writes it any
     * more.
     */
    private static final String LEGACY_FAILURE_PLACEHOLDER = "[Agent failed to produce output — conversation entered ERROR state]";

    public DecisionRecord getDecision() {
        return decision;
    }

    public void setDecision(DecisionRecord decision) {
        this.decision = decision;
    }

    public DiscussionOutcome getOutcome() {
        return outcome;
    }

    public void setOutcome(DiscussionOutcome outcome) {
        this.outcome = outcome;
    }

    public String getOutcomeReason() {
        return outcomeReason;
    }

    public void setOutcomeReason(String outcomeReason) {
        this.outcomeReason = outcomeReason;
    }

    public Integer getAnsweredRounds() {
        return answeredRounds;
    }

    public void setAnsweredRounds(Integer answeredRounds) {
        this.answeredRounds = answeredRounds;
    }

    /** Counts a round that ended {@code ANSWERED}. */
    public void markRoundAnswered() {
        answeredRounds = answeredRounds == null ? 1 : answeredRounds + 1;
    }

    /**
     * Pins the answer history of a document from before the count existed, from
     * what the record holds <em>now</em> — call it before a continuation clears the
     * previous round's answer and decision. A round-1 document shows its own answer
     * or none; one already continued cannot say, and stays unknown (see
     * {@link #hasAnsweredRound()}).
     */
    public void establishAnswerHistory() {
        if (answeredRounds != null) {
            return;
        }
        // a blank synthesis is no answer, as settle judges it
        boolean answerOnRecord = (synthesizedAnswer != null && !synthesizedAnswer.isBlank())
                || (decision != null && decision.type() != DecisionType.NONE);
        // (a dissent-only NONE record is no evidence either way: members may have
        // answered)
        if (answerOnRecord) {
            answeredRounds = 1;
        } else if (round <= 1 && !hasMemberContribution()) {
            // A missing synthesis is no proof by itself: a style without a synthesis
            // phase answers with its members' contributions, and the phases the round
            // ran are not on the record. Only a round nobody contributed to is pinned
            // at zero; one with contributions stays unknown.
            answeredRounds = 0;
        }
    }

    /**
     * The entry types a member's own answer is recorded as; with {@code ABSTAINED},
     * the same set {@code DiscussionOutcomes} counts.
     */
    private static final Set<TranscriptEntryType> CONTRIBUTION_TYPES = Set.of(TranscriptEntryType.OPINION,
            TranscriptEntryType.CRITIQUE, TranscriptEntryType.REVISION, TranscriptEntryType.CHALLENGE, TranscriptEntryType.DEFENSE,
            TranscriptEntryType.ARGUMENT, TranscriptEntryType.REBUTTAL, TranscriptEntryType.PLAN, TranscriptEntryType.TASK_RESULT,
            TranscriptEntryType.PROPOSAL, TranscriptEntryType.BARGAIN, TranscriptEntryType.VOTE, TranscriptEntryType.HUMAN_INPUT,
            TranscriptEntryType.RETRO, TranscriptEntryType.BID);

    private boolean hasMemberContribution() {
        synchronized (transcript) {
            // An abstention is a deliberate pass and carries no content.
            return transcript.stream().anyMatch(e -> e != null && e.speakerAgentId() != null
                    && ((e.type() == TranscriptEntryType.ABSTAINED && e.outcome() == TurnOutcome.ANSWERED)
                            || (CONTRIBUTION_TYPES.contains(e.type()) && e.answered() && !e.content().isBlank())));
        }
    }

    /**
     * Whether any round of this discussion ended with an answer. A document from
     * before the count existed and not pinned by {@link #establishAnswerHistory()}
     * has none recorded: a continued one ({@code round > 1}) is assumed to have
     * answered, as it was continuable.
     */
    public boolean hasAnsweredRound() {
        return answeredRounds != null ? answeredRounds > 0 : round > 1;
    }

    public Integer getInheritedShareDepth() {
        return inheritedShareDepth;
    }

    public void setInheritedShareDepth(Integer inheritedShareDepth) {
        this.inheritedShareDepth = inheritedShareDepth;
    }

    public Integer getInheritedShareDepthMax() {
        return inheritedShareDepthMax;
    }

    public void setInheritedShareDepthMax(Integer inheritedShareDepthMax) {
        this.inheritedShareDepthMax = inheritedShareDepthMax;
    }

    public Integer getInheritedMaxTurns() {
        return inheritedMaxTurns;
    }

    public void setInheritedMaxTurns(Integer inheritedMaxTurns) {
        this.inheritedMaxTurns = inheritedMaxTurns;
    }

    /** Binds the running leg's turn counter and its current cap (runtime only). */
    public void bindLegTurnBudget(AtomicInteger counter, int cap) {
        this.legTurnCounter = counter;
        this.legMaxTurns = cap;
    }

    /**
     * The turns the running leg has left under its current cap, or {@code null}
     * when no leg is bound.
     */
    public Integer remainingLegTurns() {
        var counter = legTurnCounter;
        return counter == null ? null : Math.max(0, legMaxTurns - counter.get());
    }

    /** The turns the running (or last) leg has counted; 0 when none is bound. */
    public int legTurnsUsed() {
        var counter = legTurnCounter;
        return counter == null ? 0 : counter.get();
    }

    /** Charges {@code turns} spent elsewhere (a nested discussion) to this leg. */
    public void chargeLegTurns(int turns) {
        var counter = legTurnCounter;
        if (counter != null && turns > 0) {
            counter.addAndGet(turns);
        }
    }

    /**
     * How many nested GROUP members of the running parallel batch share the leg's
     * remaining turns (runtime only); 1 outside a batch.
     */
    @JsonIgnore
    private transient int legNestedShares = 1;
    @JsonIgnore
    private final transient Object legClaimLock = new Object();

    /**
     * Sets how many nested members share the remaining turns (a parallel batch).
     */
    public void shareLegTurns(int shares) {
        synchronized (legClaimLock) {
            this.legNestedShares = Math.max(1, shares);
        }
    }

    /**
     * Reserves turns for a nested discussion: the leg's remaining turns, divided
     * among the nested members of a parallel batch that have not claimed yet — each
     * claim takes one share off, so the last unclaimed member receives what
     * remains. Counted at once, so siblings see what really remains. {@code null}
     * when no leg is bound.
     */
    public Integer claimLegTurns() {
        var counter = legTurnCounter;
        if (counter == null) {
            return null;
        }
        synchronized (legClaimLock) {
            while (true) {
                int used = counter.get();
                int remaining = legMaxTurns - used;
                if (remaining <= 0) {
                    return 0;
                }
                int claim = Math.max(1, remaining / legNestedShares);
                if (counter.compareAndSet(used, used + claim)) {
                    legNestedShares = Math.max(1, legNestedShares - 1);
                    return claim;
                }
            }
        }
    }

    /**
     * Settles a claim: the nested discussion used {@code used} of {@code claimed}.
     */
    public void settleLegTurns(int claimed, int used) {
        var counter = legTurnCounter;
        if (counter != null && used != claimed) {
            counter.addAndGet(used - claimed);
        }
    }

    public NegotiationState getNegotiation() {
        return negotiation;
    }

    public void setNegotiation(NegotiationState negotiation) {
        this.negotiation = negotiation;
    }

    public HandoffRunState getHandoffState() {
        return handoffState;
    }

    public void setHandoffState(HandoffRunState handoffState) {
        this.handoffState = handoffState;
    }

    /**
     * The handoff state, created on first use. Synchronized: PARALLEL members build
     * their tools at the same time, and two of them must share ONE ledger.
     */
    @JsonIgnore
    public synchronized HandoffRunState handoffStateOrCreate() {
        if (handoffState == null) {
            handoffState = new HandoffRunState();
        }
        return handoffState;
    }

    /** The negotiation state, created on first use (I11). */
    @JsonIgnore
    public NegotiationState negotiationState() {
        if (negotiation == null) {
            negotiation = new NegotiationState();
        }
        return negotiation;
    }

    public boolean isDelegated() {
        return delegated;
    }

    public void setDelegated(boolean delegated) {
        this.delegated = delegated;
    }

    /**
     * Whether this discussion is the root of its own team-budget accounting: a root
     * discussion or a delegated one, never a nested GROUP member's turn.
     */
    public boolean chargesTeamBudget() {
        return depth == 0 || delegated;
    }

    /**
     * Whether this discussion is a GROUP member's turn of another one. Such a turn
     * has no resume point: a pause in it is cancelled, so its facilitator cannot
     * escalate to a person. A delegated discussion keeps its pause. A record that
     * says nothing about its depth reads as 0, so not as such a turn.
     */
    public boolean runsAsMembersTurn() {
        return depth > 0 && !delegated;
    }

    public int getDepth() {
        return depth;
    }

    public void setDepth(int depth) {
        this.depth = depth;
    }

    public String getOrigin() {
        return origin;
    }

    /**
     * Adds the taint: a set value is never cleared, and {@code feed} never replaces
     * {@code email} (like {@code ConversationMemory#setOrigin}), so a caller that
     * passes {@code null} — an untainted follow-up, a stale copy — cannot untaint
     * the discussion.
     */
    public void setOrigin(String origin) {
        this.origin = TurnOrigin.sticky(this.origin, origin);
    }

    public Map<String, Object> getEmailApprovalGate() {
        return emailApprovalGate;
    }

    /** Sets the gate once: a set gate is never cleared, like {@link #setOrigin}. */
    public void setEmailApprovalGate(Map<String, Object> emailApprovalGate) {
        if (this.emailApprovalGate == null) {
            this.emailApprovalGate = emailApprovalGate;
        }
    }

    public boolean isA2aPeer() {
        return a2aPeer;
    }

    /** Sets the mark once: it is never cleared, like {@link #setOrigin}. */
    public void setA2aPeer(boolean a2aPeer) {
        this.a2aPeer = this.a2aPeer || a2aPeer;
    }

    public boolean isCredentialsWithheld() {
        return credentialsWithheld;
    }

    /** Sets the mark once: it is never cleared, like {@link #setOrigin}. */
    public void setCredentialsWithheld(boolean credentialsWithheld) {
        this.credentialsWithheld = this.credentialsWithheld || credentialsWithheld;
    }

    public Integer getFollowUpDepth() {
        return followUpDepth;
    }

    /** A depth below 1 reads as none. */
    public void setFollowUpDepth(Integer followUpDepth) {
        this.followUpDepth = followUpDepth == null || followUpDepth < 1 ? null : followUpDepth;
    }

    public String getOriginGroupConversationId() {
        return originGroupConversationId;
    }

    /** Blank reads as none. */
    public void setOriginGroupConversationId(String originGroupConversationId) {
        this.originGroupConversationId = originGroupConversationId == null || originGroupConversationId.isBlank()
                ? null
                : originGroupConversationId;
    }

    public int getRound() {
        return round;
    }

    public void setRound(int round) {
        this.round = round;
    }

    public Instant getCreated() {
        return created;
    }

    public void setCreated(Instant created) {
        this.created = created;
    }

    public Instant getLastModified() {
        return lastModified;
    }

    public void setLastModified(Instant lastModified) {
        this.lastModified = lastModified;
    }

    public SharedTaskList getTaskList() {
        return taskList;
    }

    public void setTaskList(SharedTaskList taskList) {
        this.taskList = taskList;
    }

    public List<AgentGroupConfiguration.GroupMember> getDynamicMembers() {
        return dynamicMembers;
    }

    public void setDynamicMembers(List<AgentGroupConfiguration.GroupMember> dynamicMembers) {
        this.dynamicMembers = dynamicMembers != null
                ? new CopyOnWriteArrayList<>(dynamicMembers)
                : new CopyOnWriteArrayList<>();
    }

    /**
     * Add a dynamically recruited or created member to the conversation.
     * Thread-safe.
     */
    public void addDynamicMember(AgentGroupConfiguration.GroupMember member) {
        dynamicMembers.add(member);
    }

    public List<String> getCreatedAgentIds() {
        return createdAgentIds;
    }

    public List<String> getRecruitedAgentIds() {
        return recruitedAgentIds;
    }

    public void setRecruitedAgentIds(List<String> recruitedAgentIds) {
        this.recruitedAgentIds = recruitedAgentIds != null
                ? new CopyOnWriteArrayList<>(recruitedAgentIds)
                : new CopyOnWriteArrayList<>();
    }

    public void setCreatedAgentIds(List<String> createdAgentIds) {
        this.createdAgentIds = createdAgentIds != null
                ? new CopyOnWriteArrayList<>(createdAgentIds)
                : new CopyOnWriteArrayList<>();
    }

    public List<String> getHumanMemberIds() {
        return humanMemberIds;
    }

    /** Null keeps "no record" (a legacy document); see {@link #humanMemberIds}. */
    public void setHumanMemberIds(List<String> humanMemberIds) {
        this.humanMemberIds = humanMemberIds != null ? new CopyOnWriteArrayList<>(humanMemberIds) : null;
    }

    /**
     * Starts this discussion's human-member record — called once, when the
     * discussion is created. No-op on a record that already exists.
     */
    public void startHumanMemberRecord() {
        if (humanMemberIds == null) {
            humanMemberIds = new CopyOnWriteArrayList<>();
        }
    }

    /**
     * Records {@code memberId} as having been a human member of this discussion.
     * Nothing is recorded for a legacy discussion without a record: a partial
     * record would pass for a complete one.
     */
    public void recordHumanMember(String memberId) {
        List<String> record = humanMemberIds;
        if (memberId != null && record != null && !record.contains(memberId)) {
            record.add(memberId);
        }
    }

    public Set<String> getRetainedAgentIds() {
        return retainedAgentIds;
    }

    public void setRetainedAgentIds(Set<String> retainedAgentIds) {
        Set<String> newSet = ConcurrentHashMap.newKeySet();
        if (retainedAgentIds != null) {
            newSet.addAll(retainedAgentIds);
        }
        this.retainedAgentIds = newSet;
    }

    public Set<String> getTornDownAgentIds() {
        return tornDownAgentIds;
    }

    public void setTornDownAgentIds(Set<String> tornDownAgentIds) {
        Set<String> newSet = ConcurrentHashMap.newKeySet();
        if (tornDownAgentIds != null) {
            newSet.addAll(tornDownAgentIds);
        }
        this.tornDownAgentIds = newSet;
    }

    /**
     * The monitor that serializes dynamic-agent tracking changes — teardowns
     * against merges.
     * <p>
     * Ordering the writes inside {@link #recordTeardown} is NOT sufficient on its
     * own, and the gap is easy to miss: a merge can read the tombstone set, find
     * the id absent, be descheduled, have a concurrent teardown record the
     * tombstone and remove the id, and then complete its own {@code add} — putting
     * back an agent that no longer exists. Check-tombstone-then-add and
     * record-teardown must therefore be mutually exclusive, not merely internally
     * ordered.
     * <p>
     * Transient and {@link JsonIgnore}d like {@link #artifactAnnounceMutex}: it is
     * runtime coordination state, and the field initialiser runs on Jackson's
     * no-arg constructor so a deserialized document has one too.
     */
    @JsonIgnore
    private final transient Object dynamicTrackingMutex = new Object();

    /**
     * The monitor {@code GroupLifecycleOps#propagateDynamicAgentTracking} holds
     * while it merges a member turn's tracking snapshot.
     */
    @JsonIgnore
    public Object dynamicTrackingMutex() {
        return dynamicTrackingMutex;
    }

    /**
     * Records a teardown and drops the agent from {@link #createdAgentIds} and
     * {@link #retainedAgentIds}, as one atomic operation.
     * <p>
     * The tombstone is written first AND under {@link #dynamicTrackingMutex}, so a
     * concurrent merge cannot interleave between the check it makes and the add it
     * performs. The merge consults the tombstone precisely to refuse a stale
     * snapshot, and it can only do that reliably if the two never overlap.
     *
     * @return {@code true} if this call was the one that recorded the teardown
     */
    public boolean recordTeardown(String agentId) {
        if (agentId == null) {
            return false;
        }
        synchronized (dynamicTrackingMutex) {
            boolean first = tornDownAgentIds.add(agentId);
            createdAgentIds.remove(agentId);
            retainedAgentIds.remove(agentId);
            return first;
        }
    }

    /**
     * Creations admitted by {@link #tryReserveAgentCreation} whose agent is not on
     * {@link #createdAgentIds} yet. Guarded by {@link #dynamicTrackingMutex};
     * runtime state only, like the mutex.
     */
    @JsonIgnore
    private transient int pendingAgentCreations;

    /**
     * Claims one of the discussion's {@code maxCreatedAgentsPerDiscussion} slots,
     * atomically. Members of a parallel phase each used to check the created-agent
     * total they were handed when their turn was dispatched, so N members could
     * each create up to the cap. Counted here: the created agents plus every
     * creation in flight.
     *
     * @return {@code false} when the cap is reached
     */
    public boolean tryReserveAgentCreation(int cap) {
        synchronized (dynamicTrackingMutex) {
            if (createdAgentIds.size() + pendingAgentCreations >= cap) {
                return false;
            }
            pendingAgentCreations++;
            return true;
        }
    }

    /**
     * Turns a reservation into a created agent: the id goes on
     * {@link #createdAgentIds} now, not when the creating member's turn ends, so it
     * keeps its slot (and is cleaned up) even if that turn never completes.
     */
    public void commitAgentCreation(String agentId) {
        commitAgentCreation(agentId, false);
    }

    /**
     * {@link #commitAgentCreation(String)} for an agent its creator asked to keep:
     * the retention goes on {@link #retainedAgentIds} in the same critical section,
     * and before the id is published, so terminal cleanup never sees the created id
     * without its retention. Waiting for the creating member's turn to merge it
     * meant a discussion that ended first deleted an agent the model had retained.
     */
    public void commitAgentCreation(String agentId, boolean retain) {
        synchronized (dynamicTrackingMutex) {
            pendingAgentCreations = Math.max(0, pendingAgentCreations - 1);
            if (agentId != null && !tornDownAgentIds.contains(agentId) && !createdAgentIds.contains(agentId)) {
                if (retain) {
                    retainedAgentIds.add(agentId);
                }
                createdAgentIds.add(agentId);
            }
        }
    }

    /** Gives back a reservation whose creation failed. */
    public void releaseAgentCreation() {
        synchronized (dynamicTrackingMutex) {
            pendingAgentCreations = Math.max(0, pendingAgentCreations - 1);
        }
    }

    @JsonIgnore
    public AgentGroupConfiguration.DynamicAgentConfig getDynamicAgentConfig() {
        return dynamicAgentConfig;
    }

    public void setDynamicAgentConfig(AgentGroupConfiguration.DynamicAgentConfig dynamicAgentConfig) {
        this.dynamicAgentConfig = dynamicAgentConfig;
    }

    @JsonIgnore
    public AgentGroupConfiguration getGoverningConfig() {
        return governingConfig;
    }

    @JsonIgnore
    public void setGoverningConfig(AgentGroupConfiguration governingConfig) {
        this.governingConfig = governingConfig;
    }

    public Map<String, String> getMemberDisplayNames() {
        return Collections.unmodifiableMap(memberDisplayNames);
    }

    /**
     * ConcurrentHashMap on BOTH branches, matching the field initialiser.
     * <p>
     * The setter installed a {@link LinkedHashMap}, so a conversation loaded from
     * the store — every resume, every read-repair — silently lost the concurrency
     * guarantee the field declares. That map is written from member-turn threads
     * ({@code RecruitAgentTool}) and iterated by serialization, and
     * {@link #addMemberDisplayNameIfAbsent} depends on {@code putIfAbsent} being
     * atomic, which on a LinkedHashMap it is not.
     */
    public void setMemberDisplayNames(Map<String, String> memberDisplayNames) {
        this.memberDisplayNames = memberDisplayNames != null
                ? new ConcurrentHashMap<>(memberDisplayNames)
                : new ConcurrentHashMap<>();
    }

    /**
     * Register a member's display name (agentId → displayName). Used at discussion
     * start to populate the map. This is the supported mutation path —
     * {@link #getMemberDisplayNames()} returns an unmodifiable view.
     */
    public void addMemberDisplayName(String agentId, String displayName) {
        this.memberDisplayNames.put(agentId, displayName);
    }

    /**
     * Records a display name only if the agent has none yet.
     * <p>
     * The seeding pass at the top of {@code executeDiscussion} fills this map from
     * the CONFIGURED roster, where the names are operator-chosen. A later writer
     * that only knows an agent id — {@code RecruitAgentTool}, which passes the id
     * as the name — must not overwrite one of those; doing so replaced a member's
     * real name with a raw id everywhere it is rendered, including the "which
     * member did you mean?" list {@code followUpWithMember} produces.
     */
    public void addMemberDisplayNameIfAbsent(String agentId, String displayName) {
        this.memberDisplayNames.putIfAbsent(agentId, displayName);
    }

    /**
     * Computed property derived from {@link #state} — tells clients which
     * operations are available. It is serialized (so REST/MCP clients see it, and
     * it therefore also lands in the stored document), but {@code READ_ONLY} access
     * means it is never read back in: the value is always recomputed from
     * {@code state}, so a stale value in an old document cannot be trusted or used.
     */
    @JsonProperty(value = "availableActions", access = JsonProperty.Access.READ_ONLY)
    public List<String> getAvailableActions() {
        if (state == null) {
            return List.of();
        }
        return switch (state) {
            case COMPLETED -> List.of("followup", "continue", "close");
            // FAILED, REJECTED and CANCELLED are terminal but closeable — close ends
            // member conversations and reclaims ephemeral agents.
            case FAILED, REJECTED, CANCELLED -> List.of("close");
            // I6: the one state a human member acts on — the UI switches to an
            // input prompt instead of approve/reject buttons.
            case AWAITING_HUMAN_INPUT -> List.of("submitHumanInput");
            case IN_PROGRESS, SYNTHESIZING, CREATED, AWAITING_APPROVAL -> List.of();
            case CLOSED -> List.of();
        };
    }

    @JsonIgnore
    public List<Attachment> getAttachments() {
        return attachments;
    }

    public void setAttachments(List<Attachment> attachments) {
        this.attachments = attachments;
    }

    public List<AttachmentSelector> getAttachmentSelectors() {
        return attachmentSelectors;
    }

    public void setAttachmentSelectors(List<AttachmentSelector> attachmentSelectors) {
        this.attachmentSelectors = attachmentSelectors;
    }

    public List<MemberShare> getMemberShares() {
        return memberShares;
    }

    public void setMemberShares(List<MemberShare> memberShares) {
        this.memberShares = memberShares;
    }

    /**
     * One file a member shared with the discussion (WP 3.4).
     *
     * @param selector
     *            the file, or the part of it, that was shared — its {@code pages}
     *            are what members are sent
     * @param sharedByConversationId
     *            the member conversation that shared it
     * @param deliveredTo
     *            the member conversations it has been injected into (the sharer's
     *            own is there from the start)
     * @param shareDepth
     *            the hops the file has travelled when a member receives it
     * @param shareDepthMax
     *            the hop limit it was shared under: a recipient may not share it on
     *            once {@code shareDepth} has reached it. A share without either
     *            value may not be shared on at all
     * @since 6.7.0
     */
    public record MemberShare(AttachmentSelector selector, String sharedByConversationId, List<String> deliveredTo,
            Integer shareDepth, Integer shareDepthMax) {

        public MemberShare {
            deliveredTo = deliveredTo == null ? List.of() : List.copyOf(deliveredTo);
        }

        /** This share, also delivered to {@code memberConversationId}. */
        public MemberShare deliveredTo(String memberConversationId) {
            if (memberConversationId == null || deliveredTo.contains(memberConversationId)) {
                return this;
            }
            List<String> more = new ArrayList<>(deliveredTo);
            more.add(memberConversationId);
            return new MemberShare(selector, sharedByConversationId, more, shareDepth, shareDepthMax);
        }
    }

    @JsonIgnore
    public boolean isPaused() {
        return pausedAt != null;
    }

    public int getPausedAtPhaseIndex() {
        return pausedAtPhaseIndex;
    }

    public void setPausedAtPhaseIndex(int pausedAtPhaseIndex) {
        this.pausedAtPhaseIndex = pausedAtPhaseIndex;
    }

    public int getPausedTurnCount() {
        return pausedTurnCount;
    }

    public void setPausedTurnCount(int pausedTurnCount) {
        this.pausedTurnCount = pausedTurnCount;
    }

    public String getPausedPhaseName() {
        return pausedPhaseName;
    }

    public void setPausedPhaseName(String pausedPhaseName) {
        this.pausedPhaseName = pausedPhaseName;
    }

    public Instant getPausedAt() {
        return pausedAt;
    }

    public void setPausedAt(Instant pausedAt) {
        this.pausedAt = pausedAt;
        // Keep the persisted marker in lockstep: every pause/resume/terminal write
        // that moves pausedAt moves the id with it, so no call site can forget.
        this.pauseId = HitlDecision.pauseIdOf(pausedAt);
    }

    /**
     * The id of the current pause ({@link HitlDecision#pauseIdOf} of
     * {@link #getPausedAt()}), persisted as its own top-level string field so the
     * store can bind a state transition to the pause it was issued for with a
     * multi-field compare-and-set (state <em>and</em> pauseId) that behaves
     * identically on MongoDB and PostgreSQL. {@code null} when not paused, and on
     * documents written before the field existed.
     */
    public String getPauseId() {
        return pauseId;
    }

    public void setPauseId(String pauseId) {
        this.pauseId = pauseId;
    }

    public HitlPauseType getHitlPauseType() {
        return hitlPauseType;
    }

    public void setHitlPauseType(HitlPauseType hitlPauseType) {
        this.hitlPauseType = hitlPauseType;
    }

    public String getHitlPauseReason() {
        return hitlPauseReason;
    }

    public void setHitlPauseReason(String hitlPauseReason) {
        this.hitlPauseReason = hitlPauseReason;
    }

    public ResumePoint getResumePoint() {
        return resumePoint;
    }

    public void setResumePoint(ResumePoint resumePoint) {
        this.resumePoint = resumePoint;
    }

    public PendingHumanInput getPendingHumanInput() {
        return pendingHumanInput;
    }

    public void setPendingHumanInput(PendingHumanInput pendingHumanInput) {
        this.pendingHumanInput = pendingHumanInput;
        if (pendingHumanInput != null) {
            // Every human turn passes through here, whatever entry type it is written
            // with later; kept after the pending marker is cleared.
            recordHumanMember(pendingHumanInput.memberId());
        }
    }

    public AgentGroupConfiguration.ProtocolConfig.CostPolicy getCostCeilingOutcome() {
        return costCeilingOutcome;
    }

    public void setCostCeilingOutcome(AgentGroupConfiguration.ProtocolConfig.CostPolicy costCeilingOutcome) {
        this.costCeilingOutcome = costCeilingOutcome;
    }

    public Double getInheritedCostCeiling() {
        return inheritedCostCeiling;
    }

    public void setInheritedCostCeiling(Double inheritedCostCeiling) {
        this.inheritedCostCeiling = inheritedCostCeiling;
    }

    public boolean isRequiresGroupLease() {
        return requiresGroupLease;
    }

    public void setRequiresGroupLease(boolean requiresGroupLease) {
        this.requiresGroupLease = requiresGroupLease;
    }

    public String getCadenceLibrarySpace() {
        return cadenceLibrarySpace;
    }

    public void setCadenceLibrarySpace(String cadenceLibrarySpace) {
        this.cadenceLibrarySpace = cadenceLibrarySpace;
    }

    public GroupConversationState getClosedFromState() {
        return closedFromState;
    }

    public void setClosedFromState(GroupConversationState closedFromState) {
        this.closedFromState = closedFromState;
    }

    public TeamBudgetState getTeamBudgetState() {
        return teamBudgetState;
    }

    public void setTeamBudgetState(TeamBudgetState teamBudgetState) {
        this.teamBudgetState = teamBudgetState;
    }

    public HitlTimeoutPolicy getHitlTimeoutPolicy() {
        return hitlTimeoutPolicy;
    }

    public void setHitlTimeoutPolicy(HitlTimeoutPolicy hitlTimeoutPolicy) {
        this.hitlTimeoutPolicy = hitlTimeoutPolicy;
    }

    public String getHitlApprovalTimeout() {
        return hitlApprovalTimeout;
    }

    public void setHitlApprovalTimeout(String hitlApprovalTimeout) {
        this.hitlApprovalTimeout = hitlApprovalTimeout;
    }

    public RenderedApprovalContext getHitlApprovalContext() {
        return hitlApprovalContext;
    }

    public void setHitlApprovalContext(RenderedApprovalContext hitlApprovalContext) {
        this.hitlApprovalContext = hitlApprovalContext;
    }

    public String getHitlLastPauseFingerprint() {
        return hitlLastPauseFingerprint;
    }

    public void setHitlLastPauseFingerprint(String hitlLastPauseFingerprint) {
        this.hitlLastPauseFingerprint = hitlLastPauseFingerprint;
    }

    public boolean isCostCeilingSkipAhead() {
        return costCeilingSkipAhead;
    }

    public void setCostCeilingSkipAhead(boolean costCeilingSkipAhead) {
        this.costCeilingSkipAhead = costCeilingSkipAhead;
    }
}
