import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { CloudAlert, HeartPulse } from "lucide-react";
import type { HealthPeriod, HealthStatus, PortfolioItem, PortfolioSort } from "@eddi/app-kit/lib/api/health";
import { useHealthPortfolio } from "@/components/health/use-agent-health";
import { Button, EmptyState, ErrorState, Skeleton, cn } from "@/components/health/deps";
import { BandBadge, StatusBadge, StatusIcon } from "@/components/health/band-badge";
import { PeriodToggle } from "@/components/health/period-toggle";
import { STATUS_ORDER, countByStatus, statusAccent } from "@/components/health/portfolio-summary";
import { hintText, reasonText } from "@/components/health/messages";
import { formatDelta, formatMeasureValue, formatShortDate, formatSignedPercent, measureLabel, selectClass, STATUS_META } from "@/components/health/format";

const SORTS: PortfolioSort[] = ["attention", "name", "traffic"];
const SORT_LABEL: Record<PortfolioSort, [string, string]> = {
  attention: ["health.overview.sortAttention", "Needs me first"],
  name: ["health.overview.sortName", "Name"],
  traffic: ["health.overview.sortTraffic", "Traffic"],
};

/** One agent of the portfolio: name (links to its Health panel), status, sessions with their change, top reason and key measures. Flags a platform incident so a fault outside the agent is not read as the agent's. */
function Row({ item }: { item: PortfolioItem }) {
  const { t } = useTranslation();
  return (
    <li
      // The start edge carries the status colour, so the list reads at a glance before any word.
      className={cn("rounded-xl border border-s-4 border-border bg-card p-4 shadow-sm transition-colors hover:border-primary/30", statusAccent(item.status))}
      data-testid="health-overview-row"
      data-agent-id={item.agentId}
    >
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5">
        <Link to={`/manage/agentview/${encodeURIComponent(item.agentId)}#health`} className="min-w-0 break-words text-base font-semibold text-foreground hover:underline">
          {item.agentName || t("agents.unnamed", "Unnamed Agent")}
        </Link>
        {item.status !== null ? (
          <StatusBadge status={item.status} />
        ) : (
          <span className="text-xs text-muted-foreground" data-testid="health-row-no-status">{t("health.overview.noStatus", "Status not available yet")}</span>
        )}
        {item.platformIncident && (
          <span className="inline-flex items-center gap-1 rounded-full border border-border bg-muted px-2 py-0.5 text-xs text-muted-foreground" data-testid="health-row-incident">
            <CloudAlert className="h-3 w-3" aria-hidden="true" />
            {t("health.overview.affected", "Affected by a platform incident")}
          </span>
        )}
        <span className="ms-auto whitespace-nowrap text-xs text-muted-foreground tabular-nums" data-testid="health-row-sessions">
          {item.sessions === null || item.sessions === undefined ? (
            // Uncounted is not zero: the period reaches past the turn-row retention.
            <span title={hintText(t, item.hint, item.hintMessages) ?? undefined} data-testid="health-row-sessions-unknown">—</span>
          ) : (
            t("health.count.sessions", { count: item.sessions, defaultValue: "{{count}} sessions" })
          )}
          {item.sessionsDelta !== null && item.sessionsDelta !== undefined && <span> ({formatSignedPercent(item.sessionsDelta)})</span>}
        </span>
      </div>
      {item.hint && <p className="mt-1 text-xs text-muted-foreground" data-testid="health-row-hint" dir="auto">{hintText(t, item.hint, item.hintMessages)}</p>}
      {item.topReason && <p className="mt-1.5 text-sm text-foreground" data-testid="health-row-reason" dir="auto">{reasonText(t, item.topReason)}</p>}
      {item.keyMeasures.length > 0 && (
        // Columns follow the content area, not the viewport: beside the sidebar at 820 px three would truncate every label.
        <ul className="mt-3 grid gap-2 @3xl/main:grid-cols-3">
          {item.keyMeasures.slice(0, 3).map((m) => (
            <li key={m.id} className="rounded-lg border border-border/60 bg-muted/40 p-2.5 text-xs" data-testid="health-row-measure">
              <div className="flex items-start justify-between gap-2">
                <span className="min-w-0 text-muted-foreground">{measureLabel(t, m)}</span>
                {m.kind !== "INFORMATIONAL" && <BandBadge band={m.band} />}
              </div>
              <div className="mt-1 flex items-baseline gap-2">
                <span className={cn("text-base font-semibold tabular-nums", m.value === null || m.value === undefined ? "text-muted-foreground" : "text-foreground")}>
                  {formatMeasureValue(m.value, m.unit)}
                </span>
                {m.value !== null && m.delta !== null && m.delta !== undefined && (
                  <span className="text-muted-foreground tabular-nums">{formatDelta(m.delta, m.unit, t("health.unit.pp", "pp"))}</span>
                )}
              </div>
              {m.hint && <p className="mt-0.5 text-muted-foreground" data-testid="health-row-measure-hint" dir="auto">{hintText(t, m.hint, m.hintMessages)}</p>}
            </li>
          ))}
        </ul>
      )}
    </li>
  );
}

