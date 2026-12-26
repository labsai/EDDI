import { api } from "../api-client";
import { getDescriptorVersions, type AgentDescriptor } from "./descriptors";
// Defined in descriptors.ts, which reads it, so the two modules do not import each other.
export type { AgentDescriptor } from "./descriptors";
import { ENVIRONMENTS, type Environment } from "../constants";
import { changeHeaders, type ChangeInfo } from "./change-note";
import { seg } from "./path-segment";

// Re-export from shared constants for backward compatibility
export { ENVIRONMENTS, type Environment };

// Types matching EDDI backend

/** `appearance` on the agent (backend: AgentAppearance). */
export interface AgentAppearance {
  /** At most 80 characters; absent shows the agent's name. */
  displayName?: string;
  /** An https URL or a data:image/(png|jpeg|gif|webp);base64 URI of at most 64 KB. */
  avatar?: string;
  /** `#rgb` or `#rrggbb`. */
  accentColor?: string;
  /** Up to 6 starters of at most 200 characters each. */
  starters?: string[];
}

/** `conversationControls` on the agent (backend: ConversationControls). */
export interface ConversationControls {
  undo?: boolean;
  redo?: boolean;
  attachments?: boolean;
  rating?: boolean;
  quickReplies?: boolean;
  streaming?: boolean;
  /** Off unless `true`: HTML in replies is shown as text. */
  rawHtml?: boolean;
}

/** `titleGeneration` on the agent (backend: TitleGeneration). */
export interface TitleGeneration {
  enabled?: boolean;
  llmProvider?: string;
  llmModel?: string;
  parameters?: Record<string, string>;
  inputPricePer1M?: number;
  outputPricePer1M?: number;
  /** 10..200, default 60. */
  maxLength?: number;
  instructions?: string;
}

export interface Agent {
  workflows?: string[];
  channels?: ChannelConnector[];
  a2aEnabled?: boolean;
  description?: string;
  /**
   * Offered in the end-user catalog (`GET /catalog/agents`, what Workforce
   * lists for an `eddi-user`). Opt-in, default false; whether someone may
   * actually use the agent is still decided by its sharing.
   */
  listed?: boolean;
  a2aSkills?: string[];
  // Phase 15.4 — Security, Identity, Capabilities, Memory
  identity?: AgentIdentity;
  security?: SecurityConfig;
  capabilities?: Capability[];
  enableMemoryTools?: boolean;
  userMemoryConfig?: UserMemoryConfig;
  memoryPolicy?: MemoryPolicy;
  // Wave 6 — Session Management
  sessionManagement?: SessionManagement;
  /**
   * Whether the agent's maintainers may read other people's conversations with
   * it. Off unless set; the chat shows `notice` (or a standard wording) before
   * anyone types.
   */
  conversationReview?: { enabled?: boolean; notice?: string | null };
  /**
   * Conversation ratings. Absent — or present without `enabled: true` — means
   * off. See `RatingConfigSection` and docs/conversation-ratings.md.
   */
  ratingConfig?: AgentRatingConfig;
  /** How Agent Health judges this version's conversations. See docs/agent-health.md#conversation-outcomes. */
  healthConfig?: AgentHealthConfig;
  /** How chat windows present the agent. All optional; validated on save. */
  appearance?: AgentAppearance;
  /**
   * Which chat controls are offered. Absent switches keep the control, except
   * `rawHtml`, which is off unless `true`.
   */
  conversationControls?: ConversationControls;
  /** Model-written conversation titles; off unless `enabled: true`. */
  titleGeneration?: TitleGeneration;
  // HITL — Human-in-the-Loop approval configuration
  hitlConfig?: import("./hitl").AgentHitlConfig;
  /**
   * Ceiling, in USD, on the PRICED spend of one conversation. Absent = unlimited;
   * 0 allows no priced spend at all. Unpriced models add nothing to the total,
   * but are stopped like any other once it is reached. Only written when set —
   * see `parseCostCeiling`.
   */
  maxCostPerConversationUsd?: number;
  /**
   * How many turns one conversation may start itself with the reserved
   * `CONTINUE_CONVERSATION` action, counted over the whole conversation.
   * Absent (or 0) = off. 0..10000. See docs/long-jobs.md.
   */
  maxContinuations?: number;
  /** Wall-clock budget of one turn in ms. Absent or not positive: no limit; capped at 600000. */
  turnDeadlineMs?: number;
  /** Part of `turnDeadlineMs` kept for the fallback answer. Absent or negative: 1500; capped at 60000. */
  turnDeadlineReserveMs?: number;
  /** `cancel` or `finish`; absent follows `eddi.streaming.cancel-on-client-disconnect`. */
  streamingClientDisconnect?: string;
  /**
   * The literal user input of every continuation turn — never a template.
   * Absent = empty input. At most 4096 characters.
   */
  continuationInput?: string;
  /**
   * The version's compatibility generation — SERVER-OWNED. Two versions of an
   * agent with the same generation are compatible: a running conversation moves
   * between them on its next turn once the newer one is deployed. `null` or
   * absent on versions stored before version following existed, which are
   * compatible only with themselves.
   *
   * Read-only: the store assigns it on every save and ignores whatever a PUT
   * body carries, so sending the value back is harmless but changes nothing.
   * Whether a save continues the chain is the `compatible` option of
   * {@link updateAgent}.
   */
  compatibilityGeneration?: number | null;
}

