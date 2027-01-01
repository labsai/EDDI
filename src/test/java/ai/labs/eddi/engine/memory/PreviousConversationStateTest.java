/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.model.ConversationState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

class PreviousConversationStateTest {

    private static final String ID = "aabbccddeeff112233445566";

    @Nested
    @DisplayName("parse")
    class Parse {

        @Test
        @DisplayName("a known state is returned as it is")
        void knownState() {
            assertEquals(ConversationState.AWAITING_HUMAN, PreviousConversationState.parse("AWAITING_HUMAN", ID, ConversationState.ENDED));
        }

        @Test
        @DisplayName("no value is null")
        void noValue() {
            assertNull(PreviousConversationState.parse(null, ID, ConversationState.ENDED));
        }

        @Test
        @DisplayName("empty, lower-case, padded and unknown values are null, never an exception")
        void unknownValues() {
            for (String raw : new String[]{"", "awaiting_human", " AWAITING_HUMAN ", "NEWER_PAUSE_STATE"}) {
                assertNull(PreviousConversationState.parse(raw, ID, ConversationState.ENDED), "'" + raw + "'");
            }
        }
    }

    @Nested
    @DisplayName("unknownStateIn")
    class UnknownStateIn {

        @Test
        @DisplayName("names the raw value when valueOf refused it")
        void rawValueFromValueOf() {
            var refused = assertThrows(IllegalArgumentException.class, () -> ConversationState.valueOf("NEWER_PAUSE_STATE"));
            assertEquals("NEWER_PAUSE_STATE", PreviousConversationState.unknownStateIn(refused));
        }

        @Test
        @DisplayName("is null for any other IllegalArgumentException")
        void otherFailures() {
            assertNull(PreviousConversationState.unknownStateIn(new IllegalArgumentException("invalid hexadecimal representation")));
            assertNull(PreviousConversationState.unknownStateIn(new IllegalArgumentException((String) null)));
            assertNull(PreviousConversationState.unknownStateIn(null));
        }
    }

    @Nested
    @DisplayName("the default swapConversationState of IConversationMemoryStore")
    class DefaultSwap {

        private IConversationMemoryStore store() {
            IConversationMemoryStore store = mock(IConversationMemoryStore.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
            doNothing().when(store).setConversationState(anyString(), any());
            return store;
        }

        @Test
        @DisplayName("an unknown stored state still writes and reports no previous state")
        void unknownStateStillWrites() {
            IConversationMemoryStore store = store();
            var refused = assertThrows(IllegalArgumentException.class, () -> ConversationState.valueOf("NEWER_PAUSE_STATE"));
            doThrow(refused).when(store).getConversationState(ID);

            assertNull(store.swapConversationState(ID, ConversationState.ENDED));
            verify(store).setConversationState(ID, ConversationState.ENDED);
        }

        @Test
        @DisplayName("any other failure of the read propagates, and nothing is written")
        void otherFailurePropagates() {
            IConversationMemoryStore store = store();
            var other = new IllegalArgumentException("invalid hexadecimal representation of an ObjectId");
            doThrow(other).when(store).getConversationState(ID);

            assertSame(other, assertThrows(IllegalArgumentException.class, () -> store.swapConversationState(ID, ConversationState.ENDED)));
            verify(store, never()).setConversationState(anyString(), any());
        }
    }
}
