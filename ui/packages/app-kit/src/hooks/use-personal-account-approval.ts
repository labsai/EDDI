import { create } from "zustand";

/**
 * "This agent acts with people's own accounts and is not approved yet" — asked
 * where a deployment is started, in ONE dialog mounted once
 * (`PersonalAccountApprovalHost`), like the vault-key question beside it.
 */
export interface PersonalAccountRequest {
  agentId: string;
  agentName?: string;
  version: number;
  environment: string;
  /** The backend's sentence: what it is, why, and the next step. */
  message: string;
}

/**
 * What the person decided.
 * - `approved`: an administrator approved; `approvedVersion` is the version to deploy.
 * - `deploy`: deploy this version as it is. It works for the person who built it only.
 * - `cancel`: deploy nothing.
 */
export type PersonalAccountDecision =
  | { kind: "approved"; approvedVersion: number }
  | { kind: "deploy" }
  | { kind: "cancel" };

interface PendingPersonalAccountRequest extends PersonalAccountRequest {
  resolve: (decision: PersonalAccountDecision) => void;
}

interface PersonalAccountDialogState {
  pending: PendingPersonalAccountRequest | null;
  /** How many dialog hosts are mounted. With none, asking would wait forever. */
  hosts: number;
  registerHost(): () => void;
  answer(decision: PersonalAccountDecision): void;
}

export const usePersonalAccountDialogStore = create<PersonalAccountDialogState>((set, get) => ({
  pending: null,
  hosts: 0,
  registerHost: () => {
    set((s) => ({ hosts: s.hosts + 1 }));
    return () => {
      const hosts = Math.max(0, get().hosts - 1);
      // Nobody is left to answer: the deploy ends cancelled instead of hanging.
      const orphaned = hosts === 0 ? get().pending : null;
      set({ hosts, ...(orphaned ? { pending: null } : {}) });
      orphaned?.resolve({ kind: "cancel" });
    };
  },
  answer: (decision) => {
    const pending = get().pending;
    if (!pending) return;
    set({ pending: null });
    pending.resolve(decision);
  },
}));

/**
 * Versions the person already chose to deploy unapproved in this browser
 * session. An agent version never changes, so the same question about the same
 * version has the same answer: it is asked once, not at every deploy.
 */
const ANSWERED_KEY = "eddi.personalAccounts.deployUnapproved";

function answeredVersions(): string[] {
  try {
    const stored = JSON.parse(window.sessionStorage.getItem(ANSWERED_KEY) ?? "[]") as unknown;
    return Array.isArray(stored) ? stored.filter((entry): entry is string => typeof entry === "string") : [];
  } catch {
    return [];
  }
}

/** Whether the person already said "deploy it unapproved" for exactly this version. */
export function wasDeployedUnapproved(agentId: string, version: number): boolean {
  return answeredVersions().includes(`${agentId}@${version}`);
}

/** Remember that answer for this version, for this browser session. */
export function rememberDeployedUnapproved(agentId: string, version: number): void {
  try {
    const next = [...new Set([...answeredVersions(), `${agentId}@${version}`])].slice(-200);
    window.sessionStorage.setItem(ANSWERED_KEY, JSON.stringify(next));
  } catch {
    // No storage: the question is simply asked again.
  }
}

/**
 * Ask the person, and wait for the answer. `null` when no dialog host is
 * mounted (nobody could answer) or when this exact version was already
 * answered "deploy" in this session. A second request while one is open cancels
 * the first: the newer one is what the person just asked for.
 */
export function requestPersonalAccountDecision(request: PersonalAccountRequest): Promise<PersonalAccountDecision | null> {
  const store = usePersonalAccountDialogStore.getState();
  if (store.hosts === 0 || wasDeployedUnapproved(request.agentId, request.version)) return Promise.resolve(null);
  store.pending?.resolve({ kind: "cancel" });
  return new Promise<PersonalAccountDecision>((resolve) => {
    usePersonalAccountDialogStore.setState({ pending: { ...request, resolve } });
  });
}
