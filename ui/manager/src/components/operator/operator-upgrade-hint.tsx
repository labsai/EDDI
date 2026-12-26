import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { ArrowUpCircle } from "lucide-react";

/**
 * The compact form of the notice, for surfaces that are not the operator page
 * (the docked drawer, the dashboard): one line and a link to where the upgrade
 * is done. Upgrading from a 380-pixel drawer while chatting with the very agent
 * being replaced would be the wrong place to do it.
 *
 * In its own file because the drawer is in the first load, and the notice brings
 * the prompt diff and the list of earlier default lines with it.
 */
export function OperatorUpgradeHint({ testId }: { testId?: string }) {
  const { t } = useTranslation();
  return (
    <div
      className="flex items-center gap-2 rounded-md border border-primary/40 bg-primary/5 px-3 py-2 text-xs"
      role="status"
      data-testid={testId ?? "operator-upgrade-hint"}
    >
      <ArrowUpCircle className="h-3.5 w-3.5 shrink-0 text-primary" />
      <span className="flex-1">
        {t("operator.upgrade.hint", "An update for the Platform Operator is available.")}
      </span>
      <Link to="/manage/operator" className="font-medium text-primary hover:underline">
        {t("operator.upgrade.hintAction", "Upgrade")}
      </Link>
    </div>
  );
}
