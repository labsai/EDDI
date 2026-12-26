import { useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { ArrowUpCircle, Loader2 } from "lucide-react";
import { Button } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import type {
  InstructionsChoice,
  OperatorUpgradeAssessment,
} from "@/lib/operator/operator-revision";
import { diffLines, summarizeDiff } from "@/lib/operator/prompt-diff";
import { classifyInstructions } from "@/lib/operator/prompt-lineage";
import { cn } from "@eddi/app-kit/lib/utils";

interface OperatorUpgradeNoticeProps {
  assessment: OperatorUpgradeAssessment;
  /** Run the one-click upgrade with the admin's choice for the instructions. */
  onUpgrade: (choice: InstructionsChoice) => void;
  /** Open the full activation form — used when the upgrade cannot run in one click. */
  onOpenForm: () => void;
  /** True while an upgrade (an activation) is running. */
  busy: boolean;
  /** Translated label of the running activation stage, shown while busy. */
  stageLabel?: string;
  /** The last upgrade's failure, if any. */
  error?: string | null;
  /**
   * The instructions stored in `platform.operator`, which an upgrade that keeps
   * the current text installs on the NEW agent. Shown (as a diff against the
   * default) and confirmed before it is installed: another admin, or a release
   * that did not yet reserve `platform.*` for admins, may have stored it.
   */
  storedPromptBody?: string;
  /** Today's default for the operator's scope — what the stored text is compared with. */
  defaultPromptBody?: string;
}

/**
 * The operator page's "update available" banner and its confirmation.
 *
 * Says what changes before asking — which tools are added or removed, and what
 * happens to the instructions — because an upgrade is a replacement: a new
 * operator is built and verified, then the old one is removed, and the admin's
 * open operator chat ends with it. None of that should be a surprise.
 */
export function OperatorUpgradeNotice({
  assessment,
  onUpgrade,
  onOpenForm,
  busy,
  stageLabel,
  error,
  storedPromptBody,
  defaultPromptBody,
}: OperatorUpgradeNoticeProps) {
  const { t } = useTranslation();
  const [confirmOpen, setConfirmOpen] = useState(false);
  // Pre-selected by what is known: an untouched default is replaced (and no
  // choice is shown). Otherwise the stored text is read line by line: when every
  // line is in the new default or in a default the Manager shipped before, the
  // text is a trimmed or older default — nothing of the admin's is lost — and the
  // new default is preselected (the 100k-cap trim of 6.7.0 left many such
  // configs `promptBodyIsDefault: false`). A line found in no shipped default is
  // the admin's own, and then keeping the text is preselected: a fast
  // click-through must never be what discards someone's words.
  const lineage = useMemo(
    () =>
      assessment.instructions !== "default" && storedPromptBody !== undefined && defaultPromptBody !== undefined
        ? classifyInstructions(storedPromptBody, defaultPromptBody)
        : null,
    [assessment.instructions, storedPromptBody, defaultPromptBody],
  );
  const preferredChoice: InstructionsChoice =
    assessment.instructions === "default" || (lineage !== null && lineage.lineage !== "edited")
      ? "use-new-default"
      : "keep-current";
  const [choice, setChoice] = useState<InstructionsChoice>(preferredChoice);

  // Installing stored instructions the admin did not just write needs a read and
  // an explicit yes. A default body is ours and needs neither.
  const [reviewed, setReviewed] = useState(false);
  const needsReview =
    assessment.instructions !== "default" && choice === "keep-current" && storedPromptBody !== undefined;
  const diff = useMemo(
    () => (needsReview ? diffLines(defaultPromptBody ?? "", storedPromptBody ?? "") : []),
    [needsReview, defaultPromptBody, storedPromptBody],
  );
  const diffSummary = useMemo(() => summarizeDiff(diff), [diff]);

  const added = assessment.addedEndpoints;
  const removed = assessment.removedEndpoints;
  const blocked = assessment.blocker !== null;

  return (
    <div
      className="flex flex-wrap items-start gap-3 rounded-md border border-primary/40 bg-primary/5 p-3 text-sm"
      role="status"
      data-testid="operator-upgrade-notice"
    >
      <ArrowUpCircle className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
      <div className="min-w-0 flex-1 space-y-1">
        <p className="font-medium">
          {t("operator.upgrade.title", "An update for the Platform Operator is available")}
        </p>
        <p className="text-muted-foreground">
          {t(
            "operator.upgrade.description",
            "It was set up by an earlier version of the Manager (revision {{from}}; this version ships {{to}}), so its instructions and tools are out of date.",
            { from: assessment.provisionedRevision, to: assessment.currentRevision },
          )}
        </p>
        {added && added.length > 0 && (
          <details data-testid="operator-upgrade-added">
            <summary className="cursor-pointer text-muted-foreground">
              {t("operator.upgrade.addedTools", "{{count}} new tools", { count: added.length })}
            </summary>
            <ul className="mt-1 space-y-0.5 font-mono text-xs text-muted-foreground">
              {added.map((e) => (
                <li key={e}>{e}</li>
              ))}
            </ul>
          </details>
        )}
        {removed && removed.length > 0 && (
          <details data-testid="operator-upgrade-removed">
            <summary className="cursor-pointer text-muted-foreground">
              {t("operator.upgrade.removedTools", "{{count}} tools removed", { count: removed.length })}
            </summary>
            <ul className="mt-1 space-y-0.5 font-mono text-xs text-muted-foreground">
              {removed.map((e) => (
                <li key={e}>{e}</li>
              ))}
            </ul>
          </details>
        )}
        {blocked && (
          <p className="text-muted-foreground" data-testid="operator-upgrade-blocker">
            {assessment.blocker === "credential"
              ? t(
                  "operator.upgrade.blockerCredential",
                  "Its model key was entered as plain text, which is never stored — enter it again to upgrade.",
                )
              : assessment.blocker === "llmBaseUrl"
                ? t(
                    "operator.upgrade.blockerBaseUrl",
                    "Its model server address was not recorded — enter it again to upgrade.",
                  )
                : t(
                    "operator.upgrade.blockerProvider",
                    "Its model provider can no longer be set up this way — choose another to upgrade.",
                  )}
          </p>
        )}
        {busy && stageLabel && (
          <p className="flex items-center gap-2 text-muted-foreground" data-testid="operator-upgrade-progress">
            <Loader2 className="h-3 w-3 animate-spin" />
            {stageLabel}
          </p>
        )}
        {error && (
          <p className="text-destructive" role="alert" data-testid="operator-upgrade-error">
            {error}
          </p>
        )}
      </div>
      <Button
        size="sm"
        onClick={() => {
          if (blocked) {
            onOpenForm();
            return;
          }
          // Re-derived on every opening: the stored config may have changed since mount.
          setChoice(preferredChoice);
          setReviewed(false);
          setConfirmOpen(true);
        }}
        disabled={busy}
        data-testid="operator-upgrade-start"
      >
        {busy && <Loader2 className="me-2 h-3 w-3 animate-spin" />}
        {blocked
          ? t("operator.upgrade.reviewAction", "Review and upgrade")
          : t("operator.upgrade.action", "Upgrade")}
      </Button>

      <AlertDialog
        open={confirmOpen}
        onOpenChange={(open) => {
          setConfirmOpen(open);
          if (!open) setReviewed(false);
        }}
        variant="warning"
        title={t("operator.upgrade.confirmTitle", "Upgrade the Platform Operator?")}
        description={t(
          "operator.upgrade.confirmBody",
          "A new operator is built with the current instructions and tools and checked like a new activation; only then is the old one removed. Model, key, environment and access settings are kept. The open operator chat ends, and conversations with the old operator no longer appear in the history.",
        )}
        confirmLabel={t("operator.upgrade.confirm", "Upgrade now")}
        cancelLabel={t("common.cancel", "Cancel")}
        confirmDisabled={needsReview && !reviewed}
        onConfirm={() => {
          setConfirmOpen(false);
          setReviewed(false);
          onUpgrade(choice);
        }}
      >
        {assessment.instructions !== "default" && (
          <fieldset className="space-y-2 text-sm" data-testid="operator-upgrade-instructions">
            <legend className="mb-1 font-medium">
              {lineage && lineage.lineage !== "edited"
                ? t(
                    "operator.upgrade.instructionsTrimmed",
                    "The operator's instructions are a shortened or older version of the default.",
                  )
                : assessment.instructions === "customized"
                  ? t("operator.upgrade.instructionsCustomized", "You edited the operator's instructions.")
                  : t(
                      "operator.upgrade.instructionsUnknown",
                      "The operator's instructions differ from the current default — either an older default or your own edits.",
                    )}
            </legend>
            {lineage && (
              <p
                className="text-xs text-muted-foreground"
                data-testid="operator-upgrade-lineage"
                data-lineage={lineage.lineage}
              >
                {lineage.lineage === "only-removes"
                  ? t(
                      "operator.upgrade.lineageOnlyRemoves",
                      "Your text only removes lines from the default and adds none of its own, so replacing it is preselected.",
                    )
                  : lineage.lineage === "older-default"
                    ? t(
                        "operator.upgrade.lineageOlderDefault",
                        "Your text only removes lines from the default or keeps wording from an earlier default, and adds none of its own, so replacing it is preselected.",
                      )
                    : t(
                        "operator.upgrade.lineageEdited",
                        "Your text has lines that are in no default the Manager has shipped, so keeping it is preselected.",
                      )}
              </p>
            )}
            <label className="flex items-start gap-2">
              <input
                type="radio"
                name="operator-upgrade-instructions"
                checked={choice === "use-new-default"}
                onChange={() => {
                  setChoice("use-new-default");
                  setReviewed(false);
                }}
                data-testid="operator-upgrade-use-default"
              />
              <span>{t("operator.upgrade.useNewDefault", "Replace them with the new default")}</span>
            </label>
            <label className="flex items-start gap-2">
              <input
                type="radio"
                name="operator-upgrade-instructions"
                checked={choice === "keep-current"}
                onChange={() => setChoice("keep-current")}
                data-testid="operator-upgrade-keep-current"
              />
              <span>
                {t(
                  "operator.upgrade.keepCurrent",
                  "Keep the current text (it will not learn what the new default adds)",
                )}
              </span>
            </label>
          </fieldset>
        )}
        {needsReview && (
          <section className="mt-4 space-y-2 text-sm" data-testid="operator-upgrade-review">
            <h3 className="font-medium">
              {t("operator.upgrade.reviewTitle", "Review the stored instructions")}
            </h3>
            <p className="text-muted-foreground">
              {t(
                "operator.upgrade.reviewBody",
                "These instructions were saved earlier and will be installed on the new operator. Anyone who can edit platform settings could have changed them, so read what differs from the default before you continue.",
              )}
            </p>
            <p className="text-xs text-muted-foreground" data-testid="operator-upgrade-review-summary">
              {t("operator.upgrade.reviewSummary", "{{added}} lines added, {{removed}} default lines removed", {
                added: diffSummary.added,
                removed: diffSummary.removed,
              })}
            </p>
            <pre
              className="max-h-56 overflow-auto rounded-md border border-border bg-muted/40 p-2 font-mono text-xs"
              data-testid="operator-upgrade-diff"
            >
              {diff
                .filter((line) => line.kind !== "same")
                .map((line, i) => (
                  <div
                    key={i}
                    className={cn(
                      "whitespace-pre-wrap",
                      line.kind === "added" ? "bg-warning/15 text-foreground" : "bg-destructive/10 text-muted-foreground line-through",
                    )}
                    data-diff={line.kind}
                  >
                    {line.kind === "added" ? "+ " : "- "}
                    {line.text}
                  </div>
                ))}
            </pre>
            <details>
              <summary className="cursor-pointer text-muted-foreground">
                {t("operator.upgrade.reviewFull", "Show the full stored text")}
              </summary>
              <pre
                className="mt-1 max-h-56 overflow-auto rounded-md border border-border bg-muted/40 p-2 font-mono text-xs whitespace-pre-wrap"
                data-testid="operator-upgrade-stored-body"
              >
                {storedPromptBody}
              </pre>
            </details>
            <label className="flex items-start gap-2">
              <input
                type="checkbox"
                checked={reviewed}
                onChange={(e) => setReviewed(e.target.checked)}
                data-testid="operator-upgrade-review-confirm"
              />
              <span>
                {t("operator.upgrade.reviewConfirm", "I have read these instructions and want to install them")}
              </span>
            </label>
          </section>
        )}
      </AlertDialog>
    </div>
  );
}

/**
 * The compact form of the notice, for surfaces that are not the operator page
 * (the docked drawer, the dashboard): one line and a link to where the upgrade
 * is done. Upgrading from a 380-pixel drawer while chatting with the very agent
 * being replaced would be the wrong place to do it.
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
