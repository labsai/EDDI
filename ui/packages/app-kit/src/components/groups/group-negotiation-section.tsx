import { useId, useRef } from "react";
import { useTranslation } from "react-i18next";
import { NumberInput } from "../editors/number-input";
import type { NegotiationConfig } from "../../lib/api/groups";
import { NEGOTIATION_LIMITS, negotiationLimitProblem, type NegotiationLimit } from "../../lib/group-negotiation";

/**
 * The bounds of the concession ledger (`negotiationConfig`), shaped like the
 * retro limits above it: the block is not a switch, so the checkbox chooses
 * between the default limits and the team's own, and the text says which apply.
 */
export function GroupNegotiationSection({
  value,
  onChange,
}: {
  value: NegotiationConfig | null | undefined;
  onChange: (next: NegotiationConfig | undefined) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const custom = value != null;
  // What unticking dropped, so ticking again brings the numbers back.
  const droppedRef = useRef<NegotiationConfig | null | undefined>(undefined);

  const labels: Record<NegotiationLimit, string> = {
    maxConcessionsPerMove: t("groups.negotiationConfig.perMove", "Concessions one turn may record"),
    maxLedgerConcessions: t("groups.negotiationConfig.ledger", "Concessions kept in total"),
    maxRenderedConcessions: t("groups.negotiationConfig.rendered", "Newest concessions each turn reads"),
  };

  const set = (key: NegotiationLimit, v: number | undefined) => {
    const next: NegotiationConfig = { ...value };
    if (v === undefined) delete next[key];
    else next[key] = v;
    onChange(next);
  };

  return (
    <section className="space-y-1.5 border-t border-border pt-2.5" data-testid="adv-negotiation">
      <label className="flex items-center gap-2 text-xs font-medium text-foreground">
        <input
          type="checkbox"
          checked={custom}
          onChange={(e) => {
            if (e.target.checked) onChange(droppedRef.current ?? {});
            else {
              droppedRef.current = value;
              onChange(undefined);
            }
          }}
          className="h-3.5 w-3.5 rounded border-input accent-primary"
          data-testid="adv-negotiation-enable"
        />
        {t("groups.negotiationConfig.title", "Custom negotiation limits")}
      </label>
      <p className="text-[10px] text-muted-foreground" data-testid="adv-negotiation-hint">
        {custom
          ? t(
              "groups.negotiationConfig.custom",
              "In a negotiation every concession is written to a ledger that later turns read. These limits bound how much is written and read; the oldest entries are kept, and what no longer fits is counted.",
            )
          : t(
              "groups.negotiationConfig.defaults",
              "The ledger always has limits. Without your own they are {{perMove}} concessions per turn, {{ledger}} in total, and the newest {{rendered}} shown to each turn.",
              {
                perMove: NEGOTIATION_LIMITS.maxConcessionsPerMove.fallback,
                ledger: NEGOTIATION_LIMITS.maxLedgerConcessions.fallback,
                rendered: NEGOTIATION_LIMITS.maxRenderedConcessions.fallback,
              },
            )}
      </p>
      {custom && (
        <div className="space-y-1.5 ps-5">
          {(Object.keys(NEGOTIATION_LIMITS) as NegotiationLimit[]).map((key) => {
            const { fallback, max } = NEGOTIATION_LIMITS[key];
            const problem = negotiationLimitProblem(value, key);
            const id = `${uid}-${key}`;
            return (
              <div key={key} className="space-y-0.5">
                <div className="flex flex-wrap items-center gap-2">
                  <label htmlFor={id} className="w-44 text-[10px] text-muted-foreground">
                    {labels[key]}
                  </label>
                  <NumberInput
                    id={id}
                    integer
                    min={1}
                    max={max}
                    value={value?.[key] ?? undefined}
                    onChange={(v) => set(key, v)}
                    placeholder={String(fallback)}
                    aria-describedby={problem ? `${id}-error` : undefined}
                    className="h-8 w-20 rounded-md border border-input bg-background px-2 text-xs text-foreground focus:outline-none focus:ring-1 focus:ring-ring"
                    data-testid={`adv-negotiation-${key}`}
                  />
                  <span className="text-[10px] text-muted-foreground">
                    {t("groups.negotiationConfig.def", "(default {{n}}, at most {{max}})", { n: fallback, max })}
                  </span>
                </div>
                {problem && (
                  <p id={`${id}-error`} role="alert" className="text-[10px] text-destructive" data-testid={`adv-negotiation-${key}-error`}>
                    {problem === "atMost"
                      ? t("groups.negotiationConfig.atMost", "At most {{max}}.", { max })
                      : t("groups.negotiationConfig.atLeast", "At least 1, or leave it empty for the default.")}
                  </p>
                )}
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