export interface ChannelConnector {
  type: string;
  config: Record<string, string>;
}

export interface MemoryPolicy {
  strictWriteDiscipline?: StrictWriteDiscipline;
}

export interface StrictWriteDiscipline {
  enabled?: boolean;
  onFailure?: string; // "digest" | "exclude_all" | "keep_all"
}

/**
 * Engine-owned: a save keeps the stored identity whatever the draft holds. Keys
 * change only through `generateAgentSigningKey`, `supersedeAgentSigningKey`
 * and `revokeAgentSigningKey`.
 */
export interface AgentIdentity {
  agentDid?: string;
  publicKey?: string;
  /**
   * When an admin superseded the legacy `publicKey` (key version 0), in epoch
   * milliseconds. Absent while it is in use.
   */
  publicKeySupersededAtMs?: number;
  /** Versioned key list for rotation. Falls back to publicKey when empty. */
  keys?: AgentPublicKey[];
}

/**
 * The signature algorithms an agent key can use, weakest first — the order a
 * minimum-algorithm floor compares by.
 */
export const SIGNATURE_ALGORITHMS = ["Ed25519", "ML-DSA-65", "ML-DSA-87"] as const;
export type SignatureAlgorithm = (typeof SIGNATURE_ALGORITHMS)[number];

/** The algorithm offered for a new key, and the backend's default when none is sent. */
export const DEFAULT_SIGNATURE_ALGORITHM: SignatureAlgorithm = "ML-DSA-65";

/**
 * Where `algorithm` ranks in {@link SIGNATURE_ALGORITHMS}. An absent one is
 * Ed25519 (keys stored before algorithms were recorded); an unknown one is -1.
 */
export function signatureAlgorithmRank(algorithm: string | undefined | null): number {
  return SIGNATURE_ALGORITHMS.indexOf((algorithm ?? "Ed25519") as SignatureAlgorithm);
}

export interface AgentPublicKey {
  version?: number;
  publicKeyB64?: string;
  validFromMs?: number;
  validUntilMs?: number;
  /** Revoked by an admin: valid at no time, whatever its window says. */
  revoked?: boolean;
  /**
   * The key's signature algorithm, as the backend read it from the key itself.
   * Absent on keys stored before algorithms were recorded, which are Ed25519.
   */
  algorithm?: string;
  /**
   * When an admin superseded the key, in epoch milliseconds: retired without
   * distrusting what it signed. Absent while the key is in use.
   */
  supersededAtMs?: number;
}

export interface SecurityConfig {
  /**
   * Sign this agent's group-conversation messages. A save with this on is
   * refused unless the newest key in `identity.keys` has its private half in
   * the vault — see `generateAgentSigningKey`.
   */
  signInterAgentMessages?: boolean;
  requirePeerVerification?: boolean;
  /**
   * The weakest signature algorithm accepted from this agent. A save can raise
   * it and never lowers it: lowering or removing it is the audited admin call
   * `setAgentMinimumSignatureAlgorithm`. Absent means no floor of the agent's
   * own (the deployment may still set one).
   */
  minimumSignatureAlgorithm?: string;
}

export interface Capability {
  skill: string;
  attributes?: Record<string, string>;
  confidence?: string;
}

export interface UserMemoryConfig {
  defaultVisibility?: string;
  maxRecallEntries?: number;
  maxEntriesPerUser?: number;
  onCapReached?: string;
  recallOrder?: string;
  autoRecallCategories?: string[];
  guardrails?: MemoryGuardrails;
  dream?: DreamConfig;
}

