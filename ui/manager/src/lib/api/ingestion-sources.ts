import { api, apiErrorFromResponse } from "@eddi/app-kit/lib/api-client";
import { seg } from "@eddi/app-kit/lib/api/path-segment";
import type { MediaCounts, MediaSourceSettings } from "@/lib/media-status";

/**
 * Ingestion sources — where a knowledge base pulls its own documents from.
 *
 * Sources live ON the knowledge base (`RagConfiguration.sources[]`), so creating
 * and editing one is an ordinary save of the RAG config. Only the four verbs
 * that act on a source at runtime have endpoints of their own.
 */

/** Crawl configuration for a `web` source. */
export interface WebSource {
  startUrl?: string;
  sameSiteOnly?: boolean;
  includeSubdomains?: boolean;
  pathPrefix?: string;
  maxDepth?: number;
  maxPages?: number;
  excludePatterns?: string[];
  /** Sitemaps to seed from besides those robots.txt lists. Sitemap indexes are followed. */
  sitemapUrls?: string[];
  requestDelayMs?: number;
  timeoutSeconds?: number;
  userAgent?: string;
  respectRobots?: boolean;
}

/** How much a source of type `upload` may hold. */
export interface UploadSource {
  maxFiles?: number;
  maxFileBytes?: number;
  maxTotalBytes?: number;
}

/**
 * A `sitemap` source: exactly the pages the sitemaps list, no link followed
 * (`IngestionSource.SitemapSource`). The site is the origin of the first sitemap.
 */
export interface SitemapSource {
  sitemapUrls?: string[];
  sameSiteOnly?: boolean;
  includeSubdomains?: boolean;
  pathPrefix?: string;
  excludePatterns?: string[];
  /** Pages one run reads, 1–5000; the server's default is 2000. */
  maxUrls?: number;
  requestDelayMs?: number;
  timeoutSeconds?: number;
  userAgent?: string;
  respectRobots?: boolean;
}

/** The formats a `googleDrive` source may list in `mimeTypes` (`GoogleDriveSource.FORMATS`). */
export const GOOGLE_DRIVE_FORMATS = [
  "google-docs",
  "google-sheets",
  "google-slides",
  "pdf",
  "docx",
  "xlsx",
  "pptx",
  "text",
  "markdown",
  "csv",
  "html",
] as const;

/**
 * One folder of a Shared Drive (`IngestionSource.DriveFolder`): exactly one of
 * `path` (from the drive's root, `Sales/Offers`) and `id`. `label` is for people.
 */
export interface DriveFolder {
  id?: string;
  path?: string;
  label?: string;
}

/**
 * A Google Shared Drive, or folders of one, read with a SERVICE-bound
 * connection (an `OAUTH2_JWT_BEARER` service account).
 */
export interface GoogleDriveSource {
  /** Name of a SERVICE-bound connection; a PER_USER one is refused at run time. */
  connection?: string;
  sharedDriveId?: string;
  /** Folders of that drive to read by id: the older form, still read. */
  folderIds?: string[];
  /**
   * Folders to read, by path or id. With `folderIds` also empty, the whole
   * drive is read. A path is resolved to an id on the first run, and the id is
   * kept in the source's state, so renaming the folder later does not move the
   * scope.
   */
  folders?: DriveFolder[];
  /** Folders whose whole subtree is not read. Exclusion wins over inclusion. */
  excludeFolders?: DriveFolder[];
  includeSubfolders?: boolean;
  /** Formats to read, from {@link GOOGLE_DRIVE_FORMATS}; empty means all. */
  mimeTypes?: string[];
  /** Case-insensitive file-name globs to skip. */
  excludeNamePatterns?: string[];
  maxFiles?: number;
  maxFileBytes?: number;
  /** Refused when true: per-document access control is not built yet. */
  captureAcl?: boolean;
  /** Read Drive's change feed between full listings; absent means on. Kept as is on save. */
  changeFeed?: boolean;
  /** Days between full listings while the feed is healthy; absent means 30. */
  fullRelistEveryDays?: number;
  /**
   * Google Drive quota units the source may spend per UTC day (a listing 100, a
   * download 200); absent means no ceiling.
   */
  maxQuotaUnitsPerDay?: number;
}

