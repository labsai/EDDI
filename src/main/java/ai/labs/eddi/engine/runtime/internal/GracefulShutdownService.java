/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Graceful shutdown for conversation processing (B3).
 *
 * <p>
 * Before this existed there was not a single {@code ShutdownEvent} observer in
 * the engine: a rolling deploy simply killed the JVM, dropping every queued and
 * in-flight turn with no drain and no readiness flip. Callers saw truncated
 * responses and conversations were left in {@code IN_PROGRESS} for the crash
 * recovery observer to clean up on the next boot.
 * </p>
 *
 * <p>
 * On the shutdown signal this observer, in order:
 * </p>
 * <ol>
 * <li><b>flips readiness</b> — {@link ShutdownReadinessHealthCheck} is a
 * MicroProfile {@code @Readiness} check, so {@code /q/health/ready} reports
 * DOWN and the load balancer / Kubernetes endpoint controller stops routing new
 * traffic to this pod. It joins the existing readiness set (alongside the agent
 * readiness check) rather than inventing a parallel mechanism;</li>
 * <li><b>keeps admitting turns for the readiness grace</b> — the load balancer
 * and Kubernetes' endpoint controller need a few seconds to stop routing here,
 * and a turn that arrives meanwhile used to be refused with 503 on every
 * rolling update and scale-in. The Helm chart adds a {@code preStop} sleep in
 * front of SIGTERM for the same reason;</li>
 * <li><b>then stops accepting new turns</b> — {@link #isShuttingDown()} is
 * consulted by {@code ConversationService} on the start/say/sayStreaming/resume
 * entry points, which reject with {@code RejectedExecutionException} once it
 * flips. A resume is gated too: it enqueues a full turn through the same
 * coordinator this drain is waiting on, and it is rejected BEFORE the pause is
 * consumed, so the approval simply stays pending;</li>
 * <li><b>tells the coordinator</b> ({@code beginShutdown}) — in cluster mode
 * the turns still waiting for a conversation lease are answered 409 +
 * Retry-After at once instead of being waited for;</li>
 * <li><b>drains the coordinator queues</b> with a BOUNDED wait, so turns
 * already queued or executing get the chance to finish and persist;</li>
 * <li><b>completes the coordinator's shutdown</b> ({@code completeShutdown}) —
 * in cluster mode the leases still held are released, so those conversations
 * continue on other nodes without waiting out the lease TTL.</li>
 * </ol>
 *
 * <p>
 * The drain observes {@link IConversationCoordinator#getQueueDepths()}, which
 * counts both the queued turns and the head that is currently executing, so an
 * empty depth map means "nothing left in flight on this node". The wait is hard
 * bounded: a pipeline that hangs must never prevent the process from exiting
 * (the orchestrator's SIGKILL grace period is finite anyway).
 * </p>
 *
 * @author ginccc
 */
@ApplicationScoped
public class GracefulShutdownService {

    private static final Logger LOGGER = Logger.getLogger(GracefulShutdownService.class);

    /**
     * The shipped drain budget must FIT INSIDE the termination grace period of the
     * manifests this repo ships, or the drain it promises is a fiction: the
     * orchestrator SIGKILLs the pod part-way through and the turns it was
     * protecting are dropped anyway.
     * <p>
     * {@code k8s/base/eddi-deployment.yaml} and {@code k8s/quickstart.yaml} set
     * {@code terminationGracePeriodSeconds: 35}, as the Helm chart does outside
     * cluster mode (in cluster mode it sets 80 s and a 65 s drain, and refuses to
     * render a grace period the drain, readiness grace, response timeout and
     * preStop sleep do not fit in). The defaults below therefore total 3 s
     * readiness grace + 20 s drain = 23 s, leaving headroom for the rest of the
     * Quarkus shutdown sequence.
     * <p>
     * Operators who raise {@code terminationGracePeriodSeconds} can raise
     * {@code eddi.shutdown.drain-timeout-seconds} to match — but the two must be
     * changed TOGETHER, and the total must stay below the grace period.
     */
    static final String DEFAULT_DRAIN_TIMEOUT_SECONDS = "20";

    /** @see #DEFAULT_DRAIN_TIMEOUT_SECONDS */
    static final String DEFAULT_READINESS_GRACE_SECONDS = "3";

    private final IConversationCoordinator conversationCoordinator;

    /**
     * How long to keep draining before giving up. Must be comfortably below the
     * orchestrator's termination grace period — see
     * {@link #DEFAULT_DRAIN_TIMEOUT_SECONDS}.
     */
    private final long drainTimeoutMillis;

    /**
     * Quiet period between flipping readiness and starting the drain, giving the
     * load balancer time to observe the DOWN state and stop sending new requests
     * that would otherwise arrive during the drain and be rejected.
     */
    private final long readinessGraceMillis;

    /** Poll interval for the drain loop. */
    private final long pollIntervalMillis;

    /**
     * Volatile, not atomic: single writer (the shutdown observer), many readers.
     */
    private volatile boolean shuttingDown;

    /**
     * Readiness is DOWN from the shutdown signal on; see {@link #isShuttingDown}.
     */
    private volatile boolean readinessDown;

    /** Set once every other startup observer has succeeded. */
    private volatile boolean started;

    /** The shutdown runs once, whichever of the two events comes first. */
    private final AtomicBoolean shutdownStarted = new AtomicBoolean();

    @Inject
    public GracefulShutdownService(IConversationCoordinator conversationCoordinator,
            @ConfigProperty(name = "eddi.shutdown.drain-timeout-seconds", defaultValue = DEFAULT_DRAIN_TIMEOUT_SECONDS) int drainTimeoutSeconds,
            @ConfigProperty(name = "eddi.shutdown.readiness-grace-seconds", defaultValue = DEFAULT_READINESS_GRACE_SECONDS) int readinessGraceSeconds,
            @ConfigProperty(name = "eddi.shutdown.drain-poll-millis", defaultValue = "100") long pollIntervalMillis) {
        this(conversationCoordinator, drainTimeoutSeconds * 1000L, readinessGraceSeconds * 1000L, pollIntervalMillis);
    }

    /** Millisecond-precision constructor — used by the tests. */
    GracefulShutdownService(IConversationCoordinator conversationCoordinator, long drainTimeoutMillis,
            long readinessGraceMillis, long pollIntervalMillis) {
        this.conversationCoordinator = conversationCoordinator;
        this.drainTimeoutMillis = Math.max(0, drainTimeoutMillis);
        this.readinessGraceMillis = Math.max(0, readinessGraceMillis);
        this.pollIntervalMillis = Math.max(1, pollIntervalMillis);
    }

    /**
     * @return {@code true} once the readiness grace after the shutdown signal has
     *         passed. New conversation turns must be refused from this point on.
     *         During the grace, readiness is already DOWN
     *         ({@link #isReadinessDown()}) but turns still routed here are served.
     */
    public boolean isShuttingDown() {
        return shuttingDown;
    }

    /**
     * @return {@code true} from the moment the shutdown signal is observed:
     *         {@link ShutdownReadinessHealthCheck} reports DOWN.
     */
    public boolean isReadinessDown() {
        return readinessDown;
    }

    /** Runs last, so a startup that another observer refuses never gets here. */
    void onStartup(@Observes
    @Priority(Integer.MAX_VALUE) StartupEvent event) {
        OrgJobs.run("startup:GracefulShutdownService.onStartup", () -> started = true);
    }

    /**
     * The regular trigger. Quarkus fires this event before it stops any service and
     * waits for its observers, so the HTTP server still answers during the
     * readiness grace and the drain. It is only fired when the application was
     * built with {@code quarkus.shutdown.delay-enabled=true}.
     * <p>
     * Unlike {@link ShutdownEvent} it is also fired when startup failed. Nothing
     * was served then, and a grace would only delay the log line that says why.
     */
    void onShutdownInitiated(@Observes(notifyObserver = Reception.IF_EXISTS) ShutdownDelayInitiatedEvent event) {
        if (started) {
            shutDownOnce();
        }
    }

    /**
     * Fallback for a build without the event above. By now Quarkus has closed the
     * HTTP server: running turns still finish and are stored, but their callers get
     * no answer.
     */
    void onShutdown(@Observes ShutdownEvent shutdownEvent) {
        shutDownOnce();
    }

    /**
     * Never throws: a failing observer would keep the later ones of the same event
     * (the stream shutdown in {@code SseStreams}) from running.
     */
    private void shutDownOnce() {
        if (!shutdownStarted.compareAndSet(false, true)) {
            return;
        }
        try {
            drain();
        } catch (RuntimeException e) {
            LOGGER.warn("Shutdown drain failed", e);
        } finally {
            completeShutdown();
        }
    }

    /**
     * After the drain, completed or not: the coordinator gives back what it still
     * holds (in cluster mode, the conversation leases).
     */
    void completeShutdown() {
        try {
            conversationCoordinator.completeShutdown();
        } catch (RuntimeException e) {
            LOGGER.warnf("Coordinator shutdown completion failed: %s", e.getMessage());
        }
    }

    /**
     * Flips readiness + the accept gate, then waits (bounded) for the coordinator
     * to drain. Package-private so the tests can drive it without a CDI container.
     *
     * @return {@code true} if everything drained within the timeout
     */
    boolean drain() {
        // Readiness first: the load balancer stops routing here. Turns that still
        // arrive during the grace — the endpoint removal takes a few seconds to reach
        // every proxy — are served rather than refused with 503.
        readinessDown = true;
        LOGGER.infof("Shutdown signalled — readiness is now DOWN; new conversation turns are still admitted for %d ms",
                readinessGraceMillis);

        // The poll loop below honours this return value; the grace sleep must too, or
        // an interrupt gets acknowledged (the flag is restored) and then ignored — we
        // would keep waiting after being told to stop, and the first poll would throw
        // immediately anyway, landing in the "timed out" branch and misreporting why.
        boolean graceCompleted = sleepQuietly(readinessGraceMillis);

        // Then the accept gate, unconditionally — even if the drain below fails, no
        // new work is admitted.
        shuttingDown = true;
        LOGGER.info("New conversation turns are now rejected; draining");
        // Turns that have not started yet are answered now rather than drained: in
        // cluster mode a turn still waiting for its conversation lease could otherwise
        // hold this drain until its acquire timeout (longer than the drain), and then
        // fail after the container had gone.
        try {
            conversationCoordinator.beginShutdown();
        } catch (RuntimeException e) {
            LOGGER.warnf("Coordinator shutdown start failed: %s", e.getMessage());
        }

        if (!graceCompleted) {
            int remaining = countInFlight();
            if (remaining == 0) {
                LOGGER.info("Readiness grace interrupted, but nothing was in flight — shutdown drain completed");
                return true;
            }
            LOGGER.warnf("Shutdown drain interrupted during the readiness grace window with %d conversation task(s) in flight — "
                    + "not waiting further; crash recovery reconciles their state on the next boot", remaining);
            return false;
        }

        long deadline = System.nanoTime() + drainTimeoutMillis * 1_000_000L;
        int inFlight = countInFlight();
        if (inFlight == 0) {
            LOGGER.info("Nothing in flight — shutdown drain completed immediately");
            return true;
        }

        LOGGER.infof("Draining %d in-flight conversation task(s), waiting up to %d ms", inFlight, drainTimeoutMillis);
        boolean interrupted = false;
        while (inFlight > 0 && System.nanoTime() < deadline) {
            if (!sleepQuietly(pollIntervalMillis)) {
                interrupted = true;
                // Re-check once before deciding: the last turn may have finished DURING
                // this sleep, with the interrupt arriving immediately after. Reporting
                // "still in flight" for a drain that actually completed is the same
                // misreporting the interrupt/timeout split above exists to prevent.
                inFlight = countInFlight();
                break;
            }
            inFlight = countInFlight();
        }

        if (inFlight > 0) {
            // Interrupt and timeout are different failures and must not read alike:
            // "timed out after 30000 ms" for a drain cut short after 50 ms sends
            // whoever reads that log hunting the wrong problem.
            if (interrupted) {
                LOGGER.warnf("Shutdown drain interrupted with %d conversation task(s) still in flight — "
                        + "they will be abandoned; crash recovery reconciles their state on the next boot", inFlight);
            } else {
                LOGGER.warnf("Shutdown drain timed out after %d ms with %d conversation task(s) still in flight — "
                        + "they will be abandoned; crash recovery reconciles their state on the next boot",
                        drainTimeoutMillis, inFlight);
            }
            return false;
        }

        LOGGER.info("Shutdown drain completed — all conversation tasks finished");
        return true;
    }

    private int countInFlight() {
        try {
            Map<String, Integer> depths = conversationCoordinator.getQueueDepths();
            if (depths == null || depths.isEmpty()) {
                return 0;
            }
            int total = 0;
            for (Integer depth : depths.values()) {
                if (depth != null) {
                    total += depth;
                }
            }
            return total;
        } catch (RuntimeException e) {
            // A coordinator that cannot report its depth must not block the exit.
            LOGGER.warnf("Could not read coordinator queue depths during shutdown drain: %s", e.getMessage());
            return 0;
        }
    }

    /**
     * @return {@code false} if the wait was interrupted (the caller should stop
     *         waiting — the interrupt flag is restored)
     */
    private static boolean sleepQuietly(long millis) {
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
