/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("LiveAnswerStream — filter, track and retract one task's streamed answer")
class LiveAnswerStreamTest {

    private ConversationEventSink sink;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        sink = mock(ConversationEventSink.class);
        when(sink.canRetractStreamedText()).thenReturn(true);
        meters = new SimpleMeterRegistry();
    }

    private double count(String name, String... tags) {
        var counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("field mode: only the field's decoded text reaches the sink")
    void fieldOnly() {
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        var live = stream.liveSink();
        live.onToken("{\"analysis\": {\"x\": 1}, \"ans");
        live.onToken("wer\": \"Hel");
        live.onToken("lo\\nthere\", \"quickReplies\": [\"a\"]}");
        verify(sink).onToken("Hel");
        verify(sink).onToken("lo\nthere");
        verify(sink, never()).onToken("{\"analysis\": {\"x\": 1}, \"ans");
        assertTrue(stream.fieldShown());
        stream.recordFieldOutcome();
        assertEquals(1, count(LiveAnswerStream.METER_TEXT_FIELD, "outcome", "streamed"));
    }

    @Test
    @DisplayName("the sink's other events pass through the live sink unchanged")
    void delegates() {
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        stream.liveSink().onLlmRetry("invalid_json", 1);
        stream.liveSink().onToolCall("weather");
        verify(sink).onLlmRetry("invalid_json", 1);
        verify(sink).onToolCall("weather");
        assertTrue(stream.liveSink().canRetractStreamedText());
    }

    @Test
    @DisplayName("retract: stream_retracted once, only after something was shown, then the next attempt starts clean")
    void retract() {
        var stream = new LiveAnswerStream(sink, "t1", "answer", true, meters);
        assertFalse(stream.retract(LiveAnswerStream.RETRACT_RETRY, "invalid_json"));
        verify(sink, never()).onStreamRetracted(anyString(), anyString(), anyInt());

        stream.liveSink().onToken("{\"answer\": \"first");
        assertTrue(stream.retract(LiveAnswerStream.RETRACT_RETRY, "invalid_json"));
        assertFalse(stream.retract(LiveAnswerStream.RETRACT_RETRY, "invalid_json"));
        verify(sink).onStreamRetracted(eq("retry"), eq("t1"), anyInt());
        assertEquals(1, count(LiveAnswerStream.METER_RETRACTED, "reason", "retry", "cause", "invalid_json"));
        assertFalse(stream.shown());

        stream.startRound(false);
        stream.liveSink().onToken("{\"answer\": \"second\"}");
        InOrder order = inOrder(sink);
        order.verify(sink).onToken("first");
        order.verify(sink).onStreamRetracted(eq("retry"), eq("t1"), anyInt());
        order.verify(sink).onToken("second");
    }

    @Test
    @DisplayName("a sink that cannot retract is never sent stream_retracted")
    void cannotRetract() {
        when(sink.canRetractStreamedText()).thenReturn(false);
        var stream = new LiveAnswerStream(sink, "t", null, false, meters);
        stream.emitWhole("text");
        assertFalse(stream.retract(LiveAnswerStream.RETRACT_GUARDRAIL, "regex-filter"));
        verify(sink, never()).onStreamRetracted(anyString(), any(), anyInt());
    }

    @Test
    @DisplayName("plain mode: tokens pass unchanged; a later round is separated from the earlier one")
    void plainRounds() {
        var stream = new LiveAnswerStream(sink, "t", null, true, meters);
        assertEquals("Let me check.", stream.filter("Let me check."));
        stream.startRound(true);
        assertEquals(LiveAnswerStream.ROUND_SEPARATOR + "It is sunny", stream.filter("It is sunny"));
        assertEquals(".", stream.filter("."));
        assertTrue(stream.shown());
        assertFalse(stream.fieldMode());
    }

    @Test
    @DisplayName("emitFieldOf shows the parsed field once, only when it did not stream, never a non-string")
    void emitFieldOf() {
        var stream = new LiveAnswerStream(sink, "t", "answer", false, meters);
        stream.emitFieldOf("raw string reply");
        stream.emitFieldOf(Map.of("answer", 3));
        verify(sink, never()).onToken(anyString());
        stream.emitFieldOf(Map.of("answer", "parsed text"));
        stream.emitFieldOf(Map.of("answer", "parsed text"));
        verify(sink).onToken("parsed text");
        stream.recordFieldOutcome();
        stream.recordFieldOutcome();
        assertEquals(1, count(LiveAnswerStream.METER_TEXT_FIELD, "outcome", "single_chunk"));
    }

    @Test
    @DisplayName("a field that never turns up counts as not_found")
    void notFound() {
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        stream.liveSink().onToken("{\"other\": \"x\"}");
        stream.emitFieldOf(Map.of("other", "x"));
        stream.recordFieldOutcome();
        verify(sink, never()).onToken(anyString());
        assertEquals(1, count(LiveAnswerStream.METER_TEXT_FIELD, "outcome", "not_found"));
    }

    @Test
    @DisplayName("retract tells the client how many UTF-16 code units this task showed, separators included")
    void retractCountsChars() {
        var stream = new LiveAnswerStream(sink, "t", null, true, meters);
        stream.filter("Let me check 🎉"); // 15 code units: the emoji is two
        stream.startRound(true);
        stream.filter("Done"); // "\n\n" + 4
        assertEquals(21, stream.shownChars());
        assertTrue(stream.retract(LiveAnswerStream.RETRACT_GUARDRAIL, "judge"));
        verify(sink).onStreamRetracted("guardrail", "t", 21);
        assertEquals(0, stream.shownChars());
        stream.emitWhole("new");
        assertEquals(3, stream.shownChars());
    }

    @Test
    @DisplayName("line breaks are sent and counted as the client receives them: \\r\\n and \\r become \\n")
    void lineBreaksCountedAsReceived() {
        var stream = new LiveAnswerStream(sink, "t", null, true, meters);
        assertEquals("a\nb\n", stream.filter("a\r\nb\r"));
        stream.emitWhole("c\r\nd");
        verify(sink).onToken("c\nd");
        assertEquals(7, stream.shownChars());
        assertTrue(stream.retract(LiveAnswerStream.RETRACT_RETRY, "invalid_json"));
        verify(sink).onStreamRetracted("retry", "t", 7);
    }

    @Test
    @DisplayName("a sink that cannot retract keeps what it was shown: retract changes nothing, so no replacement is appended")
    void nonRetractingKeepsShown() {
        when(sink.canRetractStreamedText()).thenReturn(false);
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        stream.liveSink().onToken("{\"answer\": \"partial");
        assertFalse(stream.retract(LiveAnswerStream.RETRACT_FALLBACK, "fallback"));
        assertTrue(stream.shown());
        assertTrue(stream.fieldShown());
    }

    @Test
    @DisplayName("prose a round streamed and the parser then wrapped into the field is not sent twice; a longer value sends only the rest")
    void wrappedProseNotDuplicated() {
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        stream.startRound(true);
        stream.liveSink().onToken("It is sunny ");
        stream.liveSink().onToken("today.");
        stream.emitFieldOf(Map.of("answer", "It is sunny today."));
        verify(sink).onToken("It is sunny ");
        verify(sink).onToken("today.");
        verify(sink, times(2)).onToken(anyString());

        var cut = new LiveAnswerStream(sink, "t2", "answer", true, meters);
        cut.startRound(true);
        cut.liveSink().onToken("Half of");
        cut.emitFieldOf(Map.of("answer", "Half of it"));
        verify(sink).onToken(" it");
    }

    @Test
    @DisplayName("an unrelated field value after streamed prose follows it after a separator")
    void unrelatedFieldAfterProse() {
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        stream.startRound(true);
        stream.liveSink().onToken("Checking.");
        stream.emitFieldOf(Map.of("answer", "Shipped"));
        verify(sink).onToken(LiveAnswerStream.ROUND_SEPARATOR + "Shipped");
    }

    @Test
    @DisplayName("visibleText is what the field stream would show of a complete reply")
    void visibleText() {
        var stream = new LiveAnswerStream(sink, "t", "answer", true, meters);
        assertEquals("hi", stream.visibleText("{\"analysis\": {\"a\": \"x\"}, \"answer\": \"hi\"}"));
        assertEquals("", stream.visibleText("{\"other\": 1}"));
        assertEquals("raw", new LiveAnswerStream(sink, "t", null, true, meters).visibleText("raw"));
    }
}
