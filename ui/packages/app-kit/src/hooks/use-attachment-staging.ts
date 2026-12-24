/**
 * Shared attachment staging for chat inputs — pick/paste files, upload them to
 * the conversation, track chips through upload → ready/error, and hand the
 * ready set to the send path.
 *
 * Extracted from chat-panel so the operator chat (and any future chat surface)
 * shares one proven implementation instead of re-growing its own: the per-turn
 * cap, StrictMode-safe object-URL lifecycle, conversation-switch reset and
 * unmount cleanup all live here.
 */
import { useCallback, useEffect, useRef, useState } from "react";
import { toast } from "sonner";
import { useTranslation } from "react-i18next";
import {
  attachmentSizeProblem,
  currentAttachmentLimits,
  fileNameOfUrl,
  loadAttachmentLimits,
  readingDocument,
} from "@eddi/core";
import { describeAttachmentFailure, describeSizeProblem } from "@eddi/conversation";
import { useConversationTranslate } from "@eddi/conversation/i18next";
import {
  AttachmentError,
  UPLOAD_CANCELLED,
  deleteAttachment,
  fetchAttachmentLimits,
  isImageMime,
  uploadAttachment,
  uploadAttachmentFromUrl,
  type AttachmentRef,
  type AttachmentResult,
} from "../lib/api/attachments";
import { useAttachmentLimits } from "./use-attachment-limits";

/** A file the user picked or a link they added, tracked through upload → ready/error. */
export interface PendingAttachment {
  id: string;
  /** The picked file; absent for one added by link. */
  file?: File;
  /** The link the server fetches the file from; absent for a picked file. */
  url?: string;
  /** Object URL for image previews. */
  previewUrl?: string;
  status: "uploading" | "ready" | "error";
  /** How much of the file has gone up, 0 to 1, while uploading (when the browser reports it). */
  progress?: number;
  result?: AttachmentResult;
  error?: string;
  /** False when trying the same file again cannot help (too large, wrong type). */
  canRetry?: boolean;
}

/** The name a chip shows. */
export function attachmentName(a: PendingAttachment): string {
  return a.file?.name ?? (a.result?.fileName || fileNameOfUrl(a.url ?? ""));
}

/** A pending attachment whose upload completed — safe to forward on a turn. */
export type ReadyAttachment = PendingAttachment & { result: AttachmentResult };

/** A ready attachment as a turn sends it and its message shows it. */
export function toSentAttachment(a: ReadyAttachment): AttachmentRef & { previewUrl?: string } {
  const reading = readingDocument(a.result);
  return {
    storageRef: a.result.storageRef,
    fileName: a.result.fileName || attachmentName(a),
    mimeType: a.result.mimeType || a.file?.type || "application/octet-stream",
    sizeBytes: a.result.sizeBytes ?? a.file?.size,
    forwardableInline: a.result.forwardableInline,
    previewUrl: a.previewUrl,
    ...(reading ? { reading } : {}),
  };
}

/** Refusals the same file meets again on every try. */
const FINAL_CODES = new Set(["ATTACHMENT_TOO_LARGE", "ATTACHMENT_TYPE_NOT_ALLOWED", "URL_UPLOAD_DISABLED"]);

/**
 * Files carried by a paste event (screenshots via Ctrl/Cmd+V, files copied
 * from the OS). Empty when the clipboard holds only text — callers must then
 * leave the event alone so normal text paste keeps working.
 */
export function filesFromClipboard(e: React.ClipboardEvent): File[] {
  return Array.from(e.clipboardData?.files ?? []);
}

/** Whether a drag carries files (vs. text/selection drags, which chat drop
 *  zones must ignore so in-page text dragging keeps working). */
function dragHasFiles(e: React.DragEvent): boolean {
  return Array.from(e.dataTransfer?.types ?? []).includes("Files");
}

export interface FileDropZone {
  /** True while a file drag hovers the zone — render the drop overlay. */
  isDragOver: boolean;
  /** Spread onto the drop-zone container element. */
  dropHandlers: {
    onDragEnter?: (e: React.DragEvent) => void;
    onDragOver?: (e: React.DragEvent) => void;
    onDragLeave?: (e: React.DragEvent) => void;
    onDrop?: (e: React.DragEvent) => void;
  };
}

