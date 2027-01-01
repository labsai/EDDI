/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code updateSealedTokens} contract, exercised against
 * {@link InMemoryConnectionGrantStore}.
 * <p>
 * This is a test OF THE DOUBLE, deliberately.
 * {@code ConnectionGrantResealerTest} proves the resealer respects a lost
 * guard, a concurrent refresh and a live lease — but every one of those proofs
 * is only as good as the double's conditional write. Delete the version from
 * the double's condition and the resealer suite still passes while asserting
 * nothing, which is precisely the failure mode this round exists to close.
 * <p>
 * The double is faithful on this method: both real stores issue a single
 * conditional write whose predicate includes {@code version = expectedVersion}
 * and whose assignment list is the five ciphertext columns and nothing else —
 * no version bump, no {@code updatedAt}, no lease column. Mongo reports the
 * outcome as {@code matchedCount == 1} and Postgres as
 * {@code executeUpdate() == 1}; the double returns the same boolean from the
 * same predicate.
 */
class ConnectionGrantStoreCasTest {

    private static final String TENANT = "acme";
    private static final String CONNECTION = "jira";
    private static final String PRINCIPAL = "alice";

    private InMemoryConnectionGrantStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryConnectionGrantStore();
    }

    private static ConnectionGrant grant(String dekId, String suffix) {
        var grant = new ConnectionGrant();
        grant.setTenantId(TENANT);
        grant.setConnectionName(CONNECTION);
        grant.setPrincipal(PRINCIPAL);
        grant.setEncryptedAccessToken(dekId + ":access-" + suffix);
        grant.setAccessTokenIv("iv-" + dekId);
        grant.setEncryptedRefreshToken(dekId + ":refresh-" + suffix);
        grant.setRefreshTokenIv("iv-" + dekId);
        grant.setDekId(dekId);
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grant.setExpiresAt(Instant.now().plusSeconds(3600));
        return grant;
    }

    private ConnectionGrant stored() {
        return store.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
    }

    @Test
    @DisplayName("a re-seal at the version the row was read at lands")
    void writesAtTheObservedVersion() {
        store.upsert(grant("gen-1", "original"));
        long observed = stored().getVersion();

        assertTrue(store.updateSealedTokens(grant("gen-2", "resealed"), observed, "iv-gen-1"),
                "a re-seal that lost nothing must report that it landed");

        var after = stored();
        assertEquals("gen-2:access-resealed", after.getEncryptedAccessToken());
        assertEquals("gen-2:refresh-resealed", after.getEncryptedRefreshToken());
        assertEquals("iv-gen-2", after.getRefreshTokenIv(), "the IV must travel with the ciphertext or the row cannot be opened");
        assertEquals("gen-2", after.getDekId(), "without the new dekId the next read opens the row with the wrong generation");
    }

    @Test
    @DisplayName("a re-seal at a stale version does not land, and the newer write survives untouched")
    void refusesAStaleVersion() {
        store.upsert(grant("gen-1", "original"));
        long observed = stored().getVersion();
        // A refresh completes between the sweep's read and its write. It sealed with
        // the active generation and holds the token the provider just issued.
        store.upsert(grant("gen-2", "refreshed"));

        assertFalse(store.updateSealedTokens(grant("gen-2", "resealed"), observed, "iv-gen-1"),
                "the guard must report the loss rather than forcing through");

        var after = stored();
        assertEquals("gen-2:refresh-refreshed", after.getEncryptedRefreshToken(),
                "forcing the stale write through would hand back the refresh token the provider has already rotated away, logging the user out");
        assertEquals("gen-2:access-refreshed", after.getEncryptedAccessToken());
    }

    @Test
    @DisplayName("a re-seal computed from a grant that was disconnected and linked again does not land on the new link")
    void refusesAnotherLinkAtTheSameVersion() {
        store.upsert(grant("gen-1", "original"));
        long observed = stored().getVersion();
        // The user disconnects and links the account again while the re-seal is
        // between its read and its write. The new row starts at the same version.
        assertTrue(store.delete(TENANT, CONNECTION, PRINCIPAL));
        store.upsert(grant("gen-5", "relinked"));
        assertEquals(observed, stored().getVersion(), "the version alone cannot tell the two links apart");

        assertFalse(store.updateSealedTokens(grant("gen-2", "resealed"), observed, "iv-gen-1"));

        assertEquals("gen-5:access-relinked", stored().getEncryptedAccessToken(), "the new link keeps its own tokens");
        assertEquals("gen-5", stored().getDekId());
    }

    @Test
    @DisplayName("a re-seal leaves the version alone, so a refresh holding it does not lose its CAS")
    void doesNotBumpTheVersion() {
        store.upsert(grant("gen-1", "original"));
        long observed = stored().getVersion();

        assertTrue(store.updateSealedTokens(grant("gen-2", "resealed"), observed, "iv-gen-1"));

        assertEquals(observed, stored().getVersion(),
                "a re-seal is invisible to anyone holding a version; bumping it would fail a refresh that had nothing wrong with it");
        // Proved by consequence as well as by reading the field: the same version is
        // still spendable afterwards.
        assertTrue(store.updateSealedTokens(grant("gen-3", "again"), observed, "iv-gen-2"),
                "the version the caller still holds must still be the live one");
    }

    @Test
    @DisplayName("a re-seal neither takes nor clears a refresh lease it does not own")
    void doesNotDisturbTheRefreshLease() {
        store.upsert(grant("gen-1", "original"));
        assertTrue(store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, "another-replica", Duration.ofSeconds(60)),
                "the lease must start out held by somebody");

        assertTrue(store.updateSealedTokens(grant("gen-2", "resealed"), stored().getVersion(), "iv-gen-1"));

        var after = stored();
        assertEquals("another-replica", after.getRefreshInProgress(),
                "clearing the claim would reopen the double-refresh window the lease exists to close");
        assertNotNull(after.getRefreshLeaseExpiresAt(), "and dropping the expiry would leave a claim nothing can ever free");
        assertEquals("gen-2:access-resealed", after.getEncryptedAccessToken(), "the re-seal itself must still have happened");
    }

    @Test
    @DisplayName("a re-seal of a grant that is not there creates nothing")
    void doesNotUpsert() {
        // Disconnect, or the whole connection deleted, mid-sweep. An upsert here would
        // resurrect a grant the user revoked — tokens outliving the consent.
        assertFalse(store.updateSealedTokens(grant("gen-2", "resealed"), 1L, "iv-gen-1"));

        assertTrue(store.find(TENANT, CONNECTION, PRINCIPAL).isEmpty(), "a conditional write must not be an upsert");
    }

    @Test
    @DisplayName("claimRefresh refuses an absent or non-positive lease before touching the grant, as both real stores do")
    void claimRefreshValidatesTheLeaseFirst() {
        store.upsert(grant("gen-1", "original"));

        for (Duration lease : Arrays.asList(null, Duration.ZERO, Duration.ofSeconds(-1))) {
            assertThrows(IllegalArgumentException.class, () -> store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, "replica-a", lease),
                    "lease " + lease);
            // Refused before the lookup, not only for a grant that happens to exist.
            assertThrows(IllegalArgumentException.class, () -> store.claimRefresh(TENANT, CONNECTION, "nobody", "replica-a", lease),
                    "lease " + lease + " for an absent grant");
        }

        var after = stored();
        assertNull(after.getRefreshInProgress(), "a refused claim must leave no claimant behind");
        assertNull(after.getRefreshLeaseExpiresAt(), "and no lease");
        assertTrue(store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, "replica-b", Duration.ofSeconds(30)),
                "the grant is still claimable, which a leaked claim without an expiry would have prevented");
    }

    @Test
    @DisplayName("deleteIfSealedWith removes the write it names and spares a later write under the same key")
    void deleteIfSealedWithSparesALaterWrite() {
        store.upsert(grant("gen-1", "first-link"));
        store.upsert(grant("gen-2", "second-link"));

        assertFalse(store.deleteIfSealedWith(TENANT, CONNECTION, PRINCIPAL, "iv-gen-1"),
                "a callback taking back the first link must not remove the second one that replaced it");
        assertEquals("gen-2:access-second-link", stored().getEncryptedAccessToken());
        assertFalse(store.deleteIfSealedWith(TENANT, CONNECTION, PRINCIPAL, null), "a null IV names no write");

        assertTrue(store.deleteIfSealedWith(TENANT, CONNECTION, PRINCIPAL, "iv-gen-2"));
        assertTrue(store.find(TENANT, CONNECTION, PRINCIPAL).isEmpty());
    }
}
