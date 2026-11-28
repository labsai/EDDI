/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.core.util.Json31;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns OpenAPI schemas into the JSON Schema subset an httpcall's
 * {@code argumentSchema} holds (see {@code ApiCall.argumentSchema} and
 * {@code ToolArgumentSchemaValidator}): {@code type}, {@code properties},
 * {@code required}, {@code items}, {@code enum}, boolean
 * {@code additionalProperties}, {@code description}, {@code nullable} and the
 * numeric, length and size bounds.
 * <p>
 * Component {@code $ref}s are resolved, at every depth, so the stored schema is
 * self-contained. A recursive reference, a composition the subset cannot
 * express ({@code anyOf}, {@code oneOf}, an {@code allOf} of non-objects) or a
 * schema without a type becomes an untyped node, which accepts any value: the
 * check stays exact where the spec is exact and never refuses what it cannot
 * read. {@code readOnly} properties are left out of request bodies, as OpenAPI
 * says they are not sent.
 */
final class OpenApiArgumentSchemas {

    private static final String SCHEMA_REF_PREFIX = "#/components/schemas/";
    private static final int MAX_DEPTH = 24;
    private static final Set<String> SCALAR_TYPES = Set.of("string", "integer", "number", "boolean");

    private OpenApiArgumentSchemas() {
    }

    /**
     * A path or query parameter. Only scalar types are kept: a path or query value
     * is substituted into the URL as text, so an array or object parameter stays a
     * string, as every parameter was before typed schemas.
     */
    static Map<String, Object> parameterSchema(Schema<?> schema, OpenAPI openAPI) {
        Map<String, Object> converted = convert(schema, openAPI, new HashSet<>(), 0);
        Object type = converted.get("type");
        if (type instanceof String name && SCALAR_TYPES.contains(name)) {
            return converted;
        }
        Map<String, Object> string = new LinkedHashMap<>();
        string.put("type", "string");
        return string;
    }

    /** A JSON request body, fully resolved. */
    static Map<String, Object> bodySchema(Schema<?> schema, OpenAPI openAPI) {
        return convert(schema, openAPI, new HashSet<>(), 0);
    }

    /**
     * One OpenAPI schema as a subset JSON Schema map. A component {@code $ref} is
     * followed; a reference already being resolved on this path (recursion), an
     * unknown or non-component reference, {@code anyOf}/{@code oneOf} and a schema
     * without a type all yield an untyped node (an empty map, plus the description)
     * that accepts any value. Depth is capped at {@link #MAX_DEPTH}.
     *
     * @param resolving
     *            component names being resolved on the current path, for cycle
     *            detection
     */
    static Map<String, Object> convert(Schema<?> schema, OpenAPI openAPI, Set<String> resolving, int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (schema == null || depth > MAX_DEPTH) {
            return out;
        }
        String ref = schema.get$ref();
        if (ref != null) {
            if (!ref.startsWith(SCHEMA_REF_PREFIX) || openAPI == null || openAPI.getComponents() == null
                    || openAPI.getComponents().getSchemas() == null) {
                return out;
            }
            String name = ref.substring(SCHEMA_REF_PREFIX.length());
            Schema<?> target = openAPI.getComponents().getSchemas().get(name);
            if (target == null || !resolving.add(name)) {
                // unknown, or a recursive structure: accept anything below this point
                return out;
            }
            try {
                return convert(target, openAPI, resolving, depth + 1);
            } finally {
                resolving.remove(name);
            }
        }
        if (schema.getAllOf() != null && !schema.getAllOf().isEmpty()) {
            return mergeAllOf(schema, openAPI, resolving, depth);
        }
        if (notEmpty(schema.getAnyOf()) || notEmpty(schema.getOneOf())) {
            putDescription(out, schema);
            return out;
        }
        String type = typeOf(schema);
        if (type == null) {
            putDescription(out, schema);
            return out;
        }
        out.put("type", type);
        putDescription(out, schema);
        if (Boolean.TRUE.equals(schema.getNullable()) || (schema.getTypes() != null && schema.getTypes().contains("null"))) {
            out.put("nullable", true);
        }
        if (notEmpty(schema.getEnum())) {
            List<Object> values = new ArrayList<>();
            for (Object value : schema.getEnum()) {
                if (value != null) {
                    values.add(plain(value));
                }
            }
            if (!values.isEmpty()) {
                out.put("enum", values);
            }
        }
        putBound(out, "minimum", schema.getMinimum(), schema.getExclusiveMinimum(), "exclusiveMinimum");
        putBound(out, "maximum", schema.getMaximum(), schema.getExclusiveMaximum(), "exclusiveMaximum");
        // OpenAPI 3.1 states an exclusive bound as its own number
        if (schema.getExclusiveMinimumValue() != null) {
            out.put("exclusiveMinimum", plain(schema.getExclusiveMinimumValue()));
        }
        if (schema.getExclusiveMaximumValue() != null) {
            out.put("exclusiveMaximum", plain(schema.getExclusiveMaximumValue()));
        }
        putInt(out, "minLength", schema.getMinLength());
        putInt(out, "maxLength", schema.getMaxLength());
        putInt(out, "minItems", schema.getMinItems());
        putInt(out, "maxItems", schema.getMaxItems());
        if ("array".equals(type)) {
            out.put("items", convert(schema.getItems(), openAPI, resolving, depth + 1));
        } else if ("object".equals(type)) {
            putObjectShape(out, schema, openAPI, resolving, depth);
        }
        return out;
    }

