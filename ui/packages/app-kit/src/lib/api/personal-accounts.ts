import { api } from "../api-client";
import type { PersonalAccountApproval, PersonalAccountUse } from "./agents";
import { seg } from "./path-segment";

/** What approving this agent version to act with people's own accounts would vouch for. Read-only. */
export function getPersonalAccountUse(agentId: string, version: number): Promise<PersonalAccountUse> {
  return api.get<PersonalAccountUse>(`/agentstore/agents/${seg(agentId)}/personal-accounts?version=${version}`);
}

/**
 * Approve this agent version to act with people's own accounts. Saves a new,
 * approved version (named in the answer) and deploys nothing. Needs an author
 * role; never called without the person's explicit confirmation.
 */
export function approvePersonalAccountUse(agentId: string, version: number): Promise<PersonalAccountApproval> {
  return api.post<PersonalAccountApproval>(
    `/agentstore/agents/${seg(agentId)}/personal-accounts/approval?version=${version}`
  );
}