export interface MemoryGuardrails {
  maxKeyLength?: number;
  maxValueLength?: number;
  maxWritesPerTurn?: number;
  allowedCategories?: string[];
  /** What `rememberFact` may write; `defaultVisibility` is always allowed too. Default `["self"]`. */
  allowedVisibilities?: string[];
  /** Whether a global write may replace a global key another agent owns. Default false. */
  allowGlobalKeyOverwrite?: boolean;
}

export interface DreamConfig {
  enabled?: boolean;
  /** A note: the engine runs Dream from schedules and never reads this. */
  schedule?: string;
  detectContradictions?: boolean;
  /** `keep_newest` (default), `mark_contested` or `supersede_older`. */
  contradictionResolution?: string;
  /** Default false. */
  citeSources?: boolean;
  /** `fallback_to_previous` (default), `retry_once` or `keep`; ignored without `citeSources`. */
  onValidationFailure?: string;
  pruneStaleAfterDays?: number;
  summarizeInteractions?: boolean;
  llmProvider?: string;
  llmModel?: string;
  maxCostPerRun?: number;
  /** Unset: an upper bound is assumed for the budget. */
  inputPricePer1M?: number;
  outputPricePer1M?: number;
  /** Default 5. */
  summarizeMinEntries?: number;
  /** Default 2; a save refuses less than 1. */
  summarizeTargetEntries?: number;
  /** `category` (default) or `all`. */
  summarizeGroupBy?: string;
  preserveAgentProvenance?: boolean;
  crossAgentMaintenance?: boolean;
  /** Model parameters (`apiKey`, `baseUrl`, …); nothing is inherited from an LLM task. */
  parameters?: Record<string, string>;
  /** Blank or null: the built-in instructions. */
  summarizationPrompt?: string | null;
  /** Deprecated; the backend returns and enforces it only where it was set. */
  maxSummarizationCalls?: number;
}

// Wave 6 — Session Management

export interface SessionManagement {
  autoSnapshot?: AutoSnapshot;
  forkingEnabled?: boolean;
  maxForksPerConversation?: number;
  maxCheckpointsPerConversation?: number;
}

export interface AutoSnapshot {
  enabled?: boolean;
  /** Events that trigger auto-snapshots: "before_tool", "before_action" */
  triggerOn?: string[];
}

export interface DeploymentStatus {
  status: "NOT_FOUND" | "IN_PROGRESS" | "READY" | "ERROR";
  /**
   * Why a deployment is in `ERROR` — only with `format=detailed`, and only for a
   * caller who may edit the agent. Absent on every other answer.
   */
  failure?: DeploymentFailure;
}

/** The code of a deployment refused because the agent uses a vault secret it is not granted. */
export const VAULT_GRANT_MISSING = "VAULT_GRANT_MISSING";

/** One secret a refused deployment names. `tenantId`/`keyName` are absent for a reference that is not a plain vault one. */
export interface DeploymentFailureSecret {
  tenantId?: string;
  keyName?: string;
  reference: string;
}

/**
 * Why a deployment failed, as the backend reports it on the waited deploy and on
 * `deploymentstatus?format=detailed`. Only non-null fields are serialised.
 *
 * `code` is `VAULT_GRANT_MISSING` (the agent uses a restricted secret it is not
 * granted — `secrets` and `fix` say which and how) or `DEPLOYMENT_FAILED` (any
 * other cause; `message` carries it). Typed as `string` beyond those two so a
 * newer backend's code is shown rather than rejected.
 */
export interface DeploymentFailure {
  code: typeof VAULT_GRANT_MISSING | "DEPLOYMENT_FAILED" | (string & {});
  message: string;
  secrets?: DeploymentFailureSecret[];
  fix?: {
    addAgentId: string;
    /** e.g. `POST /secretstore/secrets/default/k/grant/agents/<id>` */
    endpoints: string[];
    dryRunFirst: boolean;
  };
}

/** Body of `POST …/deploy/{id}?waitForCompletion=true`. */
export interface DeployResult {
  status: DeploymentStatus["status"];
  agentId?: string;
  version?: number;
  environment?: string;
  /** Set when the deploy failed; also filled from `failure.message` when the deploy itself raised nothing. */
  error?: string;
  failure?: DeploymentFailure;
  /** Things the deployment went through with and the person should know; each is a whole sentence. */
  warnings?: string[];
}

/** Stable code of the notice "this agent acts with people's own accounts and is not approved yet". */
export const PERSONAL_ACCOUNTS_NEED_APPROVAL = "PERSONAL_ACCOUNTS_NEED_APPROVAL";