    /**
     * Adds an object's {@code properties} (each converted, {@code readOnly} ones
     * left out), its {@code required} names that are still declared, and a boolean
     * {@code additionalProperties}: a schema-valued one becomes {@code true} (any
     * key; the value schema is not carried). A property whose schema is
     * {@code false} is left out and closes the contract
     * ({@code additionalProperties:
     * false}), the one way the contract can keep it from being sent.
     */
    private static void putObjectShape(Map<String, Object> out, Schema<?> schema, OpenAPI openAPI, Set<String> resolving, int depth) {
        @SuppressWarnings("rawtypes")
        Map<String, Schema> properties = schema.getProperties();
        boolean forbidden = false;
        if (properties != null && !properties.isEmpty()) {
            Map<String, Object> converted = new LinkedHashMap<>();
            for (var entry : properties.entrySet()) {
                if (entry.getValue() != null && Boolean.TRUE.equals(entry.getValue().getReadOnly())) {
                    continue;
                }
                if (isFalseSchema(entry.getValue())) {
                    // A property whose schema is false is forbidden. The contract cannot say
                    // "forbidden" for one key while extra keys are otherwise allowed, so the
                    // property is left out and the contract is closed below: the stricter,
                    // safe direction - the tool can only send less than the spec permits.
                    forbidden = true;
                    continue;
                }
                converted.put(entry.getKey(), convert(entry.getValue(), openAPI, resolving, depth + 1));
            }
            Object additional = schema.getAdditionalProperties();
            if (forbidden && schema.getRequired() != null) {
                // Closing the contract would make a required key that only the
                // additionalProperties schema (or its absence) allows impossible to send.
                // Declare each such key explicitly, under the schema that governs it.
                for (String name : schema.getRequired()) {
                    if (name == null || converted.containsKey(name) || properties.containsKey(name)) {
                        continue;
                    }
                    if (additional instanceof Schema<?> additionalSchema && additionalSchema.getBooleanSchemaValue() == null
                            && !isFalseSchema(additionalSchema)) {
                        // ({"not": {}} is the 3.0 way to say false: converted, it would be an
                        // untyped schema that accepts any value.)
                        converted.put(name, convert(additionalSchema, openAPI, resolving, depth + 1));
                    } else if (additional == null || Boolean.TRUE.equals(additional)
                            || additional instanceof Schema<?> booleanSchema && Boolean.TRUE.equals(booleanSchema.getBooleanSchemaValue())) {
                        converted.put(name, new LinkedHashMap<>());
                    }
                    // additionalProperties false: the key was never sendable; left out.
                }
            }
            out.put("properties", converted);
            if (schema.getRequired() != null) {
                List<String> required = schema.getRequired().stream().filter(converted::containsKey).toList();
                if (!required.isEmpty()) {
                    out.put("required", new ArrayList<>(required));
                }
            }
        }
        Object additional = schema.getAdditionalProperties();
        if (forbidden) {
            out.put("additionalProperties", false);
        } else if (additional instanceof Boolean allowed) {
            out.put("additionalProperties", allowed);
        } else if (additional instanceof Schema<?> additionalSchema) {
            // OpenAPI 3.1 parses "additionalProperties: false" into a boolean schema, not a
            // Boolean: read as an ordinary schema it became "true", and the argument
            // contract accepted the undeclared properties the spec forbids.
            // {"not": {}}, the 3.0 spelling of false, closes it the same way.
            out.put("additionalProperties", !isFalseSchema(additionalSchema));
        }
    }

    /**
     * A schema that admits no value: the 3.1 boolean schema {@code false}, or
     * {@code {"not": {}}}, the way OpenAPI 3.0 says it.
     */
    static boolean isFalseSchema(Schema<?> schema) {
        if (schema == null) {
            return false;
        }
        if (Boolean.FALSE.equals(schema.getBooleanSchemaValue())) {
            return true;
        }
        Schema<?> not = schema.getNot();
        return not != null && not.getBooleanSchemaValue() == null && isEmptySchema(not);
    }

