import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { RefreshCw } from "lucide-react";
import { Badge, Button, formatUsd } from "@eddi/ui";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { useIsAdminOrUnknown } from "@eddi/app-kit/hooks/use-auth";
import { usePollWatch, useWatchStatus } from "@/hooks/use-watch";
import { formatWatchTime } from "@/lib/watch-format";
import { FeedLink } from "./watch-preview";

/** How much of a day's limit is used, as a bar; nothing without a limit. */
function UsageBar({ used, limit, label, testId }: { used: number; limit?: number | null; label: string; testId: string }) {
  if (limit == null || limit <= 0) return null;
  const percent = Math.min(100, (used / limit) * 100);
  return (
    <div
      role="progressbar"
      data-testid={testId}
      aria-label={label}
      aria-valuemin={0}
      aria-valuemax={100}
      aria-valuenow={Math.round(percent)}
      className="mt-1 h-1.5 w-40 max-w-full overflow-hidden rounded-full bg-muted"
    >
      <div className={percent >= 100 ? "h-full bg-destructive" : percent >= 80 ? "h-full bg-warn-500" : "h-full bg-primary"} style={{ width: `${percent}%` }} />
    </div>
  );
}

/** The state of a saved watch: schedule, today's use against its limits, and every source. */
export function WatchStatusPanel({ integrationId, canEdit, dirty }: { integrationId: string; canEdit: boolean; dirty: boolean }) {
  const { t, i18n } = useTranslation();
  const status = useWatchStatus(integrationId);
  // Watch alert rules cover no agent, so only an administrator can see or write them.
  const isAdmin = useIsAdminOrUnknown();
  const poll = usePollWatch(integrationId);
  const time = (value: string | null | undefined) => formatWatchTime(value, i18n.language);

  const pollNow = () =>
    poll.mutate(undefined, {
      onSuccess: () => toast.success(t("sourceWatch.pollStarted", "Poll started.")),
      onError: (error) => {
        const code = isApiError(error) ? error.status : 0;
        if (code === 429) toast.warning(t("sourceWatch.pollTooSoon", "This watch was polled less than a minute ago. Try again shortly."));
        else if (code === 409) toast.warning(t("sourceWatch.pollRunning", "A poll is already running."));
        else toast.error(getErrorMessage(error));
      },
    });

  if (status.isError) {
    return (
      <p className="text-xs text-destructive break-words" role="alert" data-testid="watch-status-error">
        {getErrorMessage(status.error)}
      </p>
    );
  }
  const data = status.data;
  if (!data) return <p className="text-xs text-muted-foreground">{t("common.loading", "Loading…")}</p>;
  const today = data.today;

  return (
    <div className="space-y-3" data-testid="watch-status">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <dl className="grid grid-cols-2 gap-x-6 gap-y-1 text-xs">
          <dt className="text-muted-foreground">{t("sourceWatch.lastPoll", "Last poll")}</dt>
          <dd data-testid="watch-last-poll">{time(data.lastPollAt)}</dd>
          <dt className="text-muted-foreground">{t("sourceWatch.nextPoll", "Next poll")}</dt>
          <dd data-testid="watch-next-poll">{time(data.nextPollAt)}</dd>
          <dt className="text-muted-foreground">{t("sourceWatch.pending", "Items waiting")}</dt>
          <dd data-testid="watch-pending">{data.pendingItems}</dd>
          <dt className="text-muted-foreground">{t("sourceWatch.startsToday", "Starts today")}</dt>
          <dd data-testid="watch-deliveries">
            {t("sourceWatch.ofLimit", "{{used}} of {{limit}}", { used: today.deliveries, limit: today.maxDeliveries })}
            <UsageBar testId="watch-starts-bar" used={today.deliveries} limit={today.maxDeliveries} label={t("sourceWatch.startsToday", "Starts today")} />
          </dd>
          <dt className="text-muted-foreground">{t("sourceWatch.spentToday", "Spent today")}</dt>
          <dd data-testid="watch-spent">
            {today.budgetUsd == null
              ? formatUsd(today.spentUsd)
              : t("sourceWatch.ofLimit", "{{used}} of {{limit}}", { used: formatUsd(today.spentUsd), limit: formatUsd(today.budgetUsd) })}
            <UsageBar testId="watch-spent-bar" used={today.spentUsd} limit={today.budgetUsd} label={t("sourceWatch.spentToday", "Spent today")} />
          </dd>
        </dl>
        <Button size="sm" variant="outline" className="gap-1" onClick={pollNow} disabled={!canEdit || poll.isPending} data-testid="watch-poll-now">
          <RefreshCw className="h-3.5 w-3.5" aria-hidden="true" />
          {t("sourceWatch.pollNow", "Poll now")}
        </Button>
      </div>
      {isAdmin && (
        <p className="flex flex-wrap gap-x-4 gap-y-1 text-xs" data-testid="watch-alert-links">
          <Link className="text-primary hover:underline" to="/manage/alerts?source=WATCH">{t("sourceWatch.seeAlerts", "See source watch alerts")}</Link>
          <Link className="text-primary hover:underline" to={`/manage/alerts?tab=rules&newWatch=${encodeURIComponent(integrationId)}`}>{t("sourceWatch.newAlert", "Alert me about this watch")}</Link>
        </p>
      )}
      {dirty && <p className="text-xs text-muted-foreground">{t("sourceWatch.savedOnly", "Polling and the status use the saved settings, not your unsaved changes.")}</p>}
      <ul className="space-y-2">
        {data.sources.map((source) => (
          <li key={source.id} className="rounded-lg border border-border p-3 text-xs space-y-1" data-testid={`watch-status-source-${source.id}`}>
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-medium break-words">{source.label}</span>
              {source.stopped && <Badge className="text-[10px] bg-destructive/10 text-destructive">{t("sourceWatch.stopped", "Stopped: the server says the feed is gone (410)")}</Badge>}
              {source.backoffUntil && !source.stopped && <Badge variant="secondary" className="text-[10px]">{t("sourceWatch.backoff", "Backing off until {{time}}", { time: time(source.backoffUntil) })}</Badge>}
              {source.possibleGapAt && <Badge variant="secondary" className="text-[10px]">{t("sourceWatch.possibleGap", "Possible gap {{time}}", { time: time(source.possibleGapAt) })}</Badge>}
            </div>
            <p className="break-words"><FeedLink url={source.url}>{source.url}</FeedLink></p>
            <p className="text-muted-foreground">{t("sourceWatch.lastRead", "Last read {{time}}", { time: time(source.lastPolledAt) })}</p>
            {source.failures > 0 && <p className="text-warn-700 dark:text-warn-300">{t("sourceWatch.failures", "Failures in a row: {{failures}}", { failures: source.failures })}</p>}
            {source.lastError && <p className="text-destructive break-words">{source.lastError}</p>}
            {source.tdmReservation && source.tdmReservation !== "UNKNOWN" && (
              <p className="text-warn-700 dark:text-warn-300">{t("sourceWatch.tdm", "TDM reservation: {{value}}", { value: source.tdmReservation })}</p>
            )}
          </li>
        ))}
      </ul>
    </div>
  );
}
