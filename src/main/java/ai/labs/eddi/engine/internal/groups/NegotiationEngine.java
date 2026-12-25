/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.NegotiationConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.Concession;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.NegotiationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.Proposal;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.utils.LogSanitizer;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.jboss.logging.Logger;

import java.util.stream.Collectors;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The negotiation protocol's state machine (I11): parses PROPOSAL and BARGAIN
 * turns into {@link NegotiationState} mutations, detects unanimous agreement,
 * and renders the ledger every bargaining turn is held accountable to.
 * <p>
 * EDDI's other decision forms are win/lose; this is the <b>trade</b> form. The
 * typed structure — every acceptance names a proposal id, every concession
 * names what was received in return, and the ledger is quoted back into every
 * turn — is precisely what stops sycophantic instant-agreement: an agent cannot
 * "agree" without signing a specific set of terms on the record.
 * <p>
 * Parse discipline mirrors {@link VoteTallyEngine}: three tiers (strict JSON →
 * JSON embedded in prose/fence → give up), {@code FAIL_ON_TRAILING_TOKENS}, and
 * an unreadable turn is prose with NO state effect (WARN) — never a guessed
 * acceptance.
 *
 * @author ginccc
 */
public final class NegotiationEngine {

    private static final Logger LOGGER = Logger.getLogger(NegotiationEngine.class);

    /** The mechanism tag on an AGREEMENT reached by unanimous acceptance. */
    public static final String METHOD_NEGOTIATION = "negotiation";
    /**
     * The mechanism tag on a VERDICT the moderator arbitrated after failed
     * bargaining.
     */
    public static final String METHOD_ARBITRATION = "arbitration";

    /**
     * Terms are quoted into every turn's ledger — bound the quoting, not the entry.
     */
    static final int MAX_QUOTED_TERMS_CHARS = 600;

    /**
     * M-G1 defaults (configurable through
     * {@code AgentGroupConfiguration.negotiationConfig}). The ledger is quoted into
     * every later PROPOSAL/BARGAIN/SYNTHESIS turn, and a model can emit any number
     * of array entries in one reply — without caps a single turn grew every later
     * prompt without bound. The rendering window also bounds a ledger stored before
     * the caps existed.
     */
    static final int MAX_CONCESSIONS_PER_MOVE = NegotiationConfig.DEFAULT_MAX_PER_MOVE;
    static final int MAX_LEDGER_CONCESSIONS = NegotiationConfig.DEFAULT_MAX_LEDGER;
    static final int MAX_RENDERED_CONCESSIONS = NegotiationConfig.DEFAULT_MAX_RENDERED;

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private NegotiationEngine() {
    }

    /**
     * One parsed BARGAIN turn. Any of the parts may be absent; a turn that carries
     * none of them is a non-move.
     */
    record BargainMove(String accept, String proposalTerms, List<ParsedConcession> concessions) {
    }

    record ParsedConcession(String gaveUp, String inReturnFor) {
    }

    /**
     * Applies one completed PROPOSAL/BARGAIN repeat to the negotiation state.
     * <p>
     * PROPOSAL entries: the whole turn is the proposal's terms (String v1). BARGAIN
     * entries: the JSON contract — {@code accept} joins an OPEN proposal's
     * signatories (and abandons the signer's own open offer), {@code proposal}
     * supersedes the mover's own open proposals, withdraws their signatures from
     * everyone else's, and puts new terms on the table; {@code concessions} append
     * to the ledger. A turn carrying BOTH {@code accept} and {@code proposal} is
     * resolved for the proposal — the accept is ignored with a WARN, because new
     * terms mean the mover is not settling on existing ones. An unparseable BARGAIN
     * turn is prose with no state effect.
     *
     * @param transcriptOffset
     *            absolute transcript index of the repeat's first entry — what turns
     *            a position in {@code repeatEntries} into the signed entry index an
     *            acceptance records
     */
    public static void applyRepeat(GroupConversation gc, List<TranscriptEntry> repeatEntries,
                                   int transcriptOffset, int round) {
        applyRepeat(gc, repeatEntries, transcriptOffset, round, null);
    }

