import { useTranslation } from "react-i18next";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { ConflictDetailsPanel } from "@eddi/app-kit/components/shared/conflict-details-panel";
import type { ConflictDetails } from "@eddi/app-kit/lib/conflict-details";

/**
 * Confirmation for deleting an agent. It names the agent. When the server refuses
 * the delete with a 409 the dialog stays open and shows the server's own message
 * and whatever lists it carries; the only thing it offers is "Reload" (read the
 * current version again) — a retry of the same request would get the same answer.
 *
 * One 409 is different: `AGENT_HAS_OPEN_CONVERSATIONS` (the agent is deployed and
 * has active conversations). The same request would be refused again, but the
 * delete can go ahead if those conversations are ended — so the dialog says so
 * and its confirm button becomes "End conversations and delete", which calls
 * `onConfirmEndingConversations`. Nothing is ended without that second click.
 */
export function DeleteAgentDialog({
  open,
  onOpenChange,
  agentName,
  conflict,
  openConversations = null,
  isPending,
  onConfirm,
  onConfirmEndingConversations,
  onReload,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  agentName: string;
  /** What the server said when it refused (409), if it did. */
  conflict: ConflictDetails | null;
  /** The server refused because the agent has active conversations (count if it said). */
  openConversations?: { count: number | null } | null;
  isPending: boolean;
  onConfirm: () => void;
  /** Delete again, ending the agent's active conversations — after the refusal above. */
  onConfirmEndingConversations?: () => void;
  /** Re-read the agent's current version and close the dialog. */
  onReload: () => void;
}) {
  const { t } = useTranslation();
  return (
    <AlertDialog
      open={open}
      onOpenChange={onOpenChange}
      title={t("agents.confirmDeleteNamed", "Delete {{name}}?", { name: agentName })}
      description={t(
        "agents.confirmDeleteDescription",
        "This action cannot be undone. The agent and all its data will be permanently removed.",
      )}
      confirmLabel={
        openConversations
          ? t("agents.deleteEndConversationsConfirm", "End conversations and delete")
          : t("common.delete")
      }
      cancelLabel={t("common.cancel")}
      onConfirm={openConversations && onConfirmEndingConversations ? onConfirmEndingConversations : onConfirm}
      isPending={isPending}
      // After a refusal the same request would be refused again: Reload is the way on.
      confirmDisabled={conflict !== null || (openConversations !== null && !onConfirmEndingConversations)}
    >
      {openConversations && (
        <p
          className="rounded-lg border border-warning/30 bg-warning/5 p-3 text-sm text-foreground"
          data-testid="delete-agent-open-conversations"
        >
          {openConversations.count != null
            ? t(
                "agents.deleteOpenConversations",
                "It was not deleted: the agent is deployed and has {{n}} active conversation(s). Deleting it ends them; conversations waiting for a human approval are left alone. This cannot be undone.",
                { n: openConversations.count },
              )
            : t(
                "agents.deleteOpenConversationsNoCount",
                "It was not deleted: the agent is deployed and has active conversations. Deleting it ends them; conversations waiting for a human approval are left alone. This cannot be undone.",
              )}
        </p>
      )}
      {conflict && (
        <div className="space-y-3" data-testid="delete-agent-conflict">
          <ConflictDetailsPanel details={conflict} testId="delete-agent-conflict-details" />
          <button
            type="button"
            onClick={onReload}
            disabled={isPending}
            className="rounded-lg border border-input px-3 py-1.5 text-sm font-medium text-foreground hover:bg-secondary disabled:opacity-50"
            data-testid="delete-agent-reload"
          >
            {t("agents.deleteReload", "Reload the current version")}
          </button>
        </div>
      )}
    </AlertDialog>
  );
}
