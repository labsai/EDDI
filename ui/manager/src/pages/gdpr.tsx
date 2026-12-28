import { useState, useCallback } from "react";
import { useTranslation } from "react-i18next";
import { useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import {
  Download,
  Trash2,
  AlertTriangle,
  FileSearch,
  CheckCircle2,
  Ban,
  ShieldCheck,
  ShieldUser,
} from "lucide-react";
import { Button } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import {
  useDeleteUserData,
  useExportUserData,
  useRestrictProcessing,
  useUnrestrictProcessing,
  useIsProcessingRestricted,
  gdprRestrictedKey,
} from "@/hooks/use-gdpr";
import { useDebounce } from "@eddi/app-kit/hooks/use-debounce";
import type { GdprDeletionResult, UserDataExport } from "@/lib/api/gdpr";

export function GdprPage() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [userId, setUserId] = useState("");
  const [showConfirm, setShowConfirm] = useState(false);
  // The id erasure was requested for, frozen when the dialog opens: it is what
  // the admin types back to confirm and what is deleted, whatever the lookup
  // field says afterwards.
  const [confirmUserId, setConfirmUserId] = useState("");
  const [confirmTyped, setConfirmTyped] = useState("");
  const [result, setResult] = useState<GdprDeletionResult | null>(null);
  const [exportSummary, setExportSummary] = useState<UserDataExport | null>(null);

  const deleteMutation = useDeleteUserData();
  const exportMutation = useExportUserData();
  const restrictMutation = useRestrictProcessing();
  const unrestrictMutation = useUnrestrictProcessing();
  // The status is looked up once typing pauses, not on every keystroke: each
  // character of an id used to fire its own GET for a user who does not exist.
  const debouncedUserId = useDebounce(userId.trim(), 300);
  const statusPending = userId.trim() !== debouncedUserId;
  const {
    data: isRestricted,
    isLoading: restrictQueryLoading,
    isError: restrictError,
  } = useIsProcessingRestricted(debouncedUserId);
  // Until the debounced id catches up, the badge and the toggle would describe
  // the previous id — show "Checking..." and keep the toggle disabled instead.
  const restrictLoading = statusPending || restrictQueryLoading;

  const handleExport = useCallback(() => {
    if (!userId.trim()) return;
    exportMutation.mutate(userId.trim(), {
      onSuccess: (data) => {
        // Recorded BEFORE the download is attempted. Whether this bundle may be
        // handed to a data subject does not depend on the browser managing to
        // save it, and a blocked download must not also swallow the warning
        // that it was incomplete.
        setExportSummary(data);

        // Download as JSON file
        const blob = new Blob([JSON.stringify(data, null, 2)], {
          type: "application/json",
        });
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = `user-data-${userId.trim()}.json`;
        a.click();
        URL.revokeObjectURL(url);
        // The file downloads either way — an incomplete bundle is still the
        // data EDDI holds, and withholding it would help nobody. What must not
        // happen is calling it complete: a DPO who hands this to a data subject
        // as a fulfilled Art. 15/20 request is making a claim the one person
        // who cannot check it has to rely on.
        if (data.complete) {
          toast.success(
            t("gdpr.exportSuccess", "User data exported successfully"),
          );
        } else {
          toast.warning(
            t(
              "gdpr.exportIncomplete",
              "Downloaded, but this bundle is NOT complete — do not send it as a fulfilled Art. 15/20 request.",
            ),
          );
        }
      },
      onError: (error) => {
        toast.error(error.message);
      },
    });
  }, [userId, exportMutation, t]);

  const handleDelete = useCallback(() => {
    if (!confirmUserId || confirmTyped !== confirmUserId) return;
    deleteMutation.mutate(confirmUserId, {
      onSuccess: (data) => {
        setResult(data);
        setShowConfirm(false);
        setConfirmTyped("");
        // A 207 is inside 2xx, so this runs for a partial erasure too — and a
        // green "deleted successfully" over a panel listing failed steps is
        // the message someone repeats to the data subject.
        if (data.complete && isNothingFound(data)) {
          // A mistyped id "succeeds" with every counter at zero: say so rather
          // than announcing an erasure that deleted nothing.
          toast.info(
            t("gdpr.noDataFoundToast", "No data found for this user id — nothing was deleted."),
          );
        } else if (data.complete && data.reviewItems?.length) {
          // Complete for the cascade, not for the person: what was kept still has
          // to be looked at.
          toast.warning(
            t("gdpr.reviewToast", "Erasure finished, but kept documents still need review."),
          );
        } else if (data.complete) {
          toast.success(
            t("gdpr.deleteSuccess", "User data deleted successfully"),
          );
        } else {
          toast.warning(
            t(
              "gdpr.deleteIncomplete",
              "Erasure incomplete — some of this user's data may still exist. Do not report it as fulfilled.",
            ),
          );
        }
      },
      onError: (error) => {
        setShowConfirm(false);
        toast.error(error.message);
      },
    });
  }, [confirmUserId, confirmTyped, deleteMutation, t]);

  const handleToggleRestriction = useCallback(() => {
    if (!userId.trim()) return;
    const uid = userId.trim();
    if (isRestricted) {
      unrestrictMutation.mutate(uid, {
        onSuccess: () => {
          queryClient.invalidateQueries({ queryKey: gdprRestrictedKey(uid) });
          toast.success(t("gdpr.restrictionLifted", "Processing restriction removed"));
        },
        onError: (error) => toast.error(error.message),
      });
    } else {
      restrictMutation.mutate(uid, {
        onSuccess: () => {
          queryClient.invalidateQueries({ queryKey: gdprRestrictedKey(uid) });
          toast.success(t("gdpr.restrictionApplied", "Processing restricted for user"));
        },
        onError: (error) => toast.error(error.message),
      });
    }
  }, [userId, isRestricted, restrictMutation, unrestrictMutation, queryClient, t]);

  const isBusy = restrictMutation.isPending || unrestrictMutation.isPending;

  return (
    <div className="space-y-8" data-testid="gdpr-page">
      {/* Header */}
      <div>
        <h1 className="flex items-center gap-3 text-2xl font-bold text-foreground">
          <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-red-500/10">
            <ShieldUser className="h-5 w-5 text-red-500" />
          </div>
          {t("gdpr.title", "Privacy & Compliance")}
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          {t(
            "gdpr.subtitle",
            "GDPR-compliant user data management — erasure (Art. 17), portability (Art. 15/20), and processing restriction (Art. 18)",
          )}
        </p>
      </div>

      {/* Info Banner */}
      <div className="rounded-xl border border-warning/20 bg-warning/5 p-4 space-y-2">
        <div className="flex items-start gap-2">
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" />
          <div className="space-y-1 text-xs text-foreground">
            <p className="font-semibold">
              {t("gdpr.legalNotice", "Data Protection Notice")}
            </p>
            <p className="text-muted-foreground">
              {t(
                "gdpr.legalDesc",
                "Data export (Art. 15/20) provides a JSON file containing all stored data for a user. Deletion (Art. 17) permanently removes all memories and conversation data, pseudonymizes audit entries, and cannot be undone.",
              )}
            </p>
          </div>
        </div>
      </div>

      {/* Actions */}
      <div className="rounded-xl border border-border bg-card p-6 space-y-5">
        <h2 className="flex items-center gap-2 text-base font-semibold text-foreground">
          <FileSearch className="h-4 w-4 text-primary" />
          {t("gdpr.userLookup", "User Lookup")}
        </h2>

        <div className="flex flex-col gap-3 sm:flex-row sm:items-end">
          <div className="flex-1">
            <label
              htmlFor="gdpr-user-id"
              className="mb-1 block text-xs font-medium text-muted-foreground"
            >
              {t("gdpr.userId", "User ID")}
            </label>
            <input
              id="gdpr-user-id"
              type="text"
              value={userId}
              onChange={(e) => {
                setUserId(e.target.value);
                setResult(null);
                // Both panels name a specific user. Leaving the export warning
                // up while the id below it changes attributes one person's
                // incomplete bundle to another, which is the same misreporting
                // the 207 handling exists to stop.
                setExportSummary(null);
              }}
              placeholder={t("gdpr.userIdPlaceholder", "Enter user ID...")}
              className="h-10 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              data-testid="gdpr-user-id"
            />
          </div>

          <div className="flex flex-wrap gap-2">
            <Button
              variant="secondary"
              onClick={handleExport}
              disabled={!userId.trim() || exportMutation.isPending}
              className="gap-2"
              data-testid="gdpr-export-btn"
            >
              <Download className="h-4 w-4" />
              {exportMutation.isPending
                ? t("gdpr.exporting", "Exporting...")
                : t("gdpr.export", "Export Data")}
            </Button>

            <Button
              variant="destructive"
              onClick={() => {
                setConfirmUserId(userId.trim());
                setConfirmTyped("");
                setShowConfirm(true);
              }}
              disabled={!userId.trim() || deleteMutation.isPending}
              className="gap-2"
              data-testid="gdpr-delete-btn"
            >
              <Trash2 className="h-4 w-4" />
              {deleteMutation.isPending
                ? t("gdpr.deleting", "Deleting...")
                : t("gdpr.delete", "Delete All Data")}
            </Button>
          </div>
        </div>
      </div>

      {/* Processing Restriction (Art. 18) */}
      <div className="rounded-xl border border-border bg-card p-6 space-y-4" data-testid="gdpr-restriction-section">
        <h2 className="flex items-center gap-2 text-base font-semibold text-foreground">
          <Ban className="h-4 w-4 text-warning" />
          {t("gdpr.restrictionTitle", "Processing Restriction (Art. 18)")}
        </h2>
        <p className="text-xs text-muted-foreground leading-relaxed">
          {t(
            "gdpr.restrictionDesc",
            "Restrict processing when a user disputes data accuracy or objects to processing. While restricted, the user's data is preserved but no new conversations can be processed. This is reversible.",
          )}
        </p>

        {/* Status + Toggle */}
        <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
          <div className="flex items-center gap-2">
            {userId.trim() ? (
              restrictLoading ? (
                <span className="inline-flex items-center gap-1.5 rounded-full bg-muted px-3 py-1  text-xs font-medium text-muted-foreground">
                  <div className="h-3 w-3 animate-spin rounded-full border-2 border-muted-foreground border-t-transparent" />
                  {t("gdpr.checkingStatus", "Checking...")}
                </span>
              ) : restrictError ? (
                // Without this branch a failed check fell through to the green
                // "Processing Active" badge — reporting an unknown state as a
                // known-safe one, on a screen about legal obligations.
                <span className="inline-flex items-center gap-1.5 rounded-full bg-muted px-3 py-1 text-xs font-semibold text-muted-foreground" data-testid="restriction-badge-unknown">
                  <AlertTriangle className="h-3 w-3" />
                  {t("gdpr.statusUnknown", "Status unavailable")}
                </span>
              ) : isRestricted ? (
                <span className="inline-flex items-center gap-1.5 rounded-full bg-warning/10 px-3 py-1 text-xs font-semibold text-warning" data-testid="restriction-badge-restricted">
                  <Ban className="h-3 w-3" />
                  {t("gdpr.statusRestricted", "Processing Restricted")}
                </span>
              ) : (
                <span className="inline-flex items-center gap-1.5 rounded-full bg-emerald-500/10 px-3 py-1 text-xs font-semibold text-emerald-600 dark:text-emerald-400" data-testid="restriction-badge-active">
                  <ShieldCheck className="h-3 w-3" />
                  {t("gdpr.statusActive", "Processing Active")}
                </span>
              )
            ) : (
              <span className="text-xs text-muted-foreground italic">
                {t("gdpr.enterUserIdFirst", "Enter a user ID above to check status")}
              </span>
            )}
          </div>

          <Button
            variant={isRestricted ? "secondary" : "destructive"}
            size="sm"
            onClick={handleToggleRestriction}
            // Also blocked when the status check failed: the label and the action
            // both derive from `isRestricted`, so acting on an unknown state could
            // restrict a user the caller meant to unrestrict.
            disabled={!userId.trim() || isBusy || restrictLoading || restrictError}
            className="gap-2"
            data-testid="gdpr-restrict-toggle"
          >
            {isRestricted ? (
              <>
                <ShieldCheck className="h-4 w-4" />
                {isBusy
                  ? t("gdpr.liftingRestriction", "Lifting...")
                  : t("gdpr.liftRestriction", "Lift Restriction")}
              </>
            ) : (
              <>
                <Ban className="h-4 w-4" />
                {isBusy
                  ? t("gdpr.restricting", "Restricting...")
                  : t("gdpr.restrictProcessing", "Restrict Processing")}
              </>
            )}
          </Button>
        </div>
      </div>

      {/* Export completeness. Rendered after a download, because the bundle is
          on the user's disk by then and what they still need is whether they
          may act on it. */}
      {exportSummary && !exportSummary.complete && (
        <div
          className="rounded-xl border border-warning/30 bg-warning/5 p-6 space-y-3"
          data-testid="gdpr-export-incomplete"
        >
          <h3 className="flex items-center gap-2 text-sm font-semibold text-warning">
            <AlertTriangle className="h-4 w-4" />
            {t("gdpr.exportIncompleteTitle", "Incomplete export bundle")}
          </h3>
          <p className="text-xs text-muted-foreground">
            {t(
              "gdpr.exportIncompleteBody",
              "This bundle does not cover everything {{productName}} holds on this user. It must not be handed over as a fulfilled Art. 15/20 request.",
            )}
          </p>
          {exportSummary.omittedCategories.length > 0 && (
            <p className="text-xs text-foreground" data-testid="gdpr-omitted-categories">
              <span className="font-medium">
                {t("gdpr.omittedCategories", "Not exported")}:
              </span>{" "}
              {exportSummary.omittedCategories.join(", ")}
            </p>
          )}
          {exportSummary.failedCategories.length > 0 && (
            <p className="text-xs text-foreground" data-testid="gdpr-failed-categories">
              {t("gdpr.failedCategories", {
                sections: exportSummary.failedCategories
                  .map((name) => t(`gdpr.section.${name}`, name))
                  .join(", "),
                defaultValue:
                  "Missing because the database could not be read: {{sections}}. Export again in a few minutes; if they are still missing, check the server log.",
              })}
            </p>
          )}
          {exportSummary.auditEntriesTruncated && (
            <p className="text-xs text-foreground" data-testid="gdpr-audit-truncated">
              {t(
                "gdpr.auditEntriesTruncated",
                "Only the newest 10,000 audit entries are included. Get the older ones from the audit ledger.",
              )}
            </p>
          )}
          {exportSummary.conversationsTruncated && (
            <p className="text-xs text-foreground" data-testid="gdpr-conversations-truncated">
              {t("gdpr.conversationsTruncated", {
                count: exportSummary.totalConversations,
                defaultValue:
                  "Conversations were capped — the user has {{count}} in total.",
              })}
            </p>
          )}
          {exportSummary.failedConversationIds.length > 0 && (
            <p className="text-xs text-foreground" data-testid="gdpr-failed-conversations">
              {t("gdpr.failedConversations", {
                count: exportSummary.failedConversationIds.length,
                defaultValue:
                  "{{count}} conversation(s) could not be read and are absent from the bundle.",
              })}
            </p>
          )}
        </div>
      )}

      {/* Results */}
      {result && result.complete && isNothingFound(result) && (
        <div
          className="rounded-xl border border-border bg-muted/40 p-6"
          data-testid="gdpr-no-data"
        >
          <h3 className="flex items-center gap-2 text-sm font-semibold text-foreground">
            <FileSearch className="h-4 w-4 text-muted-foreground" />
            {t("gdpr.noDataFoundTitle", "No data found for this user id")}
          </h3>
          <p className="mt-1 text-xs text-muted-foreground">
            {t(
              "gdpr.noDataFoundBody",
              'Nothing was deleted for "{{userId}}". Check the id for typos, then try again.',
              { userId: result.userId || confirmUserId },
            )}
          </p>
        </div>
      )}

      {result && !(result.complete && isNothingFound(result)) && (
        <div
          className={`rounded-xl border p-6 space-y-4 ${
            result.complete
              ? "border-emerald-500/20 bg-emerald-500/5"
              : "border-destructive/30 bg-destructive/5"
          }`}
          data-testid="gdpr-results"
        >
          <h3
            className={`flex items-center gap-2 text-sm font-semibold ${
              result.complete
                ? "text-emerald-600 dark:text-emerald-400"
                : "text-destructive"
            }`}
          >
            {result.complete ? (
              <CheckCircle2 className="h-4 w-4" />
            ) : (
              <AlertTriangle className="h-4 w-4" />
            )}
            {result.complete
              ? t("gdpr.resultsTitle", "Erasure Complete")
              : t("gdpr.resultsPartialTitle", "Erasure Incomplete")}
          </h3>

          {/* The counters below are all non-zero on a partial run too, so
              without this the panel reads as a success that merely deleted
              less. Art. 17 is not fulfilled while a step is outstanding. */}
          {!result.complete && (result.failedSteps.length > 0 || !result.outstanding?.length) && (
            <div className="space-y-2" data-testid="gdpr-failed-steps">
              <p className="text-xs text-destructive">
                {t(
                  "gdpr.resultsPartialBody",
                  "Some of this user's data may still exist. Do not report the erasure as fulfilled until these steps succeed.",
                )}
              </p>
              <ul className="list-disc space-y-1 ps-5 text-xs text-foreground">
                {result.failedSteps.map((step) => (
                  <li key={step} data-testid={`gdpr-failed-step-${step}`}>
                    <code className="font-mono">{step}</code>
                    <span className="text-muted-foreground"> — {failedStepExplanation(t, step)}</span>
                  </li>
                ))}
              </ul>
            </div>
          )}

          {!!result.outstanding?.length && (
            <div className="space-y-2" data-testid="gdpr-outstanding">
              <p className="text-xs text-destructive">
                {t(
                  "gdpr.outstandingBody",
                  "This data is still stored and will be removed later. Do not report the erasure as fulfilled until then. {{productName}} removes it by itself once what each entry names is done. Then repeat the erasure to complete it.",
                )}
              </p>
              <ul className="max-h-48 list-disc space-y-1 overflow-y-auto ps-5 text-xs text-foreground">
                {result.outstanding.map((item, index) => (
                  <li key={index} className="break-words">
                    {item}
                  </li>
                ))}
              </ul>
            </div>
          )}

          {!!result.reviewItems?.length && (
            <div
              className="space-y-2 rounded-lg border border-warning/30 bg-warning/5 px-3 py-2"
              data-testid="gdpr-review-items"
            >
              <p className="flex items-center gap-2 text-xs font-semibold text-warning">
                <AlertTriangle className="h-4 w-4" />
                {t("gdpr.reviewTitle", "Documents still need review")}
              </p>
              <p className="text-xs text-foreground">
                {t(
                  "gdpr.reviewBody",
                  "These documents were kept and can still contain this user's data. Review each one before you report the erasure as fulfilled.",
                )}
              </p>
              <ul className="max-h-48 list-disc space-y-1 overflow-y-auto ps-5 text-xs text-foreground">
                {result.reviewItems.map((item, index) => (
                  <li key={index} className="break-all">
                    <code className="font-mono">{item}</code>
                  </li>
                ))}
              </ul>
            </div>
          )}

          <AuditErasureSummary result={result} />

          <div className="grid grid-cols-2 gap-4 sm:grid-cols-4">
            <ResultCard
              label={t("gdpr.memoriesDeleted", "Memories Deleted")}
              value={result.memoriesDeleted}
            />
            <ResultCard
              label={t("gdpr.conversationsDeleted", "Conversations Deleted")}
              value={result.conversationsDeleted}
            />
            <ResultCard
              label={t("gdpr.conversationMappingsDeleted", "Mappings Deleted")}
              value={result.conversationMappingsDeleted}
            />
            {/* Absent on an EDDI before 6.6, which never redacted audit
                content — no tile then, rather than a "—" that reads as
                "nothing to redact". */}
            {typeof result.auditEntriesRedacted === "number" && (
              <ResultCard
                label={t("gdpr.auditRedacted", "Audit Entries Redacted")}
                value={result.auditEntriesRedacted}
                testId="gdpr-audit-redacted"
              />
            )}
            <ResultCard
              label={t("gdpr.auditPseudonymized", "Audit Pseudonymized")}
              value={result.auditEntriesPseudonymized}
            />
            {/* Was `result.logEntriesPseudonymized` — a name the backend has
                never sent, so this tile rendered undefined on every run. */}
            <ResultCard
              label={t("gdpr.logsPseudonymized", "Logs Pseudonymized")}
              value={result.logsPseudonymized}
            />
            <ResultCard
              label={t("gdpr.attachmentsDeleted", "Attachments Deleted")}
              value={result.attachmentsDeleted}
            />
            <ResultCard
              label={t("gdpr.journalEntriesDeleted", "Journal Entries Deleted")}
              value={result.journalEntriesDeleted}
            />
            <ResultCard
              label={t("gdpr.checkpointsDeleted", "Checkpoints Deleted")}
              value={result.checkpointsDeleted}
            />
            <ResultCard
              label={t("gdpr.groupConversationsDeleted", "Group Conversations Deleted")}
              value={result.groupConversationsDeleted}
            />
            <ResultCard
              label={t("gdpr.sharedArtifactsDeleted", "Shared Artifacts Deleted")}
              value={result.sharedArtifactsDeleted}
            />
            <ResultCard
              label={t("gdpr.schedulesDeleted", "Schedules Deleted")}
              value={result.schedulesDeleted}
            />
            {/* Reported only by a server with team libraries. */}
            {typeof result.additionalDeleted?.teamDocumentsDeleted === "number" && (
              <ResultCard
                label={t("gdpr.teamDocumentsDeleted", "Team Documents Deleted")}
                value={result.additionalDeleted.teamDocumentsDeleted}
                testId="gdpr-team-documents-deleted"
              />
            )}
          </div>
        </div>
      )}

      {/* Confirm Dialog */}
      <AlertDialog
        open={showConfirm}
        onOpenChange={(open) => {
          setShowConfirm(open);
          if (!open) setConfirmTyped("");
        }}
        title={t("gdpr.confirmTitle", "Confirm Data Deletion")}
        description={t(
          "gdpr.confirmDesc",
          'This will permanently delete ALL data for user "{{userId}}". This action cannot be undone.',
          { userId: confirmUserId },
        )}
        confirmLabel={t("gdpr.confirmDelete", "Yes, Delete All Data")}
        variant="destructive"
        onConfirm={handleDelete}
        isPending={deleteMutation.isPending}
        confirmDisabled={confirmTyped !== confirmUserId}
      >
        <div className="space-y-2">
          <label
            htmlFor="gdpr-confirm-id"
            className="block text-xs font-medium text-muted-foreground"
          >
            {t("gdpr.confirmTypeLabel", {
              userId: confirmUserId,
              defaultValue: `Type the user id "${confirmUserId}" to confirm`,
            })}
          </label>
          <input
            id="gdpr-confirm-id"
            type="text"
            value={confirmTyped}
            onChange={(e) => setConfirmTyped(e.target.value)}
            placeholder={confirmUserId}
            autoComplete="off"
            className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-destructive/50"
            data-testid="gdpr-confirm-input"
          />
        </div>
      </AlertDialog>
    </div>
  );
}

