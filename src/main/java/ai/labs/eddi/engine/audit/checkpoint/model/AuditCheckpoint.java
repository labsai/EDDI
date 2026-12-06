/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.model;

/**
 * One signed checkpoint of the audit ledger: a Merkle root over the leaf
 * digests of a set of entries, chained to the checkpoint before it and signed
 * with the deployment's post-quantum checkpoint key.
 * <p>
 * Every component except {@code id} and {@code signature} is part of the signed
 * statement (see {@code AuditCheckpointFormat#statement}); the leaves
 * themselves are stored next to it as {@link AuditCheckpointLeaf} records keyed
 * by {@code id}.
 *
 * @param id
 *            identifier of the attempt that wrote this checkpoint; its leaves
 *            are stored under it. Not signed: the leaves are bound by the root
 * @param number
 *            0-based, gap-free position in the checkpoint chain; unique, which
 *            is what makes exactly one writer win a period
 * @param previousHash
 *            SHA-256 of the previous checkpoint's statement as hex; 64 zeros
 *            for number 0
 * @param fromInclusive
 *            start of the time window this checkpoint closes, epoch
 *            milliseconds; equals the previous checkpoint's {@code toExclusive}
 *            (0 for the first)
 * @param toExclusive
 *            end of the window. Every entry with a timestamp in the window that
 *            the ledger held when the checkpoint was made is a leaf of this
 *            checkpoint or of an earlier one
 * @param leafCount
 *            number of leaves
 * @param merkleRoot
 *            RFC 6962 tree hash over the leaf hashes, as hex
 * @param createdAt
 *            when the checkpoint was signed, epoch milliseconds, by the signing
 *            node's clock
 * @param keyVersion
 *            version of the checkpoint key that signed
 * @param keyId
 *            SHA-256 of that key's SubjectPublicKeyInfo, as hex
 * @param algorithm
 *            signature algorithm, {@code ML-DSA-87} in format v1
 * @param signature
 *            Base64 signature over the statement
 * @param format
 *            format version, {@code eddi-audit-checkpoint-v1}
 * @since 6.8.0
 */
public record AuditCheckpoint(String id, long number, String previousHash, long fromInclusive, long toExclusive, long leafCount, String merkleRoot,
        long createdAt, int keyVersion, String keyId, String algorithm, String signature, String format) {

    public AuditCheckpoint withSignature(String signatureValue) {
        return new AuditCheckpoint(id, number, previousHash, fromInclusive, toExclusive, leafCount, merkleRoot, createdAt, keyVersion, keyId,
                algorithm, signatureValue, format);
    }
}