    /**
     * As {@link #applyRepeat(GroupConversation, List, int, int)}, under the group's
     * ledger bounds ({@code null} = defaults).
     */
    public static void applyRepeat(GroupConversation gc, List<TranscriptEntry> repeatEntries,
                                   int transcriptOffset, int round, NegotiationConfig config) {
        if (repeatEntries == null || repeatEntries.isEmpty()) {
            return;
        }
        NegotiationConfig bounds = config != null ? config : new NegotiationConfig();
        NegotiationState state = gc.negotiationState();
        for (int i = 0; i < repeatEntries.size(); i++) {
            TranscriptEntry entry = repeatEntries.get(i);
            if (entry == null || entry.content() == null || entry.content().isBlank()) {
                continue;
            }
            int entryIndex = transcriptOffset + i;
            if (entry.type() == TranscriptEntryType.PROPOSAL) {
                addProposal(state, entry.speakerAgentId(), entry.content().trim(), round, entryIndex);
            } else if (entry.type() == TranscriptEntryType.BARGAIN) {
                BargainMove move = parseBargain(entry.content(), bounds.maxConcessionsPerMove());
                if (move == null) {
                    LOGGER.warnf("Group %s: unparseable BARGAIN turn from '%s' — prose only, no state effect",
                            LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(entry.speakerAgentId()));
                    continue;
                }
                applyMove(gc, state, entry.speakerAgentId(), move, round, entryIndex, bounds.maxLedgerConcessions());
            }
        }
    }

    /**
     * Three-tier BARGAIN parse. {@code null} = not a readable move.
     */
    static BargainMove parseBargain(String content) {
        return parseBargain(content, MAX_CONCESSIONS_PER_MOVE);
    }

    static BargainMove parseBargain(String content, int maxConcessionsPerMove) {
        JsonNode node = readJson(content);
        if (node == null) {
            node = EmbeddedJson.soleObjectWithAnyField(content, NegotiationEngine::readJson, "accept", "proposal", "concessions");
        }
        if (node == null || !node.isObject()) {
            return null;
        }
        String accept = node.path("accept").isTextual() && !node.path("accept").asText().isBlank()
                ? node.path("accept").asText().trim()
                : null;
        String proposalTerms = null;
        JsonNode proposal = node.path("proposal");
        if (proposal.isObject() && proposal.path("terms").isTextual() && !proposal.path("terms").asText().isBlank()) {
            proposalTerms = proposal.path("terms").asText().trim();
        }
        List<ParsedConcession> concessions = new ArrayList<>();
        if (node.path("concessions").isArray()) {
            for (JsonNode c : node.path("concessions")) {
                String gaveUp = c.path("gaveUp").isTextual() ? c.path("gaveUp").asText().trim() : null;
                String inReturnFor = c.path("inReturnFor").isTextual() ? c.path("inReturnFor").asText().trim() : null;
                // The rule IS the structure: a concession that does not name what
                // was received in return is not recorded.
                if (gaveUp != null && !gaveUp.isBlank() && inReturnFor != null && !inReturnFor.isBlank()) {
                    // Stored bounded, not just quoted bounded: the ledger is persisted
                    // on the discussion document and rides the decision's tally.
                    concessions.add(new ParsedConcession(truncate(gaveUp), truncate(inReturnFor)));
                    if (concessions.size() >= maxConcessionsPerMove) {
                        break;
                    }
                }
            }
        }
        if (accept == null && proposalTerms == null && concessions.isEmpty()) {
            return null;
        }
        return new BargainMove(accept, proposalTerms, concessions);
    }

