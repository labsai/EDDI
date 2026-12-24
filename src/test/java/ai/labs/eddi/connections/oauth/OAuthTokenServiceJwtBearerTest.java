/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.InMemoryConnectionGrantStore;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * The signed-JWT service account rides the same {@link AccessTokenSupplier
 * access-token supplier} as {@code client_credentials}: minted on first use,
 * served from the sealed grant while it lives, re-minted — never "refreshed"
 * with a refresh token it does not have — once it expires or is rejected.
 * <p>
 * The point of going through the supplier rather than signing per request is
 * the cache: one token per hour, not one token request per outbound call.
 */
class OAuthTokenServiceJwtBearerTest {

    private static final String KEY_MATERIAL = JwtAssertionsTest.armour("BEGIN PRIVATE KEY") + "resolved"
            + JwtAssertionsTest.armour("END PRIVATE KEY");

    private HookedGrantStore grantStore;
    private OAuthTokenClient tokenClient;
    private SecretResolver secretResolver;
    private IConnectionStore connectionStore;
    private ISecretProvider secretProvider;
    private GlobalVariableResolver globalVariableResolver;
    private OAuthTokenService service;

    @BeforeEach
    void setUp() throws Exception {
        grantStore = new HookedGrantStore();
        tokenClient = mock(OAuthTokenClient.class);
        connectionStore = mock(IConnectionStore.class);
        lenient().when(connectionStore.idOfName(anyString(), anyString())).thenReturn("connection-1");
        lenient().when(connectionStore.readByName(anyString(), anyString())).thenAnswer(inv -> connection());
        secretProvider = mock(ISecretProvider.class);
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
        secretResolver = mock(SecretResolver.class);
        lenient().when(secretResolver.resolveValue(anyString(), any())).thenReturn(KEY_MATERIAL);
        // The client credential fingerprint every grant obtained here is bound to
        // (#1179).
        lenient().when(secretResolver.credentialBinding(anyString(), anyBoolean())).thenReturn("binding-1");
        // The key and its fingerprint come from one bound read, never from a
        // resolveValue followed by a separate fingerprint read.
        lenient().when(secretResolver.resolveWithBinding(anyString(), any(), any()))
                .thenReturn(new SecretResolver.BoundValue(KEY_MATERIAL, "binding-1"));
        globalVariableResolver = mock(GlobalVariableResolver.class);
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        service = serviceOn(grantStore);
    }

    private OAuthTokenService serviceOn(IConnectionGrantStore store) {
        return new OAuthTokenService(store, tokenClient, secretProvider,
                new CredentialReferenceResolver(secretResolver, globalVariableResolver), new SimpleMeterRegistry(), connectionStore);
    }

    private static ConnectionConfiguration connection() {
        ConnectionConfiguration connection = JwtAssertionsTest.jwtBearerConnection();
        connection.setTenantId("default");
        return connection;
    }

