/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

/**
 * The engine's transcript texts about a human tie-break, which name the
 * decider: the writer ({@code GroupTieBreakPauses}) builds them from here, and
 * the GDPR export ({@code ThirdPartyIdentifiers}) masks the name in them — one
 * definition, so a wording change cannot silently end the match.
 */
public final class HumanTieBreakNotes {

    /**
     * Start of the note of an answered tie-break; the decider's display name
     * follows.
     */
    public static final String BROKEN_BY_PREFIX = "Tie broken by ";

    /**
     * Start of the reason of an unanswered tie-break; the decider's display name
     * and the window follow.
     */
    public static final String NO_DECISION_PREFIX = "No decision from ";

    /** What separates the decider's name from the choice. */
    static final String CHOICE_SEPARATOR = ": \"";

    /** How an unanswered tie-break ends when the moderator decides instead. */
    static final String MODERATOR_DECIDES = " — the moderator decides";

    /** How an unanswered tie-break ends when nobody decides. */
    static final String STAYS_UNDECIDED = " — the vote stays undecided";

    private HumanTieBreakNotes() {
    }

    /**
     * The note of an answered tie-break: the decider's display name, the option
     * chosen and, when given, the decider's rationale.
     */
    public static String brokenBy(String displayName, String chosen, String rationale) {
        return BROKEN_BY_PREFIX + displayName + CHOICE_SEPARATOR + chosen + "\""
                + (rationale != null && !rationale.isBlank() ? " — " + rationale.strip() : "");
    }

    /**
     * The reason of an unanswered tie-break: the decider's display name, the window
     * when there was one, and what happens instead.
     */
    public static String noDecision(String displayName, String window, boolean moderatorDecides) {
        return NO_DECISION_PREFIX + displayName + (window != null ? HumanTurnSkipReasons.WINDOW_SEPARATOR + window : "")
                + (moderatorDecides ? MODERATOR_DECIDES : STAYS_UNDECIDED);
    }

    /**
     * {@code note} with the decider's name replaced by {@code replacement} when it
     * is a {@link #brokenBy} note; any other text unchanged. The choice and the
     * rationale are what the person wrote and stay. Fails closed: when the note
     * does not continue with {@code displayName} and the separator, the name cannot
     * be told from the rest, and everything up to the <em>last</em> separator is
     * replaced (the whole rest when there is none).
     */
    public static String maskDecider(String note, String displayName, String replacement) {
        if (note == null || !note.startsWith(BROKEN_BY_PREFIX)) {
            return note;
        }
        if (displayName != null) {
            String head = BROKEN_BY_PREFIX + displayName + CHOICE_SEPARATOR;
            if (note.startsWith(head)) {
                return BROKEN_BY_PREFIX + replacement + CHOICE_SEPARATOR + note.substring(head.length());
            }
        }
        int at = note.lastIndexOf(CHOICE_SEPARATOR);
        return BROKEN_BY_PREFIX + replacement + (at >= BROKEN_BY_PREFIX.length() ? note.substring(at) : "");
    }

    /**
     * {@code reason} with the decider's name replaced by {@code replacement} when
     * it is a {@link #noDecision} reason; any other reason unchanged. The ending
     * and the window are kept only when they are recognisably the ones the writer
     * appended — one of the two endings, and before it the last {@code " within "}
     * followed by an ISO-8601 duration — so a display name cannot leak through
     * either.
     */
    public static String maskNoDecisionName(String reason, String replacement) {
        if (reason == null || !reason.startsWith(NO_DECISION_PREFIX)) {
            return reason;
        }
        String rest = reason.substring(NO_DECISION_PREFIX.length());
        String ending = rest.endsWith(MODERATOR_DECIDES) ? MODERATOR_DECIDES : rest.endsWith(STAYS_UNDECIDED) ? STAYS_UNDECIDED : "";
        rest = rest.substring(0, rest.length() - ending.length());
        int at = rest.lastIndexOf(HumanTurnSkipReasons.WINDOW_SEPARATOR);
        String window = at >= 0 && HumanTurnSkipReasons.isDuration(rest.substring(at + HumanTurnSkipReasons.WINDOW_SEPARATOR.length()))
                ? rest.substring(at)
                : "";
        return NO_DECISION_PREFIX + replacement + window + ending;
    }
}
