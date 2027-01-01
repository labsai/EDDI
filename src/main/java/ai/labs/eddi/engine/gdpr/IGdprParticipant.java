/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A store of personal data that joins GDPR erasure and export without
 * {@link GdprComplianceService} having to know about it.
 * <p>
 * The service names every conversation-era store explicitly, because each needs
 * its own ordering and its own failure handling. Stores added since — the user
 * directory, workspace notifications, ratings, the email ledger — hold small,
 * self-contained records keyed by the principal, and need neither. Registering
 * them as beans is also what keeps a new store from being forgotten: a
 * participant that exists is erased.
 */
public interface IGdprParticipant {

    /**
     * The step name reported in {@link GdprDeletionResult#failedSteps()} and the
     * key of this participant's section in an export.
     */
    String name();

    /**
     * Deletes everything held about {@code userId}.
     *
     * @return how many records were removed
     * @throws Exception
     *             on failure; the erasure carries on and names this step as
     *             incomplete
     */
    long erase(String userId) throws Exception;

    /**
     * What one {@link #eraseReporting} did.
     *
     * @param removed
     *            how many records were removed, as {@link #erase} returns it
     * @param outstanding
     *            data of this person that is still there although the step
     *            finished: its removal is on record and is made later without the
     *            erasure being repeated. One sentence per item: where it is, what
     *            it waits for and who can change that. No identifier of the person
     */
    record Erased(long removed, List<String> outstanding) {
        public Erased {
            outstanding = outstanding == null ? List.of() : List.copyOf(outstanding);
        }
    }

    /**
     * Thrown by {@link #eraseReporting} when the step failed for part of the data:
     * the step is reported as failed like after any other exception, and what the
     * rest of it left {@link Erased#outstanding() outstanding} is reported too.
     */
    class PartlyErasedException extends IllegalStateException {

        private final transient List<String> outstanding;

        public PartlyErasedException(String message, Collection<String> outstanding, Throwable cause) {
            super(message, cause);
            this.outstanding = List.copyOf(outstanding);
        }

        /** As {@link Erased#outstanding()}. */
        public List<String> outstanding() {
            return outstanding == null ? List.of() : outstanding;
        }
    }

    /**
     * {@link #erase}, and what of this very erasure is still owed. A non-empty
     * {@link Erased#outstanding()} makes the erasure incomplete
     * ({@link GdprDeletionResult#complete()}) without failing the step, so the rest
     * of the cascade still runs. This is what the erasure calls; a participant that
     * can leave something owed overrides it.
     *
     * @throws Exception
     *             as {@link #erase}; a {@link PartlyErasedException} when something
     *             is outstanding as well
     */
    default Erased eraseReporting(String userId) throws Exception {
        return new Erased(erase(userId), List.of());
    }

    /**
     * What is held about {@code userId}, in a form that serialises to JSON, or
     * {@code null} when nothing is.
     */
    Object export(String userId) throws Exception;

    /**
     * When this participant runs relative to the others, ascending; ties in no
     * particular order. Default {@code 0}.
     * <p>
     * It matters for one dependency: a participant that finds a person's records by
     * their email address (the email ledger) looks the address up in the user
     * directory, so the directory, which erases that address, runs last
     * ({@value #LAST}).
     */
    default int order() {
        return 0;
    }

    /**
     * What this participant matched {@code userId} by, for the compliance entry of
     * the erasure or export ({@code <name>Basis}) — so the ledger shows the basis
     * on which records were reached when it is not the id itself (an email address,
     * say). Sources and counts only, never identifiers: the ledger names the person
     * by pseudonym. Empty (the default) adds nothing. Called before {@link #erase};
     * a failure is logged and leaves the basis out.
     */
    default Map<String, Object> auditBasis(String userId) throws Exception {
        return Map.of();
    }

    /** The request a notice is about. */
    enum Operation {
        ERASURE, EXPORT
    }

    /**
     * What the caller of an erasure or export must know although no step failed —
     * data this participant deliberately did not reach, and what to do about it.
     * Returned to the caller in {@code notices} (prefixed with {@link #name()}) and
     * recorded in the compliance entry. Like {@link #auditBasis}, no identifiers:
     * the response must not carry personal data the request did not ask for. Called
     * before {@link #erase} / {@link #export}; a failure is logged and adds
     * nothing. Empty by default.
     */
    default List<String> notices(String userId, Operation operation) throws Exception {
        return List.of();
    }

    /**
     * What this participant <b>kept</b> although it names, or may contain, the
     * person — one display string per item a human has to look at, because no code
     * can tell whether it holds their data (a document they contributed to a team's
     * library). Returned to the caller in {@link GdprDeletionResult#reviewItems()}.
     * <p>
     * Called after a successful {@link #erase}, on the same singleton that serves
     * every other erasure: answer it from what is stored, never from a field
     * {@code erase} filled in, so that concurrent erasures cannot see each other's
     * items and a repeated erasure lists them again. No user id in an item. Unlike
     * {@link #notices}, a failure fails the step ({@code <name>ReviewItems}): the
     * counts of the erasure stand, but the caller must not take a list that could
     * not be read for an empty one. Empty by default.
     */
    default List<String> reviewItems(String userId) throws Exception {
        return List.of();
    }

    /** {@link #order()} of a participant others may still need to read. */
    int LAST = 1000;
}
