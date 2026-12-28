import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { Check, Copy } from "lucide-react";
import { Button } from "@eddi/ui";
import { copyToClipboard } from "@eddi/app-kit/lib/copy-to-clipboard";
import type { ChannelTarget } from "@/lib/api/channels";

/** The `handoffConfig.accept.from` rule a team needs before a watch may file into its backlog. */
export function watchAcceptEntry(integrationId: string): string {
  return JSON.stringify({ source: `watch:${integrationId}`, mode: "REVIEW" });
}

/**
 * The receiving team's half of a `BACKLOG` target. Shown for a saved watch, since
 * the id exists only then. The group is never changed from here.
 */
export function WatchBacklogAccept({ integrationId, targets }: { integrationId: string; targets: ChannelTarget[] }) {
  const { t } = useTranslation();
  const [copied, setCopied] = useState(false);
  const groupIds = [...new Set(targets.filter((target) => target.type === "BACKLOG" && target.targetId).map((target) => target.targetId))];
  if (groupIds.length === 0) return null;
  const entry = watchAcceptEntry(integrationId);

  return (
    <section className="rounded-xl border border-primary/20 bg-primary/5 p-5 space-y-3" data-testid="watch-backlog-accept">
      <h2 className="text-sm font-semibold">{t("sourceWatch.acceptTitle", "The team must accept this watch")}</h2>
      <p className="text-xs text-muted-foreground">
        {t("sourceWatch.acceptHint", "Add this source to the team's cross-team handoff settings (accepted sources, review first). Until then items fail as not_accepted; redeliver them afterwards.")}
      </p>
      <div className="flex items-center gap-2">
        <code className="flex-1 break-all rounded-lg border border-border bg-background px-3 py-2 text-xs" dir="ltr" data-testid="watch-accept-entry">{entry}</code>
        <Button
          size="sm"
          variant="outline"
          className="shrink-0 gap-1"
          onClick={async () => {
            if (await copyToClipboard(entry)) setCopied(true);
          }}
        >
          {copied ? <Check className="h-3.5 w-3.5" aria-hidden="true" /> : <Copy className="h-3.5 w-3.5" aria-hidden="true" />}
          {copied ? t("common.copied") : t("common.copy")}
        </Button>
      </div>
      <ul className="space-y-1 text-xs">
        {groupIds.map((groupId) => (
          <li key={groupId}>
            <Link className="break-all text-primary hover:underline" to={`/manage/groups/${encodeURIComponent(groupId)}`}>
              {t("sourceWatch.openTeam", "Open team {{id}}", { id: groupId })}
            </Link>
          </li>
        ))}
      </ul>
    </section>
  );
}