/** Something a deployment would run into, said before it is started. */
export interface DeploymentNotice {
  /** Stable code, e.g. `DEPLOY_NOT_PERMITTED`, `PERSONAL_ACCOUNTS_NEED_APPROVAL`. */
  code: string;
  /** True when the deploy would be refused for it. */
  blocking: boolean;
  /** What it is, why, and the next step. */
  message: string;
}

/** `GET /agentstore/agents/{id}/personal-accounts`: what an approval of this version vouches for. */
export interface PersonalAccountUse {
  agentId: string;
  version: number;
  /** The connections that carry a person's own account. */
  connections: string[];
  /** The agent and workflow versions no author role saved. */
  notSavedByAnAuthor: string[];
  needsApproval: boolean;
  /** The agent also forwards the sign-in token of whoever chats; the same approval releases it. */
  alsoForwardsSignInToken?: boolean;
  message?: string | null;
}

/** `POST /agentstore/agents/{id}/personal-accounts/approval`. */
export interface PersonalAccountApproval {
  agentId: string;
  approvedVersion: number;
  changed: boolean;
  connections?: string[];
  alsoForwardsSignInToken?: boolean;
  message?: string;
}

/** `eddi.vault.grant-enforcement` as the preflight reports it. */
export type GrantEnforcement = "ENFORCE" | "WARN" | "OFF";

/** One restricted secret an agent uses but is not granted. */
export interface PreflightGrantIssue {
  /** Null/absent for a reference that is not a plain vault reference. */
  tenantId?: string | null;
  keyName?: string | null;
  reference: string;
  grantsAllAgents: boolean;
  /** Null when the grant could not be read. */
  allowedAgentCount?: number | null;
  /** The agent ids on the grant — returned to an `eddi-admin` only. */
  allowedAgents?: string[] | null;
}

/** `GET /administration/{env}/deploy/{agentId}/preflight?version=` */
export interface DeploymentPreflight {
  agentId: string;
  version: number;
  enforcement: GrantEnforcement;
  /** False when the check did not run (mode OFF, or it could not read what it needed) — the deploy is then let through. */
  checked: boolean;
  /** False only in ENFORCE mode with at least one issue: exactly when the deploy would be refused. */
  ready: boolean;
  grantIssues: PreflightGrantIssue[];
  /** Absent from an older backend. */
  notices?: DeploymentNotice[];
}

/** Parse resource URI to extract id and version.
 *
 * Accepted formats:
 *   - `eddi://ai.labs.agent/agentstore/agents/ID?version=VERSION`
 *   - `/agentstore/agents/ID?version=VERSION`   (Location header path)
 *   - `http://host/agentstore/agents/ID?version=VERSION`
 */
export function parseResourceUri(resource: string): {
  id: string;
  version: number;
} {
  const normalised = resource.startsWith("eddi://")
    ? resource.replace("eddi://", "http://")
    : resource;
  // Use a dummy base so relative paths (Location headers) parse correctly
  const url = new URL(normalised, "http://dummy");
  const parts = url.pathname.split("/").filter(Boolean);
  const id = parts[parts.length - 1] ?? resource;
  const parsedVersion = parseInt(url.searchParams.get("version") || "1", 10);
  const version = isNaN(parsedVersion) ? 1 : parsedVersion;
  return { id, version };
}

// API functions
/**
 * Which agents a listing returns by owner: everything reachable, only the
 * caller's own, or only what somebody else owns and has let them reach.
 */
export type Ownership = "" | "mine" | "shared";

export function getAgentDescriptors(
  limit = 20,
  index = 0,
  filter = "",
  space = "",
  ownership: Ownership = ""
): Promise<AgentDescriptor[]> {
  const params = new URLSearchParams({
    limit: String(limit),
    index: String(index),
  });
  if (filter) params.set("filter", filter);
  // Narrowing happens in the query, never on the returned page: page 2 of
  // "everything" is not page 2 of "this workspace", so filtering client-side
  // would quietly break pagination.
  if (space) params.set("space", space);
  // Also in the query, for the same paging reason.
  if (ownership) params.set("ownership", ownership);
  return api.get<AgentDescriptor[]>(
    `/agentstore/agents/descriptors?${params.toString()}`
  );
}

