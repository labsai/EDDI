import { useCallback, useEffect, useState, type ReactNode } from "react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { AlertTriangle, CheckCircle2, Clock, Link2Off, Loader2 } from "lucide-react";
import { Button, cn } from "@eddi/ui";
import { BrandWordmark } from "@eddi/app-kit/components/layout/brand-logo";
import {
  OWNER_REPORT_SECTIONS,
  fetchOwnerReport,
  formatMeasureValue,
  tokenFromHash,
  type OwnerReport,
  type OwnerReportMeasure,
  type OwnerReportResult,
} from "@/lib/owner-report";

/**
 * The Agent Health owner report: a read-only page for a business owner who has
 * no account, opened from a link an editor created
 * (`<base>/manage/health-report#<token>`).
 *
 * Routed OUTSIDE the Manager's providers (`app-router.tsx`): the Manager's
 * `AuthProvider` starts a Keycloak login on every route it wraps, which would
 * send this reader to a sign-in page they cannot pass, with the page's URL as
 * the redirect. Nothing here may call an authenticated endpoint either: the
 * one read is `fetchOwnerReport`, without credentials.
 *
 * The report is read once per token. There is no polling and no refetch on
 * focus: a link is rate-limited (30 reads a minute), and its numbers move once a
 * rollup pass anyway. "Try again" is the reader's own decision.
 */
export function OwnerReportPage() {
  const { t, i18n } = useTranslation();
  const [token, setToken] = useState(() => tokenFromHash(window.location.hash));
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<OwnerReportResult | null>(null);

  useNoReferrer();

  // A link pasted into an open tab changes only the fragment: no navigation.
  useEffect(() => {
    const onHashChange = () => setToken(tokenFromHash(window.location.hash));
    window.addEventListener("hashchange", onHashChange);
    return () => window.removeEventListener("hashchange", onHashChange);
  }, []);

  useEffect(() => {
    if (!token) return;
    const controller = new AbortController();
    // A read that finishes after its effect was cleaned up (a newer token, a retry,
    // unmounting) must not overwrite the current state, aborted or not.
    let ignore = false;
    setResult(null);
    fetchOwnerReport(token, controller.signal)
      .then((r) => {
        if (!ignore) setResult(r);
      })
      .catch(() => {
        // Aborted by a newer token or by unmounting: nothing to show.
      });
    return () => {
      ignore = true;
      controller.abort();
    };
  }, [token, attempt]);

  const retry = useCallback(() => setAttempt((n) => n + 1), []);

  const brand = result?.kind === "ok" ? result.report.brand : null;
  useEffect(() => {
    document.title = brand?.productName
      ? `${t("ownerReport.title", "Agent health report")} · ${brand.productName}`
      : t("ownerReport.title", "Agent health report");
  }, [brand?.productName, t]);

  return (
    <div className="min-h-screen bg-background text-foreground" data-testid="owner-report-page">
      <main className="mx-auto flex max-w-4xl flex-col gap-6 px-4 py-8 sm:px-6">
        {!token ? (
          <Notice
            testId="owner-report-no-token"
            icon={<Link2Off className="h-6 w-6" aria-hidden />}
            title={t("ownerReport.noToken.title", "This link is incomplete")}
            text={t(
              "ownerReport.noToken.text",
              "Open the whole link you were sent: it ends in a long code after a # sign.",
            )}
          />
        ) : result === null ? (
          <div className="flex items-center gap-2 text-muted-foreground" role="status" data-testid="owner-report-loading">
            <Loader2 className="h-4 w-4 animate-spin" aria-hidden />
            {t("ownerReport.loading", "Loading the report…")}
          </div>
        ) : result.kind === "not-found" ? (
          <Notice
            testId="owner-report-not-found"
            icon={<Link2Off className="h-6 w-6" aria-hidden />}
            title={t("ownerReport.notFound.title", "This report is not available")}
            text={t(
              "ownerReport.notFound.text",
              "The link has expired or was revoked. Ask the person who sent it for a new one.",
            )}
          />
        ) : result.kind === "busy" ? (
          <Notice
            testId="owner-report-busy"
            icon={<Clock className="h-6 w-6" aria-hidden />}
            title={t("ownerReport.busy.title", "The report is busy")}
            text={t("ownerReport.busy.text", "Too many requests right now. Try again in a minute.")}
            action={<Button variant="outline" onClick={retry} data-testid="owner-report-retry">{t("ownerReport.retry", "Try again")}</Button>}
          />
        ) : result.kind === "error" ? (
          <Notice
            testId="owner-report-error"
            icon={<AlertTriangle className="h-6 w-6" aria-hidden />}
            title={t("ownerReport.error.title", "The report could not be loaded")}
            text={t("ownerReport.error.text", "Something went wrong on the server. Try again later.")}
            action={<Button variant="outline" onClick={retry} data-testid="owner-report-retry">{t("ownerReport.retry", "Try again")}</Button>}
          />
        ) : (
          <Report report={result.report} t={t} locale={i18n.language} />
        )}
      </main>
    </div>
  );
}

