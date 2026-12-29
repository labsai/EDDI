import { lazy, Suspense, useState } from "react";
import { useParams, useNavigate, useLocation, Link } from "react-router-dom";
import { useTranslation } from "react-i18next";
import {
  PanelLeftClose,
  PanelLeftOpen,
  Plus,
  Sun,
  Moon,
  X,
  Users,
  BarChart3,
  Home,
  Brain,
  LibraryBig,
  MessageSquarePlus,
  ChevronDown,
} from "lucide-react";
import { Button, useTheme } from "@eddi/ui";
import { cn } from "@eddi/app-kit/lib/utils";
import { useEnrichedGroupDescriptors } from "@eddi/app-kit/hooks/use-groups";
import { useStreamingGroupIds } from "@eddi/app-kit/hooks/use-group-discussion-stream";
import { useAllAgentDescriptors, groupAgentsByName } from "@eddi/app-kit/hooks/use-agents";
import { type DiscussionStyle } from "@eddi/app-kit/lib/api/groups";
import { styleDisplay } from "@eddi/conversation/team";
import { getInitials } from "@eddi/app-kit/lib/utils";
import { ModeSwitcher } from "@eddi/app-kit/components/shared/mode-switcher";
import { BrandIcon, BrandWordmark } from "@eddi/app-kit/components/layout/brand-logo";
import { useBrand } from "@eddi/app-kit/hooks/use-brand";
import { useWorkforceAccess } from "@eddi/app-kit/hooks/use-workforce-access";
import { useCatalogAgents, useCatalogGroups } from "@/hooks/use-catalog";
import { useAgentDisplayNames } from "@/hooks/use-agent-display-names";
import { useStoredFlag } from "@/hooks/use-stored-flag";
import { SidebarSectionHeading } from "@/components/workforce/sidebar-section-heading";
import { NEW_CHAT_STATE } from "@/lib/workforce-keyboard";
import { catalogDisplayName } from "@eddi/app-kit/lib/api/catalog";
// Lazy: the Workforce layout (and so this sidebar) is in the entry chunk shared
// with /manage, and the session list — its queries, mutations and dialog — is
// Workforce-only code the Manager's first load should not carry.
const SessionList = lazy(() => import("@/components/workforce/session-list").then((m) => ({ default: m.SessionList })));

// ─── Types ───────────────────────────────────────────────────────

export interface WorkforceSidebarProps {
  collapsed: boolean;
  onToggle: () => void;
  onClose?: () => void;
  /** Called when "New chat" is chosen, so a drawer can get out of the composer's way. */
  onNewChat?: () => void;
}

/** Agents listed before the section offers "Show all". */
const SIDEBAR_AGENT_LIMIT = 10;

// ─── Component ───────────────────────────────────────────────────

