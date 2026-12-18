/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.spi;

import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A tool that decides for itself, per call, whether a person must approve it —
 * its own gate, not a merge into the agent's {@code toolApprovals}, so neither
 * an agent's {@code exempt}, nor {@code task-approvals.mode=replace}, nor a
 * missing {@code toolApprovals} block lets such a call run unapproved. Email
 * send-out's {@code sendMail} is one (email plan v3 §10.3).
 * <p>
 * The pause is only the first layer: the executor must itself refuse a call
 * that needs approval and does not run as the approved call
 * ({@code ApprovedCallScope#approvedCall}), so a path that skipped the pause
 * cannot send.
 */
public interface ApprovalBoundToolExecutor extends ToolExecutor {

    /**
     * Whether {@code request} needs a person's approval: {@code true} pauses it,
     * {@code false} lets it run (unless another gate holds it), {@code null} means
     * it will be refused when it runs — it is left where it is, and its resolver
     * refuses it before anyone is asked ({@link ToolCallRefusedException}).
     */
    Boolean requiresApproval(ToolExecutionRequest request);

    /** The gate reason a pause of this tool is recorded with. */
    String gateReason();

    /**
     * {@code result} with every call of an approval-bound tool that needs approval
     * moved to (or kept on) the gated side under the tool's own gate reason. Never
     * moves a call the other way: a call another gate holds stays held.
     */
    static ToolApprovalGate.GateResult overlay(ToolApprovalGate.GateResult result, Map<String, ToolExecutor> executors) {
        if (result == null || executors == null || executors.values().stream().noneMatch(ApprovalBoundToolExecutor.class::isInstance)) {
            return result;
        }
        List<ToolExecutionRequest> gated = new ArrayList<>(result.gated());
        List<ToolExecutionRequest> allowed = new ArrayList<>();
        Map<String, String> reasons = new HashMap<>(result.gateReasonByCallId());
        boolean changed = false;
        for (ToolExecutionRequest request : result.gated()) {
            if (executors.get(request.name()) instanceof ApprovalBoundToolExecutor bound && Boolean.TRUE.equals(bound.requiresApproval(request))
                    && request.id() != null && !request.id().isBlank()) {
                reasons.put(request.id(), bound.gateReason());
                changed = true;
            }
        }
        for (ToolExecutionRequest request : result.allowed()) {
            if (request.name() != null && executors.get(request.name()) instanceof ApprovalBoundToolExecutor bound
                    && Boolean.TRUE.equals(bound.requiresApproval(request))) {
                gated.add(request);
                if (request.id() != null && !request.id().isBlank()) {
                    reasons.put(request.id(), bound.gateReason());
                }
                changed = true;
            } else {
                allowed.add(request);
            }
        }
        return changed ? new ToolApprovalGate.GateResult(gated, allowed, reasons, result.mandatoryByCallId()) : result;
    }

    /** Whether any of {@code executors} decides its own approvals. */
    static boolean anyIn(Map<String, ToolExecutor> executors) {
        return executors != null && executors.values().stream().anyMatch(ApprovalBoundToolExecutor.class::isInstance);
    }
}
