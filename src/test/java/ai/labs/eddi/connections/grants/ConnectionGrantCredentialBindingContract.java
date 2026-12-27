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
import java.util.Arrays;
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

        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));
        assertTrue(grants().completeRefresh(grant("b", "v1:binding-b"), stored().getVersion(), "iv-a", "claim-1"));
        assertEquals("v1:binding-b", stored().getCredentialBinding());

        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-2", LEASE));
        assertTrue(grants().completeRefresh(grant("c", null), stored().getVersion(), "iv-b", "claim-2"));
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

        assertTrue(grants().updateSealedTokens(resealed, stored().getVersion(), stored().getAccessTokenIv()));

        ConnectionGrant after = stored();
        assertEquals("dek-2", after.getDekId());
        assertEquals("v1:binding-a", after.boundFingerprint());
    }

    @Test
    @DisplayName("a re-seal computed from a grant that was disconnected and linked again does not land on the new link")
    default void resealDoesNotLandOnAnotherLink() {
        grants().upsert(grant("a", "v1:binding-a"));
        long read = stored().getVersion();
        String readIv = stored().getAccessTokenIv();
        assertTrue(grants().delete(TENANT, CONNECTION, PRINCIPAL));
        grants().upsert(grant("b", "v1:binding-b"));
        assertEquals(read, stored().getVersion(), "a new link starts at the version the old one had");
        ConnectionGrant resealed = grant("a-resealed", null);
        resealed.setDekId("dek-2");
        resealed.bindTo("v1:binding-a");

        assertFalse(grants().updateSealedTokens(resealed, read, readIv));

        assertEquals("iv-b", stored().getAccessTokenIv(), "the new link keeps its own tokens");
        assertEquals("v1:binding-b", stored().getCredentialBinding());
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
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));

        assertTrue(grants().completeRefresh(olderWriter, stored().getVersion(), "iv-a", "claim-1"));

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

    /** Keeps an answer with a lease that has expired by the time this returns. */
    private void keepAndLetExpire(ConnectionGrant answer, long version, String claimId) {
        assertTrue(grants().storeRefreshedHoldingClaim(answer, version, claimId, Duration.ofMillis(1)));
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Every field a refresh write can change, for comparing a row before and after.
     */
    private static List<Object> refreshState(ConnectionGrant grant) {
        return Arrays.asList(grant.getVersion(), grant.getAccessTokenIv(), grant.getEncryptedRefreshToken(), grant.getDekId(),
                grant.getCredentialBinding(), grant.statusName(), grant.getRefreshInProgress(), grant.getRefreshLeaseExpiresAt());
    }

    @Test
    @DisplayName("taking the claim advances the version: it is the claim generation")
    default void claimAdvancesTheVersion() {
        grants().upsert(grant("a", null));
        long before = stored().getVersion();

        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));

        assertEquals(before + 1, stored().getVersion());
    }

    @Test
    @DisplayName("completing a refresh releases the completing claim")
    default void completionReleasesItsOwnClaim() {
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));

        assertTrue(grants().completeRefresh(grant("b", "v1:binding-b"), stored().getVersion(), "iv-a", "claim-1"));

        assertNull(stored().getRefreshInProgress());
        assertNull(stored().getRefreshLeaseExpiresAt());
    }

    @Test
    @DisplayName("the provider's answer is stored at once, holding the claim and renewing its lease; the bind then releases it")
    default void answerIsStoredHoldingTheClaim() {
        grants().upsert(grant("a", "v1:binding-a"));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", Duration.ofSeconds(2)));
        long read = stored().getVersion();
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
        assertTrue(grants().completeRefresh(bound, read + 1, "iv-b", "claim-1"));
        assertEquals("v1:binding-b", stored().boundFingerprint());
        assertNull(stored().getRefreshInProgress());
    }

    @Test
    @DisplayName("a keep whose lease ran out with nobody claiming still lands, and renews the lease")
    default void keepWithAnExpiredLeaseNobodyTookLands() {
        grants().upsert(grant("a", null));
        claimAndLetExpire("claim-1");
        long read = stored().getVersion();

        assertTrue(grants().storeRefreshedHoldingClaim(grant("b", null), read, "claim-1", LEASE));

        assertEquals("iv-b", stored().getAccessTokenIv());
        assertEquals("claim-1", stored().getRefreshInProgress());
        assertTrue(stored().getRefreshLeaseExpiresAt().isAfter(Instant.now().plusSeconds(30)), "the lease was renewed");
    }

    @Test
    @DisplayName("a bind whose lease ran out writes nothing, even with nobody else claiming")
    default void completionWithAnExpiredLeaseWritesNothing() {
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));
        long read = stored().getVersion();
        keepAndLetExpire(grant("b", null), read, "claim-1");
        List<Object> before = refreshState(stored());
        ConnectionGrant bound = grant("b", null);
        bound.bindTo("v1:binding-b");

        assertFalse(grants().completeRefresh(bound, read + 1, "iv-b", "claim-1"));

        assertEquals(before, refreshState(stored()), "the kept pair stays unbound and the claim's lease is not touched");
    }

    @Test
    @DisplayName("a former claimant's bind after a successor claimed writes nothing, and the successor's answer lands over the kept pair")
    default void formerClaimantsBindCannotDisplaceTheSuccessorsAnswer() {
        // The interleaving the claim generation exists for: A keeps the provider's
        // answer, stalls past its lease, B claims and starts refreshing the pair A
        // kept, A's bind comes in, and then B's answer.
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-A", LEASE));
        long readA = stored().getVersion();
        keepAndLetExpire(grant("kept-by-A", null), readA, "claim-A");
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-B", LEASE), "the expired lease is taken over");
        ConnectionGrant readB = stored();
        assertEquals("iv-kept-by-A", readB.getAccessTokenIv(), "B refreshes with the refresh token A kept");
        List<Object> afterBsClaim = refreshState(readB);
        ConnectionGrant boundByA = grant("kept-by-A", null);
        boundByA.bindTo("v1:binding-a");

        assertFalse(grants().completeRefresh(boundByA, readA + 1, "iv-kept-by-A", "claim-A"),
                "A no longer holds the claim: its bind must not land");
        assertEquals(afterBsClaim, refreshState(stored()), "nothing of the row moved, the version and B's lease included");

        assertTrue(grants().storeRefreshedHoldingClaim(grant("rotated-for-B", null), readB.getVersion(), "claim-B", LEASE),
                "B's answer, the token the provider rotated to, is stored");
        assertEquals("iv-rotated-for-B", stored().getAccessTokenIv());
        ConnectionGrant boundByB = grant("rotated-for-B", null);
        boundByB.bindTo("v1:binding-b");
        assertTrue(grants().completeRefresh(boundByB, readB.getVersion() + 1, "iv-rotated-for-B", "claim-B"));
        assertEquals("v1:binding-b", stored().boundFingerprint());
        assertNull(stored().getRefreshInProgress());
    }

    @Test
    @DisplayName("a former claimant's answer, its REFRESH_FAILED mark and its release after a successor claimed all leave the row alone")
    default void formerClaimantWritesNothingAfterTakeover() {
        grants().upsert(grant("a", null));
        claimAndLetExpire("claim-late");
        ConnectionGrant readLate = stored();
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-successor", LEASE), "the expired lease is taken over");
        List<Object> afterTakeover = refreshState(stored());

        assertFalse(grants().storeRefreshedHoldingClaim(grant("late", null), readLate.getVersion(), "claim-late", LEASE));
        ConnectionGrant mark = stored();
        mark.setStatus(ConnectionGrant.Status.REFRESH_FAILED);
        assertFalse(grants().completeRefresh(mark, mark.getVersion(), mark.getAccessTokenIv(), "claim-late"),
                "not even at the successor's version: the claim is not the late claimant's");
        grants().releaseRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-late");

        assertEquals(afterTakeover, refreshState(stored()));
        assertFalse(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-third", LEASE),
                "so no third claimant refreshes while the successor is in flight");
    }

    @Test
    @DisplayName("a bind after a DEK re-seal writes nothing: it would put the pre-re-seal ciphertext back")
    default void completionAfterAResealWritesNothing() {
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));
        long read = stored().getVersion();
        assertTrue(grants().storeRefreshedHoldingClaim(grant("b", null), read, "claim-1", LEASE));
        ConnectionGrant resealed = grant("b-resealed", null);
        resealed.setDekId("dek-2");
        assertTrue(grants().updateSealedTokens(resealed, read + 1, stored().getAccessTokenIv()), "the sweep moves the kept pair to the new DEK");
        ConnectionGrant bound = grant("b", null);
        bound.bindTo("v1:binding-b");

        assertFalse(grants().completeRefresh(bound, read + 1, "iv-b", "claim-1"));

        assertEquals("dek-2", stored().getDekId());
        assertEquals("iv-b-resealed", stored().getAccessTokenIv());
    }

    @Test
    @DisplayName("an answer is not stored over a row that moved on since it was read")
    default void answerIsVersionGuarded() {
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", LEASE));
        long read = stored().getVersion();
        // The account linked again meanwhile: a new row, and no claim.
        grants().upsert(grant("relinked", null));

        assertFalse(grants().storeRefreshedHoldingClaim(grant("b", null), read, "claim-1", LEASE));
        assertFalse(grants().completeRefresh(grant("b", null), read, "iv-a", "claim-1"));
        assertEquals("iv-relinked", stored().getAccessTokenIv());
    }

    @Test
    @DisplayName("the claimant renews its lease before the token request, and only while the claim is its own; the version stays")
    default void renewalIsFencedByTheClaim() {
        grants().upsert(grant("a", null));
        claimAndLetExpire("claim-1");
        long read = stored().getVersion();

        assertTrue(grants().renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, "claim-1", read, LEASE),
                "a lease that ran out with nobody claiming is still this claim");
        assertEquals(read, stored().getVersion(), "a renewal changes no token, so it does not advance the version");
        assertTrue(stored().getRefreshLeaseExpiresAt().isAfter(Instant.now().plusSeconds(30)), "the lease now outlasts the request");
        assertFalse(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-2", LEASE), "so nobody can claim during it");
        assertFalse(grants().renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, "claim-1", read - 1, LEASE), "not at another version");
    }

    @Test
    @DisplayName("a former claimant cannot renew a lease a successor took over")
    default void renewalAfterTakeoverMisses() {
        grants().upsert(grant("a", null));
        claimAndLetExpire("claim-late");
        long readLate = stored().getVersion();
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-successor", LEASE));
        List<Object> afterTakeover = refreshState(stored());

        assertFalse(grants().renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, "claim-late", readLate, LEASE));
        assertFalse(grants().renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, "claim-late", stored().getVersion(), LEASE),
                "not even at the successor's version");

        assertEquals(afterTakeover, refreshState(stored()));
    }

    @Test
    @DisplayName("a claimant deletes the row it kept while the claim is its own, and never once a successor claimed")
    default void claimedDeleteIsFencedByTheClaimTheVersionAndTheToken() {
        grants().upsert(grant("a", null));
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-A", LEASE));
        long readA = stored().getVersion();
        keepAndLetExpire(grant("kept-by-A", null), readA, "claim-A");
        assertTrue(grants().claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-B", LEASE), "a successor takes the expired lease over");
        List<Object> afterTakeover = refreshState(stored());

        assertFalse(grants().deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, "claim-A", readA + 1, "iv-kept-by-A"),
                "the row still holds A's token, but it is B's to refresh");
        assertEquals(afterTakeover, refreshState(stored()));

        long readB = stored().getVersion();
        assertFalse(grants().deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, "claim-B", readB, "iv-other"), "not another token");
        assertFalse(grants().deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, "claim-B", readB - 1, "iv-kept-by-A"), "not another version");
        assertFalse(grants().deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, "claim-B", readB, null), "a null IV names nothing");
        assertTrue(grants().deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, "claim-B", readB, "iv-kept-by-A"));
        assertTrue(grants().find(TENANT, CONNECTION, PRINCIPAL).isEmpty());
    }
}
