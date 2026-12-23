import { useMemo, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { ArrowRightLeft, Download, RotateCcw, Trash2 } from "lucide-react";
import { Button } from "@eddi/ui";
import { AccessibleDialog } from "../ui/accessible-dialog";
import { formatBytes } from "../../lib/api/attachments";
import type { LibraryDocument } from "../../lib/api/document-library";
import { readingText, visibilityText } from "../../lib/document-library-text";

interface LibraryDocumentDialogProps {
  doc: LibraryDocument;
  agentName: string | null;
  isAdmin: boolean;
  /** The person has a team library, so the way to share a personal document is worth naming. */
  hasTeams: boolean;
  busy: boolean;
  onClose: () => void;
  onDownload: () => void;
  onRemove: () => void;
  onRestore: () => void;
  onMove: () => void;
}

/** Everything the library knows about one document, and what can be done with it. */
export function LibraryDocumentDialog({
  doc,
  agentName,
  isAdmin,
  hasTeams,
  busy,
  onClose,
  onDownload,
  onRemove,
  onRestore,
  onMove,
}: LibraryDocumentDialogProps) {
  const { t, i18n } = useTranslation();
  const format = useMemo(() => new Intl.DateTimeFormat(i18n.language, { dateStyle: "medium", timeStyle: "short" }), [i18n.language]);
  const date = (iso?: string) => (iso ? format.format(new Date(iso)) : null);
  const isTeam = doc.scope === "team";
  const rows: Array<[string, ReactNode]> = [
    [t("documentLibrary.fields.visibleTo"), visibilityText(t, doc, agentName)],
    [t("documentLibrary.fields.addedBy"), doc.contributedBy],
    [t("documentLibrary.fields.saved"), date(doc.savedAt)],
    [t("documentLibrary.fields.lastOpened"), date(doc.lastAccessedAt)],
    [t("documentLibrary.fields.removed"), date(doc.removedAt)],
    // An active document's date moves on with every opening; a removed one's is final.
    doc.removedAt
      ? [t("documentLibrary.fields.deleted"), date(doc.expiresAt)]
      : [t("documentLibrary.fields.keptUntil"), doc.expiresAt ? t("documentLibrary.fields.keptUntilValue", { date: date(doc.expiresAt) }) : null],
    [t("documentLibrary.fields.type"), doc.mimeType],
    [t("documentLibrary.fields.size"), formatBytes(doc.sizeBytes)],
    [t("documentLibrary.fields.pages"), doc.pageCount],
    [t("documentLibrary.fields.reading"), readingText(t, doc.processingState)],
    [
      t("documentLibrary.fields.name"),
      <code key="name" className="break-all text-xs">
        {doc.name}
      </code>,
    ],
  ];

  return (
    <AccessibleDialog open onClose={onClose} title={doc.title} maxWidth="max-w-lg" testId="library-document-dialog">
      <div className="space-y-4 p-5">
        <dl className="grid grid-cols-[minmax(6rem,auto)_1fr] gap-x-4 gap-y-2 text-sm">
          {rows
            .filter(([, value]) => value !== null && value !== undefined && value !== "")
            .map(([label, value]) => (
              <div key={label} className="contents">
                <dt className="text-muted-foreground">{label}</dt>
                <dd className="min-w-0 break-words text-foreground" dir="auto">
                  {value}
                </dd>
              </div>
            ))}
        </dl>
        {(isTeam || hasTeams) && (
          <p className="rounded-lg bg-muted/50 p-3 text-xs text-muted-foreground">
            {isTeam
              ? isAdmin
                ? t("documentLibrary.adminNote")
                : t("documentLibrary.contributorOnly")
              : t("documentLibrary.personalNote")}
          </p>
        )}
        <div className="flex flex-wrap justify-end gap-2">
          {doc.removedAt ? (
            <Button size="sm" onClick={onRestore} disabled={busy}>
              <RotateCcw aria-hidden="true" />
              {t("documentLibrary.restore")}
            </Button>
          ) : (
            <>
              <Button variant="outline" size="sm" onClick={onRemove}>
                <Trash2 aria-hidden="true" />
                {t("documentLibrary.remove")}
              </Button>
              {isTeam && (
                <Button variant="outline" size="sm" onClick={onMove} data-testid="library-move">
                  <ArrowRightLeft aria-hidden="true" />
                  {t("documentLibrary.move")}
                </Button>
              )}
              <Button size="sm" onClick={onDownload} disabled={busy}>
                <Download aria-hidden="true" />
                {t("documentLibrary.download")}
              </Button>
            </>
          )}
        </div>
      </div>
    </AccessibleDialog>
  );
}
