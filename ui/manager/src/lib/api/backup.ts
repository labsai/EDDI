import { api, SPACE_HEADER } from "@eddi/app-kit/lib/api-client";
import { seg } from "@eddi/app-kit/lib/api/path-segment";

// ==================== Export Types ====================

export interface ExportableResource {
  resourceId: string;
  resourceVersion: number | null;
  resourceType: string;
  name: string | null;
  parentWorkflowId: string | null;
  workflowIndex: number;
  required: boolean;
}

export interface ExportPreview {
  agentId: string;
  agentName: string;
  agentVersion: number;
  resources: ExportableResource[];
}

// ==================== Import/Sync Types ====================

/**
 * - `CONFLICT` — changed on this instance since the last sync wrote it, and on
 *   the source too. Written only when named in `selectedResources`.
 * - `REMOVE` — the target has it and the source no longer does (a workflow step,
 *   or a whole workflow). Its `sourceId` is the target's own id.
 */
export type DiffAction = "CREATE" | "UPDATE" | "SKIP" | "CONFLICT" | "REMOVE";
export type MatchStrategy = "position" | "type" | "name" | "originId" | null;

export interface ResourceDiff {
  sourceId: string;
  resourceType: string;
  name: string | null;
  action: DiffAction;
  targetId: string | null;
  targetVersion: number | null;
  matchStrategy: MatchStrategy;
  sourceContent: string | null;
  targetContent: string | null;
  workflowIndex: number;
}

/**
 * The agent's open conversations of one compatibility generation (counted, never
 * loaded). Grouped by generation rather than by deployed version: a conversation
 * follows the newest ready version of its OWN generation, whatever version it last
 * ran on, so many idle ones are stored on versions that are no longer deployed.
 */
export interface PromotionGenerationCount {
  /** `null` for conversations that predate compatibility generations. */
  generation: number | null;
  activeConversations: number;
  /** Whether those conversations would follow the new version if it is declared compatible. */
  followsIfCompatible: boolean;
}

/**
 * What writing the next version of the target agent does to the conversations
 * running on it. It answers for BOTH declarations, because the operator makes
 * the compatible/breaking choice after reading it: a breaking version pins every
 * running conversation, a compatible one lets those on the same generation
 * follow.
 */
export interface PromotionImpact {
  currentVersion: number | null;
  /** `null` when the current version predates compatibility generations. */
  currentGeneration: number | null;
  generationIfCompatible: number;
  generationIfBreaking: number;
  /** True when `currentGeneration` is null: even a compatible save starts a new chain. */
  startsNewChain: boolean;
  activeConversations: number;
  followingIfCompatible: number;
  /** Newest generation first, conversations without one last. */
  generations: PromotionGenerationCount[];
}

export interface ImportPreview {
  sourceAgentId: string | null;
  sourceAgentName: string | null;
  targetAgentId: string | null;
  targetAgentName: string | null;
  resources: ResourceDiff[];
  /**
   * Why this row could not be previewed, or null/absent when it could.
   *
   * A batch preview answers 200 even when a mapping failed — one unreachable
   * source must not discard the rows that did work — so the failure travels in
   * the row. A caller that ignores it renders an empty `resources` list as
   * "nothing to promote", which is what an unreachable staging instance looked
   * like in the Manager.
   */
  error?: string | null;
  /**
   * What the operator should know before approving that is not a failure — e.g.
   * two source snippets sharing a name, of which only one travels.
   */
  warnings?: string[];
  /**
   * What the write would do to the target's running conversations. Absent when
   * there is no existing target, nothing would be written, or the caller may not
   * see conversation counts.
   */
  conversationImpact?: PromotionImpact | null;
}

// ==================== Sync Types ====================

export interface SyncMapping {
  sourceAgentId: string;
  sourceAgentVersion: number | null;
  /**
   * The local agent to upgrade. Null: the backend looks for the agent an earlier
   * sync promoted from this source (by its originId) and creates one only when
   * there is none — unless `createNew` is set.
   */
  targetAgentId: string | null;
  /** Create a new agent even when one was promoted from this source before. */
  createNew?: boolean;
}

