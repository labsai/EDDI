/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A {@code $ref} is written by the document's publisher, not by the editor: a
 * target on another origin than the document naming it must be public,
 * allow-listed or this deployment whatever the SSRF switch says — the rule
 * swagger-parser's own resolver applied before EDDI fetched references itself.
 * No server is started: the rule decides before anything is fetched.
 */
@DisplayName("OpenApiSpecFetcher — publisher-chosen $ref targets")
class OpenApiSpecFetcherReferenceTest {

    private static final String PUBLISHER = "https://publisher.example/openapi.json";

    private static OpenApiSpecFetcher fetcher(OutboundTargetPolicy policy) {
        return new OpenApiSpecFetcher(TestOutbound.standalone(), policy);
    }

    @Test
    @DisplayName("protection off: a loopback or private target named by another origin is refused")
    void crossOriginPrivateTargetIsRefused() {
        var off = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName));

        assertThrows(IllegalArgumentException.class, () -> off.requireReferenceAllowed("http://127.0.0.1:8500/v1/kv/app", PUBLISHER));
        assertThrows(IllegalArgumentException.class, () -> off.requireReferenceAllowed("http://10.0.0.12/internal.json", PUBLISHER));
        // An inline spec has no location: every target counts as another origin.
        assertThrows(IllegalArgumentException.class, () -> off.requireReferenceAllowed("http://10.0.0.12/internal.json", null));
    }

    @Test
    @DisplayName("a public target, a same-origin internal document and an allow-listed host still resolve")
    void publicSameOriginAndAllowListedPass() {
        var off = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName));

        assertDoesNotThrow(() -> off.requireReferenceAllowed("https://93.184.215.14/defs.json", PUBLISHER));
        // A multi-file spec on an internal host the editor chose: same origin.
        assertDoesNotThrow(() -> off.requireReferenceAllowed("http://10.0.0.12/defs.json", "http://10.0.0.12/openapi.json"));
        var allowListed = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName, Set.of("10.0.0.12")));
        assertDoesNotThrow(() -> allowListed.requireReferenceAllowed("http://10.0.0.12/internal.json", PUBLISHER));
    }

    @Test
    @DisplayName("another port on the same host is another origin")
    void otherPortIsAnotherOrigin() {
        var off = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName));

        assertThrows(IllegalArgumentException.class,
                () -> off.requireReferenceAllowed("http://10.0.0.12:8500/defs.json", "http://10.0.0.12/openapi.json"));
    }
}
