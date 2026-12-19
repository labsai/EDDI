/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

/**
 * Fired by {@link DocumentJobService#request} when a job was queued (new or
 * re-opened), so that this node's runner may start it at once rather than at
 * the next sweep. Only a nudge: the job is claimed through the same
 * compare-and-set as by the sweeper, and nothing rests on the event being
 * delivered.
 *
 * @param jobId
 *            the queued job
 * @since 6.8.0
 */
public record DocumentJobRequested(String jobId) {
}