    /**
     * Whether {@code schema} has no keyword at all - judged from the whole schema
     * as serialized, not from a list of getters: {@code not: {minimum: 0}} keeps
     * its {@code minimum}, which a getter list without it would miss, and would
     * forbid a property that accepts every negative number.
     */
    private static boolean isEmptySchema(Schema<?> schema) {
        try {
            JsonNode tree = Json31.mapper().valueToTree(schema);
            return tree != null && tree.isObject() && tree.isEmpty();
        } catch (IllegalArgumentException e) {
            // Not serializable: not provably empty, so not treated as false.
            return false;
        }
    }

    /**
     * An {@code allOf} of objects (the usual "base type plus fields" idiom) is one
     * object with every part's properties and required names. Anything else is
     * untyped.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mergeAllOf(Schema<?> schema, OpenAPI openAPI, Set<String> resolving, int depth) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        Boolean additional = null;
        // A name one part forbids (its schema is false) stays forbidden in the merge:
        // allOf applies every part. Without this, the part closed itself, another
        // part's "true" reopened the merge, and a part declaring the same name made it
        // sendable again.
        Set<String> forbidden = new HashSet<>();
        List<Schema> parts = new ArrayList<>(schema.getAllOf());
        if (schema.getProperties() != null && !schema.getProperties().isEmpty()) {
            Schema<Object> own = new Schema<>();
            own.setType("object");
            own.setProperties(schema.getProperties());
            own.setRequired(schema.getRequired());
            parts.add(own);
        }
        for (Schema<?> part : parts) {
            Map<String, Object> converted = convert(part, openAPI, resolving, depth + 1);
            if (!"object".equals(converted.get("type"))) {
                Map<String, Object> untyped = new LinkedHashMap<>();
                putDescription(untyped, schema);
                return untyped;
            }
            if (converted.get("properties") instanceof Map<?, ?> partProperties) {
                properties.putAll((Map<String, Object>) partProperties);
            }
            if (converted.get("required") instanceof List<?> partRequired) {
                partRequired.forEach(name -> {
                    if (!required.contains(name)) {
                        required.add((String) name);
                    }
                });
            }
            if (Boolean.TRUE.equals(converted.get("additionalProperties"))) {
                additional = true;
            }
            forbidden.addAll(forbiddenNames(part, openAPI, 0));
        }
        if (!forbidden.isEmpty()) {
            properties.keySet().removeAll(forbidden);
            required.removeIf(forbidden::contains);
            // Closing the merge would make a required key that no part declares - one
            // only a part's additionalProperties allows - impossible to send. Declare each
            // such key explicitly, under the schema that governs it, as putObjectShape
            // does for a single object.
            Map<String, Map<String, Object>> undeclared = new LinkedHashMap<>();
            Set<String> declared = new HashSet<>();
            undeclaredRequired(schema, openAPI, resolving, depth, new UndeclaredWalk(new HashSet<>(), declared, undeclared), 0);
            undeclared.forEach((name, governing) -> {
                // A name some part declares is that part's to govern: left out (readOnly,
                // say), it stays out.
                if (!forbidden.contains(name) && !declared.contains(name) && !properties.containsKey(name)) {
                    properties.put(name, governing);
                    if (!required.contains(name)) {
                        required.add(name);
                    }
                }
            });
            additional = false;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "object");
        putDescription(out, schema);
        out.put("properties", properties);
        if (!required.isEmpty()) {
            out.put("required", required);
        }
        if (additional != null) {
            out.put("additionalProperties", additional);
        }
        return out;
    }

    /**
     * What {@link #undeclaredRequired} collects: the component names already
     * visited (each is walked once), every property name a part declares, and each
     * required name its own part does not declare, with the converted
     * {@code additionalProperties} schema that governs it there.
     */
    private record UndeclaredWalk(Set<String> visited, Set<String> declared, Map<String, Map<String, Object>> governed) {
    }

