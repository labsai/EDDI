/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.rest;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointFormat;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.Outcome;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.RunResult;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSettings;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryLedger;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.rest.IRestAuditCheckpoints.CheckpointView;
import ai.labs.eddi.engine.audit.checkpoint.rest.IRestAuditCheckpoints.PublicKeyView;
import ai.labs.eddi.engine.audit.checkpoint.rest.IRestAuditCheckpoints.StatusView;
import ai.labs.eddi.engine.audit.rest.IRestAuditStore;
import ai.labs.eddi.secrets.ISecretProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RestAuditCheckpointsTest {

    private static final Instant PAST = Instant.now().minus(Duration.ofHours(2));

    private InMemoryLedger ledger;
    private InMemoryCheckpointStore store;
    private Map<String, String> vault;
    private AuditCheckpointKeys keys;
    private RestAuditCheckpoints rest;

    @BeforeEach
    void setUp() {
        ledger = new InMemoryLedger();
        store = new InMemoryCheckpointStore();
        vault = new ConcurrentHashMap<>();
        keys = new AuditCheckpointKeys(CheckpointTestSupport.vault(vault));
        rest = rest(true, 1);
    }

    private RestAuditCheckpoints rest(boolean enabled, int keyVersion) {
        AuditCheckpointSettings settings = new AuditCheckpointSettings(enabled, Duration.ofHours(1), Duration.ZERO, Duration.ofHours(1), 10_000,
                keyVersion);
        AuditCheckpointService service = new AuditCheckpointService(ledger, store, keys, settings, null, new SimpleMeterRegistry());
        return new RestAuditCheckpoints(store, service, keys, settings);
    }

    private void entries(int count) {
        for (int i = 0; i < count; i++) {
            ledger.appendEntry(CheckpointTestSupport.entry("conv-1", i, PAST.plusSeconds(i), "v5:key:h" + i, null));
        }
    }

    private static int statusOf(WebApplicationException e) {
        return e.getResponse().getStatus();
    }

    @Test
    void theEndpointsAreAdminOnly_exactlyLikeTheLedgers() {
        assertArrayEquals(IRestAuditStore.class.getAnnotation(RolesAllowed.class).value(),
                IRestAuditCheckpoints.class.getAnnotation(RolesAllowed.class).value());
        assertArrayEquals(new String[]{"eddi-admin"}, IRestAuditCheckpoints.class.getAnnotation(RolesAllowed.class).value());
    }

    @Test
    void runNow_writesACheckpoint_thatCanBeReadBackWithItsStatement() {
        entries(3);

        RunResult result = rest.writeCheckpointNow(null);

        assertEquals(new RunResult(Outcome.CREATED, 1, 3, 0), result);
        CheckpointView view = rest.getCheckpoint(0);
        assertEquals(3, view.checkpoint().leafCount());
        assertEquals(new String(AuditCheckpointFormat.statement(view.checkpoint()), StandardCharsets.US_ASCII), view.statement());
        assertEquals(AuditCheckpointFormat.statementHash(view.checkpoint()), view.hash());
        assertEquals(List.of(view.checkpoint()), rest.listCheckpoints(0, 0));
        List<AuditCheckpointLeaf> leaves = rest.getCheckpointLeaves(0, 0, 0);
        assertEquals(3, leaves.size());
        assertEquals(1, rest.getCheckpointLeaves(0, 2, 5).size());
        assertTrue(rest.verifyCheckpoints(-5, 0).allValid());
    }

    @Test
    void runNow_isRefusedWhileCheckpointsAreOff() {
        entries(3);

        WebApplicationException e = assertThrows(WebApplicationException.class, () -> rest(false, 1).writeCheckpointNow(null));

        assertEquals(409, statusOf(e));
        assertEquals(0, store.count());
        assertTrue(vault.isEmpty(), "no key is created for a deployment that did not opt in");
    }

    @Test
    void runNow_takesALookback_andRefusesOneThatIsNotADurationOrIsOutOfRange() {
        entries(1);
        rest.writeCheckpointNow(null);
        ledger.appendEntry(CheckpointTestSupport.entry("conv-old", 0, PAST.minus(Duration.ofDays(3)), "v5:key:old", null));

        assertEquals(Outcome.IDLE, rest.writeCheckpointNow("PT1H").outcome());
        assertEquals(new RunResult(Outcome.CREATED, 1, 1, 1), rest.writeCheckpointNow(" P7D "));

        assertEquals(400, statusOf(assertThrows(WebApplicationException.class, () -> rest.writeCheckpointNow("a week"))));
        assertEquals(400, statusOf(assertThrows(WebApplicationException.class, () -> rest.writeCheckpointNow("-PT1H"))));
        assertEquals(400, statusOf(assertThrows(WebApplicationException.class, () -> rest.writeCheckpointNow("P400D"))));
    }

    @Test
    void anUnknownCheckpoint_is404() {
        assertEquals(404, statusOf(assertThrows(WebApplicationException.class, () -> rest.getCheckpoint(4))));
        assertEquals(404, statusOf(assertThrows(WebApplicationException.class, () -> rest.getCheckpointLeaves(4, 0, 10))));
    }

    @Test
    void aStoredCheckpointWithAMalformedField_isStillServed_withoutAStatement() {
        store.tamper(new AuditCheckpoint("id", 0, "zz", 0, 1, 0, "zz", 1, 1, "zz", "ML-DSA-87", "sig", "eddi-audit-checkpoint-v1"));

        CheckpointView view = rest.getCheckpoint(0);

        assertEquals("zz", view.checkpoint().merkleRoot());
        assertNull(view.statement());
        assertNull(view.hash());
    }

    @Test
    void thePublicKeyIsServedForPinning_andIsTheKeyTheCheckpointIsSignedWith() throws Exception {
        List<PublicKeyView> served = rest.getCheckpointKeys();

        assertEquals(1, served.size(), "with checkpoints on, the current key exists before the first checkpoint");
        PublicKeyView key = served.getFirst();
        assertEquals(1, key.version());
        assertEquals("ML-DSA-87", key.algorithm());
        assertTrue(key.current());
        byte[] der = Base64.getDecoder().decode(key.publicKey());
        assertEquals(AuditCheckpointFormat.sha256Hex(der), key.keyId());
        // The PEM block is the same key, in 64-character lines.
        String pem = key.publicKeyPem();
        assertTrue(pem.startsWith("-----BEGIN PUBLIC KEY-----\n") && pem.endsWith("\n-----END PUBLIC KEY-----\n"), pem);
        String body = pem.replace("-----BEGIN PUBLIC KEY-----\n", "").replace("\n-----END PUBLIC KEY-----\n", "");
        assertTrue(body.lines().allMatch(line -> line.length() <= 64));
        assertArrayEquals(der, Base64.getMimeDecoder().decode(body));
        assertFalse(String.valueOf(served).contains("PRIVATE"));

        entries(2);
        rest.writeCheckpointNow(null);
        CheckpointView view = rest.getCheckpoint(0);
        PublicKey pinned = KeyFactory.getInstance("ML-DSA-87").generatePublic(new X509EncodedKeySpec(der));
        assertEquals(key.keyId(), view.checkpoint().keyId());
        assertTrue(
                AuditCheckpointKeys.verify(pinned, view.statement().getBytes(StandardCharsets.US_ASCII), view.checkpoint().signature()));
    }

    @Test
    void switchedOff_readingTheKeysCreatesNone() {
        assertTrue(rest(false, 1).getCheckpointKeys().isEmpty());
        assertTrue(vault.isEmpty());
    }

    @Test
    void afterARotation_bothVersionsAreServed_andOnlyTheNewOneIsCurrent() {
        rest.getCheckpointKeys();

        List<PublicKeyView> served = rest(true, 2).getCheckpointKeys();

        assertEquals(List.of(1, 2), served.stream().map(PublicKeyView::version).toList());
        assertEquals(List.of(false, true), served.stream().map(PublicKeyView::current).toList());
    }

    @Test
    void afterARollbackPastAGap_theKeyOfTheHigherVersionStillSignedWithIsServed() {
        entries(2);
        rest.writeCheckpointNow(null);
        RestAuditCheckpoints third = rest(true, 3);
        ledger.appendEntry(CheckpointTestSupport.entry("conv-1", 9, PAST.plusSeconds(50), "v5:key:h9", null));
        // The late entry is two hours old, beyond the one-hour look-back: ask for a
        // longer one.
        assertEquals(Outcome.CREATED, third.writeCheckpointNow("P1D").outcome());

        // key-version set back to 1: version 2 never existed, version 3 signed
        List<PublicKeyView> served = rest(true, 1).getCheckpointKeys();

        assertEquals(List.of(1, 3), served.stream().map(PublicKeyView::version).toList());
        assertEquals(List.of(true, false), served.stream().map(PublicKeyView::current).toList());
    }

    @Test
    void status_reportsTheSwitchTheNewestCheckpointAndTheKeys_andNeverCreatesAKey() {
        StatusView empty = rest.getCheckpointStatus();
        assertTrue(empty.enabled());
        assertEquals(3600, empty.intervalSeconds());
        assertEquals(0, empty.checkpoints());
        assertNull(empty.latest());
        assertTrue(empty.keys().isEmpty());
        assertTrue(vault.isEmpty());

        entries(2);
        rest.writeCheckpointNow(null);

        StatusView after = rest.getCheckpointStatus();
        assertEquals(1, after.checkpoints());
        assertEquals(0, after.latest().number());
        assertEquals(1, after.keys().size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void withoutAVault_theStatusStillAnswers_andTheKeysEndpointSaysWhy() {
        Instance<ISecretProvider> noVault = mock(Instance.class);
        when(noVault.isUnsatisfied()).thenReturn(true);
        keys = new AuditCheckpointKeys(noVault);
        RestAuditCheckpoints withoutVault = rest(true, 1);

        assertTrue(withoutVault.getCheckpointStatus().keys().isEmpty());
        WebApplicationException e = assertThrows(WebApplicationException.class, withoutVault::getCheckpointKeys);
        assertEquals(503, statusOf(e));
        assertTrue(String.valueOf(e.getResponse().getEntity()).contains("vault"));
    }

    @Test
    void limitsAreClamped() {
        entries(1);
        rest.writeCheckpointNow(null);

        assertEquals(1, rest.listCheckpoints(-3, -1).size());
        assertEquals(1, rest.listCheckpoints(0, 1_000_000).size());
        assertEquals(1, rest.verifyCheckpoints(0, 1_000_000).verified());
        assertEquals(1, rest.getCheckpointLeaves(0, -4, 1_000_000).size());
    }
}
