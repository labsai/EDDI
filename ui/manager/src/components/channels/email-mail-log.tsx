import { useEffect, useId, useState, type FormEvent } from "react";
import { useTranslation } from "react-i18next";
import { useLocation } from "react-router-dom";
import type { TFunction } from "i18next";
import { toast } from "sonner";
import { Inbox, Search } from "lucide-react";
import { Badge, Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Skeleton } from "@eddi/app-kit/components/ui/skeleton";
import { isApiError } from "@eddi/app-kit/lib/api-client";
import { EmptyState } from "@/components/shared/empty-state";
import { ErrorState } from "@/components/shared/error-state";
import { useEmailLog, useEmailLogDenial, useEmailLogLookup, useStopEmailToReportedAddress } from "@/hooks/use-email-log";
import {
  EMAIL_LOG_REASON_CATEGORIES,
  EMAIL_LOG_STATES,
  type EmailLogFilters,
  type EmailLogRow,
} from "@/lib/api/email-log";

const selectClass =
  "flex h-9 rounded-lg border border-border bg-background px-3 text-sm text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary";

function stateVariant(state: string): "success" | "destructive" | "warning" | "secondary" {
  if (state === "DONE" || state === "SENT") return "success";
  if (state === "REFUSED" || state === "FAILED" || state === "SUPPRESSED") return "destructive";
  if (state === "RECEIVED" || state === "PENDING") return "warning";
  return "secondary";
}

function formatTime(iso: string, locale: string): string {
  const at = new Date(iso);
  return Number.isNaN(at.getTime()) ? iso : at.toLocaleString(locale);
}

/**
 * What a row's reason means and what to do about it, for the reasons an
 * administrator can act on; null for the others, whose code stands alone.
 */
function explain(row: EmailLogRow, t: TFunction): string | null {
  // Whatever the row's own reason: a reply that failed for one recipient can still wait for a decision about another.
  if (row.undelivered?.length) return t("emailLog.why.bounceUnverifiedReply", "A delivery report says this mail could not be delivered, but nothing proves who wrote the report. Mail to that address goes on until you stop it.");
  if (row.reason === "parse_error:TOO_COMPLEX") return t("emailLog.why.tooComplex", "The mail's formatting is too complex to tell hidden text from visible text, so it was not read. Ask the sender to send it again as plain text.");
  switch (row.reasonCategory) {
    case "bounce_unverified":
      return t("emailLog.why.bounceUnverifiedReport", "A delivery report says a reply could not be delivered, but nothing proves who wrote the report. Mail to that address goes on. To stop it, find the reply in this log and choose \"Stop mail to this address\".");
    case "not_a_recipient":
      return t("emailLog.why.notARecipient", "The To and Cc its sender signed do not name this mailbox. If it reached you through a list or a forwarding address, add that address under \"Other addresses that deliver here\".");
    case "daily_limit":
      return t("emailLog.why.dailyLimit", "The daily limit for all senders together is reached. The mail waits and runs on the next UTC day, or sooner if you raise the limit.");
    case "throttled":
      return t("emailLog.why.throttled", "This sender reached their daily limit. The mail waits and runs on the next UTC day.");
    default:
      return null;
  }
}

/** What an administrator should know about a mail that ran. */
function noticeText(row: EmailLogRow, t: TFunction): string | null {
  const [code, role] = (row.notice ?? "").split(":", 2);
  if (code !== "role_withheld" || !role) return null;
  return t("emailLog.why.roleWithheld", {
    role,
    defaultValue: "Ran without the extra rights of the role {{role}}: the To and Cc its sender signed do not name this mailbox. If it came through a list or a forwarding address, add that address under \"Other addresses that deliver here\".",
  });
}

/** One recipient a report nobody can vouch for calls undeliverable, and the button that stops mail to it. */
function StopMail({ channelId, rowId, address, status }: { channelId: string; rowId: string; address: string; status: string }) {
  const { t } = useTranslation();
  const addressId = useId();
  const stop = useStopEmailToReportedAddress(channelId);
  return (
    <li className="mt-1 flex flex-wrap items-center gap-2">
      <span id={addressId}>{address} ({status})</span>
      <Button
        variant="outline"
        size="sm"
        className="font-sans"
        disabled={stop.isPending}
        aria-describedby={addressId}
        data-testid={`email-log-stop-${rowId}-${address}`}
        onClick={() =>
          stop.mutate({ logRowId: rowId, address }, {
            onSuccess: () => toast.success(t("emailLog.stopMailDone", "Mail to this address is stopped. An administrator can allow it again by clearing the suppression.")),
            onError: (error) =>
              isApiError(error) && error.status === 404
                ? toast.info(t("emailLog.stopMailDecided", "Nothing was stopped: this was already decided. The log has been refreshed."))
                : toast.error(t("emailLog.stopMailFailed", "Mail to this address could not be stopped.")),
          })
        }
      >
        {t("emailLog.stopMail", "Stop mail to this address")}
      </Button>
    </li>
  );
}

