import { useCallback, useEffect, useMemo, useState } from "react";
import { useIsMutating, useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { AlertTriangle, Eye } from "lucide-react";
import { Button } from "@eddi/ui";
import { CHANNEL_WRITE_KEY, useIsApplyingEmailSenders } from "@/hooks/use-channels";
import { getChannelCurrentVersion } from "@/lib/api/channels";
import { MAIL_CONTROL_SECTIONS } from "./sections";
import type { MailControlContext, MailControlSection } from "./types";

/**
 * The Mail control tab of one email integration (email plan v3 §11): every
 * section the registry lists that this user may see, each fed by its own
 * endpoint and applied on its own. `sections` is the extension point; tests
 * pass their own.
 *
 * Mounted once per integration (not per version): a section's unapplied edit
 * survives another section's save, which moves the page to a new version.
 */
export function MailControlTab({
  ctx,
  sections = MAIL_CONTROL_SECTIONS,
}: {
  ctx: MailControlContext;
  sections?: readonly MailControlSection[];
}) {
  const { t } = useTranslation();
  // The targeted editors always read the current version; the sections that
  // show the stored document show the page's. When the page is on an older
  // version (a bookmark, the version history), say so instead of showing the
  // two side by side as if they were one state.
  const { data: currentVersion } = useQuery({
    queryKey: ["channels", ctx.integrationId, "current-version", ctx.version],
    queryFn: () => getChannelCurrentVersion(ctx.integrationId),
    enabled: !!ctx.integrationId,
  });
  const stale = typeof currentVersion === "number" && currentVersion > ctx.version;

  // While one section's change (or the page's Save) is in flight, the others
  // wait: applied now, they would 409 against it.
  const applyingSenders = useIsApplyingEmailSenders(ctx.integrationId);
  const saving = useIsMutating({ mutationKey: CHANNEL_WRITE_KEY }) > 0 || applyingSenders;

  // Which sections hold an unapplied edit; the page's guard reads the union.
  const [dirty, setDirty] = useState<Record<string, { dirty: boolean; blocksSave: boolean }>>({});
  const anyDirty = Object.values(dirty).some((section) => section.dirty);
  const anyBlocksSave = Object.values(dirty).some((section) => section.blocksSave);
  const { onDirtyChange } = ctx;
  useEffect(() => {
    onDirtyChange?.(anyDirty, anyBlocksSave);
  }, [anyDirty, anyBlocksSave, onDirtyChange]);
  useEffect(() => () => onDirtyChange?.(false), [onDirtyChange]);
  const reportDirty = useCallback(
    (id: string, value: boolean, blocksSave: boolean) =>
      setDirty((prev) => (prev[id]?.dirty === value && prev[id].blocksSave === blocksSave ? prev : { ...prev, [id]: { dirty: value, blocksSave } })),
    [],
  );
  const reporters = useMemo(
    () => Object.fromEntries(sections.map((s) => [s.id, (value: boolean, blocksSave = value) => reportDirty(s.id, value, blocksSave)])),
    [sections, reportDirty],
  );

  const state = ctx.accessState ?? "known";
  const shown = sections.filter((section) => ctx.access.canView && (section.visible?.(ctx) ?? true));

  if (!ctx.access.canView) {
    return (
      <div className="space-y-4" data-testid="mail-control-tab">
        {state === "loading" ? (
          <p className="text-xs text-muted-foreground" data-testid="mail-control-access-loading">
            {t("mailControl.accessLoading", "Checking what you may do with this integration…")}
          </p>
        ) : (
          <div className="space-y-2 rounded-lg border border-border/60 px-3 py-2 text-xs" role="alert" data-testid="mail-control-access-unknown">
            <p>{t("mailControl.accessUnknown", "Your access to this integration could not be determined, so nothing is shown.")}</p>
            {ctx.onRetryAccess && (
              <Button type="button" size="sm" variant="outline" data-testid="mail-control-access-retry" onClick={ctx.onRetryAccess}>
                {t("common.retry", "Retry")}
              </Button>
            )}
          </div>
        )}
      </div>
    );
  }

  return (
    <div className="space-y-4" data-testid="mail-control-tab">
      {stale && (
        <div className="flex flex-wrap items-center gap-2 rounded-lg border border-warning/40 bg-warning/5 px-3 py-2 text-xs" role="status" data-testid="mail-control-stale">
          <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
          <span className="min-w-0 flex-1">
            {t("mailControl.stale", {
              version: ctx.version,
              current: currentVersion,
              defaultValue: "This is version {{version}}; the current one is {{current}}. Some sections show the current version, others this one.",
            })}
          </span>
          <Button type="button" size="sm" variant="outline" data-testid="mail-control-stale-open" onClick={() => ctx.onChanged(currentVersion)}>
            {t("mailControl.openCurrent", "Open the current version")}
          </Button>
        </div>
      )}
      {!ctx.access.canEdit && (
        <p className="flex items-center gap-2 rounded-lg border border-border/60 bg-muted/30 px-3 py-2 text-xs text-muted-foreground" data-testid="mail-control-view-only">
          <Eye className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
          {t("mailControl.viewOnly", "You can view this integration, not change it.")}
        </p>
      )}
      {ctx.access.canEdit && ctx.disabled && !ctx.versionLoading && (
        <p className="rounded-lg border border-warning/40 bg-warning/5 px-3 py-2 text-xs" data-testid="mail-control-save-first">
          {t("mailControl.saveFirst", "Save or discard the changes in the Settings view first; each section here is applied on its own.")}
        </p>
      )}
      {shown.map((section) => {
        const Icon = section.icon;
        const headingId = `mail-control-${section.id}-heading`;
        const sectionCtx: MailControlContext = {
          ...ctx,
          disabled: ctx.disabled || saving,
          // While a section is being applied there is nothing to save first either.
          versionLoading: ctx.versionLoading || (saving && !ctx.disabled),
          onDirtyChange: reporters[section.id],
        };
        return (
          <section
            key={section.id}
            aria-labelledby={headingId}
            className="space-y-3 rounded-xl border border-border/50 p-5"
            data-testid={`mail-control-section-${section.id}`}
          >
            <div className="space-y-1">
              <h2 id={headingId} className="flex items-center gap-2 text-sm font-semibold">
                <Icon className="h-4 w-4 text-primary" aria-hidden="true" />
                {t(section.title[0], section.title[1])}
              </h2>
              <p className="text-xs text-muted-foreground">{t(section.description[0], section.description[1])}</p>
            </div>
            <section.Component ctx={sectionCtx} />
          </section>
        );
      })}
    </div>
  );
}
