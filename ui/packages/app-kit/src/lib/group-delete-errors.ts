import type { TFunction } from "i18next";
import { getErrorMessage } from "./api-client";
import { GroupDeleteAfterMembersError, GroupMembersDeleteError } from "./api/groups";

/**
 * Says that the member agents `agentIds` were deleted with conversations left
 * open, and how to end them. Each is named with its id, which the API calls take.
 */
export function describeConversationsLeftOpen(
  memberNames: Readonly<Record<string, string>>,
  agentIds: readonly string[],
  t: TFunction,
): string {
  const names = agentIds.map((id) => (memberNames[id] ? `${memberNames[id]} (${id})` : id)).join(", ");
  return t("groups.deleteMembersConversationsLeftOpen", "These member agents were deleted, but some of their conversations could not be ended: {{names}}. End them with the API: for each agent id, list them with GET /conversationstore/conversations/active/{id} and send that list to POST /conversationstore/conversations/end. Leave out entries in state AWAITING_HUMAN to keep them waiting for approval.", { names });
}

/** The name the group gives an agent, or its id (the moderator has no name in the group). */
export function memberLabel(err: GroupMembersDeleteError, agentId: string): string {
  return err.memberNames[agentId] || agentId;
}

/**
 * The reader-facing reason a "delete group + members" failed.
 *
 * A {@link GroupMembersDeleteError} says which members could not be deleted and
 * — the part that matters for what to do next — whether the group itself is
 * gone (soft path: deleted, recoverable) or kept (permanent path: the group is
 * only purged once every member is gone, so a retry finishes the job). Members
 * kept because they have active conversations (the user did not agree to end
 * them) are named as such, not as failures. Anything else is the backend's own message.
 */
export function describeGroupDeleteError(err: unknown, t: TFunction): string {
  if (err instanceof GroupDeleteAfterMembersError) {
    return `${getErrorMessage(err.cause)} ${describeConversationsLeftOpen(err.memberNames, err.conversationsLeftOpen, t)}`;
  }
  if (err instanceof GroupMembersDeleteError) {
    const open = new Set(err.withOpenConversations.map((m) => m.agentId));
    const others = err.failedAgentIds.filter((id) => !open.has(id));
    const parts: string[] = [];
    if (others.length > 0) {
      const ids = others.join(", ");
      parts.push(
        err.groupDeleted
          ? t(
              "groups.deleteMembersFailedAfterGroup",
              "The group was deleted, but these member agents could not be: {{ids}}. Delete them from the Agents page.",
              { ids },
            )
          : t(
              "groups.deleteMembersFailedGroupKept",
              "The group was kept: these member agents could not be deleted: {{ids}}. Try again to finish.",
              { ids },
            ),
      );
    } else {
      parts.push(
        err.groupDeleted
          ? t("groups.deleteGroupDeletedState", "The group was deleted.")
          : t("groups.deleteGroupKeptState", "The group was kept."),
      );
    }
    if (open.size > 0) {
      const names = err.withOpenConversations.map((m) => memberLabel(err, m.agentId)).join(", ");
      parts.push(
        t(
          "groups.deleteMembersKeptOpenConversations",
          "These member agents were kept because they have active conversations: {{names}}.",
          { names },
        ),
      );
    }
    return parts.join(" ");
  }
  return getErrorMessage(err);
}
