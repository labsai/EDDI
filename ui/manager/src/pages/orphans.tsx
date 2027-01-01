import { useState, useCallback, useMemo, useEffect } from "react";
import { useOnboarding } from "@/hooks/use-onboarding";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import {
  Trash2,
  Search,
  AlertTriangle,
  Loader2,
  ScanSearch,
  Copy,
  Link2Off,
  CheckCircle2,
} from "lucide-react";
import { Link } from "react-router-dom";
import { useOrphanScan, usePurgeOrphans } from "@/hooks/use-orphans";
import { isScanComplete, type OrphanInfo } from "@/lib/api/orphans";
import { getExtensionTypeConfig, getResourceSlugForExtension } from "@eddi/app-kit/lib/api/extensions";
import { RESOURCE_TYPES } from "@eddi/app-kit/lib/api/resources";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { ErrorState } from "@/components/shared/error-state";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";

/** Extract resource ID from a URI like eddi://ai.labs.rules/rulestore/rulesets/abc123?version=1 */
function extractIdFromUri(uri: string): string {
  try {
    const normalised = uri.startsWith("eddi://")
      ? uri.replace("eddi://", "http://")
      : uri;
    const url = new URL(normalised, "http://dummy");
    const segments = url.pathname.split("/").filter(Boolean);
    return segments[segments.length - 1] ?? uri;
  } catch {
    // Fallback: take last path segment
    const parts = uri.split("/");
    const last = parts[parts.length - 1] ?? uri;
    return last.split("?")[0] ?? last;
  }
}

/** Extract version from URI query string */
function extractVersionFromUri(uri: string): string | null {
  try {
    const normalised = uri.startsWith("eddi://")
      ? uri.replace("eddi://", "http://")
      : uri;
    const url = new URL(normalised, "http://dummy");
    return url.searchParams.get("version");
  } catch {
    const match = uri.match(/[?&]version=(\d+)/);
    return match?.[1] ?? null;
  }
}

/**
 * Where an orphan can be inspected, or null when it has no detail page.
 *
 * The store segment of the URI is authoritative (`/rulestore/rulesets/<id>`);
 * the extension type is the fallback, because a renamed step type carries the
 * old spelling in `type` while its URI still names the real store.
 */
function detailPath(orphan: OrphanInfo, id: string): string | null {
  const store = /\/([a-z]+store)\//i.exec(orphan.resourceUri)?.[1]?.toLowerCase();
  if (store === "workflowstore") return `/manage/workflowview/${id}`;
  // The wire type is "ai.labs.rules"; the extension table is keyed "eddi://ai.labs.rules".
  const extension = orphan.type.startsWith("eddi://") ? orphan.type : `eddi://${orphan.type}`;
  const slug =
    RESOURCE_TYPES.find((rt) => rt.store === store)?.slug ??
    getResourceSlugForExtension(extension);
  return slug ? `/manage/resources/${slug}/${id}` : null;
}

// ─── Component ───────────────────────────────────────────────────────────────