export interface SyncRequest {
  sourceAgentId: string;
  sourceAgentVersion: number | null;
  targetAgentId: string | null;
  /** Null syncs everything. An empty list is refused (400) — it names nothing. */
  selectedResources: string[] | null;
  workflowOrder: string[] | null;
  createNew?: boolean;
  /**
   * Declare the agent version this writes compatible with the one it replaces, so
   * running conversations follow it. Unset means breaking — the safe default. No
   * effect when a new agent is created.
   */
  compatible?: boolean;
}

export interface DocumentDescriptor {
  resource: string;
  name: string | null;
  description: string | null;
  lastModifiedOn: string;
}

// ==================== Upgrade / sync outcomes ====================

/** One resource an upgrade could not process. */
export interface ResourceFailure {
  sourceId: string;
  resourceType: string;
  name: string | null;
  reason: string;
}

/**
 * What an upgrade or sync actually did.
 *
 * `hasFailures` and `wroteAnything` exist on EDDI's record as derived methods
 * but are NOT on the wire — Jackson serialises a record's components, and
 * neither is one — so they are computed here from the fields that are.
 */
export interface UpgradeResult {
  agentUri: string | null;
  agentUpdated: boolean;
  updated: number;
  created: number;
  skipped: number;
  failures: ResourceFailure[];
  /**
   * Whether the agent version this run wrote was declared compatible. Absent or
   * null when no agent version was written (older backends omit it).
   */
  compatible?: boolean | null;
  /** The compatibility generation the written agent version carries, when known. */
  compatibilityGeneration?: number | null;
  /**
   * What the run wrote differently from the source, and why — for example
   * `signInterAgentMessages` turned off because this instance holds no usable
   * signing key for the agent. Not failures: everything listed was written.
   * Absent when there is nothing to say (and on older backends).
   */
  warnings?: string[];
}

/**
 * How an upgrade or sync ended.
 *
 * EDDI answers three different 2xx codes here and says so in its own javadoc:
 * "All three are 2xx, so a client must branch on the status code rather than on
 * response.ok." Before this existed the Manager read only the `Location`
 * header, so a half-applied sync, a clean one and a no-op were indistinguishable.
 */
export type SyncOutcome = "wrote" | "identical" | "partial";

export interface SyncExecution {
  outcome: SyncOutcome;
  result: UpgradeResult | null;
  /** The `Location` header, kept because callers used to read only this. */
  location: string;
}

/** One agent's outcome inside a batch sync. */
export interface BatchSyncResult {
  sourceAgentId: string;
  targetAgentId: string | null;
  /** What the upgrade did, or null when it could not run at all. */
  result: UpgradeResult | null;
  /** Why it could not run, or null on success. */
  error: string | null;
}

export interface BatchSyncExecution {
  /** True when at least one mapping failed — HTTP 207, or 500 when all did. */
  partial: boolean;
  results: BatchSyncResult[];
}

/** Whether an upgrade left any resource unprocessed. */
export function hasFailures(result: UpgradeResult | null | undefined): boolean {
  return (result?.failures?.length ?? 0) > 0;
}

/**
 * Read the outcome from the status, which is the only place it is stated.
 *
 * 201 wrote something, 200 means source and target were already identical (no
 * agent version was burned), 207 means some resources failed. The body is
 * consulted only as a fallback for a backend that predates the split.
 */
function outcomeOf(status: number, result: UpgradeResult | null): SyncOutcome {
  if (status === 207 || hasFailures(result)) return "partial";
  if (status === 200) return "identical";
  return "wrote";
}

/** Parse a JSON body, tolerating an empty or non-JSON one. */
async function readJson<T>(response: Response): Promise<T | null> {
  const text = await response.text();
  if (!text) return null;
  try {
    return JSON.parse(text) as T;
  } catch {
    return null;
  }
}

