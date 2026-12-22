import { EMAIL_CONVERSATION_KEYS, initialEmailPlatformConfig } from "./email-channel";

/**
 * The platformConfig keys each channel type reads, as its settings forms
 * write them (`webhook-settings.tsx`, the Slack fields on the channel page).
 * `email` is absent on purpose: switching to it always starts from
 * `initialEmailPlatformConfig()`, because the backend refuses any key it does
 * not know.
 */
const CHANNEL_PLATFORM_KEYS: Record<string, readonly string[]> = {
  slack: ["channelId", "botToken", "signingSecret", "hitlApprovalChannel", "hitlApproverUserIds"],
  webhook: [
    "signingSecret",
    "signatureScheme",
    "signatureHeader",
    "signatureEncoding",
    "signaturePrefix",
    "conversationStrategy",
    "correlationKeyPath",
    "inputTemplate",
    "eventTypeHeader",
    "eventTypePath",
  ],
  teams: ["appId", "tenantId", "connection", "allowedTenantIds", "conversationId", "hitlApprovalConversationId", "hitlApproverAadObjectIds"],
  discord: ["applicationId", "publicKey", "connection", "allowedGuildIds", "channelId", "commandName", "hitlApproverUserIds", "mode"],
};

/** The keys an email integration reads (the backend refuses any other). */
const EMAIL_KEYS = [
  "mode", "transport", "connection", "host", "port", "address", "folder", "processedAction",
  "pollSeconds", "requireAuthentication", "senderAllowlist", "senderBlocklist", "identityMode",
  "correlateThreads", "attachments", "attachmentMimeTypes", "maxMessageBytes", "stripQuotedHistory",
  "inputTemplate", "maxTurnsPerSenderPerDay", "dailyCostBudgetUsd", "ownerNotifyAddresses", "ownerDigest",
  "smtpHost", "smtpPort", "fromName",
  ...EMAIL_CONVERSATION_KEYS,
];

function keysOf(type: string): readonly string[] {
  return type === "email" ? EMAIL_KEYS : (CHANNEL_PLATFORM_KEYS[type] ?? []);
}

/**
 * The platformConfig to continue with after the channel type changes from
 * `previousType` to `newType`.
 *
 * `email` always starts from `initialEmailPlatformConfig()`. Any other type
 * keeps only those of `previous`'s keys that it reads AND that the previous
 * type did not read: a key both types share by name (`signingSecret` for Slack
 * and webhooks, `inputTemplate` for webhooks and email) means something
 * different in each, so its old value is stale for the new type. What survives
 * is only a key that already belonged to the new type — a legacy document that
 * carried both. Switching back and forth therefore never resurrects a key:
 * a webhook signing secret cannot reach an email save, nor an email template a
 * webhook one. An unknown type starts empty.
 */
export function platformConfigForType(
  newType: string,
  previousType: string,
  previous: Record<string, string> | null | undefined,
): Record<string, string> {
  if (newType === previousType) return { ...(previous ?? {}) };
  if (newType === "email") return initialEmailPlatformConfig();
  const oldKeys = new Set(keysOf(previousType));
  const next: Record<string, string> = {};
  for (const key of keysOf(newType)) {
    const value = previous?.[key];
    if (value !== undefined && !oldKeys.has(key)) next[key] = value;
  }
  return next;
}

const SENDER_KEYS = ["senderAllowlist", "senderBlocklist"];

function hasSenderEntries(list: string | undefined): boolean {
  return (list ?? "").split(",").some((entry) => entry.trim() !== "");
}

/**
 * Whether saving `next` over the stored `stored` platform config removes the
 * last entry of a non-empty email sender allowlist — which opens the
 * integration to every sender, and which the backend saves only with
 * `confirmOpen`.
 */
export function emptiesSenderAllowlist(
  stored: Record<string, string> | undefined,
  next: Record<string, string> | undefined,
): boolean {
  return hasSenderEntries(stored?.senderAllowlist) && !hasSenderEntries(next?.senderAllowlist);
}

