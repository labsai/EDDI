/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which place in a request makes a vault reference its credential. */
class CredentialPlacementTest {

    private static final String REF = "${vault:setup.a.apiKey}";

    private static boolean sent(String header, String value, boolean authorsText) {
        return CredentialPlacement.inHeader(header, value.replace("%s", REF), authorsText).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"%s", "Bearer %s", " Bearer  %s ", "ApiKey %s", "DeepL-Auth-Key %s", "Zoho-oauthtoken %s", "Basic %s", "Bot %s"})
    @DisplayName("a credential header: the reference alone or after one scheme word")
    void credentialHeaderShapes(String value) {
        assertTrue(sent("Authorization", value, false));
        assertTrue(sent("X-Api-Key", value, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Token token=%s", "PVEAPIToken=user@pam!id=%s", "PVEAPIToken=user@pam!%s", "key=\"%s\", secret=\"%s\"", "user:%s",
            "\"%s\"", "a=%s; b=%s", "%s %s"})
    @DisplayName("the two authorization headers hold a scheme with parameters, if the configuration wrote it itself")
    void authorizationParameters(String value) {
        assertTrue(sent("Authorization", value, true));
        assertTrue(sent("proxy-authorization", value, true));
        assertTrue(!sent("Authorization", value, false), "text from a template");
        assertTrue(!sent("X-Auth-Token", value, true), "any other header");
    }

    @ParameterizedTest
    @ValueSource(strings = {"%sx", "x%s", "a/%s", "Bearer %s.", "%s%s", "id=${caller:userId} token=%s", "id=${context:pad} token=%s"})
    @DisplayName("and no more than that: whole parameter values, and no other reference beside them")
    void authorizationLimits(String value) {
        assertTrue(!sent("Authorization", value, true), value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Token a=1\r\nX-Title: %s", "Token a=1\n %s", "Token a=1\r\n %s", "Token a=1\r %s", "%s\n", "\r\n%s", "Bearer %s\u007F",
            "Bearer\u0000 %s"})
    @DisplayName("a line break or another control character makes any header value data")
    void controlCharacters(String value) {
        assertTrue(!sent("Authorization", value, true));
        assertTrue(!sent("X-Api-Key", value, true));
        assertTrue(!sent("Cookie", "a=1\r\n; session=%s", true));
        assertTrue(sent("Authorization", "Bearer\t%s", true), "a tab is a blank");
    }

    @Test
    @DisplayName("at most 64 characters stand around the references of an authorization header")
    void authorizationTextIsShort() {
        assertTrue(sent("Authorization", "a".repeat(63) + "=%s", true));
        assertTrue(!sent("Authorization", "a".repeat(64) + "=%s", true));
        assertTrue(!sent("Authorization", "a".repeat(40) + "=%s," + "b".repeat(40) + "=%s", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Authorization", "Proxy-Authorization", "X-Api-Key", "api-key", "apikey", "X-Auth-Token", "X-Access-Token",
            "X-Shopify-Access-Token", "Private-Token", "X-Gitlab-Token", "DD-API-KEY", "DD-APPLICATION-KEY", "X-Amz-Security-Token", "X-Vault-Token",
            "Ocp-Apim-Subscription-Key", "X-Functions-Key", "X-Goog-Api-Key", "xi-api-key", "X-Subscription-Token", "X-Auth-Key", "X-Auth-Email",
            "X-Metabase-Session", "CF-Access-Client-Secret", "CF-Access-Client-Id", "OK-ACCESS-PASSPHRASE", "X-JWT", "X-JWT-Assertion",
            "X-Hub-Signature", "X-Parse-REST-API-Key"})
    @DisplayName("credential header names")
    void credentialHeaders(String name) {
        assertTrue(sent(name, "%s", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"User-Agent", "HTTP-Referer", "Origin", "Accept", "Content-Type", "X-Title", "X-OpenRouter-Title", "X_Title", "Title",
            "ti", "t", "Subject", "X-Request-Id", "X-Client-Request-Id", "X-Amp-Id", "X-Custom", "x-amz-meta-note", "x-amz-meta-token",
            "X-Goog-Meta-Api-Key", "Upstash-Forward-Token", "Upstash-Forward-Authorization", "X-Forwarded-Authorization",
            "Helicone-Property-Token", "Idempotency-Key", "X-Idempotency-Key", "Helicone-Session-Name", "X-Session-Id", "Cache-Key"})
    @DisplayName("any other header name is data whatever its value")
    void otherHeaders(String name) {
        assertEquals("header '" + name + "'", CredentialPlacement.inHeader(name, REF, true).getFirst().field());
        assertEquals(List.of(), CredentialPlacement.inHeader(name, "no reference", true));
    }

    @ParameterizedTest
    @CsvSource({"session=%s,true", "a=b; session=%s; t=%s,true", "session=x%s,false", "%s,false", "a b=%s,false"})
    @DisplayName("a cookie: each reference is the whole value of a pair")
    void cookies(String value, boolean credential) {
        assertEquals(credential, sent("Cookie", value, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"key", "api_key", "apikey", "access_token", "token", "sig", "subscription-key", "APPID"})
    @DisplayName("a query parameter: a credential name and the reference alone")
    void credentialQuery(String name) {
        assertEquals(List.of(), CredentialPlacement.inQueryParam(name, REF));
        assertEquals(1, CredentialPlacement.inQueryParam(name, "AAAA" + REF).size());
        assertEquals(List.of(), CredentialPlacement.inUrl("https://h/v1?a=b&" + name + "=" + REF));
    }

    @ParameterizedTest
    @ValueSource(strings = {"metadata[token]", "fields[api_key]", "custom.password", "q", "text"})
    @DisplayName("a name the author makes up inside a container is no credential name, in a URL also when escaped")
    void containerNames(String name) {
        assertEquals(1, CredentialPlacement.inQueryParam(name, REF).size());
        assertEquals(1, CredentialPlacement.inUrl("https://h/a?" + name.replace("[", "%5B") + "=" + REF).size());
    }

    @Test
    @DisplayName("a URL: host and path are data, and so is a parameter that is no credential, also when its name is escaped")
    void url() {
        for (String path : List.of("https://h/bot" + REF + "/send", "https://h/" + REF + "?a=b", "https://" + REF + ".h/")) {
            assertEquals(CredentialPlacement.PATH_FIELD, CredentialPlacement.inUrl(path).getFirst().field());
        }
        assertEquals("query parameter 'text'", CredentialPlacement.inUrl("https://h/a?%74ext=" + REF).getFirst().field());
        assertEquals(List.of(), CredentialPlacement.inUrl("https://h/a?api%5Fkey=" + REF));
        assertEquals(1, CredentialPlacement.inUrl("https://h/a?" + REF).size());
        assertEquals(1, CredentialPlacement.inUrl("https://h/a?x=1?key=" + REF).size());
    }

    @Test
    @DisplayName("a model's custom headers and query parameters are judged entry by entry")
    void modelParameters() {
        assertEquals(List.of(), CredentialPlacement.inModelParameters(Map.of("apiKey", REF,
                "customHeaders", "{\"X-Api-Key\":\"" + REF + "\",\"X-Title\":\"mine\"}", "customQueryParams", "{\"api-key\":\"" + REF + "\"}")));
        assertEquals(List.of(), CredentialPlacement.inModelParameters(Map.of("customHeaders", REF)), "the secret is the whole object");

        for (var refused : Map.of(
                "header 'X-Title'", Map.of("customHeaders", "{\"X-Title\":\"" + REF + "\"}"),
                "query parameter 'q'", Map.of("customQueryParams", "{\"q\":\"" + REF + "\"}"),
                "a name in parameter 'customHeaders'", Map.of("customHeaders", "{\"" + REF + "\":\"x\"}"),
                "parameter 'customHeaders'", Map.of("customHeaders", "{\"X-Api-Key\":" + REF + "}"),
                "header 'X-Api-Key'", Map.of("customHeaders", "{\"X-Api-Key\":{\"a\":\"" + REF + "\"}}")).entrySet()) {
            assertEquals(refused.getKey(), CredentialPlacement.inModelParameters(refused.getValue()).getFirst().field());
        }
    }
}
