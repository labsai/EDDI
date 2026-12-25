/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a conversation inherits from the turn that hands work to it.
 */
@DisplayName("DynamicAgentToolsProvider — what handed-over work inherits")
class HandOverContextTest {

    private static ConversationMemory turn(String key, String value) {
        var memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "alice");
        if (key != null) {
            memory.getCurrentStep().storeData(new Data<>("context:" + key, new Context(Context.ContextType.string, value)));
        }
        return memory;
    }

    @Test
    @DisplayName("a member's turn hands on its own discussion")
    void memberTurnHandsOnItsDiscussion() {
        Map<String, Context> handOver = DynamicAgentToolsProvider.handOverContext(turn("groupConversationId", "gc-1"));

        assertEquals("gc-1", handOver.get(ClientContextGuard.KEY_ORIGIN_GROUP_CONVERSATION_ID).getValue());
        assertEquals(1, handOver.size(), "never the member key itself: a callee is not a member of the discussion");
    }

    @Test
    @DisplayName("handed-over work hands the same discussion on, so the rule holds across hops")
    void originGroupIdIsForwardedAcrossHops() {
        Map<String, Context> secondHop = DynamicAgentToolsProvider.handOverContext(turn("originGroupConversationId", "gc-1"));

        assertEquals("gc-1", DiscussionAudience.idOf(secondHop));
    }

    @Test
    @DisplayName("a turn only its user reads hands on nothing")
    void oneToOneHandsOnNothing() {
        assertTrue(DynamicAgentToolsProvider.handOverContext(turn(null, null)).isEmpty());
    }

    @Test
    @DisplayName("a turn a check-back started hands its place in the chain on")
    void checkBackChainIsHandedOn() {
        Map<String, Context> handOver = DynamicAgentToolsProvider.handOverContext(turn("followUpDepth", "2"));

        assertEquals("2", handOver.get(ClientContextGuard.KEY_FOLLOW_UP_DEPTH).getValue());
    }
}
