import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { AlertDialog } from "../ui/alert-dialog";
import { useResumeGroupDeleteEndingConversations } from "../../hooks/use-groups";
import { offerEndMemberConversations, useEndMemberConversationsStore } from "../../hooks/use-end-member-conversations";
import { describeGroupDeleteError, memberLabel } from "../../lib/group-delete-errors";

/**
 * The question a group-and-members delete asks when the backend refused some
 * member agents because they are deployed and have active conversations
 * (`409 AGENT_HAS_OPEN_CONVERSATIONS`); `offerEndMemberConversations` opens it.
 *
 * The delete never ends conversations on its own. The dialog names those agents
 * and says their active conversations will be ended. Confirm retries exactly
 * those members with `endAllActiveConversations=true` (and, on the permanent
 * path, deletes the group once they are gone); cancel deletes nothing more and
 * reports them as kept.
 *
 * Loaded by `EndMemberConversationsPromptSlot` (mounted once per app in
 * `AppProviders`) while a question is pending, so it outlives the page that
 * asked — see `useEndMemberConversationsStore`.
 */
export function EndMemberConversationsPromptHost() {
  const { t } = useTranslation();
  const pending = useEndMemberConversationsStore((s) => s.pending);
  const setPending = useEndMemberConversationsStore((s) => s.setPending);
  const resume = useResumeGroupDeleteEndingConversations();

  function cancel() {
    if (!pending) return;
    // Nothing more is deleted: say what was left, and why.
    toast.warning(describeGroupDeleteError(pending.error, t));
    setPending(null);
  }

  function confirm() {
    if (!pending) return;
    const { groupId, version, config, error, onDeleted } = pending;
    resume.mutate(
      { groupId, version, config, previous: error },
      {
        onSuccess: () => {
          setPending(null);
          onDeleted();
        },
        onError: (err) => {
          setPending(null);
          // A member that gained conversations since is asked about again;
          // anything else is reported.
          if (offerEndMemberConversations(err, { groupId, version, config, onDeleted })) return;
          toast.error(describeGroupDeleteError(err, t));
        },
      },
    );
  }

  return (
    <AlertDialog
      open={pending !== null}
      onOpenChange={(open) => {
        if (!open) cancel();
      }}
      title={t("groups.endConversationsTitle", "End active conversations?")}
      description={t(
        "groups.endConversationsDesc",
        "These member agents are deployed and have active conversations, so they were not deleted. Deleting them ends those conversations; conversations waiting for a human approval are left alone. This cannot be undone.",
      )}
      confirmLabel={t("groups.endConversationsConfirm", "End conversations and delete")}
      cancelLabel={t("groups.keepTheseAgents", "Keep these agents")}
      variant="destructive"
      onConfirm={confirm}
      isPending={resume.isPending}
    >
      {pending && (
        <ul className="list-disc space-y-1 ps-5 text-sm text-foreground" data-testid="end-member-conversations-list">
          {pending.error.withOpenConversations.map((m) => (
            <li key={m.agentId}>
              {memberLabel(pending.error, m.agentId)}
              {m.openConversations != null && (
                <span className="text-muted-foreground">
                  {" — "}
                  {t("groups.activeConversationsN", "active conversations: {{n}}", { n: m.openConversations })}
                </span>
              )}
            </li>
          ))}
        </ul>
      )}
    </AlertDialog>
  );
}
