/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.gdpr.UserDataExport;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for the configuration change log.
 * <p>
 * A row names its actor, the principal that made the change, and holds the note
 * that person wrote. Rows outlive the resource they describe, so nothing else
 * reaches them. Erasure keeps the row, because what changed, when and how is
 * not personal, but names the same keyed pseudonym the audit ledger and the
 * database logs use instead of the person, and drops the note. The export
 * carries the rows the person wrote under {@code changes}, newest first; past
 * {@link #MAX_EXPORTED_CHANGES} the section is marked
 * {@link UserDataExport#SECTION_TRUNCATED}, which makes the bundle incomplete.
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
        // One more than the cap, to know whether the cap cut anything off.
        List<ConfigChange> held = store.byActor(userId, MAX_EXPORTED_CHANGES + 1);
        if (held.isEmpty()) {
            return null;
        }
        boolean truncated = held.size() > MAX_EXPORTED_CHANGES;
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("changes", truncated ? held.subList(0, MAX_EXPORTED_CHANGES) : held);
        section.put(UserDataExport.SECTION_TRUNCATED, truncated);
        return section;
    }

    /**
     * {@code system} and {@code anonymous} name no person: they stand for every
     * unattributed write, so a request for either must not rewrite or export them.
     */
    private static boolean isNoPerson(String userId) {
        return userId == null || userId.isBlank() || ChangeContext.SYSTEM_ACTOR.equals(userId) || ChangeContext.ANONYMOUS_ACTOR.equals(userId);
    }
}
