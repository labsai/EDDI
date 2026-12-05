import { create } from "zustand";
import { GroupMembersDeleteError, type AgentGroupConfiguration } from "../lib/api/groups";

/** A group-and-members delete waiting for the user to say whether members' conversations may be ended. */
export interface PendingEndMemberConversations {
  groupId: string;
  version: number;
  config: AgentGroupConfiguration;
  /** The refusal being answered; its `withOpenConversations` are the members asked about. */
  error: GroupMembersDeleteError;
  /** What the page does once everything is deleted (toast, navigate). */
  onDeleted: () => void;
}

interface EndMemberConversationsState {
  pending: PendingEndMemberConversations | null;
  setPending: (pending: PendingEndMemberConversations | null) => void;
}

/**
 * The question is held here, not in the page that asked it: on the soft path
 * the group is already deleted when it is asked, the page refetches it, and the
 * group page and Workforce settings swap to an error state on that refetch —
 * a dialog owned by the page would vanish unanswered. The dialog
 * (`EndMemberConversationsPromptHost`) is mounted once per app, beside the
 * navigation guard.
 */
export const useEndMemberConversationsStore = create<EndMemberConversationsState>((set) => ({
  pending: null,
  setPending: (pending) => set({ pending }),
}));

/**
 * Asks whether to end the active conversations of the members a
 * group-and-members delete was refused for (`409 AGENT_HAS_OPEN_CONVERSATIONS`).
 * Returns whether it asked; when it did not (any other failure), the caller
 * reports the error as before. Nothing is ended until the user confirms.
 */
export function offerEndMemberConversations(
  err: unknown,
  ctx: Omit<PendingEndMemberConversations, "error">,
): boolean {
  if (!(err instanceof GroupMembersDeleteError) || err.withOpenConversations.length === 0) return false;
  useEndMemberConversationsStore.getState().setPending({ ...ctx, error: err });
  return true;
}
