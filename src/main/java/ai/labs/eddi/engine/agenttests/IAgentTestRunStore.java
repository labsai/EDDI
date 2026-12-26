/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;

import java.util.List;

/**
 * Persistence for {@link AgentTestRun} records. Not versioned configuration: a
 * run is written once when it starts, replaced once when it finishes, and
 * pruned to a bounded number per agent.
 *
 * @since 6.5.0
 */
public interface IAgentTestRunStore {

    /** Stores a new run and returns its id. */
    String create(AgentTestRun run) throws IResourceStore.ResourceStoreException;

    /** Replaces a stored run (the id must be set). */
    void update(AgentTestRun run) throws IResourceStore.ResourceStoreException;

    /**
     * Replaces the run only while its stored {@code heartbeatAt} still equals
     * {@code expectedHeartbeatAt} — one atomic compare-and-swap, so a heartbeat and
     * an abort by another node cannot both land.
     *
     * @throws IResourceStore.ResourceModifiedException
     *             the stored heartbeat is another one (or none)
     * @throws IResourceStore.ResourceNotFoundException
     *             the run is gone
     */
    void updateIfHeartbeat(AgentTestRun run, long expectedHeartbeatAt)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * As {@link #updateIfHeartbeat}, for a run stored without a heartbeat: replaces
     * it only while it still has none, and the status, starter, error, canceller
     * and pending cleanup of {@code asRead}.
     */
    void updateIfWithoutHeartbeat(AgentTestRun run, AgentTestRun asRead)
            throws IResourceStore.ResourceModifiedException, IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    AgentTestRun read(String runId) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * One page of an agent's runs, newest first; {@code index} is the 0-based page
     * number, so page {@code index} starts at row {@code index * limit}.
     */
    List<AgentTestRun> listByAgent(String agentId, int index, int limit) throws IResourceStore.ResourceStoreException;

    /** Runs in {@code status}, newest first, at most {@code limit}. */
    List<AgentTestRun> listByStatus(AgentTestRun.Status status, int limit) throws IResourceStore.ResourceStoreException;

    /**
     * Closed runs whose test conversations still have to be deleted
     * ({@link AgentTestRun#CLEANUP_PENDING}), newest first, at most {@code limit}.
     */
    List<AgentTestRun> listAwaitingCleanup(int limit) throws IResourceStore.ResourceStoreException;

    /**
     * Runs this principal started or cancelled, each once, newest first, at most
     * {@code limit}.
     */
    List<AgentTestRun> listNaming(String person, int limit) throws IResourceStore.ResourceStoreException;

    /**
     * Replaces {@code person} with {@code pseudonym} on every run that names it as
     * the principal that started or cancelled it. A run of theirs still
     * {@code RUNNING} is closed as {@code ABORTED}, because the node executing it
     * would write the name back with the final record; that node notices and stops.
     * Unless its conversations are to be kept, that run is then listed by
     * {@link #listAwaitingCleanup} until they are deleted.
     *
     * @return how many runs were changed
     */
    int pseudonymize(String person, String pseudonym) throws IResourceStore.ResourceStoreException;

    /**
     * Deletes all but the {@code keep} newest runs of {@code agentId}. An older run
     * stays while it is running, while its test conversations still have to be
     * deleted, and while its record cannot be read.
     *
     * @return how many were deleted
     */
    int pruneOlderRuns(String agentId, int keep) throws IResourceStore.ResourceStoreException;
}
