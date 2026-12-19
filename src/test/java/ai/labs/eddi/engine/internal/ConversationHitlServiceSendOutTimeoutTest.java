/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A paused send-out (email plan v3 §10.3) expires as a rejection: an unanswered
 * {@code sendMail} never goes out, whatever the agent's timeout policy — also
 * on a target whose email gate is {@code none}, where no other email rule
 * touches the pause.
 */
class ConversationHitlServiceSendOutTimeoutTest {

    private ConversationMemory memory;

    @BeforeEach
    void setUp() {
        memory = new ConversationMemory("conv1", "agent1", 1, "email:int1:staff@company.com");
        memory.setOrigin(TurnOrigin.EMAIL);
    }

    private void gate(String policy) {
        memory.getCurrentStep().storeData(new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY,
                EmailApprovalGate.contextValue(policy, List.of(), false, null, null)));
    }

    private void sendOutPause(HitlTimeoutPolicy agentPolicy) {
        memory.setHitlPauseType("TOOL_CALL");
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setToolName("sendMail");
        call.setGateReason(SendOutGrant.GATE_REASON);
        var batch = new PendingToolCallBatch();
        batch.setCalls(List.of(call));
        memory.setHitlPendingToolCalls(batch);
        memory.setHitlTimeoutPolicy(agentPolicy);
        memory.setHitlApprovalTimeout("PT1M");
    }

    @Test
    @DisplayName("under approvalPolicy none, an agent AUTO_APPROVE does not approve an expired send: it is rejected after the expiry")
    void expiryNeverApprovesUnderNone() {
        gate("none");
        sendOutPause(HitlTimeoutPolicy.AUTO_APPROVE);

        ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

        assertEquals(HitlTimeoutPolicy.AUTO_REJECT, memory.getHitlTimeoutPolicy());
        assertEquals("PT72H", memory.getHitlApprovalTimeout(), "the send-out expiry, not the agent's minute");
    }

    @Test
    @DisplayName("a sendMail pause recorded under another gate's reason is still a send-out: rejected after the expiry")
    void detectedByToolName() {
        gate("none");
        sendOutPause(HitlTimeoutPolicy.AUTO_APPROVE);
        memory.getHitlPendingToolCalls().getCalls().get(0).setGateReason("requireApproval: sendMail");

        ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

        assertEquals(HitlTimeoutPolicy.AUTO_REJECT, memory.getHitlTimeoutPolicy());
        assertEquals("PT72H", memory.getHitlApprovalTimeout());
    }

    @Test
    @DisplayName("with no recorded gate at all the expired send is rejected too")
    void expiryWithoutGate() {
        memory = new ConversationMemory("conv2", "agent1", 1, "email:int1:staff@company.com");
        sendOutPause(HitlTimeoutPolicy.AUTO_APPROVE);

        ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

        assertEquals(HitlTimeoutPolicy.AUTO_REJECT, memory.getHitlTimeoutPolicy());
        assertEquals("PT72H", memory.getHitlApprovalTimeout());
    }

    @Test
    @DisplayName("under a gating policy the send-out pause gets the expiry as well, not just a demoted agent policy")
    void expiryUnderActions() {
        gate("actions");
        sendOutPause(HitlTimeoutPolicy.WAIT_INDEFINITELY);

        ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

        assertEquals(HitlTimeoutPolicy.AUTO_REJECT, memory.getHitlTimeoutPolicy());
        assertEquals("PT72H", memory.getHitlApprovalTimeout());
    }
}