/**
 * An error carrying what the server actually said.
 *
 * `res.statusText` alone is the reason a rejected sync source URL reached the
 * operator as "Failed to list remote agents: Bad Request". The backend's message
 * for that names the exact setting to change; throwing the status text threw the
 * only actionable part of the answer away.
 */
async function failureOf(response: Response, what: string): Promise<Error> {
  const detail = await readErrorDetail(response);
  return new Error(detail ? `${what}: ${detail}` : `${what}: ${response.statusText}`);
}

/**
 * The server's explanation, from whichever shape it came in.
 *
 * Quarkus answers a mapped exception as JSON ({@code {"error": ...}}), an
 * unmapped one as its own text page, and a reverse proxy may answer with HTML.
 * Only a short, plain message is used — an HTML error page is not shown to the
 * operator as if it were one.
 */
async function readErrorDetail(response: Response): Promise<string | null> {
  let text: string;
  try {
    text = await response.text();
  } catch {
    return null;
  }
  return detailOf(text);
}

/**
 * A JSON body that must be a list, parsed from text already read.
 *
 * These calls bypass `ApiClient` because they send `application/zip` and custom
 * sync headers, so they also miss its guard against a non-JSON 2xx. A reverse
 * proxy answering 200 with an HTML page is the realistic case, and without this
 * tolerance the batch summary died on `results.some is not a function` — an
 * unhandled TypeError in place of an error the caller could report.
 */
function parseJsonArray<T>(body: string): T[] | null {
  if (!body) return null;
  try {
    const parsed = JSON.parse(body) as unknown;
    return Array.isArray(parsed) ? (parsed as T[]) : null;
  } catch {
    return null;
  }
}

/**
 * The server's explanation inside a body already read, or null when the body
 * carries none worth showing.
 */
function detailOf(text: string): string | null {
  if (!text) return null;

  try {
    const parsed = JSON.parse(text) as Record<string, unknown>;
    for (const key of ["error", "message", "detail", "errorMessage"]) {
      const value = parsed?.[key];
      if (typeof value === "string" && value.trim()) return value.trim();
    }
  } catch {
    // Not JSON — fall through to the plain-text check below.
  }

  const trimmed = text.trim();
  // An HTML error page is not a message; a long plain one is, so it is cut rather
  // than dropped — dropping it left the operator with the status text alone.
  if (!trimmed || trimmed.startsWith("<")) return null;
  return trimmed.length > 500 ? `${trimmed.slice(0, 500)}…` : trimmed;
}

/**
 * Parse an EDDI resource URI into its id and version.
 *
 * Accepted formats:
 *   - `eddi://ai.labs.agent/agentstore/agents/abc123?version=3`
 *   - `/agentstore/agents/abc123?version=3` (Location header path)
 *   - `simple-id` (bare string fallback)
 */
export function parseResourceUri(resource: string): { id: string; version: number | null } {
  try {
    const normalised = resource.startsWith("eddi://")
      ? resource.replace("eddi://", "http://")
      : resource;
    // Use a dummy base so relative paths parse correctly
    const url = new URL(normalised, "http://dummy");
    const parts = url.pathname.split("/").filter(Boolean);
    const id = parts[parts.length - 1] || resource;
    const versionStr = url.searchParams.get("version");
    const parsedVersion = versionStr ? parseInt(versionStr, 10) : NaN;
    const version = Number.isFinite(parsedVersion) ? parsedVersion : null;
    return { id, version };
  } catch {
    // Fallback for completely unparseable strings
    const parts = resource.split("/");
    return { id: parts[parts.length - 1] || resource, version: null };
  }
}

/**
 * Build auth headers for cross-instance sync.
 * Merges the local auth token (if set via Keycloak) with the optional
 * X-Source-Authorization header used for authenticating with the remote instance.
 *
 * Also names the space the caller is working in (`importSpaceHeader`): the sync
 * preview and execute decide which copy a merge updates by what the importer may
 * edit IN the target space, so they must address the same space an import does.
 */
