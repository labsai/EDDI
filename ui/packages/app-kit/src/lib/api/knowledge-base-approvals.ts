import { api } from "../api-client";
import { seg } from "./path-segment";

/** What an agent version does, in parts; the backend names the ones that changed. */
export type ApprovalChange =
  | "PROMPT"
  | "MODEL"
  | "MODEL_ADDRESS"
  | "MODEL_SETTINGS"
  | "TOOLS"
  | "WORKFLOW_STEPS"
  | "STEP_CONTENT"
  | "KNOWLEDGE_BASES"
  | "AGENT_SETTINGS"
  | "SNIPPETS_AND_VARIABLES";

/** A model, server or agent an agent version names. */
export interface ApprovalDestination {
  kind: "MODEL" | "API" | "MCP" | "AGENT";
  name?: string | null;
  /** The host only. */
  address?: string | null;
}

/** One version of one agent that uses a personal knowledge base. */
export interface AgentApproval {
  agentId: string;
  /** Absent when it has none, or when the caller may no longer open the agent. */
  name?: string | null;
  version: number;
  current: boolean;
  deployed: boolean;
  state: "APPROVED" | "WAITING" | "CHANGED" | "UNUSED";
  /** The version approved last. */
  approvedVersion?: number | null;
  approvedAt?: string | null;
  changes: ApprovalChange[];
  /** The snippets and variables that hold something else since then, by name. */
  changedValues?: string[];
  destinations: ApprovalDestination[];
  /** Why this version cannot be approved as it is, and what to do. */
  problem?: string | null;
  /** Stands for what is described here; sent back with an approval. */
  seen?: string | null;
}

export interface ApprovalOverview {
  agents: AgentApproval[];
  /** Agents that use it and that the caller may not open. */
  notShown: number;
  more: boolean;
  /** False for an administrator, who may only take an approval back. */
  mayApprove: boolean;
}

const approvals = (ragId: string) => `/ragstore/rags/${seg(ragId)}/approvals`;

export const knowledgeBaseApprovalKeys = {
  all: ["knowledge-base-approvals"] as const,
  of: (ragId: string) => ["knowledge-base-approvals", ragId] as const,
};

/** The agents that use a personal knowledge base, and which its owner approved. */
export function getKnowledgeBaseApprovals(ragId: string): Promise<ApprovalOverview> {
  return api.get<ApprovalOverview>(approvals(ragId));
}

/**
 * Let an agent version answer from it. Only for the owner; never called without
 * their explicit click. With `seen`, what they looked at, it is refused (409) when
 * the agent does something else by then.
 */
export function approveAgentForKnowledgeBase(
  ragId: string,
  agentId: string,
  version: number,
  seen?: string | null,
): Promise<AgentApproval> {
  const looked = seen ? `&seen=${encodeURIComponent(seen)}` : "";
  return api.put<AgentApproval>(`${approvals(ragId)}/${seg(agentId)}?agentVersion=${version}${looked}`);
}

/** Take the approval back; without a version, every approval of the agent. */
export function revokeAgentForKnowledgeBase(ragId: string, agentId: string, version?: number): Promise<void> {
  return api.delete<void>(`${approvals(ragId)}/${seg(agentId)}${version === undefined ? "" : `?agentVersion=${version}`}`);
}
