import { withoutEmailApproval, type ChannelTarget } from "./api/channels";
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
    "eventIdHeader",
    "maxDeliveriesPerWindow",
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

/** The fields of an email target the Mail control tab's approval section writes. */
const APPROVAL_FIELDS = ["approvalPolicy", "readOnlyTools", "rejectedReply", "sendOutTarget"] as const;

/**
 * The user's targets with, for every target the store already holds (same name,
 * type and agent), the approval fields as stored: they are applied on their own in
 * the Mail control tab, and the draft's old values would write that change back.
 *
 * A field the user changed in Settings since the baseline, while the stored value
 * is still the baseline's, is the user's deliberate edit and is kept. A field both
 * sides changed takes the stored value: the Apply was acknowledged, and the editor
 * sees the stored policy in Mail control before the next Save.
 */
function withStoredApproval(draftTargets: unknown, baseTargets: unknown, storedTargets: unknown, identity?: TargetIdentity): unknown {
  if (!Array.isArray(draftTargets) || !Array.isArray(storedTargets)) return draftTargets;
  type Row = Record<string, unknown>;
  const find = (rows: unknown, target: Row): Row | undefined =>
    Array.isArray(rows)
      ? (rows as Row[]).find((row) => row.name === target.name && row.type === target.type && row.targetId === target.targetId)
      : undefined;
  // A target renamed in Settings (while an approval Apply was in flight) has no
  // counterpart by name. When the list kept its shape (same length), the target at
  // the same position with the same type and agent is the same target, renamed: its
  // baseline row, and through it the stored row, carry the approval fields over.
  const sameShape = Array.isArray(baseTargets) && (baseTargets as Row[]).length === (draftTargets as Row[]).length;
  return (draftTargets as Row[]).map((target, index) => {
    if (identity) {
      // The page's per-card key is the identity: a card present at the seed is the same
      // target however it was renamed, a card added since is a new target that keeps its own
      // approval fields (a removed and re-added target with the same agent is not a rename).
      const key = identity.draftKeys[index];
      const baseIndex = key === undefined ? -1 : identity.baseKeys.indexOf(key);
      const seeded = baseIndex >= 0 && Array.isArray(baseTargets) ? (baseTargets as Row[])[baseIndex] : undefined;
      // Another agent on the same card is another subject: a policy stored for the old agent
      // was not decided for the new one, so the card keeps what the user sees on it.
      if (!seeded || seeded.type !== target.type || seeded.targetId !== target.targetId) return target;
      return mergeApproval(target, seeded, find(storedTargets, seeded));
    }
    let base = find(baseTargets, target);
    let match = find(storedTargets, target);
    if (!base && !match && sameShape) {
      const renamedFrom = (baseTargets as Row[])[index];
      if (renamedFrom && renamedFrom.type === target.type && renamedFrom.targetId === target.targetId) {
        base = renamedFrom;
        match = find(storedTargets, renamedFrom);
      }
    }
    return mergeApproval(target, base, match);
  });
}

type ApprovalRow = Record<string, unknown>;

/** Which draft card is which seeded target: the page's per-card keys, then and now. */
export interface TargetIdentity {
  draftKeys: readonly string[];
  baseKeys: readonly string[];
}

/** One target's approval fields: the user's edit kept when the store left the field as seeded, else the stored value. */
function mergeApproval(target: ApprovalRow, base: ApprovalRow | undefined, match: ApprovalRow | undefined): ApprovalRow {
  if (!match) return target;
  const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);
  const merged: ApprovalRow = { ...target };
  for (const field of APPROVAL_FIELDS) {
    const userEdited = !!base && !same(target[field], base[field]);
    const storedChanged = !base || !same(match[field], base[field]);
    if (userEdited && !storedChanged) continue;
    if (field in match) merged[field] = match[field];
    else delete merged[field];
  }
  return merged;
}

/**
 * The names of targets the user's unsaved routing still holds although the newer
 * stored version no longer has them (removed, renamed or given another agent by
 * someone else). `adoptStoredVersion` keeps an edited routing whole, so saving it
 * would bring them back: the page says so.
 */
export function targetsBroughtBack<T extends object>(draft: T, base: T, stored: T): string[] {
  type Routed = { targets?: ChannelTarget[]; defaultTargetName?: string };
  const [mine, seeded, theirs] = [draft as Routed, base as Routed, stored as Routed];
  const routing = (config: Routed) => JSON.stringify([config.targets, config.defaultTargetName]);
  if (routing(mine) === routing(seeded)) return [];
  const identity = (target: ChannelTarget) => JSON.stringify([target.name, target.type, target.targetId]);
  const inStore = new Set((theirs.targets ?? []).map(identity));
  const wasThere = new Set((seeded.targets ?? []).map(identity));
  return (mine.targets ?? []).filter((target) => wasThere.has(identity(target)) && !inStore.has(identity(target))).map((target) => target.name);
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
>(draft: T, base: T, stored: T, identity?: TargetIdentity): T {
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
      // The stored approval fields are restored only onto an email draft: another type's
      // targets carry none (the type change stripped them) and the store refuses them.
      // The approval fields follow the channel type the save writes: the user's type when
      // they changed it, otherwise the stored one.
      const draftType = (draft as Record<string, unknown>).channelType;
      const typeEdited = !same(draftType, (base as Record<string, unknown>).channelType);
      const resultType = typeEdited ? draftType : (stored as Record<string, unknown>).channelType;
      const emailDraft = resultType == null || String(resultType).toLowerCase() === "email";
      if (routingEdited) {
        if (key !== "targets") take(key);
        else if (emailDraft)
          next[key] = withStoredApproval(draft[k], (base as Record<string, unknown>).targets, (stored as Record<string, unknown>).targets, identity);
        else next[key] = Array.isArray(draft[k]) ? (draft[k] as unknown as ChannelTarget[]).map(withoutEmailApproval) : draft[k];
      } else if (key === "targets" && !emailDraft && Array.isArray(next.targets)) {
        // The routing is the stored one, but the draft is no longer an email channel: the
        // store refuses approval fields on another type, so none comes with it.
        next.targets = (next.targets as ChannelTarget[]).map(withoutEmailApproval);
      }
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
