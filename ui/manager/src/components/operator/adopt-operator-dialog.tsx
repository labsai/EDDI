import { useState } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Loader2 } from "lucide-react";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";
import { useAdoptOperator, useOperatorAdoptionReview } from "@/hooks/use-operator";
import { isAdoptable, type DiscoveredOperator } from "@/lib/api/operator-discovery";
import { OperatorSettingsList } from "@/components/operator/operator-settings-list";

interface AdoptOperatorDialogProps {
  candidate: DiscoveredOperator;
  environment: string;
  /** Whether sign-in is on. Without it the server cannot say who saved an agent. */
  authEnabled: boolean;
  onClose: () => void;
}

/**
 * Asks before an agent found on the deployment becomes the Platform Operator.
 *
 * Whoever can edit an agent can make it look like an operator, and adopting one
 * used to copy its model endpoint and key name into the administrators' own
 * configuration without showing either. This lists everything that will be
 * stored, whose agent it is and who saved it. An agent an administrator did not
 * save can be read here but not adopted; where the server cannot tell, the
 * administrator has to say that they checked.
 */
export function AdoptOperatorDialog({ candidate, environment, authEnabled, onClose }: AdoptOperatorDialogProps) {
  const { t } = useTranslation();
  const review = useOperatorAdoptionReview(candidate, environment);
  const adopt = useAdoptOperator();
  const [checked, setChecked] = useState(false);

  const data = review.data;
  const savedBy = authEnabled ? data?.savedBy : "unknown";
  const refused = data !== undefined && !isAdoptable(data.savedBy, authEnabled);
  const needsCheck = data !== undefined && !refused && savedBy !== "administrator";

  return (
    <AlertDialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
      variant="warning"
      title={t("operator.adopt.title", "Adopt this operator agent?")}
      description={t(
        "operator.adopt.description",
        "These settings were read from the agent itself. Anyone who can edit an agent can write them, so check each one: they become the operator's configuration.",
      )}
      confirmLabel={t("operator.unregistered.adopt", "Adopt")}
      cancelLabel={t("common.cancel", "Cancel")}
      isPending={adopt.isPending}
      confirmDisabled={!data || refused || (needsCheck && !checked)}
      onConfirm={() => {
        if (!data) return;
        adopt.mutate(
          { review: data, authEnabled },
          {
            onSuccess: () => {
              toast.success(t("operator.unregistered.adopted", "Operator adopted — this screen now manages it."));
              onClose();
            },
            onError: (err) => toast.error(getErrorMessage(err)),
          },
        );
      }}
    >
      {review.isError ? (
        <p className="text-sm text-destructive" role="alert" data-testid="operator-adopt-error">
          {getErrorMessage(review.error)}
        </p>
      ) : !data ? (
        <p className="flex items-center gap-2 text-sm text-muted-foreground" role="status">
          <Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" />
          {t("common.loading", "Loading...")}
        </p>
      ) : (
        <div className="space-y-3" data-testid="operator-adopt-review">
          <OperatorSettingsList config={data.config} testId="operator-adopt-settings" />
          {data.otherModelEndpoints.length > 0 && (
            <p className="break-all text-xs text-warn-700 dark:text-warn-400" data-testid="operator-adopt-other-endpoints">
              {t("operator.adopt.otherEndpoints", {
                endpoints: data.otherModelEndpoints.map(showHiddenCharacters).join(", "),
                defaultValue: "This agent also sends messages to: {{endpoints}}",
              })}
            </p>
          )}
          <dl className="space-y-1 border-t border-border pt-3 text-sm">
            <div className="flex justify-between gap-3">
              <dt className="text-muted-foreground">{t("operator.adopt.owner", "Owner")}</dt>
              <dd className="break-all text-end font-medium" data-testid="operator-adopt-owner">
                {data.owner ? showHiddenCharacters(data.owner) : t("operator.adopt.notRecorded", "Not recorded")}
              </dd>
            </div>
            <div className="flex justify-between gap-3">
              <dt className="text-muted-foreground">{t("operator.adopt.savedBy", "Last saved by")}</dt>
              <dd className="text-end font-medium" data-testid="operator-adopt-saved-by" data-saved-by={savedBy}>
                {savedBy === "administrator"
                  ? t("operator.adopt.savedByAdmin", "An administrator")
                  : savedBy === "not-administrator"
                    ? t("operator.adopt.savedByOther", "Not an administrator")
                    : t("operator.adopt.notRecorded", "Not recorded")}
              </dd>
            </div>
          </dl>
          {refused && (
            <p
              className="rounded-md border border-destructive/40 bg-destructive/10 p-3 text-sm text-destructive"
              role="alert"
              data-testid="operator-adopt-refused"
            >
              {t(
                "operator.adopt.refused",
                "This agent, or a workflow it runs, was not saved by an administrator, so it cannot be adopted. Activate a new operator instead.",
              )}
            </p>
          )}
          {needsCheck && (
            <label className="flex items-start gap-2 text-sm">
              <input
                type="checkbox"
                checked={checked}
                onChange={(e) => setChecked(e.target.checked)}
                className="mt-1"
                data-testid="operator-adopt-checked"
              />
              <span>
                {t(
                  "operator.adopt.confirmUnknown",
                  "The server cannot say who saved this agent. I know it, and the model endpoint above is right.",
                )}
              </span>
            </label>
          )}
        </div>
      )}
    </AlertDialog>
  );
}
