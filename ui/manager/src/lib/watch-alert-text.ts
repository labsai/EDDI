import type { TFunction } from "i18next";
import type { WatchAlertEvent } from "@eddi/app-kit/lib/api/alerts";

export function watchEventLabel(t: TFunction, event: WatchAlertEvent): string {
  switch (event) {
    case "DAILY_DELIVERY_LIMIT": return t("alerts.watchEvent.deliveryLimit", "Daily delivery limit reached");
    case "DAILY_COST_BUDGET": return t("alerts.watchEvent.costBudget", "Daily cost budget reached");
    case "SOURCE_FAILING": return t("alerts.watchEvent.sourceFailing", "A source keeps failing");
    case "SOURCE_STOPPED": return t("alerts.watchEvent.sourceStopped", "A source was stopped");
    case "ITEMS_FAILED": return t("alerts.watchEvent.itemsFailed", "Items failed to deliver");
    case "WAITING_OVERFLOW": return t("alerts.watchEvent.waitingOverflow", "Too many items are waiting");
    default: return event;
  }
}
