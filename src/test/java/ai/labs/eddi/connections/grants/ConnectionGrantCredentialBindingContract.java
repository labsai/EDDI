/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link IConnectionGrantStore} must do with a grant's credential
 * binding, and with the claim that fences a refresh's writes (#1179), run
 * against MongoDB and PostgreSQL by the store ITs and against the in-memory
 * double by a unit test, so the three cannot drift apart. Starts from an empty
 * store.
 */
public interface ConnectionGrantCredentialBindingContract {

    String TENANT = "binding-tenant";
    String CONNECTION = "crm";
    String PRINCIPAL = "service";

    IConnectionGrantStore grants();

    static ConnectionGrant grant(String accessToken, String binding) {
        var grant = new ConnectionGrant();
        grant.setTenantId(TENANT);
        grant.setConnectionName(CONNECTION);
        grant.setPrincipal(PRINCIPAL);
        grant.setEncryptedAccessToken("cipher-" + accessToken);
        grant.setAccessTokenIv("iv-" + accessToken);
        grant.setEncryptedRefreshToken("cipher-refresh-" + accessToken);
        grant.setRefreshTokenIv("iv-refresh-" + accessToken);
        grant.setDekId("dek-1");
        grant.setExpiresAt(Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MILLIS));
        grant.setLastRefreshAt(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        grant.setScopes(List.of("read"));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grant.setCredentialBinding(binding);
        return grant;
    }

    private ConnectionGrant stored() {
        return grants().find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
    }

    @Test
    @DisplayName("upsert stores the credential binding and find reads it back")
    default void upsertRoundTripsTheBinding() {
        grants().upsert(grant("a", "v1:binding-a"));

        assertEquals("v1:binding-a", stored().getCredentialBinding());
    }

    @Test
    @DisplayName("an unbound grant reads back unbound")
    default void unboundGrantReadsBackUnbound() {
        grants().upsert(grant("a", null));

        assertNull(stored().getCredentialBinding());
    }

    @Test
    @DisplayName("upsert replaces the binding, also with none: a re-consent does not inherit the old one")
    default void upsertReplacesTheBinding() {
        grants().upsert(grant("a", "v1:binding-a"));
        grants().upsert(grant("b", null));

        assertNull(stored().getCredentialBinding());
    }

    @Test
    @DisplayName("completeRefresh writes the binding of the tokens it stores, and clears it for an unbound refresh")
    default void completeRefreshWritesTheBinding() {
        grants().upsert(grant("a", "v1:binding-a"));

        assertTrue(grants().completeRefresh(grant("b", "v1:binding-b"), stored().getVersion(), "claim-1"));
        assertEquals("v1:binding-b", stored().getCredentialBinding());

        assertTrue(grants().completeRefresh(grant("c", null), stored().getVersion(), "claim-1"));
        assertNull(stored().getCredentialBinding());
    }

    @Test
    @DisplayName("a re-seal under a new DEK writes the binding re-tied to the re-sealed token: it changes the key, not the credential")
    default void resealCarriesTheBinding() {
        ConnectionGrant original = grant("a", null);
        original.bindTo("v1:binding-a");
        grants().upsert(original);
        ConnectionGrant resealed = grant("a-resealed", null);
        resealed.setDekId("dek-2");
        resealed.bindTo(stored().boundFingerprint());

        assertTrue(grants().updateSealedTokens(resealed, stored().getVersion()));

        ConnectionGrant after = stored();
        assertEquals("dek-2", after.getDekId());
        assertEquals("v1:binding-a", after.boundFingerprint());
    }

    @Test
    @DisplayName("tokens replaced by a writer that leaves the binding as it was read as unbound")
    default void tokensReplacedWithoutTheBindingReadAsUnbound() {
        ConnectionGrant original = grant("a", null);
        original.bindTo("v1:binding-a");
        grants().upsert(original);
        // What a node of an earlier version writes on a refresh: new tokens, and the
        // binding it never knew about carried over unchanged.
        ConnectionGrant olderWriter = grant("b", stored().getCredentialBinding());

        assertTrue(grants().completeRefresh(olderWriter, stored().getVersion(), "claim-1"));

        assertNull(stored().boundFingerprint(), "a binding written with other tokens must not vouch for these");
    }

    // ── the refresh claim fences its own writes (#1179) ──

    Duration LEASE = Duration.ofSeconds(60);

