/**
 * A single pending-attachment chip: thumbnail/icon, name, size, status +
 * remove or cancel. Shared between the chat panel and the operator chat — moved out of
 * chat-panel when the operator input gained attachments.
 */
import { lazy, Suspense } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle, FileText, Loader2, Paperclip, RotateCcw, X } from "lucide-react";
import { readingDocument, type DocumentStatus, type ReadingDocument } from "@eddi/core";
import { ManagerConversationText, useConversationTranslate } from "@eddi/conversation/i18next";
import { formatBytes, getDocumentStatus, isImageMime } from "../../lib/api/attachments";
import { attachmentName, type PendingAttachment } from "../../hooks/use-attachment-staging";
import { cn } from "../../lib/utils";

// Only a large document has one: not in an app's first load.
const DocumentReadingNote = lazy(() =>
  import("@eddi/conversation/reading-note").then((m) => ({ default: m.DocumentReadingNote })),
);

/**
 * Full-container overlay shown while a file drag hovers a chat drop zone.
 * The container must be `position: relative`; pointer events pass through so
 * the drop lands on the container's own handlers.
 */
export function FileDropOverlay() {
  const { t } = useTranslation();
  return (
    <div
      className="pointer-events-none absolute inset-0 z-20 flex items-center justify-center rounded-xl border-2 border-dashed border-primary bg-background/80"
      data-testid="file-drop-overlay"
      // Purely visual drag affordance for a pointer interaction — announcing
      // it would only interrupt the adjacent aria-live transcript.
      aria-hidden="true"
    >
      <div className="flex items-center gap-2 text-sm font-medium text-primary">
        <Paperclip className="h-5 w-5" />
        {t("chat.dropToAttach", "Drop files to attach")}
      </div>
    </div>
  );
}

/** "Being read · 300 of 1200 pages", under a large document's chip. */
export function AttachmentReadingNote({
  document,
  sent,
  current,
  className,
}: {
  document: ReadingDocument;
  /** The file was sent with a message (see `DocumentReadingNote`). */
  sent?: boolean;
  /** What the server answered just now (see `DocumentReadingNote`). */
  current?: DocumentStatus;
  className?: string;
}) {
  return (
    <ManagerConversationText>
      <Suspense fallback={null}>
        <DocumentReadingNote
          document={document}
          sent={sent}
          current={current}
          read={getDocumentStatus}
          className={cn("[&>svg]:inline-block", className)}
          spinClassName="animate-spin"
        />
      </Suspense>
    </ManagerConversationText>
  );
}

export function PendingAttachmentChip({
  att,
  onRemove,
  onRetry,
}: {
  att: PendingAttachment;
  onRemove: () => void;
  /** Offered on a chip whose upload failed. */
  onRetry?: () => void;
}) {
  const { t } = useTranslation();
  const say = useConversationTranslate();
  const name = attachmentName(att);
  const isUploading = att.status === "uploading";
  const reading = att.result && readingDocument(att.result);
  const isImage = isImageMime(att.file?.type) && att.previewUrl;
  const isError = att.status === "error";
  const percent = isUploading && att.progress !== undefined ? Math.round(att.progress * 100) : null;

  const statusText = () => {
    if (isError) return att.error ?? t("chat.attachError", "Failed to upload file");
    if (!isUploading) return formatBytes(att.result?.sizeBytes ?? att.file?.size);
    if (att.url) return say("conversation.attach.fetching");
    // Every byte has arrived; the server still checks and stores the file.
    if (percent === 100) return say("conversation.attach.storing");
    if (percent !== null) return t("chat.attachUploadingPercent", "Uploading… {{percent}}%", { percent });
    return t("chat.attachUploading", "Uploading...");
  };

  return (
    <div
      className={cn(
        "group relative flex items-center gap-2 rounded-lg border bg-card px-2 py-1.5 pe-7 text-xs",
        isError ? "border-destructive/40" : "border-border"
      )}
      title={att.error ?? att.url ?? name}
      data-testid="attachment-chip"
    >
      {/* Thumbnail / icon */}
      {isImage ? (
        <img
          src={att.previewUrl}
          alt=""
          className="h-8 w-8 shrink-0 rounded object-cover"
          onError={(e) => {
            (e.target as HTMLElement).style.display = "none";
          }}
        />
      ) : (
        <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded bg-muted">
          {isError ? (
            <AlertTriangle className="h-4 w-4 text-destructive" />
          ) : isUploading ? (
            <Loader2 className="h-4 w-4 animate-spin text-muted-foreground" />
          ) : (
            <FileText className="h-4 w-4 text-muted-foreground" />
          )}
        </div>
      )}

      {/* Name + size / status */}
      <div className="flex min-w-0 flex-col">
        {/* By its own direction, so a Latin name in an Arabic page is cut at its end. */}
        <span dir="auto" className="max-w-[140px] self-start truncate font-medium text-foreground">
          {name}
        </span>
        <span
          // A reason is there to be read: it wraps instead of being cut off.
          className={isError ? "max-w-[260px] whitespace-normal text-destructive dark:text-red-400" : "truncate text-muted-foreground"}
          // A failed upload says why, to a screen reader too.
          role={isError ? "alert" : undefined}
          data-testid="attachment-status"
        >
          {statusText()}
        </span>
        {reading && <AttachmentReadingNote document={reading} className="text-muted-foreground" />}
        {percent !== null && (
          <span
            className="mt-0.5 block h-1 w-full overflow-hidden rounded-full bg-muted"
            role="progressbar"
            aria-label={t("chat.attachProgress", "Upload of {{name}}", { name })}
            aria-valuemin={0}
            aria-valuemax={100}
            aria-valuenow={percent}
            data-testid="attachment-progress"
          >
            <span className="block h-full bg-primary transition-[width]" style={{ width: `${percent}%` }} />
          </span>
        )}
        {isError && onRetry && att.canRetry !== false && (
          <button
            type="button"
            onClick={onRetry}
            className="mt-0.5 inline-flex items-center gap-1 self-start text-[11px] font-medium text-primary hover:underline"
            data-testid="attachment-retry"
          >
            <RotateCcw className="h-3 w-3" aria-hidden="true" />
            {t("chat.attachRetry", "Try again")}
          </button>
        )}
      </div>

      <button
        type="button"
        onClick={onRemove}
        className="absolute inset-e-1 top-1 flex h-5 w-5 items-center justify-center rounded-full text-muted-foreground hover:bg-muted hover:text-foreground"
        title={isUploading ? t("common.cancel", "Cancel") : t("common.remove", "Remove")}
        aria-label={
          isUploading
            ? say("conversation.attach.cancel", { file: name })
            : t("common.removeItem", { item: name, defaultValue: "Remove {{item}}" })
        }
        data-testid={isUploading ? "attachment-cancel" : "attachment-remove"}
      >
        <X className="h-3 w-3" />
      </button>
    </div>
  );
}
