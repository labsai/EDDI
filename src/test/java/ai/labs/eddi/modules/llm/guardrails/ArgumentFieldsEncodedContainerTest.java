/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code toolCallGuardrails} pointer into an object or array argument the
 * model sent JSON-encoded as a string.
 *
 * <p>
 * The schema check accepts such a string and the executor sends it decoded, but
 * the pointer {@code /requestBody/comment} stopped at the string and selected
 * nothing: the entry did not run, its failMode did not apply, and the text went
 * out unscreened. A tool whose argument schema holds a free-form object is even
 * offered that parameter as a string, so this happened on every call.
 */
class ArgumentFieldsEncodedContainerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Map<String, Object> SCHEMA = Map.of("type", "object", "properties",
            Map.of("requestBody", Map.of("type", "object", "properties", Map.of("comment", Map.of("type", "string"), "meta",
                    Map.of("type", "object")))));

    private static final String ENCODED = "{\"requestBody\":\"{\\\"comment\\\":\\\"we signed acme\\\",\\\"meta\\\":{\\\"n\\\":1.50}}\"}";

    @Test
    @DisplayName("the schema check accepts the encoded body, and the pointer now selects the field inside it")
    void pointerReachesIntoTheEncodedArgument() throws Exception {
        assertTrue(ToolArgumentSchemaValidator.check(SCHEMA, null, ENCODED).violations().isEmpty(),
                "precondition: the call is valid and its body is sent decoded");

        var fields = ArgumentFields.parse(ENCODED).select(List.of("/requestBody/comment"));

        assertEquals(1, fields.size(), "the comment must be screened");
        assertEquals("we signed acme", fields.getFirst().text());
        assertEquals("/requestBody/comment", fields.getFirst().pointer());
    }

    @Test
    @DisplayName("a rewrite inside the encoded argument is written back into the string, the rest kept exactly")
    void redactionIsWrittenBackIntoTheString() throws Exception {
        var document = ArgumentFields.parse(ENCODED);
        var field = document.select(List.of("/requestBody/comment")).getFirst();

        assertTrue(field.replace("we signed [REDACTED]"));

        assertTrue(document.changed());
        var sent = MAPPER.readTree(document.arguments());
        assertTrue(sent.get("requestBody").isTextual(), "the argument keeps the shape the model sent");
        var body = MAPPER.readTree(sent.get("requestBody").textValue());
        assertEquals("we signed [REDACTED]", body.get("comment").textValue());
        assertTrue(sent.get("requestBody").textValue().contains("\"n\":1.50"), "numbers stay exact: " + sent);
        assertFalse(document.arguments().contains("acme"));
    }

    @Test
    @DisplayName("a wildcard and an array encoded as a string are reached too")
    void wildcardIntoAnEncodedArray() throws Exception {
        String args = "{\"items\":\"[{\\\"text\\\":\\\"a\\\"},{\\\"text\\\":\\\"b\\\"}]\"}";

        var fields = ArgumentFields.parse(args).select(List.of("/items/*/text"));

        assertEquals(List.of("a", "b"), fields.stream().map(ArgumentFields.Field::text).toList());
    }

    @Test
    @DisplayName("a string that is not JSON, or JSON that is not a container, still selects nothing")
    void plainStringsSelectNothing() throws Exception {
        assertTrue(ArgumentFields.parse("{\"requestBody\":\"just text\"}").select(List.of("/requestBody/comment")).isEmpty());
        assertTrue(ArgumentFields.parse("{\"requestBody\":\"42\"}").select(List.of("/requestBody/comment")).isEmpty());
        assertTrue(ArgumentFields.parse("{\"requestBody\":\"{broken\"}").select(List.of("/requestBody/comment")).isEmpty());
    }

    @Test
    @DisplayName("a pointer that ends at the string still selects the string itself")
    void pointerToTheStringItself() throws Exception {
        var fields = ArgumentFields.parse(ENCODED).select(List.of("/requestBody"));

        assertEquals(1, fields.size());
        assertTrue(fields.getFirst().text().contains("we signed acme"));
    }

    @Test
    @DisplayName("nothing changed means the arguments are sent byte for byte")
    void untouchedArgumentsAreUnchanged() throws Exception {
        var document = ArgumentFields.parse(ENCODED);
        document.select(List.of("/requestBody/comment"));

        assertFalse(document.changed());
        assertEquals(ENCODED, document.arguments());
    }
}
