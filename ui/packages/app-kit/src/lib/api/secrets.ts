import { api, ApiClientError } from "../api-client";
import { seg, nameSeg } from "./path-segment";

/* ─── Types ─── */

export interface SecretMetadata {
  tenantId: string;
  keyName: string;
  createdAt: string; // ISO instant
  lastAccessedAt: string | null;
  lastRotatedAt: string | null;
  checksum: string;
  description: string | null;
  allowedAgents: string[]; // ["*"] = all agents
  /**
   * The hosts a `${vault:…}` reference to this secret may be sent to — exact
   * `host` or `host:port`, checked where the reference is resolved for an
   * outbound request. Absent or empty: anywhere. Omitted rather than null when
   * unset (EDDI's REST mapper drops null fields), and absent on a backend older
   * than the field.
   */
  allowedHosts?: string[];
  /**
   * `true` when the stored grant (allowed agents or allowed hosts) was changed
   * outside EDDI, so the vault does not hand the secret out until an
   * administrator has confirmed it ({@link acceptStoredGrant}). Only on the
   * tenant listing, and absent otherwise.
   */
  grantUnverified?: boolean;
}

export interface SecretStoreRequest {
  value: string;
  description?: string;
  allowedAgents?: string[];
  /**
   * Where a `${vault:…}` reference to the secret may be sent. Required on a
   * create while `eddi.vault.grant-enforcement=enforce` (the default): exact
   * `host` / `host:port` entries, or `["*"]` ({@link ALL_HOSTS}) for no
   * restriction. `[]` is refused there — it would read as "anywhere" without
   * anybody having said so. Omitted on an update, it keeps the stored list.
   */
  allowedHosts?: string[];
}

export interface SecretStoreResponse {
  reference: string;
  tenantId: string;
  keyName: string;
  /**
   * Set when a create stored a secret whose grant leaves out deployed agents that
   * already reference it (or the check could not see every deployment). The
   * secret IS stored; under enforce those agents are refused it at resolution.
   */
  warning?: string;
}

/** Why an `allowedHosts` entry was refused before it was sent. */
export type AllowedHostProblem = "scheme" | "shape";

const ALLOWED_HOST =
  /^(?:[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,62}[a-z0-9])?)*\.?|\[[0-9a-f:.]+\])(?::\d{1,5})?$/;

/**
 * Checks one `allowedHosts` entry the way the backend will (`VaultHostAllowlist`):
 * an exact host or `host:port`, no scheme, no path, no wildcard. Caught here so a
 * pasted URL is refused as it is typed rather than by the save.
 */
export function validateAllowedHost(candidate: string): AllowedHostProblem | null {
  const value = candidate.trim().toLowerCase();
  if (value.includes("://")) return "scheme";
  if (!ALLOWED_HOST.test(value)) return "shape";
  const port = value.match(/:(\d{1,5})$/);
  if (port && !value.endsWith("]") && (Number(port[1]) < 1 || Number(port[1]) > 65535)) {
    return "shape";
  }
  return null;
}

/**
 * The explicit "no destination restriction" a create sends as `allowedHosts`.
 * Only ever on its own: the backend accepts `["*"]` and nothing that mixes the
 * wildcard with hosts.
 */
export const ALL_HOSTS = "*";

/**
 * The host (with a non-default port) of an `http(s)` URL, as an `allowedHosts`
 * entry — or undefined when there is none to take. Used to prefill the
 * destination of a secret created from a field whose target URL is already
 * known. A templated (`{…}`), referenced (`${…}`) or unparsable URL yields
 * nothing rather than a guess.
 */
export function hostFromUrl(url: string | null | undefined): string | undefined {
  const raw = url?.trim();
  if (!raw || raw.includes("{") || raw.includes("$")) return undefined;
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    return undefined;
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") return undefined;
  const host = parsed.host.toLowerCase();
  return host && validateAllowedHost(host) === null ? host : undefined;
}

/**
 * The destination half of an "Add Secret" form: either the explicit "any host",
 * or a list of hosts — plus the text still in the box, and the problem last
 * found with it. `anyHost` is kept apart from `hosts` so that switching to "any
 * host" and back does not throw away the list.
 */
