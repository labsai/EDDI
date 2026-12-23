/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * The byte formats of an audit checkpoint, version 1: the leaf digest of one
 * ledger entry, the Merkle tree over the leaves, and the statement that is
 * signed.
 * <p>
 * <strong>Frozen.</strong> A checkpoint is evidence that is kept for years and
 * verified by people who do not run this code, so nothing here may change once
 * a checkpoint exists. A different leaf, tree or statement is a new format
 * version with a new domain prefix, verified next to this one. The format is
 * written down for auditors in {@code docs/audit-ledger.md}; the two must
 * agree, and {@code AuditCheckpointFormatTest} pins golden vectors.
 * <p>
 * <strong>What a leaf commits to</strong>: the entry's id, its conversation and
 * chain position, its HMAC and a digest of its agent signature. All of them are
 * in an exported row, so the leaf is recomputable without the ledger's HMAC
 * key. It deliberately leaves out the user id (pseudonymised by an erasure),
 * the timestamp (stored with a different precision per backend) and the content
 * (removed by an erasure; the HMAC stands in for it).
 * <p>
 * <strong>Tree</strong>: RFC 6962 section 2.1. A leaf hash is
 * {@code SHA-256(0x00 || leaf data)}, an inner node
 * {@code SHA-256(0x01 || left || right)}, and a tree of {@code n > 1} leaves
 * splits at the largest power of two smaller than {@code n}. The two prefixes
 * keep a leaf from being read as a node (second-preimage resistance).
 */
public final class AuditCheckpointFormat {

    /** Domain prefix and format version of everything in this class. */
    public static final String VERSION = "eddi-audit-checkpoint-v1";

    /** The one signature algorithm format v1 is signed with. */
    public static final String ALGORITHM = "ML-DSA-87";

    /** {@code previous} of the first checkpoint: 64 zeros. */
    public static final String GENESIS_PREVIOUS = "0".repeat(64);

    private static final byte LEAF_PREFIX = 0x00;
    private static final byte NODE_PREFIX = 0x01;
    private static final byte ABSENT = 0x00;
    private static final byte PRESENT = 0x01;

    private static final byte[] LEAF_DOMAIN = (VERSION + ":leaf\n").getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SIGNATURE_DOMAIN = (VERSION + ":agent-signature\n").getBytes(StandardCharsets.US_ASCII);

    private static final HexFormat HEX = HexFormat.of();

    private AuditCheckpointFormat() {
    }

    /**
     * The digest of an entry's agent signature a leaf commits to:
     * {@code SHA-256("eddi-audit-checkpoint-v1:agent-signature\n" || UTF-8(signature))}
     * over the stored string exactly as it is ({@code v<keyVersion>:<Base64>}, or
     * the plain Base64 older releases wrote), as lower-case hex.
     * <p>
     * A digest and not the signature itself, because an erasure replaces or drops
     * the signature: the checkpoint keeps the digest next to the leaf, which is
     * what lets a redacted row still be matched to its leaf.
     *
     * @return the digest, or null for an entry without an agent signature
     */
    public static String signatureDigest(String agentSignature) {
        if (agentSignature == null) {
            return null;
        }
        MessageDigest digest = sha256();
        digest.update(SIGNATURE_DOMAIN);
        digest.update(agentSignature.getBytes(StandardCharsets.UTF_8));
        return HEX.formatHex(digest.digest());
    }

