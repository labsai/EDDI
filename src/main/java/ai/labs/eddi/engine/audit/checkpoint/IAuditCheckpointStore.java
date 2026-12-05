/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;

import java.util.Collection;
import java.util.List;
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
 * Checkpoints are insert-only. Nothing updates or deletes a committed
 * checkpoint or its leaves.
 *
 * @since 6.8.0
 */
public interface IAuditCheckpointStore {

    /** The checkpoint with the highest number, or empty when there is none. */
    Optional<AuditCheckpoint> latest();

    /** The checkpoint with this number. */
    Optional<AuditCheckpoint> byNumber(long number);

    /** Checkpoints, newest first. */
    List<AuditCheckpoint> list(int skip, int limit);

    /** Checkpoints with a number of at least {@code fromNumber}, oldest first. */
    List<AuditCheckpoint> range(long fromNumber, int limit);

    /** Number of committed checkpoints. */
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
     * Which of these ledger entries are a leaf of a committed checkpoint.
     *
     * @return the subset of {@code entryIds} that is covered
     */
    Set<String> coveredEntryIds(Collection<String> entryIds);
}
