/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.cluster.ClusterMessageSigner;
import ai.labs.eddi.engine.cluster.ClusterStartable;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Serves the node-addressed control operations of cluster mode — what another
 * node asks of the node where a turn, a discussion or a user's work is actually
 * running:
 * <ul>
 * <li>{@code conversation-cancel}: signal the running turn of a conversation
 * (cancel and end issued on another node)</li>
 * <li>{@code group-control}: cancel a group discussion that runs here</li>
 * <li>{@code gdpr-stop}: stop the in-flight work of an erased user, who arrives
 * as a hash, then pass the drain barrier of this node's async writers
 * ({@code drained=true} in the reply)</li>
 * <li>{@code erasure-drain}: the same drain barrier alone, for an explicit
 * conversation delete</li>
 * <li>{@code coordinator-status}: this node's queue depths, for the admin
 * cluster view</li>
 * </ul>
 * Started only in cluster mode ({@link ClusterStartable}).
 */
@ApplicationScoped
public class ClusterControlHandlers implements ClusterStartable {

    private static final Logger LOGGER = Logger.getLogger(ClusterControlHandlers.class);

    private final IClusterRpc rpc;
    private final ConversationService conversationService;
    private final GroupConversationService groupConversationService;
    private final Instance<UserErasureParticipant> erasureParticipants;
    private final IConversationCoordinator coordinator;

    /** Opens a sealed user-id hash (B5). Field-injected; null in tests. */
    @Inject
    Instance<ClusterMessageSigner> signer;

    /**
     * The drain barrier of the erasure guarantee. Field-injected; null in tests,
     * where there are no async writers to drain.
     */
    @Inject
    ErasureGuard erasureGuard;

    @Inject
    public ClusterControlHandlers(IClusterRpc rpc, ConversationService conversationService, GroupConversationService groupConversationService,
            Instance<UserErasureParticipant> erasureParticipants, IConversationCoordinator coordinator) {
        this.rpc = rpc;
        this.conversationService = conversationService;
        this.groupConversationService = groupConversationService;
        this.erasureParticipants = erasureParticipants;
        this.coordinator = coordinator;
    }

    @Override
    public void startCluster() {
        rpc.handle(IClusterRpc.CONVERSATION_CANCEL, request -> {
            // Waits (bounded, below the RPC timeout) for the turn's continuation write, so
            // the cancelling node's withdrawal finds a decision the turn stored meanwhile.
            var signal = conversationService.signalLocalInFlightForCancel(String.valueOf(request.get("conversationId")));
            return Map.of("signalled", signal.signalled(), "settled", signal.settled());
        });
        rpc.handle(IClusterRpc.GROUP_CONTROL, this::groupControl);
        rpc.handle(IClusterRpc.GDPR_STOP, this::gdprStop);
        rpc.handle(IClusterRpc.ERASURE_DRAIN, request -> drainReply());
        rpc.handle(IClusterRpc.COORDINATOR_STATUS, request -> {
            Map<String, Object> reply = new LinkedHashMap<>();
            reply.put("queueDepths", coordinator.getQueueDepths());
            reply.put("totalProcessed", coordinator.getTotalProcessed());
            return reply;
        });
    }