    /**
     * The required names of {@code part} - itself, through component references and
     * nested {@code allOf}, a bounded number of hops deep - that its own
     * {@code properties} do not declare. A part whose {@code additionalProperties}
     * is false never allows such a name, so it is not collected; a schema-valued
     * one governs it; none or true leaves it untyped.
     */
    private static void undeclaredRequired(Schema<?> part, OpenAPI openAPI, Set<String> resolving, int depth, UndeclaredWalk walk,
                                           int hops) {
        if (part == null || hops > MAX_DEPTH) {
            return;
        }
        String ref = part.get$ref();
        if (ref != null) {
            if (ref.startsWith(SCHEMA_REF_PREFIX) && openAPI != null && openAPI.getComponents() != null
                    && openAPI.getComponents().getSchemas() != null) {
                String name = ref.substring(SCHEMA_REF_PREFIX.length());
                if (walk.visited().add(name)) {
                    undeclaredRequired(openAPI.getComponents().getSchemas().get(name), openAPI, resolving, depth, walk, hops + 1);
                }
            }
            return;
        }
        @SuppressWarnings("rawtypes")
        Map<String, Schema> properties = part.getProperties() == null ? Map.of() : part.getProperties();
        walk.declared().addAll(properties.keySet());
        if (part.getRequired() != null) {
            Object additional = part.getAdditionalProperties();
            boolean closed = Boolean.FALSE.equals(additional)
                    || additional instanceof Schema<?> additionalSchema && isFalseSchema(additionalSchema);
            for (String name : part.getRequired()) {
                if (name == null || closed || properties.containsKey(name)) {
                    continue;
                }
                walk.governed().computeIfAbsent(name,
                        key -> additional instanceof Schema<?> additionalSchema && additionalSchema.getBooleanSchemaValue() == null
                                ? convert(additionalSchema, openAPI, resolving, depth + 1)
                                : new LinkedHashMap<>());
            }
        }
        if (part.getAllOf() != null) {
            for (Schema<?> nested : part.getAllOf()) {
                undeclaredRequired(nested, openAPI, resolving, depth, walk, hops + 1);
            }
        }
    }

    /**
     * The names an object part forbids - properties whose schema is false - through
     * component references and nested {@code allOf}, a bounded number of hops deep.
     */
    private static Set<String> forbiddenNames(Schema<?> part, OpenAPI openAPI, int hops) {
        Set<String> names = new HashSet<>();
        if (part == null || hops > MAX_DEPTH) {
            return names;
        }
        String ref = part.get$ref();
        if (ref != null) {
            if (ref.startsWith(SCHEMA_REF_PREFIX) && openAPI != null && openAPI.getComponents() != null
                    && openAPI.getComponents().getSchemas() != null) {
                names.addAll(forbiddenNames(openAPI.getComponents().getSchemas().get(ref.substring(SCHEMA_REF_PREFIX.length())), openAPI,
                        hops + 1));
            }
            return names;
        }
        if (part.getProperties() != null) {
            part.getProperties().forEach((name, schema) -> {
                if (isFalseSchema(schema)) {
                    names.add(name);
                }
            });
        }
        if (part.getAllOf() != null) {
            for (Schema<?> nested : part.getAllOf()) {
                names.addAll(forbiddenNames(nested, openAPI, hops + 1));
            }
        }
        return names;
    }

    /**
     * The declared type, OpenAPI 3.0 or 3.1 style, or the one implied by the shape.
     */
    static String typeOf(Schema<?> schema) {
        if (schema.getType() != null) {
            return schema.getType();
        }
        if (schema.getTypes() != null) {
            List<String> concrete = schema.getTypes().stream().filter(t -> !"null".equals(t)).toList();
            if (concrete.size() == 1) {
                return concrete.getFirst();
            }
            if (!concrete.isEmpty()) {
                return null;
            }
        }
        if (schema.getProperties() != null && !schema.getProperties().isEmpty()) {
            return "object";
        }
        if (schema.getItems() != null) {
            return "array";
        }
        return null;
    }

    /** Copies a non-blank description, trimmed. */
    private static void putDescription(Map<String, Object> out, Schema<?> schema) {
        if (schema.getDescription() != null && !schema.getDescription().isBlank()) {
            out.put("description", schema.getDescription().trim());
        }
    }

    /**
     * Adds a numeric bound under {@code keyword}, or under {@code exclusiveKeyword}
     * when the OpenAPI 3.0 {@code exclusive*} flag is set. Nothing when there is no
     * bound.
     */
    private static void putBound(Map<String, Object> out, String keyword, BigDecimal value, Boolean exclusive, String exclusiveKeyword) {
        if (value == null) {
            return;
        }
        out.put(Boolean.TRUE.equals(exclusive) ? exclusiveKeyword : keyword, plain(value));
    }

    /** Adds an integer keyword when the spec declares it. */
    private static void putInt(Map<String, Object> out, String keyword, Integer value) {
        if (value != null) {
            out.put(keyword, value);
        }
    }

    /**
     * A JSON-friendly value: a {@link BigDecimal} (how the parser reads every
     * number) becomes a long or a double, so the stored config holds plain numbers.
     */
    private static Object plain(Object value) {
        if (value instanceof BigDecimal decimal) {
            try {
                return decimal.longValueExact();
            } catch (ArithmeticException notIntegral) {
                return decimal.doubleValue();
            }
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof String) {
            return value;
        }
        return String.valueOf(value);
    }

    /** Whether the list is non-null and has an element. */
    private static boolean notEmpty(List<?> list) {
        return list != null && !list.isEmpty();
    }
}
