import i18n from "i18next";
import { toast } from "sonner";
import { create } from "zustand";
import type { DeploymentNotice } from "../lib/api/agents";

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
  /** Set for the question about the person's own knowledge bases instead: one notice each. */
  knowledgeBases?: DeploymentNotice[];
}

/** Which question was answered: an answer to one says nothing about the other. */
export type ApprovalQuestion = "personal-accounts" | "knowledge-base";

function answerKey(agentId: string, version: number, question: ApprovalQuestion): string {
  return question === "personal-accounts" ? `${agentId}@${version}` : `${question}:${agentId}@${version}`;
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
  resolve: (decision: PersonalAccountDecision | null) => void;
}

interface PersonalAccountDialogState {
  pending: PendingPersonalAccountRequest | null;
  answer(decision: PersonalAccountDecision): void;
}

export const usePersonalAccountDialogStore = create<PersonalAccountDialogState>((set, get) => ({
  pending: null,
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
export function wasDeployedUnapproved(
  agentId: string,
  version: number,
  question: ApprovalQuestion = "personal-accounts",
): boolean {
  return answeredVersions().includes(answerKey(agentId, version, question));
}

/** Remember that answer for this version, for this browser session. */
export function rememberDeployedUnapproved(
  agentId: string,
  version: number,
  question: ApprovalQuestion = "personal-accounts",
): void {
  try {
    const next = [...new Set([...answeredVersions(), answerKey(agentId, version, question)])].slice(-200);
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
 *
 * This module is loaded only when a deployment has something to ask, so the
 * host cannot subscribe to its store up front. The request is announced with a
 * DOM event instead; a mounted host claims it and then loads the dialog, which
 * reads the store.
 */
export function requestPersonalAccountDecision(request: PersonalAccountRequest): Promise<PersonalAccountDecision | null> {
  const question = request.knowledgeBases ? "knowledge-base" : "personal-accounts";
  if (wasDeployedUnapproved(request.agentId, request.version, question)) return Promise.resolve(null);
  const store = usePersonalAccountDialogStore.getState();
  store.pending?.resolve({ kind: "cancel" });
  return new Promise<PersonalAccountDecision | null>((resolve) => {
    usePersonalAccountDialogStore.setState({ pending: { ...request, resolve } });
    const announced: PersonalAccountAsk = { claimed: false };
    window.dispatchEvent(new CustomEvent(PERSONAL_ACCOUNT_ASK_EVENT, { detail: announced }));
    if (!announced.claimed) {
      usePersonalAccountDialogStore.setState({ pending: null });
      resolve(null);
    }
  });
}

/** The event a request is announced with; a host sets `claimed` while handling it. */
export const PERSONAL_ACCOUNT_ASK_EVENT = "eddi:personal-account-ask";
export interface PersonalAccountAsk {
  claimed: boolean;
}

/**
 * Called by the host when nobody can answer an open question any more: it is
 * unmounting, or (`loadFailed`) the dialog could not be loaded. The deploy ends
 * cancelled instead of waiting for ever; a failed load is said.
 */
export function cancelPendingPersonalAccountRequest(loadFailed = false): void {
  if (!usePersonalAccountDialogStore.getState().pending) return;
  usePersonalAccountDialogStore.getState().answer({ kind: "cancel" });
  if (loadFailed) {
    toast.error(
      i18n.t(
        "personalAccounts.loadFailed",
        "The approval question could not be loaded, so nothing was deployed. Reload the page and try again.",
      ),
    );
  }
}
