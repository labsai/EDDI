/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.ISecretProvider.SecretProviderException;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.persistence.PersistenceException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HealthRefHasherTest {

    @SuppressWarnings("unchecked")
    private static Instance<ISecretProvider> instance(ISecretProvider provider) {
        Instance<ISecretProvider> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(provider != null);
        when(instance.get()).thenReturn(provider);
        return instance;
    }

    @SuppressWarnings("unchecked")
    private static Instance<ISecretPersistence> persistence(ISecretPersistence persistence) {
        Instance<ISecretPersistence> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(persistence != null);
        when(instance.get()).thenReturn(persistence);
        return instance;
    }

    private static ISecretProvider pinning(byte[] pinned) throws SecretProviderException {
        ISecretProvider provider = mock(ISecretProvider.class);
        when(provider.isAvailable()).thenReturn(true);
        when(provider.pinSystemValue(eq(HealthRefHasher.SALT_NAME), anyString())).thenReturn(Base64.getEncoder().encodeToString(pinned));
        return provider;
    }

    @Test
    @DisplayName("the salt is the vault's sealed system value: the pinned one is used, whatever this node proposed, and read once")
    void saltIsPinnedInTheVault() throws Exception {
        byte[] pinned = new byte[HealthRefHasher.SALT_LENGTH];
        pinned[0] = 7;
        ISecretProvider provider = pinning(pinned);
        HealthRefHasher hasher = new HealthRefHasher(instance(provider), persistence(null));

        String hash = hasher.hash("orderId", "A-1");

        assertEquals(HealthRefHasher.withSalt(pinned).hash("orderId", "A-1"), hash, "hashed under the pinned salt, not the candidate");
        hasher.hash("orderId", "A-2");
        verify(provider, times(1)).pinSystemValue(eq(HealthRefHasher.SALT_NAME), anyString());
    }

    @Test
    @DisplayName("once the sealed salt is pinned, the unsealed salt of earlier builds is deleted from the vault metadata, and not again within the sweep interval")
    void legacySaltDeletedOnceAfterThePin() throws Exception {
        ISecretPersistence store = mock(ISecretPersistence.class);
        HealthRefHasher hasher = new HealthRefHasher(instance(pinning(new byte[HealthRefHasher.SALT_LENGTH])), persistence(store));

        assertNotNull(hasher.hash("orderId", "A-1"));
        assertNotNull(hasher.hash("orderId", "A-2"));

        verify(store, times(1)).deleteMetaValue("health-ref-salt");
        verify(store, never()).deleteMetaValue(startsWith("system-value:"));
    }

    @Test
    @DisplayName("a legacy row written again by an earlier build's replica is deleted at the next sweep")
    void legacySaltRowRecreatedIsDeletedAgain() throws Exception {
        ISecretPersistence store = mock(ISecretPersistence.class);
        HealthRefHasher hasher = new HealthRefHasher(instance(pinning(new byte[HealthRefHasher.SALT_LENGTH])), persistence(store));

        assertNotNull(hasher.hash("orderId", "A-1"));
        verify(store, times(1)).deleteMetaValue("health-ref-salt");

        hasher.lastLegacySweep = System.currentTimeMillis() - HealthRefHasher.LEGACY_SWEEP_INTERVAL_MS - 1;
        assertNotNull(hasher.hash("orderId", "A-2"));
        verify(store, times(2)).deleteMetaValue("health-ref-salt");

        assertNotNull(hasher.hash("orderId", "A-3"));
        verify(store, times(2)).deleteMetaValue("health-ref-salt");
    }

    @Test
    @DisplayName("a failing delete of the old salt, or no metadata store, never stops hashing")
    void legacySaltDeleteFailureKeepsHashing() throws Exception {
        byte[] pinned = new byte[HealthRefHasher.SALT_LENGTH];
        pinned[1] = 3;
        String expected = HealthRefHasher.withSalt(pinned).hash("orderId", "A-1");

        ISecretPersistence failing = mock(ISecretPersistence.class);
        doThrow(new PersistenceException("down")).when(failing).deleteMetaValue(anyString());
        HealthRefHasher hasher = new HealthRefHasher(instance(pinning(pinned)), persistence(failing));
        assertEquals(expected, hasher.hash("orderId", "A-1"));
        assertEquals(expected, hasher.hash("orderId", "A-1"), "the salt stays in use after the failed delete");

        assertEquals(expected, new HealthRefHasher(instance(pinning(pinned)), persistence(null)).hash("orderId", "A-1"));
    }

    @Test
    @DisplayName("without a sealed salt the old salt is left alone")
    void legacySaltKeptWithoutAPin() throws Exception {
        ISecretPersistence store = mock(ISecretPersistence.class);
        ISecretProvider failing = mock(ISecretProvider.class);
        when(failing.isAvailable()).thenReturn(true);
        when(failing.pinSystemValue(anyString(), anyString())).thenThrow(new SecretProviderException("down"));

        assertNull(new HealthRefHasher(instance(failing), persistence(store)).hash("orderId", "A-1"));

        verify(store, never()).deleteMetaValue(anyString());
    }

    @Test
    @DisplayName("fails closed: no vault, a vault that is not available, or a failing pin hash nothing")
    void failsClosed() throws Exception {
        assertNull(new HealthRefHasher(instance(null), persistence(null)).hash("orderId", "A-1"));

        ISecretProvider sealed = mock(ISecretProvider.class);
        when(sealed.isAvailable()).thenReturn(false);
        assertNull(new HealthRefHasher(instance(sealed), persistence(null)).hash("orderId", "A-1"));
        verify(sealed, never()).pinSystemValue(anyString(), anyString());

        ISecretProvider failing = mock(ISecretProvider.class);
        when(failing.isAvailable()).thenReturn(true);
        when(failing.pinSystemValue(anyString(), anyString())).thenThrow(new SecretProviderException("down"));
        assertNull(new HealthRefHasher(instance(failing), persistence(null)).hash("orderId", "A-1"));
    }

    @Test
    @DisplayName("a fixed salt hashes deterministically")
    void fixedSalt() {
        assertNotNull(HealthRefHasher.withSalt(new byte[32]).hash("orderId", "A-1"));
        assertEquals(HealthRefHasher.withSalt(new byte[32]).hash("orderId", "A-1"), HealthRefHasher.withSalt(new byte[32]).hash("orderId", "A-1"));
    }
}
