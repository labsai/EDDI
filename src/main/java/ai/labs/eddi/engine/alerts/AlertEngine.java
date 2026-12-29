/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.engine.alerts.model.AlertCondition;
import ai.labs.eddi.engine.alerts.model.AlertEvent;
import ai.labs.eddi.engine.alerts.model.AlertEvent.Delivery;
import ai.labs.eddi.engine.alerts.model.AlertMatch;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.alerts.model.DeliveryTarget;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard.Admission;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.engine.security.ConversationReviewPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Matches inputs against the cached rules and fires: dedupe, throttle, outbox
 * row, delivery. Runs on the alert worker only (see {@link AlertDispatcher}).
 *
 * <h3>Order of a fire</h3>
 * <ol>
 * <li>Insert the event with its {@code dedupeKey}; a duplicate in the same
 * window is refused by the store's unique index — on any replica — and counted
 * on the first event instead.</li>
 * <li>Count it in the rule's window (atomic in the store).</li>
 * <li>Within {@code maxPerWindow}: deliver now. Past it: hold it for the digest
 * ({@code DIGEST_PENDING}), or keep it in the inbox only when the rule has no
 * digest. A rule with no targets is inbox-only from the start.</li>
 * </ol>
 * The row is inserted with {@code nextAttemptAt = now + claimLease}, so a crash
 * between 1 and 3 leaves an event the maintenance job delivers after the lease.
 */
@ApplicationScoped
public class AlertEngine {

    private static final Logger LOGGER = Logger.getLogger(AlertEngine.class);

    private final AlertRuleCache ruleCache;
    private final IAlertEventStore eventStore;
    private final AlertDeliveryService deliveryService;
    private final AlertSettings settings;
    private final AlertMetrics metrics;
    private final ConversationReviewPolicy reviewPolicy;
    private final IConversationRatingStore ratingStore;
    private final ErasureGuard erasureGuard;
    private final Clock clock;

    /**
     * Where first deliveries run, off the alert worker (see
     * {@link AlertDeliveryStage}). Field-injected; null in tests built with
     * {@code new}, which then deliver inline.
     */
    @Inject
    AlertDeliveryStage deliveryStage;

    @Inject
    public AlertEngine(AlertRuleCache ruleCache, IAlertEventStore eventStore, AlertDeliveryService deliveryService, AlertSettings settings,
            AlertMetrics metrics, ConversationReviewPolicy reviewPolicy, IConversationRatingStore ratingStore, ErasureGuard erasureGuard) {
        this(ruleCache, eventStore, deliveryService, settings, metrics, reviewPolicy, ratingStore, erasureGuard, Clock.systemUTC());
    }

    AlertEngine(AlertRuleCache ruleCache, IAlertEventStore eventStore, AlertDeliveryService deliveryService, AlertSettings settings,
            AlertMetrics metrics, ConversationReviewPolicy reviewPolicy, IConversationRatingStore ratingStore, ErasureGuard erasureGuard,
            Clock clock) {
        this.erasureGuard = erasureGuard;
        this.ratingStore = ratingStore;
        this.ruleCache = ruleCache;
        this.eventStore = eventStore;
        this.deliveryService = deliveryService;
        this.settings = settings;
        this.metrics = metrics;
        this.reviewPolicy = reviewPolicy;
        this.clock = clock;
    }

    public void evaluateRating(ConversationRating rating) {
        // The work may have waited in the queue while the rating was erased (GDPR) or
        // changed: evaluate only the rating as it still is, and re-check after the
        // event is written, because an erasure can fall between the two.
        // A rating of an erased user or conversation (GDPR) is not evaluated at all.
        // The admission goes on to the post-write check of every event written for it.
        Admission admission = admit(rating.userId(), rating.conversationId(), rating.updatedAt());
        if (!allowed(admission) || !stillCurrent(rating)) {
            return;
        }
        for (AlertRule rule : ruleCache.rulesFor(rating.agentId())) {
            AlertMatchers.matchRating(rule, rating).ifPresent(match -> {
                // An excerpt is stored with the rater's keyed subject, so the rater's
                // erasure finds and verifies it directly. Without a key there is no
                // excerpt: it could not be found again.
                String subject = match.commentExcerpt() == null || erasureGuard == null ? null : raterSubject(rating);
                AlertMatch stored = erasureGuard != null && subject == null && match.commentExcerpt() != null
                        ? match.withoutCommentExcerpt()
                        : match;
                fire(rule, stored, rating.agentId(), rating.agentVersion(), rating.conversationId(), subject,
                        event -> afterRatingInsert(rating, admission, event));
            });
        }
    }

