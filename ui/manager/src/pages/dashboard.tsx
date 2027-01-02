import { useEffect, useMemo } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import {
  LayoutDashboard,
  Bot,
  Workflow,
  MessageSquare,
  FileCode,
  Plus,
  Wand2,
  MessageCircle,
  ArrowRight,
  FileText,
  ShieldCheck,
  KeyRound,
  Server,
  Cloud,
  CheckCircle2,
  AlertTriangle,
  Sparkles,
  Network,
  Users,
  MessageSquareHeart,
} from "lucide-react";
import {
  useDashboardStats,
  useRecentAgents,
  useRecentConversations,
  useCoordinatorStatusLight,
} from "@/hooks/use-dashboard";
import { groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import { usePlatformStatus } from "@/hooks/use-platform-status";
import { useIsAdminOrUnknown, useMayOpenScreen } from "@eddi/app-kit/hooks/use-auth";
import { isApiError } from "@eddi/app-kit/lib/api-client";
import { useVaultHealth } from "@eddi/app-kit/hooks/use-secrets";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { Button } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { ErrorState } from "@/components/shared/error-state";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";
import { cn, formatRelativeTime } from "@eddi/app-kit/lib/utils";
import { useOnboarding } from "@/hooks/use-onboarding";
import { parseConversationUri } from "@eddi/app-kit/lib/api/conversations";
import { useAgentNames } from "@/hooks/use-agent-names";
import { useOperatorConfig, useOperatorUpgradeAssessment } from "@/hooks/use-operator";
import { useAttentionCount } from "@/hooks/use-ratings";
import { OperatorUpgradeHint } from "@/components/operator/operator-upgrade-hint";
import { AgentHealthCard } from "@/components/health/agent-health-card";
import { UserSurveyCard } from "@/components/shared/user-survey-card";

// ─── State badge color helper ────────────────────────────────────────────────

const STATE_COLORS: Record<string, string> = {
  READY: "bg-emerald-500/10 text-emerald-600 dark:text-emerald-400",
  IN_PROGRESS: "bg-blue-500/10 text-blue-600 dark:text-blue-400",
  ERROR: "bg-red-500/10 text-red-600 dark:text-red-400",
  ENDED: "bg-gray-500/10 text-gray-500",
};

// ─── Dashboard Page ──────────────────────────────────────────────────────────

export function DashboardPage() {
  const { t } = useTranslation();
  const {
    data: stats,
    isLoading: statsLoading,
    isError: statsError,
    error: statsErr,
    refetch: refetchStats,
  } = useDashboardStats();
  // A failed load used to fall through to the empty state — "No conversations
  // yet" over a dead server. Without data to show, the error is shown instead.
  const {
    data: recentAgentsRaw,
    isLoading: agentsLoading,
    isError: agentsFailed,
    error: agentsErr,
    refetch: refetchAgents,
  } = useRecentAgents();
  const {
    data: recentConversations,
    isLoading: convsLoading,
    isError: convsFailed,
    error: convsErr,
    refetch: refetchConvs,
  } = useRecentConversations(5);
  // Coordinator status and vault health are eddi-admin endpoints. For a user
  // whose token shows other EDDI roles they are not requested at all, and the
  // strip says "requires admin" — it used to fire both, get two 403s, and show
  // "Coordinator —" and "Vault unavailable" as if something were down.
  const mayOpen = useMayOpenScreen();
  const mayGuidedSetup = mayOpen("/manage/agents/wizard");
  const canSeeAdminHealth = useIsAdminOrUnknown();
  const { data: coordinatorStatus, error: coordinatorError } = useCoordinatorStatusLight({
    enabled: canSeeAdminHealth,
  });
  const platformStatus = usePlatformStatus();
  const { data: vaultHealth, isLoading: vaultLoading } = useVaultHealth({ enabled: canSeeAdminHealth });
  const coordinatorForbidden =
    !canSeeAdminHealth || (isApiError(coordinatorError) && (coordinatorError.status === 401 || coordinatorError.status === 403));
  const vaultForbidden = !canSeeAdminHealth || vaultHealth?.forbidden === true;
  // Every agent's name, not the first page's: with more than 50 agents the
  // recent conversations of the rest read "Unnamed Agent".
  const { names: agentNameMap } = useAgentNames();

  const recentAgents = useMemo(
    () => recentAgentsRaw ? groupAgentsByName(recentAgentsRaw).slice(0, 4) : [],
    [recentAgentsRaw],
  );

  // Auto-trigger dashboard onboarding chapter on first visit
  const maybeAutoStart = useOnboarding((s) => s.maybeAutoStart);
  useEffect(() => {
    // Small delay so DOM elements are rendered for spotlight targeting
    const timer = setTimeout(() => maybeAutoStart("dashboard"), 500);
    return () => clearTimeout(timer);
  }, [maybeAutoStart]);

  const statCards = [
    {
      label: t("pages.dashboard.activeAgents"),
      failed: stats?.failed?.includes("agents") ?? false,
      value: stats?.agentCount ?? 0,
      capped: stats?.agentCountCapped ?? false,
      icon: Bot,
      gradient: "from-brand-500/10 to-primary/5",
      iconColor: "text-primary bg-primary/10",
      to: "/manage/agents",
    },
    {
      label: t("pages.dashboard.totalWorkflows"),
      failed: stats?.failed?.includes("workflows") ?? false,
      value: stats?.workflowCount ?? 0,
      capped: stats?.workflowCountCapped ?? false,
      icon: Workflow,
      gradient: "from-emerald-500/10 to-emerald-500/5",
      iconColor: "text-emerald-600 dark:text-emerald-400 bg-emerald-500/10",
      to: "/manage/workflows",
    },
    {
      label: t("pages.dashboard.totalConversations"),
      failed: stats?.failed?.includes("conversations") ?? false,
      value: stats?.conversationCount ?? 0,
      capped: stats?.conversationCountCapped ?? false,
      icon: MessageSquare,
      gradient: "from-blue-500/10 to-blue-500/5",
      iconColor: "text-blue-600 dark:text-blue-400 bg-blue-500/10",
      to: "/manage/conversations",
    },
    {
      label: t("pages.dashboard.totalResources"),
      failed: false,
      value: stats?.resourceCount ?? 0,
      capped: false,
      icon: FileCode,
      gradient: "from-violet-500/10 to-violet-500/5",
      iconColor: "text-violet-600 dark:text-violet-400 bg-violet-500/10",
      to: "/manage/resources",
    },
  ];

  // Remove resourceCount card (always 0, no backend endpoint)
  const visibleStatCards = statCards.filter((s) => s.to !== "/manage/resources" || s.value > 0);

  return (
    // pb-8: the last section (Recent agents) otherwise ends flush against the
    // scroll edge, so the final row of cards reads as cut off rather than
    // finished — `main`'s own padding sits outside the scrolling area.
    <div className="space-y-8 pb-8">
      {/* Page header */}
      <div>
        <h1 className="flex items-center gap-2 text-3xl font-bold text-foreground">
          <LayoutDashboard className="h-8 w-8 text-primary" />
          {t("pages.dashboard.title")}
        </h1>
        <p className="mt-1 text-muted-foreground">
          {t("pages.dashboard.subtitle")}
        </p>
      </div>

      {/* ─── Platform Health Strip ─── */}
      <div className="flex w-fit flex-wrap items-center gap-3 rounded-xl border border-border bg-card/50 px-4 py-2.5" role="status" aria-label={t("dashboard.platformHealth", "Platform health")} data-testid="platform-health-strip">
        {/* Platform connectivity */}
        <div className="flex items-center gap-2 text-xs">
          <span className={`inline-flex h-2 w-2 rounded-full ${
            platformStatus.status === "online" ? "bg-emerald-500 animate-pulse"
            : platformStatus.status === "offline" ? "bg-red-500"
            : "bg-muted-foreground animate-pulse"
          }`} />
          <span className="font-medium text-foreground">
            {t("dashboard.platform", "Platform")}
          </span>
          <span className="text-muted-foreground">
            {platformStatus.status === "online"
              ? t("dashboard.online", "Online")
              : platformStatus.status === "offline"
                ? t("dashboard.offline", "Offline")
                : t("dashboard.checking", "Checking…")}
          </span>
        </div>

        <div className="h-4 w-px bg-border" />

        {/* Coordinator */}
        <div className="flex items-center gap-2 text-xs">
          {coordinatorStatus && !coordinatorForbidden ? (
            coordinatorStatus.coordinatorType === "nats" ? (
              <Cloud className="h-3.5 w-3.5 text-blue-500" />
            ) : (
              <Server className="h-3.5 w-3.5 text-purple-500" />
            )
          ) : (
            <Network className="h-3.5 w-3.5 text-muted-foreground" />
          )}
          <span className="text-muted-foreground" data-testid="health-coordinator">
            {coordinatorForbidden
              ? t("dashboard.coordAdminOnly", "Cluster: requires admin")
              : coordinatorStatus
                ? coordinatorStatus.connected
                  ? t("dashboard.coordConnected", "Cluster connected")
                  : t("dashboard.coordDisconnected", "Cluster disconnected")
                : t("dashboard.coordUnknown", "Cluster —")}
          </span>
        </div>

        <div className="h-4 w-px bg-border" />

        {/* Vault */}
        <div className="flex items-center gap-2 text-xs">
          {vaultForbidden ? (
            <KeyRound className="h-3.5 w-3.5 text-muted-foreground" />
          ) : vaultLoading ? (
            <Network className="h-3.5 w-3.5 text-muted-foreground" />
          ) : vaultHealth?.available ? (
            <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500" />
          ) : (
            <AlertTriangle className="h-3.5 w-3.5 text-warn-500" />
          )}
          <span className="text-muted-foreground" data-testid="health-vault">
            {vaultForbidden
              ? t("dashboard.vaultAdminOnly", "Vault: requires admin")
              : vaultLoading
                ? t("dashboard.vaultChecking", "Vault checking…")
              : vaultHealth?.available
                ? t("dashboard.vaultUp", "Vault ready")
                : t("dashboard.vaultDown", "Vault unavailable")}
          </span>
        </div>
      </div>

      {/* ─── Platform Operator discovery ─── */}
      <OperatorDiscoveryCard />

      {/* ─── Ratings that still need a look ─── */}
      <FeedbackAttentionCard />

      {/* Stats cards */}
      {stats?.failed && stats.failed.length > 0 && (
        <RefetchErrorNotice
          onRetry={() => void refetchStats?.()}
          message={t(
            "dashboard.statsPartial",
            "Some counts could not be loaded — they are shown as unavailable, not zero.",
          )}
        />
      )}
      {/* A failed refetch keeps the last good counts on screen; say they are stale.
          Independent of the partial notice: both can be true at once. */}
      {statsError && stats && <RefetchErrorNotice onRetry={() => void refetchStats?.()} />}
      {statsError && !stats ? (
        <div data-tour="dashboard-stats">
          <ErrorState
            error={statsErr}
            message={t("common.error")}
            onRetry={() => void refetchStats?.()}
          />
        </div>
      ) : (
      <div className="cq-stat-grid" data-tour="dashboard-stats">
        {statsLoading
          ? Array.from({ length: 3 }).map((_, i) => (
              <Card key={i}>
                <CardContent className="flex items-center gap-4">
                  <Skeleton className="h-12 w-12 rounded-lg" />
                  <div className="space-y-2">
                    <Skeleton className="h-3 w-20" />
                    <Skeleton className="h-7 w-12" />
                  </div>
                </CardContent>
              </Card>
            ))
          : visibleStatCards.map((stat) => {
              // A count that filled its whole page is a lower bound — say so
              // rather than presenting the page size as the total.
              const shown = `${stat.value.toLocaleString()}${stat.capped ? "+" : ""}`;
              return (
              <Link key={stat.label} to={stat.to} aria-label={`${stat.label}: ${stat.failed ? t("dashboard.countUnavailable", "Could not be loaded") : shown}`}>
                <Card className="group relative overflow-hidden transition-all hover:shadow-lg hover:-translate-y-0.5 active:translate-y-0">
                  {/* Gradient background */}
                  <div className={cn("absolute inset-0 bg-linear-to-br opacity-0 transition-opacity group-hover:opacity-100", stat.gradient)} />
                  <CardContent className="relative flex items-center gap-4">
                    <div className={cn("rounded-lg p-3", stat.iconColor)}>
                      <stat.icon className="h-6 w-6" />
                    </div>
                    <div>
                      <p className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                        {stat.label}
                      </p>
                      <p className="text-2xl font-bold text-foreground tabular-nums" data-testid={`stat-value-${stat.to.split("/").pop()}`}>
                        {stat.failed ? (
                          <span
                            className="flex items-center gap-1 text-warn-500"
                            title={t("dashboard.countUnavailable", "Could not be loaded")}
                          >
                            —
                            <AlertTriangle className="h-4 w-4" aria-label={t("dashboard.countUnavailable", "Could not be loaded")} />
                          </span>
                        ) : stat.value > 0 ? shown : (
                          <span className="flex items-center gap-1 text-muted-foreground/50">
                            0 <Plus className="h-3 w-3" />
                          </span>
                        )}
                      </p>
                    </div>
                  </CardContent>
                </Card>
              </Link>
              );
            })}
      </div>
      )}

      {/* ─── Agent health: statuses, who needs a look, open health alerts ─── */}
      <AgentHealthCard />

      {/* Quick Actions */}
      <div>
        <h2 className="mb-3 text-xs font-semibold uppercase tracking-wider text-muted-foreground">
          {t("pages.dashboard.quickActions")}
        </h2>
        <div className="flex flex-wrap gap-2" data-tour="dashboard-actions">
          {/* Guided setup is eddi-admin only (the setup endpoint writes API keys to
              the vault); an editor creates agents from the Agents page instead. */}
          {mayGuidedSetup && (
            <Button variant="outline" asChild>
              <Link to="/manage/agents/wizard" data-testid="quick-action-new-agent">
                <Wand2 className="h-4 w-4" />
                {t("wizard.title")}
              </Link>
            </Button>
          )}
          <Button variant="outline" asChild>
            <Link to="/manage/chat" data-testid="quick-action-chat">
              <MessageCircle className="h-4 w-4" />
              {t("nav.chat")}
            </Link>
          </Button>
          {/* Admin-only screens are offered only to a role that can open them. */}
          {mayOpen("/manage/logs") && (
            <Button variant="outline" asChild>
              <Link to="/manage/logs" data-testid="quick-action-logs">
                <FileText className="h-4 w-4" />
                {t("dashboard.viewLogs", "View Logs")}
              </Link>
            </Button>
          )}
          {mayOpen("/manage/audit") && (
            <Button variant="outline" asChild>
              <Link to="/manage/audit" data-testid="quick-action-audit">
                <ShieldCheck className="h-4 w-4" />
                {t("dashboard.auditTrail", "Audit trail")}
              </Link>
            </Button>
          )}
          {mayOpen("/manage/secrets") && (
            <Button variant="outline" asChild>
              <Link to="/manage/secrets" data-testid="quick-action-secrets">
                <KeyRound className="h-4 w-4" />
                {t("dashboard.secretVault", "Secrets")}
              </Link>
            </Button>
          )}
          <Button variant="outline" asChild>
            <Link to="/manage/groups/wizard" data-testid="quick-action-new-team">
              <Users className="h-4 w-4" />
              {t("dashboard.createGroup", "New agent team")}
            </Link>
          </Button>
        </div>
      </div>

      {/* ─── Invitation to the user survey, when it is due. Below the deployment's own figures on purpose ─── */}
      <UserSurveyCard />

      {/* Recent conversations */}
      <div>
        <div className="mb-3 flex items-center justify-between">
          <h2 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
            {t("dashboard.recentConversations", "Recent Conversations")}
          </h2>
          <Link
            to="/manage/conversations"
            className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline"
          >
            {t("nav.conversations")}
            <ArrowRight className="h-3 w-3 rtl:rotate-180" />
          </Link>
        </div>

        {convsLoading ? (
          <div className="space-y-2">
            {Array.from({ length: 3 }).map((_, i) => (
              <Card key={i}>
                <CardContent className="flex items-center gap-3 py-3">
                  <Skeleton className="h-8 w-8 rounded-lg" />
                  <div className="flex-1 space-y-1.5">
                    <Skeleton className="h-3 w-40" />
                    <Skeleton className="h-3 w-24" />
                  </div>
                </CardContent>
              </Card>
            ))}
          </div>
        ) : convsFailed && !recentConversations ? (
          <ErrorState
            error={convsErr}
            message={t("common.error")}
            onRetry={() => void refetchConvs()}
          />
        ) : !recentConversations || recentConversations.length === 0 ? (
          <Card>
            <CardContent className="flex items-center gap-3 py-6 text-muted-foreground">
              <MessageSquare className="h-8 w-8 text-muted-foreground/30" />
              <p className="text-sm">{t("dashboard.noConversations", "No conversations yet")}</p>
            </CardContent>
          </Card>
        ) : (
          <div className="flex flex-col gap-4" data-testid="recent-conversations">
            {recentConversations.map((conv) => {
              const convId = parseConversationUri(conv.resource);
              const agentName = agentNameMap.get(conv.agentId);
              const displayTitle = conv.name || agentName || t("agents.unnamed", "Unnamed Agent");
              return (
                <Link key={convId} to={`/manage/conversationview/${convId}`}>
                  <Card className="transition-all hover:shadow-sm hover:border-primary/20">
                    <CardContent className="flex items-center gap-3 py-3">
                      <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-primary/10">
                        <Bot className="h-4 w-4 text-primary" />
                      </div>
                      <div className="min-w-0 flex-1">
                        <p className="truncate text-sm font-medium text-foreground">
                          {displayTitle}
                        </p>
                        <p className="truncate text-xs text-muted-foreground">
                          {convId.slice(0, 12)}… · v{conv.agentVersion}
                        </p>
                      </div>
                      <span className={cn(
                        "shrink-0 rounded-full px-2 py-0.5 text-[10px] font-semibold uppercase tracking-wide",
                        STATE_COLORS[conv.conversationState] ?? STATE_COLORS.ENDED,
                      )}>
                        {t(`dashboard.convState.${conv.conversationState}`, conv.conversationState)}
                      </span>
                      <span className="shrink-0 text-xs text-muted-foreground tabular-nums">
                        {conv.lastModifiedOn ? formatRelativeTime(conv.lastModifiedOn) : "—"}
                      </span>
                    </CardContent>
                  </Card>
                </Link>
              );
            })}
          </div>
        )}
      </div>

      {/* Recent agents */}
      <div data-testid="recent-agents">
        <div className="mb-3 flex items-center justify-between">
          <h2 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
            {t("pages.dashboard.recentAgents")}
          </h2>
          <Link
            to="/manage/agents"
            className="inline-flex items-center gap-1 text-xs font-medium text-primary hover:underline"
          >
            {t("nav.agents")}
            <ArrowRight className="h-3 w-3 rtl:rotate-180" />
          </Link>
        </div>

        {agentsLoading ? (
          <div className="cq-stat-grid">
            {Array.from({ length: 4 }).map((_, i) => (
              <Card key={i}>
                <CardContent className="space-y-3">
                  <Skeleton className="h-5 w-3/4" />
                  <Skeleton className="h-4 w-1/2" />
                  <Skeleton className="h-4 w-full" />
                </CardContent>
              </Card>
            ))}
          </div>
        ) : agentsFailed && !recentAgentsRaw ? (
          <ErrorState
            error={agentsErr}
            message={t("common.error")}
            onRetry={() => void refetchAgents()}
          />
        ) : recentAgents.length === 0 ? (
          <Card>
            <CardContent className="flex flex-col items-center py-8">
              <Bot className="h-10 w-10 text-muted-foreground/50" />
              <p className="mt-3 text-sm text-muted-foreground">
                {t("pages.dashboard.noRecentAgents")}
              </p>
              <Button variant="outline" size="sm" className="mt-3" asChild>
                <Link to={mayGuidedSetup ? "/manage/agents/wizard" : "/manage/agents"}>
                  <Plus className="h-4 w-4" />
                  {t("agents.createAgent")}
                </Link>
              </Button>
            </CardContent>
          </Card>
        ) : (
          <div className="cq-card-grid">
            {recentAgents.map((agent) => (
              <Link key={agent.id} to={`/manage/agentview/${agent.id}`}>
                <Card className="group relative overflow-hidden transition-all hover:shadow-md hover:border-primary/30 hover:-translate-y-0.5 active:translate-y-0">
                  <div className="absolute inset-0 bg-linear-to-br from-primary/5 to-transparent opacity-0 transition-opacity group-hover:opacity-100" />
                  <CardHeader className="relative">
                    <CardTitle className="truncate text-base">{agent.name || t("agents.unnamed", "Unnamed Agent")}</CardTitle>
                  </CardHeader>
                  <CardContent className="relative pt-0">
                    <p className="text-xs text-muted-foreground truncate">
                      {agent.description || "—"}
                    </p>
                    <p className="mt-2 text-xs text-muted-foreground/70">
                      {agent.lastModifiedOn ? formatRelativeTime(agent.lastModifiedOn) : "—"}
                    </p>
                  </CardContent>
                </Card>
              </Link>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}

/**
 * Discovery card for the Platform Operator.
 *
 * The operator is off by default, which makes it easy to never find. This card
 * is the entry point; it disappears once the operator is running so the
 * dashboard doesn't nag about a decision already made.
 */
function OperatorDiscoveryCard() {
  const { t } = useTranslation();
  const { data: config, isLoading, isError } = useOperatorConfig();
  const upgrade = useOperatorUpgradeAssessment(config);

  if (isLoading || isError) return null;
  // A running operator that predates this Manager is the one thing about an
  // existing operator worth a dashboard line — it will not update itself.
  if (upgrade?.needed) return <OperatorUpgradeHint testId="operator-dashboard-upgrade-hint" />;
  // Otherwise hide once an operator exists at all — a paused one is
  // configured, not undiscovered.
  if (config?.agentId) return null;

  return (
    <Card className="border-primary/30 bg-primary/5" data-testid="operator-discovery-card">
      <CardContent className="flex flex-wrap items-center justify-between gap-4 py-5">
        <div className="flex items-start gap-3">
          <Sparkles className="mt-0.5 h-6 w-6 shrink-0 text-primary" />
          <div>
            <p className="font-medium">{t("operator.discovery.title", "Meet your Platform Operator")}</p>
            <p className="text-sm text-muted-foreground">
              {t("operator.discovery.description", "An assistant that inspects and operates this deployment. Off by default; every change it makes pauses for your approval.")}
            </p>
          </div>
        </div>
        <Button asChild>
          <Link to="/manage/operator">{t("operator.discovery.action", "Activate")}</Link>
        </Button>
      </CardContent>
    </Card>
  );
}

/**
 * Ratings needing attention (NEW and low or commented), across every agent —
 * which only an administrator may ask for, so only they see it. Hidden at zero
 * so it never nags; shares its query (and its poll) with the sidebar badge.
 */
function FeedbackAttentionCard() {
  const { t } = useTranslation();
  const mayOpen = useMayOpenScreen();
  const enabled = useIsAdminOrUnknown() && mayOpen("/manage/feedback");
  const { data: count } = useAttentionCount(undefined, enabled);
  if (!enabled || !count) return null;

  return (
    <Card className="border-warn-500/30 bg-warn-500/5" data-testid="feedback-attention-card">
      <CardContent className="flex flex-wrap items-center justify-between gap-4 py-5">
        <div className="flex items-start gap-3">
          <MessageSquareHeart className="mt-0.5 h-6 w-6 shrink-0 text-warn-500" />
          <div>
            <p className="font-medium">{t("feedback.dashboardTitle", "Feedback needing attention")}</p>
            <p className="text-sm text-muted-foreground" data-testid="feedback-attention-count">
              {t("feedback.attentionCount", { n: count, defaultValue: "Ratings needing attention: {{n}}" })}
            </p>
          </div>
        </div>
        <Button asChild variant="outline">
          <Link to="/manage/feedback">{t("feedback.review", "Review")}</Link>
        </Button>
      </CardContent>
    </Card>
  );
}
