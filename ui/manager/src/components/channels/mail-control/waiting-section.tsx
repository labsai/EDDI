import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";

/**
 * Waiting for a human (email plan v3 §11): the approvals page stays the one
 * queue, so this section points there rather than deciding anything itself.
 * Paused mail turns and send-outs of this integration are decided there.
 * Shown to approvers only (`eddi-admin`, `eddi-approver`); the pending
 * approvals endpoint cannot filter by integration on this version, so the link
 * opens the whole queue.
 */
export function WaitingSection() {
  const { t } = useTranslation();
  return (
    <div className="space-y-2 text-xs">
      <p className="text-muted-foreground">
        {t(
          "mailControl.waiting.body",
          "Mail turns that wait for approval before acting, and send-outs to third parties, are decided on the approvals page, the one queue for every approval.",
        )}
      </p>
      <Link to="/manage/approvals" className="font-medium text-primary hover:underline" data-testid="mail-control-waiting-link">
        {t("mailControl.waiting.open", "Open the approvals page")}
      </Link>
    </div>
  );
}