    private static void applyMove(GroupConversation gc, NegotiationState state, String agentId, BargainMove move,
                                  int round, int entryIndex, int maxLedgerConcessions) {
        boolean counterProposal = move.proposalTerms() != null;
        if (move.accept() != null && counterProposal) {
            // Contradictory intent, resolved deterministically: new terms mean the
            // mover is NOT settling on existing ones. Honoring the accept would
            // record a signature the same turn walks away from.
            LOGGER.warnf("Group %s: '%s' sent accept AND a counter-proposal in one turn — the counter-proposal wins, "
                    + "the accept is ignored", LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(agentId));
        } else if (move.accept() != null) {
            Proposal target = findById(state, move.accept());
            if (target == null || !GroupConversation.PROPOSAL_OPEN.equals(target.status())) {
                LOGGER.warnf("Group %s: '%s' accepted %s proposal '%s' — ignored",
                        LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(agentId),
                        target == null ? "unknown" : "non-open", LogSanitizer.sanitize(move.accept()));
            } else if (!target.acceptedBy().contains(agentId)) {
                List<String> acceptedBy = new ArrayList<>(target.acceptedBy());
                acceptedBy.add(agentId);
                Map<String, Integer> indices = new LinkedHashMap<>(target.acceptanceEntryIndices());
                indices.put(agentId, entryIndex);
                state.replaceProposal(target, new Proposal(target.id(), target.byAgentId(), target.round(),
                        target.terms(), target.status(), List.copyOf(acceptedBy), Map.copyOf(indices)));
                // Signing someone else's terms abandons the signer's own live
                // offer — the symmetric half of addProposal's withdrawal rule: any
                // move that puts an agent's name on new terms removes their
                // competing one from the table. And it withdraws the signer's
                // signature from every OTHER open proposal: an agent stands behind
                // one set of terms at a time. Without that, a signature given to p1
                // and then superseded by an accept of p2 still counted toward p1's
                // unanimity — recording an AGREEMENT on terms the signer had left.
                for (Proposal other : state.getProposals()) {
                    if (!GroupConversation.PROPOSAL_OPEN.equals(other.status()) || other.id().equals(target.id())) {
                        continue;
                    }
                    if (other.byAgentId().equals(agentId)) {
                        state.replaceProposal(other, new Proposal(other.id(), other.byAgentId(), other.round(), other.terms(),
                                GroupConversation.PROPOSAL_SUPERSEDED, other.acceptedBy(), other.acceptanceEntryIndices()));
                    } else if (other.acceptedBy().contains(agentId)) {
                        state.replaceProposal(other, withoutSignature(other, agentId));
                    }
                }
            }
        }
        Proposal added = null;
        if (counterProposal) {
            added = addProposal(state, agentId, move.proposalTerms(), round, entryIndex);
        }
        List<ParsedConcession> concessions = move.concessions();
        for (int i = 0; i < concessions.size(); i++) {
            if (state.getConcessions().size() >= maxLedgerConcessions) {
                int dropped = concessions.size() - i;
                // Counted, not just logged: the outcome quotes the ledger, and a
                // truncated ledger presented as the whole record would misstate what
                // was conceded.
                state.recordDroppedConcessions(dropped);
                LOGGER.warnf("Group %s: the concession ledger is full (%d) — %d further concession(s) from '%s' not recorded",
                        LogSanitizer.sanitize(gc.getId()), maxLedgerConcessions, dropped, LogSanitizer.sanitize(agentId));
                break;
            }
            ParsedConcession c = concessions.get(i);
            state.addConcession(new Concession(agentId, round, c.gaveUp(), c.inReturnFor(),
                    added != null ? added.id() : null));
        }
    }

    /**
     * Puts new terms on the table. Because a new offer means the mover has moved,
     * it does two withdrawals first: the proposer's own OPEN proposals are
     * SUPERSEDED (one live offer per agent), and the proposer's <b>signatures on
     * every other open proposal are withdrawn</b> — otherwise a proposal could
     * reach "unanimity" on a signature its signatory abandoned turns ago, which is
     * exactly the stale-agreement failure the typed ledger exists to prevent. The
     * proposer then signs their own terms implicitly (the authoring entry is the
     * signature).
     */
    private static Proposal addProposal(NegotiationState state, String agentId, String terms, int round, int entryIndex) {
        for (Proposal p : state.getProposals()) {
            if (!GroupConversation.PROPOSAL_OPEN.equals(p.status())) {
                continue;
            }
            if (p.byAgentId().equals(agentId)) {
                state.replaceProposal(p, new Proposal(p.id(), p.byAgentId(), p.round(), p.terms(),
                        GroupConversation.PROPOSAL_SUPERSEDED, p.acceptedBy(), p.acceptanceEntryIndices()));
            } else if (p.acceptedBy().contains(agentId)) {
                state.replaceProposal(p, withoutSignature(p, agentId));
            }
        }
        Proposal proposal = new Proposal("p" + (state.getProposals().size() + 1), agentId, round, terms,
                GroupConversation.PROPOSAL_OPEN, List.of(agentId), Map.of(agentId, entryIndex));
        state.addProposal(proposal);
        return proposal;
    }