    @Test
    @DisplayName("the first call mints with the vaulted private key; later calls are served from the sealed grant")
    void mintsOnceThenCaches() {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()));
        var connection = connection();

        assertEquals("ya29.first", service.accessToken(connection, ConnectionResolver.SERVICE_PRINCIPAL));
        assertEquals("ya29.first", service.accessToken(connection, ConnectionResolver.SERVICE_PRINCIPAL));
        assertEquals("ya29.first", service.accessToken(connection, ConnectionResolver.SERVICE_PRINCIPAL));

        verify(tokenClient, times(1)).jwtBearer(any(), eq(KEY_MATERIAL));
        verify(secretResolver).resolveWithBinding(eq("${vault:google-sa-key}"), any(), any());
        verify(secretResolver, never()).resolveValue(anyString(), any());
        verify(tokenClient, never()).clientCredentials(any(), anyString());
    }

    @Test
    @DisplayName("a token the provider refuses before it expires is replaced once; one refused at once is not")
    void refusedTokenIsReplaced() throws Exception {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()),
                new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.rejectedAwait = Duration.ofMillis(100);
        service.accessToken(connection, principal);

        assertFalse(service.discardRejected(connection, principal, "ya29.first"), "just obtained: the account is refused, not a stale token");
        assertEquals("ya29.first", service.accessToken(connection, principal));

        ConnectionGrant aged = grantStore.find("default", connection.getName(), principal).orElseThrow();
        aged.setLastRefreshAt(Instant.now().minus(OAuthTokenService.MIN_REJECTED_AGE).minusSeconds(1));
        grantStore.upsert(aged);
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "another-node", Duration.ofMinutes(1)));
        assertTrue(service.discardRejected(connection, principal, "ya29.first"));
        assertTrue(grantStore.find("default", connection.getName(), principal).isPresent(), "a refresh in progress keeps its row");
        grantStore.upsert(aged);
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "dead-node", Duration.ofMillis(1)));
        Thread.sleep(20);
        assertTrue(service.discardRejected(connection, principal, "ya29.first"));
        assertEquals("ya29.second", service.accessToken(connection, principal));

        assertTrue(service.discardRejected(connection, principal, "ya29.first"), "an older request: its token was replaced already");
        assertEquals("ya29.second", service.accessToken(connection, principal), "and the new one stays");
        verify(tokenClient, times(2)).jwtBearer(any(), anyString());
    }

    @Test
    @DisplayName("two requests refused together: the second waits until the token is gone, so it never gets it again")
    void secondRefusedRequestWaitsForTheFirst() throws Exception {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()),
                new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.accessToken(connection, principal);
        ConnectionGrant aged = grantStore.find("default", connection.getName(), principal).orElseThrow();
        aged.setLastRefreshAt(Instant.now().minus(OAuthTokenService.MIN_REJECTED_AGE).minusSeconds(1));
        grantStore.upsert(aged);
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "first-request", Duration.ofMinutes(1)));
        var sawHeldClaim = grantStore.signalRefusedClaim();
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            Future<String> second = thread.submit(() -> {
                assertTrue(service.discardRejected(connection, principal, "ya29.first"));
                return service.accessToken(connection, principal);
            });
            assertTrue(sawHeldClaim.await(5, TimeUnit.SECONDS), "the worker reached the held claim");
            assertThrows(TimeoutException.class, () -> second.get(300, TimeUnit.MILLISECONDS));
            ConnectionGrant claimed = grantStore.find("default", connection.getName(), principal).orElseThrow();
            assertTrue(grantStore.deleteIfClaimed("default", connection.getName(), principal, "first-request", claimed.getVersion(),
                    claimed.getAccessTokenIv()));
            assertEquals("ya29.second", second.get(5, TimeUnit.SECONDS));
        } finally {
            thread.shutdownNow();
        }
    }

    @Test
    @DisplayName("a refresh that waits while the refused token is dropped obtains a new one")
    void refreshDuringADropMintsAgain() throws Exception {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()),
                new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.accessToken(connection, principal);
        ConnectionGrant expired = grantStore.find("default", connection.getName(), principal).orElseThrow();
        expired.setExpiresAt(Instant.now().minusSeconds(1));
        grantStore.upsert(expired);
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "first-request", Duration.ofMinutes(1)));
        var sawHeldClaim = grantStore.signalRefusedClaim();
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            Future<String> waiting = thread.submit(() -> service.accessToken(connection, principal));
            assertTrue(sawHeldClaim.await(5, TimeUnit.SECONDS), "the worker reached the held claim");
            assertThrows(TimeoutException.class, () -> waiting.get(400, TimeUnit.MILLISECONDS));
            grantStore.delete("default", connection.getName(), principal);
            assertEquals("ya29.second", waiting.get(5, TimeUnit.SECONDS));
        } finally {
            thread.shutdownNow();
        }
    }

    @Test
    @DisplayName("a grant revoked between the first read and the claim is not dropped as a refused token")
    void revokedGrantIsNotDropped() {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()),
                new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.accessToken(connection, principal);
        ConnectionGrant aged = grant(connection, principal);
        aged.setLastRefreshAt(Instant.now().minus(OAuthTokenService.MIN_REJECTED_AGE).minusSeconds(1));
        grantStore.upsert(aged);
        grantStore.beforeNextClaim = () -> revoke(connection, principal);

        assertFalse(service.discardRejected(connection, principal, "ya29.first"), "nothing was dropped");

        assertEquals(ConnectionGrant.Status.REVOKED, grant(connection, principal).getStatus());
        assertThrows(ConnectionException.class, () -> service.accessToken(connection, principal));
        verify(tokenClient, times(1)).jwtBearer(any(), anyString());
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "next", Duration.ofMinutes(1)), "no claim is left");
    }

    @Test
    @DisplayName("a grant revoked between the first read and the claim is not renewed over the revocation")
    void revokedGrantIsNotRenewed() {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()),
                new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.accessToken(connection, principal);
        ConnectionGrant expired = grant(connection, principal);
        expired.setExpiresAt(Instant.now().minusSeconds(1));
        grantStore.upsert(expired);
        grantStore.beforeNextClaim = () -> revoke(connection, principal);

        var error = assertThrows(ConnectionException.class, () -> service.accessToken(connection, principal));

        assertEquals(ConnectionException.Reason.GRANT_UNUSABLE, error.getReason());
        assertEquals(ConnectionGrant.Status.REVOKED, grant(connection, principal).getStatus(), "neither renewed nor marked over");
        verify(tokenClient, times(1)).jwtBearer(any(), anyString());
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "next", Duration.ofMinutes(1)), "no claim is left");
    }

    @Test
    @DisplayName("a rejected grant revoked while its replacement is requested stays revoked")
    void revokedDuringAMintStaysRevoked() {
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()))
                .thenAnswer(i -> {
                    revoke(connection, principal);
                    return new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of());
                });
        service.accessToken(connection, principal);
        ConnectionGrant failed = grant(connection, principal);
        failed.setStatus(ConnectionGrant.Status.REFRESH_FAILED);
        grantStore.upsert(failed);

        var error = assertThrows(ConnectionException.class, () -> service.accessToken(connection, principal));

        assertEquals(ConnectionException.Reason.GRANT_UNUSABLE, error.getReason());
        assertEquals(ConnectionGrant.Status.REVOKED, grant(connection, principal).getStatus());
    }

    @Test
    @DisplayName("a revoked service grant is not reported as a refused credential that the next use tries again")
    void revocationIsNotARefusedCredential() throws Exception {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.accessToken(connection, principal);
        ConnectionGrant expired = grant(connection, principal);
        expired.setExpiresAt(Instant.now().minusSeconds(1));
        grantStore.upsert(expired);
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "another-node", Duration.ofMinutes(1)));
        var sawHeldClaim = grantStore.signalRefusedClaim();
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            Future<String> waiting = thread.submit(() -> service.accessToken(connection, principal));
            assertTrue(sawHeldClaim.await(5, TimeUnit.SECONDS), "the worker reached the held claim");
            revoke(connection, principal);

            var whileWaiting = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS)).getCause();
            var afterwards = assertThrows(ConnectionException.class, () -> service.accessToken(connection, principal));

            for (Throwable error : List.of(whileWaiting, afterwards)) {
                assertTrue(error.getMessage().contains("REVOKED; no new token is requested"), error.getMessage());
            }
        } finally {
            thread.shutdownNow();
        }
    }

    private ConnectionGrant grant(ConnectionConfiguration connection, String principal) {
        return grantStore.find("default", connection.getName(), principal).orElseThrow();
    }

    private void revoke(ConnectionConfiguration connection, String principal) {
        ConnectionGrant revoked = grant(connection, principal);
        revoked.setStatus(ConnectionGrant.Status.REVOKED);
        grantStore.upsert(revoked);
    }

    /** Runs a step just before a claim, and signals when a claim is refused. */
    private static final class HookedGrantStore extends InMemoryConnectionGrantStore {

        private Runnable beforeNextClaim;
        private volatile CountDownLatch refused;

        private CountDownLatch signalRefusedClaim() {
            refused = new CountDownLatch(1);
            return refused;
        }

        @Override
        public boolean claimRefresh(String tenantId, String connectionName, String principal, String claimantId, Duration lease) {
            Runnable step = beforeNextClaim;
            beforeNextClaim = null;
            if (step != null) {
                step.run();
            }
            boolean claimed = super.claimRefresh(tenantId, connectionName, principal, claimantId, lease);
            CountDownLatch latch = refused;
            if (!claimed && latch != null) {
                latch.countDown();
            }
            return claimed;
        }
    }

    @Test
    @DisplayName("a store failure while a refused token is dropped does not leave the refresh claim behind")
    void claimIsReleasedWhenTheStoreFails() {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.first", null, Duration.ofHours(1), List.of()));
        var connection = connection();
        String principal = ConnectionResolver.SERVICE_PRINCIPAL;
        service.accessToken(connection, principal);
        ConnectionGrant aged = grantStore.find("default", connection.getName(), principal).orElseThrow();
        aged.setLastRefreshAt(Instant.now().minus(OAuthTokenService.MIN_REJECTED_AGE).minusSeconds(1));
        grantStore.upsert(aged);
        var failing = spy(grantStore);
        doThrow(new IllegalStateException("store")).when(failing).deleteIfClaimed(any(), any(), any(), any(), anyLong(), any());
        var broken = serviceOn(failing);

        assertThrows(IllegalStateException.class, () -> broken.discardRejected(connection, principal, "ya29.first"));
        assertTrue(grantStore.claimRefresh("default", connection.getName(), principal, "next", Duration.ofMinutes(1)), "no claim is left");
    }

    @Test
    @DisplayName("a request pinned to another signing key does not join a flight under the old key, so it is not failed by it")
    void anotherKeyDoesNotJoinAFailingFlight() throws Exception {
        String oldKey = KEY_MATERIAL.replace("resolved", "old");
        String newKey = KEY_MATERIAL.replace("resolved", "new");
        when(secretResolver.resolveWithBinding(eq("${vault:old-key}"), any(), any())).thenReturn(new SecretResolver.BoundValue(oldKey, "binding-1"));
        when(secretResolver.resolveWithBinding(eq("${vault:new-key}"), any(), any())).thenReturn(new SecretResolver.BoundValue(newKey, "binding-1"));
        // The stored document names the key through a variable; the two copies below
        // are
        // that document with the variable resolved to different vault references.
        var stored = connection();
        stored.getOauth().setPrivateKey("${vars:key}");
        when(connectionStore.readByName(anyString(), anyString())).thenReturn(stored);
        var inOldFlight = new CountDownLatch(1);
        var releaseOldFlight = new CountDownLatch(1);
        when(tokenClient.jwtBearer(any(), eq(oldKey))).thenAnswer(i -> {
            inOldFlight.countDown();
            releaseOldFlight.await(10, TimeUnit.SECONDS);
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "key rejected");
        });
        when(tokenClient.jwtBearer(any(), eq(newKey))).thenReturn(new TokenResponse("ya29.new", null, Duration.ofHours(1), List.of()));
        // The same stored connection, written with one key reference: the copies differ
        // only in the key pinned.
        var pinnedToOld = connection();
        pinnedToOld.getOauth().setPrivateKey("${vault:old-key}");
        pinnedToOld.getOauth().pinIdentityPrivateKey("${vars:key}");
        var pinnedToNew = connection();
        pinnedToNew.getOauth().setPrivateKey("${vault:new-key}");
        pinnedToNew.getOauth().pinIdentityPrivateKey("${vars:key}");
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<String> oldRequest = threads.submit(() -> service.accessToken(pinnedToOld, ConnectionResolver.SERVICE_PRINCIPAL));
            assertTrue(inOldFlight.await(10, TimeUnit.SECONDS), "the old key's flight is under way");

            Future<String> newRequest = threads.submit(() -> service.accessToken(pinnedToNew, ConnectionResolver.SERVICE_PRINCIPAL));

            assertEquals("ya29.new", newRequest.get(5, TimeUnit.SECONDS), "the replacement key acquires its own token while the old flight is open");
            releaseOldFlight.countDown();
            assertThrows(ExecutionException.class, () -> oldRequest.get(10, TimeUnit.SECONDS));
        } finally {
            releaseOldFlight.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    @DisplayName("an expired grant is re-minted with a new assertion, never refreshed with a refresh token")
    void expiredGrantIsReMinted() {
        when(tokenClient.jwtBearer(any(), anyString())).thenReturn(new TokenResponse("ya29.second", null, Duration.ofHours(1), List.of()));
        var expired = new ConnectionGrant();
        expired.setTenantId("default");
        expired.setConnectionName("google-sa");
        expired.setPrincipal(ConnectionResolver.SERVICE_PRINCIPAL);
        expired.setEncryptedAccessToken("sealed:ya29.old");
        expired.setAccessTokenIv("iv");
        expired.setDekId("dek");
        expired.setExpiresAt(Instant.now().minusSeconds(5));
        expired.setStatus(ConnectionGrant.Status.ACTIVE);
        grantStore.seed(expired);

        assertEquals("ya29.second", service.accessToken(connection(), ConnectionResolver.SERVICE_PRINCIPAL));
        verify(tokenClient).jwtBearer(any(), eq(KEY_MATERIAL));
        verify(tokenClient, never()).refresh(any(), any(), any());
    }

    @Test
    @DisplayName("a grant left REFRESH_FAILED by a rejected assertion is re-minted, as for client_credentials")
    void refreshFailedIsReMinted() {
        when(tokenClient.jwtBearer(any(), anyString()))
                .thenThrow(new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "invalid_grant"))
                .thenReturn(new TokenResponse("ya29.recovered", null, Duration.ofHours(1), List.of()));
        var failed = new ConnectionGrant();
        failed.setTenantId("default");
        failed.setConnectionName("google-sa");
        failed.setPrincipal(ConnectionResolver.SERVICE_PRINCIPAL);
        failed.setEncryptedAccessToken("sealed:ya29.old");
        failed.setAccessTokenIv("iv");
        failed.setDekId("dek");
        failed.setExpiresAt(Instant.now().minusSeconds(5));
        failed.setStatus(ConnectionGrant.Status.REFRESH_FAILED);
        grantStore.seed(failed);

        assertThrows(ConnectionException.class, () -> service.accessToken(connection(), ConnectionResolver.SERVICE_PRINCIPAL));
        assertEquals("ya29.recovered", service.accessToken(connection(), ConnectionResolver.SERVICE_PRINCIPAL));
    }

    @Test
    @DisplayName("private_key_jwt client_credentials resolves oauth.privateKey, not oauth.clientSecret")
    void privateKeyJwtResolvesThePrivateKey() throws Exception {
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(new TokenResponse("eyJ.entra", null, Duration.ofHours(1), List.of()));
        ConnectionConfiguration connection = JwtAssertionsTest.privateKeyJwtConnection();
        connection.setTenantId("default");
        connection.getOauth().setClientSecret(null);
        connection.getOauth().setClientAuthMethod(OAuthConfig.CLIENT_AUTH_PRIVATE_KEY_JWT);
        assertEquals(AuthType.OAUTH2_CLIENT_CREDENTIALS, connection.getAuthType());
        when(connectionStore.readByName(anyString(), anyString())).thenReturn(connection);

        assertEquals("eyJ.entra", service.accessToken(connection, ConnectionResolver.SERVICE_PRINCIPAL));
        verify(secretResolver).resolveWithBinding(eq("${vault:entra-key}"), any(), any());
        verify(tokenClient).clientCredentials(any(), eq(KEY_MATERIAL));
    }
}