export interface AllowedHostsDraft {
  anyHost: boolean;
  hosts: string[];
  pending: string;
  problem: AllowedHostProblem | null;
}

/** A fresh draft: a specific list, prefilled with `initialHost` when one is known. */
export function newAllowedHostsDraft(initialHost?: string): AllowedHostsDraft {
  return { anyHost: false, hosts: initialHost ? [initialHost] : [], pending: "", problem: null };
}

/** Why a create's destinations cannot be sent yet. */
export type AllowedHostsDraftProblem = AllowedHostProblem | "missing";

/**
 * What a create sends as `allowedHosts`, or why it cannot be sent.
 *
 * Text still in the box counts — a host typed and not yet committed must not be
 * dropped by a click on Save — and is refused if it would not pass the backend.
 * Neither "any host" nor a single host is `missing`: the backend refuses a
 * create without the field, and an empty list would read as "anywhere".
 */
export function resolveAllowedHostsDraft(
  draft: AllowedHostsDraft,
): { allowedHosts: string[] } | { problem: AllowedHostsDraftProblem } {
  if (draft.anyHost) return { allowedHosts: [ALL_HOSTS] };
  const pending = draft.pending.trim();
  if (pending) {
    const problem = validateAllowedHost(pending);
    if (problem) return { problem };
  }
  const hosts = [...new Set([...draft.hosts, ...(pending ? [pending] : [])].map((h) => h.toLowerCase()))];
  return hosts.length > 0 ? { allowedHosts: hosts } : { problem: "missing" };
}

/**
 * True while a create has neither "any host" nor a single host — the state its
 * submit button stays disabled in. An invalid host in the box is not "missing":
 * the save reports it instead.
 */
export function allowedHostsMissing(draft: AllowedHostsDraft): boolean {
  return !draft.anyHost && draft.hosts.length === 0 && !draft.pending.trim();
}

/** The wildcard that grants a secret to every agent. */
export const ALL_AGENTS = "*";

/**
 * Whether a grant list leaves the secret open to every agent.
 *
 * Three shapes mean that and the backend treats all three alike: the wildcard,
 * an empty list, and an absent one. Wherever this gets decided by hand one of the
 * three is forgotten, and a secret then reads as narrow while behaving as open.
 */
export function grantsAllAgents(allowedAgents?: string[] | null): boolean {
  return (
    !allowedAgents ||
    allowedAgents.length === 0 ||
    allowedAgents.includes(ALL_AGENTS)
  );
}

/**
 * A deployed agent that references a secret and would not be on its new grant
 * list. While `eddi.vault.grant-enforcement=enforce` it is refused the secret
 * (the grant is checked whenever a secret is resolved): from its next
 * resolution on, on the node that stored the change, and on every other node
 * once that node has received the change's invalidation event, which is
 * asynchronous. Its next deployment is refused too.
 */
export interface AffectedAgent {
  agentId: string;
  agentVersion: number | null;
  environment: string;
}

/** The body a grant edit sends. Note the absence of a `value` field. */
export interface SecretGrantRequest {
  /** Required — never omitted, see `updateSecretGrant`. `["*"]` = every agent. */
  allowedAgents: string[];
  /** Omitted to leave the existing description alone. */
  description?: string;
  /** Omitted to leave the hosts alone; `[]` removes the restriction. */
  allowedHosts?: string[];
  /**
   * The grant the editor loaded. When present the backend applies the write
   * only if the stored grant is still that list, and answers 409 with the
   * current one otherwise (`GrantConflict`), instead of putting back an agent
   * someone revoked meanwhile.
   */
  expectedAllowedAgents?: string[];
  /**
   * The host list the editor loaded. Sent with `allowedHosts`, the backend writes
   * the hosts only if the stored list is still this one, and answers 409 with the
   * current list otherwise ({@link hostsConflictOf}), instead of putting back a
   * host someone removed meanwhile.
   */
  expectedAllowedHosts?: string[];
}