    private static Proposal withoutSignature(Proposal p, String agentId) {
        List<String> acceptedBy = new ArrayList<>(p.acceptedBy());
        acceptedBy.remove(agentId);
        Map<String, Integer> indices = new LinkedHashMap<>(p.acceptanceEntryIndices());
        indices.remove(agentId);
        return new Proposal(p.id(), p.byAgentId(), p.round(), p.terms(), p.status(), List.copyOf(acceptedBy),
                Map.copyOf(indices));
    }

    private static Proposal findById(NegotiationState state, String id) {
        return state.getProposals().stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
    }

    /**
     * Unanimous agreement: every participant other than the moderator and nested
     * {@code GROUP} members (so {@code AGENT} and {@code HUMAN} members alike) has
     * signed the SAME open proposal. Records the AGREEMENT decision — the signed
     * acceptance entries ARE the co-signatures; their transcript indices ride
     * {@code tally.signedAcceptances}, no new crypto — and returns {@code true} so
     * the caller can end the phase's repeats early (the I2 plumbing).
     */
    public static boolean checkAndRecordAgreement(GroupConversation gc, List<GroupMember> participants,
                                                  String moderatorAgentId, String phaseName) {
        NegotiationState state = gc.getNegotiation();
        if (state == null || state.getProposals().isEmpty() || participants == null || participants.isEmpty()) {
            return false;
        }
        List<String> required = participants.stream()
                .filter(Objects::nonNull)
                .filter(m -> m.memberType() != MemberType.GROUP)
                .map(GroupMember::agentId)
                .filter(Objects::nonNull)
                .filter(id -> !id.equals(moderatorAgentId))
                .distinct()
                .toList();
        if (required.isEmpty()) {
            return false;
        }
        for (Proposal p : state.getProposals()) {
            if (!GroupConversation.PROPOSAL_OPEN.equals(p.status())) {
                continue;
            }
            if (p.acceptedBy().containsAll(required)) {
                Map<String, Object> tally = new LinkedHashMap<>();
                tally.put("proposalId", p.id());
                tally.put("proposedBy", p.byAgentId());
                tally.put("terms", p.terms());
                tally.put("signedAcceptances", p.acceptanceEntryIndices());
                tally.put("concessions", state.getConcessions().stream().map(c -> {
                    Map<String, Object> line = new LinkedHashMap<>();
                    line.put("by", c.byAgentId());
                    line.put("gaveUp", c.gaveUp());
                    line.put("inReturnFor", c.inReturnFor());
                    return line;
                }).toList());
                if (state.getDroppedConcessions() > 0) {
                    tally.put("concessionsNotRecorded", state.getDroppedConcessions());
                }
                String outcome = "Agreement on proposal %s (by %s), signed by all %d participants: %s%s".formatted(
                        oneLine(p.id()), oneLine(p.byAgentId()), required.size(), quoted(p.terms()),
                        ledgerSummary(state));
                // Carrying dissents: a dissent round that ran before the agreement
                // recorded positions this record must not erase.
                PhaseExecutionEngine.setDecisionCarryingDissents(gc, new DecisionRecord(DecisionType.AGREEMENT, outcome,
                        p.id(), tally, List.of(), METHOD_NEGOTIATION, phaseName, null));
                LOGGER.infof("Group %s: negotiation reached agreement on proposal %s",
                        LogSanitizer.sanitize(gc.getId()), p.id());
                return true;
            }
        }
        return false;
    }

