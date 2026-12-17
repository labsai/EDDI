/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.model;

import ai.labs.eddi.engine.model.Deployment;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Configuration for a scheduled Agent trigger.
 * <p>
 * Supports cron schedules, heartbeat intervals, and one-shot triggers (a
 * {@code CRON}-type schedule with {@code oneTimeAt} instead of a cron
 * expression):
 * <ul>
 * <li>{@code CRON} — wall-clock aligned, e.g. "0 9 * * MON-FRI"</li>
 * <li>{@code HEARTBEAT} — interval-based, drift-proof, persistent
 * conversation</li>
 * </ul>
 * <p>
 * State machine, as actually implemented: PENDING → CLAIMED → PENDING (fire
 * completed, re-armed) | FAILED → PENDING (retry) | DEAD_LETTERED (retries
 * exhausted).
 *
 * @author ginccc
 * @since 6.0.0
 */
public class ScheduleConfiguration {

    // --- Enums ---

    public enum FireStatus {
        PENDING, CLAIMED,
        /**
         * Reserved and never assigned: a fire runs while the row is CLAIMED, and no
         * code path writes this value. Kept only so a row persisted by an older build
         * still deserializes. Do not introduce it without also teaching
         * {@code findDueSchedules} and {@code tryClaim} about it — both currently treat
         * an EXECUTING row as unclaimable and unreclaimable, i.e. permanently stuck.
         */
        EXECUTING, COMPLETED, FAILED, DEAD_LETTERED,
        /**
         * FIRE-LOG ONLY: the coordinator dropped the scheduled turn without consuming
         * the input, because the conversation was already IN_PROGRESS or
         * AWAITING_HUMAN. Nothing ran, so it is not a COMPLETED fire — but nothing
         * BROKE either, so it must not enter the retry/dead-letter machine: a
         * persistent heartbeat whose conversation a human is chatting in (or which is
         * paused on a HITL approval) is skipped on every fire for as long as the pause
         * lasts, and counting those as failures dead-lettered a perfectly healthy
         * schedule after max-retries. The poller answers it by re-arming at the next
         * cadence, leaving {@code failCount} untouched. Never written to a schedule
         * row's {@code fireStatus}. Appended LAST on purpose: nothing may depend on the
         * ordinals, and both stores persist {@code name()}.
         */
        SKIPPED;

        /**
         * Whether a row in this state is still on a run that has not been resolved: a
         * fire in flight ({@code CLAIMED}), a retry pending ({@code FAILED}) or a run
         * out of retries ({@code DEAD_LETTERED}). Such a row's {@code nextFire} is the
         * due time of that run, which names it ({@code ScheduleFireExecutor.runIdOf}),
         * so an edit must not move it: the run's retries, a takeover of its claim and
         * the reset check would derive another run id, and with it another idempotency
         * key, and could run the input a second time. Completion, {@code /enable} and
         * {@code /dismiss} resolve the run and re-arm the schedule from the timing
         * stored by then (an edited cron or interval; a {@code oneTimeAt} only on
         * {@code /enable}); {@code /retry} fires at once.
         */
        public boolean holdsUnresolvedRun() {
            return this == CLAIMED || this == FAILED || this == DEAD_LETTERED;
        }
    }

    public enum TriggerType {
        /** Wall-clock aligned cron expression. Default conversation strategy: "new". */
        CRON,
        /**
         * Fixed-interval heartbeat. Default conversation strategy: "persistent". After
         * a fire, nextFire = the fire time that was DUE + interval, so the duration of
         * the turn does not push the cadence out (drift-proof).
         */
        HEARTBEAT
    }

    // -- Identity --
    private String id;
    private String name;

    // -- Type --
    private TriggerType triggerType = TriggerType.CRON;

    // -- Target --
    private String agentId;
    private int agentVersion; // 0 = latest deployed
    private String environment; // "production" | "test"
    /**
     * Stored, returned and kept on a PUT that omits it, but read by no fire and by
     * nothing that routes, filters or bills. Kept only so stored schedules and the
     * column/index that hold it stay valid.
     *
     * @deprecated not read; do not build on it
     */
    @Deprecated(since = "6.8.0")
    private String tenantId;