    /**
     * The leaf hash of one ledger entry, as lower-case hex:
     *
     * <pre>
     * SHA-256( 0x00
     *       || "eddi-audit-checkpoint-v1:leaf\n"
     *       || text(id) || text(conversationId) || int64(sequence)
     *       || text(hmac) || digest(agentSignature) )
     * </pre>
     *
     * {@code text(x)} is {@code 0x00} for null, else
     * {@code 0x01 || uint32(byte length) || UTF-8(x)}; {@code int64} and
     * {@code uint32} are big-endian; {@code digest(s)} is {@code 0x00} for an entry
     * without an agent signature, else {@code 0x01} and the 32 raw bytes of
     * {@link #signatureDigest}.
     *
     * @param signatureDigestHex
     *            {@link #signatureDigest} of the entry's agent signature, or null
     */
    public static String leafHash(String id, String conversationId, long sequence, String hmac, String signatureDigestHex) {
        ByteArrayOutputStream data = new ByteArrayOutputStream(256);
        data.write(LEAF_PREFIX);
        data.writeBytes(LEAF_DOMAIN);
        writeText(data, id);
        writeText(data, conversationId);
        data.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(sequence).array());
        writeText(data, hmac);
        if (signatureDigestHex == null) {
            data.write(ABSENT);
        } else {
            byte[] raw = HEX.parseHex(signatureDigestHex);
            if (raw.length != 32) {
                throw new IllegalArgumentException("An agent-signature digest is 32 bytes, not " + raw.length);
            }
            data.write(PRESENT);
            data.writeBytes(raw);
        }
        return HEX.formatHex(sha256().digest(data.toByteArray()));
    }

    private static void writeText(ByteArrayOutputStream out, String value) {
        if (value == null) {
            out.write(ABSENT);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(PRESENT);
        out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        out.writeBytes(bytes);
    }

    /**
     * The Merkle tree hash of the leaf hashes, in the order given, as lower-case
     * hex. The hash of no leaves is {@code SHA-256("")}, as in RFC 6962; EDDI never
     * signs an empty checkpoint.
     *
     * @param leafHashes
     *            leaf hashes as produced by {@link #leafHash}
     */
    public static String merkleRoot(List<String> leafHashes) {
        if (leafHashes.isEmpty()) {
            return HEX.formatHex(sha256().digest());
        }
        byte[][] level = new byte[leafHashes.size()][];
        for (int i = 0; i < level.length; i++) {
            level[i] = HEX.parseHex(leafHashes.get(i));
            if (level[i].length != 32) {
                throw new IllegalArgumentException("A leaf hash is 32 bytes, not " + level[i].length);
            }
        }
        return HEX.formatHex(subtree(level, 0, level.length));
    }

    /** RFC 6962 MTH over {@code leaves[from, from + count)}, {@code count >= 1}. */
    private static byte[] subtree(byte[][] leaves, int from, int count) {
        if (count == 1) {
            return leaves[from];
        }
        int split = Integer.highestOneBit(count - 1); // the largest power of two < count
        MessageDigest digest = sha256();
        digest.update(NODE_PREFIX);
        digest.update(subtree(leaves, from, split));
        digest.update(subtree(leaves, from + split, count - split));
        return digest.digest();
    }

    /**
     * The statement a checkpoint signs: eleven ASCII lines, each ended by a single
     * line feed, in this order and with nothing else.
     *
     * <pre>
     * eddi-audit-checkpoint-v1
     * number=&lt;decimal&gt;
     * previous=&lt;64 hex: SHA-256 of the previous checkpoint's statement; zeros for number 0&gt;
     * from=&lt;decimal epoch milliseconds, inclusive&gt;
     * to=&lt;decimal epoch milliseconds, exclusive&gt;
     * leaves=&lt;decimal leaf count&gt;
     * root=&lt;64 hex: Merkle root&gt;
     * created=&lt;decimal epoch milliseconds&gt;
     * key-version=&lt;decimal&gt;
     * key-id=&lt;64 hex: SHA-256 of the public key's SubjectPublicKeyInfo&gt;
     * algorithm=ML-DSA-87
     * </pre>
     *
     * The signature is ML-DSA-87 (FIPS 204, no pre-hash, empty context) over
     * exactly these bytes.
     */
    public static byte[] statement(AuditCheckpoint checkpoint) {
        requireHash("previous", checkpoint.previousHash());
        requireHash("root", checkpoint.merkleRoot());
        requireHash("key-id", checkpoint.keyId());
        if (!ALGORITHM.equals(checkpoint.algorithm())) {
            throw new IllegalArgumentException("Format " + VERSION + " is signed with " + ALGORITHM + ", not " + checkpoint.algorithm());
        }
        String text = VERSION + "\n"
                + "number=" + checkpoint.number() + "\n"
                + "previous=" + checkpoint.previousHash() + "\n"
                + "from=" + checkpoint.fromInclusive() + "\n"
                + "to=" + checkpoint.toExclusive() + "\n"
                + "leaves=" + checkpoint.leafCount() + "\n"
                + "root=" + checkpoint.merkleRoot() + "\n"
                + "created=" + checkpoint.createdAt() + "\n"
                + "key-version=" + checkpoint.keyVersion() + "\n"
                + "key-id=" + checkpoint.keyId() + "\n"
                + "algorithm=" + checkpoint.algorithm() + "\n";
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * {@code SHA-256} of {@link #statement}, as lower-case hex: the value the next
     * checkpoint names as {@code previous}. Over the statement and not the
     * signature, because an ML-DSA signature is randomised.
     */
    public static String statementHash(AuditCheckpoint checkpoint) {
        return HEX.formatHex(sha256().digest(statement(checkpoint)));
    }

    /** {@code SHA-256} of {@code bytes} as lower-case hex. */
    public static String sha256Hex(byte[] bytes) {
        return HEX.formatHex(sha256().digest(bytes));
    }

    private static void requireHash(String field, String value) {
        if (value == null || value.length() != 64 || !value.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
            throw new IllegalArgumentException("Checkpoint field '" + field + "' must be 64 lower-case hex characters");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
