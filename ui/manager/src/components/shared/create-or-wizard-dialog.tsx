import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router-dom";
import { Plus, Wand2 } from "lucide-react";
import { AccessibleDialog } from "@eddi/app-kit/components/ui/accessible-dialog";
import { useCan } from "@eddi/app-kit/hooks/use-auth";

interface CreateOrWizardDialogProps {
  open: boolean;
  onClose: () => void;
  type: "agent" | "group";
  wizardPath: string;
  /** Called when user picks "Quick Create" — parent should close this dialog and open the create form */
  onQuickCreate: () => void;
}

/**
 * Unified creation dialog that offers two paths:
 * 1. Quick Create — parent opens its own create form
 * 2. Guided Wizard — navigates to the wizard page
 */
export function CreateOrWizardDialog({
  open,
  onClose,
  type,
  wizardPath,
  onQuickCreate,
}: CreateOrWizardDialogProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  // The agent wizard ends in `POST /administration/agents/setup`, which is
  // eddi-admin only. An editor is not led through five steps to a "Forbidden":
  // the card says so and Quick Create stays the way in.
  const mayGuided = useCan("setup.guided") || type !== "agent";

  const handleWizard = () => {
    onClose();
    navigate(wizardPath);
  };

  const typeLabel =
    type === "agent"
      ? t("common.agent", "Agent")
      : t("common.group", "Agent team");

  return (
    <AccessibleDialog
      open={open}
      onClose={onClose}
      title={
        type === "agent"
          ? t("createOrWizard.title", { type: typeLabel, defaultValue: `New ${typeLabel}` })
          : t("createOrWizard.newGroup", "New agent team")
      }
      testId="create-or-wizard-dialog"
      maxWidth="max-w-2xl"
    >
      <div className="p-6 sm:p-8">
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 sm:gap-6">
          {/* Quick Create card */}
          <button
            onClick={onQuickCreate}
            className="group flex flex-col items-start gap-4 rounded-xl border-2 border-border bg-card p-6 text-start transition-all hover:-translate-y-1 hover:border-primary/60 hover:shadow-xl"
            data-testid="choice-quick-create"
          >
            <div className="flex h-12 w-12 items-center justify-center rounded-lg bg-primary/10 text-primary transition-colors group-hover:bg-primary/20">
              <Plus className="h-6 w-6" />
            </div>
            <div>
              <h3 className="text-base font-semibold text-foreground">
                {t("createOrWizard.quickCreate", "Quick Create")}
              </h3>
              <p className="mt-1 text-sm text-muted-foreground leading-relaxed">
                {t(
                  "createOrWizard.quickCreateDesc",
                  "Set a name and description, configure details later."
                )}
              </p>
            </div>
          </button>

          {/* Guided Wizard card */}
          <button
            onClick={handleWizard}
            disabled={!mayGuided}
            className="group flex flex-col items-start gap-4 rounded-xl border-2 border-border bg-card p-6 text-start transition-all hover:-translate-y-1 hover:border-brand-500/60 hover:shadow-xl disabled:cursor-not-allowed disabled:opacity-60 disabled:hover:translate-y-0 disabled:hover:shadow-none"
            data-testid="choice-wizard"
          >
            <div className="flex h-12 w-12 items-center justify-center rounded-lg bg-brand-500/10 text-brand-500 transition-colors group-hover:bg-brand-500/20">
              <Wand2 className="h-6 w-6" />
            </div>
            <div>
              <h3 className="text-base font-semibold text-foreground">
                {t("createOrWizard.guidedSetup", "Guided Setup")}
              </h3>
              <p className="mt-1 text-sm text-muted-foreground leading-relaxed">
                {!mayGuided
                  ? t(
                      "createOrWizard.guidedSetupAdminOnly",
                      "Guided setup needs an administrator because it stores API keys in the vault. Use Quick Create and configure the agent afterwards."
                    )
                  : type === "group"
                  ? t(
                      "createOrWizard.guidedSetupDescGroup",
                      "Step-by-step wizard for the team, discussion style, and optional approvals — it can create the member agents too."
                    )
                  : t(
                      "createOrWizard.guidedSetupDesc",
                      "Step-by-step wizard with LLM provider, prompts, and deployment."
                    )}
              </p>
            </div>
          </button>
        </div>
      </div>
    </AccessibleDialog>
  );
}