    // -- Timing --
    private String cronExpression; // 5-field standard cron (CRON type)
    private Long heartbeatIntervalSeconds; // heartbeat interval in seconds (HEARTBEAT type)
    private String oneTimeAt; // ISO-8601 instant (null for recurring)
    private String timeZone; // IANA, e.g. "Europe/Vienna" (default: "UTC")

    // -- Trigger --
    private String message; // message text sent to the agent
    private String userId; // user identity (default: "system:scheduler")
    private String conversationStrategy; // "new" | "persistent"
    private String persistentConversationId; // used when strategy = "persistent"

    // -- State --
    private boolean enabled = true;
    private Instant nextFire;
    private Instant lastFired;
    private FireStatus fireStatus = FireStatus.PENDING;
    private String claimedBy;
    private Instant claimedAt; // written by the database's clock; leases are judged on it
    private String fireId; // claim key: IScheduleStore.fireIdOf(scheduleId, claim time)
    private int failCount;
    private Instant nextRetryAt;

    /**
     * Context key carrying {@link #getMaxCostPerFire()} into the fire's turn, in
     * USD. Written by the fire executor; read by the LLM spend gate and the tool
     * loop ({@code LlmSpendGate#effectiveCeiling}), which hold the turn to the
     * conversation's spend before it plus this allowance — the same priced-spend
     * ceiling an agent's {@code maxCostPerConversationUsd} sets, and the tighter of
     * the two wins. A client that sends the key itself can only lower the ceiling
     * on its own turn, never raise anybody's.
     */
    public static final String CONTEXT_MAX_COST_PER_FIRE = "scheduleMaxCostPerFire";

    /**
     * Context key naming the fire a scheduled turn belongs to: the run that a
     * {@code toolQuotas} rule with {@code window: "RUN"} counts within. Set by the
     * scheduler on every fire's turn (and the startup turn of a conversation the
     * fire creates).
     */
    public static final String CONTEXT_FIRE_ID = "scheduleFireId";

    // -- Security --
    private double maxCostPerFire = -1.0; // <= 0 = unlimited (Postgres stores 0 as NULL)
    /**
     * Stored, returned and kept on a PUT that omits it, but nothing checks it.
     * Whether an agent may book its own check-backs is decided by its LLM task
     * whitelisting the {@code schedule_followup} tool, not by a flag on a schedule.
     *
     * @deprecated not read; do not build on it
     */
    @Deprecated(since = "6.8.0")
    private boolean allowSelfScheduling;
    // Whether a deserialized body carried allowSelfScheduling at all. A primitive
    // cannot say "absent", and a PUT from a client that does not know the field
    // (the Manager's schedule editor) must keep the stored value rather than reset
    // it to false. No bean accessor, so it never reaches JSON or storage.
    private transient boolean allowSelfSchedulingProvided;
    private String createdBy;
    /**
     * The creator's team subjects when the schedule was created, so a fire can
     * re-check that the creator may still USE the agent — honouring a share with
     * one of their teams — with no request (and no token) around. Stamped from the
     * authenticated caller on create and carried over on update; never taken from a
     * request body.
     */
    private List<String> creatorTeams;
    /** Whether the creator was an administrator when the schedule was created. */
    private boolean creatorAdmin;

    // -- Lifecycle --
    /**
     * Why the system disabled this schedule, or {@code null} when it is enabled or
     * a person disabled it. Lets a redeploy re-enable exactly the schedules its
     * undeploy disabled ({@link #DISABLED_BY_UNDEPLOY}) and leave alone the ones a
     * user switched off — or that lost their access
     * ({@link #DISABLED_ACCESS_REVOKED}).
     */
    private String disabledReason;

    /** {@link #disabledReason}: the agent was undeployed. */
    public static final String DISABLED_BY_UNDEPLOY = "agent-undeployed";
    /**
     * {@link #disabledReason}: at fire time the creator could no longer use the
     * agent.
     */
    public static final String DISABLED_ACCESS_REVOKED = "access-revoked";
    /**
     * {@link #disabledReason}: the fire completed but its cron has no further
     * match, so there is nothing left to arm.
     */
    public static final String DISABLED_NO_NEXT_FIRE = "no-next-fire";

    // -- Metadata --
    private Map<String, Object> metadata;
    // Same idea as allowSelfSchedulingProvided: tells an explicit "metadata": null
    // (clear it) apart from a body that never named the field (keep it).
    private transient boolean metadataProvided;
    private Instant createdAt;
    private Instant updatedAt;

