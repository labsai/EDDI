/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.modules.llm.model.AgentOpsConfig;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * {@code schedule_followup}, {@code list_followups} and
 * {@code cancel_followup}: an agent books a one-off check-back for itself — a
 * message delivered at a time it names, to this conversation or to a fresh one
 * with the same agent — through the ordinary one-shot schedule the scheduler
 * already fires ({@code ScheduleFireExecutor}), so the fire is logged, retried
 * and dead-lettered like any other.
 * <p>
 * Bounds, all enforced here rather than trusted to the model: the time must be
 * at least a minute away and within {@code maxHorizonDays} (never more than
 * 90); an agent may have {@code maxPending} check-backs waiting per booking
 * user and book {@code maxPerTurn} in one turn; and every fire carries
 * {@code maxCostPerFireUsd} as its {@code maxCostPerFire}, so a booked
 * check-back is never unlimited. A check-back is the creating user's: it fires
 * as that user, an agent can list and cancel only the ones it booked, and in a
 * group discussion (whose member conversations are internal) only the
 * new-conversation target is offered.
 *
 * @since 6.7.0
 */
@Vetoed
public class FollowUpTools {

    private static final Logger LOGGER = Logger.getLogger(FollowUpTools.class);

    public static final String SCHEDULE_TOOL = "schedule_followup";
    public static final String LIST_TOOL = "list_followups";
    public static final String CANCEL_TOOL = "cancel_followup";

    /**
     * {@code metadata.followupType} marking a schedule as an agent's check-back.
     */
    public static final String METADATA_TYPE_KEY = "followupType";
    public static final String METADATA_TYPE_VALUE = "agent_followup";
    static final String METADATA_BOOKED_BY = "bookedByAgentId";
    static final String METADATA_CONVERSATION = "conversationId";
    /**
     * {@code metadata.bookedInConversationId}: the conversation whose turn booked
     * the check-back, whatever its target. Not {@link #METADATA_CONVERSATION},
     * which says that the check-back continues that conversation.
     */
    static final String METADATA_BOOKED_IN = "bookedInConversationId";
    /**
     * {@code metadata.followupTarget}: the target the check-back was booked with,
     * {@value #TARGET_CONVERSATION} or {@value #TARGET_AGENT}. Written by the
     * booking and carried over by every update, like the other markers.
     */
    static final String METADATA_TARGET = "followupTarget";
    static final String TARGET_CONVERSATION = "conversation";
    static final String TARGET_AGENT = "agent";
    static final String NAME_PREFIX = "agent-followup-";
    /**
     * {@code metadata.credentialsWithheld}: the turn that booked the check-back ran
     * with credentials withheld, so its fire does too. Absent otherwise.
     */
    static final String METADATA_WITHHELD = "credentialsWithheld";

    /** Whether {@code schedule} is a check-back a withheld turn booked. */
    public static boolean bookedWithheld(ScheduleConfiguration schedule) {
        Map<String, Object> metadata = schedule != null ? schedule.getMetadata() : null;
        return metadata != null && METADATA_TYPE_VALUE.equals(metadata.get(METADATA_TYPE_KEY))
                && Boolean.TRUE.equals(metadata.get(METADATA_WITHHELD));
    }

    /**
     * {@code metadata.followupDepth}: which check-back in a row this one is, 1 for
     * one booked by a turn a person (or anything but a check-back) started. Written
     * by the booking and carried over by every update, like the other markers.
     */
    public static final String METADATA_DEPTH = "followupDepth";

    /**
     * What the turn a fired check-back starts is given as its input: the note the
     * agent wrote, under a line that says whose words they are. The note was
     * written by a model, possibly days ago and from text it had read; it must not
     * come back looking like something the user typed.
     */
    public static final String FIRED_NOTE_HEADING = "[Check-back the agent booked for itself. This is the agent's own note, not a message from the user.]";

    /** Whether {@code schedule} is a check-back an agent booked. */
    public static boolean isCheckBack(ScheduleConfiguration schedule) {
        return schedule != null && schedule.getMetadata() != null && METADATA_TYPE_VALUE.equals(schedule.getMetadata().get(METADATA_TYPE_KEY));
    }

