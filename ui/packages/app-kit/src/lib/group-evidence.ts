import { EVIDENCE_MAX_GROUPS, type EvidenceConfig } from "@eddi/core/groups";

/** What `EvidenceConfigValidator` accepts as a group id. */
const GROUP_ID = /^[A-Za-z0-9-]{1,64}$/;

export type EvidenceProblem = "badId" | "twice" | "tooMany";

export function evidenceProblem(config: EvidenceConfig | null | undefined): EvidenceProblem | null {
  for (const ids of [config?.sharedWith ?? [], config?.readFrom ?? []]) {
    if (ids.length > EVIDENCE_MAX_GROUPS) return "tooMany";
    if (ids.some((id) => !GROUP_ID.test(id))) return "badId";
    if (new Set(ids).size !== ids.length) return "twice";
  }
  return null;
}
