import type { TFunction } from "i18next";

/**
 * The delivery settings of a `webhook` channel, as `WebhookChannelSettings` reads
 * and validates them.
 */

/** `WebhookChannelSettings.DEFAULT_MAX_DELIVERIES_PER_WINDOW`. */
export const DEFAULT_MAX_DELIVERIES = 3000;
const MAX_DELIVERIES = 100_000;
const HEADER_NAME = /^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}$/;

export type WebhookDeliveryProblem = "eventIdHeader" | "maxDeliveriesPerWindow";

/** The header the server reads the delivery id from when none is configured. */
export function defaultEventIdHeader(scheme: string): string {
  return scheme === "github" ? "X-GitHub-Delivery" : "X-Event-Id";
}

/** What the server would refuse about the delivery settings; empty when nothing. */
export function webhookDeliveryProblems(
  platformConfig: Record<string, string> | null | undefined,
): WebhookDeliveryProblem[] {
  const problems: WebhookDeliveryProblem[] = [];
  const header = platformConfig?.eventIdHeader?.trim();
  if (header && !HEADER_NAME.test(header)) problems.push("eventIdHeader");
  const budget = platformConfig?.maxDeliveriesPerWindow?.trim();
  if (budget && !(/^\+?\d+$/.test(budget) && Number(budget) >= 1 && Number(budget) <= MAX_DELIVERIES)) {
    problems.push("maxDeliveriesPerWindow");
  }
  return problems;
}

/** A delivery problem as a sentence. */
export function webhookDeliveryProblemText(t: TFunction, problem: WebhookDeliveryProblem): string {
  return problem === "eventIdHeader"
    ? t(
        "webhook.eventIdHeaderInvalid",
        "This is not a valid HTTP header name: use letters, digits and hyphens, without spaces.",
      )
    : t("webhook.maxDeliveriesInvalid", "Enter a whole number from 1 to 100000, or leave it empty.");
}