export function WorkforceSidebar({
  collapsed,
  onToggle,
  onClose,
  onNewChat,
}: WorkforceSidebarProps) {
  const { boardId } = useParams<{ boardId: string }>();
  const navigate = useNavigate();
  const location = useLocation();
  const { t } = useTranslation();
  const { productName } = useBrand();
  const { theme, setTheme } = useTheme();
  const [teamsOpen, toggleTeams] = useStoredFlag("workforce-sidebar-open-teams", true);

  const { canAuthor } = useWorkforceAccess();
  // An author reads the group store (everything they may edit, listed or not);
  // an end user reads the catalog — `/groupstore` would answer them 403.
  const { data: storeBoards } = useEnrichedGroupDescriptors(50, 0, "", canAuthor);
  const { data: catalogGroups } = useCatalogGroups(!canAuthor);
  const boards = canAuthor
    ? storeBoards
    : catalogGroups?.map((g) => ({
        id: g.groupId,
        version: g.version,
        name: g.name ?? "",
        style: g.style ?? undefined,
        memberCount: g.members.length,
      }));
  // Agent teams with a discussion running right now — so leaving the board
  // doesn't hide the fact that it is still going.
  const streamingBoardIds = useStreamingGroupIds();

  const cycleTheme = () => {
    const order: Array<"light" | "dark" | "system"> = [
      "light",
      "dark",
      "system",
    ];
    const idx = order.indexOf(theme);
    setTheme(order[(idx + 1) % order.length]!);
  };

  const themeName =
    theme === "system"
      ? t("Workforce.themeSystem", "System")
      : theme === "dark"
        ? t("Workforce.themeDark", "Dark")
        : t("Workforce.themeLight", "Light");
  const themeLabel = t("Workforce.themeLabel", "Theme: {{mode}}", { mode: themeName });

  return (
    <aside
      aria-label={t("Workforce.sidebar.boards", "Main navigation")}
      className={cn(
        "flex h-full flex-col border-e transition-all duration-250 ease-in-out",
        "border-border bg-card",
        collapsed ? "w-16" : "w-70",
      )}
    >
      {/* ── Header ────────────────────────────────────────────── */}
      <div className={cn(
        "shrink-0 border-b border-border",
        collapsed ? "flex flex-col items-center py-3 gap-2" : "flex h-14 items-center gap-2 ps-3 pe-3",
      )}>
        {!collapsed && (
          <Link to="/workforce" className="flex flex-1 items-center gap-2 truncate">
            <BrandWordmark className="h-6 w-auto" testId="workforce-sidebar-logo" />
          </Link>
        )}
        {collapsed && (
          <Link to="/workforce" className="flex items-center justify-center" aria-label={productName}>
            <BrandIcon className="h-10 w-10" alt="" testId="workforce-sidebar-icon" />
          </Link>
        )}

        {onClose ? (
          <Button
            variant="ghost"
            size="icon"
            className={cn("h-8 w-8", !collapsed && "ms-auto")}
            onClick={onClose}
            aria-label={t("Workforce.closeSidebar", "Close sidebar")}
          >
            <X className="h-4 w-4" />
          </Button>
        ) : (
          <Button
            variant="ghost"
            size="icon"
            className={cn("h-8 w-8", !collapsed && "ms-auto")}
            onClick={onToggle}
            aria-label={t("Workforce.toggleSidebar", "Toggle sidebar")}
          >
            {collapsed ? (
              <PanelLeftOpen className="h-4 w-4" />
            ) : (
              <PanelLeftClose className="h-4 w-4" />
            )}
          </Button>
        )}
      </div>

      {/* Mode switcher (Manager ↔ Workforce) — authors only: an end user's
          place is Workforce (decision D6). */}
      {canAuthor && (
        <div className="shrink-0 border-b border-border p-1.5">
          <ModeSwitcher collapsed={collapsed} />
        </div>
      )}

      {/* ── New chat: what most visits are for ────────────────── */}
      <div className="shrink-0 ps-3 pe-3 py-3">
        <Button
          asChild
          className={cn(
            "w-full bg-primary text-primary-foreground hover:bg-primary/90",
            collapsed && "ps-0 pe-0",
          )}
          size={collapsed ? "icon" : "md"}
        >
          <Link
            to="/workforce"
            state={NEW_CHAT_STATE}
            onClick={onNewChat}
            aria-label={collapsed ? t("Workforce.switcher.newChat", "New chat") : undefined}
            title={collapsed ? t("Workforce.switcher.newChat", "New chat") : undefined}
            data-testid="workforce-new-chat"
          >
            <MessageSquarePlus className="h-4 w-4" aria-hidden="true" />
            {!collapsed && <span>{t("Workforce.switcher.newChat", "New chat")}</span>}
          </Link>
        </Button>
      </div>

      {/* Without this the only route back home was the unlabelled logo. */}
      <div className="shrink-0 ps-3 pe-3 pb-1">
        <NavLink
          to="/workforce"
          label={t("Workforce.nav.dashboard", "Home")}
          icon={Home}
          active={location.pathname === "/workforce"}
          collapsed={collapsed}
          testId="workforce-home-link"
        />
      </div>

      {/* ── One scroll region: conversations, agents, agent teams ── */}
      <div className="min-h-0 flex-1 overflow-y-auto ps-2 pe-2 pb-2" data-testid="workforce-sidebar-scroll">
        {/* Collapsed, there is no room for titles; Home lists the recent ones. */}
        {!collapsed && (
          <Suspense fallback={null}>
            <SessionList />
          </Suspense>
        )}

        {canAuthor ? (
          <AuthorAgents collapsed={collapsed} boardId={boardId} />
        ) : (
          <CatalogAgentList collapsed={collapsed} boardId={boardId} />
        )}

        {(canAuthor || !!boards?.length) && (
          <nav aria-label={t("Workforce.boardList", "Agent team list")} data-testid="workforce-sidebar-teams">
            {!collapsed && (
              <SidebarSectionHeading
                label={t("Workforce.boardsLabel", "Agent teams")}
                open={teamsOpen}
                onToggle={toggleTeams}
                testId="workforce-teams-toggle"
                action={
                  canAuthor && (
                    <Link
                      to="/workforce/new"
                      aria-label={t("Workforce.newBoard", "New agent team")}
                      title={t("Workforce.newBoard", "New agent team")}
                      data-testid="workforce-new-team"
                      className="flex h-6 w-6 shrink-0 items-center justify-center rounded text-muted-foreground hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                    >
                      <Plus className="h-4 w-4" aria-hidden="true" />
                    </Link>
                  )
                }
              />
            )}

            {collapsed && canAuthor && (
              <Link
                to="/workforce/new"
                aria-label={t("Workforce.newBoard", "New agent team")}
                title={t("Workforce.newBoard", "New agent team")}
                data-testid="workforce-new-team"
                className="flex w-full items-center justify-center rounded-lg py-2 text-muted-foreground hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              >
                <Plus className="h-4 w-4" aria-hidden="true" />
              </Link>
            )}

            {(collapsed || teamsOpen) && (
              <ul className="flex flex-col gap-0.5" aria-label={t("Workforce.boardList", "Agent team list")}>
                {boards?.map((board) => {
                  const isActive = board.id === boardId;
                  const isLive = streamingBoardIds.includes(board.id);
                  const styleKey = (board.style ?? "ROUND_TABLE") as DiscussionStyle;
                  const style = styleDisplay(styleKey, t);

                  return (
                    <li key={board.id}>
                      <button
                        type="button"
                        onClick={() =>
                          navigate(`/workforce/${board.id}?version=${board.version ?? 1}`)
                        }
                        title={
                          collapsed
                            ? isLive
                              ? `${board.name} — ${t("Workforce.board.live", "Live")}`
                              : board.name
                            : undefined
                        }
                        // Collapsed, the name is the only accessible text and the dot
                        // is decorative — fold the live state into it, or screen
                        // readers never learn the team is running.
                        aria-label={
                          collapsed
                            ? isLive
                              ? `${board.name} — ${t("Workforce.board.live", "Live")}`
                              : board.name
                            : undefined
                        }
                        aria-current={isActive ? "page" : undefined}
                        className={cn(
                          "relative flex w-full items-center gap-2 rounded-lg ps-2 pe-2 py-2 text-start text-sm transition-colors",
                          "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                          isActive
                            ? "bg-primary/10 text-primary"
                            : "text-foreground/80 hover:bg-muted",
                          collapsed && "justify-center ps-0 pe-0",
                        )}
                      >
                        <span className="shrink-0 text-base" role="img" aria-hidden>
                          {style.icon}
                        </span>

                        {/* Collapsed: the dot rides on the style icon */}
                        {collapsed && isLive && (
                          <span
                            className="absolute top-1 end-2 h-2 w-2 rounded-full bg-primary animate-pulse"
                            data-testid={`sidebar-live-${board.id}`}
                            aria-hidden
                          />
                        )}

                        {!collapsed && (
                          <>
                            <span className="min-w-0 flex-1 truncate" title={board.name || undefined}>
                              {board.name || t("Workforce.untitled", "Untitled")}
                            </span>
                            {isLive && (
                              <span
                                className="flex shrink-0 items-center gap-1 text-[10px] font-medium text-primary"
                                data-testid={`sidebar-live-${board.id}`}
                              >
                                <span className="inline-block h-1.5 w-1.5 rounded-full bg-primary animate-pulse" />
                                {t("Workforce.board.live", "Live")}
                              </span>
                            )}
                            <span className="flex shrink-0 items-center gap-0.5 text-xs text-muted-foreground">
                              <Users className="h-3 w-3" />
                              {board.memberCount}
                            </span>
                          </>
                        )}
                      </button>
                    </li>
                  );
                })}
              </ul>
            )}
          </nav>
        )}
      </div>

      {/* ── Footer: the person's own things, Insights for authors, the theme ── */}
      <div className="shrink-0 space-y-0.5 border-t border-border ps-3 pe-3 py-2">
        <NavLink
          to="/workforce/documents"
          label={t("documentLibrary.title")}
          icon={LibraryBig}
          active={location.pathname === "/workforce/documents"}
          collapsed={collapsed}
          testId="workforce-documents-link"
        />
        <NavLink
          to="/workforce/memory"
          label={t("Workforce.memory.navLabel")}
          icon={Brain}
          active={location.pathname === "/workforce/memory"}
          collapsed={collapsed}
          testId="workforce-memory-link"
        />
        {/* Analytics reads the stores, so authors only. */}
        {canAuthor && (
          <NavLink
            to="/workforce/analytics"
            label={t("Workforce.insights", "Insights")}
            icon={BarChart3}
            active={location.pathname === "/workforce/analytics"}
            collapsed={collapsed}
            testId="workforce-insights-link"
          />
        )}
        <Button
          variant="ghost"
          size={collapsed ? "icon" : "sm"}
          className={cn("w-full", !collapsed && "justify-start gap-2")}
          onClick={cycleTheme}
          aria-label={themeLabel}
          title={themeLabel}
          data-testid="workforce-theme-toggle"
        >
          {theme === "dark" ? (
            <Moon className="h-4 w-4" />
          ) : (
            <Sun className="h-4 w-4" />
          )}
          {!collapsed && <span>{themeLabel}</span>}
        </Button>
      </div>
    </aside>
  );
}