function LogRow({ row, channelId }: { row: EmailLogRow; channelId: string }) {
  const { t, i18n } = useTranslation();
  const why = explain(row, t);
  const notice = noticeText(row, t);
  return (
    <tr className="border-t border-border align-top" data-testid={`email-log-row-${row.id}`}>
      <td className="py-2 pe-3 whitespace-nowrap text-muted-foreground">{formatTime(row.createdAt, i18n.language)}</td>
      <td className="py-2 pe-3 whitespace-nowrap">
        {row.direction === "IN" ? t("emailLog.directionIn", "In") : t("emailLog.directionOut", "Out")}
        <span className="ms-1 text-[10px] text-muted-foreground">{row.kind}</span>
      </td>
      <td className="py-2 pe-3 break-all">{row.counterpart ?? "—"}</td>
      <td className="py-2 pe-3">
        <Badge variant={stateVariant(row.state)} data-testid={`email-log-state-${row.id}`}>{row.state}</Badge>
      </td>
      <td className="py-2 pe-3 font-mono text-[11px] break-all" data-testid={`email-log-reason-${row.id}`}>
        {row.reason ?? "—"}
        {why && <p className="mt-1 max-w-md font-sans text-xs break-words text-foreground" data-testid={`email-log-why-${row.id}`}>{why}</p>}
        {notice && <p className="mt-1 max-w-md font-sans text-xs break-words text-foreground" data-testid={`email-log-notice-${row.id}`}>{notice}</p>}
        {!!row.undelivered?.length && (
          <ul>
            {row.undelivered.map(({ address, status }) => (
              <StopMail key={address} channelId={channelId} rowId={row.id} address={address} status={status} />
            ))}
          </ul>
        )}
      </td>
      <td className="py-2 font-mono text-[11px] break-all text-muted-foreground">{row.conversationId ?? "—"}</td>
    </tr>
  );
}

function LogTable({ rows, testId, channelId }: { rows: EmailLogRow[]; testId: string; channelId: string }) {
  const { t } = useTranslation();
  return (
    <div className="overflow-x-auto">
      <table className="w-full text-xs" data-testid={testId}>
        <thead className="text-start text-muted-foreground">
          <tr>
            <th className="py-1 pe-3 text-start font-medium">{t("emailLog.colTime", "Time")}</th>
            <th className="py-1 pe-3 text-start font-medium">{t("emailLog.colDirection", "Direction")}</th>
            <th className="py-1 pe-3 text-start font-medium">{t("emailLog.colCounterpart", "Sender / recipient")}</th>
            <th className="py-1 pe-3 text-start font-medium">{t("emailLog.colState", "State")}</th>
            <th className="py-1 pe-3 text-start font-medium">{t("emailLog.colReason", "Reason")}</th>
            <th className="py-1 text-start font-medium">{t("emailLog.colConversation", "Conversation")}</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => (
            <LogRow key={row.id} row={row} channelId={channelId} />
          ))}
        </tbody>
      </table>
    </div>
  );
}

/** "Look up Message-ID": why EDDI did or did not answer one mail. */
function MessageIdLookup({ channelId }: { channelId: string }) {
  const { t } = useTranslation();
  const uid = useId();
  const [messageId, setMessageId] = useState("");
  const [submitted, setSubmitted] = useState<string | null>(null);
  const lookup = useEmailLogLookup(channelId, submitted);
  // The outcome belongs to the Message-ID that was submitted: once the field no
  // longer holds it, the outcome is hidden rather than read as the new id's.
  const current = submitted !== null && messageId.trim() === submitted;
  const notFound = current && lookup.isError && isApiError(lookup.error) && lookup.error.status === 404;

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const value = messageId.trim();
    // A 403 denies the whole log; the hook handles it (even after an unmount).
    if (value && value === submitted) void lookup.refetch();
    else if (value) setSubmitted(value);
  };

  return (
    <div className="space-y-2">
      <form className="flex flex-wrap items-end gap-2" onSubmit={submit}>
        <div className="min-w-64 flex-1 space-y-1">
          <label htmlFor={`${uid}-message-id`} className="text-xs font-medium">{t("emailLog.lookupLabel", "Look up Message-ID")}</label>
          <Input
            id={`${uid}-message-id`}
            data-testid="email-log-lookup-input"
            value={messageId}
            onChange={(e) => setMessageId(e.target.value)}
            placeholder="<CAF1234@mail.example.com>"
          />
        </div>
        <Button type="submit" variant="outline" size="sm" disabled={!messageId.trim() || lookup.isFetching} data-testid="email-log-lookup-btn">
          <Search />
          {t("emailLog.lookupAction", "Look up")}
        </Button>
      </form>
      <p className="text-[10px] text-muted-foreground">
        {t("emailLog.lookupHint", "The Message-ID header of the mail, from the mail client's \"show original\" or \"view source\".")}
      </p>
      {notFound && (
        <p className="text-xs text-muted-foreground" data-testid="email-log-lookup-not-found">
          {t("emailLog.lookupNotFound", "No mail with this Message-ID in the log. It was never fetched (another folder, spam), or it is older than the log's retention.")}
        </p>
      )}
      {current && lookup.isError && !notFound && <ErrorState error={lookup.error} />}
      {current && !lookup.isError && lookup.data && <LogTable rows={lookup.data} testId="email-log-lookup-result" channelId={channelId} />}
    </div>
  );
}

