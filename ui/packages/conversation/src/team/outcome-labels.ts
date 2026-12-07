/* ──────────────────────────────────────────────
   Words for discussion and turn outcomes

   The backend reports how a round ended as a code (`outcome` +
   `outcomeReason`) and how a member turn ended as a `TurnOutcome`. These turn
   them into sentences, so no screen shows a raw code — and an unknown code from
   a newer backend degrades to its humanized name, never to nothing.
   ────────────────────────────────────────────── */

import type { DiscussionVerdict, TurnOutcome } from "@eddi/core/groups";

/** A translator narrowed to `t(key, fallback)` — i18next's `t` and the export's both fit. */
export type OutcomeT = (key: string, fallback: string) => string;

/** "SYNTHESIS_NOT_RUN" → "Synthesis not run", for a code this build has no words for. */
export function humanizeOutcomeCode(code: string): string {
  const words = code.split("_").filter(Boolean).join(" ").toLowerCase();
  return words.charAt(0).toUpperCase() + words.slice(1);
}

/** Why a round ended the way it did, as a sentence. `null` when there is no reason. */
export function outcomeReasonText(t: OutcomeT, reason: string | null | undefined): string | null {
  switch (reason) {
    case null:
    case undefined:
    case "":
      return null;
    case "NO_MEMBER_ANSWERED":
      return t("groups.outcome.reason.NO_MEMBER_ANSWERED", "No member answered.");
    case "NO_DECISION":
      return t(
        "groups.outcome.reason.NO_DECISION",
        "The vote or verdict ended without a decision, and no synthesis followed.",
      );
    case "SYNTHESIS_FAILED":
      return t("groups.outcome.reason.SYNTHESIS_FAILED", "The synthesis turn failed, so there is no final answer.");
    case "SYNTHESIS_NOT_RUN":
      return t("groups.outcome.reason.SYNTHESIS_NOT_RUN", "The synthesis phase never ran, so there is no final answer.");
    case "TURN_LIMIT_REACHED":
      return t("groups.outcome.reason.TURN_LIMIT_REACHED", "The turn limit ended the discussion early.");
    case "COST_CEILING_REACHED":
      return t("groups.outcome.reason.COST_CEILING_REACHED", "The cost ceiling ended the discussion early.");
    case "DISCUSSION_ERROR":
      return t("groups.outcome.reason.DISCUSSION_ERROR", "The discussion stopped with an error.");
    case "REJECTED_BY_HUMAN":
      return t("groups.outcome.reason.REJECTED_BY_HUMAN", "A reviewer rejected the result.");
    case "APPROVAL_TIMED_OUT":
      return t("groups.outcome.reason.APPROVAL_TIMED_OUT", "The approval timed out and the result was rejected.");
    case "NO_PROGRESS":
      return t(
        "groups.outcome.reason.NO_PROGRESS",
        "The task approvals made no progress, so the discussion was ended.",
      );
    default:
      return humanizeOutcomeCode(reason);
  }
}

/**
 * The headline of a verdict that is not a plain answer. `null` for a plain answer.
 * `answeredBefore` (`hasAnsweredRound` in `@eddi/core/groups`) tells a failed round of a discussion
 * that did answer earlier from a discussion that never answered.
 */
export function verdictTitle(t: OutcomeT, verdict: DiscussionVerdict, answeredBefore: boolean): string | null {
  switch (verdict.kind) {
    case "answered":
      return null;
    case "answeredCutShort":
      return t("groups.outcome.title.cutShort", "Answered, but cut short");
    case "noAnswer":
      return t("groups.outcome.title.noAnswer", "No answer");
    case "failed":
      return answeredBefore
        ? t("groups.outcome.title.roundFailed", "This round failed")
        : t("groups.outcome.title.failed", "The discussion failed");
  }
}

/** The label of a member turn that produced no answer; `null` for an answered turn. */
export function turnOutcomeLabel(t: OutcomeT, outcome: TurnOutcome): string | null {
  switch (outcome) {
    case "SKIPPED":
      return t("groups.turnOutcome.SKIPPED", "Skipped");
    case "FAILED":
      return t("groups.turnOutcome.FAILED", "Failed");
    case "TIMED_OUT":
      return t("groups.turnOutcome.TIMED_OUT", "Timed out");
    default:
      return null;
  }
}
