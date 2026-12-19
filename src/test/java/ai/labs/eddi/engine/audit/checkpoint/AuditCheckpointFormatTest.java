/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pins checkpoint format v1.
 * <p>
 * The golden values were computed by an independent implementation (a few lines
 * of Python over {@code hashlib}, written from the description in
 * {@code docs/audit-ledger.md}), not by the class under test. A change that
 * makes one of them fail changes what every existing checkpoint means: it needs
 * a new format version, not a new golden value.
 */
class AuditCheckpointFormatTest {

    private static final String ID_A = "11111111-1111-4111-8111-111111111111";
    private static final String ID_B = "22222222-2222-4222-8222-222222222222";
    private static final String ID_C = "33333333-3333-4333-8333-333333333333";
    private static final String ID_U = "44444444-4444-4444-8444-444444444444";

    private static final String LEAF_A = "d3723beafb7977ccea38986b74f425593588b705c5d2975b21d22c118dd48850";
    private static final String LEAF_B = "5631c3b3ceccaddfcd0c587a67f511a2c269834bee3726ddc44b6abba63d659c";
    private static final String LEAF_C = "d90acc0504296d64a00853c71cd10a65d1d2d39345a35f0793933ab3bfbd00fb";
    private static final String LEAF_U = "1e1fdfbfde18a167073a7faecba19c8536de5adf1626e45a6d84f003637b362f";

    private static String leafA() {
        return AuditCheckpointFormat.leafHash(ID_A, "conv-1", 0, "v5:abcd1234:deadbeef", AuditCheckpointFormat.signatureDigest("v2:c2lnbmF0dXJl"));
    }

    @Nested
    class SignatureDigest {

        @Test
        void golden() {
            assertEquals("ce5fb8d81988b6077f2e2adc2cacaeb2d300beede5f83e4d9f40627added92b7",
                    AuditCheckpointFormat.signatureDigest("v2:c2lnbmF0dXJl"));
        }

        @Test
        void absentSignatureHasNoDigest_andDiffersFromAnEmptyOne() {
            assertNull(AuditCheckpointFormat.signatureDigest(null));
            assertEquals("73bfaaaff1e4914dea30ea6a01c93504fb8f99f22a337e71fb1052c92eeb0d2b", AuditCheckpointFormat.signatureDigest(""));
        }
    }

    @Nested
    class Leaf {

        @Test
        void golden_signedEntryWithAgentSignature() {
            assertEquals(LEAF_A, leafA());
        }

        @Test
        void golden_entryWithoutConversationHmacOrSignature() {
            assertEquals(LEAF_B, AuditCheckpointFormat.leafHash(ID_B, null, -1, null, null));
        }

        @Test
        void golden_emptyStringsAreNotNull() {
            assertEquals(LEAF_C, AuditCheckpointFormat.leafHash(ID_C, "", 7, "", AuditCheckpointFormat.signatureDigest("")));
            assertNotEquals(AuditCheckpointFormat.leafHash(ID_C, null, 7, null, null),
                    AuditCheckpointFormat.leafHash(ID_C, "", 7, "", AuditCheckpointFormat.signatureDigest("")));
        }

        @Test
        void golden_nonAsciiTextIsLengthPrefixedInUtf8Bytes_andSequenceIsSixtyFourBit() {
            assertEquals(LEAF_U, AuditCheckpointFormat.leafHash(ID_U, "gespräch-✓", 9007199254740993L, "v5:k:h",
                    AuditCheckpointFormat.signatureDigest("plainBase64==")));
        }

        @Test
        void everyCommittedFieldChangesTheLeaf() {
            String digest = AuditCheckpointFormat.signatureDigest("v2:c2lnbmF0dXJl");
            assertNotEquals(LEAF_A, AuditCheckpointFormat.leafHash(ID_B, "conv-1", 0, "v5:abcd1234:deadbeef", digest), "id");
            assertNotEquals(LEAF_A, AuditCheckpointFormat.leafHash(ID_A, "conv-2", 0, "v5:abcd1234:deadbeef", digest), "conversation");
            assertNotEquals(LEAF_A, AuditCheckpointFormat.leafHash(ID_A, "conv-1", 1, "v5:abcd1234:deadbeef", digest), "sequence");
            assertNotEquals(LEAF_A, AuditCheckpointFormat.leafHash(ID_A, "conv-1", 0, "v5:abcd1234:deadbeee", digest), "hmac");
            assertNotEquals(LEAF_A, AuditCheckpointFormat.leafHash(ID_A, "conv-1", 0, "v5:abcd1234:deadbeef",
                    AuditCheckpointFormat.signatureDigest("v2:c2lnbmF0dXJm")), "agent signature");
            assertNotEquals(LEAF_A, AuditCheckpointFormat.leafHash(ID_A, "conv-1", 0, "v5:abcd1234:deadbeef", null), "agent signature removed");
        }

