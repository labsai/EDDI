import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { Badge, Button } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import { WATCH_ITEM_STATES, type WatchItem } from "@/lib/api/watch";
import { useRedeliverWatchItem, useWatchItems } from "@/hooks/use-watch";
import { formatWatchTime } from "@/lib/watch-format";
import { FeedLink } from "./watch-preview";

const selectClass = "h-9 rounded-lg border border-border bg-background px-3 text-sm text-foreground";

/**
 * The history of a saved watch. Titles and URLs are text from the feed: rendered
 * as text, linked only when http(s).
 *
 * A discussion is linked through the agent team the row says ran it, never
 * through the watch's current target, which may have changed since.
 */
export function WatchItemsPanel({
  integrationId, sources, canEdit,
}: {
  integrationId: string;
  sources: { id: string; label: string }[];
  canEdit: boolean;
}) {
  const { t, i18n } = useTranslation();
  const uid = useId();
  const [sourceId, setSourceId] = useState("");
  const [state, setState] = useState("");
  const [confirming, setConfirming] = useState<WatchItem | null>(null);
  const items = useWatchItems(integrationId, sourceId, state);
  const redeliver = useRedeliverWatchItem(integrationId);
  const rows = items.data?.pages.flatMap((page) => page.items) ?? [];

  const stateLabel = (value: string) => {
    switch (value) {
      case "BASELINE": return t("sourceWatch.stateBaseline", "Baseline");
      case "FILTERED": return t("sourceWatch.stateFiltered", "Filtered");
      case "PENDING": return t("sourceWatch.statePending", "Waiting");
      case "CLAIMED": return t("sourceWatch.stateClaimed", "Being delivered");
      case "DELIVERED": return t("sourceWatch.stateDelivered", "Delivered");
      case "FAILED": return t("sourceWatch.stateFailed", "Failed");
      default: return value;
    }
  };

  const confirmRedeliver = () => {
    const item = confirming;
    if (!item) return;
    redeliver.mutate(
      { sourceId: item.sourceId, itemKey: item.itemKey },
      {
        onSuccess: () => {
          setConfirming(null);
          toast.success(t("sourceWatch.redelivered", "Queued again; the next poll delivers it."));
        },
        onError: (error) => {
          setConfirming(null);
          if (isApiError(error) && error.status === 409) toast.warning(t("sourceWatch.redeliverBusy", "The item is being delivered now. Try again in a moment."));
          else toast.error(getErrorMessage(error));
        },
      },
    );
  };

  return (
    <div className="space-y-3" data-testid="watch-items">
      <div className="flex flex-wrap gap-3">
        <div className="space-y-1">
          <label htmlFor={`${uid}-source`} className="block text-xs font-medium">{t("sourceWatch.filterSource", "Source")}</label>
          <select id={`${uid}-source`} data-testid="watch-items-source" className={selectClass} value={sourceId} onChange={(e) => setSourceId(e.target.value)}>
            <option value="">{t("sourceWatch.allSources", "All sources")}</option>
            {sources.map((s) => <option key={s.id} value={s.id}>{s.label}</option>)}
            {/* A source removed while it is selected still filters the list. */}
            {sourceId && !sources.some((s) => s.id === sourceId) && <option value={sourceId}>{sourceId}</option>}
          </select>
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-state`} className="block text-xs font-medium">{t("sourceWatch.filterState", "State")}</label>
          <select id={`${uid}-state`} data-testid="watch-items-state" className={selectClass} value={state} onChange={(e) => setState(e.target.value)}>
            <option value="">{t("sourceWatch.allStates", "All states")}</option>
            {WATCH_ITEM_STATES.map((s) => <option key={s} value={s}>{stateLabel(s)}</option>)}
          </select>
        </div>
      </div>
      {items.isError && <p className="text-xs text-destructive break-words" role="alert">{getErrorMessage(items.error)}</p>}
      {!items.isLoading && !items.isError && rows.length === 0 && (
        <p className="text-xs text-muted-foreground" data-testid="watch-items-empty">{t("sourceWatch.noItems", "No items yet.")}</p>
      )}
      <ul className="space-y-2">
        {rows.map((item) => (
          <li key={`${item.sourceId}\u0000${item.itemKey}`} className="rounded-lg border border-border p-3 text-xs space-y-1" data-testid="watch-item">
            <div className="flex flex-wrap items-start gap-2">
              <Badge variant="secondary" className="text-[10px]">{stateLabel(item.state)}</Badge>
              <span className="font-mono text-muted-foreground">{item.sourceId}</span>
              <FeedLink url={item.url} testId={`watch-item-title-${item.itemKey}`}>{item.title || item.url || t("sourceWatch.untitled", "(no title)")}</FeedLink>
            </div>
            <p className="text-muted-foreground">{t("sourceWatch.firstSeen", "First seen {{time}}", { time: formatWatchTime(item.firstSeenAt, i18n.language) })}</p>
            {item.lastError && <p className="text-destructive break-words" data-testid="watch-item-error">{t("sourceWatch.lastError", "Last error: {{error}}", { error: item.lastError })}</p>}
            <div className="flex flex-wrap items-center gap-3">
              {item.taskId && (
                <span className="font-mono text-muted-foreground break-all" data-testid="watch-item-reference">
                  {t("sourceWatch.taskReference", "Reference {{id}}", { id: item.taskId })}
                </span>
              )}
              {item.conversationId && (
                <Link data-testid="watch-item-conversation" className="text-primary hover:underline" to={`/manage/conversationview/${encodeURIComponent(item.conversationId)}`}>
                  {t("sourceWatch.openConversation", "Open conversation")}
                </Link>
              )}
              {item.groupConversationId &&
                (item.groupId ? (
                  <Link
                    data-testid="watch-item-discussion"
                    className="text-primary hover:underline"
                    to={`/manage/groups/${encodeURIComponent(item.groupId)}?conversation=${encodeURIComponent(item.groupConversationId)}`}
                  >
                    {t("sourceWatch.openDiscussion", "Open agent team discussion")}
                  </Link>
                ) : (
                  <span className="font-mono text-muted-foreground break-all" data-testid="watch-item-discussion-id">
                    {t("sourceWatch.discussionId", "Discussion {{id}}", { id: item.groupConversationId })}
                  </span>
                ))}
              <Button
                size="sm"
                variant="outline"
                className="h-7 text-xs ms-auto"
                disabled={!canEdit || item.state === "CLAIMED" || item.state === "PENDING"}
                onClick={() => setConfirming(item)}
                data-testid="watch-redeliver"
                aria-label={t("sourceWatch.redeliverItem", "Redeliver {{title}}", { title: item.title || item.itemKey })}
              >
                {t("sourceWatch.redeliver", "Redeliver")}
              </Button>
            </div>
          </li>
        ))}
      </ul>
      {items.hasNextPage && (
        <Button size="sm" variant="outline" onClick={() => void items.fetchNextPage()} disabled={items.isFetchingNextPage} data-testid="watch-items-more">
          {t("sourceWatch.loadMore", "Load more")}
        </Button>
      )}
      <AlertDialog
        open={confirming !== null}
        onOpenChange={(open) => !open && setConfirming(null)}
        title={t("sourceWatch.redeliverTitle", "Deliver this item again?")}
        description={t("sourceWatch.redeliverDesc", "The next poll delivers it again, as a turn, a discussion or a team task. A team does not file the same item and content twice. Actions that must not repeat should check the delivery ID. A filtered or baseline item no longer has its summary.")}
        onConfirm={confirmRedeliver}
        confirmLabel={t("sourceWatch.redeliver", "Redeliver")}
        cancelLabel={t("common.cancel")}
        isPending={redeliver.isPending}
      />
    </div>
  );
}
