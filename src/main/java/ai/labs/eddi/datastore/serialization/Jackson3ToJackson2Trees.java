/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.serialization;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BaseJsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.POJONode;

import java.util.Map;

/**
 * Copies a Jackson 3 tree into a Jackson 2 tree, node by node.
 * <p>
 * {@link Jackson2TreeModule} used to cross through the tree's JSON text, which
 * had two costs:
 * <ul>
 * <li>the text was written by Jackson 3's shared node writer, whose nesting
 * limit (500) is below the REST read limit (1000, Jackson 2's). A body Jackson
 * 2 accepted failed in the conversion;</li>
 * <li>every request held the document twice more, as text and as a second
 * parse.</li>
 * </ul>
 * Copying the nodes needs neither. The depth is the one the REST parser already
 * accepted, so it stays within the configured read limit. The node types are
 * the ones Jackson 2's own parse produced for the same JSON, so the result is
 * the tree Jackson 2 read.
 */
final class Jackson3ToJackson2Trees {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private Jackson3ToJackson2Trees() {
    }

    /**
     * The Jackson 2 equivalent of {@code node}; JSON null and a missing node become
     * Jackson 2's null node.
     */
    static BaseJsonNode copy(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return NODES.nullNode();
        }
        if (node.isObject()) {
            ObjectNode object = NODES.objectNode();
            for (Map.Entry<String, JsonNode> property : node.properties()) {
                object.set(property.getKey(), copy(property.getValue()));
            }
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = NODES.arrayNode();
            for (JsonNode element : node.values()) {
                array.add(copy(element));
            }
            return array;
        }
        if (node.isString()) {
            return NODES.textNode(node.stringValue());
        }
        if (node.isBoolean()) {
            return NODES.booleanNode(node.booleanValue());
        }
        if (node.isInt()) {
            return NODES.numberNode(node.intValue());
        }
        if (node.isLong()) {
            return NODES.numberNode(node.longValue());
        }
        if (node.isBigInteger()) {
            return NODES.numberNode(node.bigIntegerValue());
        }
        if (node.isFloat()) {
            return NODES.numberNode(node.floatValue());
        }
        if (node.isBigDecimal()) {
            return NODES.numberNode(node.decimalValue());
        }
        if (node.isNumber()) {
            return NODES.numberNode(node.doubleValue());
        }
        if (node.isBinary()) {
            return NODES.binaryNode(node.binaryValue());
        }
        if (node.isPojo()) {
            return NODES.pojoNode(((POJONode) node).getPojo());
        }
        return NODES.textNode(node.asString());
    }
}
