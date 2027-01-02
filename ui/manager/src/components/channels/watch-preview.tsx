import { useTranslation } from "react-i18next";
import { Badge } from "@eddi/ui";
import type { WatchPreview } from "@/lib/api/watch";
import { safeHttpUrl } from "@eddi/app-kit/lib/safe-url";
import { formatWatchTime } from "@/lib/watch-format";

/** A feed title or URL: text, linked only when it is an http(s) address. */
export function FeedLink({ url, testId, children }: { url: string | null | undefined; testId?: string; children: React.ReactNode }) {
  const href = safeHttpUrl(url);
  return href ? (
    <a data-testid={testId} href={href} target="_blank" rel="noopener noreferrer" className="text-primary hover:underline break-words">
      {children}
    </a>
  ) : (
    <span data-testid={testId} className="break-words">{children}</span>
  );
}

export function WatchPreviewResult({ preview }: { preview: WatchPreview }) {
  const { t, i18n } = useTranslation();
  const filteredBy = (reason: string | null | undefined) => {
    switch (reason) {
      case "age": return t("sourceWatch.filteredAge", "Too old");
      case "include": return t("sourceWatch.filteredInclude", "Matches no include term");
      case "exclude": return t("sourceWatch.filteredExclude", "Matches an exclude term");
      default: return t("sourceWatch.filteredOther", "Filtered: {{reason}}", { reason: reason ?? "?" });
    }
  };
  return (
    <div className="space-y-3" data-testid="watch-preview-result">
      {preview.sources.map((source) => (
        <section key={source.id} className="rounded-lg border border-border p-3 space-y-2" data-testid={`watch-preview-source-${source.id}`}>
          <h4 className="text-sm font-medium break-words">{source.label}</h4>
          {source.error ? (
            <p className="text-xs text-destructive break-words" role="alert">{source.error}</p>
          ) : (
            <p className="text-xs text-muted-foreground">
              {t("sourceWatch.previewTotal", "Items in the feed: {{total}}", { total: source.totalItems })}
            </p>
          )}
          {source.tdmReservation && source.tdmReservation !== "UNKNOWN" && (
            <p className="text-xs text-warn-700 dark:text-warn-300" data-testid="watch-preview-tdm">
              {t("sourceWatch.tdm", "TDM reservation: {{value}}", { value: source.tdmReservation })}
            </p>
          )}
          {(source.warnings?.length ?? 0) > 0 && (
            <ul className="list-disc ps-5 text-xs text-warn-700 dark:text-warn-300">
              {source.warnings!.map((warning, i) => <li key={i} className="break-words">{warning}</li>)}
            </ul>
          )}
          <ul className="space-y-2">
            {(source.items ?? []).map((item, i) => (
              <li key={i} className="border-t border-border/50 pt-2 text-xs">
                <div className="flex flex-wrap items-start gap-2">
                  <Badge variant={item.wouldDeliver ? "default" : "secondary"} className="text-[10px]">
                    {item.wouldDeliver ? t("sourceWatch.wouldDeliver", "Would be delivered") : filteredBy(item.filteredBy)}
                  </Badge>
                  <FeedLink url={item.url} testId={`watch-preview-title-${source.id}-${i}`}>{item.title || item.url || t("sourceWatch.untitled", "(no title)")}</FeedLink>
                </div>
                {item.summary && <p className="mt-1 line-clamp-3 text-muted-foreground break-words">{item.summary}</p>}
                {item.publishedAt && <p className="text-muted-foreground">{formatWatchTime(item.publishedAt, i18n.language)}</p>}
              </li>
            ))}
          </ul>
        </section>
      ))}
    </div>
  );
}
