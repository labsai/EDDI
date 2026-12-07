/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import java.util.List;

/**
 * A durable marker for a dynamic sub-agent whose permanent delete removed its
 * current version but left something behind: its version history, its
 * deployment records, or both. Written by the automatic teardown
 * ({@code StandaloneDynamicAgents}) and by {@code teardown_agent(delete=true)};
 * retried by {@link PendingSubAgentDeletes#sweep()} until the leftovers are
 * gone.
 * <p>
 * An <em>unconfirmed</em> marker is written when a permanent delete failed and
 * the primary could not say whether it had removed the current version: the
 * agent may be deleted (its history and records left over) or intact (only
 * undeployed). The sweep reads the primary again and either finishes the
 * cleanup or, when the configuration survived, puts back the deployment records
 * the teardown had marked undeployed ({@code restoreRecords}).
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
 * @param unconfirmed
 *            whether the delete's effect on the current version is unknown (see
 *            above)
 * @param restoreRecords
 *            the deployment records ({@code environment:version}) to mark
 *            deployed again if the configuration turns out to have survived;
 *            never {@code null}
 */
public record PendingSubAgentDelete(String agentId, boolean historyLeft, boolean recordsLeft, int attempts, long nextAttemptAtMs, boolean exhausted,
        String claimId, boolean unconfirmed, List<String> restoreRecords) {

    public PendingSubAgentDelete {
        restoreRecords = restoreRecords == null ? List.of() : List.copyOf(restoreRecords);
    }

    /** A marker for a delete known to have removed the current version. */
    public PendingSubAgentDelete(String agentId, boolean historyLeft, boolean recordsLeft, int attempts, long nextAttemptAtMs, boolean exhausted,
            String claimId) {
        this(agentId, historyLeft, recordsLeft, attempts, nextAttemptAtMs, exhausted, claimId, false, List.of());
    }
}
