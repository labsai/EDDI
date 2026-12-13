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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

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

        assertThrows(IllegalArgumentException.class, () -> off.requireReferenceAllowed("http://127.0.0.1:8500/v1/kv/app", PUBLISHER, false));
        assertThrows(IllegalArgumentException.class, () -> off.requireReferenceAllowed("http://10.0.0.12/internal.json", PUBLISHER, false));
        // An inline spec has no location: every target counts as another origin.
        assertThrows(IllegalArgumentException.class, () -> off.requireReferenceAllowed("http://10.0.0.12/internal.json", null, false));
    }

    @Test
    @DisplayName("a public target, a same-origin internal document and an allow-listed host still resolve")
    void publicSameOriginAndAllowListedPass() {
        var off = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName));

        assertDoesNotThrow(() -> off.requireReferenceAllowed("https://93.184.215.14/defs.json", PUBLISHER, false));
        // A multi-file spec on an internal host the editor chose: same origin.
        assertDoesNotThrow(() -> off.requireReferenceAllowed("http://10.0.0.12/defs.json", "http://10.0.0.12/openapi.json", true));
        var allowListed = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName, Set.of("10.0.0.12")));
        assertDoesNotThrow(() -> allowListed.requireReferenceAllowed("http://10.0.0.12/internal.json", PUBLISHER, false));
    }

    @Test
    @DisplayName("an internal document's same-origin target keeps the exemption: a multi-file spec on an internal host resolves")
    void internalReferrerSameOriginTargetIsExempt() {
        OutboundTargetPolicy policy = mock(OutboundTargetPolicy.class);
        doThrow(new IllegalArgumentException("Access to private network addresses is not allowed")).when(policy)
                .validatePublisherChosenUrl(anyString());

        assertDoesNotThrow(
                () -> fetcher(policy).requireReferenceAllowed("http://specs.internal/defs.json", "http://specs.internal/openapi.json", true));
        // classified at fetch time and recorded: the referrer is never resolved again
        verifyNoInteractions(policy);
    }

    @Test
    @DisplayName("a public document's same-origin target is validated like any other: its name can resolve to a private address by now")
    void publicReferrerSameOriginTargetIsValidated() {
        OutboundTargetPolicy policy = mock(OutboundTargetPolicy.class);
        // The referring document passes the rule (public); its same-origin target no
        // longer does.
        doThrow(new IllegalArgumentException("Access to private network addresses is not allowed")).when(policy)
                .validatePublisherChosenUrl("https://publisher.example/defs.json");

        assertThrows(IllegalArgumentException.class,
                () -> fetcher(policy).requireReferenceAllowed("https://publisher.example/defs.json", PUBLISHER, false));
        verify(policy).validatePublisherChosenUrl("https://publisher.example/defs.json");
        // the recorded classification is used; the referrer's host is not resolved
        // again
        verify(policy, never()).validatePublisherChosenUrl(PUBLISHER);
    }

    @Test
    @DisplayName("another port on the same host is another origin")
    void otherPortIsAnotherOrigin() {
        var off = fetcher(new OutboundTargetPolicy(false, null, InetAddress::getAllByName));

        assertThrows(IllegalArgumentException.class,
                () -> off.requireReferenceAllowed("http://10.0.0.12:8500/defs.json", "http://10.0.0.12/openapi.json", true));
    }

    @Test
    @DisplayName("a referrer recorded as public gains no exemption when its host would now classify as internal")
    void publicReferrerStaysPublicWhenItsDnsAnswerTurnsPrivate() {
        OutboundTargetPolicy policy = mock(OutboundTargetPolicy.class);
        // every host now answers a private address
        doThrow(new IllegalArgumentException("Access to private network addresses is not allowed")).when(policy)
                .validatePublisherChosenUrl(anyString());

        assertThrows(IllegalArgumentException.class,
                () -> fetcher(policy).requireReferenceAllowed("https://publisher.example/internal.json", PUBLISHER, false));
    }
}