    // -- Computed (serialized to API clients, but never persisted) --
    //
    // `transient` is a Java-serialization marker and does NOT stop Jackson: this
    // project does not enable PROPAGATE_TRANSIENT_MARKER, so the field is part of
    // the JSON both ways. That is wanted for the API (the Manager renders it), but
    // it also meant a PUT echoing a GET body stored a stale description; the stores
    // therefore strip it explicitly on write.
    private transient String cronDescription;
    // Warnings the create response carries (a recurring schedule with no cost cap,
    // for one). Response-only like cronDescription: the stores never write it.
    private transient List<String> warnings;
    // Set on the in-memory copy a manual "fire now" claimed; never serialized or
    // stored.
    @JsonIgnore
    private transient boolean manualFire;
    // When the poller (or a manual fire) handed this copy to the fire executor: the
    // origin of the watchdog that interrupts the fire, and so of the give-up time
    // of
    // its turn. Never serialized or stored.
    @JsonIgnore
    private transient Instant dispatchedAt;

    /**
     * The conversation the first attempt of a due occurrence started, for
     * {@code conversationStrategy=new}, and the run it belongs to
     * ({@code ScheduleFireExecutor.runIdOf}). A retry of the same occurrence
     * continues that conversation instead of starting another, so the occurrence's
     * idempotency key — which is scoped to one conversation — finds a turn that
     * committed late. A manual fire records its own run here whatever its strategy,
     * so a polled retry of it keeps that run's key. Written by the fire path alone
     * ({@link ai.labs.eddi.engine.schedule.IScheduleStore#recordOccurrenceConversation});
     * never read from or written to JSON, so a client can neither see nor set it.
     * Absent on rows written before it existed, which reads as "none".
     */
    @JsonIgnore
    private String occurrenceRunId;

    /** @see #occurrenceRunId */
    @JsonIgnore
    private String occurrenceConversationId;

    public ScheduleConfiguration() {
    }

    // --- Getters & Setters ---

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public TriggerType getTriggerType() {
        return triggerType;
    }

