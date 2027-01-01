import { useCallback, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";

export const AGENT_TABS = ["overview", "behavior", "memory", "safety", "publishing", "quality", "advanced"] as const;
export type AgentTab = (typeof AGENT_TABS)[number];

/** Existing deep links that name a section, and the tab that holds it. */
const HASH_TABS: Record<string, AgentTab> = { "#health": "quality", "#outcomes": "quality", "#oversight": "safety" };

export const AGENT_PANEL_ID = "agent-tabpanel";

/**
 * The open tab, read from the URL on every render (hash first, then `?tab=`), so
 * a link un-hides its panel in the same commit the section's scroll effect runs,
 * and switching agents starts from that agent's URL.
 */
export function useAgentTab() {
  const { hash, search } = useLocation();
  const navigate = useNavigate();
  const requested = new URLSearchParams(search).get("tab");
  const tab: AgentTab = HASH_TABS[hash] ?? (AGENT_TABS.find((id) => id === requested) || "overview");

  // Replaces rather than pushes: Back leaves the page instead of walking the tabs.
  const setTab = useCallback(
    (next: AgentTab) => {
      const params = new URLSearchParams(search);
      if (next === "overview") params.delete("tab");
      else params.set("tab", next);
      const query = params.toString();
      // The hash is dropped: kept, it would override the tab just chosen.
      navigate({ search: query ? `?${query}` : "", hash: "" }, { replace: true });
    },
    [navigate, search],
  );
  return { tab, setTab };
}

/** The tabs of this agent that have been shown at least once. */
export function useVisitedTabs(agentId: string | undefined, tab: AgentTab): ReadonlySet<AgentTab> {
  const [visited, setVisited] = useState<{ agentId: string | undefined; tabs: ReadonlySet<AgentTab> }>({
    agentId,
    tabs: new Set([tab]),
  });
  const current = visited.agentId === agentId ? visited.tabs : new Set<AgentTab>();
  if (visited.agentId !== agentId || !current.has(tab)) {
    const tabs = new Set(current).add(tab);
    setVisited({ agentId, tabs });
    return tabs;
  }
  return current;
}
