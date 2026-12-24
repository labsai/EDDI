import { useInfiniteQuery } from "@tanstack/react-query";
import { getConfigChanges, type ConfigCollection } from "@/lib/api/config-changes";

/** Rows per page of a change history. */
export const CONFIG_CHANGES_PAGE_SIZE = 20;

/**
 * A resource's change history, newest first, page by page. `latestVersion` is
 * part of the key so a save, which creates a version, reads the list again.
 */
export function useConfigChanges(collection: ConfigCollection, id: string, latestVersion: number, enabled: boolean) {
  return useInfiniteQuery({
    queryKey: ["config-changes", collection.store, collection.plural, id, latestVersion],
    queryFn: ({ pageParam }) => getConfigChanges(collection, id, pageParam, CONFIG_CHANGES_PAGE_SIZE),
    enabled: enabled && !!id,
    // A rename, a share or a colleague adds rows without a new version here: opening the panel reads again.
    staleTime: 0,
    initialPageParam: 0,
    getNextPageParam: (lastPage, allPages) =>
      lastPage.length === CONFIG_CHANGES_PAGE_SIZE ? allPages.length : undefined,
    // The rows of the version before stay on screen while the new list loads.
    placeholderData: (previous, previousQuery) => (previousQuery?.queryKey[3] === id ? previous : undefined),
  });
}