    /** Claims with a lease that has expired by the time this returns. */
    private void claimAndLetExpire(String claimId) {
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, claimId, Duration.ofMillis(1)));
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("completing a refresh releases the completing claim")
    default void completionReleasesItsOwnClaim() {
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));

        assertTrue(grants().completeRefresh(grant("b", "v1:binding-b"), stored().getVersion(), "claim-1"));

        assertNull(stored().getRefreshInProgress());
        assertNull(stored().getRefreshLeaseExpiresAt());
    }

    @Test
    @DisplayName("a claimant whose lease expired completes late: its tokens land, the successor's claim stays")
    default void lateCompletionLeavesTheSuccessorsClaim() {
        grants().upsert(grant("a", null));
        long read = stored().getVersion();
        claimAndLetExpire("claim-late");
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-successor", LEASE), "the expired lease is taken over");
        Instant successorLease = stored().getRefreshLeaseExpiresAt();

        assertTrue(grants().completeRefresh(grant("late", null), read, "claim-late"),
                "the newest tokens the provider issued are kept: the stored refresh token may already be retired");

        ConnectionGrant after = stored();
        assertEquals("iv-late", after.getAccessTokenIv());
        assertEquals("claim-successor", after.getRefreshInProgress(), "a late completion must not clear the successor's claim");
        assertEquals(successorLease, after.getRefreshLeaseExpiresAt());
        assertFalse(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-third", LEASE),
                "so no third claimant refreshes while the successor is in flight");
        grants().releaseRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-late");
        assertEquals("claim-successor", stored().getRefreshInProgress(), "nor does its release");
    }

    @Test
    @DisplayName("the provider's answer is stored at once, holding the claim and renewing its lease; the bind then releases it")
    default void answerIsStoredHoldingTheClaim() {
        grants().upsert(grant("a", "v1:binding-a"));
        long read = stored().getVersion();
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", Duration.ofSeconds(2)));
        Instant firstLease = stored().getRefreshLeaseExpiresAt();

        assertTrue(grants().storeRefreshedHoldingClaim(grant("b", null), read, "claim-1", LEASE));

        ConnectionGrant held = stored();
        assertEquals("iv-b", held.getAccessTokenIv(), "the new refresh token is what a successor would read");
        assertNull(held.boundFingerprint(), "unbound until the credential is confirmed");
        assertEquals(read + 1, held.getVersion());
        assertEquals("claim-1", held.getRefreshInProgress(), "the claim is still held, so waiters keep waiting");
        assertTrue(held.getRefreshLeaseExpiresAt().isAfter(firstLease), "and its lease was renewed");
        assertFalse(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-2", LEASE));

        ConnectionGrant bound = grant("b", null);
        bound.bindTo("v1:binding-b");
        assertTrue(grants().completeRefresh(bound, read + 1, "claim-1"));
        assertEquals("v1:binding-b", stored().boundFingerprint());
        assertNull(stored().getRefreshInProgress());
    }

    @Test
    @DisplayName("an answer stored after the lease was taken over keeps the successor's claim and lease as they are")
    default void answerStoredUnderASuccessorsClaimLeavesIt() {
        grants().upsert(grant("a", null));
        long read = stored().getVersion();
        claimAndLetExpire("claim-late");
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-successor", LEASE));
        Instant successorLease = stored().getRefreshLeaseExpiresAt();

        assertTrue(grants().storeRefreshedHoldingClaim(grant("late", null), read, "claim-late", LEASE));

        assertEquals("iv-late", stored().getAccessTokenIv());
        assertEquals("claim-successor", stored().getRefreshInProgress());
        assertEquals(successorLease, stored().getRefreshLeaseExpiresAt(), "only the claim's own lease is renewed");
    }

    @Test
    @DisplayName("an answer is not stored over a row that moved on since it was read")
    default void answerIsVersionGuarded() {
        grants().upsert(grant("a", null));
        long read = stored().getVersion();
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));
        assertTrue(grants().completeRefresh(grant("other", null), read, "claim-other"));

        assertFalse(grants().storeRefreshedHoldingClaim(grant("b", null), read, "claim-1", LEASE));
        assertFalse(grants().completeRefresh(grant("b", null), read, "claim-1"));
        assertEquals("iv-other", stored().getAccessTokenIv());
        assertEquals("claim-1", stored().getRefreshInProgress(), "a write by another claim id left this claim alone");
    }
}