/**
 * `<meta name="referrer" content="no-referrer">` while the page is mounted. The
 * server sends `Referrer-Policy: no-referrer` with this page already
 * (`RestManagerResource`); the meta tag keeps it when the page is served some
 * other way (the Vite dev server, a proxy that rewrites headers). A referrer
 * never carries a fragment in any case; this keeps even the page's path to itself.
 */
function useNoReferrer() {
  useEffect(() => {
    const meta = document.createElement("meta");
    meta.name = "referrer";
    meta.content = "no-referrer";
    meta.setAttribute("data-owner-report", "");
    document.head.appendChild(meta);
    return () => meta.remove();
  }, []);
}

function Notice({
  testId,
  icon,
  title,
  text,
  action,
}: {
  testId: string;
  icon: ReactNode;
  title: string;
  text: string;
  action?: ReactNode;
}) {
  return (
    <section className="flex flex-col items-start gap-3 rounded-lg border border-border bg-card p-6" data-testid={testId} role="alert">
      <div className="text-muted-foreground">{icon}</div>
      <h1 className="text-lg font-semibold">{title}</h1>
      <p className="text-sm text-muted-foreground">{text}</p>
      {action}
    </section>
  );
}

function Report({ report, t, locale }: { report: OwnerReport; t: TFunction; locale: string }) {
  const brand = report.brand;
  // Display order, whatever the JSON's: a link's sections only (the rest are absent).
  const sections = OWNER_REPORT_SECTIONS.flatMap((id) => {
    const section = report.sections?.[id];
    return section ? [[id, section] as const] : [];
  });
  return (
    <>
      <header className="flex flex-col gap-3 border-b border-border pb-4" data-testid="owner-report">
        {/* The sidebar's wordmark: the unbranded EDDI logo is a white glyph, so a plain <img> of
            /branding/logo vanished on the light page; it is inverted in light mode there, and a brand
            gets its own light and dark logo (or its name as text). Same origin, so no referrer goes anywhere else. */}
        {brand?.logoUrl ? (
          <div className="self-start">
            <BrandWordmark className="h-8 w-auto" invertInLight testId="owner-report-logo" />
          </div>
        ) : null}
        <p className="text-sm text-muted-foreground">{t("ownerReport.title", "Agent health report")}</p>
        <div className="flex flex-wrap items-center gap-3">
          <h1 className="text-2xl font-semibold" data-testid="owner-report-agent">
            {/* An agent saved without a name has the name "" (never null), which would
                leave an empty heading: blank counts as no name. */}
            {report.agentName?.trim() || "—"}
          </h1>
          <StatusBadge status={report.status} t={t} />
        </div>
        <p className="text-sm text-muted-foreground" data-testid="owner-report-period">
          {report.period
            ? t("ownerReport.period", "{{from}} – {{to}}", {
                from: formatDay(report.period.from, locale),
                to: formatDay(report.period.to, locale),
              })
            : null}
          {report.dataThrough
            ? ` · ${t("ownerReport.dataThrough", "Data through {{date}}", { date: formatDay(report.dataThrough, locale) })}`
            : null}
        </p>
      </header>

      {report.reasons?.length ? (
        <section className="flex flex-col gap-2" data-testid="owner-report-reasons">
          <h2 className="text-base font-semibold">{t("ownerReport.reasons", "Why this status")}</h2>
          <ul className="flex flex-col gap-1 text-sm">
            {report.reasons.map((reason, i) => (
              <li key={`${reason.measureId ?? "r"}-${i}`} className="flex items-start gap-2">
                <span className={cn("mt-1.5 h-2 w-2 shrink-0 rounded-full", severityDot(reason.severity))} aria-hidden />
                {/* Server text, shown as is (English, no markup): HealthReports.Reason. */}
                <span>{reason.text}</span>
              </li>
            ))}
          </ul>
        </section>
      ) : null}

      {sections.map(([id, section]) => (
        <section key={id} className="flex flex-col gap-2" data-testid={`owner-report-section-${id}`}>
          <h2 className="text-base font-semibold">{sectionLabel(id, t)}</h2>
          <div className="overflow-x-auto rounded-lg border border-border">
            <table className="w-full text-sm">
              <thead className="bg-muted/50 text-muted-foreground">
                <tr>
                  <th scope="col" className="px-3 py-2 text-start font-medium">{t("ownerReport.column.measure", "Measure")}</th>
                  <th scope="col" className="px-3 py-2 text-end font-medium">{t("ownerReport.column.value", "Value")}</th>
                  <th scope="col" className="px-3 py-2 text-start font-medium">{t("ownerReport.column.band", "Rating")}</th>
                </tr>
              </thead>
              <tbody>
                {(section.measures ?? []).map((m) => (
                  <MeasureRow key={m.id} measure={m} t={t} locale={locale} />
                ))}
              </tbody>
            </table>
          </div>
        </section>
      ))}

      {report.checks?.length ? (
        <section className="flex flex-col gap-2" data-testid="owner-report-checks">
          <h2 className="text-base font-semibold">{t("ownerReport.checks", "Checks")}</h2>
          <ul className="flex flex-col gap-1 text-sm">
            {report.checks.map((check) => (
              <li key={check.id} className="flex items-center gap-2" data-testid={`owner-report-check-${check.id}`}>
                {check.state === "PASS" ? (
                  <CheckCircle2 className="h-4 w-4 text-emerald-600 dark:text-emerald-400" aria-hidden />
                ) : (
                  <AlertTriangle className="h-4 w-4 text-warn-600 dark:text-warn-400" aria-hidden />
                )}
                <span>{check.label}</span>
                <span className="text-muted-foreground">· {checkState(check.state, t)}</span>
                {check.stale ? (
                  <span className="text-warn-600 dark:text-warn-400" data-testid={`owner-report-check-stale-${check.id}`}>
                    · {t("health.check.stale", "stale")}
                  </span>
                ) : null}
              </li>
            ))}
          </ul>
        </section>
      ) : null}

      <footer className="flex flex-col gap-1 border-t border-border pt-4 text-xs text-muted-foreground">
        {report.expiresAt ? (
          <p data-testid="owner-report-expires">
            {t("ownerReport.expires", "This link works until {{date}}.", { date: formatInstant(report.expiresAt, locale) })}
          </p>
        ) : null}
        {brand?.poweredBy ? <p>{t("about.poweredBy", "Powered by EDDI")}</p> : null}
      </footer>
    </>
  );
}

