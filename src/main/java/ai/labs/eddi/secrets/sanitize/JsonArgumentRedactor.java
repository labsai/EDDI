/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

/**
 * Redacts a JSON document value by value, so that what a reader is shown has
 * the same keys, in the same order, and arrays of the same length as the
 * document itself.
 * <p>
 * {@link SecretRedactionFilter#redact} works on text: it has no notion of where
 * one JSON value ends and the next begins. That is right for a log line, but a
 * reviewer who decides about a tool call must see every argument the call has.
 * Here each string is redacted on its own, so whatever a value contains can
 * only ever change how that value is shown.
 */
public final class JsonArgumentRedactor {

    /**
     * Strict on purpose: trailing text and a repeated key are read differently by
     * different parsers, so a document with either has no single set of keys that
     * could be shown.
     */
    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();

    private JsonArgumentRedactor() {
    }

    /**
     * The arguments of a tool call as a reader may see them, or {@code null} when
     * {@code json} is not exactly one JSON object — or holds a secret as a key,
     * which cannot be masked without changing the keys. Returned as it is when
     * there is nothing to mask.
     */
    public static String redactArguments(String json) {
        return redactDocument(json, false);
    }

    /**
     * A request body as a reader may see it: value by value when it is a JSON
     * object or array, as plain text otherwise.
     */
    public static String redactBody(String body) {
        String redacted = redactDocument(body, true);
        return redacted != null ? redacted : SecretRedactionFilter.redact(body);
    }

    private static String redactDocument(String json, boolean arrayAllowed) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode document = STRICT.readTree(json);
            if (document == null || !(document.isObject() || arrayAllowed && document.isArray())) {
                return null;
            }
            boolean[] changed = {false};
            JsonNode redacted = redactNode(null, document, false, changed);
            if (redacted == null) {
                return null;
            }
            return changed[0] ? STRICT.writeValueAsString(redacted) : json;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** The redacted copy of {@code node}; null when one of its keys is a secret. */
    private static JsonNode redactNode(String key, JsonNode node, boolean credential, boolean[] changed) {
        if (node instanceof ObjectNode object) {
            ObjectNode copy = STRICT.createObjectNode();
            for (var field : object.properties()) {
                String name = field.getKey();
                if (!name.equals(SecretRedactionFilter.redact(name))) {
                    return null;
                }
                JsonNode child = redactNode(name, field.getValue(), credential || SecretRedactionFilter.isCredentialFieldName(name), changed);
                if (child == null) {
                    return null;
                }
                copy.set(name, child);
            }
            return copy;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode copy = STRICT.createArrayNode();
            for (JsonNode item : array) {
                JsonNode child = redactNode(key, item, credential, changed);
                if (child == null) {
                    return null;
                }
                copy.add(child);
            }
            return copy;
        }
        if (!node.isTextual() && !(credential && node.isNumber())) {
            return node;
        }
        String value = node.asText();
        String redacted = SecretRedactionFilter.redact(credential ? SecretRedactionFilter.maskCredentialValue(value) : value);
        // Asked about the masked value too: what is left of it can still be masked
        // because of the name, and a second pass must change nothing.
        if (isMaskedNextTo(key, redacted)) {
            redacted = SecretRedactionFilter.REDACTED;
        }
        if (redacted.equals(value)) {
            return node;
        }
        changed[0] = true;
        return TextNode.valueOf(redacted);
    }

    /**
     * Whether the text rules mask {@code value} only because of the name in front
     * of it ({@code Cookie: a=b}). Those rules see a name and its value side by
     * side; this walk has to put them there.
     */
    private static boolean isMaskedNextTo(String key, String value) {
        if (key == null || value.isEmpty()) {
            return false;
        }
        String line = key + ": " + value;
        return !line.equals(SecretRedactionFilter.redact(line));
    }
}
