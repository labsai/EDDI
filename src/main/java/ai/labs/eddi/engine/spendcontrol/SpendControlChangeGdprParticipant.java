/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.spendcontrol;

import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.spendcontrol.model.SpendControlChange;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Joins GDPR erasure and export for proposed spending-control changes, which
 * name who proposed and who decided them and hold the texts both wrote. Erasure
 * keeps the change, puts the keyed pseudonym in place of the person, drops
 * their texts and withdraws a proposal of theirs nobody decided yet. The export
 * lists the changes the person proposed or decided, with their own text only
 * and without naming the other party.
 */
@ApplicationScoped
public class SpendControlChangeGdprParticipant implements IGdprParticipant {

    private final SpendControlChangeService changes;
    private final GdprPseudonymizer pseudonymizer;

    @Inject
    public SpendControlChangeGdprParticipant(SpendControlChangeService changes, GdprPseudonymizer pseudonymizer) {
        this.changes = changes;
        this.pseudonymizer = pseudonymizer;
    }

    @Override
    public String name() {
        return "spendControlChanges";
    }

    @Override
    public long erase(String userId) {
        return ChangeContext.isNoPerson(userId) ? 0 : changes.pseudonymize(userId, pseudonymizer.pseudonymFor(userId));
    }

    @Override
    public Object export(String userId) {
        if (ChangeContext.isNoPerson(userId)) {
            return null;
        }
        List<Map<String, Object>> held = changes.changesNaming(userId).stream().map(change -> exported(change, userId)).toList();
        return held.isEmpty() ? null : held;
    }

    private static Map<String, Object> exported(SpendControlChange change, String userId) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("changeId", change.id());
        entry.put("kind", change.kind());
        entry.put("status", change.status());
        entry.put("changes", change.changes());
        if (userId.equals(change.proposedBy())) {
            entry.put("proposedAt", change.proposedAtMillis());
            entry.put("reason", change.reason());
        }
        if (userId.equals(change.decidedBy())) {
            entry.put("decidedAt", change.decidedAtMillis());
            entry.put("decisionNote", change.decisionNote());
        }
        return entry;
    }
}
