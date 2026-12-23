import {
  attachmentSizeProblem,
  currentAttachmentLimits,
  PROGRESS_MIN_BYTES,
  xhrUpload,
  type DocumentStatus,
  type ReadingDocument,
} from "@eddi/core";
import { api, ApiClientError } from "../api-client";
import { seg } from "./path-segment";

/*
 * Conversation attachments — multimodal file support.
 *
 * Mirrors the backend attachment pipeline (EDDI v6):
 *   POST   /conversations/{id}/attachments              → upload (multipart)
 *   GET    /conversations/{id}/attachments              → list metadata
 *   GET    /conversations/{id}/attachments/{storageRef} → download bytes
 *   DELETE /conversations/{id}/attachments/{storageRef} → delete one
 *   DELETE /conversations/{id}/attachments              → delete all (GDPR)
 *   POST   /conversations/{id}/attachments/from-url     → the server fetches a file from a link
 *   GET    /conversations/{id}/attachments/{ref}/structure → where the reading of a document stands
 *   GET    /conversations/attachment-limits             → the operator's limits
 *
 * Uploaded files are forwarded to the (vision-capable) LLM on a later turn by
 * setting an `attachment_*` context key — see {@link buildAttachmentContext}.
 * The backend resolves the authoritative MIME type / size from the stored blob,
 * so the client only needs to send the `storageRef` (+ an optional display
 * `fileName`); it never has to be trusted for the MIME type.
 */

// ==================== Constants ====================

/**
 * Largest file the backend will inline into an LLM message
 * (`eddi.attachments.max-forward-bytes`, default 10 MiB). Files above this are
 * still stored and downloadable, but won't be "seen" by the model inline —
 * `forwardableInline` on the upload result reflects this.
 */
export const MAX_FORWARD_BYTES = 10 * 1024 * 1024;

export { PROGRESS_MIN_BYTES };

// ==================== Types ====================

/** Response body of a successful upload (`201`). */
export interface AttachmentResult {
  storageRef: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  conversationId?: string;
  /**
   * `false` when the file exceeds {@link MAX_FORWARD_BYTES} — it is stored and
   * downloadable but too large to inline into an LLM message.
   */
  forwardableInline?: boolean;
  /** Where the background reading of a large document stood; only a large upload carries it. */
  processingState?: string;
  /** The same in one English sentence. */
  processingMessage?: string;
}

/**
 * Attachment metadata as returned by the list / download-metadata endpoints.
 * Note the backend record uses lowercase `filename` here (the upload response
 * uses `fileName`); {@link normalizeFileName} papers over the difference.
 */
export interface AttachmentMeta {
  storageRef: string;
  filename?: string;
  mimeType?: string;
  sizeBytes?: number;
  conversationId?: string;
}

/** Minimal reference used to build turn context and render message chips. */
export interface AttachmentRef {
  storageRef: string;
  fileName: string;
  mimeType: string;
  sizeBytes?: number;
  /** `false` when too large to forward inline (surfaced from the upload result). */
  forwardableInline?: boolean;
  /** A large document that is read in the background. */
  reading?: ReadingDocument;
}

/** A single attachment context entry as consumed by the backend extractor. */
export interface AttachmentContextEntry {
  type: "object";
  value: { storageRef: string; fileName?: string };
}

/** Error thrown by the attachment API, carrying the HTTP status and backend code. */
export class AttachmentError extends Error {
  status: number;
  code?: string;
  /** The quota that is full: "conversation" or "user". */
  quota?: string;
  /** The server's own sentence, when it sent one (`message` may be a status text). */
  serverMessage?: string;
  constructor(message: string, status: number, code?: string) {
    super(message);
    this.name = "AttachmentError";
    this.status = status;
    this.code = code;
  }
}

// ==================== Helpers ====================

/** True for MIME types that can be shown as an inline image preview. */
export function isImageMime(mimeType?: string | null): boolean {
  return !!mimeType && mimeType.startsWith("image/");
}

