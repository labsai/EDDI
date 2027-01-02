/**
 * The source-watch endpoints of the channel store (`IRestWatchPreview`,
 * `IRestChannelIntegrationStore`). The server omits null fields rather than
 * sending them, so every nullable field is optional: test with `== null`.
 */
import { api } from "@eddi/app-kit/lib/api-client";
import { nameSeg, seg } from "@eddi/app-kit/lib/api/path-segment";
import type { WatchSettings } from "@/lib/watch-channel";

export interface WatchSourceStatus {
  id: string;
  label: string;
  url: string;
  lastPolledAt?: string | null;
  lastListedAt?: string | null;
  baselinedAt?: string | null;
  failures: number;
  backoffUntil?: string | null;
  lastError?: string | null;
  stopped: boolean;
  possibleGapAt?: string | null;
  tdmReservation?: string | null;
}

export interface WatchStatus {
  integrationId: string;
  /** Absent when the watch runs at fixed times. */
  pollSeconds?: number | null;
  /** For a watch at fixed times: the zone its cron runs in, the deployment's default included. */
  timeZone?: string | null;
  nextPollAt?: string | null;
  lastPollAt?: string | null;
  pendingItems: number;
  today: { day: string; deliveries: number; maxDeliveries: number; spentUsd: number; budgetUsd?: number | null };
  sources: WatchSourceStatus[];
}

export const WATCH_ITEM_STATES = ["BASELINE", "FILTERED", "PENDING", "CLAIMED", "DELIVERED", "FAILED"] as const;

/** Titles and URLs are text from the feed: render as text, link only http/https. */
export interface WatchItem {
  sourceId: string;
  itemKey: string;
  change: string;
  state: string;
  title?: string | null;
  url?: string | null;
  publishedAt?: string | null;
  firstSeenAt?: string | null;
  lastSeenAt?: string | null;
  deliveryId?: string | null;
  conversationId?: string | null;
  /** Backlog target: the task id, or the intake item's id under REVIEW intake. */
  taskId?: string | null;
  groupConversationId?: string | null;
  /** The agent team that ran the discussion; unknown on an item without it. */
  groupId?: string | null;
  attempts: number;
  nextAttemptAt?: string | null;
  lastError?: string | null;
}

export interface WatchItemPage {
  items: WatchItem[];
  nextCursor?: string | null;
}

export interface WatchPreviewItem {
  title?: string | null;
  url?: string | null;
  summary?: string | null;
  publishedAt?: string | null;
  categories?: string[] | null;
  wouldDeliver: boolean;
  filteredBy?: string | null;
}

export interface WatchSourcePreview {
  id: string;
  label: string;
  error?: string | null;
  tdmReservation?: string | null;
  warnings?: string[] | null;
  totalItems: number;
  items?: WatchPreviewItem[] | null;
}

export interface WatchPreview {
  sources: WatchSourcePreview[];
}

export function previewWatch(settings: WatchSettings): Promise<WatchPreview> {
  return api.post<WatchPreview>("/channelstore/watch/preview", settings);
}

export function getWatchStatus(id: string): Promise<WatchStatus> {
  return api.get<WatchStatus>(`/channelstore/channels/${seg(id)}/watch/status`);
}

export function getWatchItems(
  id: string,
  query: { sourceId?: string; state?: string; after?: string; limit?: number },
): Promise<WatchItemPage> {
  const params = new URLSearchParams();
  if (query.sourceId) params.set("sourceId", query.sourceId);
  if (query.state) params.set("state", query.state);
  if (query.limit !== undefined) params.set("limit", String(query.limit));
  if (query.after) params.set("after", query.after);
  const suffix = params.toString() ? `?${params}` : "";
  return api.get<WatchItemPage>(`/channelstore/channels/${seg(id)}/watch/items${suffix}`);
}

export function pollWatchNow(id: string): Promise<unknown> {
  return api.post<unknown>(`/channelstore/channels/${seg(id)}/watch/poll`, {});
}

export function redeliverWatchItem(id: string, sourceId: string, itemKey: string): Promise<unknown> {
  // An item key is the feed's guid or link, so it may hold slashes: encode, never refuse.
  return api.post<unknown>(
    `/channelstore/channels/${seg(id)}/watch/items/${nameSeg(itemKey)}/redeliver?sourceId=${encodeURIComponent(sourceId)}`,
    {},
  );
}