/** The body of the 409 a stale grant write is refused with. The agent list was not written. */
export interface GrantConflict {
  error: string;
  reference?: string;
  /** The grant as it is stored now. */
  allowedAgents: string[];
  /** The host list of the same request was written before the refusal. */
  hostsWritten: boolean;
  action?: string;
  /** The audit ledger did not take the entry of that host write. */
  warning?: string;
}

/** The current grant from a refused (409) grant write, or null for any other error. */
export function grantConflictOf(err: unknown): GrantConflict | null {
  if (!(err instanceof ApiClientError) || err.status !== 409) return null;
  const body = err.body as Partial<GrantConflict> | undefined;
  if (!body || !Array.isArray(body.allowedAgents)) return null;
  return {
    error: body.error ?? "",
    allowedAgents: body.allowedAgents,
    reference: body.reference,
    hostsWritten: body.hostsWritten === true,
    action: body.action,
    warning: body.warning,
  };
}

/** The stored host list from a host write refused (409) because the list moved, or null for any other error. */
export function hostsConflictOf(err: unknown): string[] | null {
  if (!(err instanceof ApiClientError) || err.status !== 409) return null;
  const body = err.body as { conflict?: string; allowedHosts?: unknown } | undefined;
  if (!body || body.conflict !== "allowedHosts" || !Array.isArray(body.allowedHosts)) return null;
  return body.allowedHosts as string[];
}

export interface SecretGrantResponse {
  reference: string;
  tenantId: string;
  keyName: string;
  dryRun: boolean;
  allowedAgents: string[];
  previousAllowedAgents: string[];
  grantsAllAgents: boolean;
  /** Omitted rather than null when unset — EDDI's REST mapper drops null fields. */
  description?: string;
  /** Echoed back unchanged — a grant edit is not a rotation. Omitted when null. */
  createdAt?: string;
  lastRotatedAt?: string;
  agentsLosingAccess: AffectedAgent[];
  /** The hosts after the edit. Omitted when the secret has no restriction. */
  allowedHosts?: string[];
  /**
   * False when the backend could not list every environment, so the list above may
   * be short. Absent on an older backend, which is why callers test `=== false`
   * rather than falsiness — an absent flag is not a failed scan.
   */
  agentsLosingAccessComplete?: boolean;
  /** Which node's deployments the list covers. */
  agentsLosingAccessScope?: string;
  /** Deployed agents lose access, or the audit ledger did not take the entry. */
  warning?: string;
}

/** Response of a per-tenant DEK rotation (safe, no restart). */
export interface RotateDekResponse {
  tenantId: string;
  /** Number of secrets re-encrypted with the freshly generated DEK. */
  secretsReEncrypted: number;
  message: string;
}

/** Response of a master-key (KEK) rotation. */
export interface RotateKekResponse {
  /** Number of tenant DEKs re-encrypted with the new master key. */
  deksReEncrypted: number;
  message: string;
}

/** Response of a destructive per-tenant vault reset. */
export interface ResetTenantResponse {
  tenantId: string;
  /** Number of secrets permanently deleted. */
  secretsDeleted: number;
  message: string;
}

export interface VaultHealth {
  status: "UP" | "DOWN";
  provider: string;
  available: boolean;
  /** Present when 503 — human-readable error title */
  error?: string;
  /** Present when 503 — why the vault is unavailable */
  reason?: string;
  /** Present when 503 — how to fix it */
  action?: string;
  /** Present when 503 — documentation URL */
  docs?: string;
  /**
   * The caller may not read vault health (401/403 — the endpoint is
   * `eddi-admin` only). Says nothing about the vault itself: it was reported as
   * "Vault unavailable" to every editor, which read as an outage.
   */
  forbidden?: boolean;
}

/* ─── API Functions ─── */

const BASE = "/secretstore/secrets";

/**
 * `/{tenantId}/{keyName}` with both segments percent-encoded.
 *
 * Both are free text typed into the Manager. Spliced in raw, a key called
 * `a/b` addressed `…/a/b` — a different resource — and one containing `?`
 * turned the rest of the name into a query string, so the PUT or DELETE landed
 * on something the operator never named. `updateSecretGrant` already encoded
 * its segments; the raw `fetch` calls here did not.
 */
