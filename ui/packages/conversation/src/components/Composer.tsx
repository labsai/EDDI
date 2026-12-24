/* ──────────────────────────────────────────────
   Composer — Auto-growing textarea + send button
   With a secret-mode (lock) toggle for client-initiated secret input.
   ────────────────────────────────────────────── */

import {
  lazy,
  Suspense,
  useState,
  useRef,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useSyncExternalStore,
  type KeyboardEvent,
} from "react";
import { Eye, EyeOff, Link2, LoaderCircle, Lock, LockOpen, Paperclip, SendHorizontal, X } from "lucide-react";
import { isImeComposing } from "./ime";
import type { Translate } from "../i18n/text";
import { useConversationContext } from "../react/context";
import { useConversationText } from "../react/hooks";
import {
  attachmentSizeProblem,
  currentAttachmentLimits,
  deleteAttachment,
  fetchAttachmentLimits,
  fileNameOfUrl,
  largeTypeNames,
  loadAttachmentLimits,
  readingDocument,
  subscribeAttachmentLimits,
  uploadAttachment,
  uploadAttachmentFromUrl,
  type AttachmentResult,
} from "@eddi/core";
import { ApiError, errorPayload } from "@eddi/core";
import { describeAttachmentFailure, describeSizeProblem } from "./attachment-text";

// Only where the server takes large files: not in the widget's first load.
const AttachLinkRow = lazy(() => import("./AttachLinkRow").then((m) => ({ default: m.AttachLinkRow })));
const DocumentReadingNote = lazy(() =>
  import("./DocumentReadingNote").then((m) => ({ default: m.DocumentReadingNote })),
);

/** Delay before the one retry of a failed background attachment delete. */
export const DISCARD_RETRY_MS = 2_000;

/**
 * Delete an attachment nobody will send — removed by the user, or uploaded into
 * a conversation that was abandoned before the upload finished. A background
 * cleanup: the chip is already gone, so there is nothing for the user to act
 * on, and a banner for it would only be noise.
 *
 * A transient failure (network, 5xx, 429) gets one retry. A 4xx means the file
 * is already gone or not ours to delete, so it is not retried. Whatever is
 * still left is logged and lives as long as its conversation does: deleting
 * the conversation, the ended-conversation retention sweep and GDPR erasure
 * all remove its attachments.
 */
export function discardAttachment(conversationId: string, storageRef: string): void {
  const permanent = (err: unknown) =>
    err instanceof ApiError && err.status >= 400 && err.status < 500 && err.status !== 429;
  deleteAttachment(conversationId, storageRef).catch((first: unknown) => {
    if (permanent(first)) return;
    setTimeout(() => {
      deleteAttachment(conversationId, storageRef).catch((second: unknown) => {
        if (permanent(second)) return;
        console.warn(
          `[eddi-chat] could not delete attachment ${storageRef} from conversation ${conversationId}; ` +
            "it is removed with the conversation",
          second,
        );
      });
    }, DISCARD_RETRY_MS);
  });
}

/** Turn an upload failure into copy that names the actual reason. */
function describeUploadFailure(err: unknown, fileName: string, t: Translate): string {
  if (err instanceof ApiError) {
    return describeAttachmentFailure({ status: err.status, ...errorPayload(err) }, fileName, t);
  }
  // What `fetch` and the progress upload reject with when no answer arrived.
  if (err instanceof TypeError) return describeAttachmentFailure({ status: 0 }, fileName, t);
  return t("conversation.attach.failed", { file: fileName });
}

/** A file to send, and how. */
interface UploadItem {
  name: string;
  file?: File;
  byLink?: boolean;
  send: (to: string, options: { onProgress: (p: number) => void; signal: AbortSignal }) => Promise<AttachmentResult>;
}

type Reserved = UploadItem & { id: number; controller: AbortController };

/** A file on its way to the server. */
interface UploadInFlight {
  id: number;
  name: string;
  /** The server fetches it from a link: no bytes to count here. */
  byLink?: boolean;
  /** How much has gone up, 0 to 1, once the browser reports it. */
  progress?: number;
}

