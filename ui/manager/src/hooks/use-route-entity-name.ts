import { useCallback, useSyncExternalStore } from "react";
import { useLocation, useSearchParams } from "react-router-dom";
import { notifyManager, useQueryClient, type QueryCache } from "@tanstack/react-query";
import { useAgentVersions } from "@eddi/app-kit/hooks/use-agents";
import { useMayOpenScreen } from "@eddi/app-kit/hooks/use-auth";
import { entityFromPath, type RouteEntity } from "@/lib/route-registry";

/** The key prefix under which the entity's page caches its documents. */
function cachePrefix(entity: RouteEntity): readonly unknown[] | null {
  switch (entity.kind) {
    case "team":
      return ["groups", entity.id];
    case "channel":
      return ["channels", entity.id];
    case "connection":
      return ["connections", entity.id];
    case "workflow":
      return ["workflows", entity.id];
    case "resource":
      return ["resources", entity.type, entity.id];
    default:
      return null;
  }
}

function versionOf(descriptor: { resource?: string }): number {
  return Number(/[?&]version=(\d+)/.exec(descriptor.resource ?? "")?.[1] ?? 0);
}

/**
 * The name in what the page has already fetched: a configuration cached per
 * version, or a version list. The version on the URL wins, else the newest.
 */
function cachedName(cache: QueryCache, prefix: readonly unknown[], wanted: number): string | undefined {
  let best: { name: string; version: number } | undefined;
  const offer = (name: unknown, version: number) => {
    if (typeof name !== "string" || !name) return;
    const rank = version === wanted ? Number.MAX_SAFE_INTEGER : version;
    if (!best || rank > best.version) best = { name, version: rank };
  };
  for (const query of cache.findAll({ queryKey: prefix })) {
    if (query.queryKey.length !== prefix.length + 1) continue;
    const key = query.queryKey[prefix.length];
    const data = query.state.data;
    if (typeof key === "number") {
      offer((data as { name?: unknown } | undefined)?.name, key);
    } else if (key === "versions" && Array.isArray(data)) {
      for (const d of data as { name?: string; resource?: string }[]) offer(d.name, versionOf(d));
    }
  }
  return best?.name;
}

/**
 * The display name of the entity the current detail route points at, or
 * undefined when the route has none or the name has not loaded yet.
 *
 * Apart from agents it only reads the query cache: the page fetches the
 * document anyway, so naming it costs no request and needs no permission check.
 */
export function useRouteEntityName(): string | undefined {
  const { pathname } = useLocation();
  const [searchParams] = useSearchParams();
  const entity = entityFromPath(pathname);
  // The agent descriptors are an author endpoint; behind a denied agent page
  // (the layout runs this outside the route gate) the lookup is only a 403.
  // Reads the same query the agent detail page uses.
  const mayReadAgents = useMayOpenScreen()("/manage/agents");
  const { data: versions } = useAgentVersions(entity?.kind === "agent" && mayReadAgents ? entity.id : "");

  const cache = useQueryClient().getQueryCache();
  // Batched: a query created while another component renders notifies at once.
  const subscribe = useCallback(
    (notify: () => void) => cache.subscribe(notifyManager.batchCalls(notify)),
    [cache],
  );
  const prefix = entity ? cachePrefix(entity) : null;
  const wanted = Number(searchParams.get("version") ?? 0);
  const cached = useSyncExternalStore(subscribe, () => (prefix ? cachedName(cache, prefix, wanted) : undefined));

  if (entity?.kind === "agent") return versions?.[0]?.name || undefined;
  return cached;
}
