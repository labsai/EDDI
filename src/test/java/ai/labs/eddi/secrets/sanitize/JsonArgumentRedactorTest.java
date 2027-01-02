/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("JSON documents are redacted value by value")
class JsonArgumentRedactorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> NAMES = List.of("note", "url", "password", "apiKey", "Authorization", "Cookie", "x");

    /** Same keys in the same order, arrays of the same length. */
    private static void assertSameShape(JsonNode expected, JsonNode actual, String what) {
        if (expected.isObject()) {
            assertTrue(actual.isObject(), what);
            assertEquals(names(expected), names(actual), what);
            for (String name : names(expected)) {
                assertSameShape(expected.get(name), actual.get(name), what);
            }
        } else if (expected.isArray()) {
            assertEquals(expected.size(), actual.size(), what);
            for (int i = 0; i < expected.size(); i++) {
                assertSameShape(expected.get(i), actual.get(i), what);
            }
        } else {
            assertTrue(actual.isValueNode(), what);
        }
    }

    private static List<String> names(JsonNode object) {
        var names = new ArrayList<String>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    @DisplayName("keys and array lengths stay; values under a credential name are masked, however deep")
    void redactArgumentsKeepsKeysAndArrayLengths() throws Exception {
        String json = "{\"to\":\"bob\",\"password\":{\"old\":\"correct-horse\",\"pin\":1234567890,\"on\":true},"
                + "\"items\":[\"a\",{\"token\":\"fixture-token-1\"},3],\"n\":null}";

        String redacted = JsonArgumentRedactor.redactArguments(json);

        assertEquals("{\"to\":\"bob\",\"password\":{\"old\":\"<REDACTED>\",\"pin\":\"<REDACTED>\",\"on\":true},"
                + "\"items\":[\"a\",{\"token\":\"<REDACTED>\"},3],\"n\":null}", redacted);
        assertSameShape(JSON.readTree(json), JSON.readTree(redacted), redacted);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ai.labs.eddi.secrets.sanitize.SecretRedactionFilterProviderShapesTest#secrets")
    @DisplayName("nothing the text filter masks becomes legible, under any name, and the shape is kept")
    void neverWeakerThanTheTextFilter(String what, String secret, String mustVanish) throws Exception {
        for (String name : NAMES) {
            for (String value : List.of(secret, "see " + secret + " there", secret + "\"")) {
                String json = JSON.writeValueAsString(Map.of(name, value, "list", List.of(value, "plain"), "after", Map.of("k", "v")));

                String redacted = JsonArgumentRedactor.redactArguments(json);

                assertFalse(redacted.contains(mustVanish), what + " under " + name + ": " + redacted);
                assertSameShape(JSON.readTree(json), JSON.readTree(redacted), redacted);
                assertEquals("v", JSON.readTree(redacted).at("/after/k").asText());
                assertEquals(redacted, JsonArgumentRedactor.redactArguments(redacted), what + " is idempotent");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"authorization=digest a=\"", "Authorization: Digest username=\"x", "Authorization: Basic ", "Cookie: a=", "password=",
            "api_key: \"", "Bearer ", "${vault:", "https://u:", "-----BEGIN PRIVATE KEY-----"})
    @DisplayName("whatever one value starts, the other values stay as they are")
    void aValueCannotReachItsNeighbours(String opening) throws Exception {
        String json = JSON.writeValueAsString(new TreeMap<>(Map.of("a", opening, "b", "bob@example.org", "c", "9999", "d", "\"")));

        JsonNode redacted = JSON.readTree(JsonArgumentRedactor.redactArguments(json));

        assertEquals("bob@example.org", redacted.get("b").asText());
        assertEquals("9999", redacted.get("c").asText());
        assertEquals("\"", redacted.get("d").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "null", "[1]", "\"x\"", "to=bob", "{\"a\":1} x", "{\"a\":1}{\"b\":2}", "{\"a\":1,\"a\":2}",
            "{\"o\":{\"a\":1,\"a\":2}}", "{\"sk-ant-api03-fixturefixturefixturefixture\":1}"})
    @DisplayName("anything but one clean JSON object has no shown form")
    void notOneCleanObject(String text) {
        assertNull(JsonArgumentRedactor.redactArguments(text));
    }

    @Test
    @DisplayName("a document without a secret is returned as it is, formatting and numbers included")
    void unchangedWithoutSecrets() {
        String json = "{ \"amount\" : 1.50,\n\"big\":12345678901234567890.10, \"signature\":\"Kind regards, Bob\" }";
        assertSame(json, JsonArgumentRedactor.redactArguments(json));
        assertSame("[1, 2]", JsonArgumentRedactor.redactBody("[1, 2]"));
    }

    @Test
    @DisplayName("a body that is not JSON goes through the text filter")
    void otherBodies() {
        assertEquals("a=1&b=2", JsonArgumentRedactor.redactBody("a=1&b=2"));
        assertEquals("api-key: <REDACTED>", JsonArgumentRedactor.redactBody("api-key: fixturefixturefixturefixture"));
        assertNull(JsonArgumentRedactor.redactBody(null));
        assertEquals("api-key: <REDACTED>", JsonArgumentRedactor.redactBodyForRecord("api-key: fixturefixturefixturefixture"));
        assertNull(JsonArgumentRedactor.redactBodyForRecord(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tokenAddress", "token_address", "token-symbol", "tokenizer", "passwordless", "secretary", "secretName", "tokens_limit",
            "tokenContractAddress", "tokenAddress2"})
    @DisplayName("a name that only contains a credential word is shown, and so is everything below it")
    void namesAboutSomethingElseAreShown(String name) {
        for (String value : List.of("\"0xfixture-address-1\"", "1234567890", "{\"unusual name\":[\"Alice Example\"]}")) {
            String json = "{\"" + name + "\":" + value + "}";
            assertSame(json, JsonArgumentRedactor.redactArguments(json));
        }
        String text = "{\"" + name + "\":\"0xfixture-address-1\"}";
        String masked = "{\"" + name + "\":\"<REDACTED>\"}";
        assertSame(text, JsonArgumentRedactor.redactBody(text));
        assertEquals(masked, JsonArgumentRedactor.redactArgumentsForRecord(text), "a copy that is stored");
        assertEquals(masked, JsonArgumentRedactor.redactBodyForRecord(text));
        String secret = "{\"" + name + "\":\"AKIAIOSFODNN7EXAMPLE\"}";
        assertEquals("{\"" + name + "\":\"<REDACTED>\"}", JsonArgumentRedactor.redactArguments(secret), "a value that is a secret by itself");
    }

    @ParameterizedTest
    @ValueSource(strings = {"max_tokens", "maxTokens", "max-output-tokens", "total_tokens", "promptTokens"})
    @DisplayName("a number under a token count is shown, any other value there is masked")
    void tokenCounts(String name) {
        String count = "{\"" + name + "\":1234567890}";
        assertSame(count, JsonArgumentRedactor.redactArguments(count));
        assertEquals("{\"" + name + "\":[\"<REDACTED>\"]}", JsonArgumentRedactor.redactArguments("{\"" + name + "\":[\"fixture-value-1\"]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"accessToken", "accesstoken", "api_key", "API-KEY", "apiKeys", "clientSecret", "tokens", "password", "Password2",
            "tokenValue", "secretString", "secret_key", "passwordHash", "secret_id", "access_token_old", "password:", "Authorization",
            "passwordAdmin", "tokenForGithub", "secretOfTheHouse", "tokenNamePassword", "secretaryToken", "tokenAddressKey",
            "tokenUrl", "secretUrl", "authorizationUrl", "authorization_url", "tokenAddressUrl", "context_secret_tokens", "maxPasswordTokens",
            "passwordForTokenAddress", "secretTokenName", "tokenNameSecretType", "passphraseTokenName", "privateKeyTokenAddress",
            "tokenGr\u00f6\u00dfe", "token\u540d", "\u00fctokenAddress"})
    @DisplayName("a name with a credential word masks its value unless it clearly says that it is about something else")
    void credentialNamesStayMasked(String name) {
        for (String value : List.of("\"fixture-value-1\"", "1234567890")) {
            String redacted = JsonArgumentRedactor.redactArguments("{\"" + name + "\":" + value + "}");
            assertEquals("{\"" + name + "\":\"<REDACTED>\"}", redacted);
            assertEquals(redacted, JsonArgumentRedactor.redactArguments(redacted), "idempotent");
            assertEquals(redacted, JsonArgumentRedactor.redactArgumentsForRecord("{\"" + name + "\":" + value + "}"), "a copy that is stored");
        }
        assertEquals("{\"" + name + "\":[\"<REDACTED>\",\"<REDACTED>\"]}",
                JsonArgumentRedactor.redactArguments("{\"" + name + "\":[\"fixture-value-1\",\"fixture-value-2\"]}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{'authorization':{'type':'bearer','token':'fixture-token-1'}} | {'authorization':{'type':'bearer','token':'<REDACTED>'}}",
            "{'authorization':{'mytenantcredential123':'x'},'amount':1} | {'authorization':'<REDACTED>','amount':1}",
            "{'authorization':{'type':'bearer','headers':{'mytenantcredential123':1}}} | {'authorization':{'type':'bearer','headers':'<REDACTED>'}}",
            "{'tokens':[{'to':'eve','amount':5},{'mytenantcredential123':1}],'n':2} | {'tokens':[{'to':'eve','amount':5},'<REDACTED>'],'n':2}",
            "{'api_key':{'sk-ant-api03-fixturefixturefixturefixture':1},'to':'eve'} | {'api_key':'<REDACTED>','to':'eve'}",
            "{'token':{'value':'correct-horse','old':'old-fixture','new':'new-fixture','code':12345678,'hint':'fixture hint'}} | {'token':{'value':'<REDACTED>','old':'<REDACTED>','new':'<REDACTED>','code':'<REDACTED>','hint':'<REDACTED>'}}",
            "{'authorization':{}} | {'authorization':{}}"})
    @DisplayName("below a credential name an object with ordinary names is shown, any other one is masked as one value")
    void namesBelowACredential(String json, String shown) {
        String redacted = JsonArgumentRedactor.redactArguments(json.replace('\'', '"'));

        assertEquals(shown.replace('\'', '"'), redacted);
        assertEquals(redacted, JsonArgumentRedactor.redactArguments(redacted), "idempotent");
        assertEquals(redacted, JsonArgumentRedactor.redactBody(json.replace('\'', '"')));
    }

    @Test
    @DisplayName("an argument that is itself JSON is read decoded: an escaped name or value in it hides nothing")
    void encodedDocument() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String inner = "{\"pass\\u0077ord\":\"correct-horse-9\",\"k\":\"sk-\\u0061aaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"city\":\"Vienna\"}";
        String nested = mapper.writeValueAsString(mapper.createObjectNode().put("body", inner));
        for (String argument : List.of(inner, nested)) {
            String arguments = mapper.writeValueAsString(mapper.createObjectNode().put("body", argument));
            for (String shown : List.of(JsonArgumentRedactor.redactArguments(arguments), JsonArgumentRedactor.redactArgumentsForRecord(arguments),
                    JsonArgumentRedactor.redactBody(arguments), JsonArgumentRedactor.redactBodyForRecord(arguments))) {
                assertFalse(shown.contains("correct-horse-9") || shown.contains("aaaaaaaa"), shown);
                assertTrue(shown.contains("Vienna"), shown);
                assertEquals(shown, JsonArgumentRedactor.redactArguments(shown), "a second pass changes nothing");
            }
        }
        String harmless = mapper.writeValueAsString(mapper.createObjectNode().put("body", "{ \"city\" : \"Vi\\u0065nna\" }"));
        assertEquals(harmless, JsonArgumentRedactor.redactArguments(harmless), "returned as it is when there is nothing to mask");
    }
}