/**
 * The mail log of an email integration: every mail it received or sent during
 * the ledger's retention, and for each one it did not act on, why. No subjects
 * or bodies — the backend has none to give.
 */
export function EmailMailLog({ channelId }: { channelId: string }) {
  const { t } = useTranslation();
  const uid = useId();
  const [filters, setFilters] = useState<EmailLogFilters>({});
  // Edit access withdrawn: a 403 from any of this integration's mail-log
  // requests or the lookup (handled in the hooks, so also while unmounted) drops
  // every cached page and records a denial. While denied, rows and the lookup are
  // hidden and nothing is fetched until Retry; only a successful read sent after
  // the denial lifts it. A Retry that fails keeps everything hidden.
  const denial = useEmailLogDenial(channelId);
  const forbidden = denial !== null;
  const [retrying, setRetrying] = useState(false);
  const log = useEmailLog(channelId, filters, !forbidden || retrying);
  useEffect(() => {
    if (!forbidden) setRetrying(false);
  }, [forbidden]);
  const rows = log.data?.pages.flatMap((page) => page.rows) ?? [];
  // "All" removes the key, so the query key matches the unfiltered list again.
  const setFilter = (key: keyof EmailLogFilters, value: string) =>
    setFilters((prev) => {
      const next = { ...prev };
      if (value) next[key] = value as never;
      else delete next[key];
      return next;
    });
  const { hash, key: locationKey } = useLocation();
  // The owner digest links to `…#mail-log`; the section only exists once the
  // channel has loaded, after the router's own (hash-less) scroll handling.
  // Keyed on the navigation too, so following the same anchor again scrolls again.
  useEffect(() => {
    if (hash === "#mail-log") document.getElementById("mail-log")?.scrollIntoView?.({ block: "start" });
  }, [hash, locationKey]);

  return (
    <div className="space-y-4" data-testid="email-mail-log">
      <p className="text-xs text-muted-foreground">
        {t(
          "emailLog.description",
          "Every mail this integration received or sent within the log's retention (30 days unless the deployment changed it), and why a mail was not acted on. The mail log does not store subjects or bodies.",
        )}
      </p>
      {!forbidden && <MessageIdLookup key={channelId} channelId={channelId} />}
      <div className="flex flex-wrap gap-2">
        <label className="sr-only" htmlFor={`${uid}-direction`}>{t("emailLog.colDirection", "Direction")}</label>
        <select id={`${uid}-direction`} className={selectClass} data-testid="email-log-filter-direction" value={filters.direction ?? ""} onChange={(e) => setFilter("direction", e.target.value)}>
          <option value="">{t("emailLog.allDirections", "All directions")}</option>
          <option value="IN">{t("emailLog.directionIn", "In")}</option>
          <option value="OUT">{t("emailLog.directionOut", "Out")}</option>
        </select>
        <label className="sr-only" htmlFor={`${uid}-state`}>{t("emailLog.colState", "State")}</label>
        <select id={`${uid}-state`} className={selectClass} data-testid="email-log-filter-state" value={filters.state ?? ""} onChange={(e) => setFilter("state", e.target.value)}>
          <option value="">{t("emailLog.allStates", "All states")}</option>
          {EMAIL_LOG_STATES.map((state) => (
            <option key={state} value={state}>{state}</option>
          ))}
        </select>
        <label className="sr-only" htmlFor={`${uid}-reason`}>{t("emailLog.colReason", "Reason")}</label>
        <select id={`${uid}-reason`} className={selectClass} data-testid="email-log-filter-reason" value={filters.reason ?? ""} onChange={(e) => setFilter("reason", e.target.value)}>
          <option value="">{t("emailLog.allReasons", "All reasons")}</option>
          {EMAIL_LOG_REASON_CATEGORIES.map((reason) => (
            <option key={reason} value={reason}>{reason}</option>
          ))}
        </select>
      </div>
      {forbidden && (
        <ErrorState error={denial.error} onRetry={() => (retrying ? void log.refetch() : setRetrying(true))} />
      )}
      {!forbidden && log.isLoading && <Skeleton className="h-24 w-full" />}
      {!forbidden && log.isError && <ErrorState error={log.error} onRetry={() => void log.refetch()} />}
      {!forbidden && log.isSuccess && rows.length === 0 && (
        <EmptyState icon={Inbox} title={t("emailLog.empty", "No mail in the log")} description={t("emailLog.emptyHint", "Nothing matches these filters, or the integration has not fetched any mail yet.")} />
      )}
      {rows.length > 0 && !forbidden && <LogTable rows={rows} testId="email-log-table" channelId={channelId} />}
      {log.hasNextPage && !forbidden && (
        <Button variant="outline" size="sm" onClick={() => void log.fetchNextPage()} disabled={log.isFetching} data-testid="email-log-load-more">
          {t("emailLog.loadMore", "Load more")}
        </Button>
      )}
    </div>
  );
}
