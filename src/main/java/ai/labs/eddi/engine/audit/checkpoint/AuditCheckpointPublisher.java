/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointPublicationSink.PublicationException;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sends committed checkpoints to the publication sinks (see
 * {@code docs/audit-ledger.md#publishing-checkpoints}).
 * <p>
 * <strong>What is sent.</strong> Checkpoints read back from the store, in
 * number order, that verify now: signature under this deployment's key, chain
 * to the predecessor ({@link Gate}, implemented by
 * {@link AuditCheckpointService#publicationRefusal}). A pass stops at the first
 * one that does not verify or is not accepted, and the next pass starts there
 * again: delivery is at least once and in order.
 * <p>
 * <strong>The delivery state is a queue.</strong> It records, per sink and
 * number, the hash of the statement that was sent. It is no evidence and no
 * coverage. Its one use besides resuming is an alarm: when the stored
 * checkpoint of a delivered number is gone or has another hash, checkpoints
 * were deleted (and perhaps signed again), which is logged as a warning and
 * counted ({@code outcome="superseded"}), and the stored ones are delivered
 * from there.
 * <p>
 * <strong>Never in the way.</strong> Nothing here throws: a failure is counted,
 * logged and retried by the next pass, and the checkpoint run and the ledger go
 * on as without it. A pass is bounded by {@code max-per-run} per sink and by
 * {@link #PASS_BUDGET}.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class AuditCheckpointPublisher {

    private static final Logger LOGGER = Logger.getLogger(AuditCheckpointPublisher.class);

    static final String METRIC_PUBLICATIONS = "eddi_audit_checkpoint_publications_total";

    /** Longest a pass keeps delivering; it is part of a checkpoint run. */
    static final Duration PASS_BUDGET = Duration.ofSeconds(60);

    /** How far back a pass looks for the last delivery the store still holds. */
    static final int MAX_REWIND = 1_000;

    /** {@link #MAX_REWIND}; a field so a test can lower it. */
    int maxRewind = MAX_REWIND;

    /** Checkpoints read from the store per round trip. */
    static final int READ_PAGE = 100;

    /** Whether a checkpoint may be published: null when it may, else why not. */
    @FunctionalInterface
    public interface Gate {
        String refusal(AuditCheckpoint checkpoint, AuditCheckpoint predecessor);
    }

    /**
     * What one sink has done, as far as this deployment knows. Not evidence.
     *
     * @param sink
     *            the sink's name
     * @param enabled
     *            whether it is switched on
     * @param lastDeliveredNumber
     *            highest checkpoint number delivered, or null
     * @param lastDeliveredAt
     *            when that was accepted, epoch milliseconds, or null
     * @param lastProblem
     *            the last failure this node saw, or null since the last success
     * @param lastProblemAt
     *            when, epoch milliseconds, or null
     */
    public record SinkStatus(String sink, boolean enabled, Long lastDeliveredNumber, Long lastDeliveredAt, String lastProblem, Long lastProblemAt) {
    }

    private record Problem(String message, long at) {
    }

    private final IAuditCheckpointStore checkpointStore;
    private final IAuditCheckpointPublicationStore publicationStore;
    private final List<AuditCheckpointPublicationSink> sinks;
    private final AuditCheckpointPublicationSettings settings;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final Map<String, Problem> problems = new ConcurrentHashMap<>();

    @Inject
    public AuditCheckpointPublisher(IAuditCheckpointStore checkpointStore, IAuditCheckpointPublicationStore publicationStore,
            LogCheckpointPublicationSink logSink, WebhookCheckpointPublicationSink webhookSink, AuditCheckpointPublicationSettings settings,
            MeterRegistry meterRegistry) {
        this(checkpointStore, publicationStore, List.of(logSink, webhookSink), settings, meterRegistry, Clock.systemUTC());
    }

    AuditCheckpointPublisher(IAuditCheckpointStore checkpointStore, IAuditCheckpointPublicationStore publicationStore,
            List<AuditCheckpointPublicationSink> sinks, AuditCheckpointPublicationSettings settings, MeterRegistry meterRegistry, Clock clock) {
        this.checkpointStore = checkpointStore;
        this.publicationStore = publicationStore;
        this.sinks = List.copyOf(sinks);
        this.settings = settings;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    /**
     * One pass over every enabled sink. Never throws.
     *
     * @param gate
     *            decides whether a stored checkpoint verifies
     */
    public void publishPending(Gate gate) {
        long deadline = clock.millis() + PASS_BUDGET.toMillis();
        for (AuditCheckpointPublicationSink sink : sinks) {
            if (!sink.enabled()) {
                continue;
            }
            try {
                publishTo(sink, gate, deadline);
            } catch (RuntimeException e) {
                failed(sink, "failed", "Publication pass failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
    }

    private void publishTo(AuditCheckpointPublicationSink sink, Gate gate, long deadline) {
        long next = resumePoint(sink);
        AuditCheckpoint predecessor = next == 0 ? null : checkpointStore.byNumber(next - 1).orElse(null);
        int delivered = 0;
        while (delivered < settings.maxPerRun()) {
            List<AuditCheckpoint> page = checkpointStore.range(next, Math.min(READ_PAGE, settings.maxPerRun() - delivered));
            if (page.isEmpty()) {
                return;
            }
            for (AuditCheckpoint checkpoint : page) {
                if (clock.millis() > deadline) {
                    return;
                }
                if (checkpoint.number() != next) {
                    failed(sink, "refused", "Checkpoint " + next + " is missing from the store; nothing after it is published");
                    return;
                }
                String refusal = gate.refusal(checkpoint, predecessor);
                if (refusal != null) {
                    failed(sink, "refused", "Checkpoint " + next + " does not verify and is not published: " + refusal);
                    return;
                }
                byte[] statementBytes = AuditCheckpointFormat.statement(checkpoint);
                String hash = AuditCheckpointFormat.sha256Hex(statementBytes);
                try {
                    sink.publish(checkpoint, new String(statementBytes, StandardCharsets.US_ASCII), hash);
                } catch (PublicationException e) {
                    failed(sink, "failed", "Checkpoint " + next + " was not delivered: " + e.getMessage());
                    return;
                }
                publicationStore.record(new AuditCheckpointDelivery(sink.name(), checkpoint.number(), hash, clock.millis()));
                count(sink, "delivered");
                problems.remove(sink.name());
                predecessor = checkpoint;
                next++;
                delivered++;
            }
        }
    }

    /**
     * The number to deliver next: one after the newest delivery whose checkpoint
     * the store still holds unchanged. Deliveries above that were of checkpoints
     * that have since been deleted or replaced, which is reported.
     */
    long resumePoint(AuditCheckpointPublicationSink sink) {
        Optional<AuditCheckpointDelivery> last = publicationStore.latest(sink.name());
        if (last.isEmpty()) {
            return 0;
        }
        long newest = last.get().number();
        // Numbers above the store's newest checkpoint are gone without asking: the walk
        // starts at the lower of the two, so a mass deletion does not use up its
        // budget.
        long number = Math.min(newest, checkpointStore.latest().map(AuditCheckpoint::number).orElse(-1L));
        boolean matched = false;
        for (int steps = 0; number >= 0 && steps < maxRewind; steps++, number--) {
            Optional<AuditCheckpointDelivery> delivery = number == newest ? last : publicationStore.byNumber(sink.name(), number);
            Optional<AuditCheckpoint> stored = checkpointStore.byNumber(number);
            if (delivery.isPresent() && stored.isPresent() && delivery.get().hash().equals(hashOrNull(stored.get()))) {
                matched = true;
                break;
            }
        }
        boolean outOfBudget = !matched && number >= 0;
        if (outOfBudget) {
            // No unchanged delivery within reach: deliver the whole stored chain again
            // rather than guess where to resume (delivery is at least once anyway).
            number = -1;
        }
        if (number != newest) {
            String message = "Checkpoint(s) " + (number + 1) + " to " + newest + " were delivered to the " + sink.name()
                    + " sink but are no longer in the store as delivered: they were deleted or replaced. Compare the store with the copies "
                    + "the sink received. The stored checkpoints are delivered from " + (number + 1) + " on"
                    + (outOfBudget ? " (no unchanged delivery within the last " + maxRewind + " numbers, so from the start)." : ".");
            failed(sink, "superseded", message);
            // The deliveries above the resume point describe checkpoints that are gone.
            // Dropping them makes the replay the newest state, so a capped pass resumes
            // after what it replayed instead of rewinding to the same place again.
            publicationStore.deleteAbove(sink.name(), number);
        }
        return number + 1;
    }

    private static String hashOrNull(AuditCheckpoint checkpoint) {
        try {
            return AuditCheckpointFormat.statementHash(checkpoint);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private void failed(AuditCheckpointPublicationSink sink, String outcome, String message) {
        count(sink, outcome);
        problems.put(sink.name(), new Problem(message, clock.millis()));
        LOGGER.warnf("Audit checkpoint publication (%s): %s", sink.name(), message);
    }

    private void count(AuditCheckpointPublicationSink sink, String outcome) {
        meterRegistry.counter(METRIC_PUBLICATIONS, "sink", sink.name(), "outcome", outcome).increment();
    }

    /** Per sink: switched on, newest delivery, last problem this node saw. */
    public List<SinkStatus> status() {
        List<SinkStatus> result = new ArrayList<>(sinks.size());
        for (AuditCheckpointPublicationSink sink : sinks) {
            Optional<AuditCheckpointDelivery> last = Optional.empty();
            try {
                last = publicationStore.latest(sink.name());
            } catch (RuntimeException e) {
                // The status stays readable without the store.
            }
            Problem problem = problems.get(sink.name());
            result.add(new SinkStatus(sink.name(), sink.enabled(), last.map(AuditCheckpointDelivery::number).orElse(null),
                    last.map(AuditCheckpointDelivery::deliveredAt).orElse(null), problem == null ? null : problem.message(),
                    problem == null ? null : problem.at()));
        }
        return result;
    }
}
