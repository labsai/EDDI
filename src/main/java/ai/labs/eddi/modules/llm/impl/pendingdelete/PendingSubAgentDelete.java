/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

/**
 * A durable marker for a dynamic sub-agent whose permanent delete removed its
 * current version but left something behind: its version history, its
 * deployment records, or both. Written by the automatic teardown
 * ({@code StandaloneDynamicAgents}) and by {@code teardown_agent(delete=true)};
 * retried by {@link PendingSubAgentDeletes#sweep()} until the leftovers are
 * gone.
 * <p>
 * Holds ids and counters only — no user id, no conversation id, no error text —
 * so it carries no personal data and needs no GDPR erasure handling of its own.
 *
 * @param agentId
 *            the deleted agent
 * @param historyLeft
 *            whether its version history may still be stored
 * @param recordsLeft
 *            whether its deployment records may still be stored
 * @param attempts
 *            failed retries so far
 * @param nextAttemptAtMs
 *            when the next retry is due (epoch millis); while a sweep holds the
 *            marker, when its claim lapses
 * @param exhausted
 *            whether retrying has stopped after the configured number of
 *            attempts; the marker then stays for an administrator
 * @param claimId
 *            the claim of the sweep currently retrying it, or {@code null}
 */
public record PendingSubAgentDelete(String agentId, boolean historyLeft, boolean recordsLeft, int attempts, long nextAttemptAtMs, boolean exhausted,
        String claimId) {
}