/** Human-readable byte size, e.g. `1.4 MB`. */
export function formatBytes(bytes?: number): string {
  if (bytes == null || bytes < 0) return "";
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB"];
  let value = bytes / 1024;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${value.toFixed(value < 10 ? 1 : 0)} ${units[unit]}`;
}

/** Accept either the upload (`fileName`) or list (`filename`) casing. */
function normalizeFileName(raw: { fileName?: string; filename?: string }): string {
  return raw.fileName ?? raw.filename ?? "";
}

/** Parse a backend error body (`{ error, code }`) into an {@link AttachmentError}. */
async function toAttachmentError(response: Response): Promise<AttachmentError> {
  let message = response.statusText || "Request failed";
  let body: { error?: string; message?: string; code?: string; quota?: string } | null = null;
  try {
    body = await response.json();
    message = body?.error ?? body?.message ?? message;
  } catch {
    // Non-JSON error body — keep the status text.
  }
  const error = new AttachmentError(message, response.status, body?.code);
  error.quota = body?.quota;
  error.serverMessage = body?.error ?? body?.message;
  return error;
}

/** Code of the {@link AttachmentError} an upload rejects with when its signal aborted it. */
export const UPLOAD_CANCELLED = "UPLOAD_CANCELLED";

function cancelledError(): AttachmentError {
  return new AttachmentError("Upload cancelled", 0, UPLOAD_CANCELLED);
}

/** {@link uploadAttachment} through XMLHttpRequest, reporting bytes sent. */
function uploadWithProgress(
  url: string,
  formData: FormData,
  onProgress: (fraction: number) => void,
  signal?: AbortSignal,
): Promise<AttachmentResult> {
  // A 401 gets what every other request gets: one forced token refresh and one
  // retry, and "session expired" only when that does not help.
  return sendWithProgress(url, formData, onProgress, signal).catch(async (error: unknown) => {
    if (!(error instanceof AttachmentError) || error.status !== 401 || signal?.aborted) throw error;
    if (!(await api.recoverFromUnauthorized())) throw error;
    return sendWithProgress(url, formData, onProgress, signal).catch((retryError: unknown) => {
      if (retryError instanceof AttachmentError && retryError.status === 401) api.reportUnauthorized();
      throw retryError;
    });
  });
}

/** One XMLHttpRequest upload; a 401 rejects like any other status (the caller recovers). */
function sendWithProgress(
  url: string,
  formData: FormData,
  onProgress: (fraction: number) => void,
  signal?: AbortSignal,
): Promise<AttachmentResult> {
  return xhrUpload(onProgress)(url, { method: "POST", headers: api.getAuthHeader(), body: formData, signal }).then(
    async (response) => {
      if (!response.ok) throw await toAttachmentError(response);
      onProgress(1);
      return readUploadResult(response);
    },
    (error: unknown) => {
      throw signal?.aborted || (error instanceof Error && error.name === "AbortError")
        ? cancelledError()
        : new AttachmentError(error instanceof Error ? error.message : "Network error: unable to reach server", 0);
    },
  );
}

/** The body of a stored upload, whichever way it was sent. */
async function readUploadResult(response: Response): Promise<AttachmentResult> {
  let result: AttachmentResult & { filename?: string };
  try {
    result = await response.json();
  } catch {
    throw new AttachmentError("Unreadable upload response", response.status);
  }
  return { ...result, fileName: normalizeFileName(result) };
}

// ==================== API functions ====================

/**
 * Upload a file attachment to a conversation.
 * `POST /conversations/{conversationId}/attachments` (multipart/form-data).
 *
 * Rejects oversized files client-side before the request. The returned
 * `storageRef` is later handed to {@link buildAttachmentContext} so the file is
 * forwarded to the LLM on the next turn.
 *
 * @throws {AttachmentError} on validation failure or a non-2xx response.
 */
export async function uploadAttachment(
  conversationId: string,
  file: File,
  /**
   * Upload progress as a fraction from 0 to 1, for a file of at least
   * {@link PROGRESS_MIN_BYTES}. Such a file goes up through XMLHttpRequest, the
   * one browser API that reports bytes sent; a smaller one, or a call without
   * this, through fetch as before.
   */
  onProgress?: (fraction: number) => void,
  /**
   * Aborts the request; the promise then rejects with code {@link UPLOAD_CANCELLED}.
   * Once every byte has arrived the file is stored anyway and the promise
   * resolves: the caller checks its signal and deletes the file. The request of a
   * small file is always left to finish, because fetch cannot say whether the
   * server has it already.
   */
  signal?: AbortSignal,
): Promise<AttachmentResult> {
  if (attachmentSizeProblem(file)) {
    throw new AttachmentError(
      `File too large: ${formatBytes(file.size)} (max ${formatBytes(currentAttachmentLimits().maxSizeBytes)})`,
      400,
      "ATTACHMENT_TOO_LARGE",
    );
  }

  const formData = new FormData();
  formData.append("file", file);

  if (onProgress && file.size >= PROGRESS_MIN_BYTES && typeof XMLHttpRequest !== "undefined") {
    // XMLHttpRequest cannot go through the refreshing client: renew the token first.
    await api.ensureFreshToken();
    return uploadWithProgress(`${api.getBaseUrl()}/conversations/${seg(conversationId)}/attachments`, formData, onProgress, signal);
  }

  if (signal?.aborted) throw cancelledError();
  return sendUpload(`/conversations/${seg(conversationId)}/attachments`, { body: formData });
}

/**
 * Have the SERVER fetch a file from a link and store it; the browser never opens
 * the link. `POST /conversations/{conversationId}/attachments/from-url`.
 *
 * Nothing can stop the server once it has begun: a caller that no longer wants
 * the file deletes it when this resolves.
 *
 * @throws {AttachmentError} on a non-2xx response.
 */
export async function uploadAttachmentFromUrl(conversationId: string, url: string): Promise<AttachmentResult> {
  return sendUpload(`/conversations/${seg(conversationId)}/attachments/from-url`, {
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ url }),
  });
}

/** The server's effective limits, for `loadAttachmentLimits`. `GET /conversations/attachment-limits`. */
export async function fetchAttachmentLimits(): Promise<unknown> {
  const response = await api.authorizedFetch(`${api.getBaseUrl()}/conversations/attachment-limits`);
  if (!response.ok) throw await toAttachmentError(response);
  return response.json();
}

/**
 * Where the background reading of a stored document stands.
 * `GET /conversations/{conversationId}/attachments/{storageRef}/structure`.
 */
export async function getDocumentStatus(conversationId: string, storageRef: string): Promise<DocumentStatus> {
  const response = await api.authorizedFetch(`${getAttachmentDownloadUrl(conversationId, storageRef)}/structure`);
  if (!response.ok) throw await toAttachmentError(response);
  return response.json();
}

/** POST an upload through the refreshing client, with this module's errors. */
async function sendUpload(path: string, init: RequestInit): Promise<AttachmentResult> {
  let response: Response;
  try {
    response = await api.authorizedFetch(`${api.getBaseUrl()}${path}`, { method: "POST", ...init });
  } catch (networkError) {
    throw new AttachmentError(
      // The client already words a network failure ("Network error: …").
      networkError instanceof ApiClientError
        ? networkError.message
        : networkError instanceof Error
          ? `Network error: ${networkError.message}`
          : "Network error: unable to reach server",
      0,
    );
  }

  if (!response.ok) {
    throw await toAttachmentError(response);
  }

  return readUploadResult(response);
}

/**
 * List attachment metadata owned by a conversation.
 * `GET /conversations/{conversationId}/attachments`.
 */
export async function listAttachments(
  conversationId: string,
): Promise<AttachmentMeta[]> {
  const response = await api.authorizedFetch(
    `${api.getBaseUrl()}/conversations/${seg(conversationId)}/attachments`,
    { headers: api.getAuthHeader() },
  );
  if (!response.ok) throw await toAttachmentError(response);
  return response.json();
}

/**
 * Build the authenticated download URL for one attachment.
 * `GET /conversations/{conversationId}/attachments/{storageRef}`.
 *
 * Note: the endpoint requires the bearer token, so this URL is suitable for a
 * programmatic `fetch` (which can send auth headers) — not a bare `<img src>` /
 * `<a href>`, which cannot. For inline previews of freshly-picked files, prefer
 * an object URL from the local `File`.
 */
export function getAttachmentDownloadUrl(
  conversationId: string,
  storageRef: string,
): string {
  return `${api.getBaseUrl()}/conversations/${seg(
    conversationId,
  )}/attachments/${encodeURIComponent(storageRef)}`;
}

/** Fetch one attachment's raw bytes as a Blob (sends auth). */
export async function downloadAttachment(
  conversationId: string,
  storageRef: string,
): Promise<Blob> {
  const response = await api.authorizedFetch(getAttachmentDownloadUrl(conversationId, storageRef), {
    headers: api.getAuthHeader(),
  });
  if (!response.ok) throw await toAttachmentError(response);
  return response.blob();
}

/**
 * Delete a single attachment.
 * `DELETE /conversations/{conversationId}/attachments/{storageRef}`.
 */
export async function deleteAttachment(
  conversationId: string,
  storageRef: string,
): Promise<void> {
  const response = await api.authorizedFetch(getAttachmentDownloadUrl(conversationId, storageRef), {
    method: "DELETE",
    headers: api.getAuthHeader(),
  });
  if (!response.ok) throw await toAttachmentError(response);
}

/**
 * Delete every attachment for a conversation (GDPR erasure).
 * `DELETE /conversations/{conversationId}/attachments`.
 *
 * @returns the number of attachments deleted.
 */
export async function deleteAllAttachments(
  conversationId: string,
): Promise<number> {
  const response = await api.authorizedFetch(
    `${api.getBaseUrl()}/conversations/${seg(conversationId)}/attachments`,
    { method: "DELETE", headers: api.getAuthHeader() },
  );
  if (!response.ok) throw await toAttachmentError(response);
  try {
    const body = await response.json();
    return typeof body?.deletedCount === "number" ? body.deletedCount : 0;
  } catch {
    return 0;
  }
}

/**
 * Build the `attachment_*` context map that forwards uploaded attachments to the
 * LLM on the next turn. Caps at the server's per-turn limit (extras would be
 * dropped server-side). Sending only `{ storageRef, fileName }` lets the backend
 * resolve the trusted MIME type / size from the stored blob.
 *
 * @returns a context map (`{}` when there are no attachments) ready to merge
 *          into the conversation input's `context`.
 */
export function buildAttachmentContext(
  attachments: AttachmentRef[],
): Record<string, AttachmentContextEntry> {
  const context: Record<string, AttachmentContextEntry> = {};
  attachments.slice(0, currentAttachmentLimits().maxPerTurn).forEach((att, index) => {
    context[`attachment_${index}`] = {
      type: "object",
      value: att.fileName
        ? { storageRef: att.storageRef, fileName: att.fileName }
        : { storageRef: att.storageRef },
    };
  });
  return context;
}
