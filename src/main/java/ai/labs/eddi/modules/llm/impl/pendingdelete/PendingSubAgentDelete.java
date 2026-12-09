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
 * ({@code StandaloneDynamicAgents}), by {@code teardown_agent(delete=true)} and
 * by a discussion's ephemeral cleanup; retried by
 * {@link PendingSubAgentDeletes#sweep()} until the leftovers are gone.
 * <p>
 * Every permanent delete first writes an <em>intent</em>: an
 * <em>unconfirmed</em> marker carrying {@code intentId}, before anything is
 * deleted. Whatever happens after it — the delete fails, the process dies, the
 * marker update after the delete fails — the sweep owns the outcome: it reads
 * the primary and either finishes the cleanup or, when the configuration
 * survived, puts back the deployment records the teardown had marked undeployed
 * ({@code restoreRecords}) and drops the marker. A teardown that finishes
 * clears its intent ({@code intentId}) or turns it into a plain marker naming
 * what is left.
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
 *            the deployment records ({@code environment:version:writeToken}) to
 *            mark deployed again if the configuration turns out to have
 *            survived — each only while it still carries the token the teardown
 *            stamped on it, so a newer deploy or undeploy decision wins; never
 *            {@code null}
 * @param intentId
 *            the teardown whose intent this marker last recorded, or
 *            {@code null}; only that teardown may clear it
 */
public record PendingSubAgentDelete(String agentId, boolean historyLeft, boolean recordsLeft, int attempts, long nextAttemptAtMs, boolean exhausted,
        String claimId, boolean unconfirmed, List<String> restoreRecords, String intentId) {

    public PendingSubAgentDelete {
        restoreRecords = restoreRecords == null ? List.of() : List.copyOf(restoreRecords);
    }

    /** A marker no teardown is working on. */
    public PendingSubAgentDelete(String agentId, boolean historyLeft, boolean recordsLeft, int attempts, long nextAttemptAtMs, boolean exhausted,
            String claimId, boolean unconfirmed, List<String> restoreRecords) {
        this(agentId, historyLeft, recordsLeft, attempts, nextAttemptAtMs, exhausted, claimId, unconfirmed, restoreRecords, null);
    }

    /** A marker for a delete known to have removed the current version. */
    public PendingSubAgentDelete(String agentId, boolean historyLeft, boolean recordsLeft, int attempts, long nextAttemptAtMs, boolean exhausted,
            String claimId) {
        this(agentId, historyLeft, recordsLeft, attempts, nextAttemptAtMs, exhausted, claimId, false, List.of(), null);
    }
}
