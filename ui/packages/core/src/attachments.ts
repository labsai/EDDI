/* ──────────────────────────────────────────────
   @eddi/core — attachments
   Upload, then reference the returned storageRef through an `attachment_N`
   context key. The context key is the ONLY ingestion path the backend reads
   (AttachmentContextExtractor) — a reference embedded in the message text is
   silently ignored.

   Derived from the Chat UI's `api/attachments-api.ts`.
   ────────────────────────────────────────────── */

import { currentAttachmentLimits, DEFAULT_ATTACHMENT_LIMITS } from "./attachment-limits";
import type { DocumentStatus } from "./document-processing";
import { defaultHttp, encodeSegment, type HttpClient } from "./http";
import { xhrUpload } from "./xhr-transport";
import type { ContextMap } from "./types";

export interface AttachmentResult {
  storageRef: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  /**
   * The conversation this blob belongs to, as reported by the upload.
   *
   * Kept because it is not necessarily the conversation that is current when
   * the user removes the chip: an upload started before New Conversation lands
   * afterwards and stages into the fresh composer. Deleting such a chip against
   * the current id is refused by the store's owner check and the original blob
   * leaks — exactly the quota this is meant to protect.
   */
  conversationId?: string;
  /**
   * False when the file was stored but is too large to inline to the model.
   *
   * The upload cap and the forward cap are different limits (20 MiB and 10 MiB
   * by default), so a file in between uploads with a 201 and is then skipped at
   * forward time. The model still receives a text note in its place saying the
   * file was not sent and that `readAttachment` can fetch it — so whether the
   * agent can use the content depends on its tool configuration. Either way the
   * bytes are not inlined, which is what the user needs to know up front.
   *
   * Not a complete signal: there is also an aggregate cap
   * (`max-forward-aggregate-bytes`, 20 MiB default) that this flag cannot see,
   * so several individually-forwardable files can still push the last one out.
   */
  forwardableInline?: boolean;
  /**
   * Where the background reading of a large document stood when it was stored
   * (`DocumentProcessing.Phase`). Only a large upload carries it.
   */
  processingState?: string;
  /** The same in one English sentence. */
  processingMessage?: string;
}

/**
 * Backend cap per turn — AttachmentContextExtractor's
 * DEFAULT_MAX_ATTACHMENTS_PER_TURN. Extra attachments are dropped server-side,
 * so a UI must not pretend they were sent.
 *
 * `eddi.attachments.max-per-turn` is a @ConfigProperty, so this is only the
 * default: `currentAttachmentLimits().maxPerTurn` is the server's own value.
 */
export const MAX_ATTACHMENTS_PER_TURN = DEFAULT_ATTACHMENT_LIMITS.maxPerTurn;

/** Context key prefix the extractor scans for. */
const ATTACHMENT_PREFIX = "attachment_";

/**
 * Build the context entries that carry uploaded attachments into a turn.
 *
 * Only `storageRef` (plus an optional `fileName` display hint) is sent: for
 * stored blobs the backend resolves the authoritative MIME type and size from
 * validated store metadata and does not trust client-supplied values.
 *
 * An empty `fileName` is omitted rather than sent through. The extractor only
 * backfills the stored name when the key is absent (`getFileName() == null`),
 * so sending "" suppresses that fallback and the model is handed a file with
 * no name at all.
 */
export function buildAttachmentContext(
  attachments: readonly Pick<AttachmentResult, "storageRef" | "fileName">[],
): ContextMap {
  const context: ContextMap = {};
  attachments.slice(0, currentAttachmentLimits().maxPerTurn).forEach((a, index) => {
    context[`${ATTACHMENT_PREFIX}${index}`] = {
      type: "object",
      value: a.fileName ? { storageRef: a.storageRef, fileName: a.fileName } : { storageRef: a.storageRef },
    };
  });
  return context;
}

/**
 * From this size up a file reports its upload progress. A smaller one is up
 * before a bar could say anything.
 */
export const PROGRESS_MIN_BYTES = 256 * 1024;

