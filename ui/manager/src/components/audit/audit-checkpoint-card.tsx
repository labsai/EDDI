import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { AlertTriangle, CheckCircle2, CircleDashed, Stamp } from "lucide-react";
import { Badge } from "@eddi/ui";
import { isApiError } from "@eddi/app-kit/lib/api-client";
import { ErrorState } from "@/components/shared/error-state";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";
import { getAuditCheckpointStatus, type CheckpointSinkStatus } from "@/lib/api/audit-checkpoints";
import { formatDateTimeWithZone } from "@/lib/date-format";

/** 401/403: not an administrator after all. 404: an EDDI without checkpoints. */
const NOT_OFFERED = [401, 403, 404];

/**
 * Whether the audit ledger is sealed with signed checkpoints, the newest one,
 * and whether publishing them outside the deployment works. For administrators;
 * the endpoint refuses anyone else, and then nothing is shown.
 */
export function AuditCheckpointCard() {
  const { t, i18n } = useTranslation();
  const query = useQuery({
    queryKey: ["audit", "checkpoints", "status"],
    queryFn: getAuditCheckpointStatus,
    retry: (count, error) => !(isApiError(error) && NOT_OFFERED.includes(error.status)) && count < 2,
  });

  if (isApiError(query.error) && NOT_OFFERED.includes(query.error.status)) return null;
  const status = query.data;

  return (
    <section className="rounded-xl border bg-card p-4 shadow-sm" aria-labelledby="audit-checkpoints-title" data-testid="audit-checkpoints">
      <div className="flex flex-wrap items-center gap-2">
        <Stamp className="h-5 w-5 shrink-0 text-muted-foreground" aria-hidden="true" />
        <h2 id="audit-checkpoints-title" className="text-base font-semibold text-foreground">
          {t("audit.checkpoints.title", "Signed checkpoints")}
        </h2>
        {status && (
          <Badge variant={status.enabled ? "default" : "secondary"} data-testid="audit-checkpoints-state">
            {status.enabled ? t("audit.checkpoints.on", "On") : t("audit.checkpoints.off", "Off")}
          </Badge>
        )}
      </div>
      {query.isPending ? (
        <p className="mt-2 text-sm text-muted-foreground" role="status">
          {t("common.loading", "Loading…")}
        </p>
      ) : !status ? (
        <ErrorState
          error={query.error}
          message={t("audit.checkpoints.loadError", "The checkpoint status could not be loaded.")}
          onRetry={() => void query.refetch()}
          retryLabel={t("common.retry", "Retry")}
        />
      ) : (
        <div className="mt-2 space-y-2 text-sm">
          {query.isError && <RefetchErrorNotice onRetry={() => void query.refetch()} />}
          {!status.enabled && (
            <p className="text-muted-foreground" data-testid="audit-checkpoints-enable">
              {t(
                "audit.checkpoints.offHint",
                "No new checkpoints are written. With them, anyone holding the public key can check that the ledger entries a checkpoint covers were not removed or replaced. This does not prove what an entry says, and deleting the newest checkpoints is only noticed if you keep a copy of them outside this deployment. An operator switches them on with {{property}}.",
                { property: "eddi.audit.checkpoints.enabled=true" },
              )}
            </p>
          )}
          {status.latest ? (
            <p className="text-foreground" data-testid="audit-checkpoints-latest">
              {t("audit.checkpoints.latest", "Newest checkpoint: #{{number}}, {{time}}. Entries covered: {{entries}}.", {
                number: status.latest.number,
                time: formatDateTimeWithZone(status.latest.createdAt, false),
                entries: status.latest.leafCount.toLocaleString(i18n.language),
              })}
            </p>
          ) : (
            status.enabled && (
              <p className="text-foreground" data-testid="audit-checkpoints-none">
                {t("audit.checkpoints.none", "No checkpoint has been written yet.")}
              </p>
            )
          )}
          {status.enabled && (
            <p className="text-xs text-muted-foreground" data-testid="audit-checkpoints-interval">
              {t("audit.checkpoints.interval", "Interval: {{interval}}. A checkpoint is written when there are new entries.", {
                interval: formatInterval(status.intervalSeconds, i18n.language),
              })}
            </p>
          )}
          {status.enabled && <Publications sinks={status.publications} newest={status.latest?.number} />}
        </div>
      )}
    </section>
  );
}

