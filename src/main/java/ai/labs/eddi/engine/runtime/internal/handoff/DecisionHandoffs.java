/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal.handoff;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.HandoffPolicies;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.DecisionRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.HandoffTarget;
import ai.labs.eddi.configs.groups.model.HandoffRunState;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.SourceKind;
import ai.labs.eddi.configs.groups.model.WorkspaceHandoffs.Trigger;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.runtime.internal.handoff.HandoffResult.Outcome;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.utils.LogSanitizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic handoffs: files a task into another team when a discussion
 * completes with a matching structured decision
 * ({@code handoffConfig.onDecision}), so a VOTE winner reaches the next team
 * without relying on an LLM to remember to call the tool.
 * <p>
 * <b>Idempotent by construction.</b> Each rule's dedupe key is
 * {@code decision:<discussion>:<round>:<rule index>}, so a completion processed
 * twice (a retried persist, a resumed leg) files once. Matching is on the
 * decision's {@code type}, never on the method that produced it, so decisions
 * from any producer (VOTE, VERDICT, AGREEMENT, AWARD, a human tie-break) are
 * handled alike.
 * <p>
 * <b>Ranked handoff ({@code topN}).</b> A rule with {@code topN} files one task
 * per candidate of a VOTE: rank 1 is the decision's winner (which a moderator
 * or human tie-break may have picked from tied options), then every other
 * option that received a positive weighted total, by total descending, ties by
 * option text, so the order does not depend on how a store returned the tally
 * map. Fewer candidates than {@code topN} files what exists. Each candidate's
 * dedupe key appends a hash of the candidate, so a reprocessed completion files
 * each once even if a rank shifted. Every candidate goes through
 * {@link TeamHandoffService#file} on its own, so the receiving team's consent,
 * day caps, inbox and admission apply per task; the first refusal that would
 * refuse every later candidate as well (a day cap, a full inbox, ...) stops the
 * rule, so the top ranks get the remaining slots. A tie for first place under
 * {@code tiePolicy: NO_DECISION} is a {@code NONE} decision, which no rule
 * matches, so it files nothing; a moderator or human tie-break turns it into a
 * VOTE with a winner. Any non-VOTE decision a ranked rule matches files the
 * single task it would file without {@code topN}.
 * <p>
 * <b>Decision data is data.</b> Templates are a closed set of
 * {@code {decision.*}} placeholders substituted in one pass; the substituted
 * values are never parsed or evaluated as a template, so a winner string cannot
 * smuggle in {@code {#include}} or another placeholder.
 * <p>
 * Never throws: a handoff problem must not fail a discussion that completed.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DecisionHandoffs {

    private static final Logger LOGGER = Logger.getLogger(DecisionHandoffs.class);

    static final Pattern PLACEHOLDER = Pattern.compile("\\{decision\\.(winner|outcome|type|method|phase|candidate|rank|votes)}");
    static final int MAX_SUBSTITUTED_CHARS = 1500;
    /** The {@code totals} entry of a VOTE tally: option to weighted total. */
    static final String TALLY_TOTALS = "totals";

    /**
     * Refusals that do not depend on the candidate: once one comes back, every
     * later candidate of the same rule would be refused the same way.
     */
    private static final Set<Outcome> STOPS_RANKED_RULE = EnumSet.of(Outcome.NOT_ACCEPTED, Outcome.LOOP, Outcome.RUN_CAPPED,
            Outcome.DAY_CAPPED, Outcome.INBOX_FULL, Outcome.BACKLOG_FULL, Outcome.UNAVAILABLE);

    private final TeamHandoffService service;

    /**
     * One task a rule files: the option it is about, its 1-based rank and its
     * weighted total ({@code null} when the decision carries no tally for it).
     */
    record Candidate(String name, int rank, Double votes) {
    }

    @Inject
    public DecisionHandoffs(TeamHandoffService service) {
        this.service = service;
    }

    /**
     * Files every matching rule of {@code config}.
     *
     * @param gc
     *            the discussion that just completed
     * @param config
     *            the group config the discussion ran under
     * @param listener
     *            streaming listener, may be {@code null}
     */
    public void afterCompleted(GroupConversation gc, AgentGroupConfiguration config, GroupDiscussionEventListener listener) {
        try {
            GroupHandoffConfig handoff = config != null ? config.getHandoffConfig() : null;
            DecisionRecord decision = gc != null ? gc.getDecision() : null;
            if (handoff == null || handoff.onDecision().isEmpty() || decision == null || decision.type() == null) {
                return;
            }
            List<DecisionRule> rules = handoff.onDecision();
            for (int i = 0; i < rules.size(); i++) {
                fileRule(gc, handoff, rules.get(i), i, decision, listener);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Decision handoffs for group conversation %s failed: %s", LogSanitizer.sanitize(gc != null ? gc.getId() : null),
                    e.getMessage());
        }
    }

    private void fileRule(GroupConversation gc, GroupHandoffConfig handoff, DecisionRule rule, int index, DecisionRecord decision,
                          GroupDiscussionEventListener listener) {
        if (!rule.decisionTypes().contains(decision.type().name())) {
            return;
        }
        if (rule.requireWinner() && (decision.winner() == null || decision.winner().isBlank())) {
            return;
        }
        HandoffTarget target = handoff.targetByAlias(rule.target());
        if (target == null) {
            LOGGER.warnf("onDecision[%d] of group %s names unknown target '%s'", index, LogSanitizer.sanitize(gc.getGroupId()),
                    LogSanitizer.sanitize(rule.target()));
            return;
        }
        // Not a principal: joined with the separator so ReservedPrincipalsTest does not
        // read "decision:" as one.
        String dedupeKey = String.join(":", "decision", gc.getId(), String.valueOf(gc.getRound()), String.valueOf(index));
        // Only a VOTE is ranked: any other decision a ranked rule matches files exactly
        // what it would without topN, under the same key.
        if (rule.topN() == null || decision.type() != DecisionType.VOTE) {
            fileCandidate(gc, handoff, rule, target, decision, winnerCandidate(decision), dedupeKey, listener);
            return;
        }
        int n = Math.max(1, Math.min(rule.topN(), HandoffPolicies.MAX_TOP_N));
        for (Candidate candidate : rankedCandidates(decision, n)) {
            String candidateKey = dedupeKey + ":" + TeamHandoffService.sha256(candidate.name()).substring(0, 16);
            Outcome outcome = fileCandidate(gc, handoff, rule, target, decision, candidate, candidateKey, listener);
            if (STOPS_RANKED_RULE.contains(outcome)) {
                LOGGER.debugf("onDecision[%d] of group %s stopped at rank %d: %s", index, LogSanitizer.sanitize(gc.getGroupId()),
                        candidate.rank(), outcome);
                return;
            }
        }
    }

    private Outcome fileCandidate(GroupConversation gc, GroupHandoffConfig handoff, DecisionRule rule, HandoffTarget target,
                                  DecisionRecord decision, Candidate candidate, String dedupeKey, GroupDiscussionEventListener listener) {
        String subject = abbreviate(render(rule.subjectTemplate(), decision, candidate), 200);
        String description = abbreviate(render(rule.descriptionTemplate(), decision, candidate), handoff.maxDescriptionChars());
        HandoffRunState state = gc.handoffStateOrCreate();
        int priority = rule.priority() != null ? rule.priority() : target.defaultPriority();
        String decisionRef = decision.type().name() + (decision.decidedAtPhase() != null ? "@" + decision.decidedAtPhase() : "");

        HandoffRequest request = new HandoffRequest(SourceKind.GROUP, gc.getGroupId(), null, gc.getId(), null, gc.getUserId(), target.groupId(),
                subject,
                description, priority, Trigger.DECISION, decisionRef, null, null, state.getHop(), state.getLineage(), dedupeKey,
                handoff.maxDescriptionChars(),
                null);
        // The discussion thread runs no turn: a tainted discussion's taint is bound
        // for the filing, so the handoff and the task it becomes carry it (email plan
        // v3 §5.3).
        HandoffResult result = fileWithOrigin(gc.getOrigin(), request);

        state.recordFiled(new HandoffRunState.FiledHandoff(result.handoffId(), target.alias(), target.groupId(), result.outcome().name(), subject));
        if (listener != null) {
            try {
                listener.onTeamHandoff(new GroupConversationEventSink.TeamHandoffEvent(result.handoffId(), target.alias(), target.groupId(),
                        result.outcome().name(), null, Trigger.DECISION.name(), subject));
            } catch (RuntimeException e) {
                LOGGER.debugf("Listener rejected team_handoff event: %s", e.getMessage());
            }
        }
        return result.outcome();
    }

    private HandoffResult fileWithOrigin(String origin, HandoffRequest request) {
        try {
            return TurnOrigin.callWith(origin, () -> service.file(request));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The candidates a ranked rule files, at most {@code n}: the winner first, then
     * every other option with a positive weighted total, by total descending and
     * then by option text. Only a VOTE's tally is ranked; any other decision yields
     * its winner alone. Empty when there is neither a winner nor a voted option.
     */
    static List<Candidate> rankedCandidates(DecisionRecord decision, int n) {
        String winner = decision.winner() != null && !decision.winner().isBlank() ? decision.winner() : null;
        Map<String, Double> totals = decision.type() == DecisionType.VOTE ? totalsOf(decision) : Map.of();
        List<String> order = new ArrayList<>();
        if (winner != null) {
            order.add(winner);
        }
        totals.entrySet().stream()
                .filter(e -> e.getValue() > 0.0 && !e.getKey().equals(winner))
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> order.add(e.getKey()));
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < order.size() && i < n; i++) {
            candidates.add(new Candidate(order.get(i), i + 1, totals.get(order.get(i))));
        }
        return candidates;
    }

    /**
     * The tally's {@code totals}, read defensively: after a store round-trip it is
     * whatever map and number types the store returned, so non-numeric and
     * non-finite values are dropped rather than trusted.
     */
    static Map<String, Double> totalsOf(DecisionRecord decision) {
        if (decision.tally() == null || !(decision.tally().get(TALLY_TOTALS) instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Double> totals = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() != null && entry.getValue() instanceof Number number && Double.isFinite(number.doubleValue())) {
                totals.put(entry.getKey().toString(), number.doubleValue());
            }
        }
        return totals;
    }

    /** The single-task (no {@code topN}) candidate: the winner at rank 1. */
    static Candidate winnerCandidate(DecisionRecord decision) {
        String winner = nullToEmpty(decision.winner());
        Double votes = decision.type() == DecisionType.VOTE ? totalsOf(decision).get(winner) : null;
        return new Candidate(winner, 1, votes);
    }

    /** {@link #render(String, DecisionRecord, Candidate)} for the winner. */
    static String render(String template, DecisionRecord decision) {
        return render(template, decision, winnerCandidate(decision));
    }

    /**
     * One-pass substitution of {@code {decision.*}}. {@code Matcher} appends each
     * value quoted, and the output is never scanned again.
     */
    static String render(String template, DecisionRecord decision, Candidate candidate) {
        if (template == null) {
            return "";
        }
        Map<String, String> values = Map.of("winner", nullToEmpty(decision.winner()), "outcome", nullToEmpty(decision.outcome()), "type",
                decision.type().name(), "method", nullToEmpty(decision.method()), "phase", nullToEmpty(decision.decidedAtPhase()),
                "candidate", nullToEmpty(candidate.name()), "rank", String.valueOf(candidate.rank()), "votes", formatVotes(candidate.votes()));
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = values.get(matcher.group(1));
            if (value.length() > MAX_SUBSTITUTED_CHARS) {
                value = value.substring(0, MAX_SUBSTITUTED_CHARS);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** {@code 3} for a whole total, {@code 2.75} otherwise, empty for none. */
    static String formatVotes(Double votes) {
        if (votes == null) {
            return "";
        }
        if (votes == Math.rint(votes) && Math.abs(votes) < 1e15) {
            return String.valueOf(votes.longValue());
        }
        return String.format(Locale.ROOT, "%.2f", votes);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, Math.max(0, max - 1)) + "…";
    }
}