    /**
     * The outcome's ledger clause — empty when nothing was conceded, and naming the
     * concessions the full ledger dropped so a capped ledger is never presented as
     * the complete record.
     */
    static String ledgerSummary(NegotiationState state) {
        int recorded = state.getConcessions().size();
        int dropped = state.getDroppedConcessions();
        if (recorded == 0 && dropped == 0) {
            return "";
        }
        String summary = " — " + recorded + " concession(s) on the ledger";
        if (dropped > 0) {
            summary += ", " + dropped + " further concession(s) not recorded (ledger full)";
        }
        return summary + ".";
    }

    /**
     * Records the moderator's arbitration as the discussion's VERDICT (I11) — the
     * bargaining failed, so the last arbitration entry's prose is the decision.
     * Never overwrites a real decision — but a {@code NONE} record is not one: a
     * dissent round creates it only to hold the minority positions, and the verdict
     * replaces it while keeping those dissents.
     */
    public static void recordArbitration(GroupConversation gc, List<TranscriptEntry> repeatEntries, String phaseName) {
        if (repeatEntries == null || (gc.getDecision() != null && gc.getDecision().type() != DecisionType.NONE)) {
            return;
        }
        repeatEntries.stream()
                .filter(e -> e != null && e.type() == TranscriptEntryType.SYNTHESIS && e.content() != null
                        && !e.content().isBlank())
                .reduce((first, second) -> second)
                .ifPresent(e -> PhaseExecutionEngine.setDecisionCarryingDissents(gc, new DecisionRecord(DecisionType.VERDICT,
                        e.content(), null, null, List.of(), METHOD_ARBITRATION, phaseName, null)));
    }

    /**
     * Renders the negotiation state into a turn's input: open proposals (with ids,
     * so an acceptance can name one) and the concession ledger. Appended to
     * PROPOSAL/BARGAIN turns and to negotiation SYNTHESIS turns (arbitration and
     * final synthesis quote the ledger); a no-op for every other phase or when
     * there is no state yet.
     */
    public static String appendStateIfRelevant(String input, GroupConversation gc, DiscussionPhase phase) {
        return appendStateIfRelevant(input, gc, phase, null);
    }

    /**
     * As
     * {@link #appendStateIfRelevant(String, GroupConversation, DiscussionPhase)},
     * quoting at most the group's configured ledger window ({@code null} =
     * defaults).
     */
    public static String appendStateIfRelevant(String input, GroupConversation gc, DiscussionPhase phase,
                                               NegotiationConfig config) {
        return appendStateIfRelevant(input, gc, phase, config, null);
    }

    /**
     * As
     * {@link #appendStateIfRelevant(String, GroupConversation, DiscussionPhase, NegotiationConfig)},
     * showing an open proposal, and each signature on it, only if the transcript
     * entry that made it is trusted by {@code records} (see
     * {@link GroupSigningGuard#recordView}) as the group's readers stand now. The
     * table keeps what was admitted when it was recorded, but who reads it can
     * change since (a recruit that verifies peers joins), so it is checked again
     * here. {@code null} (or a view of readers that verify nothing) shows the table
     * as stored.
     */
    static String appendStateIfRelevant(String input, GroupConversation gc, DiscussionPhase phase,
                                        NegotiationConfig config, GroupSigningGuard.View records) {
        int maxRendered = config != null ? config.maxRenderedConcessions() : MAX_RENDERED_CONCESSIONS;
        NegotiationState state = gc.getNegotiation();
        if (state == null || (state.getProposals().isEmpty() && state.getConcessions().isEmpty())) {
            return input;
        }
        if (phase.type() != PhaseType.PROPOSAL && phase.type() != PhaseType.BARGAIN
                && phase.type() != PhaseType.SYNTHESIS) {
            return input;
        }
        var sb = new StringBuilder(input);
        sb.append("\n\nNEGOTIATION TABLE (the record — it will be quoted in the outcome):\n");
        sb.append("Open proposals:\n");
        boolean anyOpen = false;
        for (Proposal p : state.getProposals()) {
            if (GroupConversation.PROPOSAL_OPEN.equals(p.status()) && trustedEntry(records, gc, p, p.byAgentId())) {
                anyOpen = true;
                List<String> signers = p.acceptedBy().stream().filter(a -> trustedEntry(records, gc, p, a)).toList();
                sb.append("- [").append(oneLine(p.id())).append("] by ").append(oneLine(p.byAgentId()))
                        .append(" (accepted by: ").append(signers.stream().map(NegotiationEngine::oneLine).collect(Collectors.joining(", ")))
                        .append("): \"").append(quoted(p.terms())).append("\"\n");
            }
        }
        if (!anyOpen) {
            sb.append("- (none)\n");
        }
        sb.append("Concession ledger:\n");
        if (state.getConcessions().isEmpty()) {
            sb.append("- (empty)\n");
        } else {
            List<Concession> ledger = state.getConcessions().stream().filter(c -> trustedConcession(records, c)).toList();
            int withheld = state.getConcessions().size() - ledger.size();
            if (withheld > 0) {
                sb.append("- (").append(withheld).append(" concession(s) withheld: not verified)\n");
            }
            int omitted = Math.max(0, ledger.size() - maxRendered);
            if (omitted > 0) {
                sb.append("- (").append(omitted).append(" earlier concession(s) omitted)\n");
            }
            for (Concession c : ledger.subList(omitted, ledger.size())) {
                sb.append("- ").append(oneLine(c.byAgentId())).append(" gave up \"").append(quoted(c.gaveUp()))
                        .append("\" in return for \"").append(quoted(c.inReturnFor())).append("\"\n");
            }
            if (state.getDroppedConcessions() > 0) {
                sb.append("- (").append(state.getDroppedConcessions())
                        .append(" later concession(s) not recorded — the ledger is full)\n");
            }
        }
        return sb.toString();
    }

