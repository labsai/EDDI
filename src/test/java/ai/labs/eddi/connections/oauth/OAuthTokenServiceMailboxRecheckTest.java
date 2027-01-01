/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.InMemoryConnectionGrantStore;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every refresh of a {@code MAILBOX} grant re-proves the account before the new
 * token is used: a mismatch deletes the grant, a match is stored as usual, and
 * "could not tell" neither deletes the grant nor serves the unverified token.
 */
class OAuthTokenServiceMailboxRecheckTest {

    private static final String TENANT = "default";
    private static final String CONNECTION = "gws-support-mailbox";
    private static final String MAILBOX = "support@company.example";
    private static final String PRINCIPAL = "mailbox:" + MAILBOX;

    private InMemoryConnectionGrantStore grantStore;
    private OAuthTokenClient tokenClient;
    private MailboxAccountCheck accountCheck;
    private ISecretProvider secretProvider;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() throws Exception {
        grantStore = new InMemoryConnectionGrantStore();
        tokenClient = mock(OAuthTokenClient.class);
        accountCheck = mock(MailboxAccountCheck.class);
        meters = new SimpleMeterRegistry();
        secretProvider = mock(ISecretProvider.class);
        // Reversible fake sealing, as in OAuthTokenServiceRefreshTest; the protocol is
        // under test, not the crypto.
        lenient().when(secretProvider.sealAll(anyString(), any(), any())).thenAnswer(i -> {
            List<String> plaintexts = i.getArgument(1);
            List<ISecretProvider.SealedValue> sealed = new ArrayList<>();
            for (String plaintext : plaintexts) {
                sealed.add(plaintext == null ? null : new ISecretProvider.SealedValue("sealed:" + plaintext, "iv-" + plaintext, "dek"));
            }
            return sealed;
        });
        lenient().when(secretProvider.unseal(anyString(), any(), anyString()))
                .thenAnswer(i -> ((ISecretProvider.SealedValue) i.getArgument(1)).ciphertext().substring("sealed:".length()));
        when(tokenClient.refresh(any(), anyString(), anyString()))
                .thenReturn(new TokenResponse("ya29.refreshed", "1//rotated", Duration.ofHours(1), List.of("https://mail.google.com/")));
        seedExpiredGrant();
    }

    private OAuthTokenService service() throws Exception {
        SecretResolver secretResolver = mock(SecretResolver.class);
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        lenient().when(secretResolver.resolveValue(anyString(), any())).thenReturn("client-secret-value");
        // The client credential fingerprint every grant obtained here is bound to
        // (#1179).
        lenient().when(secretResolver.credentialBinding(anyString(), anyBoolean())).thenReturn("binding-1");
        lenient().when(secretResolver.resolveWithBinding(anyString(), any(), any())).thenAnswer(i -> new SecretResolver.BoundValue(
                secretResolver.resolveValue(i.<String>getArgument(0), i.getArgument(1)), secretResolver.credentialBinding(i.getArgument(0), true)));
        IConnectionStore connectionStore = mock(IConnectionStore.class);
        lenient().when(connectionStore.idOfName(anyString(), anyString())).thenReturn("connection-1");
        lenient().when(connectionStore.readByName(anyString(), anyString())).thenAnswer(inv -> connection());
        var service = new OAuthTokenService(grantStore, tokenClient, secretProvider,
                new CredentialReferenceResolver(secretResolver, globalVariableResolver), meters, connectionStore);
        service.mailboxAccountCheck = accountCheck;
        return service;
    }