function secretPath(tenantId: string, keyName?: string): string {
  const tenant = `${BASE}/${nameSeg(tenantId)}`;
  return keyName === undefined ? tenant : `${tenant}/${nameSeg(keyName)}`;
}

/**
 * Stable code for "the backend has no secret provider configured".
 *
 * The API layer cannot call `t()` — it has no React context — so it raises a
 * code and the UI translates it. Before this, seven copies of one English
 * sentence were thrown straight at the user from here, which in an app that
 * ships eleven locales meant the vault always failed in English.
 */
export const VAULT_NOT_CONFIGURED = "VAULT_NOT_CONFIGURED";

/** An error carrying a translatable code alongside its fallback message. */
export class SecretsError extends Error {
  constructor(
    message: string,
    readonly code?: string,
    readonly status?: number,
  ) {
    super(message);
    this.name = "SecretsError";
  }
}

/**
 * Turn a non-OK vault response into a thrown `SecretsError`.
 *
 * Every call in this module needs the identical four steps — special-case 503,
 * otherwise read the body's `error` field, otherwise fall back to the status.
 * They were copy-pasted seven times; one of the copies is how a past bug
 * swallowed vault failures into an empty state.
 *
 * @param action verb for the fallback message, e.g. "list secrets"
 */
async function throwVaultError(res: Response, action: string): Promise<never> {
  if (res.status === 503) {
    throw new SecretsError(
      "Secrets vault is not configured. Set up a secret provider on the server.",
      VAULT_NOT_CONFIGURED,
      503,
    );
  }
  const body = await res.json().catch(() => ({}) as { error?: string });
  throw new SecretsError(
    body.error || `Failed to ${action} (HTTP ${res.status})`,
    undefined,
    res.status,
  );
}

/** List all secrets for a given tenant. */
export async function listSecrets(
  tenantId: string,
): Promise<SecretMetadata[]> {
  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}${secretPath(tenantId)}`,
    { headers: api.getAuthHeader() },
  );
  // Throw on non-OK so callers can distinguish a real failure (500/503/403)
  // from a genuinely empty vault ([]). Swallowing errors here made every
  // backend failure render as the misleading "No secrets found" empty state.
  if (!res.ok) {
    await throwVaultError(res, "list secrets");
  }
  return res.json();
}

/**
 * Whether an agent author can use a key as it is (`SecretKeyView.State`):
 * `AGENT_NOT_GRANTED` and `NO_HOST_LIMIT` both need an administrator first.
 */
export type SecretKeyState = "AVAILABLE" | "AGENT_NOT_GRANTED" | "NO_HOST_LIMIT";

/** One vault key as an agent author sees it: no agents, no hosts, no value. */
export interface SecretKeyView {
  keyName: string;
  state: SecretKeyState;
  /** Only on an `AVAILABLE` key. */
  description?: string | null;
}

export interface SecretKeyListing {
  keys: SecretKeyView[];
  /** Keys may exist that are not listed, so an unlisted key is not a missing one. */
  incomplete: boolean;
  /** Members can store keys of their own on the Workspaces page. */
  workspacesEnforced?: boolean;
}

/**
 * What a key is wanted for; each use has its own checks on the server.
 *
 * - `agent`: the agent must be granted, and the hosts limited
 * - `knowledge-base`: runs outside an agent, so the key must be open to all
 * - `channel`: agent grants do not apply
 * - `signing`: the same, and the secret is never sent anywhere
 */
export type SecretKeyUsage = "agent" | "knowledge-base" | "channel" | "signing";

/**
 * The key names of the shared vault, for whoever builds agents (admin and editor).
 * With `agentId`, a key granted to that agent counts as available.
 */
export async function listSecretKeys(agentId?: string, usage: SecretKeyUsage = "agent"): Promise<SecretKeyListing | null> {
  const query = new URLSearchParams({ usage });
  if (agentId) query.set("agentId", agentId);
  const res = await api.authorizedFetch(`${api.getBaseUrl()}/secretstore/keys?${query}`, {
    headers: api.getAuthHeader(),
  });
  // A refusal is an answer, not a failed load: as data it replaces the names
  // fetched before, and a later failed refresh cannot bring them back.
  if (res.status === 403) return null;
  if (!res.ok) {
    await throwVaultError(res, "list vault keys");
  }
  return res.json();
}

/** Store (create or update) a secret. */
export async function storeSecret(
  tenantId: string,
  keyName: string,
  value: string,
  description?: string,
  allowedAgents?: string[],
  /** Required on a create (see `SecretStoreRequest`); omitted on a rotation, which keeps the stored list. */
  allowedHosts?: string[],
): Promise<SecretStoreResponse> {
  const body: SecretStoreRequest = { value };
  if (description) body.description = description;
  if (allowedAgents) body.allowedAgents = allowedAgents;
  if (allowedHosts) body.allowedHosts = allowedHosts;

  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}${secretPath(tenantId, keyName)}`,
    {
      method: "PUT",
      headers: { "Content-Type": "application/json", ...api.getAuthHeader() },
      body: JSON.stringify(body),
    },
  );
  if (!res.ok) {
    await throwVaultError(res, "store secret");
  }
  return res.json();
}

