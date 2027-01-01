/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.CheckpointKey;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryLedger;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.TestClock;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.signers.MLDSASigner;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A checkpoint must be verifiable by someone who does not run EDDI or a JDK.
 * This checks a checkpoint signed here with a second, independent FIPS 204
 * implementation (Bouncy Castle's lightweight signer, not a JCA provider),
 * given only what an auditor has: the public key as the REST API serves it, the
 * statement text and the signature.
 * <p>
 * It pins what "ML-DSA-87" means in format v1: the plain variant, no pre-hash,
 * empty context string. A JDK that signed differently would break here, not at
 * an auditor's desk.
 */
class AuditCheckpointInteropTest {

    @Test
    void aCheckpointSignedHere_verifiesWithAnIndependentMlDsaImplementation() throws Exception {
        InMemoryLedger ledger = new InMemoryLedger();
        InMemoryCheckpointStore checkpoints = new InMemoryCheckpointStore();
        AuditCheckpointKeys keys = CheckpointTestSupport.keys();
        Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
        ledger.appendEntry(CheckpointTestSupport.entry("conv-1", 0, t0, "v5:key:hmac", "v1:signature"));
        new AuditCheckpointService(ledger, checkpoints, keys, CheckpointTestSupport.settings(Duration.ZERO, Duration.ZERO, 100), null,
                new SimpleMeterRegistry(), new TestClock(t0.plusSeconds(60))).run(null);
        AuditCheckpoint checkpoint = checkpoints.byNumber(0).orElseThrow();
        CheckpointKey key = keys.existingKey(1).orElseThrow();

        // What the auditor holds.
        byte[] publicKeyDer = Base64.getDecoder().decode(key.publicKeyBase64());
        byte[] statement = AuditCheckpointFormat.statement(checkpoint);
        byte[] signature = Base64.getDecoder().decode(checkpoint.signature());

        AsymmetricKeyParameter parsed = PublicKeyFactory.createKey(publicKeyDer);
        MLDSAPublicKeyParameters publicKey = assertInstanceOf(MLDSAPublicKeyParameters.class, parsed);
        assertEquals(MLDSAParameters.ml_dsa_87.getName(), publicKey.getParameters().getName());
        assertEquals(checkpoint.keyId(), AuditCheckpointFormat.sha256Hex(publicKeyDer));

        assertTrue(verify(publicKey, statement, signature), "the signature is plain ML-DSA-87 with an empty context");

        byte[] alteredStatement = statement.clone();
        alteredStatement[alteredStatement.length - 2] ^= 1;
        assertFalse(verify(publicKey, alteredStatement, signature));
        byte[] alteredSignature = signature.clone();
        alteredSignature[100] ^= 1;
        assertFalse(verify(publicKey, statement, alteredSignature));
    }

    private static boolean verify(MLDSAPublicKeyParameters publicKey, byte[] message, byte[] signature) {
        MLDSASigner verifier = new MLDSASigner();
        verifier.init(false, publicKey);
        verifier.update(message, 0, message.length);
        return verifier.verifySignature(signature);
    }
}
