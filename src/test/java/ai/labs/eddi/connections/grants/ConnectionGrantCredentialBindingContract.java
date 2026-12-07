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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link IConnectionGrantStore} must do with a grant's credential
 * binding (#1179), run against MongoDB and PostgreSQL by the store ITs and
 * against the in-memory double by a unit test, so the three cannot drift apart.
 * Starts from an empty store.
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

        assertTrue(grants().completeRefresh(grant("b", "v1:binding-b"), stored().getVersion()));
        assertEquals("v1:binding-b", stored().getCredentialBinding());

        assertTrue(grants().completeRefresh(grant("c", null), stored().getVersion()));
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

        assertTrue(grants().completeRefresh(olderWriter, stored().getVersion()));

        assertNull(stored().boundFingerprint(), "a binding written with other tokens must not vouch for these");
    }
}