    /**
     * Whether the transcript entry by which {@code agentId} put its name to
     * {@code p} is one {@code records} trusts. An entry that cannot be found fails
     * closed when the readers verify.
     */
    private static boolean trustedEntry(GroupSigningGuard.View records, GroupConversation gc, Proposal p, String agentId) {
        if (records == null || !records.verifying()) {
            return true;
        }
        Integer index = p.acceptanceEntryIndices() != null ? p.acceptanceEntryIndices().get(agentId) : null;
        List<TranscriptEntry> transcript = gc.getTranscript();
        return index != null && index >= 0 && index < transcript.size() && records.trusts(transcript.get(index));
    }

    /**
     * Whether {@code records} lets the concession's text be quoted. A concession
     * keeps no pointer to the transcript entry it came from, so it counts only if
     * its author signs verifiably now ({@link GroupSigningGuard.View#vouchesFor})
     * or is no agent (a HUMAN member) and no stored entry of that author failed to
     * verify. Fails closed when the readers verify; with none that do, the ledger
     * shows as stored.
     */
    private static boolean trustedConcession(GroupSigningGuard.View records, Concession c) {
        if (records == null || !records.verifying()) {
            return true;
        }
        return (records.vouchesFor(c.byAgentId()) || records.hasNonAgentEntry(c.byAgentId())) && records.stored().stream().noneMatch(
                entry -> entry != null && Objects.equals(entry.speakerAgentId(), c.byAgentId()) && !records.trusts(entry));
    }

    /** Line breaks, other control characters and Unicode line separators. */
    private static final Pattern LINE_BREAKING = Pattern.compile("[\\p{Cntrl}\u2028\u2029\u0085]+");

    /**
     * {@code value} on one line: every run of line breaks and control characters
     * becomes a space. A member's own text, quoted into the rendered record, then
     * stays inside the entry it belongs to.
     */
    static String oneLine(String value) {
        return value == null ? "" : LINE_BREAKING.matcher(value).replaceAll(" ").strip();
    }

    /**
     * {@code value} as the record quotes it between double quotes: on one line
     * ({@link #oneLine}), its own double quotes turned into single ones so the
     * quotation ends where the record ends it, then shortened.
     */
    static String quoted(String value) {
        return truncate(oneLine(value).replace('"', '\''));
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_QUOTED_TERMS_CHARS ? value : value.substring(0, MAX_QUOTED_TERMS_CHARS) + "…";
    }

    private static JsonNode readJson(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(content.trim());
        } catch (Exception e) {
            return null;
        }
    }

}
