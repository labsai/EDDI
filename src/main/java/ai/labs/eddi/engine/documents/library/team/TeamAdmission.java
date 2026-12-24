/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;

/**
 * Whether a team library's documents may reach a conversation (D§12.3, review
 * B6) — the one rule, as a pure function of facts the caller established.
 * Nothing here reads a token, a store or the user directory.
 *
 * <table>
 * <caption>The admission table</caption>
 * <tr>
 * <th>Situation</th>
 * <th>Admitted?</th>
 * </tr>
 * <tr>
 * <td>1:1 conversation, verified member</td>
 * <td>yes</td>
 * </tr>
 * <tr>
 * <td>{@code SELF_ASSERTED} user (or no provenance)</td>
 * <td>no</td>
 * </tr>
 * <tr>
 * <td>group discussion</td>
 * <td>only if its starter is a verified member <b>and</b> the group is filed in
 * the team's space</td>
 * </tr>
 * <tr>
 * <td>token-less run (cadence, schedule)</td>
 * <td>only a <b>standing team</b> whose group is filed in the space <b>and</b>
 * whose cadence was created by an administrator or by a member of the team.
 * There is no token to ask, so the creator's teams are those recorded with the
 * schedule, less the ones their last sign-in no longer listed: this only
 * narrows, and never admits a run the other conditions refuse</td>
 * </tr>
 * <tr>
 * <td>a discussion with a HUMAN member who is not a verified member</td>
 * <td>refused — an approval by the starter cannot make a non-member a
 * member</td>
 * </tr>
 * </table>
 * <p>
 * On top of the conversation, the <b>agent</b> must be entitled to the team
 * ({@link #agentMay}): adding needs an agent whose {@code library.teams} names
 * the team; reading needs that, or an agent filed in the team's space.
 *
 * @since 6.8.0
 */
public final class TeamAdmission {

    private TeamAdmission() {
    }

    /** How the conversation came to run. */
    public enum Path {
        /** One user and one agent, started with the user's token. */
        ONE_TO_ONE,
        /** A member turn of a group discussion a user started. */
        GROUP_DISCUSSION,
        /** A run no user's token started: a cadence, a schedule. */
        TOKENLESS
    }

    /** What the agent wants to do with the team library. */
    public enum Action {
        /** List, open, search, read. */
        READ,
        /** Put a file into it (with the user's confirmation on top). */
        ADD
    }

    /**
     * Why a conversation was or was not admitted; stable names for meters and logs.
     */
    public enum Outcome {
        ADMITTED,
        /** The acting identity is not verified. */
        NOT_VERIFIED,
        /**
         * The user (1:1) or the starter (group) is not a member by the current token.
         */
        NOT_A_MEMBER,
        /** The discussion's group is not filed in the team's space. */
        GROUP_NOT_FILED,
        /** A token-less run that is not a standing team's. */
        NOT_A_STANDING_TEAM,
        /** The creator of the cadence is not known to be in the team. */
        CREATOR_NOT_A_MEMBER,
        /** A HUMAN member of the discussion is not a verified member of the team. */
        OUTSIDE_HUMAN_MEMBER
    }

