import { useState, useEffect, useMemo, useCallback, useRef } from "react";
import { Link, useNavigate } from "react-router-dom";
import { useTranslation } from "react-i18next";
import {
  Plus,
  AlertCircle,
  RefreshCw,
  LayoutGrid,
  List,
  Star,
  CheckSquare,
  Square,
  Trash2,
  Users,
  ChevronDown,
} from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { useAllEnrichedGroupDescriptors, useDeleteGroup } from "@eddi/app-kit/hooks/use-groups";
import { useAllAgentDescriptors, groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import { Button } from "@eddi/ui";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { PermanentDeleteOption } from "@eddi/app-kit/components/shared/permanent-delete-option";
import { WorkforceCard } from "@/components/workforce/workforce-card";
import { AgentWorkforceCard } from "@/components/workforce/agent-workforce-card";
import { KnowledgeHealthCard } from "@/components/workforce/knowledge-health-card";
import { QuickActions } from "@/components/workforce/quick-actions";
import { OnboardingHero } from "@/components/workforce/onboarding-hero";
import { useRecentAgents } from "@/hooks/use-recent-agents";
import { usePinnedGroups } from "@/hooks/use-pinned-groups";
import { TemplatesPanel } from "@/components/workforce/templates-panel";
import type { DiscussionTemplate } from "@/hooks/use-templates";
import { useWorkforceAccess } from "@eddi/app-kit/hooks/use-workforce-access";
import { EndUserCatalog, CatalogPreview } from "@/components/workforce/catalog-view";
import { HomeComposer, RecentSessions } from "@/components/workforce/workforce-home";
import { toast } from "sonner";

// ─── View mode persistence ───────────────────────────────────────

const VIEW_MODE_KEY = "workforce-view-mode";

function getStoredViewMode(): "grid" | "list" {
  try {
    const stored = localStorage.getItem(VIEW_MODE_KEY);
    if (stored === "grid" || stored === "list") return stored;
  } catch {
    // localStorage may be unavailable
  }
  return "grid";
}

// ─── Loading Skeleton ────────────────────────────────────────────

function DashboardSkeleton() {
  return (
    <div data-testid="workforce-dashboard-skeleton" className="space-y-8">
      {/* Workforce skeleton */}
      <div>
        <Skeleton className="h-5 w-40 mb-4" />
        <div className="flex gap-3 overflow-hidden">
          {Array.from({ length: 5 }).map((_, i) => (
            <Skeleton key={i} className="h-36 w-36 shrink-0 rounded-xl" />
          ))}
        </div>
      </div>

      {/* Health skeleton */}
      <Skeleton className="h-40 rounded-xl" />

      {/* Task forces skeleton */}
      <div>
        <Skeleton className="h-5 w-48 mb-4" />
        <div className="@container/br-dash">
          <div className="grid grid-cols-1 @[32rem]/br-dash:grid-cols-2 @[56rem]/br-dash:grid-cols-3 gap-5">
            {Array.from({ length: 3 }).map((_, i) => (
              <Skeleton key={i} className="h-48 rounded-xl" />
            ))}
          </div>
        </div>
      </div>
    </div>
  );
}

// ─── Error State ─────────────────────────────────────────────────

function DashboardError({ onRetry }: { onRetry: () => void }) {
  const { t } = useTranslation();

  return (
    <div className="flex flex-col items-center justify-center gap-4 py-24">
      <AlertCircle className="h-12 w-12 text-destructive/60" />
      <p className="text-sm text-muted-foreground text-center max-w-xs">
        {t(
          "Workforce.dashboard.loadError",
          "Couldn't load your workspace. Please try again.",
        )}
      </p>
      <Button variant="outline" size="sm" onClick={onRetry}>
        <RefreshCw className="h-4 w-4" />
        {t("Workforce.dashboard.retry", "Retry")}
      </Button>
    </div>
  );
}

// (DashboardEmpty replaced by OnboardingHero component)

// ─── View Toggle ─────────────────────────────────────────────────

function ViewToggle({
  viewMode,
  onViewModeChange,
}: {
  viewMode: "grid" | "list";
  onViewModeChange: (mode: "grid" | "list") => void;
}) {
  const { t } = useTranslation();

  return (
    <div className="inline-flex rounded-lg border border-border" role="toolbar" aria-label={t("Workforce.dashboard.viewToggle", "View mode")}>
      <button
        type="button"
        onClick={() => onViewModeChange("grid")}
        className={cn(
          "inline-flex items-center gap-1.5 rounded-s-lg ps-3 pe-3 py-1.5 text-sm font-medium transition-colors",
          "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:z-10 relative",
          viewMode === "grid"
            ? "bg-muted text-foreground"
            : "text-muted-foreground hover:bg-muted/50",
        )}
        aria-label={t("Workforce.dashboard.gridView", "Grid view")}
        aria-pressed={viewMode === "grid"}
      >
        <LayoutGrid className="h-4 w-4" />
      </button>
      <button
        type="button"
        onClick={() => onViewModeChange("list")}
        className={cn(
          "inline-flex items-center gap-1.5 rounded-e-lg ps-3 pe-3 py-1.5 text-sm font-medium transition-colors",
          "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:z-10 relative",
          viewMode === "list"
            ? "bg-muted text-foreground"
            : "text-muted-foreground hover:bg-muted/50",
        )}
        aria-label={t("Workforce.dashboard.listView", "List view")}
        aria-pressed={viewMode === "list"}
      >
        <List className="h-4 w-4" />
      </button>
    </div>
  );
}

// ─── New Task Force dashed card ──────────────────────────────────

function NewTaskForceCard() {
  const { t } = useTranslation();

  return (
    <Link
      className={cn(
        "hidden @[32rem]/br-dash:flex",
        "flex-col items-center justify-center gap-3 rounded-xl border-2 border-dashed p-5 transition-all duration-150",
        "border-border text-muted-foreground hover:border-primary/70 hover:text-primary hover:bg-primary/5",
        "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2",
        "min-h-48",
      )}
      to="/workforce/new"
      aria-label={t("Workforce.dashboard.assembleTaskForce", "Assemble Task Force")}
    >
      <Plus className="h-8 w-8" />
      <span className="text-sm font-medium">
        {t("Workforce.dashboard.assembleTaskForce", "Assemble Task Force")}
      </span>
    </Link>
  );
}

// ─── Mobile FAB ──────────────────────────────────────────────────

function MobileFab() {
  const { t } = useTranslation();
  return (
    <Link
      to="/workforce/new"
      className={cn(
        "fixed bottom-24 z-40",
        "end-5",
        "flex h-14 w-14 items-center justify-center rounded-full",
        "bg-primary text-primary-foreground shadow-lg",
        "hover:bg-primary/90 active:scale-95",
        "transition-colors duration-150",
        "sm:hidden",
      )}
      aria-label={t("Workforce.dashboard.assembleTaskForce", "Assemble Task Force")}
    >
      <Plus className="h-6 w-6" />
    </Link>
  );
}

// ─── Workforce Section ───────────────────────────────────────────

/** Agents shown before the section offers "Show all" (about two rows). */
const WORKFORCE_COLLAPSED_COUNT = 12;

function WorkforceSection() {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(false);
  const orderByRecentUse = useRecentAgents();
  // Descriptors are per version, so a single page can hold fewer distinct agents
  // than its size. Page through all of them so no agent is ever missing.
  const { data: agentPages, isError, isComplete, fetchNextPage } = useAllAgentDescriptors();
  const agentsRaw = useMemo(() => agentPages?.pages.flat(), [agentPages]);
  const navigate = useNavigate();

  const agents = useMemo(
    // Most recently used by this user first, then the rest by last modified.
    () => (agentsRaw ? orderByRecentUse(groupAgentsByName(agentsRaw)) : []),
    [agentsRaw, orderByRecentUse],
  );

  if (!agents.length) return null;

  const collapsible = agents.length > WORKFORCE_COLLAPSED_COUNT;
  const visible =
    collapsible && !expanded ? agents.slice(0, WORKFORCE_COLLAPSED_COUNT) : agents;

  return (
    <section
      aria-label={t("workforce.title", "Your Digital Workforce")}
      className="br-section-enter"
      style={{ '--enter-delay': '0ms' } as React.CSSProperties}
    >
      <div className="flex items-center justify-between mb-3">
        <h2 className="text-lg font-semibold text-foreground">
          {t("workforce.title", "Your Digital Workforce")}
        </h2>
        <span className="text-xs text-muted-foreground">
          {t("workforce.count", "{{count}} experts", {
            count: agents.length,
          })}
        </span>
      </div>

      <div
        data-testid="workforce-agent-grid"
        className={cn(
          "grid grid-cols-[repeat(auto-fill,minmax(120px,1fr))] gap-2 pb-2",
          // Keep a very large workforce from pushing the rest of the page away.
          expanded && "max-h-[28rem] overflow-y-auto pe-1",
        )}
      >
        {visible.map((agent) => {
          const idMatch = agent.resource?.match(
            /\/agentstore\/agents\/([^?]+)/,
          );
          const agentId = idMatch?.[1] ?? agent.resource ?? "";

          return (
            <AgentWorkforceCard
              key={agent.resource}
              name={agent.name || t("workforce.unnamed", "Unnamed Agent")}
              agentId={agentId}
              description={agent.description}
              onClick={() => navigate(`/workforce/chat?agentId=${agentId}`)}
            />
          );
        })}
      </div>

      {isError && !isComplete && (
        <div
          role="alert"
          data-testid="workforce-load-incomplete"
          className="mt-1 flex items-center gap-2 text-xs text-muted-foreground"
        >
          <AlertCircle className="h-3.5 w-3.5 shrink-0" />
          <span>
            {t("workforce.loadIncomplete", "Some experts could not be loaded.")}
          </span>
          <Button
            variant="ghost"
            size="sm"
            data-testid="workforce-load-retry"
            onClick={() => void fetchNextPage()}
          >
            {t("common.retry", "Retry")}
          </Button>
        </div>
      )}

      {collapsible && (
        <Button
          variant="ghost"
          size="sm"
          className="mt-1 text-muted-foreground"
          aria-expanded={expanded}
          data-testid="workforce-toggle-all"
          onClick={() => setExpanded((v) => !v)}
        >
          {expanded
            ? t("workforce.showLess", "Show fewer")
            : t("workforce.showAll", "Show all {{total}}", {
                total: agents.length,
              })}
          <ChevronDown
            className={cn("ms-1 h-4 w-4 transition-transform", expanded && "rotate-180")}
          />
        </Button>
      )}
    </section>
  );
}

// ─── Dashboard Page ──────────────────────────────────────────────

/**
 * An author (`eddi-editor` / `eddi-admin`) gets the building dashboard, read
 * from the group and agent stores; everyone else gets the catalog of what they
 * may use — those stores would answer them 403.
 */
function WorkforceDashboard() {
  const { canAuthor } = useWorkforceAccess();
  return canAuthor ? <AuthorDashboard /> : <EndUserCatalog />;
}

function AuthorDashboard() {
  const { t } = useTranslation();
  // Every task force, not the first page: pins and bulk delete act on all of them.
  const { data: boards, isLoading, isError, refetch } = useAllEnrichedGroupDescriptors();
  const { pinned, togglePin, isPinned } = usePinnedGroups();
  const deleteGroup = useDeleteGroup();
  const navigate = useNavigate();

  const [viewMode, setViewMode] = useState<"grid" | "list">(getStoredViewMode);
  const [bulkMode, setBulkMode] = useState(false);
  const [bulkDeleteOpen, setBulkDeleteOpen] = useState(false);
  /** Hard delete for the bulk action — explicit opt-in, soft otherwise. */
  const [bulkPermanent, setBulkPermanent] = useState(false);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());

  const pinnedBoards = useMemo(
    () => boards?.filter((b) => pinned.has(b.id)) ?? [],
    [boards, pinned],
  );
  const unpinnedBoards = useMemo(
    () => boards?.filter((b) => !pinned.has(b.id)) ?? [],
    [boards, pinned],
  );

  const toggleSelect = useCallback((id: string) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }, []);

  // A ref, not `deleteGroup.isPending`. The dialog already disables its confirm
  // button on `isPending`, but both come from the same render: the render in
  // which the button is clickable is exactly the one whose closure captured
  // `isPending === false`, so guarding on it cannot catch anything the disabled
  // attribute did not already catch. Two clicks in one tick deleted the same
  // group twice. A ref updates synchronously, so the second call sees it.
  const bulkDeleting = useRef(false);

  const handleBulkDelete = useCallback(async () => {
    if (bulkDeleting.current) return;
    bulkDeleting.current = true;
    let successCount = 0;
    let failCount = 0;
    for (const id of selectedIds) {
      const board = boards?.find((b) => b.id === id);
      if (!board) continue;
      try {
        await deleteGroup.mutateAsync({ id, version: board.version ?? 1, permanent: bulkPermanent });
        successCount++;
      } catch {
        failCount++;
      }
    }
    bulkDeleting.current = false;
    setBulkDeleteOpen(false);
    setBulkPermanent(false);
    setSelectedIds(new Set());
    setBulkMode(false);
    if (failCount === 0) {
      toast.success(
        t("Workforce.dashboard.deletedCount", {
          defaultValue: "Deleted {{count}} task force",
          defaultValue_other: "Deleted {{count}} task forces",
          count: successCount,
        }),
      );
    } else {
      toast.error(
        t("Workforce.dashboard.deletePartialFail", "{{success}} deleted, {{fail}} failed", {
          success: successCount,
          fail: failCount,
        }),
      );
    }
  }, [selectedIds, boards, deleteGroup, bulkPermanent, t]);

  useEffect(() => {
    try {
      localStorage.setItem(VIEW_MODE_KEY, viewMode);
    } catch {
      // localStorage may be unavailable
    }
  }, [viewMode]);

  // Every state below is its own scroller. `workforce-main` clips its content
  // (see the scroll contract in workforce-scroll-contract.test.tsx), so a state
  // rendered without one loses everything below the fold. The empty state did:
  // the onboarding hero is taller than a laptop screen, and its templates — the
  // way to create a first task force — could not be scrolled into view.

  // Loading
  if (isLoading) {
    return (
      <div className="flex-1 min-h-0 overflow-y-auto p-5 md:p-8">
        <DashboardSkeleton />
      </div>
    );
  }

  // Error
  if (isError) {
    return (
      <div className="flex-1 min-h-0 overflow-y-auto p-5 md:p-8">
        <DashboardError onRetry={() => refetch()} />
      </div>
    );
  }

  // Empty
  if (!boards || boards.length === 0) {
    return (
      <div className="flex-1 min-h-0 overflow-y-auto">
        <OnboardingHero />
      </div>
    );
  }

  // Populated — 3-pillar Intelligence Dashboard
  return (
    // On a phone, room to scroll the last card clear of the floating button.
    <div className="flex-1 overflow-auto p-5 max-sm:pb-24 md:p-8 space-y-8">
      {/* ─── Home (T1.4): ask an agent, pick up where you left off ── */}
      <div className="mx-auto w-full max-w-2xl space-y-6">
        <HomeComposer />
        <RecentSessions />
      </div>

      {/* ─── Pillar 1: Your Digital Workforce ────────────────── */}
      <WorkforceSection />

      {/* ─── Quick Actions ───────────────────────────────────── */}
      <section
        aria-label={t("quickActions.title", "Quick Actions")}
        className="br-section-enter"
        style={{ '--enter-delay': '50ms' } as React.CSSProperties}
      >
        <h2 className="text-lg font-semibold text-foreground mb-3">
          {t("quickActions.title", "Quick Actions")}
        </h2>
        <QuickActions />
      </section>

      {/* ─── Knowledge Health ────────────────────────────────── */}
      <KnowledgeHealthCard />

      {/* ─── What end users see (the catalog) ────────────────── */}
      <CatalogPreview />

      {/* ─── Templates ────────────────────────────────────────── */}
      <TemplatesPanel
        onUseTemplate={(template: DiscussionTemplate) => {
          navigate(`/workforce/new?template=${template.id}`);
        }}
      />

      {/* ─── Pinned Task Forces ───────────────────────────────── */}
      {pinnedBoards.length > 0 && (
        <section
          aria-label={t("Workforce.dashboard.pinned", "Pinned")}
          className="br-section-enter"
          style={{ '--enter-delay': '50ms' } as React.CSSProperties}
        >
          <div className="flex items-center gap-2 mb-3">
            <Star className="h-4 w-4 text-primary fill-primary" />
            <h2 className="text-lg font-semibold text-foreground">
              {t("Workforce.dashboard.pinned", "Pinned")}
            </h2>
          </div>
          <div className="@container/br-dash">
            <div className={viewMode === "grid" ? "grid grid-cols-1 @[32rem]/br-dash:grid-cols-2 @[56rem]/br-dash:grid-cols-3 gap-5" : "flex flex-col gap-2"}>
              {pinnedBoards.map((board) => (
                <div key={board.id} className="group relative">
                  {bulkMode && (
                    <button
                      type="button"
                      className="absolute top-2 start-2 z-10 rounded focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1 focus-visible:ring-offset-background"
                      aria-label={selectedIds.has(board.id) ? t("Workforce.dashboard.deselect", "Deselect") : t("Workforce.dashboard.selectItem", "Select")}
                      aria-pressed={selectedIds.has(board.id)}
                      data-testid={`select-board-${board.id}`}
                      onClick={(e) => {
                        e.preventDefault();
                        e.stopPropagation();
                        toggleSelect(board.id);
                      }}
                    >
                      {selectedIds.has(board.id) ? (
                        <CheckSquare className="h-5 w-5 text-primary" />
                      ) : (
                        <Square className="h-5 w-5 text-muted-foreground" />
                      )}
                    </button>
                  )}
                  <WorkforceCard
                    id={board.id}
                    name={board.name}
                    description={board.description}
                    style={board.style}
                    members={board.members?.map((m) => ({
                      agentId: m.agentId,
                      displayName: m.displayName,
                      speakingOrder: null,
                      role: null,
                      memberType: m.memberType,
                    }))}
                    lastModified={board.lastModifiedOn ?? board.createdOn}
                    version={board.version}
                    viewMode={viewMode}
                    isPinned={true}
                    onTogglePin={() => togglePin(board.id)}
                  />
                </div>
              ))}
            </div>
          </div>
        </section>
      )}

      {/* ─── Pillar 2: Active Task Forces ────────────────────── */}
      <section
        aria-label={t("Workforce.dashboard.taskForcesLabel", "Active Task Forces")}
        className="br-section-enter"
        style={{ '--enter-delay': '100ms' } as React.CSSProperties}
      >
        <div className="mb-4 flex flex-col gap-4 sm:flex-row sm:items-start sm:justify-between">
          <div>
            <h2 className="text-lg font-semibold text-foreground">
              {t("Workforce.dashboard.title", "Active Task Forces")}
            </h2>
            <p className="mt-0.5 text-sm text-muted-foreground">
              {t(
                "Workforce.dashboard.subtitle",
                "Collaborative agent groups solving complex challenges.",
              )}
            </p>
          </div>

          <div className="flex items-center gap-2">
            <Button
              variant="ghost"
              size="sm"
              data-testid="bulk-select-toggle"
              onClick={() => {
                setBulkMode(!bulkMode);
                setSelectedIds(new Set());
              }}
            >
              <CheckSquare className="h-4 w-4" />
              {bulkMode
                ? t("Workforce.dashboard.cancel", "Cancel")
                : t("Workforce.dashboard.select", "Select")}
            </Button>
            <ViewToggle viewMode={viewMode} onViewModeChange={setViewMode} />
            <Button asChild variant="primary" size="sm" className="hidden sm:inline-flex">
              <Link to="/workforce/new">
                <Users className="h-4 w-4" />
                {t("Workforce.dashboard.assembleTaskForce", "Assemble Task Force")}
              </Link>
            </Button>
          </div>
        </div>

        {/* Responsive card grid / list */}
        <div className="@container/br-dash">
          {viewMode === "grid" ? (
            <div className="grid grid-cols-1 @[32rem]/br-dash:grid-cols-2 @[56rem]/br-dash:grid-cols-3 gap-5">
              {unpinnedBoards.map((board, index) => (
                <div
                  key={board.id}
                  className="group relative br-card-enter"
                  style={{ '--enter-delay': `${index * 60}ms` } as React.CSSProperties}
                >
                  {bulkMode && (
                    <button
                      type="button"
                      className="absolute top-2 start-2 z-10 rounded focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1 focus-visible:ring-offset-background"
                      aria-label={selectedIds.has(board.id) ? t("Workforce.dashboard.deselect", "Deselect") : t("Workforce.dashboard.selectItem", "Select")}
                      aria-pressed={selectedIds.has(board.id)}
                      data-testid={`select-board-${board.id}`}
                      onClick={(e) => {
                        e.preventDefault();
                        e.stopPropagation();
                        toggleSelect(board.id);
                      }}
                    >
                      {selectedIds.has(board.id) ? (
                        <CheckSquare className="h-5 w-5 text-primary" />
                      ) : (
                        <Square className="h-5 w-5 text-muted-foreground" />
                      )}
                    </button>
                  )}
                  <WorkforceCard
                    id={board.id}
                    name={board.name}
                    description={board.description}
                    style={board.style}
                    members={board.members?.map((m) => ({
                      agentId: m.agentId,
                      displayName: m.displayName,
                      speakingOrder: null,
                      role: null,
                      memberType: m.memberType,
                    }))}
                    lastModified={board.lastModifiedOn ?? board.createdOn}
                    version={board.version}
                    viewMode="grid"
                    isPinned={isPinned(board.id)}
                    onTogglePin={() => togglePin(board.id)}
                  />
                </div>
              ))}

              {/* New task force dashed card */}
              <NewTaskForceCard />
            </div>
          ) : (
            <div className="flex flex-col gap-2">
              {unpinnedBoards.map((board) => (
                <div key={board.id} className="relative">
                  {bulkMode && (
                    <button
                      type="button"
                      className="absolute top-2 start-2 z-10 rounded focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-1 focus-visible:ring-offset-background"
                      aria-label={selectedIds.has(board.id) ? t("Workforce.dashboard.deselect", "Deselect") : t("Workforce.dashboard.selectItem", "Select")}
                      aria-pressed={selectedIds.has(board.id)}
                      data-testid={`select-board-${board.id}`}
                      onClick={(e) => {
                        e.preventDefault();
                        e.stopPropagation();
                        toggleSelect(board.id);
                      }}
                    >
                      {selectedIds.has(board.id) ? (
                        <CheckSquare className="h-5 w-5 text-primary" />
                      ) : (
                        <Square className="h-5 w-5 text-muted-foreground" />
                      )}
                    </button>
                  )}
                  <WorkforceCard
                    id={board.id}
                    name={board.name}
                    description={board.description}
                    style={board.style}
                    members={board.members?.map((m) => ({
                      agentId: m.agentId,
                      displayName: m.displayName,
                      speakingOrder: null,
                      role: null,
                      memberType: m.memberType,
                    }))}
                    lastModified={board.lastModifiedOn ?? board.createdOn}
                    version={board.version}
                    viewMode="list"
                    isPinned={isPinned(board.id)}
                    onTogglePin={() => togglePin(board.id)}
                  />
                </div>
              ))}
            </div>
          )}
        </div>
      </section>

      {/* ─── Bulk action floating bar ─────────────────────────── */}
      {bulkMode && selectedIds.size > 0 && (
        <div className="fixed bottom-6 inset-x-0 z-40 flex justify-center">
          <div className="bg-card border border-border rounded-full shadow-lg ps-4 pe-2 py-2 flex items-center gap-3 animate-in slide-in-from-bottom-4">
            <span className="text-sm font-medium">
              {t("Workforce.dashboard.selected", "{{count}} selected", {
                count: selectedIds.size,
              })}
            </span>
            <Button
              variant="destructive"
              size="sm"
              data-testid="bulk-delete-btn"
              onClick={() => setBulkDeleteOpen(true)}
            >
              <Trash2 className="h-4 w-4" />
              {t("Workforce.dashboard.deleteSelected", "Delete")}
            </Button>
          </div>
        </div>
      )}

      {/* Deleting one task force asks first (WorkforceCard's own AlertDialog);
          deleting several used to not, which had the more destructive action
          carrying the weaker guard. Same dialog, count in the wording. */}
      <AlertDialog
        open={bulkDeleteOpen}
        onOpenChange={(open) => {
          setBulkDeleteOpen(open);
          if (!open) setBulkPermanent(false);
        }}
        title={t("Workforce.dashboard.bulkDeleteTitle", {
          defaultValue: "Dissolve this task force?",
          defaultValue_other: "Dissolve {{count}} task forces?",
          count: selectedIds.size,
        })}
        description={t(
          "Workforce.dashboard.bulkDeleteConfirm",
          "This dissolves every selected task force. Member agents are not affected.",
        )}
        confirmLabel={
          bulkPermanent
            ? t("common.deletePermanently", "Delete permanently")
            : t("common.delete", "Delete")
        }
        cancelLabel={t("common.cancel", "Cancel")}
        isPending={deleteGroup.isPending}
        onConfirm={handleBulkDelete}
      >
        <PermanentDeleteOption
          checked={bulkPermanent}
          onChange={setBulkPermanent}
          consequence={t("groups.deletePermanentlyHint", "Cannot be undone: the group and its standing workspace (backlog, cadences and their schedules) are removed for good. Without this the group is only marked deleted and stays recoverable until purged.")}
        />
      </AlertDialog>

      {/* Mobile FAB */}
      <MobileFab />
    </div>
  );
}

export { WorkforceDashboard };