/**
 * A `microsoft365Files` source: one SharePoint document library read through
 * Microsoft Graph (`IngestionSource.Microsoft365FilesSource`). The library is named
 * by `site` (+ `driveName`) or by `driveId`, never both.
 */
export interface Microsoft365FilesSource {
  /**
   * A SERVICE-bound OAUTH2_CLIENT_CREDENTIALS connection to Entra; with
   * `drive: "me"`, a PER_USER one the owner has linked their account to.
   */
  connection?: string;
  /**
   * `me` reads the knowledge base owner's own OneDrive instead of a library.
   * Only a knowledge base with `audience: "OWNER"` may hold it.
   */
  drive?: "me";
  /** `contoso.sharepoint.com:/sites/HR`, or a bare host for the root site. */
  site?: string;
  /** The library on `site`; `Documents` when absent. */
  driveName?: string;
  /** The library's drive id, instead of `site` — for a grant on the library only. */
  driveId?: string;
  /** Folders to read, by path from the library's root or by id; empty means all. */
  folders?: DriveFolder[];
  /** Folders whose whole subtree is not read. Exclusion wins over inclusion. */
  excludeFolders?: DriveFolder[];
  includeSubfolders?: boolean;
  /** The first run takes `token=latest` and ingests only later changes. Refused with a folder scope. */
  startFromLatest?: boolean;
  /** Files one run downloads at most (server default 2000). */
  maxFiles?: number;
  /** Bytes one file may be (server default 25 MB, at most 50 MB). */
  maxFileBytes?: number;
}

/** Limits that apply to the ingestion rather than to the crawl. */
export interface IngestionSettings {
  maxContentLength?: number;
  tombstoneAfterMissedRuns?: number;
  maxSegmentsPerRun?: number;
  costPerThousandSegments?: number;
  /** USD per million embedding tokens; overrides the model price catalog. */
  costPerMillionTokens?: number;
  /** The most the source may spend on embedding per calendar month (UTC), in USD. */
  maxCostPerMonthUsd?: number;
  /** For sources that keep a change cursor: days between full listings (default 7). */
  fullResyncEveryDays?: number;
  /** Dollar ceiling on one run's embedding, its continuations included; absent means none. A stop is never a failure. */
  maxCostPerRunUsd?: number;
  /** Dollar ceiling on the source's embedding per UTC calendar day (resets at midnight UTC), across the cluster; absent means none. */
  maxCostPerDayUsd?: number;
  maxBytesPerPage?: number;
  timeBudgetMinutes?: number;
  /** The source's opt-in to media (images); off when absent. */
  media?: MediaSourceSettings;
}

export interface IngestionSource {
  /** Assigned by the backend on save; the runtime endpoints address it. */
  id?: string;
  name?: string;
  enabled?: boolean;
  /**
   * `web` crawls a site; `upload` reads files stored on the source; `sitemap`
   * reads exactly the pages a site's sitemaps list; `googleDrive` reads a Google
   * Shared Drive; `microsoft365Files` reads a SharePoint document library.
   */
  type?: string;
  web?: WebSource;
  upload?: UploadSource;
  sitemap?: SitemapSource;
  googleDrive?: GoogleDriveSource;
  microsoft365Files?: Microsoft365FilesSource;
  settings?: IngestionSettings;
  /** Standard cron; absent means the source only runs when triggered by hand. */
  cron?: string;
}

export type IngestionRunStatus = "RUNNING" | "COMPLETED" | "FAILED" | "CANCELLED";

