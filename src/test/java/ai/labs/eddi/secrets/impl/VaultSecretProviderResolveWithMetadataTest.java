/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.impl;

import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.crypto.VaultSaltManager;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link VaultSecretProvider#resolveWithMetadata}: the value and the metadata
 * of one stored record, read once (#1179). Real crypto over the stateful
 * in-memory store, whose {@code afterNextFind} hook lands a concurrent write
 * exactly between the read and everything after it.
 */
class VaultSecretProviderResolveWithMetadataTest {

    private static final String MASTER_KEY = "test-master-key-12345678901234";
    private static final byte[] FIXED_SALT = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    private static final SecretReference REF = new SecretReference("acme", "crm-client-secret");
    private static final String AGENT_A = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AGENT_B = "bbbbbbbbbbbbbbbbbbbbbbbb";

    private InMemorySecretPersistence persistence;
    private VaultSecretProvider provider;

    @BeforeEach
    void setUp() {
        persistence = new InMemorySecretPersistence();
        VaultSaltManager saltManager = mock(VaultSaltManager.class);
        when(saltManager.getSalt()).thenReturn(FIXED_SALT);
        when(saltManager.isUsingLegacySalt()).thenReturn(false);
        provider = new VaultSecretProvider(Optional.of(MASTER_KEY), persistence, saltManager, new SimpleMeterRegistry());
        provider.initMetrics();
        provider.onStartup(mock(StartupEvent.class));
    }

    private void rewrite(String value, List<String> agents) {
        try {
            provider.store(REF, value, null, agents);
        } catch (ISecretProvider.SecretProviderException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("the value, checksum and grant come from one read of the record, whatever is written after it")
    void oneRecordOneRead() throws Exception {
        provider.store(REF, "A-secret", null, List.of(AGENT_A));
        int findsBefore = persistence.findSecretCalls;
        int[] findsAtTheWrite = new int[1];
        persistence.afterNextFind = () -> {
            findsAtTheWrite[0] = persistence.findSecretCalls;
            rewrite("B-secret", List.of(AGENT_B));
        };

        ISecretProvider.ResolvedSecret read = provider.resolveWithMetadata(REF, null);

        assertEquals("A-secret", read.plaintext());
        assertEquals(List.of(AGENT_A), read.metadata().allowedAgents());
        assertTrue(provider.matchesChecksum("acme", read.metadata().checksum(), "A-secret"), "the checksum is the value's own");
        assertEquals(findsBefore + 1, findsAtTheWrite[0], "one read of the record before the write");
        assertEquals(findsAtTheWrite[0] + 1, persistence.findSecretCalls,
                "after the write, only the write's own read: no metadata read beside the record's");
    }

    @Test
    @DisplayName("a value replaced and restored around the read: the intervening record's value comes with its own checksum and grant")
    void replacedAndRestoredReportsTheInterveningRecord() throws Exception {
        provider.store(REF, "A-secret", null, List.of(AGENT_A));
        provider.store(REF, "B-secret", null, List.of(AGENT_B));
        // Restored right after the read took its copy: every metadata read from now on
        // reports A again.
        persistence.afterNextFind = () -> rewrite("A-secret", List.of(AGENT_A));

        ISecretProvider.ResolvedSecret read = provider.resolveWithMetadata(REF, null);

        assertEquals("B-secret", read.plaintext());
        assertEquals(List.of(AGENT_B), read.metadata().allowedAgents());
        assertTrue(provider.matchesChecksum("acme", read.metadata().checksum(), "B-secret"));
        String restored = provider.getMetadata(REF).checksum();
        assertTrue(!restored.equals(read.metadata().checksum()), "the restored state's checksum is not the one the value came with");
    }

    @Test
    @DisplayName("a record the check refuses is never decrypted, and the refusal propagates unchanged")
    void refusedRecordIsNotDecrypted() throws Exception {
        provider.store(REF, "A-secret", null, List.of(AGENT_A));
        int dekReadsBefore = persistence.findDekCalls;
        var refusal = new IllegalStateException("not granted");

        var thrown = assertThrows(IllegalStateException.class, () -> provider.resolveWithMetadata(REF, metadata -> {
            assertEquals(List.of(AGENT_A), metadata.allowedAgents());
            throw refusal;
        }));

        assertSame(refusal, thrown);
        assertEquals(dekReadsBefore, persistence.findDekCalls, "no data key was even fetched");
    }

    @Test
    @DisplayName("a missing secret is reported as missing")
    void missing() {
        assertThrows(ISecretProvider.SecretNotFoundException.class, () -> provider.resolveWithMetadata(REF, null));
    }

    @Test
    @DisplayName("resolve() is the same read without the metadata")
    void resolveIsTheSameRead() throws Exception {
        provider.store(REF, "A-secret", null, List.of(AGENT_A));

        assertEquals("A-secret", provider.resolve(REF));
    }
}
