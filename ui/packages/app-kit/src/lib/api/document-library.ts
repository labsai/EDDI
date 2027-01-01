import { api, apiErrorFromResponse, ApiClientError } from "../api-client";
import { nameSeg, seg } from "./path-segment";

/*
 * The document library over REST (`IRestDocumentLibrary`): the caller's personal
 * documents, and the documents of a team they belong to.
 *
 *   GET    /documentlibrary/documents                    → one page
 *   POST   /documentlibrary/documents                    → save a chat's file (201)
 *   GET    /documentlibrary/documents/{ref}              → one document
 *   DELETE /documentlibrary/documents/{ref}              → remove (restorable)
 *   POST   /documentlibrary/documents/{ref}/restore      → restore
 *   PUT    /documentlibrary/documents/{ref}/space?team=  → move to another team
 *   GET    /documentlibrary/documents/{ref}/content      → download
 *   GET|PUT /documentlibrary/teams/{spaceId}/settings    → a team's limits (admin)
 *
 * Everything the caller may not see is one 404: not their document, not their
 * team, team libraries off, sign-in off. There is no upload: a document comes
 * from a file of one of the caller's own conversations.
 */

export type LibraryScope = "self" | "global" | "team";

/** `LibraryDocumentView`. The mapper omits null fields, so an unknown value is absent. */
export interface LibraryDocument {
  ref: string;
  /** The name agents use: `mine/<slug>` or `team:<path>/<slug>`. */
  name: string;
  title: string;
  scope: LibraryScope;
  /** The team space (`team:<path>`), for a team document. */
  team?: string;
  /** The one agent that may read it, for the scope `self`. */
  agentId?: string;
  mimeType?: string;
  sizeBytes: number;
  pageCount?: number;
  /** `queued|running|ready|partial|failed|cancelled|none`; absent when unknown. */
  processingState?: string;
  savedAt?: string;
  lastAccessedAt?: string;
  removedAt?: string;
  /** When it is deleted for good. */
  expiresAt?: string;
  /** Who added a team document, as a name to show. Absent when it cannot be named. */
  contributedBy?: string;
}

/** `LibraryDocumentPage`. */
export interface LibraryDocumentPage {
  items: LibraryDocument[];
  offset: number;
  limit: number;
  total: number;
  /** The library holds more than one listing reads: documents may be missing here. */
  truncated: boolean;
}

/** `AddLibraryDocumentRequest`. With `team`, the scope is ignored. */
export interface AddLibraryDocumentRequest {
  conversationId: string;
  storageRef: string;
  scope?: "self" | "global";
  title?: string;
  team?: string;
}

/** `TeamLibrarySettings`: a team's own, tighter values. Null means the operator's value. */
export interface TeamLibrarySettings {
  spaceId?: string | null;
  maxDocuments?: number | null;
  maxTotalBytes?: number | null;
  retentionDays?: number | null;
  allowExternalShare: boolean;
  maxConcurrentJobs?: number | null;
}

/** `TeamLibraryLimits`. A count, size or retention of 0 or less means no limit. */
export interface TeamLibraryLimits {
  maxDocuments: number;
  maxTotalBytes: number;
  retentionDays: number;
  allowExternalShare: boolean;
  maxConcurrentJobs: number;
}

export interface TeamLibrarySettingsView {
  settings: TeamLibrarySettings;
  effective: TeamLibraryLimits;
  operatorMaximum: TeamLibraryLimits;
}

/** Longest title the backend stores (`RestDocumentLibrary`). */
export const MAX_DOCUMENT_TITLE_CHARS = 200;

export const LIBRARY_PAGE_SIZE = 50;

/** One listing reads at most this many documents of a library. */
const MAX_LISTED = 2000;
const REMOVED_PAGE_SIZE = 200;

export interface LibraryQuery {
  /** The team space, or null for the caller's own library. */
  team: string | null;
  query?: string;
  /** Personal library only. */
  scope?: "self" | "global" | null;
}

function docPath(ref: string, suffix = "", team?: string | null): string {
  const query = team ? `?${new URLSearchParams({ team }).toString()}` : "";
  return `/documentlibrary/documents/${seg(ref)}${suffix}${query}`;
}

export function listLibraryDocuments(
  { team, query, scope }: LibraryQuery,
  { offset = 0, limit = LIBRARY_PAGE_SIZE, includeRemoved = false } = {},
): Promise<LibraryDocumentPage> {
  const params = new URLSearchParams({ offset: String(offset), limit: String(limit) });
  if (team) params.set("team", team);
  else if (scope) params.set("scope", scope);
  if (query?.trim()) params.set("query", query.trim());
  if (includeRemoved) params.set("includeRemoved", "true");
  return api.get<LibraryDocumentPage>(`/documentlibrary/documents?${params.toString()}`);
}