/** One past execution of a source. */
export interface IngestionRun {
  runId: string;
  sourceId: string;
  status: IngestionRunStatus;
  startedAt?: string;
  finishedAt?: string;
  documentsSeen: number;
  documentsIngested: number;
  documentsUnchanged: number;
  documentsFailed: number;
  documentsTombstoned: number;
  segmentsStored: number;
  costUsd: number;
  error?: string | null;
  /** Documents with no text worth embedding. Absent from servers older than this field. */
  documentsSkipped?: number;
  /** The stop reason (`COMPLETED`, `PAGE_LIMIT`, `TIME_LIMIT`, `THROTTLED`, `BUDGET_EXHAUSTED`, …), once the run ended. */
  stopReason?: string | null;
  /** What started the run; absent on runs recorded before it was. */
  trigger?: "MANUAL" | "SCHEDULED" | "CONTINUATION" | null;
  /**
   * Documents left for a later run because the embedding provider's rate limit
   * stopped this one — neither failed nor removed. Absent from older servers.
   */
  documentsThrottled?: number;
  /**
   * When the provider said it takes calls again, on a run with stop reason
   * `THROTTLED`; when the daily budget's day is over, on a run with stop reason
   * `BUDGET_EXHAUSTED` (absent for a run's own, a monthly or a tenant ceiling,
   * even if the run also met a throttle).
   */
  resumeAfter?: string | null;
  /**
   * What the run did with the source's change feed (Google Drive); absent for a
   * source without one, with the feed turned off, and on older runs.
   */
  changeFeed?: IngestionChangeFeed | null;
  /** The change-feed entries the run read. */
  changesSeen?: number;
  /** What the run did with media files; absent from older servers. */
  media?: MediaCounts | null;
}

/**
 * `STARTED` — listed in full and took the feed's starting point; `APPLIED` — read
 * only the changes; `APPLIED_THEN_LISTED` — read the changes, then listed in
 * full; `RESET` — the cursor was unusable, listed in full from a new one;
 * `STOPPED` — stopped reading early, the next run reads on.
 */
export type IngestionChangeFeed = "STARTED" | "NOT_STARTED" | "APPLIED" | "APPLIED_THEN_LISTED" | "RESET" | "STOPPED";

/** What a preview says a run would do. */
export interface IngestionReport {
  runId?: string;
  sourceId?: string;
  outcome:
    | "COMPLETED"
    | "PREVIEW"
    | "FAILED"
    | "SKIPPED"
    | "ALREADY_RUNNING"
    | "STARTED"
    | "THROTTLED";
  documentsSeen: number;
  documentsIngested: number;
  documentsUnchanged: number;
  documentsSkipped: number;
  documentsFailed: number;
  documentsTombstoned: number;
  segmentsStored: number;
  costUsd: number;
  replaceUnsupported: boolean;
  tombstoningSkipped: boolean;
  stopReason?: string | null;
  message?: string | null;
  /** Documents the embedding provider's rate limit left for a later run. */
  documentsThrottled?: number;
  resumeAfter?: string | null;
}

/** A file stored on an upload source. */
export interface IngestedFile {
  /** Derived from the name, so re-uploading the same name replaces the file. */
  fileId: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  contentHash: string;
  uploadedAt: string;
  /**
   * Whether the knowledge base currently answers from this file. Absent on a
   * response from a server older than this field.
   */
  indexState?: "NOT_INDEXED" | "INDEXED" | "CHANGED";
}

/** Per file, because the endpoint accepts and refuses each one on its own. */
export interface UploadFilesResult {
  stored: IngestedFile[];
  rejected: { fileName: string; reason: string }[];
}

const base = (kbId: string, sourceId: string) =>
  `/ragstore/rags/${seg(kbId)}/sources/${seg(sourceId)}`;

/** Starts a run. The backend answers 202; progress is followed through the run history. */
export function runSource(kbId: string, sourceId: string, version: number) {
  // The server's 202 names the run id, but ApiClient discards every 202 body, so
  // typing one invites a caller to use a value that is always undefined. The
  // RUNNING row in the history is how the Manager finds the run.
  return api.post<void>(`${base(kbId, sourceId)}/run?version=${version}`);
}

