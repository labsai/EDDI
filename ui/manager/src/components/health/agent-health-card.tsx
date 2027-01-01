import { useQueries } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { ArrowRight, BellRing, CheckCircle2, HeartPulse } from "lucide-react";
import { useIsAdminOrUnknown, useMayOpenScreen } from "@eddi/app-kit/hooks/use-auth";
import { listAlertEvents } from "@eddi/app-kit/lib/api/alerts";
import { alertKeys } from "@eddi/app-kit/lib/query-keys";
import { useAlertEvents } from "@/hooks/use-alerts";
import { useHealthPortfolio } from "./use-agent-health";
import { Card, CardContent, CardHeader, CardTitle, ErrorState, Skeleton, cn } from "./deps";
import { StatusBadge, StatusIcon } from "./band-badge";
import { STATUS_META } from "./format";
import { reasonText } from "./messages";
import { STATUS_ORDER, attentionItems, countByStatus, statusAccent } from "./portfolio-summary";

/** The open HEALTH alerts the dashboard counts: the inbox's own query, one event fetched for the total. */
const OPEN_HEALTH_ALERTS = { source: "HEALTH", acknowledged: false } as const;

/**
 * Agent Health on the dashboard: how many agents are in each status over the last 7 days (the
 * window the portfolio and the STATUS_CHANGE alerts judge), the agents that need a look first with
 * a link to each one's Health panel, and the open health alerts.
 *
 * It reads the overview's own first page (`useHealthPortfolio("7d", "attention", [])`, the same
 * cache entry), so opening the overview after the dashboard costs no second request. Counts are a
 * lower bound ("+") while the portfolio has more pages or the backend capped it.
 *
 * Shown to the roles that may open the health overview; the alert line only to the roles that may
 * open the alert inbox (the backend refuses `/alerts/events` to a viewer, so it is not asked).
 * Only an administrator may list alerts without naming an agent (anyone else gets 400
 * `AGENT_ID_REQUIRED`), so an administrator gets the count over every agent and an editor the
 * count over the agents the card lists as needing a look, one request each (at most three).
 */
export function AgentHealthCard() {
  const mayOpen = useMayOpenScreen();
  const mayHealth = mayOpen("/manage/health");
  const mayAlerts = mayOpen("/manage/alerts");
  const isAdmin = useIsAdminOrUnknown();
  if (!mayHealth) return null;
  return <AgentHealthCardBody mayAlerts={mayAlerts} isAdmin={isAdmin} />;
}