export interface UploadOptions {
  /** Bytes sent, 0 to 1, for a file of at least {@link PROGRESS_MIN_BYTES}. */
  onProgress?: (fraction: number) => void;
  /**
   * Cancels the upload. A file whose bytes have all arrived is stored anyway and
   * the promise resolves: check the signal and delete it (see `xhrUpload`). So
   * does a small file, whose request is left to finish: `fetch` cannot say
   * whether the server has it already.
   */
  signal?: AbortSignal;
}

/** The attachment endpoints over one {@link HttpClient}. */
export function createAttachmentApi(http: HttpClient) {
  /**
   * Upload a file to a conversation.
   * POST /conversations/{conversationId}/attachments (multipart/form-data)
   *
   * Throws on rejection so the caller can surface the server's reason
   * (ATTACHMENT_TOO_LARGE, ATTACHMENT_REJECTED, or a bare 400).
   */
  async function uploadAttachment(
    conversationId: string,
    file: Blob,
    { onProgress, signal }: UploadOptions = {},
  ): Promise<AttachmentResult> {
    const formData = new FormData();
    formData.append("file", file);
    const path = `/conversations/${encodeSegment(conversationId)}/attachments`;
    const init: RequestInit = { method: "POST", body: formData };
    const context = "Attachment upload failed";
    if (onProgress && file.size >= PROGRESS_MIN_BYTES && typeof XMLHttpRequest !== "undefined") {
      const response = await http.request(path, { ...init, signal }, context, xhrUpload(onProgress));
      return (await response.json()) as AttachmentResult;
    }
    signal?.throwIfAborted();
    const result = await http.requestJson<AttachmentResult>(path, init, context);
    if (!result) throw new Error("uploadAttachment: empty response body");
    return result;
  }

  /**
   * Have the SERVER fetch a file from a link and store it; the browser never
   * opens the link. POST /conversations/{conversationId}/attachments/from-url
   *
   * There is no way to stop the server once it has begun, so there is no signal:
   * a caller that no longer wants the file deletes it when this resolves.
   */
  async function uploadAttachmentFromUrl(conversationId: string, url: string): Promise<AttachmentResult> {
    const result = await http.requestJson<AttachmentResult>(
      `/conversations/${encodeSegment(conversationId)}/attachments/from-url`,
      { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ url }) },
      "Attaching a file by link failed",
    );
    if (!result) throw new Error("uploadAttachmentFromUrl: empty response body");
    return result;
  }

  /** The server's effective limits, raw: `loadAttachmentLimits(fetchAttachmentLimits)`. */
  function fetchAttachmentLimits(): Promise<unknown> {
    return http.requestJson<unknown>("/conversations/attachment-limits", undefined, "Failed to read the attachment limits");
  }

  /** Where the background reading of a stored document stands. */
  async function getDocumentStatus(conversationId: string, storageRef: string): Promise<DocumentStatus> {
    const result = await http.requestJson<DocumentStatus>(
      `/conversations/${encodeSegment(conversationId)}/attachments/${encodeSegment(storageRef)}/structure`,
      undefined,
      "Failed to read the document's state",
    );
    if (!result) throw new Error("getDocumentStatus: empty response body");
    return result;
  }

  /** Remove a previously uploaded attachment. */
  async function deleteAttachment(conversationId: string, storageRef: string): Promise<void> {
    await http.request(
      `/conversations/${encodeSegment(conversationId)}/attachments/${encodeSegment(storageRef)}`,
      { method: "DELETE" },
      "Failed to remove attachment",
    );
  }

  return { uploadAttachment, uploadAttachmentFromUrl, fetchAttachmentLimits, getDocumentStatus, deleteAttachment };
}

export type AttachmentApi = ReturnType<typeof createAttachmentApi>;

/** The attachment API over {@link defaultHttp}. */
export const { uploadAttachment, uploadAttachmentFromUrl, fetchAttachmentLimits, getDocumentStatus, deleteAttachment } =
  createAttachmentApi(defaultHttp);