// ─── Navigation link ─────────────────────────────────────────────

function NavLink({
  to,
  label,
  icon: Icon,
  active,
  collapsed,
  testId,
}: {
  to: string;
  label: string;
  icon: React.ElementType;
  active: boolean;
  collapsed: boolean;
  testId: string;
}) {
  return (
    <Link
      to={to}
      className={cn(
        "flex w-full items-center gap-2 rounded-lg ps-2 pe-2 py-2 text-sm transition-colors",
        "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
        collapsed && "justify-center ps-0 pe-0",
        active ? "bg-muted text-foreground font-medium" : "text-muted-foreground hover:bg-muted hover:text-foreground",
      )}
      title={collapsed ? label : undefined}
      aria-label={collapsed ? label : undefined}
      data-testid={testId}
      {...(active ? { "aria-current": "page" as const } : {})}
    >
      <Icon className="h-4 w-4 shrink-0" aria-hidden="true" />
      {!collapsed && <span>{label}</span>}
    </Link>
  );
}

// ─── Agents ──────────────────────────────────────────────────────

interface SidebarAgent {
  key: string;
  agentId: string;
  name: string;
}

interface AgentsProps {
  collapsed: boolean;
  boardId?: string;
}

/** An author reads the agent store (all of it, not one page). */
function AuthorAgents(props: AgentsProps) {
  const { data } = useAllAgentDescriptors();
  // The name the chat shows (appearance.displayName), for the store list too.
  const displayNames = useAgentDisplayNames();
  const agents = groupAgentsByName(data?.pages.flat() ?? []).map((agent) => {
    const agentId = agent.resource.match(/\/agentstore\/agents\/([^?]+)/)?.[1] ?? agent.id;
    return { key: agent.resource, agentId, name: displayNames.get(agentId) ?? agent.name };
  });
  return <AgentList {...props} agents={agents} />;
}

