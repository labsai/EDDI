import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { ChevronDown, ChevronRight, History } from "lucide-react";
import { Badge, Button } from "@eddi/ui";
import { isApiError } from "@eddi/app-kit/lib/api-client";
import { cn } from "@eddi/app-kit/lib/utils";
import { ErrorState } from "@/components/shared/error-state";
import { useConfigChanges } from "@/hooks/use-config-changes";
import type { ConfigChange, ConfigChangeKind, ConfigChangeOrigin, ConfigCollection } from "@/lib/api/config-changes";
import { formatDateTimeWithZone } from "@/lib/date-format";

interface ChangeHistoryPanelProps {
  collection: ConfigCollection;
  resourceId: string;
  /** The version on screen, marked in the list. */
  currentVersion: number;
  /** The newest version; a new one makes the panel read the history again. */
  latestVersion: number;
  /** Opens a version. Without it versions are shown as plain text. */
  onOpenVersion?: (version: number) => void;
  /** Unsaved edits: switching versions would drop them, so the links are off. */
  openDisabled?: boolean;
  className?: string;
}

/**
 * Who changed this resource, when, how and why.
 *
 * Collapsed by default, and nothing is requested until it is opened. Reasons are
 * the author's own words and are rendered as text only.
 */
export function ChangeHistoryPanel({
  collection,
  resourceId,
  currentVersion,
  latestVersion,
  onOpenVersion,
  openDisabled = false,
  className,
}: ChangeHistoryPanelProps) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const contentId = useId();

  return (
    <section className={cn("rounded-xl border bg-card shadow-sm", className)} data-testid="change-history">
      <button
        type="button"
        onClick={() => setOpen((v) => !v)}
        className="flex w-full items-center justify-between gap-3 p-4 text-start"
        aria-expanded={open}
        aria-controls={contentId}
        data-testid="change-history-toggle"
      >
        <span className="flex min-w-0 items-center gap-2">
          <History className="h-5 w-5 shrink-0 text-muted-foreground" aria-hidden="true" />
          <span className="min-w-0">
            <span className="block text-base font-semibold text-foreground">{t("changeHistory.title", "Change history")}</span>
            <span className="block text-xs text-muted-foreground">
              {t("changeHistory.subtitle", "Who changed this, when and why")}
            </span>
          </span>
        </span>
        {open ? (
          <ChevronDown className="h-4 w-4 shrink-0 text-muted-foreground" aria-hidden="true" />
        ) : (
          <ChevronRight className="h-4 w-4 shrink-0 text-muted-foreground rtl:rotate-180" aria-hidden="true" />
        )}
      </button>
      <div id={contentId} hidden={!open} className="border-t border-border p-4">
        {open && (
          <ChangeList
            key={resourceId}
            collection={collection}
            resourceId={resourceId}
            currentVersion={currentVersion}
            latestVersion={latestVersion}
            onOpenVersion={onOpenVersion}
            openDisabled={openDisabled}
          />
        )}
      </div>
    </section>
  );
}