/** True when the erasure cascade found nothing for the id — every counter it
 *  reported is zero. Counters an older EDDI omits are ignored, not read as 0. */
function isNothingFound(r: GdprDeletionResult): boolean {
  // Something was found if it was kept for review, whatever the counters say.
  if (r.reviewItems?.length || r.outstanding?.length) return false;
  const counters = [
    r.memoriesDeleted,
    r.conversationsDeleted,
    r.conversationMappingsDeleted,
    r.logsPseudonymized,
    r.auditEntriesPseudonymized,
    r.attachmentsDeleted,
    r.journalEntriesDeleted,
    r.checkpointsDeleted,
    r.groupConversationsDeleted,
    r.sharedArtifactsDeleted,
    r.schedulesDeleted,
    // Counted by cascade participants, such as teamDocumentsDeleted.
    ...Object.values(r.additionalDeleted ?? {}),
  ].filter((v): v is number => typeof v === "number");
  return counters.length > 0 && counters.every((v) => v === 0);
}

/**
 * One counter from the erasure cascade.
 *
 * `value` is optional because six of these counters are newer than the
 * endpoint: an EDDI that predates them omits the fields, and rendering the
 * absence as `0` would claim the cascade found nothing to delete when it never
 * looked. A dash says "not reported", which is the truth. This is also the
 * shape the old `logEntriesPseudonymized` typo produced silently — a blank tile
 * nobody could distinguish from a real zero.
 */
