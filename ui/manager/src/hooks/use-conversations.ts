import {
  useQuery,
  useMutation,
  useQueryClient,
  keepPreviousData,
} from "@tanstack/react-query";
import {
  getConversationDescriptors,
  getSimpleConversationLog,
  deleteConversation,
  getActiveConversations,
  endActiveConversations,
  purgeEndedConversations,
  type ConversationListingOptions,
  type ConversationState,
  type ConversationStatus,
  type ViewState,
} from "@eddi/app-kit/lib/api/conversations";

import { CONVERSATION_MUTATION_INVALIDATIONS, invalidateAll } from "@eddi/app-kit/lib/query-keys";

const CONVERSATIONS_KEY = ["conversations"] as const;

const IN_PROGRESS_POLL_MS = 3000;

export function useConversationDescriptors(
  limit = 20,
  index = 0,
  filter = "",
  agentId = "",
  conversationState?: ConversationState,
  agentVersion?: number,
  viewState?: ViewState,
  options: ConversationListingOptions = {}
) {
  const mine = options.mine === true;
  const excludeGroupMembers = options.excludeGroupMembers === true;
  return useQuery({
    queryKey: [
      ...CONVERSATIONS_KEY,
      "descriptors",
      { limit, index, filter, agentId, conversationState, agentVersion, viewState, mine, excludeGroupMembers },
    ],
    queryFn: () =>
      getConversationDescriptors(
        limit,
        index,
        filter,
        agentId,
        agentVersion,
        conversationState,
        viewState,
        { mine, excludeGroupMembers }
      ),
    // Keep the previous page visible while the next one loads so paging
    // doesn't flash the skeleton on every click.
    placeholderData: keepPreviousData,
  });
}

export function useSimpleConversation(
  id: string,
  returnDetailed = true,
  returnCurrentStepOnly = false,
  /** Re-fetch every few seconds while the conversation is IN_PROGRESS, so a
   *  page left open follows a running turn instead of showing a stale snapshot. */
  pollWhileInProgress = false
) {
  return useQuery({
    queryKey: [...CONVERSATIONS_KEY, "simple", id, { returnDetailed, returnCurrentStepOnly }],
    queryFn: () => getSimpleConversationLog(id, returnDetailed, returnCurrentStepOnly),
    enabled: !!id,
    refetchInterval: pollWhileInProgress
      ? (query) =>
          query.state.data?.conversationState === "IN_PROGRESS"
            ? IN_PROGRESS_POLL_MS
            : false
      : false,
  });
}

export function useDeleteConversation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({
      id,
      permanent = false,
    }: {
      id: string;
      permanent?: boolean;
    }) => deleteConversation(id, permanent),
    onSuccess: () => {
      // The dashboard's recent-conversations card shows the same conversations.
      invalidateAll(queryClient, CONVERSATION_MUTATION_INVALIDATIONS);
    },
  });
}

// ─── Active-conversation monitoring + bulk lifecycle ────────────────

const ACTIVE_KEY = [...CONVERSATIONS_KEY, "active"] as const;

/**
 * Live list of active conversations for one agent+version.
 * Polls while enabled so the monitoring view stays current. The backend
 * requires both agentId and a numeric agentVersion, so the query is disabled
 * until both are provided.
 */
export function useActiveConversations(
  agentId: string,
  agentVersion?: number,
  options: { pollMs?: number } = {}
) {
  const { pollMs = 10_000 } = options;
  return useQuery({
    queryKey: [...ACTIVE_KEY, agentId, agentVersion],
    queryFn: () => getActiveConversations(agentId, agentVersion as number),
    enabled: !!agentId && agentVersion != null,
    refetchInterval: pollMs,
    placeholderData: keepPreviousData,
  });
}

/** Bulk-end selected active conversations, then refresh the active list. */
export function useEndActiveConversations() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (statuses: ConversationStatus[]) =>
      endActiveConversations(statuses),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: CONVERSATIONS_KEY });
    },
  });
}

/** Admin bulk-purge of ENDED conversations older than N days. */
export function usePurgeEndedConversations() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (deleteOlderThanDays: number) =>
      purgeEndedConversations(deleteOlderThanDays),
    onSuccess: () => {
      queryClient.invalidateQueries({ queryKey: CONVERSATIONS_KEY });
    },
  });
}
