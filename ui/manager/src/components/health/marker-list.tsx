import { useTranslation } from "react-i18next";
import { History } from "lucide-react";
import type { HealthMarker } from "@eddi/app-kit/lib/api/health";
import { formatShortDate } from "./format";

/**
 * The changes of the period (deployments, new versions, profile edits) in words: the dashed lines
 * on every trend, reachable by keyboard and touch rather than only as a tooltip. Listed once for
 * the whole panel — the markers are the agent's, not a section's. Renders nothing without markers.
 */
export function MarkerList({ markers }: { markers: HealthMarker[] }) {
  const { t } = useTranslation();
  if (markers.length === 0) return null;
  // Newest first: the change most likely to explain today's figures leads.
  const sorted = [...markers].sort((a, b) => b.at.localeCompare(a.at));
  return (
    <div className="text-xs text-muted-foreground" data-testid="health-marker-list">
      <p className="flex items-center gap-1.5 font-medium text-foreground">
        <History className="h-3.5 w-3.5 text-muted-foreground" aria-hidden="true" />
        {t("health.markers.title", "Changes in this period")}
      </p>
      <ul className="mt-1 flex flex-wrap gap-1.5">
        {sorted.map((m) => (
          <li key={m.id} className="inline-flex items-center gap-1.5 rounded-full border border-border bg-card px-2 py-0.5">
            {/* The UTC day, as on the sparkline, which places a marker by its instant's UTC day. */}
            <span className="tabular-nums font-medium text-foreground">{formatShortDate(m.at.slice(0, 10))}</span>
            <span>{m.label}</span>
          </li>
        ))}
      </ul>
    </div>
  );
}
