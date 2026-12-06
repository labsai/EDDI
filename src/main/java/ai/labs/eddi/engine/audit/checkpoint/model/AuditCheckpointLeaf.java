/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint.model;

/**
 * One leaf of a checkpoint: which ledger entry it stands for, and the hash the
 * Merkle root was computed from.
 * <p>
 * Nothing here is trusted on its own. The leaf hashes are bound by the signed
 * root; the entry id and the signature digest are bound by the leaf hash, which
 * is recomputed from the ledger row during verification.
 *
 * @param checkpointId
 *            {@link AuditCheckpoint#id()} of the checkpoint (attempt) the leaf
 *            belongs to
 * @param index
 *            0-based position in the tree
 * @param entryId
 *            id of the ledger entry
 * @param leafHash
 *            {@code AuditCheckpointFormat#leafHash} of the entry as it was when
 *            the checkpoint was made, as hex
 * @param signatureDigest
 *            {@code AuditCheckpointFormat#signatureDigest} of the agent
 *            signature the entry carried then, or null. Kept because an erasure
 *            replaces the signature: a redacted row is matched to its leaf from
 *            the original HMAC its redaction marker names and this digest
 * @since 6.8.0
 */
public record AuditCheckpointLeaf(String checkpointId, long index, String entryId, String leafHash, String signatureDigest) {
}