/**
 * The draft after the page adopts a newer stored version (the one a targeted
 * sender-list change wrote). Every field takes its stored value — another
 * editor's change to the host or the routing must not be written back from an
 * old snapshot — except a field the user edited on this page since it was
 * seeded (it differs from `base`). The sender lists always come from the store.
 */
export function adoptStoredVersion<
  T extends { platformConfig: Record<string, string> },
>(draft: T, base: T, stored: T): T {
  const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);
  const next: Record<string, unknown> = { ...stored };
  // The routing is one unit: the targets and the default among them. Merged
  // field by field they could name a default the targets no longer hold, so
  // either the user's pair is kept whole, or the stored pair is.
  const ROUTING = ["targets", "defaultTargetName"];
  const routingEdited = ROUTING.some((key) => !same((draft as Record<string, unknown>)[key], (base as Record<string, unknown>)[key]));
  // Over the union of both key sets: a field the user removed on this page (the
  // S/MIME controls set back to their defaults drop emailControl) is in the base
  // but not in the draft, and must not come back from the store.
  const take = (key: string) => {
    const mine = (draft as Record<string, unknown>)[key];
    if (mine === undefined) delete next[key];
    else next[key] = mine;
  };
  for (const key of new Set([...Object.keys(draft), ...Object.keys(base)])) {
    if (key === "platformConfig") continue;
    const k = key as keyof T;
    if (ROUTING.includes(key)) {
      if (routingEdited) take(key);
      continue;
    }
    if (!same(draft[k], base[k])) take(key);
  }
  // The sender roles and the send-out settings are applied on their own and never
  // edited in the draft: whatever else the user changed in emailControl (the S/MIME
  // connection), they are the stored ones, or the next ordinary save would write the
  // old policy, or a removed send-out recipient, back. The internal domains are also
  // edited in the draft (reply review): the stored list is adopted only when the user
  // left them as seeded.
  const STORE_OWNED = ["senderRoles", "rolePolicies", "sendOut"];
  const storedControl = (stored as Record<string, unknown>).emailControl as Record<string, unknown> | undefined;
  const mergedControl = next.emailControl as Record<string, unknown> | undefined;
  // A null or absent merged control is the S/MIME reset (withSmime -> null, which the
  // page stores by dropping the key): it is treated as empty, so the stored roles are
  // still restored and the next save does not drop them (ROLES_DROPPED).
  const storedHasRoles = !!storedControl && STORE_OWNED.some((key) => key in storedControl);
  // Another channel type carries no emailControl (the backend refuses it): the stored one
  // is not restored into a draft the user switched away from email.
  const mergedType = (next as Record<string, unknown>).channelType;
  const emailMerged = mergedType == null || String(mergedType).toLowerCase() === "email";
  if (!emailMerged) {
    delete next.emailControl;
  } else if ((mergedControl && mergedControl !== storedControl) || (!mergedControl && storedHasRoles)) {
    const merged: Record<string, unknown> = { ...(mergedControl ?? {}) };
    for (const key of STORE_OWNED) {
      if (storedControl && key in storedControl) merged[key] = storedControl[key];
      else delete merged[key];
    }
    const baseControl = (base as Record<string, unknown>).emailControl as Record<string, unknown> | undefined;
    if (same(mergedControl?.internalDomains, baseControl?.internalDomains)) {
      if (storedControl && "internalDomains" in storedControl) merged.internalDomains = storedControl.internalDomains;
      else delete merged.internalDomains;
    }
    next.emailControl = merged;
  }
  const platformConfig: Record<string, string> = { ...stored.platformConfig };
  // Over the union of both key sets: a key the user cleared on this page is in
  // the base but not in the draft, and must not come back from the store.
  const keys = new Set([...Object.keys(base.platformConfig), ...Object.keys(draft.platformConfig)]);
  for (const key of keys) {
    if (SENDER_KEYS.includes(key)) continue;
    const mine = draft.platformConfig[key];
    if (same(mine, base.platformConfig[key])) continue;
    if (mine === undefined) delete platformConfig[key];
    else platformConfig[key] = mine;
  }
  next.platformConfig = platformConfig;
  return next as T;
}