/** What a chat window shows about an agent — readable by anybody who may chat with it. */
export interface AgentProfile {
  agentId: string;
  name?: string | null;
  description?: string | null;
  /**
   * What to tell the person chatting when the deployed version lets its
   * maintainers read conversations. Absent when it does not.
   */
  reviewNotice?: string | null;
  /**
   * How the deployed version asks for ratings (`IRestAgentProfile.RatingProfile`).
   * Absent or null when it asks for none.
   */
  rating?: import("./ratings").RatingProfile | null;
  /** The deployed version's `appearance` (B4); null when it sets none, absent on an older backend. */
  appearance?: import("./agent-presentation").AgentAppearanceProfile | null;
  /** The resolved `conversationControls` (B4); absent on an older backend. */
  conversationControls?: Partial<import("./agent-presentation").ConversationControlsProfile> | null;
}

export function getAgentProfile(agentId: string, environment = "production"): Promise<AgentProfile> {
  return api.get<AgentProfile>(
    `/agents/${seg(agentId)}/profile?environment=${encodeURIComponent(environment)}`
  );
}

/** How much an agent is used — counts, never content. Requires view access. */
export interface AgentUsage {
  total: number;
  active: number;
  distinctUsers: number;
}

export function getAgentUsage(agentId: string): Promise<AgentUsage> {
  return api.get<AgentUsage>(`/agents/${seg(agentId)}/usage`);
}

/**
 * Fetch agent descriptors for all versions of a specific agent.
 *
 * Resolves the latest version via `currentversion`, then reads each version's
 * descriptor by id and version — see `getDescriptorVersions` for why the store
 * listing (`descriptors?filter=…`) cannot answer this.
 */
export async function getAgentDescriptorsWithVersions(
  agentId: string
): Promise<AgentDescriptor[]> {
  const currentVersion = await api.get<number>(
    `/agentstore/agents/${seg(agentId)}/currentversion`
  );
  const flat = await getDescriptorVersions(agentId, currentVersion ?? 1);
  if (flat.length === 0) {
    return api.get<AgentDescriptor[]>(
      `/agentstore/agents/descriptors?filter=${encodeURIComponent(agentId)}`
    );
  }
  return flat;
}

/**
 * The agent's current version number — `GET /agentstore/agents/{id}/currentversion`.
 *
 * Also the reliable way to ask whether an agent exists at all: it answers 200
 * for an existing agent and 404 once the agent is deleted. `getAgent` without a
 * version is NOT: the version-less `GET /agentstore/agents/{id}` answers 400 for
 * an existing agent and an unknown id alike.
 */
export function getAgentCurrentVersion(id: string): Promise<number> {
  return api.get<number>(`/agentstore/agents/${seg(id)}/currentversion`);
}

export function getAgent(id: string, version?: number): Promise<Agent> {
  const versionSuffix = version != null && version > 0 ? `?version=${version}` : "";
  return api.get<Agent>(`/agentstore/agents/${seg(id)}${versionSuffix}`);
}

export function createAgent(agent: Agent): Promise<{ location: string }> {
  return api.post<{ location: string }>("/agentstore/agents", agent);
}

export interface UpdateAgentOptions {
  /**
   * The new version is compatible with the one it replaces: conversations
   * running on the previous version switch to it on their next turn once it is
   * deployed. Absent or `false` is a breaking change — running conversations
   * stay on the version they are on. The safe default, so only an explicit
   * `true` is sent.
   */
  compatible?: boolean;
  /** Why the change was made and which save it belongs to. */
  change?: ChangeInfo;
}

export function updateAgent(
  id: string,
  version: number,
  agent: Agent,
  options?: UpdateAgentOptions
): Promise<{ location: string }> {
  const params = new URLSearchParams({ version: String(version) });
  if (options?.compatible === true) params.set("compatible", "true");
  return api.put(`/agentstore/agents/${seg(id)}?${params.toString()}`, agent, changeHeaders(options?.change));
}

/**
 * Generates a signing key for the agent (eddi-admin only). The backend stores
 * the private key in the vault and saves the public key into `identity.keys`
 * as a NEW agent version, named by `location`; `version` must be the current
 * one or the call is refused with 409.
 */
export function generateAgentSigningKey(
  id: string,
  version: number,
  algorithm?: SignatureAlgorithm
): Promise<AgentPublicKey & { location?: string }> {
  // Always sent when chosen: which algorithm an absent one means is the backend's
  // default, which has changed before.
  const query = algorithm ? `&algorithm=${encodeURIComponent(algorithm)}` : "";
  return api.post<AgentPublicKey & { location?: string }>(
    `/agentstore/agents/${seg(id)}/signing-keys?version=${version}${query}`
  );
}

