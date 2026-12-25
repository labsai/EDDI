/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier.Outcome.REFUSED;
import static ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier.Outcome.UNAVAILABLE;
import static ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier.Outcome.VERIFIED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * inbound-channels-2: a Slack integration's declared workspace is honoured only
 * when Slack says its bot token belongs to that workspace.
 */
@DisplayName("SlackWorkspaceVerifier")
class SlackWorkspaceVerifierTest {

    private SlackWebApiClient slack;
    private Instant now;
    private SlackWorkspaceVerifier verifier;

    @BeforeEach
    void setUp() {
        slack = mock(SlackWebApiClient.class);
        now = Instant.parse("2026-12-01T10:00:00Z");
        verifier = new SlackWorkspaceVerifier(slack, new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        });
    }

    @Test
    @DisplayName("the token's workspace is the declared one: verified, and asked once per hour")
    void matchIsVerifiedAndCached() {
        when(slack.workspaceOf("Bearer xoxb-fixture")).thenReturn(Optional.of("TOWN01"));

        assertEquals(VERIFIED, verifier.verify("xoxb-fixture", "TOWN01"));
        assertEquals(VERIFIED, verifier.verify("xoxb-fixture", "TOWN01"));
        verify(slack, times(1)).workspaceOf(any());

        now = now.plus(Duration.ofMinutes(61));
        assertEquals(VERIFIED, verifier.verify("xoxb-fixture", "TOWN01"));
        verify(slack, times(2)).workspaceOf(any());
    }

    @Test
    @DisplayName("a token of another workspace cannot vouch for the declared one")
    void otherWorkspaceIsRefused() {
        when(slack.workspaceOf("Bearer xoxb-fixture")).thenReturn(Optional.of("TOWN01"));

        assertEquals(REFUSED, verifier.verify("xoxb-fixture", "TVICTIM01"));
    }

    @Test
    @DisplayName("a token Slack refuses (invalid_auth) is refused")
    void refusedTokenIsRefused() {
        when(slack.workspaceOf("Bearer xoxb-fixture")).thenReturn(Optional.empty());

        assertEquals(REFUSED, verifier.verify("xoxb-fixture", "TVICTIM01"));
    }

    @Test
    @DisplayName("Slack unreachable: unavailable, and not cached")
    void outageIsUnavailableAndNotCached() {
        when(slack.workspaceOf("Bearer xoxb-fixture")).thenThrow(new SlackDeliveryException("HTTP 503"))
                .thenReturn(Optional.of("TOWN01"));

        assertEquals(UNAVAILABLE, verifier.verify("xoxb-fixture", "TOWN01"));
        assertEquals(VERIFIED, verifier.verify("xoxb-fixture", "TOWN01"));
    }

    @Test
    @DisplayName("no token, or a declaration that is not a workspace id: refused without asking Slack")
    void malformedInputIsRefused() {
        assertEquals(REFUSED, verifier.verify(null, "TOWN01"));
        assertEquals(REFUSED, verifier.verify(" ", "TOWN01"));
        assertEquals(REFUSED, verifier.verify("xoxb-fixture", "town01"));
        assertEquals(REFUSED, verifier.verify("xoxb-fixture", "TOWN01\nX"));
        assertEquals(REFUSED, verifier.verify("xoxb-fixture", null));
        verify(slack, never()).workspaceOf(any());
    }

    @Test
    @DisplayName("the workspace of a token is what Slack names for it, from the same cache; a refusal and an outage say so")
    void workspaceOfAToken() {
        when(slack.workspaceOf("Bearer xoxb-own")).thenReturn(Optional.of("TOWN01"));
        when(slack.workspaceOf("Bearer xoxb-revoked")).thenReturn(Optional.empty());
        when(slack.workspaceOf("Bearer xoxb-odd")).thenReturn(Optional.of("T1:U2"));
        when(slack.workspaceOf("Bearer xoxb-down")).thenThrow(new SlackDeliveryException("timeout"));

        assertEquals(new SlackWorkspaceVerifier.Workspace(VERIFIED, "TOWN01"), verifier.workspaceOf("xoxb-own"));
        assertEquals(VERIFIED, verifier.verify("xoxb-own", "TOWN01"));
        verify(slack, times(1)).workspaceOf("Bearer xoxb-own");
        assertEquals(REFUSED, verifier.workspaceOf("xoxb-revoked").outcome());
        assertEquals(REFUSED, verifier.workspaceOf("xoxb-odd").outcome(), "only a well-formed workspace id becomes part of a user id");
        assertEquals(UNAVAILABLE, verifier.workspaceOf("xoxb-down").outcome());
        assertEquals(REFUSED, verifier.workspaceOf(null).outcome());
        assertEquals(REFUSED, verifier.workspaceOf(" ").outcome());
    }
}