/** Crawls and reports what would change, embedding and recording nothing. */
export function previewSource(kbId: string, sourceId: string, version: number) {
  return api.post<IngestionReport>(`${base(kbId, sourceId)}/preview?version=${version}`);
}

/** Past runs, newest first. */
export function getSourceRuns(kbId: string, sourceId: string, version: number, limit = 20) {
  return api.get<IngestionRun[]>(`${base(kbId, sourceId)}/runs?version=${version}&limit=${limit}`);
}

/**
 * What a source's work table holds: the documents its listing queued, and
 * where each stands. Absent (404) on servers older than the work table.
 */
export interface SourceWork {
  sourceId: string;
  /** Due now, waiting for a run to claim them. */
  queued: number;
  /** Waiting for a time: a rate limit, a backoff after a failure, or the next run's budget. */
  deferred: number;
  /** Claimed by a run that is processing them. */
  inFlight: number;
  /** Processed. */
  done: number;
  /** Failed too often to be retried on their own; "Retry failed" queues them again. */
  failed: number;
  /** When the next deferred document is due; null when none waits. */
  nextAttemptAt?: string | null;
}

/** The source's work table, by state. */
export function getSourceWork(kbId: string, sourceId: string, version: number) {
  return api.get<SourceWork>(`${base(kbId, sourceId)}/work?version=${version}`);
}

/** Queues the source's failed documents again and wakes its drain. */
export function retryFailedDocuments(kbId: string, sourceId: string, version: number) {
  return api.post<{ sourceId: string; requeued: number }>(
    `${base(kbId, sourceId)}/retry-failed?version=${version}`,
  );
}

/** Forgets what the source has ingested, so the next run re-ingests everything. */
export function purgeSource(kbId: string, sourceId: string, version: number) {
  return api.delete<{ status: string; sourceId: string }>(
    `${base(kbId, sourceId)}/documents?version=${version}`,
  );
}

// ── Google Drive folder picker ───────────────────────────────────────────────

/** One folder of a level the picker lists. */
export interface DriveFolderEntry {
  id: string;
  name: string;
}

/** One page of one folder level; `nextPageToken` is null on the last page. */
export interface DriveFolderPage {
  folders: DriveFolderEntry[];
  nextPageToken?: string | null;
}

/** The picker's name for the drive's top level. */
export const DRIVE_ROOT = "root";

/**
 * The subfolders of one folder of a saved Google Drive source's Shared Drive —
 * folders only, at most 200 per page, read with the source's connection. Needs
 * EDIT on the knowledge base.
 */
export function listDriveFolders(
  kbId: string,
  sourceId: string,
  version: number,
  parentId: string = DRIVE_ROOT,
  pageToken?: string | null,
) {
  const params = new URLSearchParams({ version: String(version), parentId });
  if (pageToken) params.set("pageToken", pageToken);
  return api.get<DriveFolderPage>(`${base(kbId, sourceId)}/drive/folders?${params.toString()}`);
}

/**
 * Forgets where the source's change feed resumes, so its next run lists it in full.
 * The server answers 409 while a run is in flight.
 */
export function resetSourceCursor(kbId: string, sourceId: string, version: number) {
  return api.post<{ status: string; sourceId: string }>(`${base(kbId, sourceId)}/reset-cursor?version=${version}`);
}

// ── Uploaded files ───────────────────────────────────────────────────────────

// ── Schedule ─────────────────────────────────────────────────────────────────

/** One past fire of a source's schedule, from the scheduler's fire log. */
export interface ScheduleFire {
  fireTime?: string | null;
  completedAt?: string | null;
  /** `COMPLETED`, `FAILED`, `SKIPPED`, `DEAD_LETTERED`, … */
  status?: string | null;
  errorMessage?: string | null;
  attemptNumber?: number;
}