    public void setTriggerType(TriggerType triggerType) {
        this.triggerType = triggerType;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public int getAgentVersion() {
        return agentVersion;
    }

    public void setAgentVersion(int agentVersion) {
        this.agentVersion = agentVersion;
    }

    public String getEnvironment() {
        return environment;
    }

    public void setEnvironment(String environment) {
        this.environment = environment;
    }

    /**
     * The environment a schedule with this {@code environment} value fires in:
     * {@code production} when the value is absent, blank or not a known
     * environment. One place, because the fire and the deploy/undeploy hooks have
     * to agree on it: a hook that read the value differently would switch off a
     * schedule whose agent is still deployed where it fires.
     */
    public static Deployment.Environment resolveEnvironment(String environment) {
        if (environment == null || environment.isBlank()) {
            return Deployment.Environment.production;
        }
        try {
            return Deployment.Environment.valueOf(environment.toLowerCase());
        } catch (IllegalArgumentException e) {
            return Deployment.Environment.production;
        }
    }

    /**
     * @deprecated stored but not read; the property has no effect
     */
    @Deprecated(since = "6.8.0")
    public String getTenantId() {
        return tenantId;
    }

    /**
     * @deprecated stored but not read; the property has no effect
     */
    @Deprecated(since = "6.8.0")
    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public String getCronExpression() {
        return cronExpression;
    }

    public void setCronExpression(String cronExpression) {
        this.cronExpression = cronExpression;
    }

    public Long getHeartbeatIntervalSeconds() {
        return heartbeatIntervalSeconds;
    }

    public void setHeartbeatIntervalSeconds(Long heartbeatIntervalSeconds) {
        this.heartbeatIntervalSeconds = heartbeatIntervalSeconds;
    }

    public String getOneTimeAt() {
        return oneTimeAt;
    }

    public void setOneTimeAt(String oneTimeAt) {
        this.oneTimeAt = oneTimeAt;
    }

    public String getTimeZone() {
        return timeZone;
    }

    public void setTimeZone(String timeZone) {
        this.timeZone = timeZone;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getConversationStrategy() {
        return conversationStrategy;
    }

    public void setConversationStrategy(String conversationStrategy) {
        this.conversationStrategy = conversationStrategy;
    }

    public String getPersistentConversationId() {
        return persistentConversationId;
    }

    public void setPersistentConversationId(String persistentConversationId) {
        this.persistentConversationId = persistentConversationId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Instant getNextFire() {
        return nextFire;
    }

    public void setNextFire(Instant nextFire) {
        this.nextFire = nextFire;
    }

    public Instant getLastFired() {
        return lastFired;
    }

    public void setLastFired(Instant lastFired) {
        this.lastFired = lastFired;
    }

    public FireStatus getFireStatus() {
        return fireStatus;
    }

    public void setFireStatus(FireStatus fireStatus) {
        this.fireStatus = fireStatus;
    }

    public String getClaimedBy() {
        return claimedBy;
    }

    public void setClaimedBy(String claimedBy) {
        this.claimedBy = claimedBy;
    }

    public Instant getClaimedAt() {
        return claimedAt;
    }

    public void setClaimedAt(Instant claimedAt) {
        this.claimedAt = claimedAt;
    }

    public String getFireId() {
        return fireId;
    }

    public void setFireId(String fireId) {
        this.fireId = fireId;
    }

    public int getFailCount() {
        return failCount;
    }

    public void setFailCount(int failCount) {
        this.failCount = failCount;
    }

    public Instant getNextRetryAt() {
        return nextRetryAt;
    }

    public void setNextRetryAt(Instant nextRetryAt) {
        this.nextRetryAt = nextRetryAt;
    }

    public double getMaxCostPerFire() {
        return maxCostPerFire;
    }

    public void setMaxCostPerFire(double maxCostPerFire) {
        this.maxCostPerFire = maxCostPerFire;
    }

    /**
     * @deprecated stored but not read; the property has no effect
     */
    @Deprecated(since = "6.8.0")
    public boolean isAllowSelfScheduling() {
        return allowSelfScheduling;
    }

    /**
     * @deprecated stored but not read; the property has no effect
     */
    @Deprecated(since = "6.8.0")
    public void setAllowSelfScheduling(boolean allowSelfScheduling) {
        this.allowSelfScheduling = allowSelfScheduling;
        this.allowSelfSchedulingProvided = true;
    }

    /**
     * True once {@link #setAllowSelfScheduling} has been called — for a request
     * body, when the JSON named the field. Deliberately not a bean getter.
     */
    public boolean hasAllowSelfScheduling() {
        return allowSelfSchedulingProvided;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public List<String> getCreatorTeams() {
        return creatorTeams;
    }

    public void setCreatorTeams(List<String> creatorTeams) {
        this.creatorTeams = creatorTeams;
    }

    public boolean isCreatorAdmin() {
        return creatorAdmin;
    }

    public void setCreatorAdmin(boolean creatorAdmin) {
        this.creatorAdmin = creatorAdmin;
    }

    public String getDisabledReason() {
        return disabledReason;
    }

    public void setDisabledReason(String disabledReason) {
        this.disabledReason = disabledReason;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
        this.metadataProvided = true;
    }

    /**
     * True once {@link #setMetadata} has been called, with any value including null
     * — for a request body, when the JSON named the field. Deliberately not a bean
     * getter.
     */
    public boolean hasMetadata() {
        return metadataProvided;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getCronDescription() {
        return cronDescription;
    }

    @JsonIgnore
    public boolean isManualFire() {
        return manualFire;
    }

    @JsonIgnore
    public void setManualFire(boolean manualFire) {
        this.manualFire = manualFire;
    }

    @JsonIgnore
    public Instant getDispatchedAt() {
        return dispatchedAt;
    }

    @JsonIgnore
    public void setDispatchedAt(Instant dispatchedAt) {
        this.dispatchedAt = dispatchedAt;
    }

    @JsonIgnore
    public String getOccurrenceRunId() {
        return occurrenceRunId;
    }

    @JsonIgnore
    public void setOccurrenceRunId(String occurrenceRunId) {
        this.occurrenceRunId = occurrenceRunId;
    }

    @JsonIgnore
    public String getOccurrenceConversationId() {
        return occurrenceConversationId;
    }

    @JsonIgnore
    public void setOccurrenceConversationId(String occurrenceConversationId) {
        this.occurrenceConversationId = occurrenceConversationId;
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getWarnings() {
        return warnings;
    }

    public void setWarnings(List<String> warnings) {
        this.warnings = warnings;
    }

    public void setCronDescription(String cronDescription) {
        this.cronDescription = cronDescription;
    }
}
