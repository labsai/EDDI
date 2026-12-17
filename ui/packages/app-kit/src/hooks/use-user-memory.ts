import { useQuery, useMutation, useQueryClient } from "@tanstack/react-query";
import {
  getAllMemories,
  deleteMemory,
  deleteAllForUser,
  getOwnMemories,
  deleteAllOwnMemories,
  type UserMemoryEntry,
} from "../lib/api/user-memory";

/** The cache key prefix of every user's memory list. */
export const USER_MEMORIES_KEY = "user-memories";

/**
 * `own` reads the signed-in user's memories through the principal-addressed
 * route instead of `userId` in the path, for a principal that cannot be a path
 * segment (a backslash). `userId` still keys the cache.
 */
export function useUserMemories(userId: string, own = false) {
  return useQuery<UserMemoryEntry[], Error>({
    queryKey: [USER_MEMORIES_KEY, userId, own],
    queryFn: () => (own ? getOwnMemories() : getAllMemories(userId)),
    enabled: !!userId.trim(),
  });
}

export function useDeleteMemory() {
  const queryClient = useQueryClient();
  return useMutation<void, Error, string>({
    mutationFn: (entryId) => deleteMemory(entryId),
    // Returned, so a caller's onSuccess runs once the list no longer holds the
    // entry (Workforce moves focus to the row that took its place).
    onSuccess: () => queryClient.invalidateQueries({ queryKey: [USER_MEMORIES_KEY] }),
  });
}

/** `own`: forget the signed-in user's memories through the principal-addressed route (see `useUserMemories`). */
export function useDeleteAllMemories(own = false) {
  const queryClient = useQueryClient();
  return useMutation<void, Error, string>({
    mutationFn: (userId) => (own ? deleteAllOwnMemories() : deleteAllForUser(userId)),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: [USER_MEMORIES_KEY] });
    },
  });
}