function mergedHeaders(sourceAuth?: string): Record<string, string> {
  return {
    ...api.getAuthHeader(),
    ...importSpaceHeader(),
    ...(sourceAuth ? { "X-Source-Authorization": sourceAuth } : {}),
  };
}

// ==================== Existing Export Functions ==

/**
 * Step 2: Download the zip file at the given path.
 * GET /backup/export/{filename}
 *
 * The path comes from a response header, which may hold an absolute URL. The
 * request carries the signed-in user's token, so any other origin is refused.
 */
export async function downloadAgentZip(downloadPath: string): Promise<void> {
  const url = new URL(downloadPath, window.location.origin);
  if (url.origin !== window.location.origin) {
    throw new Error(`Download refused: the export points to another server (${url.origin}).`);
  }

  const res = await api.authorizedFetch(url.href);
  if (!res.ok) {
    throw new Error(`Download failed: ${res.statusText}`);
  }

  const blob = await res.blob();
  const filename = url.pathname.split("/").pop() || "agent-export.zip";

  // Trigger browser download
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(a.href);
}

// ==================== Existing Import Functions ====================

/**
 * The space an import writes into — the one the user is looking at, as for
 * every other create (`ApiClient` adds the same header to `…store/` POSTs).
 *
 * These calls bypass `ApiClient` for their zip body, so they never sent it, and
 * an import always landed in the caller's default space whatever the switcher
 * said. Since EDDI 6.6 that matters beyond placement: with workspaces enforced
 * a merge (and its preview) only matches resources the importer may edit IN the
 * space being imported into, so the space decides which copy a merge updates.
 * Empty when no space is selected or workspaces are off — `useSpaces` only ever
 * sets a space the server confirmed the caller is in.
 */
export function importSpaceHeader(): Record<string, string> {
  const space = api.getCreateSpace();
  return space ? { [SPACE_HEADER]: space } : {};
}

/**
 * `X-Agent-Signing-Turned-Off`: the import wrote `signInterAgentMessages` off,
 * and why. A created agent has no signing key yet, and a merged one may have
 * none this instance holds, so an archive with signing on lands with it off.
 * The header is the only place the import says so.
 */
function signingTurnedOffOf(res: Response): string | null {
  return res.headers.get("X-Agent-Signing-Turned-Off") || null;
}

/**
 * The findings a successful import answers with: what it dropped, and what it
 * wrote although it cannot work as it stands (an unknown LLM provider, a
 * parameter out of range, a missing secret). The 201 then carries
 * `X-Import-Warnings` and a JSON body `{resourceUri, warnings, dropped}`; an
 * import without findings has no body. Empty when there are none or the body
 * cannot be read: the import itself succeeded either way.
 */
async function importWarningsOf(res: Response): Promise<string[]> {
  const declared = res.headers.get("X-Import-Warnings") !== null;
  if (!declared && !(res.headers.get("Content-Type") ?? "").includes("application/json")) return [];
  try {
    const body: unknown = await res.json();
    const warnings = (body as { warnings?: unknown } | null)?.warnings;
    return Array.isArray(warnings) ? warnings.filter((w): w is string => typeof w === "string") : [];
  } catch {
    return [];
  }
}

/** What a create import wrote. */
export interface ImportResult {
  /** The `Location` of the newly created agent. */
  location: string;
  /** Why signing was turned off for it, or null when it was not. */
  signingTurnedOff: string | null;
  /** The import's findings (see `importWarningsOf`); empty when none. */
  warnings: string[];
}

/**
 * Import a agent from a zip file (create new — default strategy).
 * POST /backup/import with Content-Type: application/zip
 */
export async function importAgent(file: File): Promise<ImportResult> {
  const res = await fetch(`${api.getBaseUrl()}/backup/import`, {
    method: "POST",
    headers: { "Content-Type": "application/zip", ...api.getAuthHeader(), ...importSpaceHeader() },
    body: file,
  });

  if (!res.ok) {
    throw await failureOf(res, "Import failed");
  }

  return {
    location: res.headers.get("Location") || "",
    signingTurnedOff: signingTurnedOffOf(res),
    warnings: await importWarningsOf(res),
  };
}

