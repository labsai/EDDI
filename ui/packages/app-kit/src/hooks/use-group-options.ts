import { useQuery } from "@tanstack/react-query";
import { getGroupDescriptors, groupGroupsByName, type GroupDescriptor } from "../lib/api/groups";

/** A team as a picker offers it. */
export interface GroupOption {
  id: string;
  /** The team's name, or its id when it has none. */
  name: string;
}

export interface GroupOptionList {
  teams: GroupOption[];
  /** The page cap was reached with teams still coming: an id may have to be typed. */
  incomplete: boolean;
}

const PAGE_SIZE = 100;
/** A stop for a server that never ends its pages; 2,000 descriptors is far past any picker. */
const MAX_PAGES = 20;

/**
 * Every team the caller may list, by name. Reads the descriptors only: the
 * enriched list hooks fetch each team's whole configuration, which a picker that
 * shows a name does not need. Pages end as in `allGroupsNextPage`: at an empty
 * page or at one that repeats what was already read.
 */
export async function getGroupOptions(): Promise<GroupOptionList> {
  const all: GroupDescriptor[] = [];
  const seen = new Set<string>();
  let incomplete = false;
  // One page past the cap, to tell a list that ends there from a longer one.
  for (let page = 0; page <= MAX_PAGES; page++) {
    const fresh = (await getGroupDescriptors(PAGE_SIZE, page)).filter((d) => !seen.has(d.resource));
    if (fresh.length === 0) break;
    if (page === MAX_PAGES) {
      incomplete = true;
      break;
    }
    for (const d of fresh) seen.add(d.resource);
    all.push(...fresh);
  }
  const teams = groupGroupsByName(all)
    .map((g) => ({ id: g.id, name: g.name?.trim() || g.id }))
    .sort((a, b) => a.name.localeCompare(b.name));
  return { teams, incomplete };
}

/** The key sits below `["groups"]`, so saving or deleting a team refreshes the list. */
export function useGroupOptions() {
  return useQuery({ queryKey: ["groups", "options"], queryFn: getGroupOptions });
}
