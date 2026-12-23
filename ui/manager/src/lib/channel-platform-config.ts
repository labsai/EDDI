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
export type ApprovalField = (typeof APPROVAL_FIELDS)[number];

/** The fields that decide who may reach a target and what waits for a person. */
export type PolicyField = ApprovalField | "allowedSenders";
const POLICY_FIELDS: readonly PolicyField[] = [...APPROVAL_FIELDS, "allowedSenders"];

/** A target and the policy fields of it a notice is about. */
export interface PolicyConflict {
  name: string;
  fields: PolicyField[];
}

/** The approval fields in which two versions of a target differ. */
export function changedApprovalFields(a: ChannelTarget, b: ChannelTarget | undefined): ApprovalField[] {
  return APPROVAL_FIELDS.filter((field) => JSON.stringify(a[field]) !== JSON.stringify(b?.[field]));
}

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
      return mergeCard(target as unknown as ChannelTarget, seeded as unknown as ChannelTarget | undefined, baseTargets as ChannelTarget[], storedTargets as ChannelTarget[]);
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

const isSameTarget = (a: ChannelTarget, b: ChannelTarget) => a.name === b.name && a.type === b.type && a.targetId === b.targetId;
const findTarget = (rows: readonly ChannelTarget[], target: ChannelTarget) => rows.find((row) => isSameTarget(row, target));

const POLICY_DEFAULTS: Record<PolicyField, unknown> = { approvalPolicy: "none", readOnlyTools: [], rejectedReply: "", sendOutTarget: false, allowedSenders: [] };

/** Whether a policy field says the same in both rows: unset equals the default, and a list has no order. */
function samePolicy(field: PolicyField, a: ApprovalRow | undefined, b: ApprovalRow | undefined): boolean {
  const value = (row: ApprovalRow | undefined) => {
    const set = row?.[field] ?? POLICY_DEFAULTS[field];
    return JSON.stringify(Array.isArray(set) ? [...set].sort() : set);
  };
  return value(a) === value(b);
}

/** The policy fields in which two targets differ. */
function differingPolicy(a: ChannelTarget, b: ChannelTarget | undefined): PolicyField[] {
  return POLICY_FIELDS.filter((field) => !samePolicy(field, a as unknown as ApprovalRow, b as unknown as ApprovalRow | undefined));
}

/** The policy fields of a stored row the editor has not seen: all of a new row's, else the changed ones. */
function newPolicy(row: ChannelTarget, baseTargets: readonly ChannelTarget[]): PolicyField[] {
  const before = findTarget(baseTargets, row);
  return before ? differingPolicy(row, before) : [...POLICY_FIELDS];
}

/** Whether a seeded target of this card's agent is gone from the store: another one may stand under its name now. */
function siblingMissing(seeded: ChannelTarget, baseTargets: readonly ChannelTarget[], storedTargets: readonly ChannelTarget[]): boolean {
  return baseTargets.some((row) => row.type === seeded.type && row.targetId === seeded.targetId && !findTarget(storedTargets, row));
}

/**
 * A draft card with the stored policy, where it is certain which stored row the card is. The
 * store has no target ids, so a row is known by its name, type and agent only, and those can move
 * from one target to another. The card takes it when it is:
 * - a card the user did not rename or re-agent, whose row is still there: a save writes that row
 *   (if a target of the same agent is missing, what the card takes is named);
 * - a changed card whose old row is still there, when no target of the same agent is missing (one
 *   renamed to the old name would look like it) and the store holds no news under the card's
 *   current name. What such a card takes is named too ({@link adoptionConflicts}).
 *
 * In every other case the card keeps the draft's policy, so no other target's policy gets onto
 * it, and {@link adoptionConflicts} names it if the store has a different one.
 */
function mergeCard(card: ChannelTarget, seeded: ChannelTarget | undefined, baseTargets: readonly ChannelTarget[], storedTargets: readonly ChannelTarget[]): ChannelTarget {
  const own = seeded && findTarget(storedTargets, seeded);
  if (!seeded || !own) return card;
  if (!isSameTarget(card, seeded)) {
    const inStore = findTarget(storedTargets, card);
    if (siblingMissing(seeded, baseTargets, storedTargets) || (inStore && newPolicy(inStore, baseTargets).length > 0)) return card;
  }
  const rows = [card, seeded, own] as unknown as [ApprovalRow, ApprovalRow, ApprovalRow];
  // Another agent on the same card is another subject: a policy stored for the old agent was not
  // decided for the new one. Who may reach the card is not the agent's: that list follows the store.
  const sameAgent = card.type === seeded.type && card.targetId === seeded.targetId;
  return (sameAgent ? mergeApproval(...rows) : mergeAllowedSenders(...rows)) as unknown as ChannelTarget;
}

/**
 * Whether the stored row `now` may be another target than the seeded one: that one is still stored
 * under its old name, or another seeded target with the same agent or name is gone and could be it.
 */
function mayBeAnother<R extends { name?: unknown; type?: unknown; targetId?: unknown }>(seeded: R, now: R, baseTargets: readonly R[], storedTargets: readonly R[]): boolean {
  const isStored = (row: R) => storedTargets.some((other) => other.name === row.name && other.type === row.type && other.targetId === row.targetId);
  return isStored(seeded)
    || baseTargets.some((row) => row !== seeded && row.type === now.type && (row.targetId === now.targetId || row.name === now.name) && !isStored(row));
}

/** Which draft card is which seeded target: the page's per-card keys, then and now. */
export interface TargetIdentity {
  draftKeys: readonly string[];
  baseKeys: readonly string[];
}