    /**
     * The rater's keyed subject ({@link ErasureGuard#subjectKey}), or null when it
     * cannot be computed (no rater, or the tombstone key fails closed).
     */
    private String raterSubject(ConversationRating rating) {
        if (rating.userId() == null) {
            return null;
        }
        try {
            return erasureGuard.subjectKey(rating.userId());
        } catch (RuntimeException e) {
            LOGGER.warnf("No erasure key for a rating alert; storing it without the comment excerpt: %s", e.getMessage());
            return null;
        }
    }

    /**
     * {@code true} when the rating still exists unchanged; without a rating store,
     * always.
     */
    boolean stillCurrent(ConversationRating rating) {
        if (ratingStore == null || rating.id() == null) {
            return true;
        }
        Optional<ConversationRating> now = ratingStore.readById(rating.id());
        return now.isPresent() && Objects.equals(now.get().updatedAt(), rating.updatedAt());
    }

    /**
     * After the event is written: if the rating has been erased meanwhile, the
     * erasure's own sweep may have run before this event existed, so the excerpt is
     * blanked here — before anything is delivered.
     */
    private AlertEvent afterRatingInsert(ConversationRating rating, Admission admission, AlertEvent stored) {
        if (stored.match() == null || stored.match().commentExcerpt() == null) {
            return stored;
        }
        // The erasure guarantee first: an erasure of the user or conversation that
        // started while the event was written removes the excerpt (or leaves a
        // pending removal that keeps that erasure failed until it is gone).
        if (guardRemoved(stored, admission)) {
            return stored.withMatch(stored.match().withoutCommentExcerpt(), stored.subjectUserId());
        }
        if (ratingStore == null || rating.id() == null || ratingStore.readById(rating.id()).isPresent()) {
            return stored;
        }
        // The rating alone was erased. Runs before this event's first delivery and
        // before the maintenance pass may retry it (its nextAttemptAt is a claim lease
        // away), so no send claim exists yet: the conditional redaction cannot be
        // skipped, and nothing waits on itself.
        eventStore.redactRatingComment(stored.id(), clock.instant());
        return stored.withMatch(stored.match().withoutCommentExcerpt(), stored.subjectUserId());
    }

    public void evaluateTurn(TurnOutcome outcome) {
        for (AlertRule rule : ruleCache.rulesFor(outcome.agentId())) {
            AlertMatchers.matchTurn(rule, outcome)
                    .ifPresent(match -> fire(rule, match, outcome.agentId(), outcome.agentVersion(), outcome.conversationId()));
        }
    }

    /**
     * Matches a finished turn against the agent's OUTPUT_MATCH rules. The runtime
     * value goes into the alert only when the rule asks for it and the agent
     * version the conversation ran on has conversation review enabled; otherwise
     * the alert names the path, the comparison and the rule's constant only.
     */
    public void evaluateOutput(TurnSnapshot snapshot) {
        ruleCache.loadOutputNeeds(snapshot.agentId());
        for (AlertRule rule : ruleCache.rulesFor(snapshot.agentId())) {
            if (!AlertMatchers.applies(rule, AlertSource.OUTPUT_MATCH, snapshot.agentId()) || rule.condition() == null
                    || !OutputMatcher.matches(rule.condition(), snapshot)) {
                continue;
            }
            String value = null;
            Admission admission = null;
            // Content of an erased conversation, or captured before an erasure of its
            // user, is never stored (the durable tombstones of ErasureGuard).
            if (Boolean.TRUE.equals(rule.condition().includeValue()) && reviewEnabled(snapshot)) {
                admission = admit(snapshot.userId(), snapshot.conversationId(), snapshot.capturedAt());
                if (allowed(admission)) {
                    value = OutputMatcher.resolve(rule.condition().path(), snapshot)
                            .map(v -> OutputMatcher.render(v, AlertMatch.MAX_COMMENT_EXCERPT)).orElse(null);
                }
            }
            Admission valueAdmission = admission;
            // Whose conversation a stored value came from — internal, so erasure can find
            // it.
            String subject = value == null ? null : snapshot.userId();
            fire(rule, AlertMatch.output(OutputMatcher.describe(rule.condition()), value), snapshot.agentId(), snapshot.agentVersion(),
                    snapshot.conversationId(), subject, stored -> afterOutputInsert(valueAdmission, stored));
        }
    }

