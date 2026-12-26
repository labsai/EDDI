/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.gdpr.ErasedSubjects;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.hitl.oversight.analytics.ApprovalDecision;
import ai.labs.eddi.engine.hitl.oversight.analytics.IApprovalDecisionStore;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyState;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyState.Recommendation;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyState.Suspension;
import ai.labs.eddi.engine.hitl.oversight.autonomy.IAutonomyStateStore;
import ai.labs.eddi.engine.hitl.oversight.samples.IAuditSampleStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static ai.labs.eddi.engine.gdpr.ThirdPartyIdentifiers.keepOwn;

/**
 * GDPR erasure and export of the oversight stores.
 * <ul>
 * <li><b>Audit samples</b> of the user's conversations are deleted (they hold
 * redacted arguments); where the user was the reviewer, the reviewer becomes
 * the ledger's pseudonym.</li>
 * <li><b>Decision facts</b> stay — they hold no content and keep analytics
 * correct — but lose the user: their conversations' rows drop the
 * {@code userId}, their own decisions get the pseudonym as decider.</li>
 * <li><b>Autonomy state</b>: who applied, dismissed, suspended or lifted
 * becomes the pseudonym.</li>
 * </ul>
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class OversightGdprParticipant implements IGdprParticipant {

    static final int MAX_EXPORTED_ROWS = 10_000;
    static final int MAX_STATES = 100_000;

    private final IApprovalDecisionStore decisionStore;
    private final IAuditSampleStore sampleStore;
    private final IAutonomyStateStore stateStore;
    private final AuditLedgerService ledger;

    @Inject
    public OversightGdprParticipant(IApprovalDecisionStore decisionStore, IAuditSampleStore sampleStore, IAutonomyStateStore stateStore,
            AuditLedgerService ledger) {
        this.decisionStore = decisionStore;
        this.sampleStore = sampleStore;
        this.stateStore = stateStore;
        this.ledger = ledger;
    }

    @Override
    public String name() {
        return "hitlOversight";
    }

    @Override
    public long erase(String userId) {
        String pseudonym = ledger.pseudonymOf(userId);
        long changed = sampleStore.deleteByUser(userId);
        changed += sampleStore.pseudonymizeReviewer(userId, pseudonym);
        changed += decisionStore.eraseUser(userId, pseudonym);
        // Each channel form gets its own pseudonym, the one the approval projector
        // writes when it rebuilds a row that names that form (it sees the form, and
        // a Slack form cannot be traced back to the user id): an erased row and a
        // rebuilt one then name the decider alike.
        Map<String, String> channelPseudonyms = new LinkedHashMap<>();
        for (String channelId : channelDeciderIds(userId)) {
            channelPseudonyms.put(channelId, ledger.pseudonymOf(channelId));
        }
        for (var channel : channelPseudonyms.entrySet()) {
            changed += decisionStore.eraseDecider(channel.getKey(), channel.getValue());
            changed += sampleStore.pseudonymizeReviewer(channel.getKey(), channel.getValue());
        }
        for (AutonomyState state : stateStore.list(null, MAX_STATES)) {
            AutonomyState next = pseudonymize(state, userId, pseudonym);
            for (var channel : channelPseudonyms.entrySet()) {
                next = pseudonymize(next, channel.getKey(), channel.getValue());
            }
            if (next != state && stateStore.save(next, state.version()).isPresent()) {
                changed++;
            }
        }
        return changed;
    }

    @Override
    public Object export(String userId) {
        var export = new LinkedHashMap<String, Object>();
        // A row reached by the subject's id can name someone else: the reviewer of a
        // sample of their conversation, the approver of a pause in it, or — for a
        // decision the subject made — the owner of the conversation it was made in.
        // Those identifiers are masked (Art. 15(4)); the subject's own are kept.
        var samples = sampleStore.readByUser(userId, MAX_EXPORTED_ROWS).stream()
                .map(s -> s.withColumns(keepOwn(s.userId(), userId), keepOwn(s.reviewedBy(), userId), s.status(), s.version()))
                .toList();
        if (!samples.isEmpty()) {
            export.put("auditSamples", samples);
        }
        // By row id, so a decision the user made on their own conversation through a
        // channel is exported once. The subject's channel forms (mcp:<user>,
        // slack:<id>) are the subject's own and stay; everyone else is masked.
        List<String> channelIds = channelDeciderIds(userId);
        var decisions = new LinkedHashMap<String, ApprovalDecision>();
        for (ApprovalDecision row : decisionStore.readByUser(userId, MAX_EXPORTED_ROWS)) {
            decisions.putIfAbsent(row.id(), maskOthers(row, userId, channelIds));
        }
        for (String channelId : channelIds) {
            for (ApprovalDecision row : decisionStore.readByDecider(channelId, MAX_EXPORTED_ROWS)) {
                if (decisions.size() < MAX_EXPORTED_ROWS) {
                    decisions.putIfAbsent(row.id(), maskOthers(row, userId, channelIds));
                }
            }
        }
        if (!decisions.isEmpty()) {
            export.put("approvalDecisions", List.copyOf(decisions.values()));
        }
        return export.isEmpty() ? null : export;
    }

    /**
     * {@code row} with every identifier that is not the subject's masked (Art.
     * 15(4)): the subject's own id and their channel forms stay, the conversation
     * owner of a decision they made elsewhere does not.
     */
    static ApprovalDecision maskOthers(ApprovalDecision row, String userId, List<String> channelIds) {
        return row.withPersonalFields(keepOwnForm(row.userId(), userId, channelIds), keepOwnForm(row.decidedBy(), userId, channelIds));
    }

    private static String keepOwnForm(String value, String userId, List<String> channelIds) {
        return value != null && channelIds.contains(value) ? value : keepOwn(value, userId);
    }

    /**
     * The other forms {@code userId} is recorded in as the one who decided,
     * reviewed, suspended or lifted, through a channel and not over REST
     * ({@link ErasedSubjects#channelForms}). Matching only the bare id left those
     * rows naming the erased person, and out of their export, while the erasure
     * reported success.
     */
    static List<String> channelDeciderIds(String userId) {
        return ErasedSubjects.channelForms(userId);
    }

    static AutonomyState pseudonymize(AutonomyState state, String userId, String pseudonym) {
        AutonomyState next = state;
        Recommendation r = state.recommendation();
        if (r != null && (userId.equals(r.appliedBy()) || userId.equals(r.dismissedBy()))) {
            next = next.withRecommendation(new Recommendation(r.id(), r.kind(), r.status(), r.computedAt(), r.basedOnAgentVersion(),
                    r.evidence(), r.pattern(), r.applicable(), r.proposedHitlConfig(), r.changes(), r.leavesNoGate(),
                    swap(r.appliedBy(), userId, pseudonym), r.appliedAt(), r.resultingAgentVersion(), swap(r.dismissedBy(), userId, pseudonym),
                    r.dismissedAt(), r.dismissNote()));
        }
        Suspension s = state.suspension();
        if (s != null && (userId.equals(s.suspendedBy()) || userId.equals(s.liftedBy()))) {
            next = next.withSuspension(new Suspension(s.active(), s.pattern(), s.since(), s.trigger(), s.triggerRef(), s.reasonCode(),
                    swap(s.suspendedBy(), userId, pseudonym), swap(s.liftedBy(), userId, pseudonym), s.liftedAt(), s.liftNote(),
                    s.permanentFromVersion()));
        }
        return next;
    }

    private static String swap(String value, String userId, String pseudonym) {
        return Objects.equals(value, userId) ? pseudonym : value;
    }
}