/**
 * Supersedes one of the agent's signing keys (eddi-admin only): retires it in a
 * NEW agent version, named by `location`, without distrusting what it signed.
 * Audit entries it signed are then reported as a legacy key, where a revoked
 * key's are reported as revoked. Refused with 409 unless a newer key is
 * current. `keyVersion` 0 is the legacy `identity.publicKey`.
 */
export function supersedeAgentSigningKey(
  id: string,
  keyVersion: number,
  version: number
): Promise<AgentPublicKey & { location?: string }> {
  return api.post<AgentPublicKey & { location?: string }>(
    `/agentstore/agents/${seg(id)}/signing-keys/${keyVersion}/supersede?version=${version}`
  );
}

/**
 * Sets the agent's minimum signature algorithm (eddi-admin only), in a NEW
 * agent version named by `location`. The only way to LOWER the floor or remove
 * it (`"none"`): a save of the agent can raise it but never lowers it. The
 * value is part of the path so the audit ledger's record of the call shows it.
 */
export function setAgentMinimumSignatureAlgorithm(
  id: string,
  algorithm: SignatureAlgorithm | "none",
  version: number
): Promise<{ minimumSignatureAlgorithm?: string; location?: string }> {
  return api.post<{ minimumSignatureAlgorithm?: string; location?: string }>(
    `/agentstore/agents/${seg(id)}/minimum-signature-algorithm/${seg(algorithm)}?version=${version}`
  );
}

/**
 * Revokes one of the agent's signing keys (eddi-admin only): the backend marks
 * it revoked in a NEW agent version, named by `location`, and deletes its
 * private key. `keyVersion` 0 is the legacy `identity.publicKey`, which is
 * removed. `version` must be the current one or the call is refused with 409.
 */
export function revokeAgentSigningKey(
  id: string,
  keyVersion: number,
  version: number
): Promise<AgentPublicKey & { location?: string }> {
  return api.post<AgentPublicKey & { location?: string }>(
    `/agentstore/agents/${seg(id)}/signing-keys/${keyVersion}/revoke?version=${version}`
  );
}

/**
 * Delete an agent.
 *
 * A deployed agent with active conversations is refused with `409`
 * {@link AGENT_HAS_OPEN_CONVERSATIONS} unless `endAllActiveConversations` is
 * set, which ends those conversations (irreversibly; conversations waiting for a
 * human approval are left alone). Send it only after the user confirmed exactly
 * that — {@link openConversationsRefusal} recognises the refusal to ask about.
 */
/**
 * Set to `true` on an agent delete that went through although some of the agent's
 * conversations could not be ended; absent otherwise.
 */
export const CONVERSATIONS_LEFT_OPEN_HEADER = "X-Conversations-Left-Open";

/** What an agent delete answers beyond "deleted". */
export interface AgentDeleteResult {
  /** Some conversations are still open; nothing but ending them by hand will close them. */
  conversationsLeftOpen: boolean;
}

export function deleteAgent(
  id: string,
  version: number,
  options?: { cascade?: boolean; permanent?: boolean; endAllActiveConversations?: boolean }
): Promise<AgentDeleteResult> {
  const params = new URLSearchParams({ version: String(version) });
  if (options?.cascade) params.set("cascade", "true");
  if (options?.permanent) params.set("permanent", "true");
  if (options?.endAllActiveConversations) params.set("endAllActiveConversations", "true");
  return api
    .deleteWithResponse<void>(`/agentstore/agents/${seg(id)}?${params}`)
    .then(({ headers }) => ({ conversationsLeftOpen: headers.get(CONVERSATIONS_LEFT_OPEN_HEADER) === "true" }));
}

/** The code of the `409` a delete of a deployed agent with active conversations gets. */
export const AGENT_HAS_OPEN_CONVERSATIONS = "AGENT_HAS_OPEN_CONVERSATIONS";

/**
 * Whether `err` is the backend refusing an agent delete because the agent is
 * deployed and has active conversations, and how many (`null` when the body
 * does not say).
 *
 * The body is `{error, code, resource, openConversations, openConversationsCount,
 * override}` — `error` is the sentence, `code` the machine code — so this reads
 * `body.code`, not `ApiClientError.code` (that one is only set for an
 * `{error: <code>, message}` envelope).
 */
export function openConversationsRefusal(err: unknown): { count: number | null } | null {
  const e = err as { status?: unknown; body?: unknown } | null;
  if (!e || e.status !== 409) return null;
  const body = e.body as { code?: unknown; openConversationsCount?: unknown } | null | undefined;
  if (!body || typeof body !== "object" || body.code !== AGENT_HAS_OPEN_CONVERSATIONS) return null;
  return { count: typeof body.openConversationsCount === "number" ? body.openConversationsCount : null };
}