/**
 * The four statuses as tiles with their agent counts, which double as the status filter: a tile is a
 * toggle (`aria-pressed`), none chosen shows every agent. Counts come from the unfiltered pages loaded
 * so far and end in "+" while more pages exist or the backend capped the overview.
 */
function StatusTiles({
  counts,
  lowerBound,
  selected,
  onToggle,
  loading,
  failed,
}: {
  counts: Record<HealthStatus, number>;
  lowerBound: boolean;
  selected: HealthStatus[];
  onToggle: (s: HealthStatus) => void;
  loading: boolean;
  /** The unfiltered list could not be loaded: the counts are unknown, not zero. */
  failed: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div role="group" aria-label={t("health.overview.statusFilter", "Status")} className="cq-stat-grid" data-testid="health-status-tiles">
      {STATUS_ORDER.map((s) => {
        const meta = STATUS_META[s];
        const pressed = selected.includes(s);
        return (
          <button
            key={s}
            type="button"
            aria-pressed={pressed}
            onClick={() => onToggle(s)}
            className={cn(
              "flex items-center gap-3 rounded-xl border bg-card p-3 text-start shadow-sm transition-all hover:-translate-y-0.5 hover:shadow-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
              pressed ? meta.classes : "border-border",
            )}
            data-testid={`health-status-filter-${s}`}
          >
            <span className={cn("flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border", meta.classes)}>
              <StatusIcon status={s} className="h-4.5 w-4.5" />
            </span>
            <span className="min-w-0">
              <span className="block text-xs font-medium text-muted-foreground">{t(`health.status.${meta.key}`, meta.fallback)}</span>
              <span className="block text-xl font-bold tabular-nums text-foreground" data-testid={`health-status-count-${s}`}>
                {loading ? "…" : failed ? "—" : `${counts[s]}${lowerBound ? "+" : ""}`}
              </span>
            </span>
          </button>
        );
      })}
    </div>
  );
}

