import { useEffect, useRef } from "react";
import { useTranslation } from "react-i18next";
import { X } from "lucide-react";
import { EvidenceSheetsCard } from "@eddi/app-kit/components/groups/evidence-sheets";

/**
 * The board's evidence panel, loaded when first opened: the team's sheets, read
 * only. The board owns the slide-over (scrim, Escape, returning focus).
 */
export function EvidenceDrawer({ groupId, onClose }: { groupId: string; onClose: () => void }) {
  const { t } = useTranslation();
  const closeRef = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    closeRef.current?.focus();
  }, []);

  return (
    <div className="flex h-full flex-col" data-testid="evidence-drawer">
      <div className="flex items-center justify-end border-b border-border p-3">
        <button
          ref={closeRef}
          type="button"
          onClick={onClose}
          className="rounded p-1 text-muted-foreground transition-colors hover:bg-secondary/50 hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          aria-label={t("Workforce.board.evidenceClose", "Close evidence sheets")}
          data-testid="evidence-drawer-close"
        >
          <X className="h-4 w-4" aria-hidden="true" />
        </button>
      </div>
      <div className="min-h-0 flex-1 overflow-y-auto p-3 break-words">
        <EvidenceSheetsCard groupId={groupId} />
      </div>
    </div>
  );
}
