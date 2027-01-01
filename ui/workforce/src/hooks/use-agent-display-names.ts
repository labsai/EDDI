import { useMemo } from "react";
import { catalogDisplayName } from "@eddi/app-kit/lib/api/catalog";
import { useCatalogAgents } from "@/hooks/use-catalog";

/**
 * The name each listed agent shows (`appearance.displayName`, else its name),
 * by agent id, from `GET /catalog/agents` — the same list Home's cards use.
 *
 * The sidebar, the quick switcher and the chat list named agents from the
 * agent store or the deployments, which know only the internal name: a
 * designer's "Name the chat shows" appeared on Home and nowhere else. Callers
 * overlay this map on the name they already have, so an agent the catalog does
 * not list (unlisted, or an author's undeployed one) keeps it.
 */
export function useAgentDisplayNames(): ReadonlyMap<string, string> {
  const { data } = useCatalogAgents();
  return useMemo(
    () => new Map((data ?? []).map((agent) => [agent.agentId, catalogDisplayName(agent)] as const)),
    [data],
  );
}