    /**
     * The facts of one conversation, for one team.
     *
     * @param path
     *            how the conversation runs
     * @param provenance
     *            the acting identity's provenance (the user's in 1:1, the starter's
     *            in a group); ignored for {@link Path#TOKENLESS}
     * @param verifiedMember
     *            whether the current token of the user (1:1) or of the starter
     *            (group) names them a member of the team — never a directory's
     *            last-seen memberships; ignored for {@link Path#TOKENLESS}
     * @param groupFiledInSpace
     *            whether the discussion's group configuration is filed in the
     *            team's space (its descriptor's {@code spaceId})
     * @param standingTeam
     *            whether the token-less run is a standing team's (a cadence run)
     * @param cadenceCreatorInTeam
     *            whether the creator of the cadence is an administrator or in the
     *            team, as the server knew it when the run was started
     * @param outsideHumanMember
     *            whether the discussion has a HUMAN member who is not a verified
     *            member of the team — a member whose membership cannot be verified
     *            counts as outside
     */
    public record Situation(Path path, Provenance provenance, boolean verifiedMember, boolean groupFiledInSpace, boolean standingTeam,
            boolean cadenceCreatorInTeam, boolean outsideHumanMember) {

        /** A 1:1 conversation. */
        public static Situation oneToOne(Provenance provenance, boolean verifiedMember) {
            return new Situation(Path.ONE_TO_ONE, provenance, verifiedMember, false, false, false, false);
        }

        /** A member turn of a discussion a user started. */
        public static Situation groupDiscussion(Provenance starterProvenance, boolean starterVerifiedMember, boolean groupFiledInSpace,
                                                boolean outsideHumanMember) {
            return new Situation(Path.GROUP_DISCUSSION, starterProvenance, starterVerifiedMember, groupFiledInSpace, false, false,
                    outsideHumanMember);
        }

        /** A run no user's token started. */
        public static Situation tokenless(boolean standingTeam, boolean cadenceCreatorInTeam, boolean groupFiledInSpace,
                                          boolean outsideHumanMember) {
            return new Situation(Path.TOKENLESS, null, false, groupFiledInSpace, standingTeam, cadenceCreatorInTeam, outsideHumanMember);
        }
    }

    /**
     * The decision.
     *
     * @param admitted
     *            whether the team's documents may reach the conversation
     * @param outcome
     *            why
     */
    public record Decision(boolean admitted, Outcome outcome) {

        static Decision yes() {
            return new Decision(true, Outcome.ADMITTED);
        }

        static Decision no(Outcome outcome) {
            return new Decision(false, outcome);
        }
    }

    /**
     * Whether a team's documents may reach the conversation {@code situation}
     * describes. {@code null} is refused.
     */
    public static Decision admit(Situation situation) {
        if (situation == null || situation.path() == null) {
            return Decision.no(Outcome.NOT_VERIFIED);
        }
        // Checked first, on every path: a person outside the team would read along.
        if (situation.outsideHumanMember()) {
            return Decision.no(Outcome.OUTSIDE_HUMAN_MEMBER);
        }
        return switch (situation.path()) {
            case ONE_TO_ONE -> {
                if (situation.provenance() != Provenance.VERIFIED) {
                    yield Decision.no(Outcome.NOT_VERIFIED);
                }
                yield situation.verifiedMember() ? Decision.yes() : Decision.no(Outcome.NOT_A_MEMBER);
            }
            case GROUP_DISCUSSION -> {
                if (situation.provenance() != Provenance.VERIFIED) {
                    yield Decision.no(Outcome.NOT_VERIFIED);
                }
                if (!situation.verifiedMember()) {
                    yield Decision.no(Outcome.NOT_A_MEMBER);
                }
                yield situation.groupFiledInSpace() ? Decision.yes() : Decision.no(Outcome.GROUP_NOT_FILED);
            }
            case TOKENLESS -> {
                if (!situation.standingTeam()) {
                    yield Decision.no(Outcome.NOT_A_STANDING_TEAM);
                }
                if (!situation.groupFiledInSpace()) {
                    yield Decision.no(Outcome.GROUP_NOT_FILED);
                }
                yield situation.cadenceCreatorInTeam() ? Decision.yes() : Decision.no(Outcome.CREATOR_NOT_A_MEMBER);
            }
        };
    }

    /**
     * Whether the agent is entitled to {@code action} on the team: adding only
     * through an agent whose {@code library.teams} names the team; reading through
     * such an agent or one filed in the team's space.
     *
     * @param agentNamesTeam
     *            whether the agent's effective {@code library.teams} names the team
     * @param agentFiledInSpace
     *            whether the agent's descriptor is filed in the team's space
     */
    public static boolean agentMay(Action action, boolean agentNamesTeam, boolean agentFiledInSpace) {
        if (action == null) {
            return false;
        }
        return switch (action) {
            case ADD -> agentNamesTeam;
            case READ -> agentNamesTeam || agentFiledInSpace;
        };
    }
}
