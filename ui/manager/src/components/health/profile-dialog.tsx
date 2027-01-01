import { useEffect, useMemo, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import type { HealthProfile, MeasureUnit, ProfileViolation } from "@eddi/app-kit/lib/api/health";
import { normalizeProfile, profileViolations } from "@eddi/app-kit/lib/api/health";
import { healthKeys, useHealthPresets, useHealthProfile, useResetHealthProfile, useSaveHealthProfile } from "./use-agent-health";
import { AccessibleDialog, Button, Skeleton, getErrorMessage } from "./deps";
import { measureLabel } from "./format";
import { Field, NumberField, OverrideRows, ThresholdRows, Violations } from "./profile-fields";
import { inputClass, profileMeasureCatalog, unmatchedViolations } from "./profile-utils";

export interface ProfileMeasureInfo {
  units: Record<string, MeasureUnit>;
  labels: Record<string, string>;
}

type SloKey = "agentTurnSuccess" | "apdexTMs" | "minTurnsForBurnAlert";

/** A field holding text that is not a finite number blocks the save: NaN and Infinity would serialise as null. */
function hasInvalidNumber(p: HealthProfile): boolean {
  const nums = [
    ...Object.values(p.thresholds).flatMap((t) => [t.green, t.red]),
    ...Object.values(p.budgets),
    ...Object.values(p.slo),
  ];
  return nums.some((n) => typeof n === "number" && !Number.isFinite(n));
}

/** The profile editor: preset, critical measures, thresholds, cost budget, SLO and overrides, plus server-side violations shown inline at their path. Mounted only while the dialog is open so its draft always starts from the stored profile. */
function ProfileForm({
  agentId,
  initial,
  info,
  onDone,
}: {
  agentId: string;
  initial: HealthProfile;
  info: ProfileMeasureInfo;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const presets = useHealthPresets();
  const save = useSaveHealthProfile(agentId);
  const reset = useResetHealthProfile(agentId);
  /** A save or a reset is in flight: both buttons stay disabled and both handlers refuse a second write. */
  const busy = save.isPending || reset.isPending;
  const [draft, setDraft] = useState<HealthProfile>(() => normalizeProfile(initial));
  const [violations, setViolations] = useState<ProfileViolation[]>([]);
  const [confirmReset, setConfirmReset] = useState(false);
  const [badNumber, setBadNumber] = useState(false);

  const catalog = useMemo(
    () => profileMeasureCatalog(info.units, draft, presets.data?.find((p) => p.id === draft.preset)),
    [info.units, draft, presets.data],
  );
  const labels = useMemo(
    () => Object.fromEntries(catalog.ids.map((id) => [id, info.labels[id] ?? measureLabel(t, { id, label: id })])),
    [catalog.ids, info.labels, t],
  );
  const general = unmatchedViolations(violations, draft);
  const addable = catalog.ids.filter((id) => !(id in draft.thresholds));

  /** Saves the draft. Unparseable numbers block the save client-side; otherwise a 400 from the server fills `violations` instead of closing the dialog. */
  const submit = () => {
    // One write at a time: a second submit, or a save while the reset runs, is ignored.
    if (busy) return;
    setViolations([]);
    if (hasInvalidNumber(draft)) {
      setBadNumber(true);
      return;
    }
    setBadNumber(false);
    save.mutate(draft, {
      onSuccess: () => {
        toast.success(t("health.profile.saved", "Health profile saved"));
        onDone();
      },
      onError: (error) => setViolations(profileViolations(error)),
    });
  };

  /** Flips the critical flag of a measure in the draft. */
  const toggleCritical = (id: string) =>
    setDraft({ ...draft, critical: draft.critical.includes(id) ? draft.critical.filter((c) => c !== id) : [...draft.critical, id] });
  /** Sets one SLO field in the draft; `undefined` clears it. */
  const setSlo = (key: SloKey, v: number | undefined) => setDraft((d) => ({ ...d, slo: { ...d.slo, [key]: v } }));
  /** Sets the cost-per-resolved-session budget (USD) in the draft; `undefined` removes the key rather than storing it. */
  const setBudget = (v: number | undefined) =>
    setDraft((d) => {
      const budgets = { ...d.budgets };
      if (v === undefined) delete budgets.costPerResolvedUsd;
      else budgets.costPerResolvedUsd = v;
      return { ...d, budgets };
    });

  return (
    <form
      className="space-y-4"
      onSubmit={(e) => {
        e.preventDefault();
        submit();
      }}
      data-testid="health-profile-form"
    >
      {!initial.stored && (
        <p className="text-xs text-muted-foreground">
          {t("health.profile.defaults", "No profile saved yet: these are the defaults. Saving stores them for this agent.")}
        </p>
      )}
      {badNumber && (
        <p className="text-sm text-destructive" role="alert" data-testid="health-profile-bad-number">
          {t("health.profile.badNumber", "Some fields are not numbers. Fix them and save again.")}
        </p>
      )}
      {save.isError && violations.length === 0 && (
        <p className="text-sm text-destructive" role="alert">{getErrorMessage(save.error)}</p>
      )}
      {general.length > 0 && (
        <div role="alert" data-testid="health-profile-general-violations">
          <p className="text-sm font-medium text-destructive">{t("health.profile.otherProblems", "Other problems")}</p>
          <ul className="text-sm text-destructive">
            {general.map((v) => (
              <li key={`${v.path}-${v.message}`}>{`${v.path}: ${v.message}`}</li>
            ))}
          </ul>
        </div>
      )}

      <Field label={t("health.profile.preset", "Preset")} violations={violations} path="preset">
        <select className={inputClass} value={draft.preset} onChange={(e) => setDraft({ ...draft, preset: e.target.value })} data-testid="health-preset">
          {[...new Set([draft.preset, ...(presets.data ?? []).map((p) => p.id)])].map((id) => (
            <option key={id} value={id}>
              {presets.data?.find((p) => p.id === id)?.label ?? id}
            </option>
          ))}
        </select>
      </Field>

      <fieldset>
        <legend className="mb-1 text-xs font-medium">{t("health.profile.critical", "Critical measures")}</legend>
        <p className="mb-1 text-xs text-muted-foreground">{t("health.profile.criticalHint", "A critical measure in the red makes the whole agent need attention.")}</p>
        <div className="flex flex-wrap gap-x-4 gap-y-1">
          {catalog.ids.map((id) => (
            <label key={id} className="flex items-center gap-1.5 text-xs">
              <input type="checkbox" checked={draft.critical.includes(id)} onChange={() => toggleCritical(id)} data-testid={`health-critical-${id}`} />
              {labels[id]}
            </label>
          ))}
        </div>
        <Violations violations={violations} path="critical" />
      </fieldset>

      <fieldset className="space-y-2">
        <legend className="mb-1 text-xs font-medium">{t("health.profile.thresholds", "Thresholds")}</legend>
        <ThresholdRows profile={draft} onChange={setDraft} units={catalog.units} labels={labels} violations={violations} />
        {addable.length > 0 && (
          <select
            className={inputClass}
            aria-label={t("health.profile.addThreshold", "Add a threshold")}
            value=""
            onChange={(e) => e.target.value && setDraft({ ...draft, thresholds: { ...draft.thresholds, [e.target.value]: {} } })}
            data-testid="health-add-threshold"
          >
            <option value="">{t("health.profile.addThreshold", "Add a threshold")}</option>
            {addable.map((id) => (
              <option key={id} value={id}>{labels[id]}</option>
            ))}
          </select>
        )}
      </fieldset>

      <fieldset className="grid gap-3 sm:grid-cols-2">
        <legend className="mb-1 text-xs font-medium">{t("health.profile.budgetsAndSlo", "Budgets and service level")}</legend>
        <Field label={t("health.profile.costPerResolved", "Cost per resolved session (USD)")} violations={violations} path="budgets.costPerResolvedUsd">
          <NumberField
            label={t("health.profile.costPerResolved", "Cost per resolved session (USD)")}
            testId="health-budget-costPerResolvedUsd"
            value={draft.budgets.costPerResolvedUsd}
            unit="usd"
            onValue={setBudget}
          />
        </Field>
        <Field label={t("health.profile.sloSuccess", "Turn success target (%)")} violations={violations} path="slo.agentTurnSuccess">
          <NumberField label={t("health.profile.sloSuccess", "Turn success target (%)")} value={draft.slo.agentTurnSuccess} unit="ratio" onValue={(v) => setSlo("agentTurnSuccess", v)} />
        </Field>
        <Field label={t("health.profile.sloApdex", "Apdex target time (ms)")} violations={violations} path="slo.apdexTMs">
          <NumberField label={t("health.profile.sloApdex", "Apdex target time (ms)")} value={draft.slo.apdexTMs} unit="ms" onValue={(v) => setSlo("apdexTMs", v)} />
        </Field>
        <Field label={t("health.profile.sloMinTurns", "Minimum turns before a burn alert")} violations={violations} path="slo.minTurnsForBurnAlert">
          <NumberField label={t("health.profile.sloMinTurns", "Minimum turns before a burn alert")} value={draft.slo.minTurnsForBurnAlert} unit="count" onValue={(v) => setSlo("minTurnsForBurnAlert", v)} />
        </Field>
      </fieldset>

      <fieldset>
        <legend className="mb-1 text-xs font-medium">{t("health.profile.overrides", "Temporary overrides")}</legend>
        <p className="mb-1 text-xs text-muted-foreground">
          {t("health.profile.overridesHint", "Ignore a measure for a while, with a reason. An override that has expired is dropped silently.")}
        </p>
        <OverrideRows overrides={draft.overrides} onChange={(overrides) => setDraft({ ...draft, overrides })} measureIds={catalog.ids} labels={labels} violations={violations} />
      </fieldset>

      {reset.isError && <p className="text-sm text-destructive" role="alert" data-testid="health-profile-reset-error">{getErrorMessage(reset.error)}</p>}
      <div className="flex flex-wrap justify-between gap-2 border-t border-border pt-3">
        {initial.stored ? (
          <Button
            type="button"
            variant={confirmReset ? "destructive" : "outline"}
            size="sm"
            disabled={busy}
            onClick={() => {
              if (busy) return;
              if (confirmReset) reset.mutate(undefined, { onSuccess: onDone });
              else setConfirmReset(true);
            }}
            data-testid="health-profile-reset"
          >
            {confirmReset ? t("health.profile.confirmReset", "Confirm: back to defaults") : t("health.profile.reset", "Reset to defaults")}
          </Button>
        ) : (
          <span />
        )}
        <div className="flex gap-2">
          <Button type="button" variant="ghost" size="sm" onClick={onDone} data-testid="health-profile-cancel">{t("common.cancel", "Cancel")}</Button>
          <Button type="submit" size="sm" disabled={busy} data-testid="health-profile-save">{t("common.save", "Save")}</Button>
        </div>
      </div>
    </form>
  );
}

/** Edit the agent's health profile (EDIT only: the panel does not offer it otherwise). */
export function ProfileDialog({
  open,
  onClose,
  agentId,
  info,
}: {
  open: boolean;
  onClose: () => void;
  agentId: string;
  info: ProfileMeasureInfo;
}) {
  const { t } = useTranslation();
  const profile = useHealthProfile(agentId, open);
  // The profile the editor opened on: the answer to a request this opening started. Held
  // until the dialog closes, so a background refetch (window focus, a save elsewhere)
  // never unmounts the form and throws away what is being typed; closing clears it, so
  // the next opening waits for the server again.
  const [opened, setOpened] = useState<HealthProfile | null>(null);
  if (!open && opened !== null) setOpened(null);
  const { refetch } = profile;
  const queryClient = useQueryClient();
  useEffect(() => {
    if (!open) return;
    let current = true;
    // A new request, after cancelling any still in flight: a GET that started before
    // this opening may have read the profile before someone saved over it, and neither
    // the cache nor an earlier request's late answer may start the draft. Cancelled
    // explicitly, because a refetch on a query with no data yet joins the GET in flight
    // rather than replacing it.
    void (async () => {
      await queryClient.cancelQueries({ queryKey: healthKeys.profile(agentId) });
      const result = await refetch();
      if (current && result.isSuccess && result.data !== undefined) setOpened(result.data);
    })();
    return () => {
      current = false;
    };
  }, [open, refetch, queryClient, agentId]);
  return (
    <AccessibleDialog open={open} onClose={onClose} title={t("health.profile.title", "Health profile")} maxWidth="max-w-2xl" testId="health-profile-dialog">
      {/* The dialog body has no padding of its own: without this the content ran flush to the edges. */}
      <div className="p-5">
        {/* The draft starts from the profile as the server has it now: a reopened dialog
            waits for its refetch, so a save cannot overwrite a newer profile with a cached one.
            A failed refetch keeps the cached profile in `data`, so the editor needs the latest
            fetch to have succeeded, not merely some data to show. */}
        {opened === null && profile.isFetching && <Skeleton className="h-40 w-full" />}
        {opened === null && profile.isError && !profile.isFetching && (
          <p className="text-sm text-destructive" role="alert" data-testid="health-profile-load-error">{getErrorMessage(profile.error)}</p>
        )}
        {opened !== null && <ProfileForm agentId={agentId} initial={opened} info={info} onDone={onClose} />}
      </div>
    </AccessibleDialog>
  );
}