/**
 * The removed documents the caller may restore. The API lists them only together
 * with the others, so every page is read (a listing covers at most
 * {@link MAX_LISTED} documents) and the active ones are left out.
 */
export async function listRemovedDocuments(query: LibraryQuery): Promise<LibraryDocumentPage> {
  const removed: LibraryDocument[] = [];
  let offset = 0;
  let truncated = false;
  while (offset < MAX_LISTED) {
    const page = await listLibraryDocuments(query, { offset, limit: REMOVED_PAGE_SIZE, includeRemoved: true });
    removed.push(...page.items.filter((d) => d.removedAt));
    truncated = page.truncated;
    offset += page.items.length;
    if (page.items.length === 0 || offset >= page.total) break;
  }
  return { items: removed, offset: 0, limit: removed.length, total: removed.length, truncated };
}

export function getLibraryDocument(ref: string, team?: string | null): Promise<LibraryDocument> {
  return api.get<LibraryDocument>(docPath(ref, "", team));
}

export function addLibraryDocument(request: AddLibraryDocumentRequest): Promise<LibraryDocument> {
  return api.post<LibraryDocument>("/documentlibrary/documents", request);
}

export function removeLibraryDocument(ref: string, team?: string | null): Promise<LibraryDocument> {
  return api.delete<LibraryDocument>(docPath(ref, "", team));
}

export function restoreLibraryDocument(ref: string, team?: string | null): Promise<LibraryDocument> {
  return api.post<LibraryDocument>(docPath(ref, "/restore", team));
}

/** Moves a team document to another team. Personal documents do not move. */
export function moveLibraryDocument(ref: string, fromTeam: string, toTeam: string): Promise<LibraryDocument> {
  return api.put<LibraryDocument>(docPath(ref, "/space", fromTeam), { team: toTeam });
}

/** The name a `Content-Disposition` gives, `filename*` (RFC 5987) first. */
export function fileNameFromDisposition(header: string | null): string | null {
  if (!header) return null;
  const extended = /filename\*=UTF-8''([^;]+)/i.exec(header)?.[1];
  if (extended) {
    try {
      return decodeURIComponent(extended.trim());
    } catch {
      // A malformed escape: the plain name below.
    }
  }
  return /filename="([^"]*)"/i.exec(header)?.[1] || null;
}

/** The document's bytes, and the file name the server gives them. */
export async function fetchLibraryContent(ref: string, team?: string | null): Promise<{ blob: Blob; fileName: string | null }> {
  const response = await api.authorizedFetch(`${api.getBaseUrl()}${docPath(ref, "/content", team)}`, {
    headers: api.getAuthHeader(),
  });
  if (!response.ok) throw await apiErrorFromResponse(response);
  return { blob: await response.blob(), fileName: fileNameFromDisposition(response.headers.get("Content-Disposition")) };
}

/** Saves the document through the browser's download. */
export async function downloadLibraryDocument(doc: LibraryDocument): Promise<void> {
  const { blob, fileName } = await fetchLibraryContent(doc.ref, doc.team);
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = fileName ?? doc.title;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

/** A nested group's path keeps its slashes: the endpoint takes `{spaceId: .+}`. */
function settingsPath(spaceId: string): string {
  return `/documentlibrary/teams/${spaceId.split("/").map(nameSeg).join("/")}/settings`;
}

export function getTeamLibrarySettings(spaceId: string): Promise<TeamLibrarySettingsView> {
  return api.get<TeamLibrarySettingsView>(settingsPath(spaceId));
}

/** Replaces the team's settings: a field left out goes back to the operator's value. */
export function updateTeamLibrarySettings(spaceId: string, settings: TeamLibrarySettings): Promise<TeamLibrarySettingsView> {
  return api.put<TeamLibrarySettingsView>(settingsPath(spaceId), settings);
}

/** The stable code of a library refusal: its body is `{"error": "<sentence>", "code": "<CODE>"}`. */
export function libraryErrorCode(error: unknown): string | null {
  if (!(error instanceof ApiClientError)) return null;
  const code = (error.body as { code?: unknown } | null | undefined)?.code;
  if (typeof code === "string") return code;
  return error.status === 404 ? "NOT_FOUND" : null;
}

/** The group path a `team:` space names, to show a person. */
export function teamLabel(spaceId: string): string {
  const raw = spaceId.startsWith("team:") ? spaceId.slice(5) : spaceId;
  try {
    return decodeURIComponent(raw);
  } catch {
    return raw;
  }
}
