import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { getWatchItems, getWatchStatus, pollWatchNow, previewWatch, redeliverWatchItem } from "@/lib/api/watch";

const WATCH_KEY = ["watch"] as const;

export function useWatchStatus(id: string) {
  return useQuery({
    queryKey: [...WATCH_KEY, id, "status"],
    queryFn: () => getWatchStatus(id),
    enabled: !!id,
    refetchInterval: 30_000,
  });
}

export function useWatchItems(id: string, sourceId: string, state: string) {
  return useInfiniteQuery({
    queryKey: [...WATCH_KEY, id, "items", sourceId, state],
    queryFn: ({ pageParam }) => getWatchItems(id, { sourceId, state, after: pageParam || undefined }),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor || undefined,
    enabled: !!id,
    // Follows the scheduled polls like the status does. Someone reading older pages keeps them as they are:
    // a refetch reads every loaded page again.
    refetchInterval: (query) => ((query.state.data?.pages.length ?? 0) > 1 ? false : 30_000),
  });
}

export function useWatchPreview() {
  return useMutation({ mutationFn: previewWatch });
}

export function usePollWatch(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: () => pollWatchNow(id),
    onSettled: () => client.invalidateQueries({ queryKey: [...WATCH_KEY, id] }),
  });
}

export function useRedeliverWatchItem(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: ({ sourceId, itemKey }: { sourceId: string; itemKey: string }) => redeliverWatchItem(id, sourceId, itemKey),
    onSettled: () => client.invalidateQueries({ queryKey: [...WATCH_KEY, id] }),
  });
}
