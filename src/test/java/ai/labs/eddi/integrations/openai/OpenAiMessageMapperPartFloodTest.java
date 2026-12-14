/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.openai;

import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.integrations.openai.model.ChatCompletionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * m09-1: a /v1 message made of many content parts that yield no attachment used
 * to write one WARN per part — a million parts in a 25 MB body, enough to
 * overwrite the log ring buffer — because only usable parts counted against the
 * per-turn cap.
 */
@DisplayName("OpenAiMessageMapper — unusable content parts cannot flood the log")
class OpenAiMessageMapperPartFloodTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OpenAiMessageMapper mapper = new OpenAiMessageMapper(objectMapper, 5);

    private InputData map(String json) throws Exception {
        return mapper.toInputData(objectMapper.readValue(json, ChatCompletionRequest.class));
    }

    private List<String> logged(ThrowingRunnable action) throws Exception {
        List<String> records = new ArrayList<>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    var parameters = record.getParameters();
                    records.add(parameters == null ? record.getMessage() : String.format(record.getMessage(), parameters));
                }
            }

            @Override
            public void flush() {
                // nothing is buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        var logger = Logger.getLogger(OpenAiMessageMapper.class.getName());
        Level previousLevel = logger.getLevel();
        boolean previousUseParentHandlers = logger.getUseParentHandlers();
        logger.setLevel(Level.ALL);
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
            logger.setUseParentHandlers(previousUseParentHandlers);
        }
        return records;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    @DisplayName("10,000 empty file parts: at most two warnings, not 10,000")
    void manyUnusablePartsLogASummary() throws Exception {
        var body = new StringBuilder("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}");
        for (int i = 0; i < 10_000; i++) {
            body.append(",{\"type\":\"file\",\"file\":{}}");
        }
        body.append("]}]}");

        InputData[] input = new InputData[1];
        List<String> warnings = logged(() -> input[0] = map(body.toString()));

        assertEquals("hi", input[0].getInput());
        assertFalse(input[0].getContext().containsKey("attachment_0"));
        assertTrue(warnings.size() <= 2, warnings.size() + " warnings: " + (warnings.isEmpty() ? "" : warnings.getFirst()));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("Skipped 5 attachment part(s)")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("Dropped 9995 attachment(s)")), warnings.toString());
    }

    @Test
    @DisplayName("unusable parts take a place under the cap, so usable ones after them are dropped")
    void unusablePartsCountAgainstTheCap() throws Exception {
        var body = new StringBuilder("{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}");
        for (int i = 0; i < 5; i++) {
            body.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64\"}}");
        }
        body.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":\"https://example.com/a.png\"}}]}]}");

        InputData input = map(body.toString());

        assertFalse(input.getContext().containsKey("attachment_0"));
    }

    @Test
    @DisplayName("a client file name or file id is logged sanitized and cut short")
    void clientNamesAreBoundedInTheLog() throws Exception {
        String longName = "n".repeat(5_000) + "\nforged line";
        String json = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"},"
                + "{\"type\":\"file\",\"file\":{\"filename\":" + objectMapper.writeValueAsString(longName)
                + ",\"file_id\":" + objectMapper.writeValueAsString("i".repeat(5_000)) + "}}]}]}";

        List<String> warnings = logged(() -> map(json));

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().length() < 400, "warning is " + warnings.getFirst().length() + " characters");
        assertFalse(warnings.getFirst().contains("\n"), warnings.getFirst());
    }
}
