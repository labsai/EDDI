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
import ai.labs.eddi.connections.AccessTokenSupplier;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.InMemoryConnectionGrantStore;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stored OAuth token is handed out only while the client credential that
 * obtained it is still the one the connection names, in the same revision and
 * under the same agent grant (#1179).
 * <p>
 * The fingerprint {@code SecretResolver#credentialBinding} computes is stood in
 * for by a value the test sets: a rotation, a repointed {@code ${vars:…}} and a
 * grant change each change it, which is all this service sees of them.
 */
class OAuthTokenServiceCredentialBindingTest {

    private static final String TENANT = "default";
    private static final String CONNECTION = "crm";
    private static final String PRINCIPAL = "service";
    private static final String CLIENT_SECRET = "${vault:crm-client-secret}";

    private InMemoryConnectionGrantStore grantStore;
    private OAuthTokenClient tokenClient;
    private SecretResolver secretResolver;
    /**
     * The fingerprint the client credential has now, as the vault would report it.
     */
    private final AtomicReference<String> currentBinding = new AtomicReference<>("binding-A");
    private OAuthTokenService service;
    private IConnectionStore connectionStore;
    /** Seals and opens the stored tokens; not the vault the client secret is in. */
    private ISecretProvider tokenSealer;

    @BeforeEach
    void setUp() throws Exception {
        grantStore = new InMemoryConnectionGrantStore();
        tokenClient = mock(OAuthTokenClient.class);
        connectionStore = mock(IConnectionStore.class);
        lenient().when(connectionStore.idOfName(anyString(), anyString())).thenReturn("connection-1");
        // The stored document a mint re-reads to confirm the OAuth identity is
        // unchanged.
        lenient().when(connectionStore.readByName(anyString(), anyString())).thenAnswer(i -> connection(AuthType.OAUTH2_CLIENT_CREDENTIALS));
        ISecretProvider secretProvider = mock(ISecretProvider.class);
        tokenSealer = secretProvider;
        // A reversible stand-in for the vault's seal: the property under test is which
        // token is released, not the cipher.
        lenient().when(secretProvider.sealAll(anyString(), any(), any())).thenAnswer(i -> {
            List<String> plaintexts = i.getArgument(1);
            List<ISecretProvider.SealedValue> sealed = new ArrayList<>();
            for (String plaintext : plaintexts) {
                sealed.add(plaintext == null ? null : new ISecretProvider.SealedValue("sealed#" + plaintext, "iv-" + plaintext, "dek-1"));
            }
            return sealed;
        });
        lenient().when(secretProvider.unseal(anyString(), any(), anyString()))
                .thenAnswer(i -> ((ISecretProvider.SealedValue) i.getArgument(1)).ciphertext().substring("sealed#".length()));
        secretResolver = mock(SecretResolver.class);
        lenient().when(secretResolver.resolveValue(anyString(), any())).thenReturn("client-secret-value");
        lenient().when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenAnswer(i -> currentBinding.get());
        lenient().when(secretResolver.resolveWithBinding(anyString(), any(), any())).thenAnswer(i -> new SecretResolver.BoundValue(
                secretResolver.resolveValue(i.<String>getArgument(0), i.getArgument(1)), secretResolver.credentialBinding(i.getArgument(0), true)));
        GlobalVariableResolver globalVariableResolver = mock(GlobalVariableResolver.class);
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        service = new OAuthTokenService(grantStore, tokenClient, secretProvider,
                new CredentialReferenceResolver(secretResolver, globalVariableResolver),
                new SimpleMeterRegistry(), connectionStore);
    }

    private static ConnectionConfiguration connection(AuthType authType) {
        var connection = new ConnectionConfiguration();
        connection.setName(CONNECTION);
        connection.setTenantId(TENANT);
        connection.setAuthType(authType);
        connection.setBinding(authType.isServiceAccount() ? Binding.SERVICE : Binding.PER_USER);
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://auth.example.com/token");
        oauth.setAuthorizationUrl("https://auth.example.com/authorize");
        oauth.setClientId("client");
        oauth.setClientSecret(CLIENT_SECRET);
        connection.setOauth(oauth);
        return connection;
    }

    private static TokenResponse token(String accessToken, String refreshToken) {
        return new TokenResponse(accessToken, refreshToken, Duration.ofHours(1), List.of());
    }

    /** A grant whose access token is still good for an hour, bound as given. */
    private void seedUsableGrant(String accessToken, String refreshToken, String binding) {
        var grant = new ConnectionGrant();
        grant.setTenantId(TENANT);
        grant.setConnectionName(CONNECTION);
        grant.setPrincipal(PRINCIPAL);
        grant.setEncryptedAccessToken("sealed#" + accessToken);
        grant.setAccessTokenIv("iv-" + accessToken);
        if (refreshToken != null) {
            grant.setEncryptedRefreshToken("sealed#" + refreshToken);
            grant.setRefreshTokenIv("iv-" + refreshToken);
        }
        grant.setDekId("dek-1");
        grant.setLastRefreshAt(Instant.now());
        grant.setExpiresAt(Instant.now().plus(Duration.ofHours(1)));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grant.bindTo(binding);
        grantStore.seed(grant);
    }

    private ConnectionGrant stored() {
        return grantStore.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
    }

    @Test
    @DisplayName("a service token minted before the client secret was rotated is not served; a new one is minted and bound")
    void rotatedCredentialIsNotServedTheOldToken() {
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(token("token-1", null), token("token-2", null));

        assertEquals("token-1", service.accessToken(connection, PRINCIPAL));
        assertEquals("binding-A", stored().boundFingerprint());
        assertEquals("token-1", service.accessToken(connection, PRINCIPAL), "an unchanged credential keeps serving its token");

        currentBinding.set("binding-B"); // the secret's value was rotated
        assertEquals("token-2", service.accessToken(connection, PRINCIPAL));

        verify(tokenClient, times(2)).clientCredentials(any(), anyString());
        assertEquals("binding-B", stored().boundFingerprint());
    }

    @Test
    @DisplayName("with grants off, a warm token of a replaced client secret is renewed, not served; a literal secret refuses the renewal")
    void grantsOffStillRenewATokenOfAReplacedCredential() throws Exception {
        // The real binding gate, over a real resolver with grant enforcement off: the
        // binding names the credential that minted the token, which is not a grant
        // check and is not switched off with them (a rotated client secret is often a
        // compromised one).
        ISecretProvider vault = mock(ISecretProvider.class);
        when(vault.isAvailable()).thenReturn(true);
        var key = new SecretReference(TENANT, "crm-client-secret");
        var row = new AtomicReference<>(new SecretMetadata(TENANT, key.keyName(), Instant.now(), null, null, "h1:one", null, List.of("*")));
        var value = new AtomicReference<>("secret-one");
        when(vault.getMetadata(key)).thenAnswer(i -> row.get());
        when(vault.resolveWithMetadata(eq(key), any())).thenAnswer(i -> new ISecretProvider.ResolvedSecret(value.get(), row.get()));
        var off = new SecretResolver(vault, new SimpleMeterRegistry(), 5, 100, "off");
        off.init();
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        var offService = new OAuthTokenService(grantStore, tokenClient, tokenSealer, new CredentialReferenceResolver(off, variables),
                new SimpleMeterRegistry(), connectionStore);
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(token("token-1", null), token("token-2", null));

        assertEquals("token-1", offService.boundAccessToken(connection, PRINCIPAL).value());
        assertEquals("token-1", offService.boundAccessToken(connection, PRINCIPAL).value(), "an unchanged credential keeps its token");

        // Rotated; the secret-changed event evicts this node's cached state.
        row.set(new SecretMetadata(TENANT, key.keyName(), Instant.now(), null, null, "h1:two", null, List.of("*")));
        value.set("secret-two");
        off.invalidateLocal(key);
        var renewed = offService.boundAccessToken(connection, PRINCIPAL);
        assertEquals("token-2", renewed.value());
        assertEquals(off.credentialBinding(CLIENT_SECRET, true), renewed.credentialBinding());
        verify(tokenClient).clientCredentials(any(), eq("secret-two"));

        // Edited to a literal: it has no fingerprint, so the warm token-2 is not
        // served, and the renewal refuses the literal before any token request.
        connection.getOauth().setClientSecret("not-a-vault-reference");
        var refused = assertThrows(ConnectionException.class, () -> offService.boundAccessToken(connection, PRINCIPAL));
        assertEquals(ConnectionException.Reason.INVALID_CONFIGURATION, refused.getReason());
        verify(tokenClient, times(2)).clientCredentials(any(), anyString());
    }

    @Test
    @DisplayName("an authorization-code token obtained under the old grant is refreshed with the current credential, never served")
    void grantChangeRefreshesUnderTheCurrentCredential() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", "binding-A");
        currentBinding.set("binding-B"); // the secret's agent grant was changed
        when(tokenClient.refresh(any(), anyString(), anyString())).thenReturn(token("new-access", "new-refresh"));

        assertEquals("new-access", service.accessToken(connection, PRINCIPAL));

        // the user's consent is carried over by a refresh, not thrown away
        verify(tokenClient).refresh(any(), eq("client-secret-value"), eq("old-refresh"));
        ConnectionGrant grant = stored();
        assertEquals("binding-B", grant.boundFingerprint());
        assertEquals(ConnectionGrant.Status.ACTIVE, grant.getStatus());
    }

    @Test
    @DisplayName("a provider that refuses the refresh under the new credential marks the grant REFRESH_FAILED: the user authorizes again")
    void refusedRefreshRequiresReauthorization() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", "binding-A");
        currentBinding.set("binding-B");
        when(tokenClient.refresh(any(), anyString(), anyString()))
                .thenThrow(new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "invalid_client"));

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.GRANT_UNUSABLE, refused.getReason());
        assertEquals(ConnectionGrant.Status.REFRESH_FAILED, stored().getStatus());
    }

    @Test
    @DisplayName("an authorization-code grant with no refresh token cannot be carried over to a changed credential: the user authorizes again")
    void grantWithoutARefreshTokenRequiresReauthorization() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", null, "binding-A");
        currentBinding.set("binding-B");

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.GRANT_UNUSABLE, refused.getReason());
        assertEquals(ConnectionGrant.Status.REFRESH_FAILED, stored().getStatus());
        verify(tokenClient, never()).refresh(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("a grant written before tokens were bound is re-minted once, then served from the store")
    void legacyUnboundRowIsReMintedOnce() {
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        seedUsableGrant("legacy-token", null, null);
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(token("bound-token", null));

        assertEquals("bound-token", service.accessToken(connection, PRINCIPAL));
        assertEquals("bound-token", service.accessToken(connection, PRINCIPAL));

        verify(tokenClient, times(1)).clientCredentials(any(), anyString());
        assertEquals("binding-A", stored().boundFingerprint());
    }

    @Test
    @DisplayName("a stale cached fingerprint on this node is confirmed against the vault before a bound token is renewed")
    void staleCacheDoesNotRenewABoundToken() {
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        seedUsableGrant("token-B", null, "binding-B");
        when(secretResolver.credentialBinding(CLIENT_SECRET, false)).thenReturn("binding-A");
        when(secretResolver.credentialBinding(CLIENT_SECRET, true)).thenReturn("binding-B");

        assertEquals("token-B", service.accessToken(connection, PRINCIPAL));

        verify(tokenClient, never()).clientCredentials(any(), anyString());
    }

    @Test
    @DisplayName("a service token minted while the credential changed is refused as transient and not stored")
    void credentialChangedDuringTheMintIsNotHandedOut() {
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenReturn("binding-A", "binding-B");
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(token("token-1", null));

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        assertTrue(grantStore.find(TENANT, CONNECTION, PRINCIPAL).isEmpty(), "a token that cannot be tied to one credential is not kept");
    }

    @Test
    @DisplayName("a fresh service token (a channel's proof of possession) obtained while the credential changed is refused, and none is stored")
    void freshServiceTokenRefusesAChangedCredential() {
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(token("token-1", null));

        assertEquals("token-1", service.freshServiceToken(connection));
        assertTrue(grantStore.find(TENANT, CONNECTION, PRINCIPAL).isEmpty(), "a proof never touches the grant store");

        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenReturn("binding-A", "binding-B");
        var refused = assertThrows(ConnectionException.class, () -> service.freshServiceToken(connection));
        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
    }

    @Test
    @DisplayName("a refresh during which the credential changed keeps the rotated refresh token, unbound, and hands nothing out")
    void credentialChangedDuringARefreshIsStoredUnbound() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenReturn("binding-A", "binding-B");
        when(tokenClient.refresh(any(), anyString(), anyString())).thenReturn(token("new-access", "rotated-refresh"));

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.SECRET_CHANGING, refused.getReason());
        ConnectionGrant grant = stored();
        assertNull(grant.boundFingerprint(), "unbound, so the next use refreshes again under the settled credential");
        assertEquals("sealed#rotated-refresh", grant.getEncryptedRefreshToken(), "the provider may already have retired the old one");
    }

    @Test
    @DisplayName("a fingerprint that cannot be read after the provider answered a refresh keeps the rotated refresh token, unbound")
    void unreadableBindingAfterARefreshKeepsTheRotatedRefreshToken() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenReturn("binding-A")
                .thenThrow(new SecretResolver.CredentialBindingUnavailableException("vault sealed", null));
        when(tokenClient.refresh(any(), anyString(), anyString())).thenReturn(token("new-access", "rotated-refresh"),
                token("newer-access", "rotated-again"));

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, refused.getReason());
        ConnectionGrant grant = stored();
        assertEquals(ConnectionGrant.Status.ACTIVE, grant.getStatus(), "no provider rejected anything");
        assertNull(grant.boundFingerprint(), "unbound, so the next use renews it");
        assertEquals("sealed#rotated-refresh", grant.getEncryptedRefreshToken(), "the provider may already have retired the old one");

        // The vault is back: the next request refreshes with the refresh token the
        // provider rotated to, not the retired one.
        doReturn("binding-A").when(secretResolver).credentialBinding(eq(CLIENT_SECRET), anyBoolean());
        assertEquals("newer-access", service.accessToken(connection, PRINCIPAL));
        verify(tokenClient).refresh(any(), eq("client-secret-value"), eq("rotated-refresh"));
        assertEquals("binding-A", stored().boundFingerprint());
    }

    @Test
    @DisplayName("a refresh's answer is stored, unbound and holding the claim, before the credential is read again; the bind then releases it")
    void answerIsStoredBeforeTheCredentialIsReadAgain() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        long read = stored().getVersion();
        var atTheReRead = new AtomicReference<ConnectionGrant>();
        var calls = new AtomicInteger();
        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenAnswer(i -> {
            if (calls.incrementAndGet() == 2) {
                atTheReRead.set(stored()); // the read after the provider's answer
            }
            return "binding-A";
        });
        when(tokenClient.refresh(any(), anyString(), anyString())).thenReturn(token("new-access", "rotated-refresh"));

        assertEquals("new-access", service.accessToken(connection, PRINCIPAL));

        ConnectionGrant held = atTheReRead.get();
        assertEquals("sealed#rotated-refresh", held.getEncryptedRefreshToken(),
                "a claimant that stalls here must leave its successor the refresh token the provider rotated to");
        assertNull(held.boundFingerprint(), "unbound until the credential is confirmed");
        assertTrue(held.getRefreshInProgress() != null, "the claim is held, so waiters keep waiting rather than refresh again");
        assertEquals(read + 2, held.getVersion(), "one for the claim (the claim generation), one for the answer");
        ConnectionGrant after = stored();
        assertEquals("binding-A", after.boundFingerprint());
        assertNull(after.getRefreshInProgress(), "the bind releases the claim");
        assertEquals(read + 3, after.getVersion());
    }

    @Test
    @DisplayName("a claimant whose lease ran out while it re-read the credential binds nothing; the kept pair stays unbound and the claim is released")
    void claimantStalledPastItsLeaseBindsNothing() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        var calls = new AtomicInteger();
        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenAnswer(i -> {
            if (calls.incrementAndGet() == 2) {
                // The re-read stalls for a whole lease; nobody claims meanwhile.
                grantStore.expireLease(TENANT, CONNECTION, PRINCIPAL);
            }
            return "binding-A";
        });
        when(tokenClient.refresh(any(), anyString(), anyString())).thenReturn(token("new-access", "rotated-refresh"));

        assertEquals("new-access", service.accessToken(connection, PRINCIPAL));

        ConnectionGrant after = stored();
        assertEquals("sealed#rotated-refresh", after.getEncryptedRefreshToken(), "the answer kept before the stall stays");
        assertNull(after.boundFingerprint(), "a successor may claim the moment a lease expires, so the bind does not land");
        assertNull(after.getRefreshInProgress(), "the claimant still releases its own claim, so the next request renews at once");
    }

    @Test
    @DisplayName("a claimant whose lease is taken over while it re-reads the credential writes nothing over the successor's refresh")
    void lateClaimantLeavesTheSuccessorsClaim() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        var calls = new AtomicInteger();
        when(secretResolver.credentialBinding(eq(CLIENT_SECRET), anyBoolean())).thenAnswer(i -> {
            if (calls.incrementAndGet() == 2) {
                // The re-read stalls past the lease; another replica takes the claim over.
                grantStore.takeOverClaim(TENANT, CONNECTION, PRINCIPAL, "successor", Duration.ofMinutes(1));
            }
            return "binding-A";
        });
        when(tokenClient.refresh(any(), anyString(), anyString())).thenReturn(token("new-access", "rotated-refresh"));

        assertEquals("new-access", service.accessToken(connection, PRINCIPAL));

        ConnectionGrant after = stored();
        assertEquals("sealed#rotated-refresh", after.getEncryptedRefreshToken(), "the successor reads the live refresh token");
        assertNull(after.boundFingerprint(), "the former claimant's bind did not land: it would move the version from under the successor");
        assertEquals("successor", after.getRefreshInProgress(), "neither the bind nor the release clears the successor's claim");
    }

    @Test
    @DisplayName("a request joining an acquisition started under another client credential acquires again, whatever the grant mode")
    void joinedTokenOfAnotherCredentialIsNotTaken() throws Exception {
        // The reference is unchanged (the flight key, which names it, is the same), but
        // the secret behind it is rotated while the flight is under way.
        var first = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        var rotated = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var joining = new CountDownLatch(1);
        service.onJoinForTests(joining::countDown);
        // The secret is rotated just after the owner has confirmed its binding and
        // while it
        // stores the token, so the token it hands the flight is bound to the old one.
        lenient().doAnswer(i -> {
            currentBinding.set("binding-2");
            List<String> plaintexts = i.getArgument(1);
            List<ISecretProvider.SealedValue> sealed = new ArrayList<>();
            for (String plaintext : plaintexts) {
                sealed.add(plaintext == null ? null : new ISecretProvider.SealedValue("sealed#" + plaintext, "iv-" + plaintext, "dek-1"));
            }
            return sealed;
        }).when(tokenSealer).sealAll(anyString(), any(), any());
        var mints = new AtomicInteger();
        when(tokenClient.clientCredentials(any(), anyString())).thenAnswer(i -> {
            if (mints.incrementAndGet() == 1) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                return token("token-A", null);
            }
            return token("token-2", null);
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<AccessTokenSupplier.BoundAccessToken> owner = executor.submit(() -> service.boundAccessToken(first, PRINCIPAL));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // Joins the flight under way: same grant, same reference, another secret behind
            // it.
            Future<AccessTokenSupplier.BoundAccessToken> joiner = executor.submit(() -> service.boundAccessToken(rotated, PRINCIPAL));
            // The owner stays blocked until the joiner has selected its flight, so the
            // joiner cannot instead start a flight of its own after the owner finished.
            assertTrue(joining.await(5, TimeUnit.SECONDS), "the second caller must join the owner's flight");
            release.countDown();

            assertEquals("token-A", owner.get(5, TimeUnit.SECONDS).value());
            AccessTokenSupplier.BoundAccessToken joined = joiner.get(5, TimeUnit.SECONDS);
            assertEquals("token-2", joined.value(), "a token minted under the replaced credential is never handed to it");
            assertEquals("binding-2", joined.credentialBinding());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        verify(tokenClient, times(2)).clientCredentials(any(), anyString());
    }

    @Test
    @DisplayName("a waiter does not adopt a token another replica left bound to the old credential; it renews it")
    void waiterDoesNotAdoptATokenBoundToTheOldCredential() throws Exception {
        var connection = connection(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        seedUsableGrant("token-A", null, "binding-A");
        // Another replica holds the refresh lease when this request arrives.
        assertTrue(grantStore.claimRefresh(TENANT, CONNECTION, PRINCIPAL, "other-replica", Duration.ofMinutes(1)));
        currentBinding.set("binding-B");
        when(tokenClient.clientCredentials(any(), anyString())).thenReturn(token("token-B", null));
        service.awaitTimeoutForTests(Duration.ofSeconds(10));

        // The other replica gives the lease back without writing a token.
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            grantStore.releaseRefresh(TENANT, CONNECTION, PRINCIPAL, "other-replica");
        });
        releaser.start();
        try {
            assertEquals("token-B", service.accessToken(connection, PRINCIPAL));
        } finally {
            releaser.join();
        }
        assertEquals("binding-B", stored().boundFingerprint());
    }

    @Test
    @DisplayName("a legacy authorization-code grant with no refresh token and no binding asks to be linked again, without claiming an expiry")
    void legacyGrantWithoutARefreshTokenIsRelinkedNotReportedExpired() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        // Stored before tokens were bound: no binding, and its access token still has
        // an hour left. It cannot be served (nothing says which credential obtained
        // it), nor bound to the current credential, nor renewed under it.
        seedUsableGrant("legacy-access", null, null);

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.GRANT_UNUSABLE, refused.getReason());
        assertTrue(refused.getMessage().contains("not bound to the client credential"), refused.getMessage());
        assertFalse(refused.getMessage().contains("expired access token"), "the access token had not expired: " + refused.getMessage());
        assertEquals(ConnectionGrant.Status.REFRESH_FAILED, stored().getStatus(), "marked for re-linking, as the docs' cutover check says");
        assertNull(stored().boundFingerprint(), "never bound to a credential its token may not have come from");
        verify(tokenClient, never()).refresh(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("a claimant whose lease is taken over while it resolves the client credential sends no refresh token")
    void claimLostBeforeTheRequestSendsNothing() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        // doAnswer, not when(...): calling the stubbed method inside when() would run
        // the answer from setUp, which calls other methods of the same mock.
        doAnswer(i -> {
            // The vault read stalls past the lease; another replica claims meanwhile and
            // will present the same refresh token.
            grantStore.takeOverClaim(TENANT, CONNECTION, PRINCIPAL, "successor", Duration.ofMinutes(1));
            return new SecretResolver.BoundValue("client-secret-value", "binding-A");
        }).when(secretResolver).resolveWithBinding(anyString(), any(), any());
        ConnectionGrant beforeRequest = stored();

        var refused = assertThrows(ConnectionException.class, () -> service.accessToken(connection, PRINCIPAL));

        assertEquals(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, refused.getReason());
        verify(tokenClient, never()).refresh(any(), anyString(), anyString());
        ConnectionGrant after = stored();
        assertEquals("successor", after.getRefreshInProgress(), "the successor's claim stays");
        assertEquals(ConnectionGrant.Status.ACTIVE, after.getStatus(), "a lost claim is not a provider rejection");
        assertEquals(beforeRequest.getEncryptedRefreshToken(), after.getEncryptedRefreshToken());
    }

    @Test
    @DisplayName("a claimant whose lease ran out with nobody claiming renews it and refreshes")
    void expiredLeaseNobodyTookIsRenewedBeforeTheRequest() {
        var connection = connection(AuthType.OAUTH2_AUTHORIZATION_CODE);
        seedUsableGrant("old-access", "old-refresh", null);
        doAnswer(i -> {
            grantStore.expireLease(TENANT, CONNECTION, PRINCIPAL);
            return new SecretResolver.BoundValue("client-secret-value", "binding-A");
        }).when(secretResolver).resolveWithBinding(anyString(), any(), any());
        when(tokenClient.refresh(any(), anyString(), anyString())).thenAnswer(i -> {
            // At the moment of the request the lease is live again: nobody can claim.
            ConnectionGrant during = stored();
            assertTrue(during.getRefreshLeaseExpiresAt().isAfter(Instant.now().plusSeconds(50)), "renewed before the request");
            return token("new-access", "rotated-refresh");
        });

        assertEquals("new-access", service.accessToken(connection, PRINCIPAL));
        assertEquals("sealed#rotated-refresh", stored().getEncryptedRefreshToken());
    }
}
