/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import ai.labs.eddi.integrations.watch.WatchIntegrationDirectory.WatchIntegration;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.ItemQuery;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.MarkResult;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.Payload;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.State;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger.WatchItem;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import ai.labs.eddi.modules.ingestion.feed.FeedFetchResult;
import ai.labs.eddi.modules.ingestion.feed.FeedFetcher;
import ai.labs.eddi.modules.ingestion.feed.FeedItem;
import ai.labs.eddi.modules.ingestion.feed.TdmReservation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * One poll of one watch: read the sources, record what is new, then deliver.
 * <p>
 * <b>Record first, deliver second.</b> Items are written to the ledger before
 * the new validators are saved. A crash in between re-reads the feed and the
 * ledger recognises what it has; the other order would hide items behind a
 * {@code 304}.
 * <p>
 * <b>Single writer.</b> A poll runs only under the schedule claim of its watch,
 * so the source rows have one writer at a time.
 */
@ApplicationScoped
public class WatchPoller {

    private static final Logger LOGGER = Logger.getLogger(WatchPoller.class);

    static final Duration MAX_BACKOFF = Duration.ofHours(24);

    /**
     * Taken off an exponential back-off, so that the heartbeat that is meant to
     * retry is not a moment early and skips the source for a whole interval.
     */
    private static final Duration BACKOFF_GRACE = Duration.ofSeconds(60);

    /** Failures in a row from which a source is reported to alert rules. */
    static final int FAILURES_TO_ALERT = 3;

    /** What one poll did. */
    public record PollReport(boolean failed, String message) {
    }

    private final WatchIntegrationDirectory directory;
    private final IWatchStateStore stateStore;
    private final IWatchItemLedger ledger;
    private final FeedFetcher fetcher;
    private final WatchDelivery delivery;
    private final WatchPollScheduler scheduler;
    private final WatchMetrics metrics;
    private final Duration maxDuration;
    private final Duration retention;

    /** Null in tests built without one. */
    @Inject
    WatchAlerts alerts;

    Clock clock = Clock.systemUTC();

    @Inject
    public WatchPoller(WatchIntegrationDirectory directory, IWatchStateStore stateStore, IWatchItemLedger ledger, FeedFetcher fetcher,
            WatchDelivery delivery, WatchPollScheduler scheduler, WatchMetrics metrics,
            @ConfigProperty(name = "eddi.watch.poll.max-duration", defaultValue = "PT2M") Duration maxDuration,
            @ConfigProperty(name = "eddi.watch.item-retention", defaultValue = "P90D") Duration retention) {
        this.directory = directory;
        this.stateStore = stateStore;
        this.ledger = ledger;
        this.fetcher = fetcher;
        this.delivery = delivery;
        this.scheduler = scheduler;
        this.metrics = metrics;
        this.maxDuration = maxDuration;
        this.retention = retention;
    }