/**
 * Turn a container into a file drop zone feeding {@link AttachmentStaging}'s
 * `stageFiles` (or any file consumer).
 *
 * The enter/leave depth counter exists because dragenter/dragleave fire for
 * every child element crossed — without it the overlay flickers off the moment
 * the cursor moves from the container onto a message bubble. Non-file drags
 * (text selections) pass through untouched.
 */
export function useFileDrop(enabled: boolean, onFiles: (files: File[]) => void): FileDropZone {
  const [isDragOver, setIsDragOver] = useState(false);
  const depth = useRef(0);

  // Disabling mid-drag (e.g. secret mode toggled on) must not strand the
  // overlay in its "on" state.
  useEffect(() => {
    if (!enabled) {
      depth.current = 0;
      setIsDragOver(false);
    }
  }, [enabled]);

  const onDragEnter = useCallback((e: React.DragEvent) => {
    if (!dragHasFiles(e)) return;
    e.preventDefault();
    depth.current += 1;
    setIsDragOver(true);
  }, []);
  const onDragOver = useCallback((e: React.DragEvent) => {
    // preventDefault is what makes the element a legal drop target at all.
    if (dragHasFiles(e)) e.preventDefault();
  }, []);
  const onDragLeave = useCallback((e: React.DragEvent) => {
    if (!dragHasFiles(e)) return;
    depth.current = Math.max(0, depth.current - 1);
    if (depth.current === 0) setIsDragOver(false);
  }, []);
  const onDrop = useCallback(
    (e: React.DragEvent) => {
      if (!dragHasFiles(e)) return;
      e.preventDefault();
      depth.current = 0;
      setIsDragOver(false);
      const files = Array.from(e.dataTransfer.files);
      if (files.length) onFiles(files);
    },
    [onFiles],
  );

  // A disabled zone still needs inert handlers: without preventDefault the
  // browser's default file-drop NAVIGATES the tab to the dropped file, losing
  // the whole app state — strictly worse than a drop that does nothing.
  const swallowFileDrag = useCallback((e: React.DragEvent) => {
    if (dragHasFiles(e)) e.preventDefault();
  }, []);

  if (!enabled) {
    return { isDragOver: false, dropHandlers: { onDragOver: swallowFileDrag, onDrop: swallowFileDrag } };
  }
  return { isDragOver, dropHandlers: { onDragEnter, onDragOver, onDragLeave, onDrop } };
}

export interface AttachmentStaging {
  pendingAttachments: PendingAttachment[];
  isUploading: boolean;
  hasReadyAttachment: boolean;
  /** Stage files from any source (picker, paste, drop) and upload them. */
  stageFiles: (files: File[]) => Promise<void>;
  /** Have the server fetch a file from a link. */
  stageUrl: (url: string) => Promise<void>;
  /** Whether this server takes files by link; without it no such control is shown. */
  canAddByLink: boolean;
  /** Picker adapter: stages the input's files and clears it for re-selection. */
  handleFileInput: (e: React.ChangeEvent<HTMLInputElement>) => Promise<void>;
  /** Discard one staged chip (frees preview, best-effort deletes the blob). */
  removeAttachment: (id: string) => void;
  /** Discard everything staged (e.g. secret mode switching on). */
  discardAll: () => void;
  /** Upload a chip that failed again, into the same conversation. */
  retryAttachment: (id: string) => void;
  /**
   * Drain the ready set for a send: returns the successfully-uploaded entries
   * and clears the staging area. Preview URLs of returned entries stay alive —
   * the sent bubble takes them over; errored chips' previews are freed.
   */
  takeForSend: () => ReadyAttachment[];
}

/**
 * @param conversationId
 *            the conversation uploads are addressed to; staged chips are reset
 *            whenever it changes so a storageRef never crosses conversations.
 * @param ensureConversation
 *            optional lazy-create: surfaces whose conversation starts on first
 *            send (the operator) pass this so attaching a file BEFORE the
 *            first message creates the conversation to upload into. Without it,
 *            staging while `conversationId` is null is a no-op.
 */
