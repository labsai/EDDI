/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.POJONode;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * Lets the Jackson 3 REST mapper read and write Jackson 2 trees.
 * <p>
 * Several REST models carry a Jackson 2 {@link JsonNode}: the OpenAI-compatible
 * request's message {@code content}, {@code user} and {@code metadata}, and a
 * group template's {@code config}. Jackson 3 knows nothing of Jackson 2 types.
 * It cannot construct a {@code JsonNode} (so every {@code /v1/chat/completions}
 * request failed), and it writes one as a bean
 * ({@code {"nodeType":"OBJECT","array":false, …}}) instead of the JSON it
 * holds. These handlers cross through the JSON text: a value is read as a
 * Jackson 3 tree and parsed by Jackson 2, and a Jackson 2 tree is written node
 * by node through the Jackson 3 generator. The wire format is the one Jackson 2
 * produced.
 * <p>
 * The bridge goes away with the rest of Jackson 2 when EDDI's code moves to
 * Jackson 3 ({@code planning/quarkus-4-upgrade-plan.md} §4).
 */
final class Jackson2TreeModule {

    /** Parses tree text only; Jackson 2's defaults for trees are what REST used. */
    private static final ObjectMapper JACKSON2 = new ObjectMapper();

    private Jackson2TreeModule() {
    }

    static SimpleModule create() {
        SimpleModule module = new SimpleModule("eddi-jackson2-trees");
        module.addSerializer(JsonNode.class, new TreeSerializer());
        module.addDeserializer(JsonNode.class, new TreeDeserializer<>(JsonNode.class));
        module.addDeserializer(ObjectNode.class, new TreeDeserializer<>(ObjectNode.class));
        module.addDeserializer(ArrayNode.class, new TreeDeserializer<>(ArrayNode.class));
        return module;
    }

    /**
     * Writes the tree node by node through the Jackson 3 generator, so that strings
     * and numbers get the same escaping and formatting as every other value in the
     * response (an emoji goes out as an escaped surrogate pair, as Jackson 2 wrote
     * it), which writing the tree's own {@code toString()} raw would not.
     */
    private static final class TreeSerializer extends ValueSerializer<JsonNode> {
        @Override
        public void serialize(JsonNode value, JsonGenerator generator, SerializationContext context) {
            write(value, generator, context);
        }

        private static void write(JsonNode node, JsonGenerator generator, SerializationContext context) {
            if (node == null || node.isNull() || node.isMissingNode()) {
                generator.writeNull();
            } else if (node.isObject()) {
                generator.writeStartObject();
                for (Map.Entry<String, JsonNode> property : node.properties()) {
                    generator.writeName(property.getKey());
                    write(property.getValue(), generator, context);
                }
                generator.writeEndObject();
            } else if (node.isArray()) {
                generator.writeStartArray();
                for (JsonNode element : node) {
                    write(element, generator, context);
                }
                generator.writeEndArray();
            } else if (node.isTextual()) {
                generator.writeString(node.textValue());
            } else if (node.isBoolean()) {
                generator.writeBoolean(node.booleanValue());
            } else if (node.isInt()) {
                generator.writeNumber(node.intValue());
            } else if (node.isLong()) {
                generator.writeNumber(node.longValue());
            } else if (node.isBigInteger()) {
                generator.writeNumber(node.bigIntegerValue());
            } else if (node.isFloat()) {
                generator.writeNumber(node.floatValue());
            } else if (node.isBigDecimal()) {
                generator.writeNumber(node.decimalValue());
            } else if (node.isNumber()) {
                generator.writeNumber(node.doubleValue());
            } else if (node instanceof POJONode pojo) {
                context.writeValue(generator, pojo.getPojo());
            } else if (node.isBinary()) {
                generator.writeBinary(binary(node));
            } else {
                generator.writeString(node.asText());
            }
        }

        private static byte[] binary(JsonNode node) {
            try {
                return node.binaryValue();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static final class TreeDeserializer<T extends JsonNode> extends ValueDeserializer<T> {
        private final Class<T> type;

        TreeDeserializer(Class<T> type) {
            this.type = type;
        }

        @Override
        public T deserialize(JsonParser parser, DeserializationContext context) {
            String json = context.readTree(parser).toString();
            JsonNode tree;
            try {
                tree = JACKSON2.readTree(json);
            } catch (JsonProcessingException e) {
                // Cannot happen for text Jackson 3 has just written; reported as the
                // value's own failure rather than a server error if it ever does.
                throw MismatchedInputException.from(parser, type, "Cannot read the value as JSON: " + e.getOriginalMessage());
            }
            if (!type.isInstance(tree)) {
                throw MismatchedInputException.from(parser, type,
                        "Expected " + (type == ArrayNode.class ? "a JSON array" : "a JSON object") + " here");
            }
            return type.cast(tree);
        }

        /**
         * A field missing from the body stays {@code null}, as with Jackson 2; only an
         * explicit JSON {@code null} becomes {@link NullNode} (below).
         */
        @Override
        public Object getAbsentValue(DeserializationContext context) {
            return null;
        }

        /** Jackson 2 read a JSON {@code null} into a tree as {@link NullNode}. */
        @Override
        public T getNullValue(DeserializationContext context) {
            return type.isInstance(NullNode.getInstance()) ? type.cast(NullNode.getInstance()) : null;
        }
    }
}
