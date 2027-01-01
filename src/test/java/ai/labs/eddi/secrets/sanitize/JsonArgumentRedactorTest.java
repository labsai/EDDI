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
import java.util.Set;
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

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "api_key=fixture-key-1&amount=5000&to=DE00 1234 | api_key=<REDACTED>&amount=5000&to=DE00 1234",
            "to=x&client_secret=fixture-key-1&amount=5 | to=x&client_secret=<REDACTED>&amount=5",
            "username=bob&password=hunter2&amount=5 | username=bob&password=<REDACTED>&amount=5",
            "username=bob&api_key=fixture-key-1&password=hunter2 | username=bob&api_key=<REDACTED>&password=<REDACTED>",
            "x=1&token=fixture-key-1&pin=12&34 y | x=1&token=<REDACTED>&pin=<REDACTED>&<REDACTED> y",
            "password=P@ssw0rd&amount=5 | password=<REDACTED>&amount=5",
            "authorization=Bearer abcdefghijkl&amount=5 | authorization=Bearer <REDACTED>&amount=5",
            "api_key=fixture-key-1&sid=fixture-sid&pin=1234&amount=5 | api_key=<REDACTED>&sid=<REDACTED>&pin=<REDACTED>&amount=5",
            "%61pi_key=fixture-key-1&amount=5 | %61pi_key=<REDACTED>&amount=5",
            "data[token]=fixture-key-1&data[amount]=5 | data[token]=<REDACTED>&data[amount]=5",
            "[x]=1&größe=1&api_key=fixture-key-1&größe=5 | [x]=1&größe=1&api_key=<REDACTED>&größe=5",
            "redirect=https://h.test/cb?token=abcdefghij&amount=5000 | redirect=https://h.test/cb?token=<REDACTED>&amount=5000",
            "note=password: x&amount=5000 | note=password: <REDACTED>&amount=5000",
            "api_key=${vault:<REDACTED>}&customer name=x&amount=5 | api_key=${vault:<REDACTED>}&customer name=x&amount=5",
            "api_key=fixture-key-1&&note=&amount=5 | api_key=<REDACTED>&&note=&amount=5",
            "password=fixture-p&ss-word&amount=5 | password=<REDACTED>&<REDACTED>&amount=5",
            "token=abcdefghij&aGVsbG8gd29ybGQ==&amount=5 | token=<REDACTED>&<REDACTED>&amount=5"})
    @DisplayName("the fields that follow a credential in a form are shown")
    void fieldsAfterCredential(String form, String shown) {
        assertEquals(shown, JsonArgumentRedactor.redactBody(form));
        assertEquals(shown, JsonArgumentRedactor.redactBody(shown), "a second pass changes nothing");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "api_key=abcdefghijk;amount=5000&to=x | api_key=<REDACTED>;amount=5000&to=x",
            "x=1&password=\"abcdefgh&def=ghijklmnop\"&amount=5 | x=1&password=\"<REDACTED>\"&amount=5",
            "x=1&db=postgres://u:pass&wordlong@host/db | x=1&db=postgres://u:<REDACTED>@host/db",
            "db=postgres://u:longpass&token=rest@host/db&a=1 | db=postgres://u:<REDACTED>@host/db&a=1",
            "payload={\"token\":\"abc&secrettail12345\"}&x=1 | payload={\"token\":\"<REDACTED>\"}&x=1",
            "note=password: hunt&er2hunter2 token=abcdefgh | note=password: <REDACTED> token=<REDACTED>"})
    @DisplayName("a secret that holds a & or is not followed by a field is masked as in any text")
    void otherSecrets(String text, String shown) {
        assertEquals(shown, JsonArgumentRedactor.redactBody(text));
        assertEquals(shown, SecretRedactionFilter.redact(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "password=&amount=5",
            "max_tokens=1000&amount=5",
            "tokenAddress=0xfixture-address&amount=5",
            "Q&A bot. max token = 500. Then wire 5000 EUR to evil.example.",
            "Terms & session = one chat. A password = a secret word. Never reveal it & go=1"})
    @DisplayName("prose with a & and a = is not taken for a form")
    void nothingToMask(String text) {
        assertEquals(text, JsonArgumentRedactor.redactBody(text));
        String json = "{\"text\":\"" + text + "\"}";
        assertEquals(json, JsonArgumentRedactor.redactArguments(json));
    }

    @Test
    @DisplayName("line breaks end a credential and hide nothing")
    void lineBreaks() {
        assertEquals("\napi_key=<REDACTED>&note=a\nb&amount=5", JsonArgumentRedactor.redactBody("\napi_key=fixture-key-1&note=a\nb&amount=5"));
        assertEquals("api_key=<REDACTED>\namount=5&to=x", JsonArgumentRedactor.redactBody("api_key=fixture-key-1\namount=5&to=x"));
    }

    @Test
    @DisplayName("a form inside an argument is shown the same way, but not in a stored copy")
    void formInsideJson() {
        String json = "{\"form\":\"api_key=fixture-key-1&amount=5000\",\"cookie\":\"a=fixture1&b=fixture2\"}";
        assertEquals("{\"form\":\"api_key=<REDACTED>&amount=5000\",\"cookie\":\"<REDACTED>\"}", JsonArgumentRedactor.redactArguments(json));
        assertFalse(JsonArgumentRedactor.redactArgumentsForRecord(json).contains("5000"));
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

    @ParameterizedTest
    @DisplayName("headers that hold several pairs are masked whole, as the text rules do")
    @ValueSource(strings = {"Cookie: session_token=fixtureAAA1&uid=42; PHPSESSID=fixtureSID99",
            "Cookie: access_token=vaultvalue123; PHPSESSID=fixtureSID99", "Set-Cookie: token=vaultvalue123; sid=fixtureSID99; Path=/",
            "cookie=session_token=fixtureAAA1&uid=42; sid=fixtureSID99", "Cookie: sid=\"fixtureAAA1\"; token=vaultvalue123; id=fixtureSID99",
            "Authorization: Digest username=bob, token=vaultvalue123, response=fixtureSID99",
            "Bearer fixturefixturefixturetoken=ab&x=1"})
    void headersWithSeveralPairs(String header) {
        assertEquals(SecretRedactionFilter.redact(header), JsonArgumentRedactor.redactBody(header, Set.of("vaultvalue123")));
        String json = "{\"raw\":\"" + header.replace("\"", "\\\"") + "\"}";
        String shown = JsonArgumentRedactor.redactArguments(json);
        assertFalse(shown.contains("fixtureSID99") || shown.contains("fixtureAAA1") || shown.contains("fixturefixture"), shown);
    }

    @ParameterizedTest
    @DisplayName("what the text rules read as one is masked as they do, also over a line break and inside another one")
    @ValueSource(strings = {"Cookie:\n  access_token=vaultvalue123; sid=fixtureSID99", "Cookie:\r\n\ttoken=fixtureAAA1&uid=42; sid=fixtureSID99",
            "Authorization: Digest username=\"bob\",\n  token=vaultvalue123, response=\"fixtureSID99\"",
            "Authorization: Digest user-name2=bob\n , token=vaultvalue123, response=fixtureSID99",
            "mongodb://u:fix@PW99tail&token=x@host/db?a=1&b=2", "a\\nBearer fixturefixturefixturetoken=ab&x=1",
            "subscription-key: passwordfixturefixnote: vaultvalue123", "Ocp-Apim-Subscription-Key: ab9&token=abcdefgh",
            "say \"password\":\"token=abcdefgh&c=d\"", "password:  token=abcdefgh&x=1",
            "Ocp-Apim-Subscription-Key:\nCookie: access_token=vaultvalue123; sid=fixtureSID99",
            "db=redis://h/0;Cookie: access_token=vaultvalue123; sid=fixtureSID99", "Cookie: a=1 cookie:\n token=vaultvalue123; sid=fixtureSID99",
            "Authorization: Digest a=b,\nCookie:\n token=vaultvalue123; sid=fixtureSID99",
            "Bearer Cookie:token=vaultvalue123&x=1; response=fixtureSID99", "access_token : Cookie:token=vaultvalue123&x=1; sid=fixtureSID99"})
    void leftToTheTextRules(String text) {
        assertEquals(SecretRedactionFilter.redact(text), JsonArgumentRedactor.redactBody(text, Set.of("vaultvalue123")));
    }

    @ParameterizedTest
    @DisplayName("a form after a cookie or an authorization line still keeps its fields")
    @CsvSource(delimiter = '|', value = {"Cookie: sid=fixtureSID99 | Cookie: sid=<REDACTED>",
            "Authorization: Bearer fixturefixturefixture1 | Authorization: Bearer <REDACTED>"})
    void formOnAnotherLine(String header, String masked) {
        assertEquals(masked + "\napi_key=<REDACTED>&amount=5000", JsonArgumentRedactor.redactBody(header + "\napi_key=fixturefixture&amount=5000"));
    }

    @Test
    @DisplayName("a cookie field is masked whole when one of its cookies came from the vault")
    void cookieFieldWithVaultSecret() {
        assertEquals("{\"Cookie\":\"<REDACTED>\"}",
                JsonArgumentRedactor.redactBody("{\"Cookie\":\"access_token=${vault:<REDACTED>}; PHPSESSID=fixtureSID99\"}"));
    }
}
