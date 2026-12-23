import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Save } from "lucide-react";
import { Button } from "@eddi/ui";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { ErrorState } from "@/components/shared/error-state";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { useTeamLibrarySettings, useUpdateTeamLibrarySettings } from "@eddi/app-kit/hooks/use-document-library";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { formatBytes } from "@eddi/app-kit/lib/api/attachments";
import type { TeamLibrarySettings, TeamLibrarySettingsView } from "@eddi/app-kit/lib/api/document-library";
import { BYTE_UNITS, splitBytes, toBytes, type ByteUnit } from "@/lib/byte-units";

/** One team library's limits, for administrators (`GET|PUT /documentlibrary/teams/{spaceId}/settings`). */
export function TeamLibrarySettingsCard({ team }: { team: { id: string; label: string } }) {
  const { t } = useTranslation();
  const { data, isLoading, error, refetch } = useTeamLibrarySettings(team.id);

  return (
    <Card data-testid="team-library-settings">
      <CardHeader>
        <CardTitle dir="auto">{t("teamLibraries.settingsOf", { team: team.label })}</CardTitle>
        <CardDescription>{t("teamLibraries.settingsHint")}</CardDescription>
      </CardHeader>
      <CardContent>
        {isLoading ? (
          <Skeleton className="h-40 w-full" />
        ) : data ? (
          <SettingsForm view={data} spaceId={team.id} />
        ) : isApiError(error) && error.status === 404 ? (
          <p className="rounded-lg border border-primary/20 bg-primary/5 p-4 text-sm" data-testid="team-library-disabled">
            {t("teamLibraries.disabled")}
          </p>
        ) : (
          <ErrorState error={error} onRetry={() => void refetch()} />
        )}
      </CardContent>
    </Card>
  );
}

type NumberField = "maxDocuments" | "retentionDays" | "maxConcurrentJobs";

interface Draft {
  maxDocuments: string;
  retentionDays: string;
  maxConcurrentJobs: string;
  bytes: string;
  unit: ByteUnit;
  allowExternalShare: boolean;
}

function draftOf(settings: TeamLibrarySettings): Draft {
  const text = (value?: number | null) => (value == null ? "" : String(value));
  const size = splitBytes(settings.maxTotalBytes);
  return {
    maxDocuments: text(settings.maxDocuments),
    retentionDays: text(settings.retentionDays),
    maxConcurrentJobs: text(settings.maxConcurrentJobs),
    bytes: size.amount,
    unit: size.unit,
    allowExternalShare: settings.allowExternalShare,
  };
}

/** Empty means "the operator's value"; anything else a whole number from 1 up to the operator's maximum. */
function parseWhole(text: string): number | null | undefined {
  const trimmed = text.trim();
  if (!trimmed) return null;
  const value = Number(trimmed);
  return Number.isSafeInteger(value) ? value : undefined;
}