/**
 * Change which agents may use a secret, without re-supplying its value.
 *
 * `PUT /{tenantId}/{keyName}/grant`. Distinct from `storeSecret` in the one way
 * that matters: it carries no value, so it cannot be the reason a secret gets
 * overwritten or blanked. It is also the only way to widen a grant at all once a
 * key is vaulted, because the plaintext `storeSecret` insists on is by then gone.
 *
 * `allowedAgents` is always sent, even when it is `["*"]`. The backend rejects an
 * omitted list rather than defaulting it, precisely so a dropped field cannot
 * open a narrowed secret to everything.
 *
 * @param dryRun writes nothing and returns what the change *would* do — this is
 *   what feeds the "these deployed agents lose access" warning before the
 *   operator commits rather than after.
 */
export async function updateSecretGrant(args: {
  tenantId: string;
  keyName: string;
  allowedAgents: string[];
  description?: string;
  /** Undefined keeps the stored list; `[]` removes the restriction. */
  allowedHosts?: string[];
  /** The grant the editor loaded: a write is then refused (409) if it changed meanwhile. */
  expectedAllowedAgents?: string[];
  /** The host list the editor loaded: the host write is then refused (409) if it changed meanwhile. */
  expectedAllowedHosts?: string[];
  dryRun?: boolean;
}): Promise<SecretGrantResponse> {
  const body: SecretGrantRequest = { allowedAgents: args.allowedAgents };
  if (args.allowedHosts !== undefined) body.allowedHosts = args.allowedHosts;
  if (args.expectedAllowedAgents !== undefined) body.expectedAllowedAgents = args.expectedAllowedAgents;
  if (args.allowedHosts !== undefined && args.expectedAllowedHosts !== undefined) body.expectedAllowedHosts = args.expectedAllowedHosts;
  // Undefined means "keep the existing description"; an empty string clears it,
  // so `!== undefined` rather than a truthiness check.
  if (args.description !== undefined) body.description = args.description;

  // Through ApiClient rather than the raw `fetch` the rest of this module still
  // uses (AGENTS.md names that as debt): it attaches auth, and turns the backend's
  // `{"error": …}` body into the error message with the status kept.
  const query = args.dryRun ? "?dryRun=true" : "";
  return api.put<SecretGrantResponse>(`${secretPath(args.tenantId, args.keyName)}/grant${query}`, body);
}

/** The answer of the append-one-agent grant call: the `PUT …/grant` shape plus whether anything changed. */
export interface SecretGrantAppendResponse extends SecretGrantResponse {
  /** False when the agent was already on the grant, or the secret already grants every agent. */
  changed: boolean;
}

