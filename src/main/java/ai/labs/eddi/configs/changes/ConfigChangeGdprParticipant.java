/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Joins GDPR erasure and export for the configuration change log.
 * <p>
 * A row names its actor, the principal that made the change, and holds the note
 * that person wrote. Rows outlive the resource they describe, so nothing else
 * reaches them. Erasure keeps the row, because what changed, when and how is
 * not personal, but names the same keyed pseudonym the audit ledger and the
 * database logs use instead of the person, and drops the note. The export
 * carries the rows the person wrote.
 */
@ApplicationScoped
public class ConfigChangeGdprParticipant implements IGdprParticipant {

    /** An export carries at most this many rows. */
    static final int MAX_EXPORTED_CHANGES = 10_000;

    private final IConfigChangeStore store;
    private final GdprPseudonymizer pseudonymizer;

    @Inject
    public ConfigChangeGdprParticipant(IConfigChangeStore store, GdprPseudonymizer pseudonymizer) {
        this.store = store;
        this.pseudonymizer = pseudonymizer;
    }

    @Override
    public String name() {
        return "configChanges";
    }

    @Override
    public long erase(String userId) {
        if (isNoPerson(userId)) {
            return 0;
        }
        return store.pseudonymizeActor(userId, pseudonymizer.pseudonymFor(userId));
    }

    @Override
    public Object export(String userId) {
        if (isNoPerson(userId)) {
            return null;
        }
        List<ConfigChange> rows = store.byActor(userId, MAX_EXPORTED_CHANGES);
        return rows.isEmpty() ? null : rows;
    }

    /**
     * {@code system} and {@code anonymous} name no person: they stand for every
     * unattributed write, so a request for either must not rewrite or export them.
     */
    private static boolean isNoPerson(String userId) {
        return userId == null || userId.isBlank() || ChangeContext.SYSTEM_ACTOR.equals(userId) || ChangeContext.ANONYMOUS_ACTOR.equals(userId);
    }
}