export function duplicateAgent(
  id: string,
  version: number,
  deepCopy = false
): Promise<{ location: string }> {
  return api.post<{ location: string }>(
    `/agentstore/agents/${seg(id)}?version=${version}&deepCopy=${deepCopy}`
  );
}

export function deployAgent(
  environment: string,
  agentId: string,
  version: number
): Promise<void> {
  return api.post(
    `/administration/${seg(environment)}/deploy/${seg(agentId)}?version=${version}`
  );
}

/**
 * Undeploy an agent from an environment.
 *
 * The backend `IRestDeploymentStore` undeploy endpoint accepts two optional
 * destructive query flags (both default to `false`):
 *   - `endAllActiveConversations` — terminate every in-progress conversation
 *     on this deployment (irreversible).
 *   - `undeployThisAndAllPreviousAgentVersions` — also undeploy every earlier
 *     version of this agent from the environment.
 */
export function undeployAgent(
  environment: string,
  agentId: string,
  version: number,
  options?: {
    endAllActiveConversations?: boolean;
    undeployAllPreviousVersions?: boolean;
  }
): Promise<void> {
  const params = new URLSearchParams({ version: String(version) });
  if (options?.endAllActiveConversations) {
    params.set("endAllActiveConversations", "true");
  }
  if (options?.undeployAllPreviousVersions) {
    // Backend query-param name (IRestAgentAdministration.undeployAgent).
    params.set("undeployThisAndAllPreviousAgentVersions", "true");
  }
  return api.post(
    `/administration/${seg(environment)}/undeploy/${seg(agentId)}?${params.toString()}`
  );
}

/** What deploying a version does to one OTHER deployed version's conversations. */
export type DeploymentImpactOutcome = "FOLLOW" | "STAY";

export interface DeployedVersionImpact {
  version: number;
  compatibilityGeneration: number | null;
  /** Active conversations currently on this version in the environment. */
  activeConversations: number;
  /**
   * `FOLLOW` — they move to the deployed version on their next turn.
   * `STAY` — they stay: a breaking change, a legacy version, or a newer version.
   */
  outcome: DeploymentImpactOutcome;
}

/** `GET /administration/{environment}/deploymentimpact/{agentId}?version=N` */
export interface DeploymentImpact {
  agentId: string;
  version: number;
  compatibilityGeneration: number | null;
  /** Every OTHER deployed version of the agent in the environment, highest first. */
  deployedVersions: DeployedVersionImpact[];
}

/**
 * Preview of what deploying `version` would do to the conversations running on
 * the agent's other deployed versions in `environment`. Read-only.
 */
export function getDeploymentImpact(
  environment: string,
  agentId: string,
  version: number
): Promise<DeploymentImpact> {
  return api.get<DeploymentImpact>(
    `/administration/${seg(environment)}/deploymentimpact/${seg(agentId)}?version=${version}`
  );
}

export function getDeploymentStatus(
  environment: string,
  agentId: string,
  version: number,
  options?: {
    /** `format=detailed`: an ERROR also carries `failure` (for a caller who may edit the agent). */
    detailed?: boolean;
  }
): Promise<DeploymentStatus> {
  const format = options?.detailed ? "&format=detailed" : "";
  return api.get<DeploymentStatus>(
    `/administration/${seg(environment)}/deploymentstatus/${seg(agentId)}?version=${version}${format}`
  );
}

/**
 * What a deploy of this version would run into — today, the vault-grant check.
 *
 * A grant names agent ids, so a freshly created agent is on no grant yet; the
 * Manager asks this before the first deploy rather than letting it fail. Read-only.
 */
export function preflightDeploy(
  environment: string,
  agentId: string,
  version: number
): Promise<DeploymentPreflight> {
  return api.get<DeploymentPreflight>(
    `/administration/${seg(environment)}/deploy/${seg(agentId)}/preflight?version=${version}`
  );
}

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

/** How long {@link deployAgentAndWait} polls when the backend did not wait itself. */
const DEPLOY_POLL_INTERVAL_MS = 2_000;
const DEPLOY_POLL_ATTEMPTS = 15;

