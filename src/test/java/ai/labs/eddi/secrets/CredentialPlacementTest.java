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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which place in a request makes a vault reference its credential. */
class CredentialPlacementTest {

    private static final String REF = "${vault:setup.a.apiKey}";

    @ParameterizedTest
    @ValueSource(strings = {"%s", "Bearer %s", " Bearer  %s ", "ApiKey %s", "DeepL-Auth-Key %s", "Zoho-oauthtoken %s", "Basic %s", "Bot %s"})
    @DisplayName("a header: the reference alone or after one scheme word")
    void credentialHeaderShapes(String value) {
        assertEquals(List.of(), CredentialPlacement.inHeader("Authorization", value.replace("%s", REF)));
        assertEquals(List.of(), CredentialPlacement.inHeader("X-Anything", value.replace("%s", REF)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"%s x", "a b %s", "x%s", "Bearer %s,", "user:%s", "%s%s", "Token token=%s",
            "AVeryLongWordThatIsNoSchemeButATextWithoutSpaces %s"})
    @DisplayName("a header: anything else around the reference is data")
    void dataHeaderShapes(String value) {
        var uses = CredentialPlacement.inHeader("Authorization", value.replace("%s", REF));
        assertTrue(!uses.isEmpty() && uses.stream().allMatch(use -> use.field().equals("header 'Authorization'")), value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"User-Agent", "referer", "HTTP-Referer", "Origin", "Accept", "Accept-Language", "Content-Type", "X-Title", "title",
            "Subject", "From", "To", "x-amz-meta-note", "X-Goog-Meta-A", "X-Request-Id", "Idempotency-Key"})
    @DisplayName("a header that carries content is data whatever its value")
    void contentHeaders(String name) {
        assertEquals(1, CredentialPlacement.inHeader(name, REF).size());
        assertEquals(List.of(), CredentialPlacement.inHeader(name, "no reference"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Api-Key", "api-key", "Ocp-Apim-Subscription-Key", "X-Amp-Id", "X-Auth-Email", "Private-Token", "token"})
    @DisplayName("any other header name may carry a credential")
    void otherHeaders(String name) {
        assertEquals(List.of(), CredentialPlacement.inHeader(name, REF));
    }

    @ParameterizedTest
    @CsvSource({"session=%s,true", "a=b; session=%s; t=%s,true", "session=x%s,false", "%s,false", "a b=%s,false"})
    @DisplayName("a cookie: each reference is the whole value of a pair")
    void cookies(String value, boolean credential) {
        assertEquals(credential, CredentialPlacement.inHeader("Cookie", value.replace("%s", REF)).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"key", "api_key", "apikey", "access_token", "token", "sig", "subscription-key", "APPID"})
    @DisplayName("a query parameter: a credential name and the reference alone")
    void credentialQuery(String name) {
        assertEquals(List.of(), CredentialPlacement.inQueryParam(name, REF));
        assertEquals(1, CredentialPlacement.inQueryParam(name, "AAAA" + REF).size());
        assertEquals(List.of(), CredentialPlacement.inUrl("https://h/v1?a=b&" + name + "=" + REF));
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
}
