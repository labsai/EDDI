/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.model;

import ai.labs.eddi.engine.memory.model.ContinuationArm;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.Set;
import java.util.HashMap;
import java.util.Map;

/**
 * @author ginccc
 */
public class InputData {
    private String input = "";
    private Map<String, Context> context = new HashMap<>();

    /**
     * The caller's requested turn budget (the {@code X-EDDI-Turn-Deadline-Ms}
     * header), set by the REST layer. Never read from or written to a request body.
     */
    @JsonIgnore
    private Long requestedTurnDeadlineMs;

    /**
     * The caller's {@code Idempotency-Key} (or {@code X-EDDI-Request-Id}), already
     * validated by the REST layer. Header-only: never read from or written to a
     * request body.
     */
    @JsonIgnore
    private String idempotencyKey;

    /**
     * When the HTTP request carrying this input reached the server (epoch ms), set
     * by the REST layer. Time the request spent waiting for a thread counts against
     * the caller's patience, so budgets start here. Header-side only: never read
     * from or written to a request body.
     */
    @JsonIgnore
    private Long requestArrivalEpochMs;

    /**
     * When the caller stops waiting for this turn's answer (epoch ms), set by a
     * REST surface that answers with a timeout at that point. A turn still queued
     * then is not run: its caller already has its {@code 408}. Never read from or
     * written to a request body.
     */
    @JsonIgnore
    private Long callerGivesUpAtEpochMs;

    /**
     * Set only when the engine runs a self-continuation turn
     * ({@code CONTINUE_CONVERSATION}): its number, which the turn's step records so
     * a re-delivered continuation is recognised and {@code maxContinuations} can be
     * counted. Never read from or written to a request body — a client cannot claim
     * a turn is a continuation.
     */
    @JsonIgnore
    private Integer continuationNumber;

    /**
     * Set only with {@link #continuationNumber}: whether the continuation's chain
     * was booked by an administrator, as its schedule recorded it ({@code null} for
     * a chain booked before that was recorded). Engine-only, like the number.
     */
    @JsonIgnore
    private Boolean continuationBookedByAdmin;

    /**
     * Set only with {@link #continuationNumber}: what identifies the fired
     * continuation, so the turn is not run when it was withdrawn while the turn was
     * queued. Engine-only, like the number.
     */
    @JsonIgnore
    private ContinuationArm continuationArm;

    /**
     * Set only by a schedule fire ({@code ScheduleFireExecutor}): the schedule's
     * creator was an administrator when they created it, which is what the fire's
     * own {@code USE} check admits it by ({@code creatorAdmin}). The turn runs with
     * no caller; a continuation it books is then an administrator's booking, so the
     * chain runs on the schedule's stored {@code creatorAdmin} snapshot, as the
     * fire itself was admitted, instead of being re-checked against the user the
     * schedule runs as. Engine-only: never read from or written to a request body.
     */
    @JsonIgnore
    private boolean startedByAdminSchedule;

    /**
     * Set only by the engine, for a key that names one unit of work for good and is
     * never reused — a scheduled occurrence's ({@code ScheduleFireExecutor}). Such
     * a turn is not run when any stored step of its conversation already recorded
     * the key, however long ago and with {@code eddi.turns.idempotency.ttl-seconds}
     * at {@code 0} too. Never read from or written to a request body: a request key
     * may be reused once the TTL has passed.
     */
    @JsonIgnore
    private boolean idempotencyKeyPermanent;

    public InputData() {
    }

    @JsonIgnore
    public ContinuationArm getContinuationArm() {
        return continuationArm;
    }

    @JsonIgnore
    public void setContinuationArm(ContinuationArm continuationArm) {
        this.continuationArm = continuationArm;
    }

    @JsonIgnore
    public Boolean getContinuationBookedByAdmin() {
        return continuationBookedByAdmin;
    }

    @JsonIgnore
    public void setContinuationBookedByAdmin(Boolean continuationBookedByAdmin) {
        this.continuationBookedByAdmin = continuationBookedByAdmin;
    }

    @JsonIgnore
    public boolean isStartedByAdminSchedule() {
        return startedByAdminSchedule;
    }

    @JsonIgnore
    public void setStartedByAdminSchedule(boolean startedByAdminSchedule) {
        this.startedByAdminSchedule = startedByAdminSchedule;
    }

    @JsonIgnore
    public boolean isIdempotencyKeyPermanent() {
        return idempotencyKeyPermanent;
    }

    @JsonIgnore
    public void setIdempotencyKeyPermanent(boolean idempotencyKeyPermanent) {
        this.idempotencyKeyPermanent = idempotencyKeyPermanent;
    }

    @JsonIgnore
    public Integer getContinuationNumber() {
        return continuationNumber;
    }

    @JsonIgnore
    public void setContinuationNumber(Integer continuationNumber) {
        this.continuationNumber = continuationNumber;
    }

    @JsonIgnore
    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    @JsonIgnore
    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public InputData(String input, Map<String, Context> context) {
        this.input = input;
        this.context = context;
    }

    public String getInput() {
        return input;
    }

    public void setInput(String input) {
        this.input = input;
    }

    public Map<String, Context> getContext() {
        return context;
    }

    public void setContext(Map<String, Context> context) {
        this.context = context;
    }

    /**
     * Set only for work of a group discussion, a member's turn or a delegation from
     * one: while other people take part in it, this turn runs only if every turn
     * stored in the conversation belongs to one of these discussions (a member's
     * turn of it, or handed over from it) and ran as a shared one
     * ({@code DiscussionAudience}). Checked on the history the turn will run on,
     * under the conversation's turn order and again when it is about to start, so a
     * turn its user sends in between and a person who joins in between are both
     * seen. Never read from or written to a request body.
     */
    @JsonIgnore
    private Set<String> historyAudience;

    @JsonIgnore
    public Set<String> getHistoryAudience() {
        return historyAudience;
    }

    @JsonIgnore
    public void setHistoryAudience(Set<String> historyAudience) {
        this.historyAudience = historyAudience == null ? null : Set.copyOf(historyAudience);
    }

    @JsonIgnore
    public Long getRequestedTurnDeadlineMs() {
        return requestedTurnDeadlineMs;
    }

    @JsonIgnore
    public void setRequestedTurnDeadlineMs(Long requestedTurnDeadlineMs) {
        this.requestedTurnDeadlineMs = requestedTurnDeadlineMs;
    }

    @JsonIgnore
    public Long getRequestArrivalEpochMs() {
        return requestArrivalEpochMs;
    }

    @JsonIgnore
    public void setRequestArrivalEpochMs(Long requestArrivalEpochMs) {
        this.requestArrivalEpochMs = requestArrivalEpochMs;
    }

    @JsonIgnore
    public Long getCallerGivesUpAtEpochMs() {
        return callerGivesUpAtEpochMs;
    }

    @JsonIgnore
    public void setCallerGivesUpAtEpochMs(Long callerGivesUpAtEpochMs) {
        this.callerGivesUpAtEpochMs = callerGivesUpAtEpochMs;
    }
}
