import { useDeployedAgents } from "@eddi/app-kit/hooks/use-chat";
import { formatRelativeTime } from "@eddi/app-kit/lib/utils";
import { useAgentDisplayNames } from "@/hooks/use-agent-display-names";
import { useMyTeamSessions, useWorkforceSessions } from "@/hooks/use-workforce-sessions";
import type { ApprovalItem } from "@/lib/workforce-approvals";

/**
 * Which approval a row of the topbar's panel is — the chat's name, or the team's
 * name and its question, and when it paused; rows of one kind read identically without it.
 *
 * Its own module, loaded when the panel opens: the session and agent hooks pull
 * the chat store into whatever imports them, and the topbar is first load.
 */
export function ApprovalSubject({ item }: { item: ApprovalItem }) {
  // The same list the sidebar shows, so no request of its own.
  const { sessions } = useWorkforceSessions();
  const agentNames = useAgentDisplayNames();
  const { data: deployed } = useDeployedAgents();
  // The team's name, from the request the session list already makes.
  const { data: teamSessions } = useMyTeamSessions();
  const team = item.groupId ? teamSessions?.names[item.groupId] : undefined;
  // The conversation's title or its agent's or team's name, as far as known here.
  const session = sessions.find((s) => s.id === item.conversationId);
  const subject =
    session?.title ||
    session?.ownerName ||
    (item.agentId ? (agentNames.get(item.agentId) ?? deployed?.find((a) => a.id === item.agentId)?.name) : undefined);
  const parts = [team, subject === team ? undefined : subject, formatRelativeTime(item.pausedAt)];
  return <>{parts.filter((part) => part && part !== "—").join(" · ")}</>;
}
