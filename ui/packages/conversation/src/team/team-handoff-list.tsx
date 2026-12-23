import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Badge } from "@eddi/ui";
import { Send } from "lucide-react";
import type { FiledHandoff } from "@eddi/core/groups";

const HANDED_OVER = new Set(["FILED", "QUEUED_FOR_REVIEW", "DUPLICATE"]);

/** What became of one handoff, in words; an outcome this version does not know is shown as sent. */
function outcomeText(t: TFunction, outcome: string): string {
  switch (outcome) {
    case "FILED":
      return t("groups.teamHandoffs.filed", "On their backlog");
    case "QUEUED_FOR_REVIEW":
      return t("groups.teamHandoffs.review", "Waiting for their review");
    case "DUPLICATE":
      return t("groups.teamHandoffs.duplicate", "Already with them");
    case "NOT_ACCEPTED":
      return t("groups.teamHandoffs.notAccepted", "Not accepted: that team takes no work from this one");
    case "LOOP":
      return t("groups.teamHandoffs.loop", "Not handed over: it would go round in a circle");
    case "RUN_CAPPED":
      return t("groups.teamHandoffs.capped", "Not handed over: limit for this discussion reached");
    case "DAY_CAPPED":
      return t("groups.teamHandoffs.dayCapped", "Not handed over: today's limit reached");
    case "INBOX_FULL":
    case "BACKLOG_FULL":
      return t("groups.teamHandoffs.full", "Not handed over: that team's list is full");
    case "DECLINED_RECENTLY":
      return t("groups.teamHandoffs.declined", "Not handed over: that team declined it recently");
    case "INVALID":
      return t("groups.teamHandoffs.invalid", "Not handed over: the text was empty or too long");
    case "REFUSED_ADMISSION":
      return t("groups.teamHandoffs.refused", "Not handed over: refused by a check");
    case "UNAVAILABLE":
    case "CONFLICT":
      return t("groups.teamHandoffs.unavailable", "Not handed over: a technical problem");
    default:
      return outcome;
  }
}

const sameHandoff = (a: FiledHandoff, b: FiledHandoff) =>
  (a.handoffId ?? null) === (b.handoffId ?? null) &&
  (a.targetGroupId ?? null) === (b.targetGroupId ?? null) &&
  a.outcome === b.outcome &&
  (a.subject ?? null) === (b.subject ?? null);

/**
 * The stored handoffs, then the live ones the stored conversation does not hold
 * yet: while a discussion runs, both can carry the same one.
 */
export function mergeHandoffs(
  filed: readonly FiledHandoff[],
  live: readonly FiledHandoff[],
): (FiledHandoff & { live?: boolean })[] {
  const unmatched = [...filed];
  const fresh = live.filter((l) => {
    const i = unmatched.findIndex((f) => sameHandoff(f, l));
    if (i < 0) return true;
    unmatched.splice(i, 1);
    return false;
  });
  return [...filed, ...fresh.map((l) => ({ ...l, live: true }))];
}

/**
 * Work this discussion handed to other teams: one row per task, so a ranked vote
 * with `topN` shows each of its tasks in rank order. Refused attempts are listed
 * with the reason, because nobody would otherwise learn that nothing was filed.
 */
export function TeamHandoffList({ handoffs }: { handoffs: readonly (FiledHandoff & { live?: boolean })[] }) {
  const { t } = useTranslation();
  if (handoffs.length === 0) return null;
  return (
    <section className="rounded-xl border border-border bg-secondary/20 p-4" data-testid="team-handoffs">
      <h3 className="mb-2 flex items-center gap-1.5 text-sm font-semibold text-foreground">
        <Send className="h-4 w-4 text-primary" aria-hidden="true" />
        {t("groups.teamHandoffs.title", "Handed to other teams")}
      </h3>
      <ul className="space-y-1.5">
        {handoffs.map((h, i) => (
          <li
            key={`${h.handoffId ?? "none"}-${i}`}
            className="flex flex-wrap items-center gap-x-2 gap-y-1 rounded-lg border border-border bg-background/60 p-2 text-xs"
            data-testid={`team-handoff-${i}`}
          >
            <span className="min-w-0 break-words font-medium text-foreground">{h.subject || h.handoffId || "–"}</span>
            <span className="text-muted-foreground" title={h.targetGroupId ?? undefined}>
              {t("groups.teamHandoffs.to", "to {{team}}", { team: h.targetAlias || h.targetGroupId || "–" })}
            </span>
            {h.live && (
              <span className="text-[10px] text-muted-foreground">{t("groups.teamHandoffs.live", "just now")}</span>
            )}
            <Badge
              variant={HANDED_OVER.has(h.outcome) ? "success" : "secondary"}
              className="ms-auto whitespace-normal px-1.5 py-0 text-[10px]"
            >
              {outcomeText(t, h.outcome)}
            </Badge>
          </li>
        ))}
      </ul>
    </section>
  );
}
