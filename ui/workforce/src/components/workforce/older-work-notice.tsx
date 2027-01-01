import { useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Button } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { addOlderWork, readOlderWork, removeOlderWork, type OlderWorkOutcome } from "@/lib/saved-work";

/**
 * Asks whose the templates and pinned teams are that an older version saved in
 * this browser without a name. Counts only: they may be somebody else's. Shown
 * until it is answered, and nothing waits for the answer. An answer applies to
 * the items that were counted; if they are others by then, the question is asked
 * again with the new counts.
 */
export function OlderWorkNotice() {
  const { t } = useTranslation();
  const [counts, setCounts] = useState(readOlderWork);
  const [confirming, setConfirming] = useState(false);

  const total = counts.templates + counts.teams;
  if (total === 0) return null;

  const templates = t("Workforce.olderWork.templates", { count: counts.templates });
  const teams = t("Workforce.olderWork.teams", { count: counts.teams });
  const items =
    counts.teams === 0 ? templates : counts.templates === 0 ? teams : t("Workforce.olderWork.both", { templates, teams });

  const settle = (outcome: OlderWorkOutcome) => {
    if (outcome === "gone") toast.info(t("Workforce.olderWork.gone"));
    if (outcome === "changed") toast.info(t("Workforce.olderWork.changed"));
    setCounts(readOlderWork());
  };

  const add = () => {
    try {
      const outcome = addOlderWork(counts);
      if (outcome === "done") toast.success(t("Workforce.olderWork.added"));
      settle(outcome);
    } catch {
      toast.error(t("Workforce.olderWork.addFailed"));
      setCounts(readOlderWork());
    }
  };

  return (
    <section
      aria-label={t("Workforce.olderWork.label")}
      className="flex flex-wrap items-center gap-3 rounded-xl border bg-card p-4"
      data-testid="older-work-notice"
    >
      <p className="min-w-0 flex-1 basis-64 text-sm text-muted-foreground">
        {t("Workforce.olderWork.question", { count: total, items })}
      </p>
      <div className="flex flex-wrap gap-2">
        <Button size="sm" onClick={add} data-testid="older-work-add">
          {t("Workforce.olderWork.add")}
        </Button>
        <Button size="sm" variant="outline" onClick={() => setConfirming(true)} data-testid="older-work-remove">
          {t("Workforce.olderWork.remove")}
        </Button>
      </div>

      <AlertDialog
        open={confirming}
        onOpenChange={setConfirming}
        title={t("Workforce.olderWork.removeTitle")}
        description={t("Workforce.olderWork.removeConfirm", { items })}
        confirmLabel={t("Workforce.olderWork.remove")}
        cancelLabel={t("common.cancel", "Cancel")}
        onConfirm={() => {
          setConfirming(false);
          settle(removeOlderWork(counts));
        }}
      />
    </section>
  );
}