/**
 * What the scheduler holds for a source. `scheduled` is false when the source
 * has no cron, is disabled, or its cron was refused — the other fields are then
 * absent.
 */
export interface SourceSchedule {
  scheduled: boolean;
  scheduleId?: string;
  cron?: string;
  timeZone?: string | null;
  enabled?: boolean;
  disabledReason?: string | null;
  nextFire?: string | null;
  lastFired?: string | null;
  fireStatus?: string | null;
  failCount?: number;
  nextRetryAt?: string | null;
  recentFires: ScheduleFire[];
}

export function getSourceSchedule(kbId: string, sourceId: string, version: number) {
  return api.get<SourceSchedule>(`${base(kbId, sourceId)}/schedule?version=${version}`);
}

/** Whether a cron would be accepted on save, and when it would fire (UTC). */
export interface CronPreview {
  cron: string;
  valid: boolean;
  error?: string | null;
  timeZone: string;
  nextFires: string[];
}

export function previewCron(cron: string, count = 3) {
  const params = new URLSearchParams({ cron, count: String(count) });
  return api.get<CronPreview>(`/ragstore/rags/cron/preview?${params.toString()}`);
}

// ── What the knowledge base holds ────────────────────────────────────────────

/** One document a source has ingested, as its ingestion state records it. */
export interface IngestedDocument {
  documentId: string;
  /** The file name for an uploaded file, the URL for a crawled page. */
  label: string;
  url?: string | null;
  firstIngestedAt?: string | null;
  lastIngestedAt?: string | null;
  /** Consecutive runs that did not see it; it is removed past the source's threshold. */
  missedRuns: number;
  /** Gone from the source, and its chunks removed. */
  tombstoned: boolean;
}

export interface IngestedDocumentPage {
  total: number;
  /** The source holds more documents than the server reads at once; `total` is a floor. */
  truncated: boolean;
  documents: IngestedDocument[];
}

export function getSourceDocuments(
  kbId: string,
  sourceId: string,
  version: number,
  options: { query?: string; offset?: number; limit?: number } = {},
) {
  const params = new URLSearchParams({ version: String(version) });
  if (options.query) params.set("q", options.query);
  if (options.offset) params.set("offset", String(options.offset));
  if (options.limit) params.set("limit", String(options.limit));
  return api.get<IngestedDocumentPage>(`${base(kbId, sourceId)}/documents?${params.toString()}`);
}

/** A chunk of text as the vector store holds it. `score` is set on search results only. */
export interface KnowledgeChunk {
  index?: number | null;
  score?: number | null;
  text: string;
  metadata: Record<string, unknown>;
}

export function getDocumentChunks(
  kbId: string,
  sourceId: string,
  version: number,
  documentId: string,
  limit = 100,
) {
  const params = new URLSearchParams({ version: String(version), documentId, limit: String(limit) });
  return api.get<{ documentId: string; chunks: KnowledgeChunk[] }>(
    `${base(kbId, sourceId)}/chunks?${params.toString()}`,
  );
}

export interface KnowledgeSearchRequest {
  query: string;
  maxResults?: number;
  minScore?: number;
  sourceId?: string;
}

export interface KnowledgeSearchResult {
  maxResults: number;
  minScore: number;
  results: KnowledgeChunk[];
}

/** Retrieves exactly as an agent would — one embedding call, nothing stored. */
export function searchKnowledgeBase(kbId: string, version: number, request: KnowledgeSearchRequest) {
  return api.post<KnowledgeSearchResult>(
    `/ragstore/rags/${seg(kbId)}/search?version=${version}`,
    request,
  );
}

/** The files an upload source holds, oldest first. */
export function getSourceFiles(kbId: string, sourceId: string, version: number) {
  return api.get<IngestedFile[]>(`${base(kbId, sourceId)}/files?version=${version}`);
}

/**
 * What a delete did. `warning` is present when the file went and the chunks it
 * produced could not, which is the one case the operator must not be left to
 * assume went the other way.
 */