/**
 * Deploy and wait for the outcome — `POST …/deploy/{id}?waitForCompletion=true`.
 *
 * A refused or failed deployment is NOT an exception: the backend answers 200
 * with `status: "ERROR"` and a `failure` saying why (a grant refusal included —
 * see the plan's decision 5.1), so the caller branches on the body. Only a
 * transport failure or a non-2xx (404, 429, 403) throws.
 *
 * If the answer carries no status (a backend that ignored the flag and answered
 * 202), the deployment status is polled instead, with `format=detailed` so an
 * ERROR still comes back with its reason.
 */
export async function deployAgentAndWait(
  environment: string,
  agentId: string,
  version: number,
  signal?: AbortSignal
): Promise<DeployResult> {
  const body = await api.post<DeployResult | undefined>(
    `/administration/${seg(environment)}/deploy/${seg(agentId)}?version=${version}&waitForCompletion=true`
  );
  if (body && typeof body === "object" && typeof body.status === "string") {
    return body;
  }
  let last: DeploymentStatus = { status: "IN_PROGRESS" };
  for (let attempt = 0; attempt < DEPLOY_POLL_ATTEMPTS; attempt++) {
    await new Promise((resolve) => setTimeout(resolve, DEPLOY_POLL_INTERVAL_MS));
    if (signal?.aborted) break;
    try {
      last = await getDeploymentStatus(environment, agentId, version, { detailed: true });
    } catch (err) {
      // A failed status READ is worth retrying; only the last one counts.
      if (attempt === DEPLOY_POLL_ATTEMPTS - 1) throw err;
      continue;
    }
    if (last.status === "READY" || last.status === "ERROR") break;
  }
  return { status: last.status, agentId, version, environment, failure: last.failure };
}

export interface EnvironmentStatus {
  environment: Environment;
  status: DeploymentStatus["status"];
  /**
   * Set when `status` describes a DIFFERENT version than the one asked about —
   * the agent is live in this environment, but at this (older) version. See
   * `withAnyDeployedVersion`.
   */
  deployedVersion?: number;
}

/** One row of `GET /administration/{environment}/deploymentstatus` (backend `AgentDeploymentStatus`). */
export interface AgentDeploymentSummary {
  environment: Environment;
  agentId: string;
  agentVersion: number;
  status: DeploymentStatus["status"];
}

/**
 * Every agent deployed in an environment, each at its HIGHEST deployed version
 * (`AgentFactory.getAllLatestAgents`). The per-agent status endpoint answers for
 * one exact version only, so this is how to learn that an agent is still live
 * at an older version after a save bumped it.
 */
export function listDeploymentStatuses(environment: Environment): Promise<AgentDeploymentSummary[]> {
  return api.get<AgentDeploymentSummary[]>(`/administration/${seg(environment)}/deploymentstatus`);
}

export async function getDeploymentStatuses(
  agentId: string,
  version: number
): Promise<EnvironmentStatus[]> {
  const results = await Promise.allSettled(
    ENVIRONMENTS.map(async (env) => {
      try {
        const result = await getDeploymentStatus(env, agentId, version);
        return { environment: env, status: result.status };
      } catch {
        return { environment: env, status: "NOT_FOUND" as const };
      }
    })
  );

  return results.map((r, i) =>
    r.status === "fulfilled"
      ? r.value
      : { environment: ENVIRONMENTS[i]!, status: "NOT_FOUND" as const }
  );
}

/** `HealthConfig` in the backend. Every field is optional; absent ones take the backend defaults. */
export interface AgentHealthConfig {
  /** Action name → outcome (`RESOLVED`, `ESCALATED`, `DEFLECTED`, `FAILED`, `ABANDONED`). */
  outcomes?: Record<string, string>;
  /** Default true. */
  assumeResolvedOnSilence?: boolean;
  /** Origin → hours without a message after which a session is over (1..720). */
  inactivityWindowHours?: Record<string, number>;
  selfReportTool?: boolean;
  /** Property names that identify the business object a conversation is about (at most 10). */
  externalRefs?: string[];
  /** Business event type → outcome, or `NONE` to only count it (at most 50). */
  outcomeEvents?: Record<string, string>;
  hashRefs?: boolean;
}

/** `AgentConfiguration.RatingConfig`. Every field is optional; absent ones take the backend defaults. */
export interface AgentRatingConfig {
  enabled?: boolean;
  scale?: "THUMBS" | "FIVE_STAR";
  conversationRating?: { enabled?: boolean; promptText?: string | null; askOnEnd?: boolean; askAfterTurns?: number };
  messageRating?: { enabled?: boolean };
  comment?: { enabled?: boolean; maxLength?: number; askBelowScore?: number };
  reasonTags?: string[];
  ratingWindowHours?: number;
}