export function useAttachmentStaging(
  conversationId: string | null | undefined,
  ensureConversation?: () => Promise<string>,
): AttachmentStaging {
  const { t } = useTranslation();
  const say = useConversationTranslate();
  const { urlUploads } = useAttachmentLimits(Boolean(conversationId || ensureConversation));
  const [pendingAttachments, setPendingAttachments] = useState<PendingAttachment[]>([]);
  // Picks still waiting for the conversation they upload into: no chip yet, but
  // a send now would go without them.
  const [waiting, setWaiting] = useState(0);
  const isUploading = waiting > 0 || pendingAttachments.some((a) => a.status === "uploading");
  const hasReadyAttachment = pendingAttachments.some((a) => a.status === "ready");

  // Mirror the pending list in a ref so stageFiles can read a live count (for
  // the per-turn cap) without being re-created on every change.
  const pendingRef = useRef(pendingAttachments);
  useEffect(() => {
    pendingRef.current = pendingAttachments;
  }, [pendingAttachments]);

  // The id uploads actually target. Kept in a ref so a lazy-created id is
  // visible to discard (blob deletes) before the store re-render propagates.
  const conversationIdRef = useRef<string | null | undefined>(conversationId);
  useEffect(() => {
    conversationIdRef.current = conversationId;
  }, [conversationId]);

  // The id stageFiles itself lazily created, when any. The conversation-switch
  // reset below must NOT treat that id arriving as the prop as a switch — it
  // is the very conversation the staged chips were uploaded to.
  const lazyCreatedIdRef = useRef<string | null>(null);

  // In-flight uploads by chip id, so a chip that is removed, dropped, or left
  // behind (conversation switch, unmount) can have its request aborted.
  const uploadsRef = useRef(new Map<string, AbortController>());
  const abortUpload = useCallback((id: string) => {
    uploadsRef.current.get(id)?.abort();
    uploadsRef.current.delete(id);
  }, []);

  // Discard a staged attachment: free its object URL and best-effort delete
  // the uploaded blob server-side. Runs OUTSIDE any state updater (StrictMode
  // double-invokes updaters, which would double-fire the revoke / DELETE).
  const discardPending = useCallback((a: PendingAttachment) => {
    // A chip still uploading: stop the request. Its handlers see the abort and
    // stay silent; a blob that landed in the meantime is deleted by uploadEntry.
    if (a.status === "uploading") abortUpload(a.id);
    if (a.previewUrl) URL.revokeObjectURL(a.previewUrl);
    const targetConversation = a.result?.conversationId ?? conversationIdRef.current;
    if (a.status === "ready" && a.result && targetConversation) {
      deleteAttachment(targetConversation, a.result.storageRef).catch(() => {});
    }
  }, [abortUpload]);

  // Reset pending attachments whenever the conversation changes, so a
  // storageRef uploaded to a previous conversation is never sent to a new one.
  // Full discard, not a bare revoke: ready chips' blobs are best-effort
  // DELETEd server-side too (discardPending targets a.result.conversationId,
  // i.e. the conversation they were uploaded to), matching what removing a
  // chip by hand does — otherwise every conversation switch with staged files
  // orphans blobs on the server.
  useEffect(() => {
    // A lazily-created conversation's id propagating back as the prop is not a
    // switch — the staged chips were uploaded to exactly this conversation and
    // must survive it.
    if (conversationId && conversationId === lazyCreatedIdRef.current) {
      lazyCreatedIdRef.current = null;
      return;
    }
    const previous = pendingRef.current;
    if (previous.length === 0) return;
    pendingRef.current = [];
    previous.forEach(discardPending);
    setPendingAttachments([]);
  }, [conversationId, discardPending]);

  // Free any unsent preview URLs if the surface unmounts (route change / input
  // swap) — those transitions don't change conversationId.
  useEffect(
    () => () => {
      pendingRef.current.forEach((a) => a.previewUrl && URL.revokeObjectURL(a.previewUrl));
    },
    [],
  );
  // Abort whatever is still uploading when the surface unmounts. A stageFiles
  // still waiting on ensureConversation has no controller yet; the flag stops
  // it from starting an upload nothing could remove afterwards.
  const unmountedRef = useRef(false);
  useEffect(() => {
    const uploads = uploadsRef.current;
    unmountedRef.current = false;
    return () => {
      unmountedRef.current = true;
      uploads.forEach((c) => c.abort());
      uploads.clear();
    };
  }, []);

  /** Refuse files past the per-turn cap, with the reason; returns the free slots. */
  const roomFor = useCallback(
    (wanted: number): number => {
      // Errored chips don't get forwarded, so they don't consume a slot.
      const active = pendingRef.current.filter((a) => a.status !== "error").length;
      const max = currentAttachmentLimits().maxPerTurn;
      const room = Math.max(0, max - active);
      if (wanted > room) {
        toast.error(t("chat.attachLimit", "You can attach up to {{max}} files per message.", { max }));
      }
      return room;
    },
    [t],
  );

  /** Upload one chip, tracking its progress, then mark it ready or failed (with the reason). */
  const uploadEntry = useCallback(
    async (targetId: string, entry: PendingAttachment) => {
      const controller = new AbortController();
      uploadsRef.current.set(entry.id, controller);
      const update = (patch: Partial<PendingAttachment>) => {
        if (controller.signal.aborted) return;
        pendingRef.current = pendingRef.current.map((a) => (a.id === entry.id ? { ...a, ...patch } : a));
        setPendingAttachments((prev) => prev.map((a) => (a.id === entry.id ? { ...a, ...patch } : a)));
      };
      try {
        const { file, url } = entry;
        if (file) {
          // A retry may come long after the pick: the limits may be old by now.
          await loadAttachmentLimits(fetchAttachmentLimits);
          if (controller.signal.aborted) return;
          const problem = attachmentSizeProblem(file);
          if (problem) {
            const message = describeSizeProblem(problem, file.name, say);
            update({ status: "error", error: message, canRetry: false });
            toast.error(message);
            return;
          }
        }
        const result = file
          ? await uploadAttachment(targetId, file, (progress) => update({ progress }), controller.signal)
          : await uploadAttachmentFromUrl(targetId, url ?? "");
        if (controller.signal.aborted) {
          // The chip was discarded while the reply was on its way: the file is
          // stored but nothing refers to it, so remove it again.
          deleteAttachment(result.conversationId ?? targetId, result.storageRef).catch(() => {});
          return;
        }
        update({ status: "ready", result, progress: 1 });
        // A document that is read in the background reaches the agent that way,
        // and its chip says how far the reading is.
        if (result.forwardableInline === false && !result.processingState) {
          toast.warning(
            t(
              "chat.attachTooLargeToForward",
              "{{name}} is stored but too large to send to the model inline.",
              { name: result.fileName || attachmentName(entry) },
            ),
          );
        }
      } catch (err) {
        // Cancelled by the user (removed, switched away, unmounted): not an error.
        if (controller.signal.aborted || (err instanceof AttachmentError && err.code === UPLOAD_CANCELLED)) return;
        const message =
          err instanceof AttachmentError
            ? describeAttachmentFailure(
                { status: err.status, code: err.code, message: err.serverMessage, quota: err.quota },
                attachmentName(entry),
                say,
              )
            : t("chat.attachError", "Failed to upload file");
        const final = err instanceof AttachmentError && FINAL_CODES.has(err.code ?? "");
        update({ status: "error", error: message, canRetry: !final });
        toast.error(message);
      } finally {
        if (uploadsRef.current.get(entry.id) === controller) uploadsRef.current.delete(entry.id);
      }
    },
    [t, say],
  );

  /** The conversation to upload into, created when the surface starts it lazily; null when there is none. */
  const uploadTarget = useCallback(async (): Promise<string | null> => {
    if (conversationIdRef.current) return conversationIdRef.current;
    if (!ensureConversation) return null;
    try {
      const created = await ensureConversation();
      if (unmountedRef.current) return null;
      conversationIdRef.current = created;
      lazyCreatedIdRef.current = created;
      return created;
    } catch {
      toast.error(t("chat.attachError", "Failed to upload file"));
      return null;
    }
  }, [ensureConversation, t]);

  /** Show new chips and upload them. */
  const uploadEntries = useCallback(
    async (targetId: string, entries: PendingAttachment[]) => {
      pendingRef.current = [...pendingRef.current, ...entries];
      setPendingAttachments((prev) => [...prev, ...entries]);
      await Promise.all(entries.map((entry) => uploadEntry(targetId, entry)));
    },
    [uploadEntry],
  );

  /** Moves on a discard, so that a pick still waiting then is dropped with the rest. */
  const discardsRef = useRef(0);

  /**
   * Run `start` once there is a conversation to upload into and the server's
   * limits are fresh. Until its chips are up (`start` adds them before it first
   * awaits), this counts as uploading.
   */
  const whenTargeted = useCallback(
    async (start: (targetId: string) => Promise<void> | undefined) => {
      let upload: Promise<void> | undefined;
      setWaiting((n) => n + 1);
      const discards = discardsRef.current;
      try {
        const targetId = await uploadTarget();
        if (targetId) {
          await loadAttachmentLimits(fetchAttachmentLimits);
          // Discarded, left or unmounted while waiting.
          const stale = unmountedRef.current || conversationIdRef.current !== targetId;
          if (!stale && discards === discardsRef.current) upload = start(targetId);
        }
      } finally {
        setWaiting((n) => n - 1);
      }
      await upload;
    },
    [uploadTarget],
  );

  const stageFiles = useCallback(
    async (files: File[]) => {
      if (!files.length) return;
      await whenTargeted((targetId) => {
        // Enforce the per-turn cap up front against the live count.
        const accepted = files.slice(0, roomFor(files.length));
        if (!accepted.length) return undefined;

        // Build entries once — object URLs are created here, never inside a
        // state updater (StrictMode double-invokes updaters and would orphan a
        // blob URL).
        const entries: PendingAttachment[] = accepted.map((file, i) => ({
          id: `att-${Date.now()}-${i}-${Math.random().toString(36).slice(2)}`,
          file,
          previewUrl: isImageMime(file.type) ? URL.createObjectURL(file) : undefined,
          status: "uploading",
        }));
        return uploadEntries(targetId, entries);
      });
    },
    [whenTargeted, roomFor, uploadEntries],
  );

  const stageUrl = useCallback(
    async (url: string) => {
      await whenTargeted((targetId) => {
        if (roomFor(1) < 1) return undefined;
        const id = `att-${Date.now()}-${Math.random().toString(36).slice(2)}`;
        return uploadEntries(targetId, [{ id, url: url.trim(), status: "uploading" }]);
      });
    },
    [whenTargeted, roomFor, uploadEntries],
  );

  const retryAttachment = useCallback(
    (id: string) => {
      const entry = pendingRef.current.find((a) => a.id === id && a.status === "error");
      const targetId = conversationIdRef.current;
      if (!entry || !targetId) return;
      // The cap holds on a retry too: a chip that failed gave its slot up, and
      // another file may have taken it since. Past the cap the file would show
      // as attached but never reach the agent.
      if (roomFor(1) < 1) return;
      const again: PendingAttachment = { ...entry, status: "uploading", progress: 0, error: undefined };
      pendingRef.current = pendingRef.current.map((a) => (a.id === id ? again : a));
      setPendingAttachments((prev) => prev.map((a) => (a.id === id ? again : a)));
      void uploadEntry(targetId, again);
    },
    [roomFor, uploadEntry],
  );

  const handleFileInput = useCallback(
    async (e: React.ChangeEvent<HTMLInputElement>) => {
      const files = Array.from(e.target.files ?? []);
      // Clear before the async work so picking the same file again re-fires.
      e.target.value = "";
      await stageFiles(files);
    },
    [stageFiles],
  );

  const removeAttachment = useCallback(
    (id: string) => {
      const target = pendingRef.current.find((a) => a.id === id);
      if (target) discardPending(target);
      pendingRef.current = pendingRef.current.filter((a) => a.id !== id);
      setPendingAttachments((prev) => prev.filter((a) => a.id !== id));
    },
    [discardPending],
  );

  const discardAll = useCallback(() => {
    discardsRef.current += 1;
    pendingRef.current.forEach(discardPending);
    pendingRef.current = [];
    setPendingAttachments([]);
  }, [discardPending]);

  const takeForSend = useCallback((): ReadyAttachment[] => {
    const ready = pendingRef.current.filter(
      (a): a is ReadyAttachment => a.status === "ready" && !!a.result,
    );
    // Ready entries hand their preview URL to the sent message (kept alive for
    // the bubble thumbnail); free the URLs of any not-forwarded (errored or
    // still-uploading) chips being dropped here so they don't leak.
    const forwarded = new Set(ready.map((a) => a.previewUrl).filter(Boolean));
    pendingRef.current.forEach((a) => {
      if (a.previewUrl && !forwarded.has(a.previewUrl)) URL.revokeObjectURL(a.previewUrl);
      if (a.status === "uploading") abortUpload(a.id);
    });
    pendingRef.current = [];
    setPendingAttachments([]);
    return ready;
  }, [abortUpload]);

  return {
    pendingAttachments,
    isUploading,
    hasReadyAttachment,
    stageFiles,
    stageUrl,
    canAddByLink: urlUploads,
    handleFileInput,
    removeAttachment,
    discardAll,
    retryAttachment,
    takeForSend,
  };
}