export interface DeleteFileResult {
  status: string;
  fileId: string;
  warning?: string;
}

/** Removes a file and, at once, the chunks it produced. */
export function deleteSourceFile(
  kbId: string,
  sourceId: string,
  version: number,
  fileId: string,
) {
  return api.delete<DeleteFileResult>(
    `${base(kbId, sourceId)}/files/${seg(fileId)}?version=${version}`,
  );
}

/**
 * Uploads one file.
 *
 * One request per file, not one per batch, so each file gets its own progress
 * and its own error: a batch that fails three quarters of the way through a
 * 200 MB upload would otherwise lose the files that had already arrived, and
 * the operator could not tell which those were.
 *
 * `XMLHttpRequest` rather than `fetch` for the same reason — fetch cannot
 * report how far an upload has got, and a 25 MB PDF on a slow connection with
 * no feedback reads as a hung page.
 */
export async function uploadSourceFile(
  kbId: string,
  sourceId: string,
  version: number,
  file: File,
  options: { onProgress?: (fraction: number) => void; signal?: AbortSignal } = {},
): Promise<UploadFilesResult> {
  const form = new FormData();
  form.append("files", file, file.name);
  const url = `${api.getBaseUrl()}${base(kbId, sourceId)}/files?version=${version}`;

  const stopIfCancelled = () => {
    if (options.signal?.aborted) throw new DOMException("Upload cancelled", "AbortError");
  };

  const send = async (noteHeaders?: Record<string, string>) => {
    // An XHR renews no token itself, and the second attempt waited on a person
    // typing a reason. A cancel before or during the renewal sends nothing.
    stopIfCancelled();
    await api.ensureFreshToken();
    stopIfCancelled();
    return new Promise<XMLHttpRequest>((resolve, reject) => {
      const request = new XMLHttpRequest();
      request.open("POST", url);
      for (const [header, value] of Object.entries({ ...api.getAuthHeader(), ...noteHeaders })) {
        request.setRequestHeader(header, value);
      }

      request.upload.onprogress = (event) => {
        if (event.lengthComputable && options.onProgress) {
          options.onProgress(event.loaded / event.total);
        }
      };

      request.onload = () => resolve(request);
      request.onerror = () =>
        reject(new Error("Network error: unable to reach server"));
      request.onabort = () => reject(new DOMException("Upload cancelled", "AbortError"));

      options.signal?.addEventListener("abort", () => request.abort(), { once: true });
      request.send(form);
    });
  };

  const request = await api.withChangeNote(send, async (r) => (r.status === 400 ? r.responseText : null));

  // 400 is what the server answers when nothing in the request could be
  // stored, and its body says why per file — which is the message worth
  // showing. Only a response with no such body is a bare failure.
  const parsed = parseUploadBody(request.responseText);
  if (parsed) return parsed;
  if (request.status >= 200 && request.status < 300) return { stored: [], rejected: [] };
  if (request.status === 413) {
    // The server refused the request before the code that knows this
    // source's limit could answer, so "Request Entity Too Large" is all the
    // response carries. Saying it in words beats passing that through.
    throw new Error(
      "This file is too large for the server to accept. Ask an operator to raise " +
        "quarkus.http.limits.max-body-size, or upload a smaller file.",
    );
  }
  throw await apiErrorFromResponse(
    new Response(request.responseText || null, { status: request.status }),
    request.statusText,
    url,
  );
}

function parseUploadBody(body: string): UploadFilesResult | null {
  if (!body) return null;
  try {
    const parsed: unknown = JSON.parse(body);
    if (
      parsed &&
      typeof parsed === "object" &&
      Array.isArray((parsed as UploadFilesResult).stored) &&
      Array.isArray((parsed as UploadFilesResult).rejected)
    ) {
      return parsed as UploadFilesResult;
    }
  } catch {
    // Not the endpoint's own body — an error page, or a proxy's.
  }
  return null;
}
