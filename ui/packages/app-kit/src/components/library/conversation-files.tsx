import { useState } from "react";
import { useTranslation } from "react-i18next";
import { BookmarkPlus, FileText, Image as ImageIcon } from "lucide-react";
import { Button } from "@eddi/ui";
import { Skeleton } from "../ui/skeleton";
import { useConversationFiles, type ConversationFile } from "../../hooks/use-document-library";
import { formatBytes, isImageMime } from "../../lib/api/attachments";
import { getErrorMessage } from "../../lib/api-client";
import type { LibraryDocument } from "../../lib/api/document-library";
import { SaveToLibraryDialog } from "./save-to-library-dialog";

interface ConversationFilesProps {
  conversationId: string;
  agentName?: string | null;
  initialTeam?: string | null;
  onSaved?: (doc: LibraryDocument) => void;
}

/** The files of one chat that are not in a library yet, each with "Save to library". */
export function ConversationFiles({ conversationId, agentName, initialTeam, onSaved }: ConversationFilesProps) {
  const { t } = useTranslation();
  const files = useConversationFiles(conversationId);
  const [saving, setSaving] = useState<ConversationFile | null>(null);

  if (files.isLoading) return <Skeleton className="h-14 w-full" />;
  // A failed re-read keeps the list it had, and with it an open save form.
  if (files.isError && !files.data) {
    return (
      <div role="alert" className="space-y-2 text-sm" data-testid="conversation-files-error">
        <p className="text-foreground">{t("documentLibrary.filesError")}</p>
        <p className="text-xs text-muted-foreground">{getErrorMessage(files.error)}</p>
        <Button variant="outline" size="sm" onClick={() => void files.refetch()}>
          {t("documentLibrary.retry")}
        </Button>
      </div>
    );
  }
  return (
    <>
      {files.data?.length ? (
        <ul className="divide-y divide-border rounded-lg border border-border" data-testid="conversation-files">
          {files.data.map((file) => (
            <li key={file.storageRef} className="flex items-center gap-3 px-3 py-2">
              {isImageMime(file.mimeType) ? (
                <ImageIcon className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden="true" />
              ) : (
                <FileText className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden="true" />
              )}
              <div className="min-w-0 flex-1">
                <p className="truncate text-sm text-foreground" title={file.fileName} dir="auto">
                  {file.fileName}
                </p>
                <p className="text-xs text-muted-foreground">{formatBytes(file.sizeBytes)}</p>
              </div>
              <Button
                variant="outline"
                size="sm"
                onClick={() => setSaving(file)}
                aria-label={t("documentLibrary.saveNamed", { title: file.fileName })}
                data-testid="conversation-file-save"
              >
                <BookmarkPlus aria-hidden="true" />
                {t("documentLibrary.saveSubmit")}
              </Button>
            </li>
          ))}
        </ul>
      ) : (
        <p className="text-sm text-muted-foreground" data-testid="conversation-files-empty">
          {t("documentLibrary.noFiles")}
        </p>
      )}
      {saving && (
        <SaveToLibraryDialog
          conversationId={conversationId}
          file={saving}
          agentName={agentName}
          initialTeam={initialTeam}
          onClose={() => setSaving(null)}
          onSaved={onSaved}
        />
      )}
    </>
  );
}