    /**
     * After the event is written: an erasure that started while it was being
     * written may have swept before the event existed, so the value and its subject
     * are removed here, before delivery (see {@link ErasureGuard#afterWrite}).
     */
    private AlertEvent afterOutputInsert(Admission admission, AlertEvent stored) {
        if (stored.match() == null || stored.match().value() == null || !guardRemoved(stored, admission)) {
            return stored;
        }
        return stored.withMatch(stored.match().withoutValue(), null);
    }

    /**
     * The guard's admission of a write; null without a guard (everything allowed).
     */
    private Admission admit(String userId, String conversationId, Instant capturedAt) {
        return erasureGuard == null ? null : erasureGuard.beforeWrite(userId, conversationId, capturedAt);
    }

    private static boolean allowed(Admission admission) {
        return admission == null || admission.allowed();
    }

    /**
     * {@code true} when the guard removed the event's personal content (or recorded
     * its removal as pending). Before delivery, so no send claim on the event can
     * exist yet and the conditional redaction is not skipped.
     */
    private boolean guardRemoved(AlertEvent stored, Admission admission) {
        return admission != null && erasureGuard.afterWrite(AlertErasureWriter.NAME, stored.id(), admission,
                () -> AlertErasureWriter.removeContent(eventStore, stored.id(), clock.instant()));
    }

    private boolean reviewEnabled(TurnSnapshot snapshot) {
        return reviewPolicy != null && reviewPolicy.reviewOf(snapshot.agentId(), snapshot.agentVersion()).isPresent();
    }

    /**
     * Reports a source watch occurrence to the WATCH rules that ask for it. The
     * dedupe key names the watch, the event, the source and the UTC day, so a rule
     * alerts once a day for each, on however many nodes it is reported.
     */
    public void evaluateWatch(WatchOccurrence occurrence) {
        for (AlertRule rule : ruleCache.watchRules()) {
            AlertCondition condition = rule.condition();
            if (!rule.enabled() || condition == null || condition.watchEvents() == null
                    || !condition.watchEvents().contains(occurrence.event())
                    || condition.watchIds() != null && !condition.watchIds().isEmpty()
                            && !condition.watchIds().contains(occurrence.watchId())) {
                continue;
            }
            AlertMatch match = AlertMatch.watch(List.of(occurrence.describe()), occurrence.watchId(), occurrence.event(),
                    occurrence.sourceId(), occurrence.count());
            String subject = "watch:" + occurrence.watchId() + ":" + occurrence.event()
                    + (occurrence.sourceId() == null ? "" : ":" + occurrence.sourceId()) + "@" + occurrence.day();
            fire(rule, match, null, null, null, null, UnaryOperator.identity(), subject, true);
        }
    }

    /**
     * Records and, within the throttle, delivers one alert.
     *
     * @return the event as stored after this fire, or empty when it was a duplicate
     */
    Optional<AlertEvent> fire(AlertRule rule, AlertMatch match, String agentId, Integer agentVersion, String conversationId) {
        return fire(rule, match, agentId, agentVersion, conversationId, null, UnaryOperator.identity());
    }

    /**
     * @param subjectUserId
     *            internal: the conversation owner of a stored output value
     * @param afterInsert
     *            runs on the stored event before anything is delivered and returns
     *            the event to continue with
     */
    Optional<AlertEvent> fire(AlertRule rule, AlertMatch match, String agentId, Integer agentVersion, String conversationId,
                              String subjectUserId, UnaryOperator<AlertEvent> afterInsert) {
        return fire(rule, match, agentId, agentVersion, conversationId, subjectUserId, afterInsert, conversationId, false);
    }

    /**
     * Records and, within the throttle, delivers one {@code HEALTH} alert — called
     * by the Agent Health evaluation after a rollup pass, on its own thread. Goes
     * through the same dedupe, throttle, digest and outbox as every other alert.
     *
     * @param condition
     *            what fired ({@code status}, {@code burn},
     *            {@code trend:<measure>}): part of the dedupe key, so two
     *            conditions of one agent in one window are two alerts, and one
     *            condition reported twice in a window (two nodes) is one
     * @return the event as stored, or empty when it was a duplicate
     */
    public Optional<AlertEvent> fireHealth(AlertRule rule, AlertMatch match, String agentId, String condition) {
        return fireHealth(rule, match, agentId, condition, null);
    }