function ChangeList({
  collection,
  resourceId,
  currentVersion,
  latestVersion,
  onOpenVersion,
  openDisabled,
}: Omit<ChangeHistoryPanelProps, "className">) {
  const { t } = useTranslation();
  const query = useConfigChanges(collection, resourceId, latestVersion, true);

  if (query.isPending) {
    return (
      <p className="text-sm text-muted-foreground" role="status">
        {t("common.loading", "Loading…")}
      </p>
    );
  }
  if (!query.data) {
    const status = isApiError(query.error) ? query.error.status : undefined;
    if (status === 403) {
      return (
        <p className="text-sm text-muted-foreground" data-testid="change-history-forbidden">
          {t("changeHistory.forbidden", "You do not have access to the change history.")}
        </p>
      );
    }
    if (status === 404) {
      return (
        <p className="text-sm text-muted-foreground" data-testid="change-history-unavailable">
          {t("changeHistory.unavailable", "This {{productName}} server does not offer a change history.")}
        </p>
      );
    }
    return (
      <ErrorState
        error={query.error}
        message={t("changeHistory.loadError", "The change history could not be loaded.")}
        onRetry={() => void query.refetch()}
        retryLabel={t("common.retry", "Retry")}
      />
    );
  }

  const changes = query.data.pages.flat();
  if (changes.length === 0) {
    return (
      <p className="text-sm text-muted-foreground" data-testid="change-history-empty">
        {t(
          "changeHistory.empty",
          "No changes recorded. {{productName}} records changes since server version 6.8; versions written before that have no entry.",
        )}
      </p>
    );
  }

  const oldest = Math.min(...changes.map((c) => c.resourceVersion ?? Number.POSITIVE_INFINITY));
  const startsLate = !query.hasNextPage && Number.isFinite(oldest) && oldest > 1;

  return (
    <div className="space-y-3">
      {changes.some((c) => c.redacted) && (
        <p className="text-xs text-muted-foreground" data-testid="change-history-redacted">
          {t("changeHistory.redacted", "Reasons and details are shown to people who can edit this.")}
        </p>
      )}
      <ol className="divide-y divide-border">
        {changes.map((change, i) => (
          <ChangeRow
            // Rows carry no id, and one version can have several (a save, then a rename).
            key={`${change.at}-${change.kind}-${change.resourceVersion ?? ""}-${i}`}
            change={change}
            current={change.resourceVersion === currentVersion}
            onOpenVersion={onOpenVersion}
            openDisabled={openDisabled}
          />
        ))}
      </ol>
      {query.hasNextPage && (
        <Button
          variant="outline"
          size="sm"
          onClick={() => void query.fetchNextPage()}
          disabled={query.isFetchingNextPage}
          data-testid="change-history-more"
        >
          {query.isFetchingNextPage ? t("common.loading", "Loading…") : t("changeHistory.showOlder", "Show older changes")}
        </Button>
      )}
      {query.isFetchNextPageError && (
        <p className="text-xs text-destructive" role="alert">
          {t("changeHistory.loadError", "The change history could not be loaded.")}
        </p>
      )}
      {startsLate && (
        <p className="text-xs text-muted-foreground" data-testid="change-history-starts-late">
          {t(
            "changeHistory.startsLate",
            "Versions before v{{version}} have no entry: they were written before {{productName}} recorded changes.",
            { version: oldest },
          )}
        </p>
      )}
    </div>
  );
}

function ChangeRow({
  change,
  current,
  onOpenVersion,
  openDisabled,
}: {
  change: ConfigChange;
  current: boolean;
  onOpenVersion?: (version: number) => void;
  openDisabled?: boolean;
}) {
  const { t } = useTranslation();
  const version = change.resourceVersion;
  const canOpen = !!onOpenVersion && version !== undefined && !current && change.kind !== "DELETE_PERMANENT";
  const details = detailsOf(t, change);

  return (
    <li className="space-y-1 py-3 first:pt-0 last:pb-0" data-testid="change-history-row">
      <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-sm">
        {version !== undefined &&
          (canOpen ? (
            <button
              type="button"
              onClick={() => onOpenVersion(version)}
              disabled={openDisabled}
              data-testid={`change-history-open-${version}`}
              className="rounded-md bg-primary/10 px-1.5 py-0.5 text-xs font-semibold text-primary hover:bg-primary/20 disabled:opacity-50"
              aria-label={t("changeHistory.openVersion", "Open version {{version}}", { version })}
              title={
                openDisabled
                  ? t("editor.versionLockedDirty", "Save or discard your changes to switch versions")
                  : t("changeHistory.openVersion", "Open version {{version}}", { version })
              }
            >
              v{version}
            </button>
          ) : (
            <span
              className="rounded-md bg-secondary px-1.5 py-0.5 text-xs font-semibold text-foreground"
              aria-current={current ? "true" : undefined}
              title={current ? t("changeHistory.shown", "Shown now") : undefined}
            >
              v{version}
            </span>
          ))}
        <span className="font-medium text-foreground">{kindLabel(t, change.kind)}</span>
        <span className="text-foreground" title={change.actor}>
          {actorName(t, change)}
        </span>
        <Badge variant="secondary">{originLabel(t, change.origin)}</Badge>
        <time dateTime={new Date(change.at).toISOString()} className="text-xs text-muted-foreground sm:ms-auto">
          {formatDateTimeWithZone(change.at, false)}
        </time>
      </div>
      {!change.redacted &&
        (change.note ? (
          <p className="whitespace-pre-wrap break-words text-sm text-foreground" dir="auto" data-testid="change-history-note">
            {change.note}
          </p>
        ) : (
          <p className="text-xs italic text-muted-foreground" data-testid="change-history-no-reason">{t("changeHistory.noReason", "No reason given")}</p>
        ))}
      {details.length > 0 && <p className="break-words text-xs text-muted-foreground">{details.join(" · ")}</p>}
    </li>
  );
}