function SettingsForm({ view, spaceId }: { view: TeamLibrarySettingsView; spaceId: string }) {
  const { t, i18n } = useTranslation();
  const uid = useId();
  const [draft, setDraft] = useState(() => draftOf(view.settings));
  const update = useUpdateTeamLibrarySettings(spaceId);
  const { effective, operatorMaximum: max } = view;
  const number = new Intl.NumberFormat(i18n.language);

  const bytes = draft.bytes.trim() ? toBytes(draft.bytes, draft.unit) : null;

  /** What is wrong with a value, or null. The server checks the same bounds. */
  const problem = (value: number | null | undefined, limit: number, show: (n: number) => string, alwaysBound = false): string | null => {
    if (value === null) return null;
    if (value === undefined || value < 1) return t("teamLibraries.atLeastOne");
    if ((alwaysBound || limit > 0) && value > limit) return t("teamLibraries.aboveMaximum", { max: show(limit) });
    return null;
  };

  const plain = (n: number) => number.format(n);
  const days = (n: number) => t("teamLibraries.days", { n: number.format(n) });
  const errors = {
    maxDocuments: problem(parseWhole(draft.maxDocuments), max.maxDocuments, plain),
    maxTotalBytes: problem(bytes, max.maxTotalBytes, formatBytes),
    retentionDays: problem(parseWhole(draft.retentionDays), max.retentionDays, days),
    maxConcurrentJobs: problem(parseWhole(draft.maxConcurrentJobs), max.maxConcurrentJobs, plain, true),
  };
  const invalid = Object.values(errors).some((e) => e !== null);
  const dirty = JSON.stringify(draft) !== JSON.stringify(draftOf(view.settings));

  const save = () => {
    if (invalid || !dirty) return;
    // The PUT replaces the settings, so everything stored goes back with it,
    // a field this form does not know included.
    const settings: TeamLibrarySettings = {
      ...view.settings,
      maxDocuments: parseWhole(draft.maxDocuments) ?? null,
      maxTotalBytes: bytes ?? null,
      retentionDays: parseWhole(draft.retentionDays) ?? null,
      maxConcurrentJobs: parseWhole(draft.maxConcurrentJobs) ?? null,
      allowExternalShare: draft.allowExternalShare,
    };
    update.mutate(settings, {
      onSuccess: (saved) => {
        setDraft(draftOf(saved.settings));
        toast.success(t("teamLibraries.saved"));
      },
    });
  };

  /** Label, control, what applies now and the most the operator allows. */
  const row = (id: string, label: string, control: ReactNode, now: string, limit: string | null, error: string | null, hint?: string) => (
    <div className="space-y-1.5">
      <label htmlFor={`${uid}-${id}`} className="text-sm font-medium text-foreground">
        {label}
      </label>
      {control}
      <p id={`${uid}-${id}-hint`} className="text-xs text-muted-foreground">
        {[t("teamLibraries.now", { value: now }), limit === null ? t("teamLibraries.noOperatorLimit") : t("teamLibraries.operatorMaximum", { value: limit }), hint]
          .filter(Boolean)
          .join(" ")}
      </p>
      {error && (
        <p id={`${uid}-${id}-error`} className="text-xs text-destructive" role="alert">
          {error}
        </p>
      )}
    </div>
  );
  const described = (id: string, error: string | null) => `${uid}-${id}-hint${error ? ` ${uid}-${id}-error` : ""}`;

  const numberInput = (id: NumberField) => (
    <Input
      id={`${uid}-${id}`}
      type="number"
      inputMode="numeric"
      min={1}
      step={1}
      value={draft[id]}
      onChange={(e) => setDraft((d) => ({ ...d, [id]: e.target.value }))}
      placeholder={t("teamLibraries.operatorValue")}
      aria-invalid={errors[id] ? true : undefined}
      aria-describedby={described(id, errors[id])}
      data-testid={`team-library-${id}`}
    />
  );
  const orUnlimited = (n: number, show: (n: number) => string) => (n > 0 ? show(n) : t("teamLibraries.unlimited"));

  return (
    <form
      className="space-y-5"
      noValidate
      onSubmit={(e) => {
        e.preventDefault();
        save();
      }}
    >
      <div className="grid gap-5 sm:grid-cols-2">
        {row(
          "maxDocuments",
          t("teamLibraries.maxDocuments"),
          numberInput("maxDocuments"),
          orUnlimited(effective.maxDocuments, plain),
          max.maxDocuments > 0 ? plain(max.maxDocuments) : null,
          errors.maxDocuments,
          t("teamLibraries.removedCount"),
        )}
        {row(
          "maxTotalBytes",
          t("teamLibraries.maxTotalBytes"),
          <div className="flex gap-2">
            <Input
              id={`${uid}-maxTotalBytes`}
              type="number"
              inputMode="decimal"
              min={0}
              step="any"
              value={draft.bytes}
              onChange={(e) => setDraft((d) => ({ ...d, bytes: e.target.value }))}
              placeholder={t("teamLibraries.operatorValue")}
              aria-invalid={errors.maxTotalBytes ? true : undefined}
              aria-describedby={described("maxTotalBytes", errors.maxTotalBytes)}
              data-testid="team-library-maxTotalBytes"
            />
            <select
              value={draft.unit}
              onChange={(e) => setDraft((d) => ({ ...d, unit: e.target.value as ByteUnit }))}
              aria-label={t("teamLibraries.unit")}
              className="h-10 rounded-lg border border-input bg-background px-2 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-primary/50"
              data-testid="team-library-unit"
            >
              {BYTE_UNITS.map((unit) => (
                <option key={unit} value={unit}>
                  {unit}
                </option>
              ))}
            </select>
          </div>,
          orUnlimited(effective.maxTotalBytes, formatBytes),
          max.maxTotalBytes > 0 ? formatBytes(max.maxTotalBytes) : null,
          errors.maxTotalBytes,
        )}
        {row(
          "retentionDays",
          t("teamLibraries.retentionDays"),
          numberInput("retentionDays"),
          effective.retentionDays > 0 ? days(effective.retentionDays) : t("teamLibraries.keptForever"),
          max.retentionDays > 0 ? days(max.retentionDays) : null,
          errors.retentionDays,
          t("teamLibraries.retentionHint"),
        )}
        {row(
          "maxConcurrentJobs",
          t("teamLibraries.maxConcurrentJobs"),
          numberInput("maxConcurrentJobs"),
          plain(effective.maxConcurrentJobs),
          plain(max.maxConcurrentJobs),
          errors.maxConcurrentJobs,
        )}
      </div>
      <div className="space-y-1">
        <label className="flex items-start gap-2 text-sm font-medium text-foreground">
          <input
            type="checkbox"
            className="mt-0.5 accent-primary"
            checked={draft.allowExternalShare}
            // Off can always be stored; on has no effect until the operator allows it.
            disabled={!max.allowExternalShare && !draft.allowExternalShare}
            onChange={(e) => setDraft((d) => ({ ...d, allowExternalShare: e.target.checked }))}
            aria-describedby={`${uid}-share-hint`}
            data-testid="team-library-share"
          />
          {t("teamLibraries.allowExternalShare")}
        </label>
        <p id={`${uid}-share-hint`} className="text-xs text-muted-foreground">
          {max.allowExternalShare ? t("teamLibraries.shareHint") : t("teamLibraries.shareOperatorOff")}
        </p>
      </div>
      {update.isError && (
        <p className="text-sm text-destructive" role="alert" data-testid="team-library-save-error">
          {getErrorMessage(update.error)}
        </p>
      )}
      <div className="flex justify-end">
        <Button type="submit" disabled={invalid || !dirty || update.isPending} data-testid="team-library-save">
          <Save aria-hidden="true" />
          {t("common.save", "Save")}
        </Button>
      </div>
    </form>
  );
}