function ResultCard({ label, value, testId }: { label: string; value?: number; testId?: string }) {
  return (
    <div className="rounded-lg border border-border bg-background p-3 text-center" data-testid={testId}>
      <p className="text-2xl font-bold text-foreground">
        {typeof value === "number" ? value : "—"}
      </p>
      <p className="mt-0.5 text-[10px] text-muted-foreground">{label}</p>
    </div>
  );
}

/**
 * What the erasure did to the audit ledger, in words a DPO can repeat.
 *
 * Since EDDI 6.6 an erasure keeps the user's audit rows (record-keeping) but
 * replaces their content with a redaction marker; under
 * `eddi.audit.erasure-mode=pseudonymize` it keeps the content and replaces only
 * the user id; an older EDDI did only the latter and says nothing about it.
 * Three different answers to "is the user's text still in the ledger?", and the
 * counters alone do not tell them apart.
 */
function AuditErasureSummary({ result }: { result: GdprDeletionResult }) {
  const { t } = useTranslation();
  const redacted = result.auditEntriesRedacted;
  let text: string;
  if (typeof redacted !== "number") {
    text = t(
      "gdpr.auditLegacy",
      "This server only replaces the user id in the audit ledger: the prompts and responses recorded there are kept. Server versions 6.6 and later redact them too, unless the server runs with eddi.audit.erasure-mode=pseudonymize.",
    );
  } else if (
    redacted === 0 &&
    result.auditEntriesPseudonymized > 0 &&
    // A redaction that failed also leaves the content in place and the rows
    // pseudonymised, but that is not the legal-hold mode: the failed step says why.
    !result.failedSteps?.includes("auditRedaction")
  ) {
    text = t(
      "gdpr.auditPseudonymizeMode",
      "Audit content was kept: this server runs with eddi.audit.erasure-mode=pseudonymize (for example under a legal hold), so only the user id in the audit ledger was replaced.",
    );
  } else if (redacted === 0 && result.failedSteps?.includes("auditRedaction")) {
    text = t(
      "gdpr.auditRedactionFailed",
      "No audit content was redacted: the redaction step failed (see above), so the prompts and responses recorded in the ledger are still there. Run the erasure again.",
    );
  } else {
    text = t(
      "gdpr.auditRedactedExplanation",
      "The user's audit rows are kept for record-keeping, but their prompts, responses, model details and tool calls were replaced by a redaction marker and the user id was pseudonymised. Rows that verified before were re-signed; a row that had already been tampered with stays marked invalid.",
    );
  }
  return (
    <div className="space-y-1 rounded-lg border border-border bg-background/60 px-3 py-2 text-xs text-muted-foreground" data-testid="gdpr-audit-summary">
      <p>{text}</p>
      {result.complete && typeof redacted === "number" && (
        <p data-testid="gdpr-complete-explanation">
          {t(
            "gdpr.completeExplanation",
            "Complete means every step succeeded, including a final check that no audit row under this user's id still holds unredacted content.",
          )}
        </p>
      )}
    </div>
  );
}

/** A plain-language reading of one failed cascade step. */
function failedStepExplanation(t: ReturnType<typeof useTranslation>["t"], step: string): string {
  switch (step) {
    case "auditRedaction":
      return t(
        "gdpr.failedStep.auditRedaction",
        "Some audit rows still hold this user's prompts or responses. Run the erasure again — it is safe to repeat and only touches what is left. If it keeps failing, the server log names the cause under this erasure's pseudonym.",
      );
    case "auditLedger":
      return t(
        "gdpr.failedStep.auditLedger",
        "The user id could not be replaced in every audit row. Run the erasure again once the database is reachable.",
      );
    case "databaseLogs":
      return t(
        "gdpr.failedStep.databaseLogs",
        "Database log entries could not be pseudonymised. Run the erasure again; log retention also removes them in time.",
      );
    default:
      return t(
        "gdpr.failedStep.generic",
        "This step did not finish. Run the erasure again once the cause in the server log is fixed — it is safe to repeat.",
      );
  }
}
