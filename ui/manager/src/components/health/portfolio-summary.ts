import type { HealthStatus, PortfolioItem } from "@eddi/app-kit/lib/api/health";

/**
 * Pure helpers over portfolio rows, shared by the overview page and the dashboard's health card.
 * No React, no I/O.
 */

/** The statuses in the order a person reads them: most urgent first. */
export const STATUS_ORDER: readonly HealthStatus[] = ["NEEDS_ATTENTION", "WATCH", "HEALTHY", "NOT_ENOUGH_DATA"];

/**
 * Agents per status. A row whose status is null (a backend before statuses were calculated) is in
 * no bucket: it is not "not enough data", it is not rated at all.
 */
export function countByStatus(items: readonly Pick<PortfolioItem, "status">[]): Record<HealthStatus, number> {
  const counts: Record<HealthStatus, number> = { NEEDS_ATTENTION: 0, WATCH: 0, HEALTHY: 0, NOT_ENOUGH_DATA: 0 };
  for (const i of items) if (i.status && i.status in counts) counts[i.status] += 1;
  return counts;
}

/**
 * The agents a person should look at, most urgent first: NEEDS_ATTENTION, then WATCH, each kept in
 * the order the backend sent (which, sorted by attention, already puts significant worsening and
 * traffic first). At most `limit` rows.
 */
export function attentionItems<T extends Pick<PortfolioItem, "status">>(items: readonly T[], limit = 3): T[] {
  const urgent = items.filter((i) => i.status === "NEEDS_ATTENTION");
  const watch = items.filter((i) => i.status === "WATCH");
  return [...urgent, ...watch].slice(0, limit);
}

/** The start-edge colour of a portfolio row: the status as a stripe; neutral for no status. */
export function statusAccent(status: HealthStatus | null | undefined): string {
  switch (status) {
    case "NEEDS_ATTENTION":
      return "border-s-destructive";
    case "WATCH":
      return "border-s-warning";
    case "HEALTHY":
      return "border-s-emerald-500";
    default:
      return "border-s-border";
  }
}
