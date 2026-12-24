import { useEffect, useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { useGrantDialogStore } from "../../hooks/use-deploy-with-grants";
import type { GrantRequiredDialog } from "./grant-required-dialog";

/**
 * The one mounted grant dialog. Every deploy flow asks through
 * `requestGrantDecision`; this renders whatever is pending and hands the
 * answer back. Mounted once beside the toaster (and by the test render helpers).
 *
 * Only this host is part of first load: the dialog is fetched at the first
 * question, and most sessions never have one. The question waits in the store
 * meanwhile, so the newest one is what the dialog opens with.
 */
export function GrantRequiredDialogHost() {
  const { t } = useTranslation();
  const pending = useGrantDialogStore((s) => s.pending);
  const answer = useGrantDialogStore((s) => s.answer);
  const registerHost = useGrantDialogStore((s) => s.registerHost);
  useEffect(() => registerHost(), [registerHost]);
  const [Dialog, setDialog] = useState<typeof GrantRequiredDialog | null>(null);
  const wanted = pending !== null;

  useEffect(() => {
    if (!wanted || Dialog) return;
    import("./grant-required-dialog").then(
      (module) => setDialog(() => module.GrantRequiredDialog),
      // No dialog, no decision: the deploy ends as a cancelled one instead of
      // waiting for ever, and the next question fetches the dialog again. No
      // reload, unlike a page's chunk: it would lose what the user had entered.
      () => {
        if (!useGrantDialogStore.getState().pending) return;
        answer("cancel");
        toast.error(
          t(
            "grantRequired.loadFailed",
            "The vault key question could not be loaded, so the deployment was cancelled. Reload the page and try again.",
          ),
        );
      },
    );
  }, [wanted, Dialog, answer, t]);

  return Dialog && <Dialog request={pending} onDecision={answer} />;
}