/** The card itself, mounted only for a role that may open the health overview, so nothing is requested for one that may not. */
function AgentHealthCardBody({ mayAlerts, isAdmin }: { mayAlerts: boolean; isAdmin: boolean }) {
  const { t } = useTranslation();
  const portfolio = useHealthPortfolio("7d", "attention", []);
  const allAlerts = useAlertEvents(OPEN_HEALTH_ALERTS, 0, 1, mayAlerts && isAdmin);
  const first = portfolio.data?.pages[0];
  const items = first?.items ?? [];
  const counts = countByStatus(items);
  const lowerBound = Boolean(first?.nextCursor) || first?.agentsTruncated === true;
  const attention = attentionItems(items);
  const rated = items.some((i) => i.status !== null);
  // An editor: the open health alerts of the agents listed below, each asked with its agentId.
  const perAgent = useQueries({
    queries: (mayAlerts && !isAdmin ? attention : []).map((item) => {
      const query = { ...OPEN_HEALTH_ALERTS, agentId: item.agentId };
      return { queryKey: alertKeys.events(query, 0, 1), queryFn: () => listAlertEvents(query, 0, 1), retry: false };
    }),
  });
  const agentsWithAlerts = isAdmin
    ? []
    : perAgent.flatMap((q, i) => ((q.data?.total ?? 0) > 0 ? [attention[i]!.agentId] : []));
  // An editor's total is a sum: while one agent's query is still pending it is too low, so it is not shown yet.
  const alertsLoading = perAgent.some((q) => q.isPending);
  // A failed alert query is not "no alerts": the total is then a lower bound, and the card says so.
  const alertsIncomplete = mayAlerts && !alertsLoading && (isAdmin ? allAlerts.isError : perAgent.some((q) => q.isError));
  const openAlerts = isAdmin ? (allAlerts.data?.total ?? 0) : perAgent.reduce((sum, q) => sum + (q.data?.total ?? 0), 0);
  // The inbox shows one agent at a time to an editor: open it on that agent when only one has alerts.
  const alertsLink =
    agentsWithAlerts.length === 1
      ? `/manage/alerts?source=HEALTH&agentId=${encodeURIComponent(agentsWithAlerts[0]!)}`
      : "/manage/alerts?source=HEALTH";

  return (
    <Card data-testid="dashboard-health-card">
      <CardHeader className="flex-row items-center justify-between gap-3 space-y-0">
        <CardTitle className="flex items-center gap-2 text-base">
          <HeartPulse className="h-5 w-5 text-primary" aria-hidden="true" />
          {t("dashboard.health.title", "Agent health")}
          <span className="text-xs font-normal text-muted-foreground">{t("dashboard.health.window", "last 7 days")}</span>
        </CardTitle>
        <Link to="/manage/health" className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline" data-testid="dashboard-health-all">
          {t("dashboard.health.all", "All agents")}
          <ArrowRight className="h-3 w-3 rtl:rotate-180" aria-hidden="true" />
        </Link>
      </CardHeader>
      <CardContent className="space-y-4">
        {portfolio.isLoading ? (
          <div className="space-y-3" data-testid="dashboard-health-loading">
            <div className="grid grid-cols-2 gap-2 @2xl/main:grid-cols-4">
              {STATUS_ORDER.map((s) => (
                <Skeleton key={s} className="h-14 w-full rounded-lg" />
              ))}
            </div>
            <Skeleton className="h-10 w-full" />
          </div>
        ) : portfolio.isError && !portfolio.data ? (
          <div data-testid="dashboard-health-error">
            <ErrorState error={portfolio.error} message={t("dashboard.health.error", "Agent health could not be loaded.")} onRetry={() => void portfolio.refetch()} retryLabel={t("common.retry", "Retry")} />
          </div>
        ) : items.length === 0 ? (
          <p className="text-sm text-muted-foreground" data-testid="dashboard-health-empty">
            {t("dashboard.health.empty", "No agents to rate yet. Health fills in once people talk to your agents.")}
          </p>
        ) : !rated ? (
          // Every status is null (a backend that calculates none): four tiles of 0 would read as "nothing wrong".
          <p className="text-sm text-muted-foreground" data-testid="dashboard-health-unrated">
            {t("dashboard.health.unrated", "Statuses are not calculated on this deployment yet.")}
          </p>
        ) : (
          <>
            <ul className="grid grid-cols-2 gap-2 @2xl/main:grid-cols-4" data-testid="dashboard-health-counts">
              {STATUS_ORDER.map((s) => {
                const meta = STATUS_META[s];
                const n = counts[s];
                return (
                  <li
                    key={s}
                    className={cn("flex items-center gap-2.5 rounded-lg border p-2.5", n > 0 && s !== "NOT_ENOUGH_DATA" ? meta.classes : "border-border bg-muted/30 text-muted-foreground")}
                    data-testid={`dashboard-health-count-${s}`}
                  >
                    <StatusIcon status={s} className="h-4 w-4 shrink-0" />
                    <span className="min-w-0">
                      <span className="block text-lg font-bold leading-tight tabular-nums text-foreground">{`${n}${lowerBound ? "+" : ""}`}</span>
                      <span className="block truncate text-xs">{t(`health.status.${meta.key}`, meta.fallback)}</span>
                    </span>
                  </li>
                );
              })}
            </ul>

            {attention.length === 0 ? (
              <p className="flex items-center gap-2 text-sm text-muted-foreground" data-testid={lowerBound ? "dashboard-health-all-clear-partial" : "dashboard-health-all-clear"}>
                <CheckCircle2 className="h-4 w-4 text-emerald-600 dark:text-emerald-400" aria-hidden="true" />
                {lowerBound
                  ? t("dashboard.health.allClearPartial", "None of the agents assessed so far needs attention. More agents were not assessed.")
                  : t("dashboard.health.allClear", "No agent needs attention right now.")}
              </p>
            ) : (
              <div>
                <h3 className="mb-2 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                  {t("dashboard.health.needsLook", "Needs a look")}
                </h3>
                <ul className="space-y-2" data-testid="dashboard-health-attention">
                  {attention.map((item) => (
                    <li key={item.agentId}>
                      <Link
                        to={`/manage/agentview/${encodeURIComponent(item.agentId)}#health`}
                        className={cn("flex flex-wrap items-center gap-x-3 gap-y-1 rounded-lg border border-s-4 border-border bg-background/50 px-3 py-2 transition-colors hover:bg-muted/50", statusAccent(item.status))}
                        data-testid={`dashboard-health-agent-${item.agentId}`}
                      >
                        <span className="min-w-0 truncate text-sm font-medium text-foreground">{item.agentName || t("agents.unnamed", "Unnamed Agent")}</span>
                        {item.status && <StatusBadge status={item.status} />}
                        {item.topReason && <span className="w-full truncate text-xs text-muted-foreground @xl/main:w-auto @xl/main:flex-1" dir="auto">{reasonText(t, item.topReason)}</span>}
                      </Link>
                    </li>
                  ))}
                </ul>
              </div>
            )}
          </>
        )}

        {alertsIncomplete && (
          <p className="text-xs text-muted-foreground" role="status" data-testid="dashboard-health-alerts-incomplete">
            {t("dashboard.health.alertsIncomplete", "Some open health alerts could not be loaded, so the count may be too low.")}
          </p>
        )}

        {mayAlerts && !alertsLoading && openAlerts > 0 && (
          <Link
            to={alertsLink}
            className="flex items-center gap-2 rounded-lg border border-warn-500/30 bg-warn-500/5 px-3 py-2 text-sm text-foreground transition-colors hover:bg-warn-500/10"
            data-testid="dashboard-health-alerts"
          >
            <BellRing className="h-4 w-4 shrink-0 text-warn-600 dark:text-warn-400" aria-hidden="true" />
            <span className="flex-1">{t("dashboard.health.openAlerts", { count: openAlerts, defaultValue: "{{count}} open health alerts" })}</span>
            <ArrowRight className="h-3.5 w-3.5 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
          </Link>
        )}
      </CardContent>
    </Card>
  );
}
