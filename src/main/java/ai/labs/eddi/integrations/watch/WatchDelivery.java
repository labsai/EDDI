/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult;
import ai.labs.eddi.engine.runtime.internal.handoff.TeamHandoffService;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.EventDispatcher;
import ai.labs.eddi.integrations.channels.EventDispatcher.AgentTurn;
import ai.labs.eddi.integrations.channels.EventDispatcher.Category;
import ai.labs.eddi.integrations.channels.EventDispatcher.Origin;
import ai.labs.eddi.integrations.channels.EventDispatcher.Outcome;
import ai.labs.eddi.integrations.channels.EventDispatcher.Refusal;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Change;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Delivery;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.DeliveryResult;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.WatchItem;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.CostKind;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Turns waiting items into agent turns and group discussions. Delivery is at
 * least once: a claim whose node died before the start was recorded expires and
 * is delivered again, under the same delivery id.
 * <p>
 * A {@code BACKLOG} target gets one task per item, filed through
 * {@link TeamHandoffService} and never by writing to a workspace: the team's
 * consent, intake mode, caps and duplicate check apply. The item's dedupe key
 * makes a repeated delivery a no-op there.
 * <p>
 * Feed text is untrusted. It reaches a template only as data, never as template
 * source.
 */
@ApplicationScoped
public class WatchDelivery {

    private static final Logger LOGGER = Logger.getLogger(WatchDelivery.class);

    public static final String TYPE_ITEMS = "ai.labs.eddi.watch.items";
    public static final String TYPE_ITEM_NEW = "ai.labs.eddi.watch.item.new";
    public static final String TYPE_ITEM_CHANGED = "ai.labs.eddi.watch.item.changed";

    /** Synthetic principal of the turns a watch starts. */
    public static final String USER_PREFIX = "watch:";
    /** Context key that names the integration on a turn. */
    public static final String INTEGRATION_CONTEXT_KEY = "watchIntegrationId";

    /**
     * How long a claim may stay without a recorded result before it is delivered
     * again. A claim only spans the start of the work, not the work itself.
     */
    static final Duration CLAIM_LEASE = Duration.ofMinutes(10);
    private static final Duration PAUSED_RETRY = Duration.ofSeconds(60);
    private static final Duration MAX_RETRY = Duration.ofHours(24);
    /** A screening refusal (such as a used-up team budget) is asked again later. */
    private static final Duration SCREENED_RETRY = Duration.ofHours(1);

    private final IWatchItemLedger ledger;
    private final IWatchStateStore stateStore;
    private final EventDispatcher dispatcher;
    private final ChannelTargetRouter router;
    private final WatchMetrics metrics;
    private final TeamHandoffService handoffs;
    private final WatchCostSettlement costs;

    /** Null in tests built without one. */
    @Inject
    WatchAlerts alerts;

    Clock clock = Clock.systemUTC();

    @Inject
    public WatchDelivery(IWatchItemLedger ledger, IWatchStateStore stateStore, EventDispatcher dispatcher, ChannelTargetRouter router,
            WatchMetrics metrics, TeamHandoffService handoffs, WatchCostSettlement costs) {
        this.ledger = ledger;
        this.stateStore = stateStore;
        this.dispatcher = dispatcher;
        this.router = router;
        this.metrics = metrics;
        this.handoffs = handoffs;
        this.costs = costs;
    }

    /**
     * Delivers what is due, within the watch's limits, until {@code until}; the
     * first delivery is attempted even when reading used up the time.
     *
     * @param sources
     *            the source states, for the reservation shown with each item
     */
    void deliver(WatchIntegration integration, Map<String, SourceState> sources, Instant until) {
        // Items given up in this pass, reported once: a report per delivery would fill
        // the alert queue other sources share.
        var givenUp = new AtomicInteger();
        try {
            deliverDue(integration, sources, until, givenUp);
        } finally {
            if (givenUp.get() > 0) {
                alert(integration, WatchAlertEvent.ITEMS_FAILED, givenUp.get());
            }
        }
    }