function Publications({ sinks, newest }: { sinks: CheckpointSinkStatus[]; newest?: number }) {
  const { t } = useTranslation();
  const active = sinks.filter((sink) => sink.enabled);
  if (active.length === 0) {
    return (
      <p className="flex items-start gap-2 text-muted-foreground" data-testid="audit-checkpoints-unpublished">
        <CircleDashed className="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
        {t(
          "audit.checkpoints.notPublished",
          "Not published: the checkpoints exist only in this deployment's database, so deleting the newest ones would go unnoticed.",
        )}
      </p>
    );
  }
  return (
    <ul className="space-y-1">
      {active.map((sink) => {
        const { ok, text } = sinkState(t, sink, newest);
        const Icon = ok === null ? CircleDashed : ok ? CheckCircle2 : AlertTriangle;
        return (
          <li key={sink.sink} className="flex items-start gap-2" data-testid={`audit-checkpoints-sink-${sink.sink}`}>
            <Icon
              className={`mt-0.5 h-4 w-4 shrink-0 ${ok === null ? "text-muted-foreground" : ok ? "text-emerald-600 dark:text-emerald-400" : "text-destructive"}`}
              aria-hidden="true"
            />
            <span className="min-w-0 break-words">
              <span className="font-medium text-foreground">{sinkName(t, sink.sink)}</span>
              {": "}
              <span className={ok === false ? "text-destructive" : "text-muted-foreground"}>{text}</span>
            </span>
          </li>
        );
      })}
    </ul>
  );
}

/** `ok`: true delivered, false a problem, null nothing to judge yet. */
function sinkState(t: TFunction, sink: CheckpointSinkStatus, newest?: number): { ok: boolean | null; text: string } {
  if (sink.lastProblem) {
    return {
      ok: false,
      text: t("audit.checkpoints.sinkProblem", "Publishing failed on {{time}}: {{problem}}", {
        time: formatDateTimeWithZone(sink.lastProblemAt, false),
        problem: sink.lastProblem,
      }),
    };
  }
  if (sink.lastDeliveredNumber == null) {
    return { ok: null, text: t("audit.checkpoints.sinkNothing", "Nothing delivered yet") };
  }
  if (newest !== undefined && sink.lastDeliveredNumber < newest) {
    return {
      ok: null,
      text: t("audit.checkpoints.sinkBehind", "Delivered up to #{{number}}; the newest is #{{newest}}", {
        number: sink.lastDeliveredNumber,
        newest,
      }),
    };
  }
  return {
    ok: true,
    text: t("audit.checkpoints.sinkOk", "Working. #{{number}} delivered {{time}}", {
      number: sink.lastDeliveredNumber,
      time: formatDateTimeWithZone(sink.lastDeliveredAt, false),
    }),
  };
}

function sinkName(t: TFunction, sink: string): string {
  if (sink === "log") return t("audit.checkpoints.sinkLog", "Log");
  if (sink === "webhook") return t("audit.checkpoints.sinkWebhook", "Webhook");
  return sink;
}

/** `PT1H` arrives as seconds; the largest whole unit reads best. */
function formatInterval(seconds: number, language: string): string {
  const [value, unit] =
    seconds % 86400 === 0 ? [seconds / 86400, "day"] : seconds % 3600 === 0 ? [seconds / 3600, "hour"] : seconds % 60 === 0 ? [seconds / 60, "minute"] : [seconds, "second"];
  return new Intl.NumberFormat(language, { style: "unit", unit: unit as string, unitDisplay: "long" }).format(value as number);
}
