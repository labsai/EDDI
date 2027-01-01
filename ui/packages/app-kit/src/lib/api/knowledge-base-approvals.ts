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

/** A model, server, agent or built-in tools an agent version uses. */
export interface ApprovalDestination {
  kind: "MODEL" | "API" | "MCP" | "AGENT" | "BUILT_IN_TOOLS";
  /** For built-in tools which ones; absent for all of them. */
  name?: string | null;
  /** The host only. */
  address?: string | null;
  /** For a model, what else decides where the text is processed, a region for example. */
  settings?: string[];
  /** For a model, the parameters that name an address or a model and that its provider does not use. */
  ignored?: string[];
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
  /** Below `of`, so whatever makes the list stale makes this stale too. */
  forVersion: (ragId: string, agentId: string, version: number) =>
    ["knowledge-base-approvals", ragId, agentId, version] as const,
};

/**
 * The agents that use a personal knowledge base, and which its owner approved.
 * With `asked`, that agent version is among them even when it is neither the
 * newest nor deployed, or there are more agents than are listed. It is missing
 * only when it does not use the knowledge base or the caller may not open it.
 */
export function getKnowledgeBaseApprovals(
  ragId: string,
  asked?: { agentId: string; version: number },
): Promise<ApprovalOverview> {
  const query = asked ? `?agentId=${encodeURIComponent(asked.agentId)}&agentVersion=${asked.version}` : "";
  return api.get<ApprovalOverview>(`${approvals(ragId)}${query}`);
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
