/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.integrations.watch.WatchViews.Item;
import ai.labs.eddi.integrations.watch.WatchViews.ItemPage;
import ai.labs.eddi.integrations.watch.WatchViews.SourceStatus;
import ai.labs.eddi.integrations.watch.WatchViews.Status;
import ai.labs.eddi.integrations.watch.WatchViews.Usage;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Cursor;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.ItemQuery;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.State;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.WatchItem;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.DailyUsage;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Status, item history and redelivery of one watch. Access is checked by the
 * caller.
 */
@ApplicationScoped
public class WatchOperations {

    private final IWatchStateStore stateStore;
    private final IWatchItemLedger ledger;
    private final IScheduleStore scheduleStore;

    /** The zone of a cron without its own {@code timeZone}. */
    @Inject
    @ConfigProperty(name = "eddi.schedule.default-timezone", defaultValue = "UTC")
    String defaultTimeZone = "UTC";

    Clock clock = Clock.systemUTC();

    @Inject
    public WatchOperations(IWatchStateStore stateStore, IWatchItemLedger ledger, IScheduleStore scheduleStore) {
        this.stateStore = stateStore;
        this.ledger = ledger;
        this.scheduleStore = scheduleStore;
    }

    public Status status(String integrationId, WatchSettings settings) throws IResourceStore.ResourceStoreException {
        List<SourceStatus> sources = new ArrayList<>();
        for (WatchSettings.Source source : settings.effectiveSources()) {
            SourceState state = stateStore.readSource(integrationId, source.id())
                    .orElseGet(() -> SourceState.initial(integrationId, source.id(), source.url()));
            sources.add(new SourceStatus(source.id(), source.effectiveLabel(), source.url(), state.lastPolledAt(), state.lastListedAt(),
                    state.baselinedAt(), state.failures(), state.backoffUntil(), state.lastError(), state.stopped(),
                    state.possibleGapAt(), state.tdmReservation()));
        }
        LocalDate today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        DailyUsage usage = stateStore.readUsage(integrationId).filter(u -> today.equals(u.day())).orElse(new DailyUsage(today, 0));
        Optional<ScheduleConfiguration> schedule = schedule(integrationId);
        boolean cron = settings.usesCron();
        return new Status(integrationId, cron ? null : settings.effectivePollSeconds(), schedule.map(ScheduleConfiguration::getNextFire).orElse(null),
                schedule.map(ScheduleConfiguration::getLastFired).orElse(null), ledger.countPending(integrationId),
                new Usage(today.toString(), usage.deliveries(), settings.maxDeliveriesPerDay(), stateStore.spentOn(integrationId, today),
                        settings.dailyCostBudgetUsd()),
                sources, settings.effectiveLimits(), cron ? settings.cron().strip() : null,
                cron ? timeZone(settings) : null);
    }

    /** The zone the cron runs in; the configured name when it is not a zone. */
    private String timeZone(WatchSettings settings) {
        try {
            return settings.zone(defaultTimeZone).getId();
        } catch (DateTimeException e) {
            return settings.timeZone();
        }
    }

    public Optional<ScheduleConfiguration> schedule(String integrationId) throws IResourceStore.ResourceStoreException {
        return scheduleStore.readScheduleByName(WatchPollSchedules.scheduleName(integrationId));
    }

    /**
     * @throws IllegalArgumentException
     *             for an unknown state or a cursor this ledger did not issue
     */
    public ItemPage items(String integrationId, String sourceId, String state, Integer limit, String after) {
        State wanted = state == null || state.isBlank() ? null : State.valueOf(state.trim().toUpperCase(Locale.ROOT));
        Cursor cursor = after == null || after.isBlank() ? null : Cursor.decode(after);
        var page = ledger.page(integrationId,
                new ItemQuery(sourceId == null || sourceId.isBlank() ? null : sourceId, wanted, limit == null ? 50 : limit, cursor));
        return new ItemPage(page.items().stream().map(WatchOperations::view).toList(), page.nextCursor());
    }

    /**
     * Makes one item pending again, whatever became of it. The next poll delivers
     * it.
     *
     * @return empty when there is no such item, false when it is being delivered
     */
    public Optional<Boolean> redeliver(String integrationId, String sourceId, String itemKey) {
        if (!ledger.findKnown(integrationId, sourceId, List.of(itemKey)).containsKey(itemKey)) {
            return Optional.empty();
        }
        return Optional.of(ledger.redeliver(integrationId, sourceId, itemKey, clock.instant()));
    }

    private static Item view(WatchItem item) {
        return new Item(item.sourceId(), item.itemKey(), item.change().name(), item.state().name(), item.payload().title(),
                item.payload().url(), item.payload().publishedAt(), item.firstSeenAt(), item.lastSeenAt(), item.deliveryId(),
                item.conversationId(), item.groupConversationId(), item.taskId(), item.groupId(), item.attempts(), item.nextAttemptAt(),
                item.lastError());
    }
}