/** An end user reads the catalog — `/agentstore` would answer 403. */
function CatalogAgentList(props: AgentsProps) {
  const { data } = useCatalogAgents(true);
  const agents = (data ?? []).map((agent) => ({
    key: agent.agentId,
    agentId: agent.agentId,
    name: catalogDisplayName(agent),
  }));
  return <AgentList {...props} agents={agents} />;
}

function AgentList({ collapsed, boardId, agents }: AgentsProps & { agents: SidebarAgent[] }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [open, toggleOpen] = useStoredFlag("workforce-sidebar-open-agents", true);
  const [showAll, setShowAll] = useState(false);

  if (agents.length === 0) return null;

  const shown = showAll ? agents : agents.slice(0, SIDEBAR_AGENT_LIMIT);

  return (
    <div data-testid="workforce-sidebar-agents">
      {!collapsed && (
        <SidebarSectionHeading
          label={t("Workforce.workforce", "Agents")}
          open={open}
          onToggle={toggleOpen}
          testId="workforce-agents-toggle"
        />
      )}
      {(collapsed || open) && (
        <ul className="flex flex-col gap-0.5">
          {shown.map(({ key, agentId, name }) => (
            <li key={key}>
              <button
                type="button"
                onClick={() =>
                  boardId
                    ? navigate(`/workforce/${boardId}/thread/${agentId}`)
                    : navigate(`/workforce/chat?agentId=${agentId}&agentName=${encodeURIComponent(name || agentId)}`)
                }
                data-testid={`sidebar-agent-${agentId}`}
                title={collapsed ? name || agentId : undefined}
                aria-label={collapsed ? name || agentId : undefined}
                className={cn(
                  "flex w-full items-center gap-2 rounded-lg ps-2 pe-2 py-1.5 text-start text-sm transition-colors",
                  "text-foreground/80 hover:bg-muted",
                  "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                  collapsed && "justify-center ps-0 pe-0",
                )}
              >
                <span
                  className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full bg-muted text-[10px] font-medium text-muted-foreground"
                  aria-hidden
                >
                  {getInitials(name || agentId)}
                </span>
                {!collapsed && <span className="min-w-0 flex-1 truncate" title={name || agentId}>{name || agentId}</span>}
              </button>
            </li>
          ))}
        </ul>
      )}
      {!collapsed && open && agents.length > SIDEBAR_AGENT_LIMIT && (
        <Button
          variant="ghost"
          size="sm"
          className="mt-0.5 w-full justify-start text-muted-foreground"
          aria-expanded={showAll}
          data-testid="workforce-agents-show-all"
          onClick={() => setShowAll((v) => !v)}
        >
          <ChevronDown className={cn("h-4 w-4 transition-transform", showAll && "rotate-180")} aria-hidden="true" />
          {showAll ? t("workforce.showLess", "Show fewer") : t("workforce.showAll", "Show all {{total}}", { total: agents.length })}
        </Button>
      )}
    </div>
  );
}
