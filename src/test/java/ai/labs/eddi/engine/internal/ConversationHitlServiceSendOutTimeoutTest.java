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
    void detectedBySource() {
        gate("none");
        sendOutPause(HitlTimeoutPolicy.AUTO_APPROVE);
        var call = memory.getHitlPendingToolCalls().getCalls().get(0);
        call.setGateReason("requireApproval: sendMail");
        call.setSource(SendOutGrant.TOOL_SOURCE);

        ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

        assertEquals(HitlTimeoutPolicy.AUTO_REJECT, memory.getHitlTimeoutPolicy());
        assertEquals("PT72H", memory.getHitlApprovalTimeout());
    }

    @Test
    @DisplayName("a sendMail pause without a known source is taken for a send-out")
    void missingSourceFailsClosed() {
        for (String source : new String[]{null, "unknown"}) {
            setUp();
            gate("none");
            sendOutPause(HitlTimeoutPolicy.WAIT_INDEFINITELY);
            var call = memory.getHitlPendingToolCalls().getCalls().get(0);
            call.setGateReason("requireApproval: sendMail");
            call.setSource(source);

            ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

            assertEquals(HitlTimeoutPolicy.AUTO_REJECT, memory.getHitlTimeoutPolicy(), "source " + source);
        }
    }

    @Test
    @DisplayName("an agent's own HTTP tool named sendMail is no send-out: its approval keeps the agent's policy")
    void otherToolOfTheSameName() {
        memory = new ConversationMemory("conv3", "agent1", 1, "alice");
        sendOutPause(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        var call = memory.getHitlPendingToolCalls().getCalls().get(0);
        call.setGateReason("requireApproval: sendMail");
        call.setSource("http");

        ConversationHitlService.applyEmailGateTimeout(memory, "PT72H");

        assertEquals(HitlTimeoutPolicy.WAIT_INDEFINITELY, memory.getHitlTimeoutPolicy());
        assertEquals("PT1M", memory.getHitlApprovalTimeout());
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
