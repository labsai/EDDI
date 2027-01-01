import { useLocation } from "react-router-dom";
import { useMayOpenScreen } from "@eddi/app-kit/hooks/use-auth";
import { navMatch, normalizePath, type NavItem, type PageEntry } from "@/lib/route-registry";

export interface SectionTabsData {
  item: NavItem;
  current: PageEntry;
  tabs: PageEntry[];
}

/**
 * The sibling pages to offer above the current one, or null. Only on a tab's own
 * list route (not on detail pages or wizards), and only when the role may open
 * at least two of them: a single tab would be a label that goes nowhere.
 */
export function useSectionTabs(): SectionTabsData | null {
  const { pathname } = useLocation();
  const mayOpen = useMayOpenScreen();
  const match = navMatch(pathname);
  if (!match?.item.tabs || match.page.path !== normalizePath(pathname)) return null;
  const tabs = match.item.tabs.filter((page) => mayOpen(page.path));
  return tabs.length > 1 ? { item: match.item, current: match.page, tabs } : null;
}