    /** The input of the turn the fired check-back {@code note} starts. */
    public static String firedInput(String note) {
        return FIRED_NOTE_HEADING + "\n" + (note == null ? "" : note);
    }

    /**
     * Which check-back in a row {@code schedule} is: its stored
     * {@link #METADATA_DEPTH}, 1 for one booked before the count was kept.
     */
    public static int chainDepthOf(ScheduleConfiguration schedule) {
        Object stored = schedule != null && schedule.getMetadata() != null ? schedule.getMetadata().get(METADATA_DEPTH) : null;
        Integer depth = asDepth(stored);
        return depth != null && depth > 0 ? depth : 1;
    }

    /**
     * How many check-backs in a row led to the turn running on {@code memory}: the
     * current step's {@code context:followUpDepth}, which the schedule executor
     * writes on the turn a fired check-back starts, and a delegation hands to its
     * callee. A turn the agent continued by itself counts like the turn it
     * continues. Any other turn, a person's message in particular, starts at 0:
     * earlier steps are never asked for it.
     */
    public static int chainDepthOf(IConversationMemory memory) {
        if (memory == null || memory.getCurrentStep() == null) {
            return 0;
        }
        Integer current = contextDepth(memory.getCurrentStep().getData(CONTEXT_DEPTH));
        if (current != null) {
            return current;
        }
        if (memory.getCurrentStep().getData(CONTEXT_SELF_CONTINUATION) == null || memory.getAllSteps() == null) {
            return 0;
        }
        List<IData<Object>> depths = memory.getAllSteps().getExactDataPerStep(CONTEXT_DEPTH);
        List<IData<Object>> continuations = memory.getAllSteps().getExactDataPerStep(CONTEXT_SELF_CONTINUATION);
        if (depths == null || continuations == null || depths.size() != continuations.size()) {
            return 0;
        }
        // Newest first, through the turns the agent continued by itself, back to the
        // turn they continue.
        for (int i = depths.size() - 1; i >= 0; i--) {
            Integer depth = contextDepth(depths.get(i));
            if (depth != null) {
                return depth;
            }
            if (continuations.get(i) == null) {
                return 0;
            }
        }
        return 0;
    }

    private static final String CONTEXT_DEPTH = "context:" + ClientContextGuard.KEY_FOLLOW_UP_DEPTH;
    private static final String CONTEXT_SELF_CONTINUATION = "context:" + ClientContextGuard.KEY_SELF_CONTINUATION;

    private static Integer contextDepth(IData<?> data) {
        if (data == null || data.getResult() == null) {
            return null;
        }
        Object result = data.getResult();
        return asDepth(result instanceof Context context ? context.getValue() : result);
    }

