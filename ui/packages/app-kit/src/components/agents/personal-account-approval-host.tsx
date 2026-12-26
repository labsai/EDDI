import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { usePersonalAccountDialogStore } from "../../hooks/use-personal-account-approval";
import type { PersonalAccountApprovalDialog } from "./personal-account-approval-dialog";

/**
 * The one mounted "this agent acts with people's own accounts" dialog. A deploy
 * asks through `requestPersonalAccountDecision`; this renders what is pending
 * and hands the answer back. Mounted once beside the toaster.
 *
 * Only this host is part of first load: the dialog is fetched at the first
 * question, and most sessions never have one.
 */
export function PersonalAccountApprovalHost() {
  const { t } = useTranslation();
  const pending = usePersonalAccountDialogStore((s) => s.pending);
  const answer = usePersonalAccountDialogStore((s) => s.answer);
  const registerHost = usePersonalAccountDialogStore((s) => s.registerHost);
  useEffect(() => registerHost(), [registerHost]);
  const [Dialog, setDialog] = useState<typeof PersonalAccountApprovalDialog | null>(null);
  const wanted = pending !== null;

  useEffect(() => {
    if (!wanted || Dialog) return;
    import("./personal-account-approval-dialog").then(
      (module) => setDialog(() => module.PersonalAccountApprovalDialog),
      // No dialog, no decision: the deploy ends cancelled instead of waiting for
      // ever, and the next question fetches the dialog again.
      () => {
        if (!usePersonalAccountDialogStore.getState().pending) return;
        answer({ kind: "cancel" });
        toast.error(
          t(
            "personalAccounts.loadFailed",
            "The approval question could not be loaded, so the deployment was cancelled. Reload the page and try again.",
          ),
        );
      },
    );
  }, [wanted, Dialog, answer, t]);

  return Dialog && <Dialog request={pending} onDecision={answer} />;
}
