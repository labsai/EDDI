import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Badge } from "@eddi/ui";
import { getErrorMessage, isApiError } from "../../lib/api-client";
import type { EvidenceSheet, EvidenceSource } from "../../lib/api/evidence";
import { safeHttpUrl } from "../../lib/safe-url";
import { useEvidenceSheets } from "../../hooks/use-evidence";
import { useEvidenceStrings } from "../../hooks/use-evidence-strings";

/** Claim texts, titles and excerpts were written by agents or outside sources: text only. */
function Source({ source }: { source: EvidenceSource }) {
  const { t } = useTranslation();
  const href = safeHttpUrl(source.url);
  const label = source.publisher || source.url || source.reference || t("evidence.unnamedSource", "(unnamed source)");
  return (
    <li className="break-words">
      {href ? (
        <a href={href} target="_blank" rel="noopener noreferrer" className="text-primary hover:underline" data-testid="evidence-source-link">{label}</a>
      ) : (
        <span>{label}</span>
      )}
      {source.kind && <span className="text-muted-foreground"> · {source.kind}</span>}
      {source.publishedAt && <span className="text-muted-foreground"> · {source.publishedAt}</span>}
      {source.excerpt && <p className="text-muted-foreground">{source.excerpt}</p>}
    </li>
  );
}

/** One sheet. Its claims are mounted only while it is open: a team may hold thousands. */
function Sheet({ sheet }: { sheet: EvidenceSheet }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const statusLabel = (status: string) => {
    switch (status) {
      case "UNVERIFIED": return t("evidence.unverified", "Unverified");
      case "CONFIRMED": return t("evidence.confirmed", "Confirmed");
      case "DISPUTED": return t("evidence.disputed", "Disputed");
      case "RETRACTED": return t("evidence.retracted", "Retracted");
      default: return status;
    }
  };

  return (
    <details onToggle={(e) => setOpen(e.currentTarget.open)} className="rounded-lg border border-border p-2.5 text-xs" data-testid={`evidence-sheet-${sheet.id}`}>
      <summary className="cursor-pointer font-medium break-words">
        {sheet.title}{" "}
        <span className="font-normal text-muted-foreground" data-testid="evidence-claim-count" data-count={sheet.claims?.length ?? 0}>
          {t("evidence.claimCount", "Claims: {{claims}}", { claims: sheet.claims?.length ?? 0 })}
          {sheet.status === "CLOSED" && ` · ${t("evidence.closed", "Closed")}`}
        </span>
      </summary>
      {open && <ul className="mt-2 space-y-2">
        {(sheet.claims ?? []).map((claim) => (
          <li key={claim.id} className="border-t border-border/50 pt-2" data-testid={`evidence-claim-${claim.id}`}>
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-mono text-muted-foreground">{claim.id}</span>
              <Badge variant="secondary" className="text-[10px]" data-testid="evidence-claim-status" data-status={claim.status}>{statusLabel(claim.status)}</Badge>
            </div>
            <p className="mt-1 break-words">{claim.text}</p>
            {claim.note && <p className="mt-1 break-words text-muted-foreground">{t("evidence.claimNote", "Note: {{note}}", { note: claim.note })}</p>}
            {(claim.sources?.length ?? 0) > 0 && (
              <ul className="mt-1 list-disc ps-5">
                {claim.sources!.map((source, i) => <Source key={i} source={source} />)}
              </ul>
            )}
          </li>
        ))}
      </ul>}
      {(sheet.usages?.length ?? 0) > 0 && (
        <p className="mt-2 text-muted-foreground">{t("evidence.usedBy", "Recorded uses: {{uses}}", { uses: sheet.usages!.length })}</p>
      )}
    </details>
  );
}

/**
 * The evidence sheets a team owns, read only. Hidden while there are none, and
 * when the caller may not read them.
 */
export function EvidenceSheetsCard({ groupId }: { groupId: string }) {
  const { t } = useTranslation();
  const sheets = useEvidenceSheets(groupId);
  const stringsReady = useEvidenceStrings();
  if (!stringsReady) return null;
  if (sheets.isError) {
    const status = isApiError(sheets.error) ? sheets.error.status : 0;
    if (status === 403 || status === 404) return null;
    return (
      <p className="text-xs text-destructive" role="alert" data-testid="evidence-error">
        {t("evidence.loadFailed", "The evidence sheets could not be loaded.")} {getErrorMessage(sheets.error)}{" "}
        <button type="button" className="underline" onClick={() => void sheets.refetch()} data-testid="evidence-retry">
          {t("evidence.retry", "Retry")}
        </button>
      </p>
    );
  }
  if (!sheets.data || sheets.data.length === 0) return null;

  return (
    <section className="rounded-xl border border-border bg-card p-4 space-y-2" data-testid="evidence-sheets">
      <h3 className="text-sm font-semibold text-foreground">{t("evidence.title", "Evidence sheets")}</h3>
      <p className="text-xs text-muted-foreground">{t("evidence.note", "A named source is not a checked one: the engine does not verify what a source says.")}</p>
      {sheets.data.map((sheet) => (
        <Sheet key={sheet.id} sheet={sheet} />
      ))}
    </section>
  );
}