/**
 * Preview what a merge import would do — does NOT modify data.
 * POST /backup/import/preview
 */
export async function previewImport(file: File): Promise<ImportPreview> {
  const res = await fetch(`${api.getBaseUrl()}/backup/import/preview`, {
    method: "POST",
    headers: { "Content-Type": "application/zip", ...api.getAuthHeader(), ...importSpaceHeader() },
    body: file,
  });

  if (!res.ok) {
    throw await failureOf(res, "Preview failed");
  }

  return res.json();
}

/**
 * Import a agent with merge strategy.
 * POST /backup/import?strategy=merge&selectedResources=...
 */
export interface MergeImportResult {
  location: string;
  /**
   * How many of the archive's schedules `selectedResources` left out.
   *
   * Absent — null here — when it left out none, which is every import that does
   * not filter. `selectedResources` is one flat list over every preview row, so
   * naming extension ids only silently drops every schedule in the archive;
   * this header is the only thing that says so.
   */
  schedulesSkipped: number | null;
  /** Why signing was turned off for the merged agent, or null when it was not. */
  signingTurnedOff: string | null;
  /** The import's findings (see `importWarningsOf`); empty when none. */
  warnings: string[];
}

export async function importAgentMerge(
  file: File,
  selectedSourceIds?: string[],
  compatible = false
): Promise<MergeImportResult> {
  const params = new URLSearchParams({ strategy: "merge" });
  if (compatible) params.set("compatible", "true");
  if (selectedSourceIds && selectedSourceIds.length > 0) {
    params.set("selectedResources", selectedSourceIds.join(","));
  }

  const res = await fetch(`${api.getBaseUrl()}/backup/import?${params}`, {
    method: "POST",
    headers: { "Content-Type": "application/zip", ...api.getAuthHeader(), ...importSpaceHeader() },
    body: file,
  });

  if (!res.ok) {
    throw await failureOf(res, "Merge import failed");
  }

  const raw = res.headers.get("X-Schedules-Skipped");
  const parsed = raw === null ? Number.NaN : Number(raw);
  return {
    location: res.headers.get("Location") || "",
    schedulesSkipped:
      Number.isInteger(parsed) && parsed > 0 ? parsed : null,
    signingTurnedOff: signingTurnedOffOf(res),
    warnings: await importWarningsOf(res),
  };
}

// ==================== Selective Export ====================

/**
 * Preview exportable resources for an agent.
 * POST /backup/export/{agentId}/preview?agentVersion={version}
 */
export async function previewExport(
  agentId: string,
  version = 1
): Promise<ExportPreview> {
  return api.post<ExportPreview>(
    `/backup/export/${seg(agentId)}/preview?agentVersion=${version}`
  );
}

/**
 * Which rows an export should carry, when the caller is filtering.
 *
 * Three separate lists rather than one, because EDDI reads them with three
 * different rules and conflating them loses data in two directions:
 *
 * - `resources` — extension resource ids. A BLANK value is a full export, so
 *   the parameter is omitted rather than sent empty when nothing is selected.
 * - `snippets` and `schedules` — newer than `selectedResources`, and inverted:
 *   OMIT the parameter and every referenced snippet / every schedule of the
 *   agent is exported; pass it, *even empty*, and only the listed ids are. So
 *   `[]` and `undefined` mean opposite things here, which is why they are
 *   `string[] | undefined` and not defaulted.
 */
export interface ExportSelection {
  resources?: string[];
  snippets?: string[];
  schedules?: string[];
}

/**
 * Export agent with selected resources only.
 * POST /backup/export/{agentId}?agentVersion={version}&selectedResources=id1,id2
 */