export function OrphansPage() {
  const { t } = useTranslation();

  const maybeAutoStart = useOnboarding((s) => s.maybeAutoStart);
  useEffect(() => { const t = setTimeout(() => maybeAutoStart("orphans"), 500); return () => clearTimeout(t); }, [maybeAutoStart]);

  const [includeDeleted, setIncludeDeleted] = useState(false);
  const [showPurgeConfirm, setShowPurgeConfirm] = useState(false);
  const [purgeConfirmText, setPurgeConfirmText] = useState("");

  const {
    data: report,
    isFetching: isScanning,
    isError: scanFailed,
    error: scanError,
    refetch: scan,
    dataUpdatedAt,
  } = useOrphanScan(includeDeleted);

  const purge = usePurgeOrphans();

  const handleScan = useCallback(() => {
    scan();
  }, [scan]);

  const handlePurge = useCallback(() => {
    purge.mutate(includeDeleted, {
      onSuccess: (result) => {
        toast.success(
          t("orphans.purgeSuccess", {
            count: result.deletedCount,
            defaultValue: "{{count}} unused resources deleted",
          })
        );
        setShowPurgeConfirm(false);
        setPurgeConfirmText("");
        scan();
      },
      onError: (err) => {
        setShowPurgeConfirm(false);
        // The purge endpoint's one 409 is `incomplete_scan`: EDDI re-scanned
        // references before deleting, the scan did not finish, and it refused
        // rather than delete on a partial picture. Say that in the user's
        // language, keep the backend's cause as the detail, and re-scan so the
        // incomplete-scan banner explains the list.
        if (isApiError(err) && err.status === 409) {
          toast.error(
            t(
              "orphans.purgeIncompleteScan",
              "Nothing was deleted: {{productName}} could not finish checking which resources are still in use. Re-scan and try again.",
            ),
            { description: getErrorMessage(err) },
          );
          scan();
          return;
        }
        toast.error(t("orphans.purgeFailed", "Purge failed"), { description: getErrorMessage(err) });
      },
    });
  }, [purge, includeDeleted, t, scan]);

  // Group orphans by type
  const orphansByType = useMemo(() => {
    if (!report?.orphans) return null;
    return report.orphans.reduce<Record<string, OrphanInfo[]>>(
      (groups, orphan) => {
        const key = orphan.type;
        if (!groups[key]) groups[key] = [];
        groups[key].push(orphan);
        return groups;
      },
      {}
    );
  }, [report]);

  // Copy URI to clipboard
  const copyUri = useCallback(
    (uri: string) => {
      navigator.clipboard.writeText(uri).then(
        () => toast.success(t("common.copied", "Copied")),
        () => toast.error(t("common.error"))
      );
    },
    [t]
  );

  return (
    <div className="space-y-6" data-testid="orphans-page">
      {/* Header */}
      <div className="flex flex-col gap-4 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="flex items-center gap-2 text-2xl font-bold text-foreground">
            <Link2Off className="h-6 w-6 text-primary" />
            {t("orphans.title", "Unused resources")}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            {t(
              "orphans.description",
              "Find and clean up resources not referenced by any agent or workflow."
            )}
          </p>
        </div>
        <div className="flex items-center gap-3">
          <label className="flex items-center gap-2 text-sm text-muted-foreground">
            <input
              type="checkbox"
              checked={includeDeleted}
              onChange={(e) => setIncludeDeleted(e.target.checked)}
              className="h-4 w-4 rounded border-input bg-background text-primary accent-primary"
              data-testid="include-deleted-checkbox"
            />
            {t("orphans.includeDeleted", "Include soft-deleted")}
          </label>
          <button
            onClick={handleScan}
            disabled={isScanning}
            className="inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50"
            data-testid="scan-button"
          >
            {isScanning ? (
              <Loader2 className="h-4 w-4 animate-spin" />
            ) : (
              <Search className="h-4 w-4" />
            )}
            {t("orphans.scan", "Scan")}
          </button>
        </div>
      </div>

      {/* A failed scan used to fall back to the pre-scan prompt, as if nothing
          had been asked. */}
      {scanFailed && !isScanning && !report && (
        <div data-testid="orphans-scan-error">
          <ErrorState
            message={t("orphans.scanFailed", "The scan failed: {{reason}}", { reason: getErrorMessage(scanError) })}
            onRetry={handleScan}
            retryLabel={t("common.retry")}
          />
        </div>
      )}
      {scanFailed && !isScanning && report && (
        <div data-testid="orphans-scan-error">
          <RefetchErrorNotice onRetry={handleScan} message={t("orphans.scanFailed", "The scan failed: {{reason}}", { reason: getErrorMessage(scanError) })} />
        </div>
      )}

      {/* Pre-scan empty state */}
      {!report && !isScanning && !scanFailed && (
        <div className="flex flex-col items-center justify-center rounded-xl border-2 border-dashed border-border bg-card/50 px-6 py-16 text-center" data-testid="pre-scan-state">
          <div className="mb-4 flex h-16 w-16 items-center justify-center rounded-2xl bg-primary/10">
            <ScanSearch className="h-8 w-8 text-primary" />
          </div>
          <h2 className="text-lg font-semibold text-foreground">
            {t("orphans.scanPromptTitle", "Scan your platform")}
          </h2>
          <p className="mt-2 max-w-md text-sm text-muted-foreground">
            {t(
              "orphans.scanPromptDesc",
              "Find extension configs (rules, API calls, LLMs, outputs) that are not referenced by any workflow or agent. Clean up unused resources to keep your platform tidy."
            )}
          </p>
          <button
            onClick={handleScan}
            disabled={isScanning}
            className="mt-6 inline-flex items-center gap-2 rounded-lg bg-primary px-5 py-2.5 text-sm font-medium text-primary-foreground transition-colors hover:bg-primary/90 disabled:opacity-50"
            data-testid="pre-scan-button"
          >
            {isScanning ? <Loader2 className="h-4 w-4 animate-spin" /> : <ScanSearch className="h-4 w-4" />}
            {t("orphans.runScan", "Run Scan")}
          </button>
        </div>
      )}

      {/* Scanning indicator */}
      {isScanning && !report && (
        <div className="flex flex-col items-center justify-center rounded-xl border border-border bg-card px-6 py-16 text-center">
          <Loader2 className="mb-4 h-10 w-10 animate-spin text-primary" />
          <p className="text-sm text-muted-foreground">
            {t("orphans.scanning", "Scanning resources…")}
          </p>
        </div>
      )}

      {/* Results */}
      {report && (
        <div className="space-y-4">
          {/* An incomplete reference scan makes MORE resources look
              unreferenced, never fewer, so the list below is a set of false
              positives rather than a shorter true one. EDDI refuses to purge on
              one; saying so here is the difference between understanding why
              and clicking Purge into an unexpected 409. */}
          {!isScanComplete(report) && (
            <div
              className="flex items-start gap-3 rounded-xl border border-destructive/30 bg-destructive/5 p-4"
              data-testid="orphans-scan-incomplete"
            >
              <AlertTriangle className="mt-0.5 h-5 w-5 shrink-0 text-destructive" />
              <div className="space-y-1">
                <p className="text-sm font-medium text-destructive">
                  {t("orphans.scanIncomplete", "This scan did not finish")}
                </p>
                <p className="text-xs text-muted-foreground">
                  {t(
                    "orphans.scanIncompleteBody",
                    "Resources that are still in use may be listed as unused. Purging is blocked until a scan completes.",
                  )}
                </p>
                {report.scanWarning && (
                  <p className="text-xs font-mono text-foreground" data-testid="orphans-scan-warning">
                    {report.scanWarning}
                  </p>
                )}
              </div>
            </div>
          )}

          {/* Summary card */}
          <div className="rounded-xl border border-border bg-card p-4 shadow-sm">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-3">
                {report.totalOrphans === 0 ? (
                  <div className="flex h-10 w-10 items-center justify-center rounded-lg bg-green-500/10">
                    <CheckCircle2 className="h-5 w-5 text-green-500" />
                  </div>
                ) : (
                  <div className="flex h-10 w-10 items-center justify-center rounded-lg bg-warning/10">
                    <AlertTriangle className="h-5 w-5 text-warning" />
                  </div>
                )}
                <div>
                  <p className="text-lg font-semibold text-foreground">
                    {report.totalOrphans === 0
                      ? t("orphans.noOrphans", "No unused resources found")
                      : t("orphans.found", {
                          count: report.totalOrphans,
                          defaultValue: "{{count}} unused resources found",
                        })}
                  </p>
                  <p className="text-xs text-muted-foreground">
                    {t("orphans.lastScanned", "Last scanned")}:{" "}
                    {/* When the scan ran, not when this re-rendered. */}
                    <span data-testid="orphans-last-scanned">
                      {new Date(dataUpdatedAt).toLocaleTimeString()}
                    </span>
                  </p>
                </div>
              </div>

              <div className="flex items-center gap-2">
                {/* The backend purges every orphan or none (and re-checks each one
                    is still unreferenced right before deleting it). There used to
                    be per-row checkboxes and a "Delete N selected" button here that
                    opened the purge-ALL confirmation — a selection the server never
                    receives. A client-side per-resource delete would skip that
                    re-check, so the selection is gone rather than faked. */}
                {report.totalOrphans > 0 && isScanComplete(report) && !scanFailed && (
                  <>
                    <button
                      onClick={() => setShowPurgeConfirm(true)}
                      className="inline-flex items-center gap-2 rounded-lg bg-destructive px-4 py-2 text-sm font-medium text-destructive-foreground transition-colors hover:bg-destructive/90"
                      data-testid="purge-button"
                    >
                      <Trash2 className="h-4 w-4" />
                      {t("orphans.purge", "Purge All")}
                    </button>
                  </>
                )}
              </div>
            </div>
          </div>

          {/* Orphan list grouped by type */}
          {orphansByType &&
            Object.entries(orphansByType).map(([type, orphans]) => {
              const config = getExtensionTypeConfig(type);
              const TypeIcon = config.icon;

              return (
                <div
                  key={type}
                  className="rounded-xl border border-border bg-card shadow-sm overflow-hidden"
                >
                  {/* Group header */}
                  <div className="flex items-center justify-between border-b border-border px-4 py-3 bg-muted/30">
                    <div className="flex items-center gap-3">
                      <TypeIcon className={`h-4 w-4 ${config.color}`} />
                      <h3 className="text-sm font-semibold text-foreground">
                        {config.label}
                      </h3>
                    </div>
                    <span className="rounded-full bg-muted px-2.5 py-0.5 text-xs font-medium text-muted-foreground">
                      {orphans.length}
                    </span>
                  </div>

                  {/* Orphan entries */}
                  <div className="divide-y divide-border/50">
                    {orphans.map((orphan, idx) => {
                      const resourceId = extractIdFromUri(orphan.resourceUri);
                      const version = extractVersionFromUri(orphan.resourceUri);
                      const detail = detailPath(orphan, resourceId);

                      return (
                        <div
                          key={`${orphan.resourceUri}-${idx}`}
                          className="flex items-center gap-3 px-4 py-3 transition-colors hover:bg-muted/30"
                        >
                          {/* Type icon */}
                          <TypeIcon className={`h-4 w-4 shrink-0 ${config.color} opacity-50`} />

                          {/* Name + URI */}
                          <div className="min-w-0 flex-1">
                            {detail ? (
                              <Link
                                to={detail}
                                className="block truncate text-sm font-medium text-foreground hover:text-primary hover:underline"
                                data-testid="orphan-detail-link"
                              >
                                {orphan.name || resourceId}
                              </Link>
                            ) : (
                              <p className="truncate text-sm font-medium text-foreground">
                                {orphan.name || resourceId}
                              </p>
                            )}
                            <div className="mt-0.5 flex items-center gap-2">
                              <span className="truncate font-mono text-[11px] text-muted-foreground">
                                {resourceId}
                              </span>
                              <button
                                onClick={() => copyUri(orphan.resourceUri)}
                                className="shrink-0 rounded p-0.5 text-muted-foreground/50 hover:text-muted-foreground transition-colors"
                                title={t("common.copy", "Copy")}
                                aria-label={t("common.copy", "Copy")}
                              >
                                <Copy className="h-3 w-3" />
                              </button>
                            </div>
                          </div>

                          {/* Version badge */}
                          {version && (
                            <span className="shrink-0 rounded-full bg-primary/10 px-2 py-0.5 text-[10px] font-medium text-primary">
                              v{version}
                            </span>
                          )}

                          {/* Deleted badge */}
                          {orphan.deleted && (
                            <span className="shrink-0 rounded bg-destructive/10 px-2 py-0.5 text-[10px] font-semibold uppercase tracking-wider text-destructive">
                              {t("orphans.softDeleted", "Deleted")}
                            </span>
                          )}
                        </div>
                      );
                    })}
                  </div>
                </div>
              );
            })}
        </div>
      )}

      <AlertDialog
        open={showPurgeConfirm}
        onOpenChange={(open) => {
          setShowPurgeConfirm(open);
          if (!open) setPurgeConfirmText("");
        }}
        variant="destructive"
        title={t("orphans.purge", "Purge All")}
        description={t("orphans.confirmPurge", {
          count: report?.orphans.length ?? 0,
          defaultValue:
            "Permanently delete all {{count}} unused resources? This cannot be undone.",
        })}
        confirmLabel={t("orphans.purge", "Purge All")}
        onConfirm={handlePurge}
        isPending={purge.isPending}
        confirmDisabled={
          scanFailed || purgeConfirmText.trim() !== String(report?.orphans.length ?? 0)
        }
      >
        <div className="space-y-2">
          <p className="text-xs text-muted-foreground">
            {t(
              "orphans.reviewHint",
              "Open a resource from the list to inspect it first; every unused resource on the list is deleted.",
            )}
          </p>
          <label
            htmlFor="orphans-purge-confirm"
            className="block text-xs font-medium text-muted-foreground"
          >
            {t("orphans.typeToConfirm", {
              count: report?.orphans.length ?? 0,
              defaultValue: "Type {{count}} to confirm",
            })}
          </label>
          <input
            id="orphans-purge-confirm"
            type="text"
            inputMode="numeric"
            autoComplete="off"
            value={purgeConfirmText}
            onChange={(e) => setPurgeConfirmText(e.target.value)}
            className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-destructive/50"
            data-testid="orphans-purge-confirm-input"
          />
        </div>
      </AlertDialog>
    </div>
  );
}