function MeasureRow({ measure, t, locale }: { measure: OwnerReportMeasure; t: TFunction; locale: string }) {
  return (
    <tr className="border-t border-border" data-testid={`owner-report-measure-${measure.id}`}>
      {/* Server label, shown as is (HealthDefaults' English labels). */}
      <td className="px-3 py-2">{measure.label}</td>
      <td className="px-3 py-2 text-end tabular-nums">{formatMeasureValue(measure.value, measure.unit, locale)}</td>
      <td className="px-3 py-2">
        {measure.band ? (
          <span className={cn("inline-flex items-center rounded-full px-2 py-0.5 text-xs font-medium", bandClass(measure.band))}>
            {bandLabel(measure.band, t)}
          </span>
        ) : null}
      </td>
    </tr>
  );
}

function StatusBadge({ status, t }: { status: string | null; t: TFunction }) {
  return (
    <span
      className={cn("inline-flex items-center rounded-full px-2.5 py-0.5 text-xs font-medium", statusClass(status))}
      data-testid="owner-report-status"
      data-status={status ?? ""}
    >
      {statusLabel(status, t)}
    </span>
  );
}

function statusLabel(status: string | null, t: TFunction): string {
  switch (status) {
    case "HEALTHY":
      return t("ownerReport.status.healthy", "Healthy");
    case "WATCH":
      return t("ownerReport.status.watch", "Watch");
    case "NEEDS_ATTENTION":
      return t("ownerReport.status.needsAttention", "Needs attention");
    default:
      return t("ownerReport.status.notEnoughData", "Not enough data");
  }
}

