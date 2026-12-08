/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.model;

/**
 * The engine's transcript notes that name a human member: the writer
 * ({@code GroupHumanTasks}) builds the note from here, and the GDPR export
 * ({@code ThirdPartyIdentifiers}) masks the name in it — one definition, so a
 * wording change cannot silently end the match.
 */
public final class HumanTaskNotes {

    /**
     * Start of the note for a failed task of a human member that is not reworked.
     */
    public static final String NOT_REWORKED_PREFIX = "Not reworked: ";

    /** What separates the task's subject from the member's name. */
    static final String ASSIGNED_TO_HUMAN = " is assigned to a human (";

    /** What follows the member's name. */
    static final String NOT_REWORKED_SUFFIX = ") — it stays FAILED with the verifier's feedback";

    private HumanTaskNotes() {
    }

    /**
     * The note for a failed task assigned to a human member, which a rework round
     * leaves as it is.
     *
     * @param subject
     *            the task's subject
     * @param assignee
     *            the member's display name, or their id when there is none
     */
    public static String notReworked(String subject, String assignee) {
        return NOT_REWORKED_PREFIX + subject + ASSIGNED_TO_HUMAN + assignee + NOT_REWORKED_SUFFIX;
    }

    /**
     * {@code note} with the member's name replaced by {@code replacement} when it
     * is a {@link #notReworked} note; any other text unchanged. Fails closed: the
     * name is taken to start at the <em>first</em> separator, so a subject that
     * itself contains the separator loses its tail rather than a name keeping part
     * of itself, and a note whose ending differs loses everything after the
     * separator.
     */
    public static String maskAssignee(String note, String replacement) {
        if (note == null || !note.startsWith(NOT_REWORKED_PREFIX)) {
            return note;
        }
        int at = note.indexOf(ASSIGNED_TO_HUMAN, NOT_REWORKED_PREFIX.length());
        if (at < 0) {
            return note;
        }
        String head = note.substring(0, at) + ASSIGNED_TO_HUMAN + replacement;
        return note.endsWith(NOT_REWORKED_SUFFIX) ? head + NOT_REWORKED_SUFFIX : head + ")";
    }
}