    private Map<String, Object> groupControl(Map<String, Object> request) {
        String id = String.valueOf(request.get("groupConversationId"));
        if (!"cancel".equals(request.get("op"))) {
            return Map.of("error", "unsupported op " + request.get("op"));
        }
        ControlSignal mode;
        try {
            mode = ControlSignal.valueOf(String.valueOf(request.get("mode")));
        } catch (IllegalArgumentException e) {
            mode = ControlSignal.CANCEL_GRACEFUL;
        }
        try {
            return Map.of("cancelled", groupConversationService.cancelLocalDiscussion(id, mode));
        } catch (Exception e) {
            return Map.of("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * The {@code error} of a {@code gdpr-stop} reply to an erasure that wrote no
     * tombstones.
     */
    static final String UNGUARDED_ERASURE_ERROR = "the erasure wrote no erasure tombstones (its coordinating node runs a release without "
            + "the erasure guarantee), so this node's asynchronously written rows are not guarded — re-run it once every node is upgraded";

    /**
     * Start of the {@code error} of a {@code gdpr-stop} reply to an erasing node
     * that does not run one of this node's stop steps.
     */
    static final String COORDINATOR_LACKS_STEPS_ERROR = "the erasing node does not run the stop step(s) ";

    private Map<String, Object> gdprStop(Map<String, Object> request) {
        boolean unguarded = !Boolean.TRUE.equals(request.get(GdprComplianceService.TOMBSTONED));
        if (unguarded) {
            // An erasure coordinated by a node of an older release: it wrote no tombstones,
            // so this node's async writers cannot see it and their late writes are not
            // guarded. The stop and the drain still run below, but the reply carries an
            // error, which every release's coordinator records as an incomplete cluster
            // stop: the erasure is not reported complete over writes nothing guards.
            LOGGER.warn("GDPR: an erasure was coordinated by a node without the erasure guarantee (an older release). Its "
                    + "asynchronously written rows (alerts) are not guarded; the stop is answered with an error so the erasure is "
                    + "reported incomplete. Upgrade every node, then re-run that erasure.");
        }
        String userIdHash;
        if (request.get("userIdSealed") != null) {
            // Sealed with the cluster signing key (B5); a node without the same key cannot
            // open it and says so, which marks the erasure's cluster step incomplete.
            var opened = signer != null && signer.isResolvable()
                    ? signer.get().unseal(String.valueOf(request.get("userIdSealed")))
                    : Optional.<String>empty();
            if (opened.isEmpty()) {
                return Map.of("stopped", 0, "error", "cannot open the sealed user id: eddi.cluster.signing.key differs on this node");
            }
            userIdHash = opened.get();
        } else {
            userIdHash = String.valueOf(request.get("userIdHash"));
        }
        int stopped = 0;
        List<String> failed = new ArrayList<>();
        // The stored form of the id, when the erasing node's audit store changes it: a
        // queued audit entry here carries that form, and it must be marked before the
        // stop below waits for the running flush, or a later drain would not match it.
        String storedUserIdHash = null;
        if (request.get("storedUserIdSealed") != null) {
            var opened = signer != null && signer.isResolvable()
                    ? signer.get().unseal(String.valueOf(request.get("storedUserIdSealed")))
                    : Optional.<String>empty();
            if (opened.isEmpty()) {
                return Map.of("stopped", 0, "error", "cannot open the sealed user id: eddi.cluster.signing.key differs on this node");
            }
            storedUserIdHash = opened.get();
        } else if (request.get("storedUserIdHash") != null) {
            storedUserIdHash = String.valueOf(request.get("storedUserIdHash"));
        }
        if (storedUserIdHash != null) {
            for (UserErasureParticipant participant : erasureParticipants) {
                try {
                    participant.noteStoredUserIdHash(storedUserIdHash);
                } catch (RuntimeException e) {
                    LOGGER.warnf("GDPR stop step %s failed for a remote erasure: %s", participant.erasureStepName(), e.getMessage());
                    failed.add(participant.erasureStepName());
                }
            }
        }
        // Every step this node knows, run or failed (a failure is reported below): the
        // erasing node compares the list with its own steps, so that a node of an
        // older release, which lacks one, does not pass for a complete stop.
        List<String> steps = new ArrayList<>();
        for (UserErasureParticipant participant : erasureParticipants) {
            if (participant.erasureStepName() != null) {
                steps.add(participant.erasureStepName());
            }
            try {
                stopped += participant.stopInFlightWorkByHash(userIdHash);
            } catch (RuntimeException e) {
                LOGGER.warnf("GDPR stop step %s failed for a remote erasure: %s", participant.erasureStepName(), e.getMessage());
                failed.add(participant.erasureStepName());
            }
        }
        // After the stop: the work this node had queued for its async writers before
        // the erasure's tombstones existed must have finished before the erasing node
        // deletes. A drain that times out is reported, which fails the cluster stop.
        Map<String, Object> drain = drainReply();
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("stopped", stopped);
        reply.put("drained", drain.get("drained"));
        reply.put(GdprComplianceService.STOP_STEPS, steps);
        List<String> errors = new ArrayList<>();
        if (!failed.isEmpty()) {
            errors.add("stop step(s) failed: " + String.join(", ", failed));
        }
        if (drain.get("error") != null) {
            errors.add(String.valueOf(drain.get("error")));
        }
        if (unguarded) {
            errors.add(UNGUARDED_ERASURE_ERROR);
        }
        // The reverse of the erasing node's own check: a coordinator of an older
        // release, which writes tombstones but lacks a stop step this node runs (the
        // logBuffer rewrite, say), does not reach its own copy of what the step
        // rewrites — and it ignores this reply's step list. The error is what every
        // release records as an incomplete cluster stop, so its erasure is not
        // reported complete.
        List<String> coordinatorLacks = GdprComplianceService.stopStepsMissingFrom(request, erasureParticipants);
        if (!coordinatorLacks.isEmpty()) {
            errors.add(COORDINATOR_LACKS_STEPS_ERROR + String.join(", ", coordinatorLacks)
                    + " (an older release), so its own copy of what they erase is not reached — re-run the erasure once every node is upgraded");
        }
        if (!errors.isEmpty()) {
            // Reported, so the erasing node records its cluster stop as incomplete.
            reply.put("error", String.join("; ", errors));
        }
        return reply;
    }

    private Map<String, Object> drainReply() {
        return erasureGuard == null ? Map.of("drained", true) : erasureGuard.drainReply();
    }
}