/**
 * Add ONE agent to a secret's grant — `POST /{tenantId}/{keyName}/grant/agents/{agentId}`.
 *
 * Distinct from {@link updateSecretGrant} in the way that matters for a deploy
 * flow: it never replaces the list, so it cannot drop an agent someone else
 * added a moment ago (the backend appends with a compare-and-set and retries),
 * and it never touches a secret that already grants every agent. Idempotent.
 * `eddi-admin` only, like every grant change.
 *
 * @param dryRun writes nothing and answers what the append would do — the
 *   Manager runs it first so `agentsLosingAccess` (empty for an append, by
 *   construction) is seen before anything is written.
 */
export function grantAgentToSecret(
  tenantId: string,
  keyName: string,
  agentId: string,
  options?: { dryRun?: boolean },
): Promise<SecretGrantAppendResponse> {
  const query = options?.dryRun ? "?dryRun=true" : "";
  return api.post<SecretGrantAppendResponse>(
    `${secretPath(tenantId, keyName)}/grant/agents/${seg(agentId)}${query}`,
  );
}

/** Delete a secret from the vault. */
export async function deleteSecret(
  tenantId: string,
  keyName: string,
): Promise<void> {
  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}${secretPath(tenantId, keyName)}`,
    { method: "DELETE", headers: api.getAuthHeader() },
  );
  if (!res.ok && res.status !== 204) {
    await throwVaultError(res, "delete secret");
  }
}

/** Get vault health status. Parses the body on both 200 and 503. */
export async function getVaultHealth(): Promise<VaultHealth> {
  try {
    const res = await api.authorizedFetch(`${api.getBaseUrl()}${BASE}/health`, {
      headers: api.getAuthHeader(),
    });
    if (res.status === 401 || res.status === 403) {
      return { status: "DOWN", provider: "unknown", available: false, forbidden: true };
    }
    const data = await res.json();
    if (res.status === 503) {
      // Backend returns { error, reason, action, docs } on 503
      return {
        status: "DOWN",
        provider: data.provider ?? "unknown",
        available: false,
        error: data.error,
        reason: data.reason,
        action: data.action,
        docs: data.docs,
      };
    }
    return data;
  } catch {
    return { status: "DOWN", provider: "unknown", available: false };
  }
}

/**
 * Replace a secret's value, keeping who may use it.
 *
 * There is no rotate endpoint: EDDI rotates by storing a new value under the
 * same key (`lastRotatedAt` moves on any PUT to an existing key). The grant and
 * the description are deliberately NOT sent: the backend this Manager is bundled
 * with keeps both when they are omitted (`VaultSecretProvider.store`, both
 * persistence stores). Restating a grant read earlier is last-writer-wins — if
 * another admin narrowed it in between, the PUT would put the older, broader
 * list back and re-open the revoked agent.
 */
export async function rotateSecret(
  tenantId: string,
  keyName: string,
  newValue: string,
): Promise<SecretStoreResponse> {
  return storeSecret(tenantId, keyName, newValue);
}

/**
 * Stable code for "this key is already in the vault" on a create.
 *
 * The store endpoint is an upsert with no create-only mode, so "Add Secret"
 * typed over an existing name replaced a live credential — and, on an older
 * backend, reset its grant to every agent — behind a green toast.
 */
export const SECRET_EXISTS = "SECRET_EXISTS";

/**
 * Stable code for a rotation whose key is no longer in the vault. Rotation is
 * a PUT, and a PUT creates: rotating a key someone deleted in the meantime
 * would bring it back open to every agent.
 */
export const SECRET_NOT_FOUND = "SECRET_NOT_FOUND";

/**
 * The key's current metadata, read fresh, or null when it does not exist.
 *
 * `GET /{tenantId}/{keyName}` — an exact lookup of one key's metadata (never
 * its value), cheaper than listing the tenant. A 404 means "no such key"; every
 * other failure is raised, because "could not check" must not read as "free to
 * create".
 */
export async function findSecret(
  tenantId: string,
  keyName: string,
): Promise<SecretMetadata | null> {
  try {
    return await api.get<SecretMetadata>(secretPath(tenantId, keyName));
  } catch (err) {
    if (err instanceof ApiClientError && err.status === 404) return null;
    if (err instanceof ApiClientError && err.status === 503) {
      throw new SecretsError(
        "Secrets vault is not configured. Set up a secret provider on the server.",
        VAULT_NOT_CONFIGURED,
        503,
      );
    }
    throw err;
  }
}

/* ─── Key lifecycle (crypto-key operations) ─── */

/**
 * Confirm a secret's grant, for a secret the listing marks `grantUnverified`.
 * Maps to `POST /{tenantId}/{keyName}/grant/accept`.
 *
 * `shown` is what the administrator was looking at. The backend confirms only
 * if the stored lists still mean the same; when they changed meanwhile it
 * confirms nothing and this resolves `"changed"`, so the caller reloads the row
 * instead of approving lists nobody saw.
 */
export async function acceptStoredGrant(
  tenantId: string,
  keyName: string,
  shown: { allowedAgents: string[]; allowedHosts: string[] },
): Promise<"accepted" | "changed"> {
  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}${secretPath(tenantId, keyName)}/grant/accept`,
    {
      method: "POST",
      headers: { ...api.getAuthHeader(), "Content-Type": "application/json" },
      body: JSON.stringify(shown),
    },
  );
  if (res.status === 409) {
    // Two different refusals share the status. Only "the lists are no longer the
    // ones shown" asks for another look; anything else (the vault cannot confirm
    // any grant right now) carries its own instruction and is shown as it is.
    const body = (await res.clone().json().catch(() => ({}))) as { conflict?: string };
    if (body.conflict === "grantChanged") {
      return "changed";
    }
  }
  if (!res.ok) {
    await throwVaultError(res, "confirm the grant");
  }
  return "accepted";
}

