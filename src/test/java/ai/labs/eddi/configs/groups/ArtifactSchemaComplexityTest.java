/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Direct tests of the artifact-schema cost bound: which schemas it passes, and
 * the reason it gives for each shape it refuses.
 */
class ArtifactSchemaComplexityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String problem(String json) throws Exception {
        return ArtifactSchemaComplexity.problem(MAPPER.readTree(json));
    }

    private static void assertRefused(String json, String fragment) throws Exception {
        String problem = problem(json);
        assertNotNull(problem, "expected a refusal for " + json);
        assertTrue(problem.contains(fragment), problem);
    }

    @Test
    void nullAndNonObjectSchemasAreNotJudged() throws Exception {
        assertNull(ArtifactSchemaComplexity.problem(null));
        assertNull(problem("true"));
        assertNull(problem("[1,2]"));
    }

    @Test
    void anOrdinarySchemaPasses() throws Exception {
        assertNull(problem("""
                {"type":"object","properties":{"name":{"type":"string"},"tags":{"type":"array","items":{"type":"string"}}},
                 "patternProperties":{"^x-":{"type":"string"}},"prefixItems":[{"type":"string"}],
                 "allOf":[{"required":["name"]}],"anyOf":[{}],"oneOf":[{}],"not":{"type":"null"},
                 "if":{"required":["a"]},"then":{},"else":{},"dependentSchemas":{"a":{"required":["b"]}},
                 "additionalProperties":false,"contains":{"type":"string"},"additionalItems":[{"type":"string"}]}"""));
    }

    @Test
    void aTreeAndABinaryTreePass() throws Exception {
        assertNull(problem("{\"type\":\"object\",\"properties\":{\"children\":{\"type\":\"array\",\"items\":{\"$ref\":\"#\"}}}}"));
        assertNull(problem("{\"type\":\"object\",\"properties\":{\"left\":{\"$ref\":\"#\"},\"right\":{\"$ref\":\"#\"}}}"));
    }

    @Test
    void aReferenceBackWithoutDescendingIsRefused() throws Exception {
        assertRefused("{\"allOf\":[{\"$ref\":\"#\"}]}", "recurses endlessly");
    }

    @Test
    void twoRoutesThroughUnnamedChildrenAreRefused() throws Exception {
        assertRefused("{\"type\":\"array\",\"items\":{\"$ref\":\"#\"},\"contains\":{\"$ref\":\"#\"}}", "two routes");
    }

    @Test
    void twoRoutesThroughTheSamePropertyAreRefused() throws Exception {
        assertRefused("{\"properties\":{\"a\":{\"anyOf\":[{\"$ref\":\"#\"},{\"properties\":{\"b\":{\"$ref\":\"#\"}}}]}}}", "two routes");
    }

    @Test
    void exponentialDefinitionsAreRefusedByTheBudget() throws Exception {
        StringBuilder defs = new StringBuilder("\"d0\":{\"type\":\"string\"}");
        for (int i = 1; i <= 14; i++) {
            defs.append(",\"d").append(i).append("\":{\"allOf\":[{\"$ref\":\"#/$defs/d").append(i - 1)
                    .append("\"},{\"$ref\":\"#/$defs/d").append(i - 1).append("\"}]}");
        }
        assertRefused("{\"$defs\":{" + defs + "},\"$ref\":\"#/$defs/d14\"}", "expands to more than");
    }

    @Test
    void aReferenceToAMissingPointerIsRefused() throws Exception {
        assertRefused("{\"$ref\":\"#/$defs/missing\"}", "does not point at anything");
    }

    @Test
    void anEscapedPointerIsDecoded() throws Exception {
        assertNull(problem("{\"$defs\":{\"a b\":{\"type\":\"string\"}},\"$ref\":\"#/$defs/a%20b\"}"));
        assertRefused("{\"$ref\":\"#/$defs/%zz\"}", "not a valid JSON pointer");
    }

    /**
     * The doubling chain hidden behind percent-escaped slashes: decoded first, each
     * "x%2Fn" reads as $defs/x/n — an empty decoy — while a validator that splits
     * first reads the key "x/n", which doubles at every level. Refused, whatever
     * the order the validator uses.
     */
    @Test
    void aPercentEncodedSlashOrTildeIsRefused() throws Exception {
        StringBuilder defs = new StringBuilder("\"x\":{");
        for (int i = 0; i <= 12; i++) {
            defs.append(i == 0 ? "" : ",").append('"').append(i).append("\":{}");
        }
        defs.append("},\"x/0\":{}");
        for (int i = 1; i <= 12; i++) {
            defs.append(",\"x/").append(i).append("\":{\"allOf\":[{\"$ref\":\"#/$defs/x%2F").append(i - 1)
                    .append("\"},{\"$ref\":\"#/$defs/x%2F").append(i - 1).append("\"}]}");
        }
        assertRefused("{\"$defs\":{" + defs + "},\"$ref\":\"#/$defs/x%2F12\"}", "percent-encodes a '/' or '~'");
        assertRefused("{\"$defs\":{\"a~b\":{}},\"$ref\":\"#/$defs/a%7Eb\"}", "percent-encodes a '/' or '~'");
        // The escapes JSON Pointer itself defines mean the same to everyone.
        assertNull(problem("{\"$defs\":{\"a/b\":{},\"c~d\":{}},\"allOf\":[{\"$ref\":\"#/$defs/a~1b\"},{\"$ref\":\"#/$defs/c~0d\"}]}"));
    }

    @Test
    void anotherDialectOrANestedSchemaKeywordIsRefused() throws Exception {
        assertRefused("{\"$schema\":\"http://json-schema.org/draft-04/schema#\",\"type\":\"object\"}", "2020-12");
        assertRefused("{\"$defs\":{\"x\":{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\"}}}", "2020-12");
        assertNull(problem("{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\"}"));
        assertTrue(ArtifactSchemaComplexity.check(MAPPER.readTree("{\"$schema\":\"http://json-schema.org/draft-04/schema#\"}")).unsupported(),
                "a dialect refusal is an unsupported construct, not a cost");
        // A property NAMED "$schema" is a schema object, not the keyword.
        assertNull(problem("{\"type\":\"object\",\"properties\":{\"$schema\":{\"type\":\"string\"}}}"));
    }

    @Test
    void anchorsResolveAndAnUnknownAnchorIsRefused() throws Exception {
        assertNull(problem("{\"$defs\":{\"n\":{\"$anchor\":\"node\",\"type\":\"string\"}},\"$ref\":\"#node\"}"));
        assertNull(problem("{\"$defs\":{\"n\":{\"$dynamicAnchor\":\"node\",\"type\":\"string\"}},\"$dynamicRef\":\"#node\"}"));
        assertRefused("{\"$ref\":\"#nowhere\"}", "names an anchor the schema does not define");
    }

    @Test
    void aRecursiveRefPointsAtTheRoot() throws Exception {
        assertNull(problem("{\"properties\":{\"next\":{\"$recursiveRef\":\"#\"}}}"));
        assertRefused("{\"allOf\":[{\"$recursiveRef\":\"#\"}]}", "recurses endlessly");
    }

    @Test
    void aNonTextualReferenceIsIgnored() throws Exception {
        assertNull(problem("{\"$ref\":5,\"properties\":{\"a\":true}}"));
    }

    @Test
    void aNestedIdIsRefused() throws Exception {
        assertRefused("{\"$defs\":{\"x\":{\"$id\":\"https://example.com/x\"}}}", "nested $id");
    }

    @Test
    void anotherDocumentIsLeftToTheLoader() throws Exception {
        assertNull(problem("{\"$ref\":\"https://json-schema.org/draft/2020-12/schema\"}"));
        assertNull(problem("{\"$id\":\"https://example.com/a.json\",\"$ref\":\"other.json\"}"));
    }

    @Test
    void aRelativeReferenceWithoutAnAbsoluteIdIsRefused() throws Exception {
        assertRefused("{\"$ref\":\"other.json\"}", "is relative");
        assertRefused("{\"$id\":\"relative/id\",\"$ref\":\"other.json\"}", "is relative");
    }

    @Test
    void anInvalidUriReferenceIsRefused() throws Exception {
        assertRefused("{\"$ref\":\"a b:\\\\c\"}", "not a valid URI reference");
    }

    @Test
    void theRootIdResolvesToThisDocument() throws Exception {
        assertNull(problem("{\"$id\":\"https://example.com/a.json\",\"$defs\":{\"s\":{\"type\":\"string\"}},"
                + "\"$ref\":\"https://example.com/a.json#/$defs/s\"}"));
        assertNull(problem("{\"$id\":\"https://example.com/a.json\",\"properties\":{\"x\":{\"$ref\":\"a.json\"}}}"));
        assertRefused("{\"$id\":\"https://example.com/a.json\",\"allOf\":[{\"$ref\":\"https://example.com/a.json\"}]}", "recurses endlessly");
    }

    @Test
    void anEmptyReferenceIsTheRoot() throws Exception {
        assertRefused("{\"allOf\":[{\"$ref\":\"\"}]}", "recurses endlessly");
    }

    @Test
    void anEmptyFragmentOfTheRootIdIsTheRoot() throws Exception {
        assertRefused("{\"$id\":\"https://example.com/a.json\",\"$ref\":\"https://example.com/a.json#\"}", "recurses endlessly");
    }

    @Test
    void literalValuesAreNotDialectDeclarations() throws Exception {
        // const, enum, examples and default hold instance data, not subschemas.
        assertNull(problem("{\"const\":{\"$schema\":\"example\",\"$id\":\"x\",\"$anchor\":\"a\"}}"));
        assertNull(problem("{\"enum\":[{\"$schema\":\"example\"}]}"));
        assertNull(problem("{\"examples\":[{\"$schema\":\"example\"}],\"default\":{\"$id\":\"x\"}}"));
        assertNull(problem("{\"properties\":{\"a\":{\"const\":{\"$schema\":\"example\"}}}}"));
        // A property that happens to be called "const" is still a property: its schema
        // is checked.
        assertRefused("{\"properties\":{\"const\":{\"$schema\":\"https://json-schema.org/draft-07/schema#\"}}}", "2020-12");
        // A real nested declaration is still refused.
        assertRefused("{\"allOf\":[{\"$schema\":\"https://json-schema.org/draft-07/schema#\"}]}", "2020-12");
    }
}