/** `/manage/health`: every agent the caller may view, needs-me-first. */
export function HealthOverviewPage() {
  const { t } = useTranslation();
  const [period, setPeriod] = useState<HealthPeriod>("7d");
  const [sort, setSort] = useState<PortfolioSort>("attention");
  const [status, setStatus] = useState<HealthStatus[]>([]);
  const portfolio = useHealthPortfolio(period, sort, status);
  // The unfiltered list (the same request as `portfolio` while no status is chosen) is where the
  // backend says whether statuses are calculated: until H4 every agent's `status` is null. It also
  // feeds the status tiles, so their counts do not shrink to the filter just chosen.
  const unfiltered = useHealthPortfolio(period, sort, []);
  // The cursor is an offset into an order recomputed per page, so a page may repeat an agent: the first occurrence wins,
  // here as in the list below, or a tile would count that agent twice.
  const seenUnfiltered = new Set<string>();
  const unfilteredItems = (unfiltered.data?.pages.flatMap((p) => p.items) ?? []).filter(
    (i) => !seenUnfiltered.has(i.agentId) && seenUnfiltered.add(i.agentId),
  );
  const statusesUncalculated = unfilteredItems.length > 0 && unfilteredItems.every((i) => i.status === null);
  const counts = countByStatus(unfilteredItems);
  const countsLowerBound = unfiltered.hasNextPage === true || unfiltered.data?.pages[0]?.agentsTruncated === true;
  /** Adds or removes a status from the filter; none selected shows every agent. */
  const toggleStatus = (s: HealthStatus) => setStatus((cur) => (cur.includes(s) ? cur.filter((c) => c !== s) : [...cur, s]));
  const pages = portfolio.data?.pages ?? [];
  // The cursor is an offset into an order recomputed per page, so a page may repeat an agent: the first occurrence wins.
  const seenAgents = new Set<string>();
  const items = pages.flatMap((p) => p.items).filter((i) => !seenAgents.has(i.agentId) && seenAgents.add(i.agentId));
  // Incidents are a property of the period, repeated on every page: the first is enough.
  const incidents = pages[0]?.platformIncidents ?? [];
  const agentsTruncated = pages[0]?.agentsTruncated === true;
  // A failed background refetch keeps the last good list; only a failed first load has nothing to show.
  const loadFailed = portfolio.isError && !portfolio.data;

  return (
    <div className="space-y-6" data-testid="health-overview-page">
      <div className="flex flex-col gap-4 @3xl/main:flex-row @3xl/main:items-end @3xl/main:justify-between">
        <div>
          <h1 className="flex items-center gap-2 text-3xl font-bold text-foreground">
            <HeartPulse className="h-8 w-8 text-primary" aria-hidden="true" />
            {t("health.overview.title", "Agent health")}
          </h1>
          <p className="mt-1 text-muted-foreground">
            {t("health.overview.subtitle", "Which agents are doing their job, and which need you first.")}
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <PeriodToggle value={period} onChange={setPeriod} testIdPrefix="health-overview-period" />
          <select className={selectClass} value={sort} aria-label={t("health.overview.sort", "Sort")} onChange={(e) => setSort(e.target.value as PortfolioSort)} data-testid="health-overview-sort">
            {SORTS.map((s) => (
              <option key={s} value={s}>{t(SORT_LABEL[s][0], SORT_LABEL[s][1])}</option>
            ))}
          </select>
        </div>
      </div>

      {statusesUncalculated && status.length === 0 ? (
        // Every status is null (a backend that calculates none): four tiles of 0 would read as "nothing wrong",
        // and a status filter would match no agent. A filter already chosen keeps the tiles, so it can be cleared.
        <p className="rounded-xl border border-border bg-muted/30 p-4 text-sm text-muted-foreground" data-testid="health-status-uncalculated">
          {t("health.overview.statusesUncalculated", "Agent statuses are not calculated on this deployment yet.")}
        </p>
      ) : (
        <StatusTiles counts={counts} lowerBound={countsLowerBound} selected={status} onToggle={toggleStatus} loading={unfiltered.isLoading} failed={unfiltered.isError && !unfiltered.data} />
      )}

      {incidents.length > 0 && (
        <div className="flex items-start gap-3 rounded-xl border border-warning/40 bg-warning/10 p-4 text-sm" role="status" data-testid="health-platform-incident">
          <CloudAlert className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
          <div className="space-y-1">
            <p className="font-medium text-foreground">{t("health.overview.incidentTitle", "A platform incident touched several agents")}</p>
            <p className="text-muted-foreground">
              {t("health.overview.incidentBody", "These failures come from the model providers or the platform, not from the agents' configuration, so they are not counted against the agents.")}
            </p>
            <ul className="list-disc ps-5 text-xs text-muted-foreground">
              {incidents.map((i) => (
                <li key={`${i.failureClass}-${i.from}`}>
                  {t("health.overview.incident", {
                    failureClass: i.failureClass,
                    count: i.agents,
                    // Incidents are detected per day: `from` and `to` are days, not instants.
                    from: formatShortDate(i.from),
                    to: formatShortDate(i.to),
                    defaultValue: "{{failureClass}}: {{count}} agents, {{from}} to {{to}}",
                  })}
                </li>
              ))}
            </ul>
          </div>
        </div>
      )}

      {agentsTruncated && (
        // The agents past the backend's cap are in no page and in no incident count.
        <p className="text-xs text-muted-foreground" role="status" data-testid="health-overview-truncated">
          {t("health.overview.agentsTruncated", "There are more agents than one overview covers: agents past the limit are not listed and not counted in incidents.")}
        </p>
      )}

      {portfolio.isLoading && (
        <ul className="space-y-3" data-testid="health-overview-loading">
          {Array.from({ length: 3 }).map((_, i) => (
            <li key={i} className="space-y-3 rounded-xl border border-border bg-card p-4">
              <div className="flex items-center gap-3">
                <Skeleton className="h-5 w-48" />
                <Skeleton className="h-6 w-28 rounded-full" />
              </div>
              <Skeleton className="h-4 w-2/3" />
              <div className="grid gap-2 @3xl/main:grid-cols-3">
                <Skeleton className="h-16 w-full" />
                <Skeleton className="h-16 w-full" />
                <Skeleton className="h-16 w-full" />
              </div>
            </li>
          ))}
        </ul>
      )}
      {loadFailed && (
        <ErrorState error={portfolio.error} message={t("health.overview.loadError", "The agents' health could not be loaded.")} onRetry={() => void portfolio.refetch()} retryLabel={t("common.retry", "Retry")} />
      )}
      {portfolio.data && items.length === 0 && (
        <div data-testid="health-overview-empty">
          <EmptyState
            icon={HeartPulse}
            title={status.length > 0 ? t("health.overview.empty", "No agents match.") : t("health.overview.noAgents", "No agents to show yet")}
            description={
              status.length > 0 && statusesUncalculated
                ? undefined
                : status.length > 0
                  ? t("health.overview.emptyFiltered", "Choose another status, or clear the filter to see every agent.")
                  : t("health.overview.noAgentsHint", "An agent appears here once you may view it; its health fills in as people talk to it.")
            }
          />
        </div>
      )}
      {portfolio.data && items.length === 0 && status.length > 0 && statusesUncalculated && (
        // Every agent's status is null, which no status filter matches; an empty filter result otherwise is just "no agents match".
        <p className="text-xs text-muted-foreground" data-testid="health-overview-empty-status">
          {t("health.overview.emptyStatus", "Agent statuses are not calculated on this deployment yet, so a status filter matches no agent.")}
        </p>
      )}
      {items.length > 0 && (
        <ul className="space-y-3">
          {items.map((item) => <Row key={item.agentId} item={item} />)}
        </ul>
      )}
      {portfolio.hasNextPage && (
        <Button variant="outline" size="sm" disabled={portfolio.isFetchingNextPage} onClick={() => void portfolio.fetchNextPage()} data-testid="health-overview-more">
          {t("health.overview.loadMore", "Load more")}

        </Button>
      )}
    </div>
  );
}