    /** Never throws: an outage is recorded and the schedule stays alive. */
    public PollReport poll(String integrationId) {
        Instant started = clock.instant();
        String outcome = "failed";
        try {
            Optional<WatchIntegration> found = directory.find(integrationId);
            if (found.isEmpty()) {
                scheduler.remove(integrationId);
                outcome = "not_found";
                return new PollReport(false, "The integration is gone or no longer a watch; its schedule and state were removed.");
            }
            WatchIntegration integration = found.get();
            WatchSettings settings = integration.settings();
            // Reading stops early enough to leave the deliveries some of the time.
            Instant readUntil = started.plus(maxDuration.multipliedBy(3).dividedBy(4));
            Map<String, SourceState> states = new HashMap<>();
            for (SourceState state : stateStore.listSources(integrationId)) {
                states.put(state.sourceId(), state);
            }
            forgetRemovedSources(integrationId, settings, states);
            dropOldAddresses(integrationId, settings, states);

            int read = 0;
            int failed = 0;
            for (WatchSettings.Source source : byLongestWaiting(settings, states)) {
                if (Thread.currentThread().isInterrupted() || !clock.instant().isBefore(readUntil)) {
                    break;
                }
                try {
                    Boolean ok = pollSource(integration, source, states);
                    if (ok != null) {
                        read++;
                        failed += ok ? 0 : 1;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException e) {
                    read++;
                    failed++;
                    LOGGER.warnf("Watch %s: source %s could not be processed: %s", sanitize(integrationId), sanitize(source.id()),
                            sanitize(e.getMessage()));
                }
            }
            if (Thread.currentThread().isInterrupted()) {
                // Nothing more is written: what was recorded stands, the rest is read again.
                outcome = "interrupted";
                return new PollReport(true, "The poll was interrupted.");
            }
            int overflow = ledger.failOverflow(integrationId, settings.maxWaitingItems());
            if (overflow > 0) {
                alert(integration, WatchAlertEvent.WAITING_OVERFLOW, null, overflow);
            }
            metrics.items("overflow", overflow);
            delivery.deliver(integration, states, started.plus(maxDuration));
            if (!Thread.currentThread().isInterrupted()) {
                expire(integrationId, settings, states);
                // Deleted while this poll ran: what it wrote since is removed again.
                if (directory.find(integrationId).isEmpty()) {
                    scheduler.remove(integrationId);
                }
            }
            outcome = failed == 0 ? "ok" : failed < read ? "partial" : "failed";
            return new PollReport(failed > 0, read + " source(s) polled, " + failed + " failed");
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: the poll failed: %s", sanitize(integrationId), sanitize(e.getMessage()));
            return new PollReport(true, "The poll failed: " + e.getClass().getSimpleName());
        } finally {
            metrics.poll(outcome, Duration.between(started, clock.instant()));
            if (!Thread.currentThread().isInterrupted()) {
                metrics.refreshPending();
            }
        }
    }

    private void forgetRemovedSources(String integrationId, WatchSettings settings, Map<String, SourceState> states) {
        Set<String> configured = new HashSet<>();
        settings.effectiveSources().forEach(s -> configured.add(s.id()));
        for (String sourceId : List.copyOf(states.keySet())) {
            if (!configured.contains(sourceId)) {
                stateStore.deleteSource(integrationId, sourceId);
                states.remove(sourceId);
            }
        }
    }

    /**
     * What still waits from a source's old address leaves the queue, whether or not
     * the new one is reached by this poll or can be read. Done again by every poll
     * until the new address is saved with the source.
     */
    private void dropOldAddresses(String integrationId, WatchSettings settings, Map<String, SourceState> states) {
        for (WatchSettings.Source source : settings.effectiveSources()) {
            SourceState state = states.get(source.id());
            if (state != null && !source.url().strip().equals(state.sourceUrl())) {
                ledger.dropPending(integrationId, source.id());
            }
        }
    }

    /** Never polled first, then the longest waiting: a slow site starves nobody. */
    private static List<WatchSettings.Source> byLongestWaiting(WatchSettings settings, Map<String, SourceState> states) {
        Comparator<WatchSettings.Source> waiting = Comparator.comparing(s -> {
            SourceState state = states.get(s.id());
            return state == null || state.lastPolledAt() == null ? Instant.EPOCH : state.lastPolledAt();
        });
        return settings.effectiveSources().stream().sorted(waiting).toList();
    }

    /**
     * @return null when the source was not due, else whether it was read
     */
    private Boolean pollSource(WatchIntegration integration, WatchSettings.Source source, Map<String, SourceState> states)
            throws InterruptedException {
        String integrationId = integration.id();
        WatchSettings settings = integration.settings();
        String url = source.url().strip();
        SourceState previous = states.get(source.id());
        boolean urlChanged = previous != null && !url.equals(previous.sourceUrl());
        SourceState state = urlChanged
                ? new SourceState(integrationId, source.id(), url, null, null, null, null, null, 0, null, null, false, null, null, true)
                : previous == null ? SourceState.initial(integrationId, source.id(), url) : previous;
        Instant now = clock.instant();
        if (state.stopped() || state.backoffUntil() != null && state.backoffUntil().isAfter(now)) {
            return null;
        }
        FeedFetchResult result = fetcher.fetch(url, state.etag(), state.lastModified());
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        SourceState next = switch (result) {
            case FeedFetchResult.NotModified unchanged -> new SourceState(integrationId, source.id(), url, state.etag(), state.lastModified(),
                    state.baselinedAt(), state.lastListedAt(), clock.instant(), 0, null, null, false, state.possibleGapAt(),
                    unchanged.tdmReservation() == TdmReservation.UNKNOWN ? state.tdmReservation() : unchanged.tdmReservation().name(),
                    state.newAddress());
            case FeedFetchResult.Failed failure -> failed(settings, state, failure);
            case FeedFetchResult.Fetched fetched -> record(integrationId, settings, source, state, fetched);
        };
        stateStore.saveSource(next);
        if (next.stopped() && !state.stopped()) {
            alert(integration, WatchAlertEvent.SOURCE_STOPPED, source, next.failures());
        } else if (result instanceof FeedFetchResult.Failed && !next.stopped() && next.failures() >= FAILURES_TO_ALERT) {
            alert(integration, WatchAlertEvent.SOURCE_FAILING, source, next.failures());
        }
        states.put(source.id(), next);
        return !(result instanceof FeedFetchResult.Failed);
    }

    private void alert(WatchIntegration integration, WatchAlertEvent event, WatchSettings.Source source, int count) {
        if (alerts != null) {
            alerts.report(integration, event, source, count);
        }
    }

    private SourceState failed(WatchSettings settings, SourceState state, FeedFetchResult.Failed failure) {
        Instant now = clock.instant();
        int failures = state.failures() + 1;
        boolean gone = failure.kind() == FeedFetchResult.Kind.GONE;
        Duration exponential = Duration.ofSeconds((long) settings.backoffBaseSeconds() << Math.min(failures - 1, 20));
        if (exponential.compareTo(MAX_BACKOFF) > 0) {
            exponential = MAX_BACKOFF;
        }
        // A cron fires at exact times, and the failure is recorded up to a whole poll
        // after the fire started: without that margin a daily cron would skip a day.
        Duration wait = exponential.minus(settings.usesCron() ? maxDuration.plus(BACKOFF_GRACE) : BACKOFF_GRACE);
        if (failure.retryAfter() != null && failure.retryAfter().compareTo(wait) > 0) {
            wait = failure.retryAfter();
        }
        String reason = gone
                ? "410 Gone: the source is not polled again until its url is changed"
                : failure.kind().name().toLowerCase(Locale.ROOT) + ": " + failure.reason();
        return new SourceState(state.integrationId(), state.sourceId(), state.sourceUrl(), state.etag(), state.lastModified(),
                state.baselinedAt(), state.lastListedAt(), now, failures, gone ? null : now.plus(wait), reason, gone,
                state.possibleGapAt(), state.tdmReservation(), state.newAddress());
    }

    private SourceState record(String integrationId, WatchSettings settings, WatchSettings.Source source, SourceState state,
                               FeedFetchResult.Fetched fetched) {
        String sourceId = source.id();
        List<FeedItem> items = fetched.feed().items();
        boolean firstRun = state.baselinedAt() == null;
        Instant base = clock.instant();
        Map<String, WatchItem> known = ledger.findKnown(integrationId, sourceId, items.stream().map(FeedItem::itemKey).toList());
        boolean hadItems = !firstRun && !ledger.page(integrationId, new ItemQuery(sourceId, null, 1, null)).items().isEmpty();

        List<FeedItem> fresh = new ArrayList<>(items.stream().filter(i -> !known.containsKey(i.itemKey())).toList());
        // Newest first; a stable sort keeps the feed's order among the undated.
        fresh.sort(Comparator.comparing((FeedItem i) -> i.publishedAt() == null ? Instant.EPOCH : i.publishedAt()).reversed());
        // A changed address is a new baseline and never delivers, whatever firstRun
        // says.
        int latest = firstRun && !state.newAddress() && settings.latestOnFirstRun() ? settings.maxItems() : 0;
        List<State> decided = new ArrayList<>(fresh.size());
        for (FeedItem item : fresh) {
            boolean passes = WatchFilter.rejection(settings.effectiveFilter(), item, base) == null;
            if (firstRun) {
                boolean deliver = passes && latest > 0;
                latest -= deliver ? 1 : 0;
                decided.add(deliver ? State.PENDING : State.BASELINE);
            } else {
                decided.add(passes ? State.PENDING : State.FILTERED);
            }
        }
        // Written oldest first, each a millisecond apart and none in the future:
        // claims go by first sighting.
        List<WatchItem> rows = new ArrayList<>(fresh.size());
        for (int i = fresh.size() - 1; i >= 0; i--) {
            FeedItem item = fresh.get(i);
            rows.add(WatchItem.seen(integrationId, sourceId, item.itemKey(), item.contentHash(), payload(item), decided.get(i),
                    base.minusMillis(i)));
        }
        for (WatchItem written : ledger.insertIfAbsent(rows)) {
            metrics.items(switch (written.state()) {
                case BASELINE -> "baseline";
                case FILTERED -> "filtered";
                default -> "new";
            }, 1);
        }

        boolean busy = false;
        for (FeedItem item : items) {
            WatchItem row = known.get(item.itemKey());
            if (row == null || Objects.equals(row.contentHash(), item.contentHash())) {
                continue;
            }
            String rejection = WatchFilter.rejection(settings.effectiveFilter(), item, base);
            // Terms, not age: an item does not become unwanted by waiting.
            if ("include".equals(rejection) || "exclude".equals(rejection)) {
                busy |= ledger.excludeChange(integrationId, sourceId, item.itemKey(), row.contentHash(), item.contentHash(), payload(item),
                        base) == MarkResult.BUSY;
                continue;
            }
            if (!firstRun && settings.deliversChanges() && rejection == null) {
                MarkResult result = ledger.markChanged(integrationId, sourceId, item.itemKey(), row.contentHash(), item.contentHash(),
                        payload(item), base);
                if (result == MarkResult.UPDATED || result == MarkResult.QUEUED_AFTER_DELIVERY) {
                    metrics.items("changed", 1);
                }
            } else {
                ledger.acceptChange(integrationId, sourceId, item.itemKey(), row.contentHash(), item.contentHash(), payload(item), base);
            }
        }
        ledger.touch(integrationId, sourceId, known.keySet(), base);

        boolean gap = hadItems && !items.isEmpty() && known.isEmpty();
        if (gap) {
            metrics.possibleGap();
        }
        // Only a complete read counts as a listing, and no later than any row's
        // lastSeenAt: retention reads both.
        Instant listedAt = fetched.feed().complete() ? base.minusMillis(fresh.size()) : state.lastListedAt();
        String warnings = fetched.feed().warnings().isEmpty() ? null : String.join("; ", fetched.feed().warnings());
        // Without validators the next poll reads the feed again, and a change that had
        // to leave a claimed row alone is seen again.
        return new SourceState(integrationId, sourceId, state.sourceUrl(), busy ? null : fetched.etag(), busy ? null : fetched.lastModified(),
                firstRun ? base : state.baselinedAt(), listedAt, base, 0, null, warnings, false, gap ? base : state.possibleGapAt(),
                fetched.tdmReservation().name(), false);
    }

    private void expire(String integrationId, WatchSettings settings, Map<String, SourceState> states) {
        Map<String, Instant> listed = new HashMap<>();
        for (WatchSettings.Source source : settings.effectiveSources()) {
            SourceState state = states.get(source.id());
            listed.put(source.id(), state == null ? null : state.lastListedAt());
        }
        ledger.deleteExpired(integrationId, clock.instant().minus(retention), listed);
    }

    static Payload payload(FeedItem item) {
        return new Payload(item.title(), item.url(), item.summary(), item.publishedAt(), item.updatedAt(), item.categories(),
                item.language());
    }
}