    private void deliverDue(WatchIntegration integration, Map<String, SourceState> sources, Instant until, AtomicInteger givenUp) {
        String id = integration.id();
        WatchSettings settings = integration.settings();
        Instant now = clock.instant();
        int recovered = ledger.recoverExpired(id, now, now, settings.maxAttempts());
        if (recovered > 0) {
            LOGGER.warnf("Watch %s: %d item(s) were claimed and never recorded; they are delivered again", sanitize(id), recovered);
        }
        // What work started earlier has cost since, before the budget is looked at.
        costs.settle(id);
        int remaining = settings.maxItemsPerPoll();
        boolean perItem = perItem(integration);
        boolean first = true;
        while (remaining > 0 && !Thread.currentThread().isInterrupted() && (first || clock.instant().isBefore(until))) {
            first = false;
            now = clock.instant();
            LocalDate day = day(now);
            if (budgetExhausted(integration, day)) {
                noticeOnce(id, "budget:" + day, now, "the daily cost budget is used up; items wait for the next UTC day");
                return;
            }
            if (!stateStore.tryReserveDelivery(id, day, settings.maxDeliveriesPerDay())) {
                dailyLimitReached(integration, day, now);
                return;
            }
            Optional<Delivery> claimed;
            try {
                claimed = ledger.claim(id, perItem ? 1 : Math.min(settings.maxItems(), remaining), now, now.plus(CLAIM_LEASE));
            } catch (RuntimeException e) {
                try {
                    stateStore.releaseDelivery(id, day);
                } catch (RuntimeException again) {
                    e.addSuppressed(again);
                }
                throw e;
            }
            if (claimed.isEmpty()) {
                stateStore.releaseDelivery(id, day);
                return;
            }
            Delivery delivery = claimed.get();
            boolean retry = delivery.items().stream().anyMatch(i -> i.attempts() > 0);
            remaining -= delivery.items().size();
            if (!deliverOne(integration, delivery, sources, day, givenUp)) {
                return;
            }
            // One digest per poll; groups that are retried do not count.
            if (!perItem && !retry) {
                return;
            }
        }
    }

    private void dailyLimitReached(WatchIntegration integration, LocalDate day, Instant now) {
        alert(integration, WatchAlertEvent.DAILY_DELIVERY_LIMIT, integration.settings().maxDeliveriesPerDay());
        noticeOnce(integration.id(), "deliveries:" + day, now, "the daily delivery limit is reached; items wait for the next UTC day");
    }

    /**
     * A backlog target files one task per item, so a watch with one delivers item
     * by item whatever its mode says.
     */
    private static boolean perItem(WatchIntegration integration) {
        var targets = integration.configuration().getTargets();
        return integration.settings().perItem()
                || targets != null && targets.stream().anyMatch(t -> t != null && t.getType() == ChannelTarget.TargetType.BACKLOG);
    }

