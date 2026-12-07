import { useTranslation } from "react-i18next";
import { AlertTriangle, CircleSlash, Scissors } from "lucide-react";
import { cn } from "@eddi/ui";
import { discussionVerdict, hasAnsweredRound, type GroupConversationState } from "@eddi/core/groups";
import { outcomeReasonText, verdictTitle } from "./outcome-labels";

interface DiscussionOutcomeNoticeProps {
  /** The discussion's state — `REJECTED` has a rendering of its own, and is left to it. */
  state: GroupConversationState | string | null | undefined;
  /** The latest round's `outcome` (stored document or `group_complete`). */
  outcome: string | null | undefined;
  outcomeReason: string | null | undefined;
  /**
   * The stored document's `answeredRounds` — whether a failed round failed the
   * whole discussion. Absent while streaming and on legacy documents, where the
   * state stands in for it ({@link hasAnsweredRound}).
   */
  answeredRounds?: number | null;
  className?: string;
}

/**
 * Says, in words, that a finished round did NOT produce a plain answer — no
 * answer, a failure, or an answer cut short by the turn limit or cost ceiling.
 *
 * A `COMPLETED` discussion is not necessarily an answered one: the synthesis can
 * fail or never run, every member can fail. Shown next to the transcript so such
 * a round never looks like a success. Renders nothing for a plain answer, for a
 * discussion with no outcome (running, paused, cancelled, or stored by an older
 * backend — the state chip says enough there) and for a rejection.
 */
export function DiscussionOutcomeNotice({
  state,
  outcome,
  outcomeReason,
  answeredRounds,
  className,
}: DiscussionOutcomeNoticeProps) {
  const { t } = useTranslation();
  const verdict = discussionVerdict(outcome, outcomeReason);
  if (!verdict || verdict.kind === "answered" || state === "REJECTED") return null;
  // A failed round fails the whole discussion only when no round ever answered
  // (the backend's rule). Continuing is offered only while it is COMPLETED — a
  // CLOSED discussion that answered earlier cannot be continued.
  const continuable = state === "COMPLETED";
  const title = verdictTitle(t, verdict, hasAnsweredRound(answeredRounds, state));
  const reason = outcomeReasonText(t, verdict.reason);
  const severe = verdict.kind === "failed";
  const Icon = verdict.kind === "answeredCutShort" ? Scissors : severe ? AlertTriangle : CircleSlash;

  return (
    <div
      className={cn(
        "flex items-start gap-2 rounded-lg border px-3 py-2 text-sm",
        severe ? "border-destructive/40 bg-destructive/5" : "border-border bg-muted/40",
        className,
      )}
      data-testid="discussion-outcome-notice"
      data-verdict={verdict.kind}
    >
      <Icon
        className={cn("mt-0.5 h-4 w-4 shrink-0", severe ? "text-destructive" : "text-muted-foreground")}
        aria-hidden="true"
      />
      <div className="min-w-0">
        <p className="font-medium text-foreground" data-testid="discussion-outcome-title">
          {title}
        </p>
        {reason && (
          <p className="text-muted-foreground" data-testid="discussion-outcome-reason">
            {reason}
          </p>
        )}
        {severe && continuable && (
          <p className="text-xs text-muted-foreground">
            {t("groups.outcome.continuable", "An earlier round answered; you can continue the discussion.")}
          </p>
        )}
      </div>
    </div>
  );
}