    /**
     * As {@link #fireHealth(AlertRule, AlertMatch, String, String)}, for one
     * <em>transition</em>: with a non-null {@code transition} (what the evaluation
     * started from, e.g. the evaluation time of the stored state it read) the
     * dedupe key names the transition and no throttle window, so a retry of the
     * same transition — after an interruption between recording the event and
     * storing the new state — is a duplicate in whichever window it runs, while the
     * next transition of the same condition (a later starting state) is a new
     * alert.
     *
     * @param transition
     *            identity of the state the transition left; null keys the alert by
     *            the throttle window alone
     */
    public Optional<AlertEvent> fireHealth(AlertRule rule, AlertMatch match, String agentId, String condition, String transition) {
        return fire(rule, match, agentId, null, null, null, UnaryOperator.identity(),
                transition == null ? "health:" + condition : "health:" + condition + "@" + transition, transition != null);
    }

    private Optional<AlertEvent> fire(AlertRule rule, AlertMatch match, String agentId, Integer agentVersion, String conversationId,
                                      String subjectUserId, UnaryOperator<AlertEvent> afterInsert, String dedupeSubject,
                                      boolean windowless) {
        Instant now = clock.instant();
        AlertRule.Throttle throttle = rule.effectiveThrottle();
        Duration window = Duration.ofMinutes(Math.max(1, throttle.windowMinutes()));
        Instant windowStart = windowStart(now, window);

        List<Delivery> deliveries = new ArrayList<>();
        for (DeliveryTarget target : rule.delivery()) {
            deliveries.add(Delivery.pending(target));
        }
        AlertEvent event = new AlertEvent(null, rule.id(), rule.name(), rule.source(), AlertEvent.Kind.ALERT, agentId, agentVersion,
                conversationId, now, AlertMatchers.summary(rule, match, agentId, agentVersion), match, deliveries, AlertEvent.State.PENDING,
                deliveries.isEmpty() ? null : now.plus(settings.claimLease()),
                dedupeKey(rule.id(), agentId, dedupeSubject, windowless ? Instant.EPOCH : windowStart), 0,
                null, null, null, null, 0, subjectUserId, null);

        Optional<AlertEvent> inserted = eventStore.insert(event);
        if (inserted.isEmpty()) {
            metrics.deduplicated();
            return Optional.empty();
        }
        AlertEvent stored = afterInsert.apply(inserted.get());
        metrics.fired(rule.source());
        long count = eventStore.incrementWindow(rule.id(), windowStart, windowStart.plus(window.multipliedBy(2)));

        if (deliveries.isEmpty()) {
            return eventStore.updateDelivery(stored.withDelivery(deliveries, AlertEvent.State.INBOX_ONLY, null), stored.version());
        }
        if (count > throttle.maxPerWindow()) {
            metrics.throttled();
            AlertEvent.State held = rule.effectiveDigest() == AlertRule.DigestMode.NONE
                    ? AlertEvent.State.INBOX_ONLY
                    : AlertEvent.State.DIGEST_PENDING;
            return eventStore.updateDelivery(stored.withDelivery(deliveries, held, null), stored.version());
        }
        if (deliveryStage != null) {
            // The send leaves the alert worker, whose queue is the GDPR drain barrier: an
            // erasure waits for this write, not for Slack or a webhook. The guard check
            // runs again right before the send, in case an erasure started meanwhile.
            AlertEvent written = stored;
            deliveryStage.submit(() -> deliver(afterInsert.apply(written), rule));
            return Optional.of(stored);
        }
        return deliver(stored, rule);
    }

    private Optional<AlertEvent> deliver(AlertEvent stored, AlertRule rule) {
        Optional<AlertEvent> delivered = deliveryService.deliver(stored, rule);
        if (delivered.isEmpty()) {
            LOGGER.debugf("Alert %s was updated by another writer during its first delivery", sanitize(stored.id()));
        }
        return delivered;
    }

    /**
     * The start of the fixed window {@code now} falls into, aligned to the epoch.
     */
    static Instant windowStart(Instant now, Duration window) {
        long size = window.toMillis();
        return Instant.ofEpochMilli(Math.floorDiv(now.toEpochMilli(), size) * size);
    }

    static String dedupeKey(String ruleId, String agentId, String conversationId, Instant windowStart) {
        return ruleId + "|" + (agentId == null ? "-" : agentId) + "|" + (conversationId == null ? "-" : conversationId) + "|"
                + windowStart.toEpochMilli();
    }
}