function statusClass(status: string | null): string {
  switch (status) {
    case "HEALTHY":
      return "bg-emerald-500/10 text-emerald-700 dark:text-emerald-400";
    case "WATCH":
      return "bg-warn-500/10 text-warn-700 dark:text-warn-400";
    case "NEEDS_ATTENTION":
      return "bg-red-500/10 text-red-700 dark:text-red-400";
    default:
      return "bg-muted text-muted-foreground";
  }
}

function bandLabel(band: string, t: TFunction): string {
  switch (band) {
    case "GREEN":
      return t("ownerReport.band.green", "Good");
    case "AMBER":
      return t("ownerReport.band.amber", "Watch");
    case "RED":
      return t("ownerReport.band.red", "Poor");
    default:
      return t("ownerReport.band.grey", "Not enough data");
  }
}

function bandClass(band: string): string {
  switch (band) {
    case "GREEN":
      return "bg-emerald-500/10 text-emerald-700 dark:text-emerald-400";
    case "AMBER":
      return "bg-warn-500/10 text-warn-700 dark:text-warn-400";
    case "RED":
      return "bg-red-500/10 text-red-700 dark:text-red-400";
    default:
      return "bg-muted text-muted-foreground";
  }
}

function severityDot(severity: string): string {
  switch (severity) {
    case "RED":
      return "bg-red-500";
    case "AMBER":
      return "bg-warn-500";
    default:
      return "bg-muted-foreground";
  }
}

function sectionLabel(id: string, t: TFunction): string {
  switch (id) {
    case "reliability":
      return t("ownerReport.section.reliability", "Reliability");
    case "effectiveness":
      return t("ownerReport.section.effectiveness", "Effectiveness");
    case "quality":
      return t("ownerReport.section.quality", "Quality");
    case "efficiency":
      return t("ownerReport.section.efficiency", "Efficiency");
    case "adoption":
      return t("ownerReport.section.adoption", "Adoption");
    default:
      return t("ownerReport.section.business", "Business");
  }
}

function checkState(state: string, t: TFunction): string {
  switch (state) {
    case "PASS":
      return t("ownerReport.check.pass", "Passed");
    case "FAIL":
      return t("ownerReport.check.fail", "Failed");
    default:
      return t("ownerReport.check.unknown", "Not run yet");
  }
}

/** A `YYYY-MM-DD` day (UTC) in the reader's locale. */
function formatDay(day: string, locale: string): string {
  const date = new Date(`${day}T00:00:00Z`);
  if (Number.isNaN(date.getTime())) return day;
  return new Intl.DateTimeFormat(locale, { dateStyle: "medium", timeZone: "UTC" }).format(date);
}

function formatInstant(instant: string, locale: string): string {
  const date = new Date(instant);
  if (Number.isNaN(date.getTime())) return instant;
  return new Intl.DateTimeFormat(locale, { dateStyle: "medium", timeStyle: "short" }).format(date);
}