export async function exportAgentSelective(
  agentId: string,
  version: number,
  selectedResourceIds: string[],
  selection: Omit<ExportSelection, "resources"> = {}
): Promise<void> {
  const params = new URLSearchParams({ agentVersion: String(version) });
  if (selectedResourceIds.length > 0) {
    params.set("selectedResources", selectedResourceIds.join(","));
  }
  // `!== undefined`, not truthiness: an empty list is a meaningful value here
  // ("export none of these"), and dropping it would export all of them.
  if (selection.snippets !== undefined) {
    params.set("selectedSnippets", selection.snippets.join(","));
  }
  if (selection.schedules !== undefined) {
    params.set("selectedSchedules", selection.schedules.join(","));
  }
  const res = await api.authorizedFetch(
    `${api.getBaseUrl()}/backup/export/${seg(agentId)}?${params}`,
    { method: "POST" }
  );
  if (!res.ok) throw new Error(`Export failed: ${res.statusText}`);
  const location = res.headers.get("Location");
  if (location) await downloadAgentZip(location);
}

// ==================== Upgrade Import ====================

/**
 * Preview upgrade import with structural matching against a target agent.
 * POST /backup/import/preview?targetAgentId={targetAgentId}
 */
export async function previewUpgrade(
  file: File,
  targetAgentId: string
): Promise<ImportPreview> {
  const params = new URLSearchParams({ targetAgentId });
  const res = await fetch(`${api.getBaseUrl()}/backup/import/preview?${params}`, {
    method: "POST",
    headers: { "Content-Type": "application/zip", ...api.getAuthHeader(), ...importSpaceHeader() },
    body: file,
  });
  if (!res.ok) throw await failureOf(res, "Upgrade preview failed");
  return res.json();
}

/**
 * Execute upgrade import.
 * POST /backup/import?strategy=upgrade&targetAgentId=...
 */
export async function importAgentUpgrade(
  file: File,
  targetAgentId: string,
  selectedSourceIds?: string[],
  workflowOrder?: string[],
  compatible = false
): Promise<SyncExecution> {
  const params = new URLSearchParams({ strategy: "upgrade", targetAgentId });
  // Sent only when ticked: breaking is the default, on the server as well.
  if (compatible) params.set("compatible", "true");
  if (selectedSourceIds?.length) {
    params.set("selectedResources", selectedSourceIds.join(","));
  }
  if (workflowOrder?.length) {
    params.set("workflowOrder", workflowOrder.join(","));
  }

  const res = await fetch(`${api.getBaseUrl()}/backup/import?${params}`, {
    method: "POST",
    headers: { "Content-Type": "application/zip", ...api.getAuthHeader(), ...importSpaceHeader() },
    body: file,
  });
  if (!res.ok) throw await failureOf(res, "Upgrade import failed");
  const result = await readJson<UpgradeResult>(res);
  return {
    outcome: outcomeOf(res.status, result),
    result,
    location: res.headers.get("Location") || "",
  };
}

// ==================== Live Sync ====================

/**
 * List agents from a remote EDDI instance.
 * GET /backup/import/sync/agents?sourceUrl=...
 */
export async function listRemoteAgents(
  sourceUrl: string,
  sourceAuth: string
): Promise<DocumentDescriptor[]> {
  const params = new URLSearchParams({ sourceUrl });
  const res = await fetch(`${api.getBaseUrl()}/backup/import/sync/agents?${params}`, {
    headers: mergedHeaders(sourceAuth),
  });
  if (!res.ok) throw await failureOf(res, "Failed to list remote agents");
  return res.json();
}

/**
 * Preview sync for a single agent.
 * POST /backup/import/sync/preview?sourceUrl=...&sourceAgentId=...
 */
export async function previewSync(
  sourceUrl: string,
  sourceAgentId: string,
  sourceVersion: number | null,
  targetAgentId: string | null,
  sourceAuth: string,
  createNew = false
): Promise<ImportPreview> {
  const params = new URLSearchParams({ sourceUrl, sourceAgentId });
  if (sourceVersion != null) params.set("sourceAgentVersion", String(sourceVersion));
  if (targetAgentId) params.set("targetAgentId", targetAgentId);
  if (createNew) params.set("createNew", "true");

  const res = await fetch(`${api.getBaseUrl()}/backup/import/sync/preview?${params}`, {
    method: "POST",
    headers: mergedHeaders(sourceAuth),
  });
  if (!res.ok) throw await failureOf(res, "Sync preview failed");
  return res.json();
}

