/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.net.URLEncoder;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Direct tests for the one definition of "redacted request".
 * <p>
 * The class had no dedicated test: header coverage came incidentally through
 * {@code ApiCallExecutor}'s execute-path tests, and the resolve path — the one
 * that feeds the approver's preview and the fingerprint — had none at all. Its
 * own javadoc says the two consumers drifting apart IS the credential leak, so
 * the properties below are asserted on the redactor itself rather than through
 * whichever caller happened to exercise it.
 */
class RequestRedactorTest {

    // Zero-entropy but shape-correct: SecretRedactionFilter matches on shape, and
    // a realistic-looking literal additionally trips the repo's gitleaks scan on a
    // value that never authenticated against anything. Do not "improve" these.
    private static final String KEY = "sk-aaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String BEARER = "Bearer aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    private RequestRedactor redactor;

    @BeforeEach
    void setUp() {
        var callerIdentityResolver = mock(CallerIdentityResolver.class);
        // Pass the value through untouched unless a test says otherwise — this
        // resolver only ever redacts the CURRENT caller's live token.
        when(callerIdentityResolver.redactCallerToken(anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        redactor = new RequestRedactor(callerIdentityResolver);
    }

    @Nested
    @DisplayName("header values are judged by shape, not only by name")
    class HeaderShape {

        @Test
        void aConventionallyNamedHeaderIsRedacted() {
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("Authorization", BEARER));
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("X-Api-Key", KEY));
        }

        /**
         * The runtime path lacked the "ends in key" rule config reads and exports
         * apply, so a literal shapeless key under these names was stored in memory in
         * full.
         */
        @Test
        void aHeaderWhoseNameEndsInKeyIsRedacted() {
            String shapeless = "fixturefixturefixturefixture";
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("Ocp-Apim-Subscription-Key", shapeless));
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("X-Functions-Key", shapeless));
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("DD-APPLICATION-KEY", shapeless));
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("Cookie", "session=abc"));
            assertEquals("order-42", redactor.redactHeaderValue("Idempotency-Key", "order-42"), "not a credential, stays visible");
        }

        @Test
        void aSecretUnderAnUnconventionalHeaderNameIsStillRedacted() {
            // The gap this closes. "x-client-auth" contains none of the sensitive
            // name fragments, the value is not a vault reference, and it is not the
            // current caller's token — so before the value-shape scan was wired in,
            // it reached the approver and the conversation document verbatim, while
            // the identical string in the body or a query parameter was caught.
            String redacted = redactor.redactHeaderValue("X-Client-Auth", BEARER);
            assertFalse(redacted.contains("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"), redacted);
        }

        @Test
        void anApiKeyShapeUnderAnyHeaderNameIsRedacted() {
            String redacted = redactor.redactHeaderValue("X-Custom", KEY);
            assertFalse(redacted.contains(KEY), redacted);
        }

        @Test
        void aHeaderNamedPasswordIsRedactedByNameAlone() {
            // "hunter2" alone matches no value shape — SecretRedactionFilter's
            // generic rule needs the credential name INSIDE the value (e.g.
            // "password=hunter2"), not sitting in a separate header name. Only
            // isSensitiveHeaderName can catch this, and until now it didn't
            // recognize "password" despite this class's own javadoc listing it
            // as a recognized credential name (see the generic-rule reference
            // above redactUri).
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("X-Password", "hunter2"));
        }

        @Test
        void anOrdinaryHeaderIsLeftIntact() {
            // Over-redaction is its own failure: an approver who cannot read the
            // request cannot meaningfully approve it.
            assertEquals("application/json", redactor.redactHeaderValue("Content-Type", "application/json"));
        }

        @Test
        void anUnresolvedVaultReferenceIsRedacted() {
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("X-Custom", "${vault:billing-key}"));
        }

        @Test
        void aNullOrNonStringValueDoesNotThrow() {
            assertNull(redactor.redactHeaderValue("X-Custom", null));
            assertEquals("42", redactor.redactHeaderValue("X-Custom", 42));
        }

        @Test
        @DisplayName("Authentication is a credential header by NAME, not merely a secret-shaped value")
        void anAuthenticationHeaderIsRedactedByNameAlone() {
            // The exact-name lists the two detectors were reconciled against had no
            // entry for "Authentication". Asserting on the exact marker is what
            // separates the name rule from the value-shape fallback: the fallback
            // leaves the scheme in place and yields "Bearer <REDACTED>", so a mere
            // "does not contain the token" assertion would pass without the fix.
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("Authentication", BEARER));
            // A value with no recognisable shape at all isolates the name rule
            // completely — nothing else in this class can catch "hunter2".
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("Authentication", "hunter2"));
        }

        @Test
        @DisplayName("a header whose name merely contains 'auth' stays readable")
        void benignAuthSubstringHeadersAreNotRedacted() {
            // contains("auth") was one of the two readings the detectors disagreed
            // over, and over-redaction is its own failure: an approver who cannot
            // read the request cannot meaningfully approve it.
            assertEquals("jane-the-author", redactor.redactHeaderValue("Author", "jane-the-author"));
            assertEquals("eu-west-1", redactor.redactHeaderValue("Authority", "eu-west-1"));
            assertEquals("jane", redactor.redactHeaderValue("X-Authored-By", "jane"));
            // In the same test, so the negatives above cannot pass by header
            // redaction having been switched off wholesale.
            assertEquals(RequestRedactor.REDACTED, redactor.redactHeaderValue("Authentication", "hunter2"));
        }
    }

    @Nested
    @DisplayName("redactRequestMap covers every channel a credential can ride")
    class RequestMap {

        @Test
        void uriHeadersQueryAndBodyAreAllRedacted() {
            // The class invariant: one definition, and no channel left out. Each of
            // these four has been the leak at some point.
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://x/y?api_key=" + KEY);
            map.put(IRequest.KEY_HEADERS, Map.of("X-Client-Auth", BEARER));
            map.put(IRequest.KEY_QUERY_PARAMS, Map.of("api_key", List.of(KEY)));
            map.put(IRequest.KEY_BODY, "{\"apiKey\":\"" + KEY + "\"}");

            redactor.redactRequestMap(map);

            assertFalse(map.get(IRequest.KEY_URI).toString().contains(KEY), "uri: " + map.get(IRequest.KEY_URI));
            assertFalse(map.get(IRequest.KEY_HEADERS).toString().contains("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
                    "headers: " + map.get(IRequest.KEY_HEADERS));
            assertFalse(map.get(IRequest.KEY_QUERY_PARAMS).toString().contains(KEY),
                    "query: " + map.get(IRequest.KEY_QUERY_PARAMS));
            assertFalse(map.get(IRequest.KEY_BODY).toString().contains(KEY), "body: " + map.get(IRequest.KEY_BODY));
        }

        @Test
        void aHostThatLooksLikeASecretNameKeepsItsUriIntact() {
            // SecretRedactionFilter's generic rule matches name[=:]<8+ chars> and
            // its trailing class does not exclude '/', so scanning a whole URI
            // consumed everything after a host ending in one of those words plus a
            // port. The approver was then shown "https://vault-secret=<REDACTED>"
            // — no host, no path, not a URI. Losing the target of a write is worse
            // than the leak the scan defends against.
            for (String host : List.of("vault-secret", "token", "authorization", "my-password")) {
                String uri = "https://" + host + ":8200/v1/agentstore/agents/a1";
                var map = new HashMap<String, Object>();
                map.put(IRequest.KEY_URI, uri);
                redactor.redactRequestMap(map);
                assertEquals(uri, map.get(IRequest.KEY_URI), "host '" + host + "' must stay legible");
            }
        }

        @Test
        void theRecordedBodyMasksEveryNameWithACredentialWord() {
            String body = "{\"tokenAddress\":\"0xfixture-address-1\"}";
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_BODY, body);
            redactor.redactRequestMap(map);
            assertEquals("{\"tokenAddress\":\"<REDACTED>\"}", map.get(IRequest.KEY_BODY));
            // The preview an approver decides on shows it.
            assertEquals(body, ResolvedRequest.of("POST", "https://x/y", Map.of(), Map.of(), body, true).body());
        }

        @Test
        void aSecretInThePathIsStillRedactedDespiteTheAuthorityCarveOut() {
            // The carve-out must not become a bypass: the path is where a
            // templated credential actually lands, and it is still scanned.
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://token:8200/v1/keys/" + KEY + "/rotate");
            redactor.redactRequestMap(map);
            String redacted = map.get(IRequest.KEY_URI).toString();
            assertFalse(redacted.contains(KEY), redacted);
            assertTrue(redacted.startsWith("https://token:8200/"), redacted);
        }

        @Test
        void aQueryParamNamedPasswordIsRedactedByNameAlone() {
            // redactQueryParamValue shares isSensitiveHeaderName with header
            // redaction — this is the same name-check gap, on the other channel
            // it feeds.
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://x/y?password=hunter2");
            redactor.redactRequestMap(map);
            assertFalse(map.get(IRequest.KEY_URI).toString().contains("hunter2"), map.get(IRequest.KEY_URI).toString());
        }

        @Test
        void aPercentEncodedCredentialInTheUriIsStillRedacted() {
            // The scan must see what the value IS. HttpClientWrapper decodes into
            // queryParamsMap but toMap() hands back the raw uri, so the same
            // credential arrives here encoded — and encoding defeats the shape
            // rules: "Bearer aaa…" becomes "Bearer%20aaa…", which no longer
            // matches Bearer\s+. That produced a value redacted in queryParams and
            // plaintext one field away in uri.
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://x/y?auth=" + URLEncoder.encode(BEARER, StandardCharsets.UTF_8));
            redactor.redactRequestMap(map);
            String redacted = map.get(IRequest.KEY_URI).toString();
            assertFalse(redacted.contains("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"), redacted);
        }

        @Test
        void anEncodedVaultReferenceIsStillRedacted() {
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://x/y?k=" + URLEncoder.encode("${vault:billing}", StandardCharsets.UTF_8));
            redactor.redactRequestMap(map);
            assertFalse(map.get(IRequest.KEY_URI).toString().contains("billing"), map.get(IRequest.KEY_URI).toString());
        }

        @Test
        void anOrdinaryEncodedValueKeepsItsONTHEWIREForm() {
            // Only a value the scan actually hit is replaced. Everything else is
            // emitted as-is, so the preview keeps showing what is genuinely sent
            // rather than a decoded approximation of it.
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://x/y?q=hello%20world&n=1");
            redactor.redactRequestMap(map);
            assertEquals("https://x/y?q=hello%20world&n=1", map.get(IRequest.KEY_URI));
        }

        @Test
        void aNullMapDoesNotThrow() {
            assertDoesNotThrow(() -> redactor.redactRequestMap(null));
        }

        @Test
        void absentEntriesAreSimplyNotTouched() {
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://x/y");
            redactor.redactRequestMap(map);
            assertEquals("https://x/y", map.get(IRequest.KEY_URI));
            assertFalse(map.containsKey(IRequest.KEY_BODY));
        }
    }

    @Nested
    @DisplayName("a request log line is redacted before it is formatted")
    class SafeRequestLog {

        /**
         * A request whose {@code toString()} normalises and truncates its body the way
         * {@code HttpClientWrapper.RequestWrapper} does — the transformation that makes
         * redact-after-format unsound.
         */
        private IRequest requestWith(String body) {
            var request = mock(IRequest.class);
            var map = new HashMap<String, Object>();
            map.put(IRequest.KEY_URI, "https://api.example.com/v1/items");
            map.put(IRequest.KEY_METHOD, "POST");
            map.put(IRequest.KEY_BODY, body);
            map.put(IRequest.KEY_QUERY_PARAMS, Map.of());
            when(request.toMap()).thenReturn(map);
            String formatted = body.replaceAll("\\r?\\n", " ");
            when(request.toString())
                    .thenReturn(
                            "RequestWrapper{requestBody=\"" + (formatted.length() > 150 ? formatted.substring(0, 150) + "..." : formatted) + "\"}");
            return request;
        }

        @Test
        @DisplayName("a secret containing a newline is still removed")
        void multiLineSecret() {
            // toString() folds the newline to a space, so the plaintext no longer matches
            // itself and an exact-value replacement on the FORMATTED string misses it.
            String secret = "-----BEGIN KEY-----\naaaaaaaaaaaaaaaa\n-----END KEY-----";
            String line = RequestRedactor.safeRequestLog(requestWith("{\"pem\":\"" + secret + "\"}"), Set.of(secret));
            assertFalse(line.contains("aaaaaaaaaaaaaaaa"), line);
            assertTrue(line.contains(RequestRedactor.REDACTED), line);
        }

        @Test
        @DisplayName("a secret straddling the truncation boundary is still removed")
        void secretAcrossTheTruncationBoundary() {
            String secret = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            // Places the secret so that the 150-character cut falls inside it.
            String line = RequestRedactor.safeRequestLog(requestWith("x".repeat(140) + secret + "y".repeat(40)), Set.of(secret));
            assertFalse(line.contains("aaaaaaaaaa"), line);
        }

        @Test
        @DisplayName("the line is still one line and still bounded")
        void stillBoundedAndSingleLine() {
            String line = RequestRedactor.safeRequestLog(requestWith("{\"a\":\"" + "z".repeat(500) + "\"}\nsecond line"), Set.of());
            assertFalse(line.contains("\n"), line);
            assertTrue(line.contains("..."), line);
            assertTrue(line.contains("https://api.example.com/v1/items"), line);
        }

        @Test
        @DisplayName("a request with no raw view falls back to redacting its formatted form")
        void noRawView() {
            var request = mock(IRequest.class);
            when(request.toMap()).thenReturn(null);
            when(request.toString()).thenReturn("RequestWrapper{requestBody=\"" + KEY + "\"}");
            String line = RequestRedactor.safeRequestLog(request, Set.of(KEY));
            assertFalse(line.contains(KEY), line);
        }

        @Test
        void aNullRequestDoesNotThrow() {
            assertEquals("null", RequestRedactor.safeRequestLog(null, Set.of(KEY)));
        }
    }

    @Nested
    @DisplayName("safeResponseLog (S2)")
    class SafeResponseLog {

        @Test
        @DisplayName("a response echoing a substituted secret is logged without it, credential headers masked")
        void echoedSecretIsRedacted() {
            String secret = "opaque-secret-value-1234";
            IResponse response = mock(IResponse.class);
            when(response.getHttpCode()).thenReturn(401);
            when(response.getHttpCodeMessage()).thenReturn("Unauthorized " + secret);
            when(response.getContentAsString()).thenReturn("{\"error\":\"invalid key " + secret + "\"}");
            var headers = new HashMap<String, String>();
            headers.put("Set-Cookie", "session=abc");
            headers.put("X-Echo", secret);
            when(response.getHttpHeader()).thenReturn(headers);

            String logged = RequestRedactor.safeResponseLog(response, Set.of(secret));

            assertFalse(logged.contains(secret), logged);
            assertFalse(logged.contains("session=abc"), logged);
            assertTrue(logged.contains("httpCode=401"), logged);
            assertTrue(logged.contains("invalid key"), logged);
        }

        @Test
        @DisplayName("a base64 echo of a substituted secret is redacted from message, body and headers")
        void encodedEchoIsRedacted() {
            String secret = "deadbeefcafe1234";
            String encoded = Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8));
            IResponse response = mock(IResponse.class);
            when(response.getHttpCode()).thenReturn(401);
            when(response.getHttpCodeMessage()).thenReturn("rejected " + encoded);
            when(response.getContentAsString()).thenReturn("echo " + encoded);
            var headers = new HashMap<String, String>();
            headers.put("X-Echo", encoded);
            when(response.getHttpHeader()).thenReturn(headers);

            String logged = RequestRedactor.safeResponseLog(response, Set.of(secret));

            assertFalse(logged.contains(encoded), logged);
            assertFalse(logged.contains(secret), logged);
        }

        @Test
        @DisplayName("redaction happens before truncation, so a long body cannot leave half a secret")
        void redactsBeforeTruncating() {
            String secret = "s".repeat(60) + "-tail";
            IResponse response = mock(IResponse.class);
            when(response.getContentAsString()).thenReturn("x".repeat(120) + secret);

            String logged = RequestRedactor.safeResponseLog(response, Set.of(secret));

            assertFalse(logged.contains("ssssssssss"), logged);
        }
    }
}
