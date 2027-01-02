import { useState } from "react";
import { useQueries } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { Check, Copy } from "lucide-react";
import { getGroup, getGroupCurrentVersion } from "@eddi/app-kit/lib/api/groups";
import { Badge, Button } from "@eddi/ui";
import { copyToClipboard } from "@eddi/app-kit/lib/copy-to-clipboard";
import type { ChannelTarget } from "@/lib/api/channels";

/** The `handoffConfig.accept.from` rule a team needs before a watch may file into its backlog. */
function watchAcceptEntry(integrationId: string): string {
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
  // Each team's current configuration says whether it accepts the watch; `null` when it cannot be read.
  const teams = useQueries({
    queries: groupIds.map((groupId) => ({
      queryKey: ["watch-accept", groupId, integrationId],
      retry: false,
      queryFn: async () => {
        const version = await getGroupCurrentVersion(groupId);
        const group = await getGroup(groupId, version);
        return (group.handoffConfig?.accept?.from ?? []).some((rule) => rule.source === `watch:${integrationId}`);
      },
    })),
  });
  // Nothing is claimed about a team until every one of them has been read.
  if (groupIds.length === 0 || teams.some((team) => team.isPending)) return null;
  const entry = watchAcceptEntry(integrationId);
  const allAccepted = teams.every((team) => team.data === true);

  return (
    <section className="rounded-xl border border-primary/20 bg-primary/5 p-5 space-y-3" data-testid="watch-backlog-accept">
      <h2 className="text-sm font-semibold">
        {allAccepted
          ? t("sourceWatch.acceptedTitle", "The team accepts this watch")
          : teams.some((team) => team.data === false)
            ? t("sourceWatch.acceptTitle", "The team must accept this watch")
            : t("sourceWatch.acceptUnknown", "Could not check whether the team accepts this watch")}
      </h2>
      {!allAccepted && (
      <>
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
      </>
      )}
      <ul className="space-y-1 text-xs">
        {groupIds.map((groupId, i) => (
          <li key={groupId} className="flex flex-wrap items-center gap-2">
            {teams[i]?.data === true && <Badge variant="secondary" data-testid={`watch-accept-state-${groupId}`}>{t("sourceWatch.accepted", "Accepted")}</Badge>}
            {teams[i]?.data === false && <Badge variant="warning" data-testid={`watch-accept-state-${groupId}`}>{t("sourceWatch.notAccepted", "Not accepted")}</Badge>}
            <Link data-testid={`watch-accept-team-${groupId}`} className="break-all text-primary hover:underline" to={`/manage/groups/${encodeURIComponent(groupId)}`}>
              {t("sourceWatch.openTeam", "Open team {{id}}", { id: groupId })}
            </Link>
          </li>
        ))}
      </ul>
    </section>
  );
}
