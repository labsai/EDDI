import { useQuery } from "@tanstack/react-query";
import { getEvidenceSheets } from "../lib/api/evidence";

/** The sheets a team owns; only an editor or administrator with VIEW on the team may read them. */
export function useEvidenceSheets(groupId: string, enabled = true) {
  return useQuery({
    queryKey: ["evidence-sheets", groupId],
    queryFn: () => getEvidenceSheets(groupId),
    enabled: enabled && !!groupId,
    retry: false,
  });
}