export interface ComposerProps {
  onSend: (message: string, isSecret?: boolean) => void;
  disabled?: boolean;
  conversationId?: string | null;
  /**
   * Bumped by the parent when focus should land in the composer — after the
   * agent-requested field it replaced goes away. Not focused on mount: an
   * embedded widget must not grab the host page's focus when it loads.
   */
  focusSignal?: number;
  /** The host's placeholder; the translated default without one. */
  placeholder?: string;
  /** False when the agent switched attachments off (`conversationControls`): no picker. */
  attachments?: boolean;
}

function isCoarsePointer(): boolean {
  return (
    typeof window.matchMedia === "function" &&
    window.matchMedia("(pointer: coarse)").matches
  );
}

export function Composer({
  onSend,
  disabled,
  conversationId,
  focusSignal = 0,
  placeholder,
  attachments = true,
}: ComposerProps) {
  const {
    state: { isProcessing, isSecretMode, pendingAttachments, restoreDraft },
    dispatch,
    composerConversation,
  } = useConversationContext();
  const t = useConversationText();
  /** The text draft. It survives a trip into secret mode and back. */
  const [value, setValue] = useState("");
  /**
   * The masked value while the lock is on — a separate state, never the text
   * draft: switching the lock off must not show a secret in the clear textarea
   * (composer-mode.ts). Dropped whenever the composer leaves secret mode.
   */
  const [secretValue, setSecretValue] = useState("");
  /**
   * Files currently uploading, shown as placeholder chips ahead of the staged
   * ones. Without them a large file over a slow link leaves the composer
   * looking untouched for several seconds. Carries a stable id so resolving a
   * middle entry does not remount every chip after it.
   *
   * Declared up here because sending is blocked while it is non-empty.
   */
  const [uploading, setUploading] = useState<UploadInFlight[]>([]);
  const isUploading = uploading.length > 0;
  const [secretVisible, setSecretVisible] = useState(false);
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  /** Set when a secret send swaps the password field for the textarea. */
  const refocusAfterSecretRef = useRef(false);

  // A focus request can arrive while the composer is disabled or a turn is
  // still running (a quick reply starts one): a disabled textarea cannot take
  // focus, and focusing mid-turn would pop a phone keyboard up over the reply
  // being read. Hold the request until the composer is free again.
  const pendingFocusRef = useRef(false);
  useEffect(() => {
    if (focusSignal > 0) pendingFocusRef.current = true;
  }, [focusSignal]);
  useEffect(() => {
    if (!pendingFocusRef.current || disabled || isProcessing) return;
    pendingFocusRef.current = false;
    textareaRef.current?.focus();
  }, [focusSignal, disabled, isProcessing]);

  // Leaving secret mode unmounts the focused password field; without this the
  // next thing a keyboard user types goes nowhere. However the mode was left —
  // sent, the lock switched off, a new conversation — the secret goes with it.
  useEffect(() => {
    if (isSecretMode) return;
    setSecretValue("");
    setSecretVisible(false);
    if (refocusAfterSecretRef.current) {
      refocusAfterSecretRef.current = false;
      textareaRef.current?.focus();
    }
  }, [isSecretMode]);

  // A turn the server refused (409) was never consumed — put the text back so
  // the user does not have to retype it.
  // A refused secret comes back with the lock on (the reducer turns it on with
  // the draft), so it returns to the masked field, never to the text draft.
  useEffect(() => {
    if (restoreDraft === null) return;
    if (isSecretMode) setSecretValue(restoreDraft);
    else setValue(restoreDraft);
    dispatch({ type: "CLEAR_RESTORE_DRAFT" });
    textareaRef.current?.focus();
    // isSecretMode is read as it is when the draft arrives, not followed.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [restoreDraft, dispatch]);

  const handleSend = useCallback(() => {
    if (disabled || isProcessing || isUploading) return;
    if (isSecretMode) {
      // Sent as typed: whitespace is valid in a password or a token. A secret
      // turn never carries the staged files (the controller keeps them staged).
      if (!secretValue) return;
      onSend(secretValue, true);
      // Leaving secret mode drops the value and the reveal (the effect above).
      refocusAfterSecretRef.current = true;
      dispatch({ type: "TOGGLE_SECRET_MODE" });
      return;
    }
    const trimmed = value.trim();
    // An attachment on its own is a valid turn — the file is the message.
    const hasAttachments = pendingAttachments.length > 0;
    // Sending mid-upload would go out WITHOUT the file: the staged list is
    // still empty, CLEAR_ATTACHMENTS then fires, and the upload lands
    // afterwards as a chip for the NEXT turn — leaving the user looking at an
    // attachment they believe they already sent.
    if (!trimmed && !hasAttachments) return;
    onSend(trimmed, false);
    setValue("");
    if (textareaRef.current) {
      textareaRef.current.style.height = "auto";
    }
  }, [
    value,
    secretValue,
    disabled,
    isProcessing,
    isUploading,
    isSecretMode,
    onSend,
    dispatch,
    pendingAttachments.length,
  ]);

  const handleKeyDown = useCallback(
    (e: KeyboardEvent<HTMLTextAreaElement | HTMLInputElement>) => {
      // Enter that confirms an IME candidate (CJK, many phone keyboards) is not "send".
      // Phone keyboards have no Shift, so on a touch screen Enter in the
      // textarea is a newline and the Send button sends. A single-line field
      // (secret mode) has no newline to give, so Enter still sends there.
      const newlineOnEnter =
        e.currentTarget instanceof HTMLTextAreaElement && isCoarsePointer();
      if (e.key === "Enter" && !e.shiftKey && !isImeComposing(e) && !newlineOnEnter) {
        e.preventDefault();
        handleSend();
      }
    },
    [handleSend],
  );

  const handleInput = useCallback(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(el.scrollHeight, 150)}px`;
  }, []);

  // Size the textarea to whatever the value becomes — typed, cleared on send,
  // or a refused draft put back — before the browser paints.
  useLayoutEffect(handleInput, [value, handleInput]);

  // Switching the lock off drops the masked value and its reveal (the effect
  // above); the text draft is still there.
  const toggleSecretMode = useCallback(() => {
    dispatch({ type: "TOGGLE_SECRET_MODE" });
  }, [dispatch]);

  const canSend =
    (isSecretMode
      ? secretValue.length > 0
      : value.trim().length > 0 || pendingAttachments.length > 0) &&
    !disabled &&
    !isProcessing &&
    !isUploading;

  // ── Attachment upload ──
  const fileInputRef = useRef<HTMLInputElement>(null);
  const attachBtnRef = useRef<HTMLButtonElement>(null);
  const chipsRef = useRef<HTMLDivElement>(null);
  const uploadSeq = useRef(0);
  /** The conversation the composer belongs to right now, for upload continuations. */
  // Synced in the commit itself, not during render and not in a passive
  // effect. Not during render: a render React discards would leave an id the
  // user never saw, and an upload finishing then would be deleted from a
  // conversation that is still open. Not in useEffect: a passive effect can
  // run after the commit, and an upload settling in that gap would still see
  // the old id and stage its file into the new conversation. A layout effect
  // runs synchronously as part of the commit, so no continuation can see a
  // committed conversation change before this ref has followed it.
  //
  // The ref belongs to the ChatProvider, not to this instance (see
  // useComposerConversationRef). The composer is unmounted while an agent's
  // input field is open and remounted afterwards. An upload that settles
  // meanwhile is still staged when the conversation has not changed: the chip
  // is waiting when the composer returns. But when the composer comes back for
  // a NEW conversation, the fresh instance writes the new id here, and the old
  // upload is discarded. Deliberately no cleanup on unmount: an unmount alone
  // does not change the conversation, and clearing the ref would delete a file
  // the user attached to the conversation they are still in.
  const ownConversationRef = useRef<string | null | undefined>(conversationId);
  const currentConversationRef = composerConversation ?? ownConversationRef;
  useLayoutEffect(() => {
    currentConversationRef.current = conversationId;
  }, [conversationId, currentConversationRef]);
  /**
   * Cancels an upload by its id; `conversationId` is where the file is going.
   * `waiting` until a picked file has been checked against the server's limits.
   */
  const uploadsRef = useRef(
    new Map<number, { conversationId: string; controller: AbortController; waiting?: boolean }>(),
  );
  /** Staged files, for a pick that resumes after a wait: its closure is stale by then. */
  const stagedRef = useRef(pendingAttachments.length);
  useLayoutEffect(() => {
    stagedRef.current = pendingAttachments.length;
  }, [pendingAttachments]);
  // A new conversation: nobody will send what is still going up to the old one.
  useLayoutEffect(() => {
    for (const [id, upload] of uploadsRef.current) {
      if (upload.conversationId === conversationId) continue;
      upload.controller.abort();
      // A file still waiting for the limits has no request whose end would drop its chip.
      if (upload.waiting) {
        uploadsRef.current.delete(id);
        setUploading((prev) => prev.filter((u) => u.id !== id));
      }
    }
  }, [conversationId]);

  /** What this server takes: its own answer, or the backend's defaults until it has one. */
  const limits = useSyncExternalStore(subscribeAttachmentLimits, currentAttachmentLimits, currentAttachmentLimits);
  const maxFiles = limits.maxPerTurn;
  // `limits` too: they are forgotten, and asked for again, when the API server changes.
  useEffect(() => {
    if (attachments && conversationId) void loadAttachmentLimits(fetchAttachmentLimits);
  }, [attachments, conversationId, limits]);
  const atCapacity = pendingAttachments.length + uploading.length >= maxFiles;
  const cannotAttach = !conversationId || atCapacity || isProcessing || !!disabled;

  /** The upload just cancelled: its button goes with the chip. */
  const cancelledRef = useRef<number | null>(null);
  useEffect(() => {
    if (cancelledRef.current === null || uploading.some((u) => u.id === cancelledRef.current)) return;
    cancelledRef.current = null;
    // After the commit: the attach button may only now be enabled, or still be at the cap.
    [attachBtnRef.current, textareaRef.current].find((el) => el && !el.disabled)?.focus();
  }, [uploading]);

  const linkBtnRef = useRef<HTMLButtonElement>(null);
  const [linkOpen, setLinkOpen] = useState(false);
  const linkShown = linkOpen && attachments && limits.urlUploads && !isSecretMode;

  /**
   * Assistive-tech announcements.
   *
   * This region is ALWAYS mounted, deliberately. A live region has to exist in
   * the accessibility tree before its content changes — one that appears
   * already populated is not announced — so the conditional chip strip could
   * never announce its own first chip. Upload failures are worse still: they
   * only ever *remove* a placeholder, and the default `aria-relevant` does not
   * cover removals, so nothing at all was being said.
   */
  const [live, setLive] = useState("");
  const announce = useCallback((text: string) => {
    // Re-setting the identical string leaves the DOM untouched, and an
    // unchanged region is not re-announced. Alternate an invisible suffix so
    // the same message twice in a row still speaks.
    setLive((prev) => (prev === text ? `${text}\u200b` : text));
  }, []);

  /** Post a problem into the transcript and speak it. */
  const notify = useCallback(
    (sentence: string) => {
      dispatch({
        type: "ADD_MESSAGE",
        message: {
          id: `error-${Date.now()}-${Math.random()}`,
          role: "agent",
          kind: "notice",
          content: `⚠️ ${sentence}`,
          timestamp: Date.now(),
        },
      });
      announce(sentence);
    },
    [dispatch, announce],
  );

  /**
   * Removing a chip unmounts the focused button. Without this, focus falls to
   * <body> and keyboard/screen-reader users lose their place in the composer.
   */
  const focusAfterRemoveRef = useRef<{ index: number; storageRef: string } | null>(
    null,
  );
  useEffect(() => {
    const pending = focusAfterRemoveRef.current;
    if (pending === null) return;
    // Act only once the removal itself has committed. A commit that changed
    // the list EARLIER (the chip being added) can still have this effect
    // pending when the remove click lands; React flushes it first, and taking
    // the intent there focused the very button about to unmount — so focus
    // fell to <body>. Whether that happened depended on scheduler timing,
    // which is what made the test for this flaky under CPU load.
    if (pendingAttachments.some((a) => a.storageRef === pending.storageRef)) {
      return;
    }
    focusAfterRemoveRef.current = null;
    const idx = pending.index;
    const btns = chipsRef.current?.querySelectorAll<HTMLButtonElement>(
      '[data-testid="attachment-remove"]',
    );
    if (btns && btns.length > 0) btns[Math.min(idx, btns.length - 1)]?.focus();
    else attachBtnRef.current?.focus();
  }, [pendingAttachments]);

  /**
   * One placeholder chip per file, at once: from here on Send waits for them,
   * they count against the cap, and each can be cancelled.
   */
  const reserve = useCallback((to: string, items: UploadItem[], waiting = false): Reserved[] => {
    const reserved = items.map((item) => ({ ...item, id: (uploadSeq.current += 1), controller: new AbortController() }));
    reserved.forEach(({ id, controller }) => uploadsRef.current.set(id, { conversationId: to, controller, waiting }));
    setUploading((prev) => [...prev, ...reserved.map(({ id, name, byLink }) => ({ id, name, byLink }))]);
    return reserved;
  }, []);

  /** Give up a reservation: the file is refused, cancelled, or done. */
  const release = useCallback((id: number) => {
    uploadsRef.current.delete(id);
    setUploading((prev) => prev.filter((u) => u.id !== id));
  }, []);

  /** Upload what is reserved into the open conversation and stage what arrives. */
  const startUploads = useCallback(
    async (started: Reserved[]) => {
      if (!conversationId) return;
      await Promise.all(
        started.map(async ({ id, name, send, controller: { signal } }) => {
          try {
            const result = await send(conversationId, {
              signal,
              onProgress: (progress) =>
                setUploading((prev) => prev.map((u) => (u.id === id ? { ...u, progress } : u))),
            });
            // Cancelled, or a new conversation, while the upload was in flight:
            // the file is stored but nobody will send it. Staging it would
            // attach another conversation's blob to the next message. Drop it
            // and free the quota it took.
            if (signal.aborted || currentConversationRef.current !== conversationId) {
              discardAttachment(conversationId, result.storageRef);
              return;
            }
            // Stage it. The ref reaches the agent as an attachment_N context
            // entry when the next message is sent — embedding it in the message
            // text was silently ignored by the backend.
            dispatch({ type: "ADD_ATTACHMENT", attachment: result });
            // Counted here too, for a pick that resumes before the next commit.
            stagedRef.current += 1;
            announce(
              // A document that is read in the background reaches the agent that way.
              result.forwardableInline === false && !result.processingState
                ? t("conversation.attach.doneLarge", { file: name })
                : t("conversation.attach.done", { file: name }),
            );
          } catch (err) {
            if (!signal.aborted) notify(describeUploadFailure(err, name, t));
          } finally {
            release(id);
          }
        }),
      );
    },
    [t, conversationId, currentConversationRef, dispatch, notify, announce, release],
  );

  const handleAttach = useCallback(
    async (e: React.ChangeEvent<HTMLInputElement>) => {
      const picked = Array.from(e.target.files ?? []);
      // Reset immediately so re-picking the same file still fires a change.
      if (fileInputRef.current) fileInputRef.current.value = "";
      if (!picked.length || !conversationId) return;

      // Reserved first, so that nothing can be sent without these files while
      // limits that are unknown or old are asked for. Fresh ones answer at once.
      const reserved = reserve(
        conversationId,
        picked.map((file) => ({ name: file.name, file, send: (to, options) => uploadAttachment(to, file, options) })),
        true,
      );
      await loadAttachmentLimits(fetchAttachmentLimits);
      // Cancelled meanwhile, or another conversation is open.
      const live = reserved.filter(({ id, controller }) => {
        const keep = !controller.signal.aborted && currentConversationRef.current === conversationId;
        if (!keep) release(id);
        return keep;
      });
      if (!live.length) return;
      const maxFiles = currentAttachmentLimits().maxPerTurn;
      const fitting = live.filter(({ id, file }) => {
        const problem = attachmentSizeProblem(file!);
        if (problem) {
          notify(describeSizeProblem(problem, file!.name, t));
          release(id);
        }
        return !problem;
      });
      if (!fitting.length) return;

      // Room is computed once for the whole batch. Checking one file at a time
      // would let a multi-file pick sail past the cap, and the backend drops
      // the excess server-side — so the UI must not pretend it was sent.
      // Other picks count once they upload, or if they came before this one.
      const others = [...uploadsRef.current].filter(
        ([id, u]) => !u.controller.signal.aborted && (id < reserved[0]!.id || (!u.waiting && id > reserved[reserved.length - 1]!.id)),
      ).length;
      const room = Math.max(0, maxFiles - stagedRef.current - others);
      fitting.slice(room).forEach(({ id }) => release(id));
      if (!room) {
        notify(t("conversation.attach.maxFiles", { max: maxFiles }));
        return;
      }
      const accepted = fitting.slice(0, room);
      accepted.forEach(({ id }) => (uploadsRef.current.get(id)!.waiting = false));
      if (accepted.length < fitting.length) {
        // Name the casualties: slice() keeps FileList order, which is
        // OS-determined, so "2 not attached" leaves the user guessing which.
        notify(
          `${t("conversation.attach.maxFiles", { max: maxFiles })} ` +
            t("conversation.attach.notAttached", {
              files: fitting
                .slice(room)
                .map((f) => f.name)
                .join(", "),
            }),
        );
      }
      await startUploads(accepted);
    },
    [t, conversationId, currentConversationRef, notify, reserve, release, startUploads],
  );

  const closeLink = useCallback(() => {
    setLinkOpen(false);
    linkBtnRef.current?.focus();
  }, []);

  // A turn under way or a disabled composer closes the field: nothing may be attached then.
  useEffect(() => {
    if (disabled || isProcessing) setLinkOpen(false);
  }, [disabled, isProcessing]);

  const handleAddLink = useCallback(
    (url: string) => {
      // Files picked while the field was open may have taken the last slot.
      if (atCapacity) {
        notify(t("conversation.attach.maxFiles", { max: maxFiles }));
        return;
      }
      if (cannotAttach) return;
      closeLink();
      const link: UploadItem = { name: fileNameOfUrl(url), byLink: true, send: (to) => uploadAttachmentFromUrl(to, url) };
      void startUploads(reserve(conversationId!, [link]));
    },
    [atCapacity, cannotAttach, closeLink, conversationId, maxFiles, notify, reserve, startUploads, t],
  );

  const cancelUpload = useCallback(
    (upload: UploadInFlight) => {
      uploadsRef.current.get(upload.id)?.controller.abort();
      setUploading((prev) => prev.filter((u) => u.id !== upload.id));
      announce(t("conversation.attach.cancelled", { file: upload.name }));
      cancelledRef.current = upload.id;
    },
    [announce, t],
  );

  /** File names staged more than once, so their remove buttons can disambiguate. */
  const duplicateNames = useMemo(() => {
    const seen = new Set<string>();
    const dupes = new Set<string>();
    for (const a of pendingAttachments) {
      if (seen.has(a.fileName)) dupes.add(a.fileName);
      else seen.add(a.fileName);
    }
    return dupes;
  }, [pendingAttachments]);

  const handleRemoveAttachment = useCallback(
    (a: AttachmentResult, index: number) => {
      const { storageRef, fileName } = a;
      focusAfterRemoveRef.current = { index, storageRef };
      // Delete server-side too. Only unsent attachments are removable here, so
      // this can never orphan a blob a sent turn still references — whereas
      // skipping it leaves the file in the store for the life of the
      // conversation, counting against the per-conversation file and byte
      // quotas until the user can no longer attach anything at all.
      // The chip goes regardless of what the server says; discardAttachment
      // retries a transient failure once and logs what is left.
      // Prefer the id the upload reported over whatever is current now.
      const owner = a.conversationId ?? conversationId;
      if (owner) {
        discardAttachment(owner, storageRef);
      }
      dispatch({ type: "REMOVE_ATTACHMENT", storageRef });
      announce(t("conversation.attach.removed", { file: fileName }));
    },
    [conversationId, dispatch, announce, t],
  );

  return (
    <div className="chat-input-wrapper">
      {/* Always mounted — see `announce`. */}
      <div className="chat-sr-only" role="status" aria-live="polite" data-testid="chat-live">
        {live}
      </div>

      {(pendingAttachments.length > 0 || isUploading) && (
        <div className="chat-attachments" data-testid="attachment-chips" ref={chipsRef}>
          {pendingAttachments.map((a, i) => {
            const reading = readingDocument(a);
            const tooLarge = a.forwardableInline === false && !reading;
            return (
            <span
              key={a.storageRef}
              className={
                tooLarge
                  ? "chat-attachments__chip chat-attachments__chip--warn"
                  : "chat-attachments__chip"
              }
              data-testid="attachment-chip"
            >
              <span className="chat-attachments__name">
                <Paperclip className="chat-attachments__icon" size="1em" /> {a.fileName}
              </span>
              <button
                type="button"
                className="chat-attachments__remove"
                onClick={() => handleRemoveAttachment(a, i)}
                // Two files can share a name; a bare "Remove report.pdf" twice
                // gives a screen-reader user no way to tell them apart.
                aria-label={
                  duplicateNames.has(a.fileName)
                    ? t("conversation.attach.removeNth", {
                        file: a.fileName,
                        n: i + 1,
                        total: pendingAttachments.length,
                      })
                    : t("conversation.attach.remove", { file: a.fileName })
                }
                aria-describedby={tooLarge ? `warn-${a.storageRef}` : undefined}
                data-testid="attachment-remove"
              >
                <X size="1em" />
              </button>
              {/* Last, so it takes its own row below the name — see the CSS. */}
              {reading && (
                <Suspense fallback={null}>
                  <DocumentReadingNote document={reading} className="chat-attachments__reading" />
                </Suspense>
              )}
              {tooLarge && (
                <span
                  id={`warn-${a.storageRef}`}
                  className="chat-attachments__warn"
                  data-testid="attachment-warn"
                >
                  {t("conversation.attach.chipLarge")}
                </span>
              )}
            </span>
            );
          })}
          {uploading.map((u) => {
            const percent = u.progress === undefined ? null : Math.round(u.progress * 100);
            return (
            <span
              key={`uploading-${u.id}`}
              className="chat-attachments__chip chat-attachments__chip--uploading"
              aria-busy="true"
              data-testid="attachment-chip-uploading"
            >
              <span className="chat-attachments__name">
                <LoaderCircle className="chat-attachments__icon chat-icon-spin" size="1em" /> {u.name}
              </span>
              <button
                type="button"
                className="chat-attachments__remove"
                onClick={() => cancelUpload(u)}
                title={t("conversation.attach.linkCancel")}
                aria-label={t("conversation.attach.cancel", { file: u.name })}
                data-testid="attachment-cancel"
              >
                <X size="1em" />
              </button>
              {u.byLink || percent !== null ? (
                <span className="chat-attachments__reading" data-testid="attachment-status">
                  {u.byLink
                    ? t("conversation.attach.fetching")
                    : percent === 100
                      ? t("conversation.attach.storing")
                      : t("conversation.attach.percent", { percent: percent ?? 0 })}
                </span>
              ) : (
                // A small file is up before a number could say anything.
                <span className="chat-sr-only">{t("conversation.attach.uploading")}</span>
              )}
              {percent !== null && (
                <span
                  className="chat-attachments__progress"
                  role="progressbar"
                  aria-label={t("conversation.attach.progress", { file: u.name })}
                  aria-valuemin={0}
                  aria-valuemax={100}
                  aria-valuenow={percent}
                  data-testid="attachment-progress"
                >
                  <span style={{ width: `${percent}%` }} />
                </span>
              )}
            </span>
            );
          })}
        </div>
      )}
      {linkShown && (
        <Suspense fallback={null}>
          <AttachLinkRow onAdd={handleAddLink} onClose={closeLink} />
        </Suspense>
      )}
    <div className={attachments && limits.urlUploads ? "chat-input chat-input--link" : "chat-input"}>
      {attachments && (
      <>
      {/* Hidden file input for attachments */}
      <input
        ref={fileInputRef}
        type="file"
        multiple
        style={{ display: "none" }}
        onChange={handleAttach}
        data-testid="chat-file-input"
      />
      {/* Attach button */}
      <button
        ref={attachBtnRef}
        type="button"
        className="chat-input__attach"
        onClick={() => fileInputRef.current?.click()}
        // Gate on the cap, not on "an upload is running" — blocking the whole
        // button while one large file uploads defeats the parallel batch.
        disabled={cannotAttach}
        title={
          atCapacity
            ? t("conversation.input.attachLimit", { max: maxFiles })
            : t("conversation.input.attach")
        }
        data-testid="chat-attach-btn"
        aria-label={isUploading ? t("conversation.input.attachBusy") : t("conversation.input.attach")}
      >
        {isUploading ? (
          <LoaderCircle className="chat-icon-spin" size="1em" />
        ) : (
          <Paperclip size="1em" />
        )}
      </button>
      {limits.urlUploads && (
        <button
          ref={linkBtnRef}
          type="button"
          className="chat-input__attach"
          onClick={() => setLinkOpen((v) => !v)}
          disabled={cannotAttach || isSecretMode}
          aria-expanded={linkShown}
          title={t("conversation.attach.byLink", { types: largeTypeNames(limits) || "PDF" })}
          aria-label={t("conversation.attach.byLink", { types: largeTypeNames(limits) || "PDF" })}
          data-testid="attach-link-btn"
        >
          <Link2 size="1em" />
        </button>
      )}
      </>
      )}
      {/* Secret mode toggle */}
      <button
        type="button"
        className={`chat-input__secret-toggle ${isSecretMode ? "chat-input__secret-toggle--active" : ""}`}
        onClick={toggleSecretMode}
        // The label is fixed and the state is aria-pressed, so a screen reader
        // hears "Secret mode, toggle button, pressed" instead of a verb that
        // flips. A turn in flight keeps the mode it was sent with.
        disabled={isProcessing}
        title={isSecretMode ? t("conversation.input.secretOn") : t("conversation.input.secretOff")}
        data-testid="chat-secret-toggle"
        aria-label={t("conversation.input.secretToggle")}
        aria-pressed={isSecretMode}
      >
        {isSecretMode ? <Lock size="1em" /> : <LockOpen size="1em" />}
      </button>

      {isSecretMode ? (
        /* Secret mode: password input with eye toggle */
        <div className="chat-input__secret-wrapper">
          <input
            type={secretVisible ? "text" : "password"}
            data-testid="chat-input"
            value={secretValue}
            onChange={(e) => setSecretValue(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={t("conversation.input.secretPlaceholder")}
            disabled={disabled}
            aria-label={t("conversation.input.label")}
            className="chat-input__secret-field"
            autoComplete="off"
          />
          <button
            type="button"
            className="chat-input__eye-toggle"
            onClick={() => setSecretVisible((v) => !v)}
            title={secretVisible ? t("conversation.input.hide") : t("conversation.input.show")}
            aria-label={secretVisible ? t("conversation.input.secretHide") : t("conversation.input.secretShow")}
            data-testid="chat-eye-toggle"
          >
            {/* Shows the action, like the aria-label: an open eye reveals. */}
            {secretVisible ? <EyeOff size="1em" /> : <Eye size="1em" />}
          </button>
        </div>
      ) : (
        /* Normal mode: auto-growing textarea */
        <textarea
          ref={textareaRef}
          data-testid="chat-input"
          value={value}
          onChange={(e) => setValue(e.target.value)}
          onKeyDown={handleKeyDown}
          placeholder={
            placeholder || t("conversation.input.placeholder")
          }
          aria-label={t("conversation.input.label")}
          disabled={disabled}
          rows={1}
          className="chat-input__textarea"
        />
      )}

      <button
        data-testid="chat-send"
        onClick={handleSend}
        disabled={!canSend}
        className={`chat-input__send ${canSend ? "chat-input__send--active" : "chat-input__send--disabled"}`}
        aria-label={t("conversation.input.send")}
      >
        {isProcessing ? (
          <span className="chat-input__spinner" />
        ) : (
          <SendHorizontal size="1em" />
        )}
      </button>
    </div>
    </div>
  );
}
