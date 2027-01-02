import { useId, useMemo } from "react";
import { useTranslation } from "react-i18next";
import { Input } from "@eddi/app-kit/components/ui/input";
import {
  DEFAULT_TIME_ZONE,
  describeCron,
  isValidCron,
  listTimeZones,
  nextCronFires,
} from "@eddi/app-kit/lib/api/schedules";
import { WATCH_DEFAULTS, type WatchSettings } from "@/lib/watch-channel";
import { formatWatchTime } from "@/lib/watch-format";
import { useWatchStatus } from "@/hooks/use-watch";

const selectClass =
  "flex h-9 w-full rounded-lg border border-border bg-background px-3 text-sm text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary";

/**
 * When a watch is polled: every N minutes (`pollSeconds`) or at fixed times
 * (`cron` in `timeZone`). The two exclude each other, so choosing one removes the
 * other. The mode is read from the value: a `cron` key, even an empty one being
 * typed, means fixed times.
 */
export function WatchScheduleFields({
  watch, onChange, zonelessId,
}: {
  watch: WatchSettings;
  onChange: (patch: Partial<WatchSettings>) => void;
  /** A saved watch whose cron names no zone: its status says which one the deployment uses. */
  zonelessId?: string;
}) {
  const { t, i18n } = useTranslation();
  const uid = useId();
  const fixed = watch.cron != null;
  const cron = watch.cron ?? "";
  // Empty: the watch names none, so the deployment's default applies. It is known for a saved watch only.
  const deploymentZone = useWatchStatus(zonelessId ?? "").data?.timeZone;
  const zone = watch.timeZone ?? "";
  const runsIn = zone || deploymentZone;
  const zones = useMemo(() => {
    const all = listTimeZones();
    return !zone || all.includes(zone) ? all : [zone, ...all];
  }, [zone]);
  const valid = fixed && isValidCron(cron);
  const description = valid ? describeCron(cron, (k, d, vars) => t(k, { defaultValue: d, ...(vars ?? {}) }), i18n.language) : null;
  const next = valid && runsIn ? nextCronFires(cron, 3, new Date(), runsIn) : [];

  return (
    <div className="space-y-2 sm:col-span-2" data-testid="watch-schedule">
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div className="space-y-1">
          <label htmlFor={`${uid}-mode`} className="text-xs font-medium">{t("sourceWatch.scheduleMode", "How often")}</label>
          <select
            id={`${uid}-mode`}
            data-testid="watch-schedule-mode"
            className={selectClass}
            value={fixed ? "cron" : "interval"}
            onChange={(e) =>
              onChange(
                e.target.value === "cron"
                  ? { cron: "0 8 * * *", timeZone: DEFAULT_TIME_ZONE, pollSeconds: undefined }
                  : { cron: undefined, timeZone: undefined },
              )
            }
          >
            <option value="interval">{t("sourceWatch.scheduleInterval", "Every N minutes")}</option>
            <option value="cron">{t("sourceWatch.scheduleCron", "At fixed times")}</option>
          </select>
        </div>
        {!fixed && (
          <div className="space-y-1">
            <label htmlFor={`${uid}-minutes`} className="text-xs font-medium">{t("sourceWatch.pollMinutes", "Minutes between polls")}</label>
            <Input
              id={`${uid}-minutes`}
              data-testid="watch-poll-minutes"
              type="number"
              step="any"
              className="h-9 text-sm"
              value={watch.pollSeconds == null ? "" : watch.pollSeconds / 60}
              placeholder={String(WATCH_DEFAULTS.pollSeconds / 60)}
              onChange={(e) => onChange({ pollSeconds: e.target.value === "" ? undefined : Math.round(Number(e.target.value) * 60) })}
            />
            <p className="text-[10px] text-muted-foreground">{t("sourceWatch.pollMinutesHint", "5 to 1440. Empty uses 15.")}</p>
          </div>
        )}
        {fixed && (
          <>
            <div className="space-y-1">
              <label htmlFor={`${uid}-cron`} className="text-xs font-medium">{t("sourceWatch.cron", "Cron expression")}</label>
              <Input
                id={`${uid}-cron`}
                data-testid="watch-cron"
                className="h-9 text-sm font-mono"
                value={cron}
                placeholder="0 8 * * *"
                onChange={(e) => onChange({ cron: e.target.value })}
              />
              {description && <p className="text-[10px] text-muted-foreground" data-testid="watch-cron-description">{description}</p>}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-zone`} className="text-xs font-medium">{t("sourceWatch.timeZone", "Time zone")}</label>
              <select id={`${uid}-zone`} data-testid="watch-time-zone" className={selectClass} value={zone} onChange={(e) => onChange({ timeZone: e.target.value || undefined })}>
                <option value="">{t("sourceWatch.zoneDefault", "Deployment default")}</option>
                {zones.map((z) => <option key={z} value={z}>{z}</option>)}
              </select>
            </div>
          </>
        )}
      </div>
      {fixed && !runsIn && (
        <p className="text-[10px] text-muted-foreground" data-testid="watch-cron-default-zone">
          {t("sourceWatch.zoneDefaultHint", "The deployment's default time zone applies, so the next runs are not shown here. Choose a time zone to see them.")}
        </p>
      )}
      {next.length > 0 && (
        <p className="text-[10px] text-muted-foreground" data-testid="watch-cron-next">
          {t("sourceWatch.nextRuns", "Next runs (your local time): {{times}}", { times: next.map((d) => formatWatchTime(d.toISOString(), i18n.language)).join(" · ") })}
        </p>
      )}
    </div>
  );
}
