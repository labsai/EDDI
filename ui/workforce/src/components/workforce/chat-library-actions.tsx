import { useState } from "react";
import { createPortal } from "react-dom";
import { Link } from "react-router-dom";
import { useTranslation } from "react-i18next";
import { BookmarkPlus, Paperclip } from "lucide-react";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { ConversationFiles } from "@eddi/app-kit/components/library/conversation-files";
import { SaveToLibraryDialog } from "@eddi/app-kit/components/library/save-to-library-dialog";
import { useConversationFiles, type ConversationFile } from "@eddi/app-kit/hooks/use-document-library";
import type { MessageAttachment } from "@eddi/app-kit/lib/api/chat";

/**
 * "Save to library" under a file the person sent. Shown only while the chat still
 * lists the file: saving moves it out of that list, and it can be saved once.
 */
export function AttachmentSaveAction({
  conversationId,
  attachment,
  agentName,
}: {
  conversationId: string;
  attachment: MessageAttachment;
  agentName: string | null;
}) {
  const { t } = useTranslation();
  const { data: files } = useConversationFiles(conversationId);
  // The file itself, not a flag: saving takes it off the chat's list, and the
  // dialog has to outlive that to confirm the save.
  const [saving, setSaving] = useState<ConversationFile | null>(null);
  const file = files?.find((f) => f.storageRef === attachment.storageRef);

  return (
    <>
      {file && (
        <button
          type="button"
          onClick={() => setSaving(file)}
          className="inline-flex items-center gap-1 self-start rounded px-1 py-0.5 text-xs underline-offset-2 hover:underline focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-current"
          aria-label={t("documentLibrary.saveNamed", { title: file.fileName })}
          data-testid="attachment-save"
        >
          <BookmarkPlus className="h-3 w-3" aria-hidden="true" />
          {t("documentLibrary.saveTitle")}
        </button>
      )}
      {/* Out of the bubble, which has its own text colour. */}
      {saving &&
        createPortal(
          <SaveToLibraryDialog conversationId={conversationId} file={saving} agentName={agentName} onClose={() => setSaving(null)} />,
          document.body,
        )}
    </>
  );
}

/** The chat header's list of files: after a reload the transcript no longer shows them. */
export function ChatFilesButton({ conversationId, agentName }: { conversationId: string; agentName: string | null }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  return (
    <>
      <button
        type="button"
        onClick={() => setOpen(true)}
        className="flex h-7 w-7 items-center justify-center rounded-md text-muted-foreground transition-colors hover:bg-muted hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        aria-label={t("documentLibrary.chatFiles")}
        title={t("documentLibrary.chatFiles")}
        data-testid="chat-files"
      >
        <Paperclip className="h-4 w-4" aria-hidden="true" />
      </button>
      {open && (
        <AccessibleDialog open onClose={() => setOpen(false)} title={t("documentLibrary.chatFiles")} testId="chat-files-dialog">
          <div className="space-y-4 p-5">
            <p className="text-sm text-muted-foreground">{t("documentLibrary.chatFilesHint")}</p>
            <ConversationFiles conversationId={conversationId} agentName={agentName} />
            <Link to="/workforce/documents" className="text-sm text-primary underline-offset-4 hover:underline">
              {t("documentLibrary.openLibrary")}
            </Link>
          </div>
        </AccessibleDialog>
      )}
    </>
  );
}
