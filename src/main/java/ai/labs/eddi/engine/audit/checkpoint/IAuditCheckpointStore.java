/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Storage of the audit checkpoints and their leaves, on MongoDB and PostgreSQL.
 * <p>
 * <strong>Write protocol, and why it has one writer per checkpoint.</strong> A
 * writer first stores the leaves of its attempt under a fresh checkpoint id
 * ({@link #insertLeaves}), then tries to {@link #commit} the checkpoint. The
 * checkpoint's {@code number} is unique in the store, so of any number of nodes
 * that attempt the same number exactly one commit succeeds; the others get
 * {@code false} and remove their leaves ({@link #deleteLeaves}). Leaves of an
 * attempt that never committed (a node that died in between) belong to no
 * checkpoint: every read here that answers "is this entry covered?" counts
 * committed checkpoints only.
 * <p>
 * Nothing updates or deletes a committed checkpoint or its leaves. The one
 * delete there is, {@link #deleteLeaves}, removes the leaves of an attempt that
 * did not commit.
 *
 * @since 6.8.0
 */
public interface IAuditCheckpointStore {

    /**
     * The checkpoint with the highest number, or empty when there is none.
     * <p>
     * This is a row read from the database, not a verified checkpoint. A writer
     * verifies it before chaining onto it.
     */
    Optional<AuditCheckpoint> latest();

    /** The checkpoint with this number. */
    Optional<AuditCheckpoint> byNumber(long number);

    /** Checkpoints, newest first. */
    List<AuditCheckpoint> list(int skip, int limit);

    /** Checkpoints with a number of at least {@code fromNumber}, oldest first. */
    List<AuditCheckpoint> range(long fromNumber, int limit);

    /** Number of committed checkpoints in the chain (numbered 0 or higher). */
    long count();

    /** Stores the leaves of one attempt; all carry the same checkpoint id. */
    void insertLeaves(List<AuditCheckpointLeaf> leaves);

    /**
     * Stores the checkpoint unless one with its number exists.
     *
     * @return true if this checkpoint is now the one with its number, false if
     *         another writer's is
     */
    boolean commit(AuditCheckpoint checkpoint);

    /**
     * Removes the leaves of an attempt that lost its commit. A no-op for the id of
     * a committed checkpoint.
     */
    void deleteLeaves(String checkpointId);

    /** Leaves of a checkpoint in tree order. */
    List<AuditCheckpointLeaf> leaves(String checkpointId, long skip, int limit);

    /**
     * Which checkpoint rows list each of these ledger entries as a leaf they sign.
     * <p>
     * Only a leaf a checkpoint can sign counts: a leaf row whose checkpoint is
     * committed with a number of at least 0, at a position from 0 to that
     * checkpoint's leaf count less one. The rows are in a database someone may be
     * able to write to; a leaf row at any other position, or under a checkpoint row
     * outside the chain, is bound by no signed root.
     * <p>
     * <strong>The store checks nothing but the shape.</strong> A row returned here
     * is a candidate, not coverage: the signature authenticates the checkpoint's
     * statement, not the entry id stored beside a leaf hash. The caller must verify
     * the checkpoint's signature, that the stored leaves at the signed positions
     * hash to the signed root, and that the leaf recomputes from the entry as it is
     * stored (or through its valid erasure marker), which
     * {@code AuditCheckpointService} does.
     *
     * @return for each entry that some such row lists, the numbers of those rows;
     *         an entry no row lists is not a key
     */
    Map<String, Set<Long>> coveringCheckpoints(Collection<String> entryIds);

    /**
     * The entries some committed checkpoint row lists, signatures unchecked: the
     * keys of {@link #coveringCheckpoints}.
     */
    default Set<String> coveredEntryIds(Collection<String> entryIds) {
        return coveringCheckpoints(entryIds).keySet();
    }

    /**
     * How many leaf rows of this checkpoint lie outside the positions it signs, the
     * integers {@code 0} to {@code leafCount - 1} (on a store that could hold one,
     * a position that is not an integer counts too). No writer stores such a row,
     * and {@link #coveringCheckpoints} leaves it out.
     */
    long strayLeafCount(String checkpointId, long leafCount);

    /**
     * How many checkpoint rows are not part of the chain: a number below 0, or (on
     * a store that could hold one) an id that is not a number. No writer stores
     * such a row. Every other read here leaves these rows out.
     */
    long countOutsideChain();

    /** Some checkpoint signed with this key version, or empty when none is. */
    Optional<AuditCheckpoint> anySignedWithKeyVersion(int keyVersion);

    /**
     * Every key version some checkpoint of the chain was signed with, ascending. A
     * key set back to a lower version leaves the higher ones here, however far
     * apart they are.
     */
    List<Integer> signingKeyVersions();

}
