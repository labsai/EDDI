import { useLocation, useNavigate } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { Home, LibraryBig, Users, BarChart3 } from "lucide-react";
import { cn } from "@eddi/app-kit/lib/utils";
import { WORKFORCE_SUBPAGES } from "@/components/workforce/workforce-subpages";
import { useWorkforceAccess } from "@eddi/app-kit/hooks/use-workforce-access";

// ─── Component ───────────────────────────────────────────────────

export function WorkforceBottomTabs() {
  const location = useLocation();
  const navigate = useNavigate();
  const { t } = useTranslation();
  const { canAuthor } = useWorkforceAccess();

  const isHome = location.pathname === "/workforce";

  /**
   * The board id in /workforce/:boardId, or null when the second segment is one
   * of the app's own sub-pages rather than a board.
   */
  const boardId = (() => {
    const segment = location.pathname.split("/")[2];
    if (!segment) return null;
    return WORKFORCE_SUBPAGES.has(segment) ? null : segment;
  })();

  /** `?version=N` from the current URL, or "" — see the Team tab below. */
  const versionQuery = (() => {
    const version = new URLSearchParams(location.search).get("version");
    return version ? `?version=${encodeURIComponent(version)}` : "";
  })();

  /** True when the board root itself is the current page (its own destination). */
  const isBoardRoot = boardId !== null && location.pathname === `/workforce/${boardId}`;

  const tabs = [
    {
      key: "home" as const,
      label: t("Workforce.tabHome", "Home"),
      icon: Home,
      active: isHome,
      to: "/workforce",
      inert: false,
    },
    {
      // Only while a team is open: it leads back to the team's page, which lists
      // the members whose threads can be opened. There is no member id in scope
      // here, so it cannot target a thread itself.
      key: "team" as const,
      label: t("Workforce.tabThreads", "Team"),
      icon: Users,
      active: boardId !== null,
      // Carry ?version= through. Every other board link in the app builds
      // `/workforce/:id?version=N`, and the group endpoints require the version —
      // dropping it silently pins the board to version 1.
      to: boardId
        ? `/workforce/${boardId}${versionQuery}`
        : "/workforce",
      // On the team's page itself a tap would navigate to the location already
      // shown and push a duplicate history entry.
      inert: isBoardRoot,
    },
    {
      key: "documents" as const,
      label: t("documentLibrary.title"),
      icon: LibraryBig,
      active: location.pathname === "/workforce/documents",
      to: "/workforce/documents",
      inert: false,
    },
    {
      key: "insights" as const,
      label: t("Workforce.tabInsights", "Insights"),
      icon: BarChart3,
      active: location.pathname === "/workforce/analytics",
      to: "/workforce/analytics",
      inert: false,
    },
  ];
  // Insights reads the authoring stores — an author-only screen.
  const visibleTabs = tabs.filter(
    (tab) => (tab.key !== "insights" || canAuthor) && (tab.key !== "team" || boardId !== null),
  );

  return (
    <nav
      aria-label={t("Workforce.bottomNav", "Bottom navigation")}
      className={cn(
        "fixed inset-x-0 bottom-0 z-40 flex h-[calc(4rem+env(safe-area-inset-bottom))] border-t",
        "border-border bg-card/90 backdrop-blur-md",
        "pb-[env(safe-area-inset-bottom)]",
      )}
    >
      {visibleTabs.map((tab) => {
        const Icon = tab.icon;
        return (
          <button
            key={tab.key}
            type="button"
            {...(tab.active ? { "aria-current": "page" as const } : {})}
            onClick={() => {
              if (!tab.inert) navigate(tab.to);
            }}
            className={cn(
              "flex flex-1 flex-col items-center justify-center gap-1 text-xs transition-colors",
              "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-inset",
              tab.active
                ? "font-medium text-primary"
                : "text-muted-foreground",
            )}
          >
            <Icon className="h-5 w-5" />
            <span>{tab.label}</span>
            {tab.active && (
              <span className="h-1 w-1 rounded-full bg-primary" />
            )}
          </button>
        );
      })}
    </nav>
  );
}
