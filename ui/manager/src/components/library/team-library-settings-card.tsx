import { useId, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { Save } from "lucide-react";
import { Button } from "@eddi/ui";
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card";
import { ErrorState } from "@/components/shared/error-state";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { useTeamLibrarySettings, useSaveTeamLibrarySettings } from "@eddi/app-kit/hooks/use-document-library";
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

type Field = "maxDocuments" | "maxTotalBytes" | "retentionDays" | "maxConcurrentJobs" | "allowExternalShare";

/** `undefined` is a text that is not a number yet. */
type Value = number | boolean | null | undefined;

/** A field the person changed: what they entered, and what was stored then. */
interface Edit {
  input: Partial<Draft>;
  base: Value;
}

type Edits = Partial<Record<Field, Edit>>;

const FIELDS: readonly Field[] = ["maxDocuments", "maxTotalBytes", "retentionDays", "maxConcurrentJobs", "allowExternalShare"];

const storedValue = (settings: TeamLibrarySettings, field: Field): Value => settings[field] ?? null;

function draftValue(draft: Draft, field: Field): Value {
  if (field === "allowExternalShare") return draft.allowExternalShare;
  if (field === "maxTotalBytes") return draft.bytes.trim() ? toBytes(draft.bytes, draft.unit) : null;
  return parseWhole(draft[field]);
}

/**
 * The stored settings with the person's edits over them: an untouched field
 * follows the server. So does one they changed and then put back, once the
 * server's value moves.
 */
function draftWith(settings: TeamLibrarySettings, edits: Edits): Draft {
  const stored = draftOf(settings);
  let draft = stored;
  for (const field of FIELDS) {
    const edit = edits[field];
    if (!edit) continue;
    const changed = draftValue({ ...stored, ...edit.input }, field) !== edit.base;
    if (changed || storedValue(settings, field) === edit.base) draft = { ...draft, ...edit.input };
  }
  return draft;
}

function SettingsForm({ view, spaceId }: { view: TeamLibrarySettingsView; spaceId: string }) {
  const { t, i18n } = useTranslation();
  const uid = useId();
  const [edits, setEdits] = useState<Edits>({});
  const update = useSaveTeamLibrarySettings(spaceId);
  const draft = draftWith(view.settings, edits);
  const { effective, operatorMaximum: max } = view;
  const number = new Intl.NumberFormat(i18n.language);

  const bytes = draftValue(draft, "maxTotalBytes") as number | null | undefined;

  const edit = (field: Field, patch: Partial<Draft>) =>
    setEdits((all) => {
      const current = draftWith(view.settings, all);
      const input: Partial<Draft> =
        field === "maxTotalBytes"
          ? { bytes: current.bytes, unit: current.unit, ...patch }
          : patch;
      const previous = all[field];
      const stored = storedValue(view.settings, field);
      // An edit that was put back and then overtaken by the server starts over.
      const live = previous && (draftValue(current, field) !== stored || previous.base === stored);
      return { ...all, [field]: { input, base: live ? previous.base : stored } };
    });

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
  const changed = FIELDS.filter((field) => edits[field] !== undefined && draftValue(draft, field) !== edits[field].base);
  const dirty = changed.some((field) => draftValue(draft, field) !== storedValue(view.settings, field));

  const save = () => {
    if (invalid || !dirty || update.isPending) return;
    update.mutate(
      {
        changes: Object.fromEntries(changed.map((field) => [field, draftValue(draft, field)])),
        base: Object.fromEntries(changed.map((field) => [field, edits[field]!.base])),
      },
      {
        onSuccess: ({ view: stored, conflicts }) => {
          if (conflicts.length === 0) {
            setEdits({});
            toast.success(t("teamLibraries.saved"));
            return;
          }
          // What the person entered stays; saving again now overwrites knowingly.
          setEdits((all) => {
            const next = { ...all };
            for (const field of conflicts as Field[]) next[field] = { ...next[field]!, base: storedValue(stored.settings, field) };
            return next;
          });
        },
      },
    );
  };

  const fieldLabels: Record<Field, string> = {
    maxDocuments: t("teamLibraries.maxDocuments"),
    maxTotalBytes: t("teamLibraries.maxTotalBytes"),
    retentionDays: t("teamLibraries.retentionDays"),
    maxConcurrentJobs: t("teamLibraries.maxConcurrentJobs"),
    allowExternalShare: t("teamLibraries.allowExternalShare"),
  };
  /** A number field someone else changed, with what they stored. */
  const storedText = (field: Field) => {
    const value = update.data?.view.settings[field as keyof TeamLibrarySettings];
    if (typeof value !== "number") return t("teamLibraries.operatorValue");
    return field === "maxTotalBytes" ? formatBytes(value) : number.format(value);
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
      onChange={(e) => edit(id, { [id]: e.target.value })}
      placeholder={t("teamLibraries.operatorValue")}
      aria-invalid={errors[id] ? true : undefined}
      aria-describedby={described(id, errors[id])}
      data-testid={`team-library-${id}`}
    />
  );
  const orUnlimited = (n: number, show: (n: number) => string) => (n > 0 ? show(n) : t("teamLibraries.unlimited"));

  return (
    <form
      noValidate
      onSubmit={(e) => {
        e.preventDefault();
        save();
      }}
    >
      {/* Held while saving: an edit made then would be dropped by the answer. */}
      <fieldset className="min-w-0 space-y-5" disabled={update.isPending}>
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
                onChange={(e) => edit("maxTotalBytes", { bytes: e.target.value })}
                placeholder={t("teamLibraries.operatorValue")}
                aria-invalid={errors.maxTotalBytes ? true : undefined}
                aria-describedby={described("maxTotalBytes", errors.maxTotalBytes)}
                data-testid="team-library-maxTotalBytes"
              />
              <select
                value={draft.unit}
                onChange={(e) => edit("maxTotalBytes", { unit: e.target.value as ByteUnit })}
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
              onChange={(e) => edit("allowExternalShare", { allowExternalShare: e.target.checked })}
              aria-describedby={`${uid}-share-hint`}
              data-testid="team-library-share"
            />
            {t("teamLibraries.allowExternalShare")}
          </label>
          <p id={`${uid}-share-hint`} className="text-xs text-muted-foreground">
            {max.allowExternalShare ? t("teamLibraries.shareHint") : t("teamLibraries.shareOperatorOff")}
          </p>
        </div>
        {update.data && update.data.conflicts.length > 0 && (
          <div className="space-y-1 rounded-lg border border-warning/40 bg-warning/10 p-3 text-sm text-foreground" role="alert" data-testid="team-library-conflict">
            <p>{t("teamLibraries.conflict")}</p>
            <ul className="list-disc ps-5">
              {(update.data.conflicts as Field[]).map((field) => (
                <li key={field}>{t("teamLibraries.conflictItem", { field: fieldLabels[field], value: storedText(field) })}</li>
              ))}
            </ul>
          </div>
        )}
        {update.isError && (
          <p className="text-sm text-destructive" role="alert" data-testid="team-library-save-error">
            {getErrorMessage(update.error)}
          </p>
        )}
        <div className="flex justify-end">
          <Button type="submit" disabled={invalid || !dirty} data-testid="team-library-save">
            <Save aria-hidden="true" />
            {t("common.save", "Save")}
          </Button>
        </div>
      </fieldset>
    </form>
  );
}
