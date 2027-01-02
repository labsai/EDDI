import { useQuery } from "@tanstack/react-query";
import { getEvidenceSheets } from "../lib/api/evidence";

/** The sheets a team owns; only an editor or administrator with VIEW on the team may read them. */
export function useEvidenceSheets(groupId: string, enabled = true) {
  return useQuery({
    // Under the group's discussions: whatever refreshes those after a run, an
    // approval or a server event refreshes the sheets a discussion wrote, too.
    queryKey: ["groupConversations", groupId, "evidence-sheets"],
    queryFn: () => getEvidenceSheets(groupId),
    enabled: enabled && !!groupId,
    retry: false,
  });
}
