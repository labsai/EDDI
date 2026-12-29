import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { cn } from "@eddi/app-kit/lib/utils";
import { pageLabel, tabLabel } from "@/lib/route-registry";
import type { SectionTabsData } from "./use-section-tabs";

/** Links, not an ARIA tablist: each tab is its own route. Scrolls sideways when narrow. */
export function SectionTabs({ item, current, tabs }: SectionTabsData) {
  const { t } = useTranslation();
  return (
    <nav
      aria-label={pageLabel(t, item)}
      data-testid="section-tabs"
      className="mb-4 flex shrink-0 gap-1 overflow-x-auto border-b border-border"
    >
      {tabs.map((page) => {
        const active = page.path === current.path;
        return (
          <Link
            key={page.path}
            to={page.path}
            aria-current={active ? "page" : undefined}
            data-testid={`section-tab-${page.path.replace("/manage/", "")}`}
            className={cn(
              "shrink-0 whitespace-nowrap border-b-2 px-3 py-2 text-sm font-medium transition-colors",
              "focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring",
              active
                ? "border-primary text-foreground"
                : "border-transparent text-muted-foreground hover:text-foreground",
            )}
          >
            {tabLabel(t, page)}
          </Link>
        );
      })}
    </nav>
  );
}