/** One target's approval fields: the user's edit kept when the store left the field as seeded, else the stored value. */
function mergeApproval(target: ApprovalRow, base: ApprovalRow | undefined, match: ApprovalRow | undefined): ApprovalRow {
  if (!match) return target;
  const merged: ApprovalRow = { ...target };
  for (const field of APPROVAL_FIELDS) {
    const userEdited = !!base && !samePolicy(field, target, base);
    const storedChanged = !base || !samePolicy(field, match, base);
    if (userEdited && !storedChanged) continue;
    if (field in match) merged[field] = match[field];
    else delete merged[field];
  }
  return mergeAllowedSenders(merged, base, match);
}

/**
 * Who may reach a target is a restriction too: unless the user edited the list, what is stored
 * now applies, or an entry someone revoked meanwhile would come back.
 */
function mergeAllowedSenders(target: ApprovalRow, base: ApprovalRow | undefined, match: ApprovalRow | undefined): ApprovalRow {
  if (!base || !match || !samePolicy("allowedSenders", target, base)) return target;
  const merged: ApprovalRow = { ...target };
  if (match.allowedSenders === undefined) delete merged.allowedSenders;
  else merged.allowedSenders = match.allowedSenders;
  return merged;
}

/**
 * The keys of the newly stored cards: a card keeps the key of the seeded card it is (same
 * name, type and agent), wherever it stands now, since a target removed before it shifts it.
 * A row that is new in the store and has the name, type and agent a seeded draft card has now is
 * the one a save of that card overwrites, so the card is linked to it: the next load compares with it.
 */
export function carriedBaseKeys(
  baseTargets: readonly ChannelTarget[],
  baseKeys: readonly string[],
  storedTargets: readonly ChannelTarget[],
  nextKey: () => string,
  draft?: { targets: readonly ChannelTarget[]; keys: readonly string[] },
): string[] {
  const used = new Set<string>();
  const take = (rows: readonly ChannelTarget[], keys: readonly string[], target: ChannelTarget): string | undefined => {
    const key = keys.find((candidate, i) => {
      const row = rows[i];
      return !!row && !used.has(candidate) && baseKeys.includes(candidate) && row.name === target.name && row.type === target.type && row.targetId === target.targetId;
    });
    if (key !== undefined) used.add(key);
    return key;
  };
  // Those rows first: the row under the card's old name may be another target by now.
  const changed = storedTargets.map((target) => (draft && !findTarget(baseTargets, target) ? take(draft.targets, draft.keys, target) : undefined));
  return storedTargets.map((target, i) => changed[i] ?? take(baseTargets, baseKeys, target) ?? nextKey());
}

/**
 * What {@link adoptStoredVersion} decides without the editor seeing it, by target:
 * `removed`, targets their edited routing keeps although the stored version removed, renamed
 * or re-agented them (the next Save writes the draft's back), `replaced`, targets whose policy
 * value gave way to another one stored meanwhile (one they changed in Settings, or any where the
 * stored row may be another target's: see {@link mergeCard}), and `kept`, targets whose policy
 * stays the draft's although the store has another one by now, which the next Save overwrites.
 * `email` drafts only for the last two: another type carries no such policy.
 */
export function adoptionConflicts(
  draftTargets: readonly ChannelTarget[],
  baseTargets: readonly ChannelTarget[],
  storedTargets: readonly ChannelTarget[],
  identity: TargetIdentity,
  email: boolean,
): { removed: string[]; replaced: PolicyConflict[]; kept: PolicyConflict[] } {
  const removed: string[] = [];
  const replaced: PolicyConflict[] = [];
  const kept: PolicyConflict[] = [];
  draftTargets.forEach((target, index) => {
    const key = identity.draftKeys[index];
    const seeded = key === undefined ? undefined : baseTargets[identity.baseKeys.indexOf(key)];
    // A name the user just cleared says nothing in a notice.
    const name = target.name?.trim() ? target.name : (seeded?.name ?? "");
    const inStore = findTarget(storedTargets, target);
    const own = seeded && findTarget(storedTargets, seeded);
    if (seeded && !own && (!inStore || findTarget(baseTargets, target))) removed.push(name);
    if (!email) return;
    const merged = mergeCard(target, seeded, baseTargets, storedTargets);
    const uncertain = !!seeded && (!isSameTarget(target, seeded) || siblingMissing(seeded, baseTargets, storedTargets));
    const taken = differingPolicy(merged, target).filter((field) => uncertain || differingPolicy(target, seeded).includes(field));
    if (taken.length > 0) replaced.push({ name, fields: taken });
    // News to the editor on the row a save overwrites and on the card's old one, which it drops.
    const left = POLICY_FIELDS.filter((field) =>
      [inStore, own].some((row) => !!row && newPolicy(row, baseTargets).includes(field) && differingPolicy(merged, row).includes(field)),
    );
    if (left.length > 0) kept.push({ name, fields: left });
  });
  return { removed, replaced, kept };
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
  // The lists are applied on their own only for a stored email integration. A page seeded from
  // another type offers them as plain inputs, so what was typed there is an edit like any other.
  const baseType = (base as Record<string, unknown>).channelType;
  const sendersAppliedApart = baseType == null || String(baseType).toLowerCase() === "email";
  for (const key of keys) {
    if (sendersAppliedApart && SENDER_KEYS.includes(key)) continue;
    const mine = draft.platformConfig[key];
    if (same(mine, base.platformConfig[key])) continue;
    if (mine === undefined) delete platformConfig[key];
    else platformConfig[key] = mine;
  }
  next.platformConfig = platformConfig;
  return next as T;
}
