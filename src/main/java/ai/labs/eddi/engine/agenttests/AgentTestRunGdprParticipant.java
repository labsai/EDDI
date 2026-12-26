/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import java.util.ArrayList;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for agent test runs, which name the principal
 * that started them and the one that cancelled them. Erasure keeps the run,
 * whose results are about the agent, and puts the keyed pseudonym in place of
 * the person; a run of theirs that is still executing is stopped. The export
 * lists the runs the person started or cancelled, without their results and
 * without anybody else's name.
 */
@ApplicationScoped
public class AgentTestRunGdprParticipant implements IGdprParticipant {

    /** An export carries at most this many runs. */
    static final int MAX_EXPORTED_RUNS = 10_000;

    private final IAgentTestRunStore store;
    private final GdprPseudonymizer pseudonymizer;

    @Inject
    public AgentTestRunGdprParticipant(IAgentTestRunStore store, GdprPseudonymizer pseudonymizer) {
        this.store = store;
        this.pseudonymizer = pseudonymizer;
    }

    @Override
    public String name() {
        return "agentTestRuns";
    }

    @Override
    public long erase(String userId) throws IResourceStore.ResourceStoreException {
        return ChangeContext.isNoPerson(userId) ? 0 : store.pseudonymize(userId, pseudonymizer.pseudonymFor(userId));
    }

    @Override
    public Object export(String userId) throws IResourceStore.ResourceStoreException {
        if (ChangeContext.isNoPerson(userId)) {
            return null;
        }
        // One more than the cap, to know whether the cap cut anything off.
        List<AgentTestRun> held = store.listNaming(userId, MAX_EXPORTED_RUNS + 1);
        if (held.isEmpty()) {
            return null;
        }
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("runs", held.stream().limit(MAX_EXPORTED_RUNS).map(run -> exported(run, userId)).toList());
        section.put(UserDataExport.SECTION_TRUNCATED, held.size() > MAX_EXPORTED_RUNS);
        return section;
    }

    private static Map<String, Object> exported(AgentTestRun run, String person) {
        List<String> did = new ArrayList<>();
        if (person.equals(run.startedBy())) {
            did.add("started");
        }
        if (AgentTestRun.cancelledText(person).equals(run.error())) {
            did.add("cancelled");
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("runId", run.id());
        entry.put("suiteName", run.suiteName());
        entry.put("agentId", run.agentId());
        entry.put("you", did);
        entry.put("status", run.status());
        entry.put("startedAt", run.startedAt());
        entry.put("finishedAt", run.finishedAt());
        return entry;
    }
}
