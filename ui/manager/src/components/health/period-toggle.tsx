import { useTranslation } from "react-i18next";
import { HEALTH_PERIODS, type HealthPeriod } from "@eddi/app-kit/lib/api/health";
import { Button } from "./deps";
import { formatDays, periodDays } from "./format";

/**
 * The 7 / 30 / 90 day switch, one look on the overview and on the agent's panel. Each segment is a
 * toggle button (`aria-pressed`); `testIdPrefix` keeps the two screens' test ids apart.
 */
export function PeriodToggle({
  value,
  onChange,
  testIdPrefix = "health-period",
}: {
  value: HealthPeriod;
  onChange: (period: HealthPeriod) => void;
  testIdPrefix?: string;
}) {
  const { t } = useTranslation();
  return (
    <div role="group" aria-label={t("health.filters.period", "Period")} className="inline-flex overflow-hidden rounded-lg border border-input bg-background" data-testid={testIdPrefix}>
      {HEALTH_PERIODS.map((p) => (
        <Button
          key={p}
          type="button"
          size="sm"
          variant={value === p ? "primary" : "ghost"}
          aria-pressed={value === p}
          onClick={() => onChange(p)}
          // A segment of the group: the group draws the border and the rounding.
          className="h-8 rounded-none px-3 py-1 shadow-none hover:shadow-none active:scale-100"
          data-testid={`${testIdPrefix}-${p}`}
        >
          {formatDays(periodDays(p))}
        </Button>
      ))}
    </div>
  );
}
