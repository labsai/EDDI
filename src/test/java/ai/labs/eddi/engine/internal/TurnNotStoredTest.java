/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.internal.groups.GroupLifecycleOps;
import ai.labs.eddi.engine.memory.ConcurrentConversationModificationException;
import ai.labs.eddi.engine.memory.ConversationFencedException;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.ConversationStepData;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.SimpleConversationStep;
import ai.labs.eddi.engine.model.TurnError;
import com.mongodb.MongoException;
import org.bson.BsonMaximumSizeExceededException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static ai.labs.eddi.engine.internal.TurnNotStored.Reason.CONFLICT;
import static ai.labs.eddi.engine.internal.TurnNotStored.Reason.CONVERSATION_TOO_LARGE;
import static ai.labs.eddi.engine.internal.TurnNotStored.Reason.DATA_REJECTED;
import static ai.labs.eddi.engine.internal.TurnNotStored.Reason.FENCED;
import static ai.labs.eddi.engine.internal.TurnNotStored.Reason.STORE_FAILURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnNotStoredTest {

    @Test
    @DisplayName("MongoDB's document-too-large refusals and the size guard are conversation_too_large")
    void documentTooLarge() {
        assertEquals(CONVERSATION_TOO_LARGE, TurnNotStored.classify(new MongoException(10334, "BSONObjectTooLarge")));
        assertEquals(CONVERSATION_TOO_LARGE, TurnNotStored.classify(new MongoException(17419, "Resulting document after update is larger")));
        assertEquals(CONVERSATION_TOO_LARGE, TurnNotStored.classify(new BsonMaximumSizeExceededException("Payload document size is larger")));
        assertEquals(CONVERSATION_TOO_LARGE, TurnNotStored.classify(new ConversationTooLargeException("c", 20, 10)));
    }

    @Test
    @DisplayName("a PostgreSQL data exception wrapped by the store is data_rejected; a program limit is too large")
    void postgresDataErrorsThroughTheCauseChain() {
        var nul = new ResourceStoreException("Failed to store", new SQLException("unsupported Unicode escape sequence", "22P05"));
        assertEquals(DATA_REJECTED, TurnNotStored.classify(nul));
        var tooBig = new RuntimeException(new ResourceStoreException("x", new SQLException("row too big", "54000")));
        assertEquals(CONVERSATION_TOO_LARGE, TurnNotStored.classify(tooBig));
        assertEquals(STORE_FAILURE, TurnNotStored.classify(new ResourceStoreException("x", new SQLException("down", "08006"))));
    }

    @Test
    @DisplayName("fence and revision conflicts keep their own reasons; anything else is store_failure")
    void otherReasons() {
        assertEquals(FENCED, TurnNotStored.classify(new ConversationFencedException("c", 4L, 9L)));
        assertEquals(CONFLICT, TurnNotStored.classify(new ConcurrentConversationModificationException("c", 3L)));
        assertEquals(STORE_FAILURE, TurnNotStored.classify(new IllegalStateException("boom")));
        assertEquals(STORE_FAILURE, TurnNotStored.classify(new MongoException(11000, "duplicate key")));
        assertEquals(STORE_FAILURE, TurnNotStored.classify(null));
    }

    @Test
    @DisplayName("the caller-facing error has the stable code and reason, and a fixed message")
    void errorShape() {
        TurnError error = DATA_REJECTED.error();
        assertEquals(TurnNotStored.ERROR_CODE, error.code());
        assertEquals("data_rejected", error.errorType());
        assertFalse(error.retryable());
        assertTrue(TurnNotStored.isNotStored(error));
        assertEquals(DATA_REJECTED, TurnNotStored.reasonOf(error));
        assertFalse(TurnNotStored.isNotStored(new TurnError(TurnError.TURN_FAILED, false, null, "x")));
        assertEquals(STORE_FAILURE, TurnNotStored.reasonOf(new TurnError(TurnNotStored.ERROR_CODE, true, null, "x", null, null, "future")));
    }

    @Test
    @DisplayName("a not-stored snapshot loses its answer but keeps the agents the turn deployed, so a group can still tear them down")
    void withoutAnswerKeepsSideEffectTracking() {
        var snapshot = new SimpleConversationMemorySnapshot();
        var step = new SimpleConversationStep();
        step.setConversationStep(new ArrayList<>(List.of(new ConversationStepData("output:text", "the answer", new Date(), "wf"),
                new ConversationStepData(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("sub-agent-1"), new Date(), "wf"))));
        snapshot.getConversationSteps().add(step);
        snapshot.getConversationOutputs().add(new ConversationOutput());

        TurnNotStored.withoutAnswer(snapshot, STORE_FAILURE.error());

        assertEquals(ConversationState.ERROR, snapshot.getConversationState());
        assertTrue(snapshot.getConversationOutputs().isEmpty());
        assertEquals(1, snapshot.getConversationSteps().size());
        assertEquals(List.of(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS),
                snapshot.getConversationSteps().getFirst().getConversationStep().stream().map(ConversationStepData::getKey).toList(),
                "only the side-effect bookkeeping survives, never the answer");
        var group = new GroupConversation();
        GroupLifecycleOps.propagateDynamicAgentTracking(snapshot, group);
        assertEquals(List.of("sub-agent-1"), group.getCreatedAgentIds());
    }

    @Test
    @DisplayName("a not-stored snapshot without side effects has no steps at all")
    void withoutAnswerWithoutTrackingHasNoSteps() {
        var snapshot = new SimpleConversationMemorySnapshot();
        var step = new SimpleConversationStep();
        step.setConversationStep(new ArrayList<>(List.of(new ConversationStepData("output:text", "the answer", new Date(), "wf"))));
        snapshot.getConversationSteps().add(step);

        TurnNotStored.withoutAnswer(snapshot, STORE_FAILURE.error());

        assertTrue(snapshot.getConversationSteps().isEmpty());
    }
}
