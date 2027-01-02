/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code feed} origin taint of a source watch: restricted like a mail turn
 * by {@link EscalationGuard}, but none of the mail-only rules, and never
 * lowering a stored {@code email}.
 */
@DisplayName("TurnOrigin.FEED — a stranger's feed")
class FeedOriginTest {

    private final ResolutionPrincipalContext principals = new ResolutionPrincipalContext();

    @AfterEach
    void tearDown() {
        principals.clear();
    }

    @Test
    @DisplayName("email is the stronger of the two; unknown values are ignored")
    void values() {
        assertEquals(TurnOrigin.FEED, TurnOrigin.normalise(" Feed "));
        assertNull(TurnOrigin.normalise("rss"));
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.combine(TurnOrigin.EMAIL, TurnOrigin.FEED));
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.combine(TurnOrigin.FEED, TurnOrigin.EMAIL));
        assertEquals(TurnOrigin.FEED, TurnOrigin.combine(null, TurnOrigin.FEED));
        assertEquals(TurnOrigin.FEED, TurnOrigin.fromHeaderValues(List.of("x", "feed", "")));
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromHeaderValues(List.of("feed", "email")));
        assertTrue(TurnOrigin.isTainted(TurnOrigin.FEED));
        assertFalse(TurnOrigin.isEmail(TurnOrigin.FEED));
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.sticky(TurnOrigin.EMAIL, TurnOrigin.FEED));
        assertEquals("later", TurnOrigin.sticky("later", null), "a value this version does not know is kept");
    }

    @Test
    @DisplayName("a context or metadata is never lowered from email to feed")
    void stampingNeverLowers() {
        Map<String, Object> mail = Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL);
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromMetadata(TurnOrigin.stampMetadata(mail, TurnOrigin.FEED)));
        Map<String, Context> context = Map.of(TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, TurnOrigin.EMAIL));
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromContext(TurnOrigin.withOrigin(context, TurnOrigin.FEED)));
        assertEquals(TurnOrigin.FEED, TurnOrigin.fromContext(TurnOrigin.withOrigin(null, TurnOrigin.FEED)));
    }

    @Test
    @DisplayName("a stored conversation or discussion keeps feed, takes email, and is never lowered")
    void storedTaint() {
        var memory = new ConversationMemory("agent-1", 1, "user-1");
        memory.setOrigin(TurnOrigin.FEED);
        memory.setOrigin(null);
        var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);
        assertEquals(TurnOrigin.FEED, snapshot.getOrigin());
        assertEquals(TurnOrigin.FEED, ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot).getOrigin());
        memory.setOrigin(TurnOrigin.EMAIL);
        memory.setOrigin(TurnOrigin.FEED);
        assertEquals(TurnOrigin.EMAIL, memory.getOrigin());

        var gc = new GroupConversation();
        gc.setOrigin(TurnOrigin.FEED);
        gc.setOrigin(null);
        assertEquals(TurnOrigin.FEED, gc.getOrigin());
        gc.setOrigin(TurnOrigin.EMAIL);
        gc.setOrigin(TurnOrigin.FEED);
        assertEquals(TurnOrigin.EMAIL, gc.getOrigin(), "a gated cadence with feed tasks must end up email");
    }

    @Test
    @DisplayName("a watch user id is tainted even without a stored origin")
    void watchIdentity() {
        assertEquals(TurnOrigin.FEED, TurnOrigin.of(new ResolutionPrincipal("watch:w1", Provenance.SELF_ASSERTED)));
        assertEquals(TurnOrigin.FEED, TurnOrigin.ofConversation(null, "watch:w1"));
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.of(new ResolutionPrincipal("email-anon:0123", Provenance.SELF_ASSERTED, TurnOrigin.FEED)));
    }

    @Test
    @DisplayName("a feed turn is refused guarded operations and approvals, and configuration writes without a person's approval")
    void escalationGuard() {
        principals.bind(new ResolutionPrincipal("alice", Provenance.VERIFIED, TurnOrigin.FEED));
        URI config = URI.create("https://eddi.example.com/llmstore/llmconfigurations");

        assertEquals(EscalationGuard.REFUSAL, EscalationGuard.refuseTool("resume_conversation").orElseThrow());
        assertEquals(EscalationGuard.REFUSAL, EscalationGuard.refuseTool("approve_group_phase", true).orElseThrow(),
                "no approval unlocks deciding approvals");
        assertEquals(EscalationGuard.CONFIG_REFUSAL, EscalationGuard.refuseTool("update_agent").orElseThrow());
        assertEquals(EscalationGuard.CONFIG_REFUSAL, EscalationGuard.refuseRequest("PUT", config).orElseThrow());
        assertTrue(EscalationGuard.refuseTool("update_agent", true).isEmpty());
        assertTrue(EscalationGuard.refuseRequest("POST", URI.create("https://eddi.example.com/agents/c1/resume")).isPresent());
        assertTrue(EscalationGuard.refuseTool("calculator").isEmpty());
        assertTrue(TurnOrigin.currentIsTainted());
        assertFalse(TurnOrigin.currentIsEmail());
    }

    @Test
    @DisplayName("an inbound request carrying the feed header is refused the same, and runs as feed")
    void inboundHeader() throws Exception {
        try (var request = TurnOriginTestSupport.inboundRequest("feed")) {
            assertEquals(TurnOrigin.FEED, TurnOrigin.current());
            assertTrue(EscalationGuard.refuseTool("update_email_senders").isPresent());
        }
        assertTrue(EscalationGuard.refuseInbound("POST", "/channelstore/channels",
                TurnOrigin.fromHeaderValues(List.of("feed")) != null, false).isPresent());
    }

    @Test
    @DisplayName("mail-only rules do not fire for a feed turn")
    void mailOnlyRulesStayOff() {
        var memory = new ConversationMemory("agent-1", 1, "watch:w1");
        memory.setOrigin(TurnOrigin.FEED);
        memory.getCurrentStep().storeData(new Data<>("context:" + TurnOrigin.CONTEXT_KEY,
                new Context(Context.ContextType.string, TurnOrigin.FEED)));
        memory.getCurrentStep().storeData(new Data<>(EmailReplyReview.STEP_KEY, EmailReplyReview.contextValue("always", null)));
        memory.getCurrentStep().storeData(
                new Data<>(SendOutGrant.STEP_KEY, SendOutGrant.contextValue("i1", "a@example.com", "row", "agent-1", "run")));
        principals.bind(new ResolutionPrincipal("watch:w1", Provenance.SELF_ASSERTED, TurnOrigin.FEED));

        assertFalse(EmailReplyReview.armed(memory));
        assertNull(SendOutGrant.of(memory));
        Map<String, Object> metadata = Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.FEED);
        assertFalse(EmailApprovalGate.gateCreatedSchedule(metadata, null).containsKey(EmailApprovalGate.SCHEDULE_METADATA_KEY));
        assertNull(EmailApprovalGate.carriedByCadence(metadata));
    }
}
