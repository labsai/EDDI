import { useTranslation } from "react-i18next";
import { WATCH_ALERT_EVENTS, type AlertCondition, type WatchAlertEvent } from "@eddi/app-kit/lib/api/alerts";
import { useAllEnrichedChannelDescriptors } from "@/hooks/use-channels";
import { watchEventLabel } from "@/lib/watch-alert-text";

/** The condition of a WATCH rule: which watches (none chosen: all) and which events. */
export function WatchCondition({ condition, onChange }: { condition: AlertCondition; onChange: (patch: Partial<AlertCondition>) => void }) {
  const { t } = useTranslation();
  const channels = useAllEnrichedChannelDescriptors();
  const watches = (channels.data ?? []).filter((c) => c.channelType === "watch");
  const ids = condition.watchIds ?? [];
  const events = condition.watchEvents ?? [];
  // A chosen watch that no longer exists (or is not listed here) stays visible, so saving cannot drop it unseen.
  const rows = [
    ...watches.map((w) => ({ id: w.id, name: w.name || w.id })),
    ...ids.filter((id) => !watches.some((w) => w.id === id)).map((id) => ({ id, name: id })),
  ];

  const toggleWatch = (id: string) => onChange({ watchIds: ids.includes(id) ? ids.filter((x) => x !== id) : [...ids, id] });
  const toggleEvent = (event: WatchAlertEvent) => {
    const on = new Set(events);
    if (on.has(event)) on.delete(event);
    else on.add(event);
    onChange({ watchEvents: WATCH_ALERT_EVENTS.filter((e) => on.has(e)) });
  };

  return (
    <div className="space-y-3" data-testid="alert-rule-watch">
      <div className="space-y-1" role="group" aria-label={t("alerts.watches", "Watches")}>
        <p className="text-xs text-muted-foreground">{t("alerts.watchesHint", "Watches to report (none chosen: all)")}</p>
        {rows.length === 0 && <p className="text-xs text-muted-foreground">{t("alerts.noWatches", "No source watches yet.")}</p>}
        <div className="flex flex-wrap gap-4">
          {rows.map((w) => (
            <label key={w.id} className="flex items-center gap-2 text-sm break-all">
              <input type="checkbox" className="h-4 w-4 accent-primary" checked={ids.includes(w.id)} onChange={() => toggleWatch(w.id)} data-testid={`alert-rule-watch-id-${w.id}`} />
              {w.name}
            </label>
          ))}
        </div>
      </div>
      <div className="space-y-1" role="group" aria-label={t("alerts.watchEventsLabel", "Events")}>
        <p className="text-xs text-muted-foreground">{t("alerts.watchEventsLabel", "Events")}</p>
        <div className="grid gap-2 sm:grid-cols-2">
          {WATCH_ALERT_EVENTS.map((event) => (
            <label key={event} className="flex items-center gap-2 text-sm">
              <input type="checkbox" className="h-4 w-4 accent-primary" checked={events.includes(event)} onChange={() => toggleEvent(event)} data-testid={`alert-rule-watch-event-${event}`} />
              {watchEventLabel(t, event)}
            </label>
          ))}
        </div>
      </div>
    </div>
  );
}