function actorName(t: TFunction, change: ConfigChange): string {
  if (change.syntheticActor === "system") return t("changeHistory.actor.system", "{{productName}} itself");
  if (change.syntheticActor === "anonymous") return t("changeHistory.actor.anonymous", "Anonymous (sign-in was off)");
  // An administrator gets the raw principal, which still says who it was.
  return change.actorLabel ?? change.actor ?? t("changeHistory.actor.unknown", "Unknown person");
}

function kindLabel(t: TFunction, kind: ConfigChangeKind): string {
  const labels: Record<ConfigChangeKind, string> = {
    CREATE: t("changeHistory.kind.CREATE", "Created"),
    UPDATE: t("changeHistory.kind.UPDATE", "Changed"),
    DELETE: t("changeHistory.kind.DELETE", "Deleted"),
    DELETE_PERMANENT: t("changeHistory.kind.DELETE_PERMANENT", "Permanently deleted"),
    RENAME: t("changeHistory.kind.RENAME", "Renamed"),
    SHARING: t("changeHistory.kind.SHARING", "Sharing changed"),
    IMPORT: t("changeHistory.kind.IMPORT", "Imported"),
    SYNC: t("changeHistory.kind.SYNC", "Synced"),
    ROLLBACK: t("changeHistory.kind.ROLLBACK", "Undone"),
  };
  return labels[kind] ?? kind;
}

function originLabel(t: TFunction, origin: ConfigChangeOrigin): string {
  const labels: Record<ConfigChangeOrigin, string> = {
    API: t("changeHistory.origin.API", "API"),
    MCP: t("changeHistory.origin.MCP", "MCP tool"),
    CASCADE: t("changeHistory.origin.CASCADE", "Agent cascade"),
    IMPORT: t("changeHistory.origin.IMPORT", "Import"),
    SYNC: t("changeHistory.origin.SYNC", "Sync"),
    AGENT: t("changeHistory.origin.AGENT", "Agent"),
    SYSTEM: t("changeHistory.origin.SYSTEM", "System"),
  };
  return labels[origin] ?? origin;
}

/** EDDI's own apps by the name the user sees; any other client says its own. */
function clientName(t: TFunction, client: string): string {
  if (client === "manager") return t("nav.modeManager", "Manager");
  if (client === "workforce") return t("nav.modeWorkforce", "Workforce");
  return client;
}

function detailsOf(t: TFunction, change: ConfigChange): string[] {
  const details: string[] = [];
  if (change.client) details.push(t("changeHistory.client", "Made with: {{client}}", { client: clientName(t, change.client) }));
  if (change.via) details.push(change.via);
  if (change.restoredFrom !== undefined) {
    details.push(t("changeHistory.restoredFrom", "Restores v{{version}}", { version: change.restoredFrom }));
  }
  if (change.compatible === true) {
    details.push(t("changeHistory.compatible", "Marked compatible with existing conversations"));
  }
  return details;
}