/**
 * Batch preview for multiple agent mappings.
 * POST /backup/import/sync/preview/batch?sourceUrl=...
 */
export async function previewSyncBatch(
  sourceUrl: string,
  mappings: SyncMapping[],
  sourceAuth: string
): Promise<ImportPreview[]> {
  const params = new URLSearchParams({ sourceUrl });
  const res = await fetch(`${api.getBaseUrl()}/backup/import/sync/preview/batch?${params}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...mergedHeaders(sourceAuth),
    },
    body: JSON.stringify(mappings),
  });
  if (!res.ok) throw await failureOf(res, "Batch preview failed");
  return res.json();
}

/**
 * Execute sync for a single agent.
 * POST /backup/import/sync?sourceUrl=...&sourceAgentId=...
 */
export async function executeSync(
  sourceUrl: string,
  sourceAgentId: string,
  sourceVersion: number | null,
  targetAgentId: string | null,
  selectedResources: string[] | null,
  workflowOrder: string[] | null,
  sourceAuth: string,
  createNew = false,
  compatible = false
): Promise<SyncExecution> {
  const params = new URLSearchParams({ sourceUrl, sourceAgentId });
  if (sourceVersion != null) params.set("sourceAgentVersion", String(sourceVersion));
  if (targetAgentId) params.set("targetAgentId", targetAgentId);
  if (createNew) params.set("createNew", "true");
  if (compatible) params.set("compatible", "true");
  // Sent even when empty. Dropping an empty selection made "nothing ticked" read
  // as "no selection", i.e. everything — the backend now refuses it with a 400
  // instead of overwriting what the operator had deliberately left out.
  if (selectedResources) params.set("selectedResources", selectedResources.join(","));
  if (workflowOrder?.length) params.set("workflowOrder", workflowOrder.join(","));

  const res = await fetch(`${api.getBaseUrl()}/backup/import/sync?${params}`, {
    method: "POST",
    headers: mergedHeaders(sourceAuth),
  });
  if (!res.ok) throw await failureOf(res, "Sync execute failed");
  const result = await readJson<UpgradeResult>(res);
  return {
    outcome: outcomeOf(res.status, result),
    result,
    location: res.headers.get("Location") || "",
  };
}

/**
 * Batch sync execution.
 * POST /backup/import/sync/batch?sourceUrl=...
 */
export async function executeSyncBatch(
  sourceUrl: string,
  requests: SyncRequest[],
  sourceAuth: string
): Promise<BatchSyncExecution> {
  const params = new URLSearchParams({ sourceUrl });
  const res = await fetch(`${api.getBaseUrl()}/backup/import/sync/batch?${params}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...mergedHeaders(sourceAuth),
    },
    body: JSON.stringify(requests),
  });

  // The body is read exactly once: a Response body is a stream, and reading it
  // here and again in `failureOf` left the error path with nothing but the status
  // text — the case where the reasons matter most.
  const body = await res.text();

  // 500 when EVERY mapping failed, and the body is still the per-agent list.
  if (res.status === 500) {
    const failed = parseJsonArray<BatchSyncResult>(body);
    if (failed?.length) return { partial: true, results: failed };
  }
  if (!res.ok) throw new Error(`Batch sync failed: ${detailOf(body) ?? res.statusText}`);

  const results = parseJsonArray<BatchSyncResult>(body);
  if (!results) {
    // A 2xx whose body is not the per-agent list says nothing about what was
    // written. Reading it as an empty list reported a proxy's HTML page, or a
    // truncated response, as a clean "already up to date".
    throw new Error("Batch sync failed: the response was not a list of per-agent results");
  }
  return {
    partial: res.status === 207 || results.some((r) => r.error || hasFailures(r.result)),
    results,
  };
}