    private static ConnectionConfiguration connection() {
        var connection = new ConnectionConfiguration();
        connection.setName(CONNECTION);
        connection.setTenantId(TENANT);
        connection.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        connection.setBinding(Binding.MAILBOX);
        connection.setBaseUrlAllowlist(List.of("imaps://imap.gmail.com", "https://gmail.googleapis.com"));
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://oauth2.googleapis.com/token");
        oauth.setAuthorizationUrl("https://accounts.google.com/o/oauth2/v2/auth");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:client-secret}");
        oauth.setAccountCheck(OAuthConfig.ACCOUNT_CHECK_GOOGLE_GMAIL_PROFILE);
        connection.setOauth(oauth);
        return connection;
    }

    private void seedExpiredGrant() {
        var grant = new ConnectionGrant();
        grant.setTenantId(TENANT);
        grant.setConnectionName(CONNECTION);
        grant.setPrincipal(PRINCIPAL);
        grant.setEncryptedAccessToken("sealed:old-access");
        grant.setAccessTokenIv("iv");
        grant.setEncryptedRefreshToken("sealed:old-refresh");
        grant.setRefreshTokenIv("iv");
        grant.setDekId("dek");
        grant.setExpiresAt(Instant.now().minusSeconds(60));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grantStore.seed(grant);
    }

    @Test
    @DisplayName("a refreshed token of the mailbox's own account is stored and served")
    void matchIsStored() throws Exception {
        when(accountCheck.check(any(), eq("ya29.refreshed"), eq(MAILBOX))).thenReturn(MailboxAccountCheck.Outcome.MATCH);

        assertEquals("ya29.refreshed", service().accessToken(connection(), PRINCIPAL));

        ConnectionGrant stored = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertEquals("sealed:ya29.refreshed", stored.getEncryptedAccessToken());
        assertTrue(stored.getExpiresAt().isAfter(Instant.now().plusSeconds(600)));
        assertEquals("binding-1", stored.boundFingerprint());
    }

    @Test
    @DisplayName("a refreshed token of another account deletes the grant and fails NOT_CONNECTED")
    void mismatchDeletesTheGrant() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenReturn(MailboxAccountCheck.Outcome.MISMATCH);

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        assertEquals(ConnectionException.Reason.NOT_CONNECTED, refused.getReason());
        assertFalse(grantStore.find(TENANT, CONNECTION, PRINCIPAL).isPresent(), "a grant of another account must not survive");
        assertEquals(1.0, meters.counter("eddi.connection.token.refresh.count", "outcome", "account_mismatch").count());
        assertEquals(0.0, meters.counter("eddi.connection.token.refresh.count", "outcome", "transient").count(),
                "a deleted grant is not a transient failure");
    }

    @Test
    @DisplayName("an unverifiable account keeps the grant and the rotated refresh token, but never serves the unchecked token")
    void unavailableKeepsGrantButServesNothing() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenReturn(MailboxAccountCheck.Outcome.UNAVAILABLE);

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        assertEquals(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, refused.getReason());
        ConnectionGrant kept = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertEquals(ConnectionGrant.Status.ACTIVE, kept.getStatus());
        assertEquals("sealed:1//rotated", kept.getEncryptedRefreshToken(), "a rotated refresh token must not be lost");
        assertFalse(kept.isAccessTokenUsable(Instant.now(), Duration.ZERO), "the unchecked access token must not be usable");
        assertNull(kept.boundFingerprint(), "unbound as well as expired: a replica whose clock runs behind would still serve it");

        // The next request refreshes and checks again rather than serving it.
        when(accountCheck.check(any(), any(), any())).thenReturn(MailboxAccountCheck.Outcome.MATCH);
        assertEquals("ya29.refreshed", service().accessToken(connection(), PRINCIPAL));
        // The retry must spend the refresh token the first refresh rotated to, or a
        // provider
        // that invalidates the previous one would log the mailbox out.
        var refreshTokens = ArgumentCaptor.forClass(String.class);
        verify(tokenClient, times(2)).refresh(any(), anyString(), refreshTokens.capture());
        assertEquals(List.of("old-refresh", "1//rotated"), refreshTokens.getAllValues());
    }

    @Test
    @DisplayName("a mismatch never deletes a grant an administrator re-linked while the profile was being read")
    void mismatchSparesAReLinkedGrant() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenAnswer(invocation -> {
            // The admin re-links the mailbox correctly while this refresh is checking.
            var relinked = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
            relinked.setEncryptedAccessToken("sealed:relinked-access");
            relinked.setAccessTokenIv("iv-relinked");
            grantStore.seed(relinked);
            return MailboxAccountCheck.Outcome.MISMATCH;
        });

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        ConnectionGrant kept = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertEquals("iv-relinked", kept.getAccessTokenIv(), "only the refreshed row may be deleted, never its replacement");
        // Nothing was deleted and the mailbox is linked: not reported as unlinked.
        assertNotEquals(ConnectionException.Reason.NOT_CONNECTED, refused.getReason());
        assertFalse(refused.getMessage().contains("was deleted"), refused.getMessage());
    }

    @Test
    @DisplayName("a check that cannot run at all (misconfigured connection) keeps the grant and reports the configuration")
    void unverifiableConfigurationKeepsTheGrant() throws Exception {
        when(accountCheck.check(any(), any(), any()))
                .thenThrow(new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "allowlist lacks the Gmail API"));

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, refused.getReason());
        ConnectionGrant kept = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertEquals("sealed:1//rotated", kept.getEncryptedRefreshToken());
        assertFalse(kept.isAccessTokenUsable(Instant.now(), Duration.ZERO));
    }

    @Test
    @DisplayName("a check that throws something unexpected still keeps the rotated refresh token and serves nothing")
    void unexpectedCheckFailureKeepsTheRotatedRefreshToken() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenThrow(new IllegalStateException("profile client blew up"));

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        assertEquals(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, refused.getReason());
        ConnectionGrant kept = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertEquals(ConnectionGrant.Status.ACTIVE, kept.getStatus());
        assertEquals("sealed:1//rotated", kept.getEncryptedRefreshToken(), "a rotated refresh token must not be lost");
        assertFalse(kept.isAccessTokenUsable(Instant.now(), Duration.ZERO), "the unchecked access token must not be usable");
        assertNull(kept.boundFingerprint(), "unbound as well as expired: a replica whose clock runs behind would still serve it");
    }

    @Test
    @DisplayName("a PER_USER refresh is never sent to the mailbox check")
    void perUserIsNotChecked() throws Exception {
        var perUser = connection();
        perUser.setBinding(Binding.PER_USER);
        perUser.getOauth().setAccountCheck(null);
        var grant = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        grant.setPrincipal("alice");
        grantStore.seed(grant);

        assertNotEquals(null, service().accessToken(perUser, "alice"));
        verify(accountCheck, never()).check(any(), any(), any());
    }

    @Test
    @DisplayName("a mismatch found by a claimant whose lease was taken over never deletes the row the successor is refreshing")
    void mismatchOfAFormerClaimantSparesTheSuccessorsRow() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenAnswer(invocation -> {
            // The check stalls past the lease; a successor claims the row this refresh
            // kept, and has not written yet, so the row still holds the kept token.
            grantStore.takeOverClaim(TENANT, CONNECTION, PRINCIPAL, "successor", Duration.ofMinutes(1));
            return MailboxAccountCheck.Outcome.MISMATCH;
        });

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        assertEquals(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, refused.getReason(),
                "the token is withheld, but the grant was not deleted, so the caller is not told it was");
        ConnectionGrant successorsRow = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertEquals("successor", successorsRow.getRefreshInProgress());
        assertFalse(successorsRow.isAccessTokenUsable(Instant.now(), Duration.ZERO), "the mismatched token is never served");
        // The successor's answer (a refresh token the provider may just have rotated)
        // still has a row to land in.
        var successorsAnswer = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        successorsAnswer.setAccessTokenIv("iv-successor");
        assertTrue(grantStore.storeRefreshedHoldingClaim(successorsAnswer, successorsRow.getVersion(), "successor", Duration.ofMinutes(1)));
        assertEquals(1.0, meters.counter("eddi.connection.token.refresh.count", "outcome", "account_mismatch").count());
    }

    @Test
    @DisplayName("a mismatch whose lease merely ran out, with nobody claiming, still deletes the grant")
    void mismatchWithAnExpiredLeaseNobodyTookDeletes() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenAnswer(invocation -> {
            grantStore.expireLease(TENANT, CONNECTION, PRINCIPAL);
            return MailboxAccountCheck.Outcome.MISMATCH;
        });

        ConnectionException refused = assertThrows(ConnectionException.class, () -> service().accessToken(connection(), PRINCIPAL));

        assertEquals(ConnectionException.Reason.NOT_CONNECTED, refused.getReason());
        assertFalse(grantStore.find(TENANT, CONNECTION, PRINCIPAL).isPresent());
    }

    @Test
    @DisplayName("a refreshed mailbox token is staged expired at the epoch, so a replica whose clock runs far behind still refuses it")
    void stagedTokenIsExpiredWhateverTheReadersClock() throws Exception {
        when(accountCheck.check(any(), any(), any())).thenAnswer(invocation -> {
            ConnectionGrant staged = grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
            // A node of an earlier version judges by expiry alone, on its own clock.
            assertFalse(staged.isAccessTokenUsable(Instant.now().minus(Duration.ofDays(365)), Duration.ofSeconds(30)),
                    "expired as of the writer's now would be served by a reader a year behind");
            assertEquals(OAuthTokenService.STAGED_EXPIRY, staged.getExpiresAt());
            return MailboxAccountCheck.Outcome.MATCH;
        });

        assertEquals("ya29.refreshed", service().accessToken(connection(), PRINCIPAL));
        assertTrue(grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow().getExpiresAt().isAfter(Instant.now().plusSeconds(600)),
                "the confirmed grant carries its real lifetime");
    }
}