    /** @return false when the target is paused and no further delivery is tried */
    private boolean deliverOne(WatchIntegration integration, Delivery delivery, Map<String, SourceState> sources, LocalDate day,
                               AtomicInteger givenUp) {
        String id = integration.id();
        WatchSettings settings = integration.settings();
        List<WatchItem> items = delivery.items();
        boolean perItem = perItem(integration);
        String itemType = items.get(0).change() == Change.CHANGED ? TYPE_ITEM_CHANGED : TYPE_ITEM_NEW;
        String type = !perItem || items.size() > 1 ? TYPE_ITEMS : itemType;
        // A delivery claimed before the watch went item by item can hold several. It
        // goes
        // where its items go now, not past a target that takes single items.
        var resolved = router.resolveEventTarget(integration.configuration(), perItem ? itemType : type);
        ChannelTarget target = resolved == null ? null : resolved.target();
        if (target == null || target.getTargetId() == null) {
            stateStore.releaseDelivery(id, day);
            ledger.fail(id, delivery.claimToken(), "no target accepts " + type, clock.instant());
            givenUp.addAndGet(items.size());
            metrics.delivery("none", "permanent");
            return true;
        }
        if (target.getType() == ChannelTarget.TargetType.BACKLOG) {
            return fileInBacklog(integration, delivery, target.getTargetId(), day, givenUp);
        }
        Map<String, Object> event = event(id, delivery, type, settings, sources);
        boolean group = target.getType() == ChannelTarget.TargetType.GROUP;
        String kind = group ? "group" : "agent";
        String userId = USER_PREFIX + id;
        // Set when the turn was refused before it ran, possibly on this thread.
        var notRun = new AtomicBoolean();
        // Set once the items are marked delivered: a skip reported later queues them
        // again.
        var recorded = new AtomicBoolean();
        // Both the callback and the start can see a late skip; it is handled once.
        var requeued = new AtomicBoolean();
        Runnable requeue = () -> {
            if (requeued.compareAndSet(false, true)) {
                requeue(id, items, day);
            }
        };
        Outcome outcome;
        try {
            String fallback = question(integration, items, settings);
            String input = dispatcher.renderInput(settings.inputTemplate(), event, fallback, e -> LOGGER
                    .warnf("Watch %s: inputTemplate could not be rendered, using the default: %s", sanitize(id), sanitize(e.getMessage())));
            outcome = group
                    ? dispatcher.startGroupDiscussion(target.getTargetId(), input, userId, TurnOrigin.FEED)
                    : dispatcher.startAgentTurn(new AgentTurn(target.getTargetId(), userId, input, event,
                            new Origin("watch", INTEGRATION_CONTEXT_KEY, id, TurnOrigin.FEED), null, callback(id, notRun, recorded, requeue)));
        } catch (RuntimeException e) {
            outcome = new Outcome(null, null, Refusal.UNEXPECTED, e);
        }
        // A shutdown that interrupted the start must still be able to record it.
        boolean interrupted = Thread.interrupted();
        try {
            // Also when the turn was refused or skipped: starting its conversation can
            // already have called a model, and the item is offered again.
            costs.track(id, group ? outcome.groupConversationId() : outcome.conversationId(),
                    group ? CostKind.GROUP : CostKind.AGENT);
            if (outcome.accepted() && !notRun.get()) {
                ledger.complete(id, delivery.claimToken(),
                        new DeliveryResult(outcome.conversationId(), outcome.groupConversationId(), null, group ? target.getTargetId() : null),
                        clock.instant());
                recorded.set(true);
                if (notRun.get()) {
                    requeue.run();
                }
                metrics.delivery(kind, "started");
                LOGGER.infof("Watch %s: delivery %s of %d item(s) started %s %s", sanitize(id), sanitize(delivery.deliveryId()),
                        items.size(), group ? "group discussion" : "conversation",
                        sanitize(group ? outcome.groupConversationId() : outcome.conversationId()));
                return true;
            }
            stateStore.releaseDelivery(id, day);
            // Accepted and not run was skipped: it waits like one reported skipped later.
            boolean temporary = outcome.accepted() || outcome.refusal().category() == Category.TEMPORARY
                    || outcome.cause() instanceof ClusterUnavailableException || interrupted;
            String reason = outcome.accepted() ? "turn_skipped" : outcome.refusal().name().toLowerCase(Locale.ROOT);
            if (temporary) {
                ledger.release(id, delivery.claimToken(), clock.instant().plus(PAUSED_RETRY), reason);
                metrics.delivery(kind, "temporary");
                LOGGER.infof("Watch %s: delivery waits: %s", sanitize(id), reason);
                return false;
            }
            if (!outcome.accepted() && outcome.refusal().category() == Category.PERMANENT) {
                ledger.fail(id, delivery.claimToken(), reason, clock.instant());
                givenUp.addAndGet(items.size());
                metrics.delivery(kind, "permanent");
                LOGGER.warnf("Watch %s: delivery failed: %s", sanitize(id), reason);
                return true;
            }
            retryLater(integration, delivery, givenUp, kind, reason,
                    outcome.cause() == null ? "" : " (" + sanitize(outcome.cause().getMessage()) + ")");
            return true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Counts an attempt: asked again after a growing pause, then given up. */
    private void retryLater(WatchIntegration integration, Delivery delivery, AtomicInteger givenUp, String kind, String reason,
                            String detail) {
        String id = integration.id();
        int attempts = delivery.items().stream().mapToInt(WatchItem::attempts).max().orElse(0) + 1;
        if (attempts >= integration.settings().maxAttempts()) {
            givenUp.addAndGet(ledger.fail(id, delivery.claimToken(), reason, clock.instant()));
            metrics.delivery(kind, "failed");
        } else {
            Duration wait = Duration.ofSeconds((long) integration.settings().backoffBaseSeconds() << Math.min(attempts - 1, 20));
            ledger.reschedule(id, delivery.claimToken(), clock.instant().plus(wait.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : wait), reason);
            metrics.delivery(kind, "retry");
        }
        LOGGER.warnf("Watch %s: delivery attempt %d failed: %s%s", sanitize(id), attempts, reason, detail);
    }

    /**
     * Files each item of the delivery as a task of {@code groupId} and records each
     * on its own, with its own task reference. A delivery normally holds one item;
     * one claimed before the watch got a backlog target holds several.
     * <p>
     * Every task newly filed uses one of the day's deliveries. A slot in hand is
     * counted as used before the item is recorded, so a crash in between keeps it,
     * and the repeated filing is then a duplicate, which uses none.
     *
     * @return false when no more can be filed now
     */
    private boolean fileInBacklog(WatchIntegration integration, Delivery delivery, String groupId, LocalDate day, AtomicInteger givenUp) {
        String id = integration.id();
        String claim = delivery.claimToken();
        int dailyCap = integration.settings().maxDeliveriesPerDay();
        // The one the caller reserved for this delivery.
        boolean slot = true;
        // A shutdown that interrupted a filing must still be able to record it.
        boolean interrupted = false;
        String screened = null;
        try {
            for (WatchItem item : delivery.items()) {
                if (interrupted) {
                    ledger.release(id, claim, clock.instant(), "interrupted");
                    return false;
                }
                if (!slot) {
                    if (!stateStore.tryReserveDelivery(id, day, dailyCap)) {
                        ledger.release(id, claim, clock.instant(), "the daily delivery limit is reached");
                        dailyLimitReached(integration, day, clock.instant());
                        return false;
                    }
                    slot = true;
                }
                var request = WatchBacklogTask.request(id, groupId, item, source(integration.settings(), item.sourceId()));
                // Counts as used while the filing runs: one that throws may have filed.
                slot = false;
                HandoffResult result = handoffs.file(request);
                slot = result.outcome() != HandoffResult.Outcome.FILED && result.outcome() != HandoffResult.Outcome.QUEUED_FOR_REVIEW;
                interrupted |= Thread.interrupted();
                String code = result.outcome().name().toLowerCase(Locale.ROOT);
                switch (result.outcome()) {
                    case FILED, QUEUED_FOR_REVIEW, DUPLICATE -> {
                        ledger.completeItem(id, claim, item.sourceId(), item.itemKey(), new DeliveryResult(null, null, result.reference()),
                                clock.instant());
                        metrics.delivery("backlog", "started");
                        LOGGER.infof("Watch %s: delivery %s handed to group %s (%s)", sanitize(id), sanitize(delivery.deliveryId()),
                                sanitize(groupId), code);
                    }
                    // About this item alone: the others are still offered.
                    case DECLINED_RECENTLY, INVALID -> failItem(integration, delivery, item, refusalReason(result), givenUp);
                    // The team cannot take more, or a store is down: waits, no attempt counted.
                    case RUN_CAPPED, DAY_CAPPED, INBOX_FULL, BACKLOG_FULL, UNAVAILABLE -> {
                        ledger.release(id, claim, clock.instant().plus(PAUSED_RETRY), code);
                        metrics.delivery("backlog", "temporary");
                        LOGGER.infof("Watch %s: delivery waits: %s", sanitize(id), code);
                        return false;
                    }
                    // Waits too, but must not keep the items behind it from being offered: it
                    // stays claimed until the others are through.
                    case REFUSED_ADMISSION -> {
                        screened = code + ": " + result.message();
                        metrics.delivery("backlog", "temporary");
                        LOGGER.infof("Watch %s: delivery refused for now: %s", sanitize(id), sanitize(result.message()));
                    }
                    case NOT_ACCEPTED -> {
                        failFiling(integration, delivery, givenUp, "not_accepted: the team does not exist or does not accept " + USER_PREFIX
                                + id + "; list it in the group's handoffConfig.accept.from");
                        return true;
                    }
                    case LOOP -> {
                        failFiling(integration, delivery, givenUp, refusalReason(result));
                        return true;
                    }
                    case CONFLICT -> {
                        retryLater(integration, delivery, givenUp, "backlog", code, "");
                        return true;
                    }
                }
            }
            if (screened != null) {
                ledger.release(id, claim, clock.instant().plus(SCREENED_RETRY), screened);
            }
            return !interrupted;
        } finally {
            try {
                if (slot) {
                    stateStore.releaseDelivery(id, day);
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static String refusalReason(HandoffResult result) {
        return result.outcome() == HandoffResult.Outcome.DECLINED_RECENTLY
                ? "declined_recently: a person on the team declined this item"
                : result.outcome().name().toLowerCase(Locale.ROOT) + ": " + result.message();
    }

    private void failItem(WatchIntegration integration, Delivery delivery, WatchItem item, String reason, AtomicInteger givenUp) {
        String integrationId = integration.id();
        ledger.failItem(integrationId, delivery.claimToken(), item.sourceId(), item.itemKey(), reason, clock.instant());
        givenUp.incrementAndGet();
        metrics.delivery("backlog", "permanent");
        LOGGER.warnf("Watch %s: item of delivery %s failed: %s", sanitize(integrationId), sanitize(delivery.deliveryId()), sanitize(reason));
    }

    private void failFiling(WatchIntegration integration, Delivery delivery, AtomicInteger givenUp, String reason) {
        String integrationId = integration.id();
        // Only what is still claimed: items already filed are not given up.
        givenUp.addAndGet(ledger.fail(integrationId, delivery.claimToken(), reason, clock.instant()));
        metrics.delivery("backlog", "permanent");
        LOGGER.warnf("Watch %s: delivery failed: %s", sanitize(integrationId), sanitize(reason));
    }

    /**
     * Books the turn's cost as soon as it completes. Called on the thread that
     * finishes the turn, possibly before the start returns.
     */
    private EventDispatcher.TurnCallback callback(String id, AtomicBoolean notRun, AtomicBoolean recorded, Runnable requeue) {
        return new EventDispatcher.TurnCallback() {
            @Override
            public void onCompleted(String conversationId, SimpleConversationMemorySnapshot snapshot) {
                costs.observe(id, conversationId, cost(snapshot));
            }

            @Override
            public void onNotStored(String conversationId, SimpleConversationMemorySnapshot snapshot) {
                // The turn ran, so it is not run again.
                costs.observe(id, conversationId, cost(snapshot));
                LOGGER.warnf("Watch %s: the turn of conversation %s ran but was not stored", sanitize(id), sanitize(conversationId));
            }

            @Override
            public void onSkipped(String conversationId, SimpleConversationMemorySnapshot snapshot) {
                notRun.set(true);
                LOGGER.warnf("Watch %s: the turn of conversation %s was not run", sanitize(id), sanitize(conversationId));
                if (recorded.get()) {
                    requeue.run();
                }
            }
        };
    }

    /**
     * The items of a turn that never ran are made pending again, and the daily slot
     * it took is given back.
     */
    private void requeue(String integrationId, List<WatchItem> items, LocalDate day) {
        try {
            stateStore.releaseDelivery(integrationId, day);
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: the delivery slot of a turn that did not run could not be given back: %s", sanitize(integrationId),
                    sanitize(e.getMessage()));
        }
        for (WatchItem item : items) {
            try {
                ledger.redeliver(integrationId, item.sourceId(), item.itemKey(), clock.instant().plus(PAUSED_RETRY));
            } catch (RuntimeException e) {
                LOGGER.warnf("Watch %s: an item of a turn that did not run could not be queued again, redeliver it by hand: %s",
                        sanitize(integrationId), sanitize(e.getMessage()));
            }
        }
    }

    private static Double cost(SimpleConversationMemorySnapshot snapshot) {
        return snapshot == null ? null : snapshot.getConversationCost();
    }

    private void alert(WatchIntegration integration, WatchAlertEvent event, int count) {
        if (alerts != null) {
            alerts.report(integration, event, count);
        }
    }

    private boolean budgetExhausted(WatchIntegration integration, LocalDate day) {
        String integrationId = integration.id();
        Double budget = integration.settings().dailyCostBudgetUsd();
        if (budget == null) {
            return false;
        }
        try {
            boolean exhausted = stateStore.spentOn(integrationId, day) >= budget;
            if (exhausted) {
                alert(integration, WatchAlertEvent.DAILY_COST_BUDGET, 0);
            }
            return exhausted;
        } catch (RuntimeException e) {
            // An unreadable budget counts as spent: items wait rather than run uncapped.
            return true;
        }
    }

    private void noticeOnce(String integrationId, String key, Instant now, String message) {
        try {
            if (stateStore.claimNotice(integrationId, key, now)) {
                LOGGER.warnf("Watch %s: %s", sanitize(integrationId), message);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Watch notice not recorded: %s", sanitize(e.getMessage()));
        }
    }

    private static Map<String, Object> event(String integrationId, Delivery delivery, String type, WatchSettings settings,
                                             Map<String, SourceState> sources) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (WatchItem item : delivery.items()) {
            WatchSettings.Source source = source(settings, item.sourceId());
            SourceState state = sources.get(item.sourceId());
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("change", item.change().name());
            map.put("sourceId", item.sourceId());
            // A source removed from the configuration still has its waiting items.
            map.put("sourceLabel", source == null ? item.sourceId() : source.effectiveLabel());
            map.put("tags", source == null ? List.of() : source.effectiveTags());
            map.put("itemId", item.itemKey());
            map.put("title", item.payload().title());
            map.put("url", item.payload().url());
            map.put("summary", item.payload().summary());
            map.put("publishedAt", text(item.payload().publishedAt()));
            map.put("updatedAt", text(item.payload().updatedAt()));
            map.put("categories", item.payload().categories());
            map.put("language", item.payload().language());
            map.put("tdmReservation", state == null ? null : state.tdmReservation());
            items.add(map);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", delivery.deliveryId());
        event.put("type", type);
        event.put("source", USER_PREFIX + integrationId);
        event.put("data", data);
        return event;
    }

    /**
     * Without a template the agent or the members see this list; an agent's model
     * does not read the context map by itself. A discussion has no context map, so
     * members see this list. Titles and links only, to stay within input limits.
     */
    private static String question(WatchIntegration integration, List<WatchItem> items, WatchSettings settings) {
        var text = new StringBuilder("New items from ").append(integration.configuration().getName()).append(':');
        for (WatchItem item : items) {
            WatchSettings.Source source = source(settings, item.sourceId());
            text.append("\n- [").append(source == null ? item.sourceId() : source.effectiveLabel()).append("] ")
                    .append(item.payload().title());
            if (item.payload().url() != null) {
                text.append(' ').append(item.payload().url());
            }
        }
        return text.toString();
    }

    private static WatchSettings.Source source(WatchSettings settings, String sourceId) {
        return settings.effectiveSources().stream().filter(s -> s.id().equals(sourceId)).findFirst().orElse(null);
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static LocalDate day(Instant now) {
        return now.atZone(ZoneOffset.UTC).toLocalDate();
    }
}