        /**
         * Without the length prefix, moving a character from the end of one field to
         * the start of the next would give the same bytes.
         */
        @Test
        void fieldBoundariesAreNotAmbiguous() {
            assertNotEquals(AuditCheckpointFormat.leafHash("ab", "c", 0, null, null), AuditCheckpointFormat.leafHash("a", "bc", 0, null, null));
            assertNotEquals(AuditCheckpointFormat.leafHash("a", null, 0, "x", null), AuditCheckpointFormat.leafHash("a", "x", 0, null, null));
        }

        @Test
        void aDigestThatIsNotThirtyTwoBytesIsRefused() {
            assertThrows(IllegalArgumentException.class, () -> AuditCheckpointFormat.leafHash(ID_A, null, 0, null, "abcd"));
            assertThrows(IllegalArgumentException.class, () -> AuditCheckpointFormat.leafHash(ID_A, null, 0, null, "not hex"));
        }
    }

    @Nested
    class MerkleTree {

        /** Leaf {@code i} of the generated tree: SHA-256 of {@code i} as uint32. */
        private static List<String> generated(int count) throws Exception {
            List<String> leaves = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                leaves.add(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ByteBuffer.allocate(4).putInt(i).array())));
            }
            return leaves;
        }

        @Test
        void golden_noLeaves_isTheHashOfNothing() {
            assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", AuditCheckpointFormat.merkleRoot(List.of()));
        }

        @Test
        void golden_oneLeaf_isThatLeaf() {
            assertEquals(LEAF_A, AuditCheckpointFormat.merkleRoot(List.of(LEAF_A)));
        }

        @Test
        void golden_twoThreeAndFourLeaves() {
            assertEquals("9d3d8c07f87d0d59424f4e47b1a07f5a98d81c6b6b95d06bfe9ef6443ce9ced8",
                    AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, LEAF_B)));
            assertEquals("d058ed6e55c3376a4938aa799ce2371a36ae3fe235ffe4b0eda586d807583fc5",
                    AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, LEAF_B, LEAF_C)));
            assertEquals("f07964f46b00028f5f1129da34cf1ea9cd1ae6b0d1e1dd132b5a876d64cd82a0",
                    AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, LEAF_B, LEAF_C, LEAF_U)));
        }

        /**
         * 5, 7 and 9 exercise the unbalanced split; 8 the full tree; 1000 a deep one.
         */
        @Test
        void golden_oddUnbalancedAndLargeCounts() throws Exception {
            List<String> leaves = generated(1000);
            assertEquals("8bb828fef499cc803f894994e0f858d35dee93af2bf70757c63f9bd636cecff9", AuditCheckpointFormat.merkleRoot(leaves.subList(0, 5)));
            assertEquals("dc7ca1626a1e9df1020531572064bc3f7d60268ad7089af05d38c5e429ba703b", AuditCheckpointFormat.merkleRoot(leaves.subList(0, 7)));
            assertEquals("92a734e7010bb50feaf4730e4eaa49155b86f12966528cdf0800fdbf0e4e959b", AuditCheckpointFormat.merkleRoot(leaves.subList(0, 8)));
            assertEquals("e0252ea4e0b1d810adba37f6dc23cda283657efbf38432d96547074808f1e75c", AuditCheckpointFormat.merkleRoot(leaves.subList(0, 9)));
            assertEquals("f3e2d6294c2f5bf2bcd8dab177901e7325f4ebc799809df49ea8914324a90af6", AuditCheckpointFormat.merkleRoot(leaves));
        }

        @Test
        void orderMatters() {
            assertNotEquals(AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, LEAF_B, LEAF_C)),
                    AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, LEAF_C, LEAF_B)));
        }

        /**
         * RFC 6962's node prefix: an inner node is the hash of 0x01 and its two
         * children, not of the children alone, so no 64-byte leaf datum can pass for a
         * node.
         */
        @Test
        void anInnerNodeIsHashedWithItsPrefix() throws Exception {
            byte[] a = HexFormat.of().parseHex(LEAF_A);
            byte[] b = HexFormat.of().parseHex(LEAF_B);
            MessageDigest prefixed = MessageDigest.getInstance("SHA-256");
            prefixed.update((byte) 0x01);
            prefixed.update(a);
            prefixed.update(b);
            MessageDigest bare = MessageDigest.getInstance("SHA-256");
            bare.update(a);
            bare.update(b);
            String root = AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, LEAF_B));
            assertEquals(HexFormat.of().formatHex(prefixed.digest()), root);
            assertNotEquals(HexFormat.of().formatHex(bare.digest()), root);
        }

        @Test
        void aMalformedLeafHashIsRefused() {
            assertThrows(IllegalArgumentException.class, () -> AuditCheckpointFormat.merkleRoot(List.of(LEAF_A, "abcd")));
        }
    }

    @Nested
    class Statement {

        private static AuditCheckpoint checkpoint() {
            return new AuditCheckpoint("attempt-id", 3, "ab".repeat(32), 1_700_000_000_000L, 1_700_003_600_000L, 4,
                    "f07964f46b00028f5f1129da34cf1ea9cd1ae6b0d1e1dd132b5a876d64cd82a0", 1_700_003_900_123L, 2, "cd".repeat(32), "ML-DSA-87",
                    "c2ln", "eddi-audit-checkpoint-v1");
        }

        @Test
        void golden_text() {
            String expected = """
                    eddi-audit-checkpoint-v1
                    number=3
                    previous=abababababababababababababababababababababababababababababababab
                    from=1700000000000
                    to=1700003600000
                    leaves=4
                    root=f07964f46b00028f5f1129da34cf1ea9cd1ae6b0d1e1dd132b5a876d64cd82a0
                    created=1700003900123
                    key-version=2
                    key-id=cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd
                    algorithm=ML-DSA-87
                    """;
            assertEquals(expected, new String(AuditCheckpointFormat.statement(checkpoint()), StandardCharsets.US_ASCII));
        }

        @Test
        void golden_hash() {
            assertEquals("a117daf7f2f1fceb81cba61629ce9d7278c11421a53533096f4a7f5e2ac0b5a1", AuditCheckpointFormat.statementHash(checkpoint()));
        }

        @Test
        void theAttemptIdAndTheSignatureAreNotSigned() {
            AuditCheckpoint base = checkpoint();
            AuditCheckpoint other = new AuditCheckpoint("another-attempt", base.number(), base.previousHash(), base.fromInclusive(),
                    base.toExclusive(), base.leafCount(), base.merkleRoot(), base.createdAt(), base.keyVersion(), base.keyId(), base.algorithm(),
                    "b3RoZXI=", base.format());
            assertEquals(AuditCheckpointFormat.statementHash(base), AuditCheckpointFormat.statementHash(other));
        }

        @Test
        void everySignedFieldChangesTheStatement() {
            AuditCheckpoint b = checkpoint();
            String hash = AuditCheckpointFormat.statementHash(b);
            String other = "ef".repeat(32);
            List<AuditCheckpoint> variants = List.of(
                    new AuditCheckpoint(b.id(), 4, b.previousHash(), b.fromInclusive(), b.toExclusive(), b.leafCount(), b.merkleRoot(),
                            b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), other, b.fromInclusive(), b.toExclusive(), b.leafCount(), b.merkleRoot(),
                            b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive() + 1, b.toExclusive(), b.leafCount(),
                            b.merkleRoot(), b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(), b.toExclusive() + 1, b.leafCount(),
                            b.merkleRoot(), b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(), b.toExclusive(), b.leafCount() + 1,
                            b.merkleRoot(), b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(), b.toExclusive(), b.leafCount(), other,
                            b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(), b.toExclusive(), b.leafCount(), b.merkleRoot(),
                            b.createdAt() + 1, b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(), b.toExclusive(), b.leafCount(), b.merkleRoot(),
                            b.createdAt(), b.keyVersion() + 1, b.keyId(), b.algorithm(), b.signature(), b.format()),
                    new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(), b.toExclusive(), b.leafCount(), b.merkleRoot(),
                            b.createdAt(), b.keyVersion(), other, b.algorithm(), b.signature(), b.format()));
            for (AuditCheckpoint variant : variants) {
                assertNotEquals(hash, AuditCheckpointFormat.statementHash(variant), variant.toString());
            }
        }

        /**
         * A value with a line break or other text in it could forge a second field.
         */
        @Test
        void aFieldThatIsNotACleanHashIsRefused() {
            AuditCheckpoint b = checkpoint();
            String injected = "ab".repeat(31) + "\nx";
            assertThrows(IllegalArgumentException.class,
                    () -> AuditCheckpointFormat.statement(new AuditCheckpoint(b.id(), b.number(), injected, b.fromInclusive(), b.toExclusive(),
                            b.leafCount(), b.merkleRoot(), b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(), b.format())));
            assertThrows(IllegalArgumentException.class,
                    () -> AuditCheckpointFormat.statement(new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(),
                            b.toExclusive(), b.leafCount(), "AB".repeat(32), b.createdAt(), b.keyVersion(), b.keyId(), b.algorithm(), b.signature(),
                            b.format())));
            assertThrows(IllegalArgumentException.class,
                    () -> AuditCheckpointFormat.statement(new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(),
                            b.toExclusive(), b.leafCount(), b.merkleRoot(), b.createdAt(), b.keyVersion(), null, b.algorithm(), b.signature(),
                            b.format())));
        }

        @Test
        void anotherAlgorithmIsNotFormatV1() {
            AuditCheckpoint b = checkpoint();
            assertThrows(IllegalArgumentException.class,
                    () -> AuditCheckpointFormat.statement(new AuditCheckpoint(b.id(), b.number(), b.previousHash(), b.fromInclusive(),
                            b.toExclusive(), b.leafCount(), b.merkleRoot(), b.createdAt(), b.keyVersion(), b.keyId(), "Ed25519", b.signature(),
                            b.format())));
        }
    }
}