/**
 * Rotate the Data Encryption Key (DEK) for a tenant.
 * SAFE: no restart required — re-encrypts all of the tenant's secrets with a
 * freshly generated DEK. Maps to `POST /{tenantId}/rotate-dek`.
 */
export async function rotateDek(tenantId: string): Promise<RotateDekResponse> {
  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}${secretPath(tenantId)}/rotate-dek`,
    { method: "POST", headers: api.getAuthHeader() },
  );
  if (!res.ok) {
    await throwVaultError(res, "rotate DEK");
  }
  return res.json();
}

/**
 * Rotate the master key (KEK). Re-encrypts every tenant DEK with the new master
 * key. Maps to `POST /admin/rotate-kek` with body `{ oldMasterKey, newMasterKey }`.
 *
 * WARNING: both keys are transmitted in the request body — only call over TLS.
 * After success, update `EDDI_VAULT_MASTER_KEY` to the new value and restart.
 */
export async function rotateKek(args: {
  oldKey: string;
  newKey: string;
}): Promise<RotateKekResponse> {
  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}${BASE}/admin/rotate-kek`,
    {
      method: "POST",
      headers: { "Content-Type": "application/json", ...api.getAuthHeader() },
      body: JSON.stringify({
        oldMasterKey: args.oldKey,
        newMasterKey: args.newKey,
      }),
    },
  );
  if (!res.ok) {
    await throwVaultError(res, "rotate master key");
  }
  return res.json();
}

/**
 * Reset the vault for a tenant. DESTRUCTIVE: permanently deletes ALL secrets and
 * the DEK for the tenant so the vault can start fresh with the current master
 * key. Maps to `POST /{tenantId}/reset`. Use this as the recovery step after a
 * lost or changed master key.
 */
export async function resetTenant(
  tenantId: string,
): Promise<ResetTenantResponse> {
  const res = await api.authorizedFetch(
    // confirm=true: the backend refuses a reset without it (the dialog that
    // calls this has already made the admin type the tenant id).
    `${api.getBaseUrl()}${secretPath(tenantId)}/reset?confirm=true`,
    { method: "POST", headers: api.getAuthHeader() },
  );
  if (!res.ok) {
    await throwVaultError(res, "reset vault");
  }
  return res.json();
}
