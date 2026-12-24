/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import io.vertx.core.MultiMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("nosniff and the content security policy are sent once")
class SingleSecurityHeadersFilterTest {

    private static final String APP = "default-src 'self'; script-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'self'; "
            + "object-src 'none';";
    private static final String DOWNLOAD = "default-src 'none'; sandbox";
    private static final String MERGED = "default-src 'none'; sandbox; frame-ancestors 'none'; form-action 'self'; base-uri 'self'";

    private static MultiMap headers(String... policies) {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        headers.add("X-Content-Type-Options", "nosniff");
        headers.add("x-content-type-options", "nosniff");
        for (String policy : policies) {
            headers.add("Content-Security-Policy", policy);
        }
        return headers;
    }

    @Test
    @DisplayName("the endpoint's stricter policy stays, whichever was added first, and keeps what default-src does not cover")
    void strictPolicyStays() {
        for (MultiMap headers : List.of(headers(APP, DOWNLOAD), headers(DOWNLOAD, APP))) {
            SingleSecurityHeadersFilter.collapse(headers);

            assertEquals(List.of("nosniff"), headers.getAll("X-Content-Type-Options"));
            assertEquals(List.of(MERGED), headers.getAll("Content-Security-Policy"));
        }
    }

    @Test
    @DisplayName("a directive the strict policy sets itself is not taken from the other one")
    void ownDirectiveWins() {
        assertEquals("default-src 'none'; form-action 'none'; frame-ancestors 'none'; base-uri 'self'",
                SingleSecurityHeadersFilter.singlePolicy(List.of(APP, "default-src 'none'; form-action 'none'")));
    }

    @Test
    @DisplayName("two policies of which none forbids everything both stay: dropping one could loosen the page")
    void neverLoosened() {
        assertNull(SingleSecurityHeadersFilter.singlePolicy(List.of(APP, "script-src 'none'")));
        MultiMap headers = headers(APP, "script-src 'none'");

        SingleSecurityHeadersFilter.collapse(headers);

        assertEquals(List.of(APP, "script-src 'none'"), headers.getAll("Content-Security-Policy"));
    }

    @Test
    @DisplayName("a policy that forbids by default but allows a source, a frame or a sandbox right the other refuses: both stay")
    void looserOwnDirectiveKeepsBoth() {
        for (String endpoint : List.of("default-src 'none'; img-src https:", "default-src 'none'; frame-ancestors *",
                "default-src 'none'; form-action 'self' https://pay.example", "default-src 'none'; script-src-elem 'unsafe-inline'")) {
            for (List<String> order : List.of(List.of(APP, endpoint), List.of(endpoint, APP))) {
                MultiMap headers = headers(order.toArray(String[]::new));

                SingleSecurityHeadersFilter.collapse(headers);

                assertEquals(order, headers.getAll("Content-Security-Policy"), endpoint);
            }
        }
        assertNull(SingleSecurityHeadersFilter.singlePolicy(List.of("default-src 'none'; sandbox allow-scripts", "default-src 'self'; sandbox")));
        assertNull(SingleSecurityHeadersFilter
                .singlePolicy(List.of("default-src 'none'; script-src 'unsafe-inline'", "script-src 'unsafe-inline' 'nonce-abc'")));
        for (String keyword : List.of("'NONCE-abc'", "'SHA256-abc='", "'STRICT-DYNAMIC'")) {
            assertNull(SingleSecurityHeadersFilter.singlePolicy(
                    List.of("default-src 'none'; script-src 'unsafe-inline'", "script-src 'unsafe-inline' " + keyword)), keyword);
        }
        assertEquals("default-src 'none'; sandbox",
                SingleSecurityHeadersFilter.singlePolicy(List.of("default-src 'none'; sandbox", "default-src 'self'; sandbox allow-scripts")));
    }

    @Test
    @DisplayName("a source the endpoint allows and the other allows as well does not keep both")
    void ownSourceWithinTheOther() {
        assertEquals("default-src 'none'; style-src 'unsafe-inline'; sandbox; base-uri 'self'", SingleSecurityHeadersFilter.singlePolicy(
                List.of("default-src 'self'; style-src 'self' 'unsafe-inline'; base-uri 'self'",
                        "default-src 'none'; style-src 'unsafe-inline'; sandbox")));
    }

    @Test
    @DisplayName("no directive is lost: one without a value is taken over, one this class does not know keeps both")
    void noDirectiveIsLost() {
        assertEquals("default-src 'none'; upgrade-insecure-requests",
                SingleSecurityHeadersFilter.singlePolicy(List.of("default-src 'self'; upgrade-insecure-requests", "default-src 'none'")));
        assertNull(SingleSecurityHeadersFilter.singlePolicy(List.of("default-src 'self'; report-uri /csp", "default-src 'none'")));
        assertNull(SingleSecurityHeadersFilter.singlePolicy(List.of("default-src 'self'; future-src 'self'", "default-src 'none'")));
        assertNull(SingleSecurityHeadersFilter.singlePolicy(List.of("default-src 'self', img-src 'none'", "default-src 'none'; sandbox")));
    }

    @Test
    @DisplayName("a response with one of each is left as it is")
    void singleHeadersUntouched() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap().add("Content-Security-Policy", APP).add("X-Content-Type-Options", "nosniff");

        SingleSecurityHeadersFilter.collapse(headers);

        assertEquals(List.of(APP), headers.getAll("Content-Security-Policy"));
        assertEquals(List.of("nosniff"), headers.getAll("X-Content-Type-Options"));
        assertEquals(2, headers.size());
    }
}