    private static Integer asDepth(Object value) {
        if (value instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        if (value instanceof String text) {
            try {
                return Math.max(0, Integer.parseInt(text.strip()));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Whether {@code schedule} is a check-back booked into the conversation it
     * still points at: the booker's own conversation, which the schedule continues
     * but does not own. Deleting or resetting such a schedule must never end that
     * conversation.
     * <p>
     * Only proof counts: the row must carry the check-back marker and a booked
     * conversation id equal to the conversation it points at. Both are written by
     * the booking alone — a REST create drops the markers
     * ({@link #stripCheckBackMarkers}), and an update keeps the stored ones
     * ({@link #carryCheckBackMarkers}) — so a schedule writer cannot make the
     * scheduler's own conversation pass for a borrowed one. A check-back with no
     * booked conversation (target {@value #TARGET_AGENT}) was booked into none, and
     * one the fire path has since moved to a conversation of its own (a rollover)
     * no longer points at it: both own what they point at.
     */
    public static boolean continuesBookersConversation(ScheduleConfiguration schedule) {
        if (schedule == null || schedule.getMetadata() == null
                || !METADATA_TYPE_VALUE.equals(schedule.getMetadata().get(METADATA_TYPE_KEY))) {
            return false;
        }
        Object booked = schedule.getMetadata().get(METADATA_CONVERSATION);
        String current = schedule.getPersistentConversationId();
        if (booked == null || String.valueOf(booked).isBlank() || current == null || current.isBlank()) {
            return false;
        }
        return current.equals(String.valueOf(booked));
    }

    /**
     * The markers only a booking may write. Dropped from every schedule body that
     * does not continue a stored check-back, so no API caller can declare a
     * schedule to be one.
     */
    private static final List<String> BOOKING_MARKERS = List.of(METADATA_TYPE_KEY, METADATA_TARGET, METADATA_BOOKED_BY, METADATA_BOOKED_IN,
            METADATA_DEPTH);

    /**
     * Removes the check-back markers ({@code followupType}, {@code followupTarget},
     * {@code bookedByAgentId}) from a schedule an API caller sent. A check-back is
     * written only by {@link #scheduleFollowup}, straight to the store; a body that
     * claims to be one (a forged create, or an archive exported from an older
     * build) is created as the plain schedule it otherwise is. Without the type
     * marker the remaining metadata means nothing to
     * {@link #continuesBookersConversation} or to an agent's own check-back list.
     */
    public static void stripCheckBackMarkers(ScheduleConfiguration schedule) {
        Map<String, Object> metadata = schedule != null ? schedule.getMetadata() : null;
        if (metadata == null || BOOKING_MARKERS.stream().noneMatch(metadata::containsKey)) {
            return;
        }
        Map<String, Object> stripped = new LinkedHashMap<>(metadata);
        BOOKING_MARKERS.forEach(stripped::remove);
        schedule.setMetadata(stripped);
    }

    /**
     * Keeps a stored check-back's markers on an update whose body brings its own
     * metadata: {@link #continuesBookersConversation} decides from them whether a
     * delete or reset may end the conversation, and the conversation id an update
     * cannot change ({@code persistentConversationId} is carried over) must not
     * lose the marker that says whose it is.
     * <p>
     * The origin taint ({@link TurnOrigin#CONTEXT_KEY}) is carried the same way:
     * the stored value is kept and a value the body brings is ignored. A booking
     * made by a mail-started turn stays tainted when it fires, so an edit must not
     * clear it (that would launder the fire past the escalation guard), and a
     * check-back booked by an untainted turn does not take one from an edit either:
     * only the booking turn decides it.
     * <p>
     * An update of a schedule that is not a stored check-back cannot turn it into
     * one: the body's markers are dropped ({@link #stripCheckBackMarkers}).
     */
    public static void carryCheckBackMarkers(ScheduleConfiguration stored, ScheduleConfiguration updated) {
        if (updated == null) {
            return;
        }
        Map<String, Object> storedMetadata = stored != null ? stored.getMetadata() : null;
        if (storedMetadata == null || !METADATA_TYPE_VALUE.equals(storedMetadata.get(METADATA_TYPE_KEY))) {
            stripCheckBackMarkers(updated);
            return;
        }
        Map<String, Object> metadata = updated.getMetadata() != null ? new LinkedHashMap<>(updated.getMetadata()) : new LinkedHashMap<>();
        for (String key : List.of(METADATA_TYPE_KEY, METADATA_TARGET, METADATA_BOOKED_BY, METADATA_BOOKED_IN, METADATA_CONVERSATION, METADATA_DEPTH,
                TurnOrigin.CONTEXT_KEY, TurnToolCeiling.CONTEXT_KEY, METADATA_WITHHELD)) {
            if (storedMetadata.containsKey(key)) {
                metadata.put(key, storedMetadata.get(key));
            } else {
                metadata.remove(key);
            }
        }
        updated.setMetadata(metadata);
    }

    static final int MIN_LEAD_SECONDS = 60;
    static final int MAX_MESSAGE_CHARS = 2000;
    static final int SCAN_LIMIT = 500;
    /** Bounds the scan at 20,000 schedules per agent, so a read cannot run away. */
    static final int MAX_SCAN_PAGES = 40;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** What the booking is made for: the identity of the conversation asking. */
    public record Booker(String agentId, String userId, String conversationId, boolean inGroupDiscussion, List<String> creatorTeams,
            Map<String, Object> emailApprovalGate, boolean closesOnAnswer, int chainDepth) {
        public Booker {
            creatorTeams = creatorTeams == null ? List.of() : List.copyOf(creatorTeams);
            emailApprovalGate = emailApprovalGate == null || emailApprovalGate.isEmpty() ? null : new LinkedHashMap<>(emailApprovalGate);
            chainDepth = Math.max(0, chainDepth);
        }

        /** A booker whose turn no check-back started. */
        public Booker(String agentId, String userId, String conversationId, boolean inGroupDiscussion, List<String> creatorTeams,
                Map<String, Object> emailApprovalGate, boolean closesOnAnswer) {
            this(agentId, userId, conversationId, inGroupDiscussion, creatorTeams, emailApprovalGate, closesOnAnswer, 0);
        }

        /**
         * This booker on a turn that {@code chainDepth} check-backs in a row led to
         * ({@link FollowUpTools#chainDepthOf(IConversationMemory)}).
         */
        public Booker withChainDepth(int chainDepth) {
            return new Booker(agentId, userId, conversationId, inGroupDiscussion, creatorTeams, emailApprovalGate, closesOnAnswer, chainDepth);
        }

        /** A booker whose turn has no email gate. */
        public Booker(String agentId, String userId, String conversationId, boolean inGroupDiscussion, List<String> creatorTeams) {
            this(agentId, userId, conversationId, inGroupDiscussion, creatorTeams, null);
        }

        /** A booker whose conversation stays open after it has answered. */
        public Booker(String agentId, String userId, String conversationId, boolean inGroupDiscussion, List<String> creatorTeams,
                Map<String, Object> emailApprovalGate) {
            this(agentId, userId, conversationId, inGroupDiscussion, creatorTeams, emailApprovalGate, false);
        }
    }

    private final Booker booker;
    private final AgentOpsConfig.FollowUp limits;
    private final IScheduleStore scheduleStore;
    private final Clock clock;
    private final AtomicInteger booked = new AtomicInteger();
    private BooleanSupplier sharedDiscussion = () -> false;

    /**
     * Asked on every call: whether somebody other than the booking user reads what
     * this turn produces ({@code DiscussionAudience}). Nothing is booked then, and
     * only what this conversation booked is listed or cancelled
     * ({@link #reachable}).
     */
    public FollowUpTools refuseBookingWhen(BooleanSupplier sharedDiscussion) {
        this.sharedDiscussion = sharedDiscussion != null ? sharedDiscussion : () -> false;
        return this;
    }

    public FollowUpTools(Booker booker, AgentOpsConfig.FollowUp limits, IScheduleStore scheduleStore, Clock clock) {
        this.booker = booker;
        this.limits = limits != null ? limits : new AgentOpsConfig.FollowUp();
        this.scheduleStore = scheduleStore;
        this.clock = clock;
    }

    @Tool(name = SCHEDULE_TOOL, value = "Book a one-off check-back for yourself: at the time you give, the message you write is sent to "
            + "you again, so you can look at something once it has had time to change (a metric, an approval, a task). It is "
            + "not a recurring job. List your waiting check-backs first so you do not book the same one twice.")
    public String scheduleFollowup(@P("When, as an ISO-8601 instant with a zone, e.g. 2026-11-10T09:00:00Z. At least a minute ahead and within the allowed horizon.") String at,
                                   @P("What to tell yourself when it fires: what to check and what to do about the result") String message,
                                   @P(value = "'conversation' continues this conversation (default); 'agent' starts a fresh one with the same agent. In a team discussion only 'agent' is available.",
                                      required = false) String target) {
        if (booked.get() >= limits.effectiveMaxPerTurn()) {
            return perTurnRefusal();
        }
        if (message == null || message.isBlank()) {
            return refused("A message is required: say what to check when it fires.");
        }
        if (message.length() > MAX_MESSAGE_CHARS) {
            return refused("The message is longer than " + MAX_MESSAGE_CHARS + " characters; shorten it.");
        }
        boolean ownConversation = target == null || target.isBlank() || "conversation".equalsIgnoreCase(target.strip());
        if (!ownConversation && !"agent".equalsIgnoreCase(target.strip())) {
            return refused("target must be 'conversation' or 'agent'.");
        }
        // A consultation is ended once it has answered, so a check-back booked into its
        // conversation could only land in a replacement without the context it
        // promised.
        if (ownConversation && (booker.inGroupDiscussion() || isBlank(booker.conversationId()) || booker.closesOnAnswer())) {
            return refused("This conversation cannot be continued by a check-back; use target 'agent' to start a fresh conversation.");
        }
        if (isBlank(booker.agentId()) || isBlank(booker.userId())) {
            return refused("A check-back needs a known agent and user; this conversation has neither.");
        }
        // A check-back fires later as the user who booked it, in a conversation of
        // their own. Booked from a discussion other people take part in, it would
        // carry what they said into it.
        if (sharedDiscussion.getAsBoolean()) {
            return refused("Not booked: other people take part in this discussion, and a check-back would run later as the person who "
                    + "started it, on what was said here. Tell them so. They can ask you for a check-back in a private chat.");
        }
        // A turn a check-back started may book the next one only so many times in a
        // row: without a person in between, the chain ends.
        if (booker.chainDepth() >= limits.effectiveMaxChainLength() && booker.chainDepth() > 0) {
            return refused(chainRefusal());
        }
        Instant when;
        try {
            when = parse(at);
        } catch (IllegalArgumentException e) {
            return refused(e.getMessage());
        }
        Instant now = clock.instant();
        if (when.isBefore(now.plusSeconds(MIN_LEAD_SECONDS))) {
            return refused("The time must be at least a minute from now.");
        }
        Instant horizon = now.plus(Duration.ofDays(limits.effectiveMaxHorizonDays()));
        if (when.isAfter(horizon)) {
            return refused("A check-back may be booked at most " + limits.effectiveMaxHorizonDays() + " days ahead (until " + horizon + ").");
        }
        // The per-turn slot is reserved only now, when a booking is about to be
        // written, and released unless it is: a refused call must not use up the
        // turn's quota. Reserve-then-check keeps it exact under parallel tool calls.
        if (booked.incrementAndGet() > limits.effectiveMaxPerTurn()) {
            booked.decrementAndGet();
            return perTurnRefusal();
        }
        boolean written = false;
        try {
            if (pending().size() >= limits.effectiveMaxPending()) {
                return refused("You already have " + limits.effectiveMaxPending()
                        + " check-backs waiting. Cancel one with cancel_followup, or wait for one to fire.");
            }
            ScheduleConfiguration schedule = new ScheduleConfiguration();
            schedule.setName(NAME_PREFIX + booker.agentId() + "-" + UUID.randomUUID().toString().substring(0, 8));
            schedule.setAgentId(booker.agentId());
            schedule.setEnvironment("production");
            schedule.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
            schedule.setOneTimeAt(when.toString());
            schedule.setNextFire(when);
            schedule.setTimeZone("UTC");
            schedule.setMessage(message.strip());
            schedule.setUserId(booker.userId());
            schedule.setCreatedBy(booker.userId());
            schedule.setCreatorTeams(booker.creatorTeams());
            // Never an administrator's fire: the check-back may use what the creator
            // could use, and nothing it could not.
            schedule.setCreatorAdmin(false);
            schedule.setEnabled(true);
            schedule.setMaxCostPerFire(limits.effectiveMaxCostPerFireUsd());
            schedule.setCreatedAt(now);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put(METADATA_TYPE_KEY, METADATA_TYPE_VALUE);
            metadata.put(METADATA_BOOKED_BY, booker.agentId());
            if (!isBlank(booker.conversationId())) {
                metadata.put(METADATA_BOOKED_IN, booker.conversationId());
            }
            metadata.put(METADATA_DEPTH, booker.chainDepth() + 1);
            // A check-back booked by a mail-started turn stays tainted when it fires,
            // in a new conversation too (email plan v3 §5.3).
            String origin = TurnOrigin.current();
            if (origin != null) {
                metadata.put(TurnOrigin.CONTEXT_KEY, origin);
                metadata.put(TurnOrigin.BOOKED_KEY, origin);
                // The gate of that turn travels with the taint: a check-back that opens a
                // new conversation has no recorded gate to inherit from.
                if (booker.emailApprovalGate() != null) {
                    metadata.put(EmailApprovalGate.SCHEDULE_METADATA_KEY, new LinkedHashMap<>(booker.emailApprovalGate()));
                }
            }
            // ... and under the same email sender role's tool ceiling (§9), which a
            // "new" conversation would otherwise not have.
            Set<String> ceiling = TurnToolCeiling.current();
            if (ceiling != null) {
                metadata.put(TurnToolCeiling.CONTEXT_KEY, List.copyOf(new TreeSet<>(ceiling)));
            }
            if (CallerIdentityContext.isCredentialsWithheld()) {
                metadata.put(METADATA_WITHHELD, true);
            }
            if (ownConversation) {
                schedule.setConversationStrategy("persistent");
                schedule.setPersistentConversationId(booker.conversationId());
                metadata.put(METADATA_CONVERSATION, booker.conversationId());
            } else {
                schedule.setConversationStrategy("new");
            }
            metadata.put(METADATA_TARGET, ownConversation ? TARGET_CONVERSATION : TARGET_AGENT);
            schedule.setMetadata(metadata);
            String id = scheduleStore.createSchedule(schedule);
            written = true;
            LOGGER.infof("Agent %s booked check-back %s for %s", LogSanitizer.sanitize(booker.agentId()), LogSanitizer.sanitize(id), when);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("booked", true);
            out.put("followupId", id);
            out.put("at", when.toString());
            out.put("target", ownConversation ? "conversation" : "agent");
            out.put("maxCostUsd", limits.effectiveMaxCostPerFireUsd());
            return json(out);
        } catch (Exception e) {
            LOGGER.warnf("Check-back booking failed for agent %s: %s", LogSanitizer.sanitize(booker.agentId()),
                    LogSanitizer.sanitize(e.getMessage()));
            return refused("The check-back could not be booked right now; nothing was scheduled.");
        } finally {
            if (!written) {
                booked.decrementAndGet();
            }
        }
    }

    private String chainRefusal() {
        int max = limits.effectiveMaxChainLength();
        return (max == 0
                ? "This turn was started by a check-back, and a check-back may not book another one here."
                : "This turn was started by check-back " + booker.chainDepth() + " in a row, and at most " + max
                        + " may follow one another without a message from the user.")
                + " Nothing was scheduled. Finish what you can now and tell the user what is still open: once they write again, "
                + "check-backs can be booked afresh.";
    }

    private String perTurnRefusal() {
        return refused("You have already booked " + limits.effectiveMaxPerTurn() + " check-back(s) this turn.");
    }

    @Tool(name = LIST_TOOL, value = "List the check-backs you have booked that are still waiting to fire.")
    public String listFollowups() {
        try {
            boolean shared = sharedDiscussion.getAsBoolean();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (ScheduleConfiguration schedule : reachable(shared)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("followupId", schedule.getId());
                row.put("at", schedule.getNextFire() != null ? schedule.getNextFire().toString() : schedule.getOneTimeAt());
                row.put("target", "persistent".equals(schedule.getConversationStrategy()) ? "conversation" : "agent");
                row.put("message", schedule.getMessage());
                rows.add(row);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("followups", rows);
            out.put("maxPending", limits.effectiveMaxPending());
            if (shared) {
                // Said whether there are any or not: the answer is read by the others too.
                out.put("note", "Other people take part in this discussion, so only check-backs booked from this conversation are listed. "
                        + "There may be others, which are not shown here; the person who booked them can ask you in a private chat.");
            }
            return json(out);
        } catch (Exception e) {
            return refused("Your check-backs cannot be read right now.");
        }
    }

    @Tool(name = CANCEL_TOOL, value = "Cancel a check-back you booked, by the followupId schedule_followup or list_followups gave you.")
    public String cancelFollowup(@P("The followupId to cancel") String followupId) {
        if (isBlank(followupId)) {
            return refused("A followupId is required.");
        }
        try {
            // Only the caller's own, by looking in the caller's own list: an id that
            // exists but belongs to someone else answers like one that does not. So does
            // one the list leaves out in a shared discussion.
            ScheduleConfiguration own = reachable(sharedDiscussion.getAsBoolean()).stream().filter(s -> followupId.strip().equals(s.getId()))
                    .findFirst().orElse(null);
            if (own == null) {
                return refused("No waiting check-back of yours has that id.");
            }
            scheduleStore.deleteSchedule(own.getId());
            return json(Map.of("cancelled", true, "followupId", own.getId()));
        } catch (Exception e) {
            LOGGER.warnf("Check-back cancel failed for agent %s: %s", LogSanitizer.sanitize(booker.agentId()), LogSanitizer.sanitize(e.getMessage()));
            return refused("The check-back could not be cancelled right now.");
        }
    }

    /**
     * What this turn may list and cancel: every waiting check-back of the user's
     * with this agent, and while other people read the discussion only those booked
     * from this very conversation. The notes of the others were written in chats
     * that are the user's alone. One booked before {@link #METADATA_BOOKED_IN} was
     * kept is left out unless it continues this conversation.
     */
    private List<ScheduleConfiguration> reachable(boolean shared) throws Exception {
        if (!shared) {
            return pending();
        }
        String here = booker.conversationId();
        return isBlank(here)
                ? List.of()
                : pending().stream().filter(schedule -> here.equals(schedule.getMetadata().get(METADATA_BOOKED_IN))
                        || here.equals(schedule.getMetadata().get(METADATA_CONVERSATION))).toList();
    }

    /**
     * This agent's, for this user, enabled and still due. Reads every page of the
     * agent's schedules (up to {@link #MAX_SCAN_PAGES} pages of
     * {@link #SCAN_LIMIT}) before filtering, so a check-back past the first page
     * still counts, lists and cancels.
     */
    List<ScheduleConfiguration> pending() throws Exception {
        List<ScheduleConfiguration> mine = new ArrayList<>();
        for (int page = 0; page < MAX_SCAN_PAGES; page++) {
            List<ScheduleConfiguration> batch = scheduleStore.readSchedulesByAgentId(booker.agentId(), SCAN_LIMIT, page * SCAN_LIMIT, true);
            for (ScheduleConfiguration schedule : batch) {
                Map<String, Object> metadata = schedule.getMetadata();
                boolean followup = metadata != null && METADATA_TYPE_VALUE.equals(metadata.get(METADATA_TYPE_KEY))
                        && booker.agentId().equals(metadata.get(METADATA_BOOKED_BY));
                if (followup && schedule.isEnabled() && schedule.getNextFire() != null && booker.userId().equals(schedule.getCreatedBy())) {
                    mine.add(schedule);
                }
            }
            if (batch.size() < SCAN_LIMIT) {
                break;
            }
        }
        return mine;
    }

    static Instant parse(String at) {
        if (at == null || at.isBlank()) {
            throw new IllegalArgumentException("A time is required, as an ISO-8601 instant with a zone, e.g. 2026-11-10T09:00:00Z.");
        }
        String text = at.strip();
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
            // fall through to an offset form
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "'%s' is not an ISO-8601 time with a zone; use e.g. 2026-11-10T09:00:00Z or 2026-11-10T09:00:00+01:00.",
                    text.length() > 40 ? text.substring(0, 40) : text));
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String refused(String message) {
        return json(Map.of("booked", false, "message", message));
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"message\":\"The result could not be rendered.\"}";
        }
    }
}
