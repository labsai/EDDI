/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.exception;

import ai.labs.eddi.datastore.serialization.JsonMapperParityTest;
import ai.labs.eddi.engine.exception.JsonBodyErrorsTest.Body;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Since Quarkus 4 the REST layer reads request bodies with Jackson 3, so a bad
 * body fails with a {@code tools.jackson} exception. These cases throw the real
 * Jackson 3 exception from the REST mapper as Quarkus builds it, and require
 * the message the sender gets to be exactly the one Jackson 2 produced for the
 * same body (the strict variant, as for configuration bodies, so that unknown
 * fields are reported too). Before this,
 * {@link MismatchedJsonInputExceptionMapper} and
 * {@link UnreadableBodyExceptionMapper} matched only Jackson 2 types, and these
 * bodies got an empty 400 in production.
 */
class Jackson3BodyErrorsTest {

    private static final ObjectMapper JACKSON2 = JsonBodyErrorsTest.MAPPER;
    private static final JsonMapper JACKSON3 = JsonMapperParityTest.restMapper().rebuild()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @ParameterizedTest
    @ValueSource(strings = {"{\"nmae\":\"x\"}", "{\"child\":{\"colr\":1}}", "{\"children\":[{\"x\":1}]}", "{\"count\":\"many\"}",
            "{\"big\":[1]}", "{\"flag\":\"maybe\"}", "{\"ratio\":\"half\"}", "{\"colour\":\"GREEN\"}", "{\"tags\":{\"a\":1}}",
            "{\"labels\":[1]}", "{\"name\":{\"a\":1}}", "{\"child\":[1]}", "[1]", "{\"shape\":{\"type\":\"square\"}}",
            "{\"shape\":{\"radius\":1}}", "{\"policy\":\"sometimes\"}", "{\"children\":[{\"policy\":\"sometimes\"}]}", "", "{\n  \"name\": tru\n}",
            "{\"name\": \"x\""})
    @DisplayName("a bad body gets the same message from Jackson 3 as it did from Jackson 2")
    void sameMessageAsJackson2(String json) {
        JsonProcessingException jackson2 = assertThrows(JsonProcessingException.class, () -> JACKSON2.readValue(json, Body.class));
        JacksonException jackson3 = assertThrows(JacksonException.class, () -> JACKSON3.readValue(json, Body.class));

        assertEquals(JsonBodyErrors.describe(jackson2), Jackson3BodyErrors.describe(jackson3), json);
    }

    @ParameterizedTest
    @ValueSource(ints = {1001, 5000})
    @DisplayName("nesting past Jackson 2's limit of 1000 is reported as a parser limit")
    void nestingLimit(int depth) {
        String json = "[".repeat(depth) + "]".repeat(depth);
        JacksonException jackson3 = assertThrows(JacksonException.class, () -> JACKSON3.readTree(json));

        assertEquals("The request body exceeds the JSON parser's limits (nesting depth, document size, "
                + "or the length of a single number or string).", Jackson3BodyErrors.describe(jackson3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"count\":\"many\"}", "{\"name\": tru}"})
    @DisplayName("the exception mappers answer a Jackson 3 failure with a message, not an empty 400")
    void mappersAnswerJackson3Failures(String json) {
        JacksonException cause = assertThrows(JacksonException.class, () -> JACKSON3.readValue(json, Body.class));

        Response response = cause instanceof MismatchedInputException mismatch
                ? new Jackson3MismatchedInputExceptionMapper().toResponse(mismatch)
                : new UnreadableBodyExceptionMapper().toResponse(new WebApplicationException(cause, Response.Status.BAD_REQUEST));

        assertEquals(400, response.getStatus());
        @SuppressWarnings("unchecked")
        Map<String, String> body = (Map<String, String>) response.getEntity();
        assertEquals(Jackson3BodyErrors.describe(cause), body.get("message"));
    }
}
