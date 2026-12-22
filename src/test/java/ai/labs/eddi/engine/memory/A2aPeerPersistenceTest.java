/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A conversation an A2A peer started or continued is marked for good, and the
 * mark is stored: the same principal continuing it over REST next week still
 * gets no document library (a2a-protocol.md, File parts).
 */
@DisplayName("ConversationMemory — the A2A peer mark")
class A2aPeerPersistenceTest {

    private static ObjectMapper mapper() {
        return new ObjectMapper().registerModule(new JavaTimeModule()).configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    private static IConversationMemory roundTrip(IConversationMemory memory) throws Exception {
        String json = mapper().writeValueAsString(ConversationMemoryUtilities.convertConversationMemory(memory));
        return ConversationMemoryUtilities.convertConversationMemorySnapshot(mapper().readValue(json, ConversationMemorySnapshot.class));
    }

    @Test
    @DisplayName("memory -> snapshot -> JSON -> snapshot -> memory keeps the mark")
    void roundTripKeepsTheMark() throws Exception {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "peer");
        memory.getCurrentStep().storeData(new Data<>("input", "hi"));
        memory.setA2aPeer(true);

        assertTrue(roundTrip(memory).isA2aPeer());
    }

    @Test
    @DisplayName("sticky: false never clears it; unmarked and old documents are no peer conversation")
    void sticky() throws Exception {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "u");
        memory.getCurrentStep().storeData(new Data<>("input", "hi"));
        assertFalse(roundTrip(memory).isA2aPeer());
        memory.setA2aPeer(true);
        memory.setA2aPeer(false);
        assertTrue(memory.isA2aPeer());

        assertNull(mapper().readValue("{\"conversationState\":\"READY\"}", ConversationMemorySnapshot.class).getA2aPeer());
        assertNull(ConversationMemoryUtilities.convertConversationMemory(new ConversationMemory("c", "a", 1, "u")).getA2aPeer(),
                "an unmarked conversation stores no field");
    }

    @Test
    @DisplayName("a peer conversation has no library user, however verified its user id is")
    void noLibraryForAPeer() {
        var memory = new ConversationMemory("conv-1", "agent-1", 1, "alice");
        memory.setResolutionProvenance(Provenance.VERIFIED);
        assertTrue(LibraryIdentity.verifiedUser(memory, false).isPresent());

        memory.setA2aPeer(true);

        assertTrue(LibraryIdentity.verifiedUser(memory, false).isEmpty());
        assertTrue(LibraryIdentity.verifiedUser(memory, true).isEmpty(), "allow-self-asserted does not reopen it");
    }

    @Test
    @DisplayName("an A2A turn's task id and an A2A start's marker are peer contexts; nothing else is")
    void peerContexts() {
        Context value = new Context(Context.ContextType.string, "x");
        assertTrue(A2AConversations.isPeerContext(Map.of(A2AConversations.CONTEXT_TASK_ID, value)));
        assertTrue(A2AConversations.isPeerContext(Map.of(A2AConversations.CONTEXT_PEER, value)));
        assertFalse(A2AConversations.isPeerContext(Map.of("language", value)));
        assertFalse(A2AConversations.isPeerContext(null));
    }
}
