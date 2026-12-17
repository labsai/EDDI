/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads the {@code attachments} argument of an A2A skill call — <em>the one
 * parse</em> both the mandatory-approval rule and the executor use, so the call
 * that is paused and the call that is executed cannot be read differently.
 * <p>
 * Strict: duplicate keys are an error (two {@code attachments} keys must not
 * mean one thing to the rule and another to the executor), and so is any value
 * that is neither absent, {@code null}, nor an array of strings. A caller
 * treats an error as "carries files" — the rule gates the call, the executor
 * refuses it.
 */
final class A2AFileArguments {

    /** The argument's name in a skill tool's schema. */
    static final String ATTACHMENTS = "attachments";

    private static final ObjectMapper STRICT = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private A2AFileArguments() {
    }

    /**
     * The file names a call carries; empty when it carries none.
     *
     * @throws IllegalArgumentException
     *             when the arguments are not a JSON object, repeat a key, or the
     *             {@code attachments} value is not an array of strings
     */
    static List<String> names(String argumentsJson) {
        JsonNode root;
        try {
            root = STRICT.readTree(argumentsJson == null || argumentsJson.isBlank() ? "{}" : argumentsJson);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the call's arguments are not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("the call's arguments are not a JSON object");
        }
        JsonNode value = root.get(ATTACHMENTS);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException("'" + ATTACHMENTS + "' must be a list of file names");
        }
        List<String> names = new ArrayList<>(value.size());
        for (JsonNode element : value) {
            if (!element.isTextual()) {
                throw new IllegalArgumentException("'" + ATTACHMENTS + "' must be a list of file names");
            }
            names.add(element.asText());
        }
        return names;
    }

    /**
     * Whether a call carries files: a non-empty {@code attachments}, or arguments
     * that cannot be read — fail closed.
     */
    static boolean carriesFiles(String argumentsJson) {
        try {
            return !names(argumentsJson).isEmpty();
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /** The {@code message} argument, as the executor sends it. */
    static String message(String argumentsJson) {
        try {
            JsonNode root = STRICT.readTree(argumentsJson == null || argumentsJson.isBlank() ? "{}" : argumentsJson);
            JsonNode message = root != null ? root.get("message") : null;
            return message == null || message.isNull() ? "" : message.asText();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the call's arguments are not valid JSON");
        }
    }
}
