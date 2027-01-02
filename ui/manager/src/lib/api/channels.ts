import { api } from "@eddi/app-kit/lib/api-client";
import type { AgentDescriptor } from "@eddi/app-kit/lib/api/agents";
import { seg } from "@eddi/app-kit/lib/api/path-segment";
import type { WatchSettings } from "@/lib/watch-channel";

// ─── Types ──────────────────────────────────────────────────────

export const CHANNEL_TYPES = ["slack", "webhook", "email", "teams", "discord", "watch"] as const;

/** Signature schemes of a `webhook` channel integration (backend default: eddi-v1). */
export const WEBHOOK_SIGNATURE_SCHEMES = ["eddi-v1", "github", "generic-hmac"] as const;

/** The endpoint a `webhook` channel integration receives events on. */
export function webhookEndpointUrl(origin: string, integrationId: string): string {
  return `${origin}/integrations/webhook/${integrationId}`;
}

/** The Bot Connector messaging endpoint every `teams` integration shares. */
export function teamsMessagingEndpointUrl(origin: string): string {
  return `${origin}/integrations/teams/messages`;
}

/** The app-package endpoint answered with an error; the caller words it. */
export class TeamsAppPackageError extends Error {
  readonly status: number;

  constructor(status: number) {
    super(`Teams app package download failed: HTTP ${status}`);
    this.name = "TeamsAppPackageError";
    this.status = status;
  }
}

/** A Teams app version: three numbers of at most three digits, no leading zeros. */
export const TEAMS_PACKAGE_VERSION = /^(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})$/;

/**
 * Downloads the Teams app package (manifest.json and icons) of a `teams`
 * integration. A blob download, so a raw `fetch` with the auth header.
 * `packageVersion` is the app's version in the manifest; the endpoint uses
 * `1.0.0` when it is left out.
 *
 * @throws TeamsAppPackageError when the endpoint answers with an error
 */
export async function downloadTeamsAppPackage(id: string, version: number, packageVersion?: string): Promise<void> {
  const query = packageVersion ? `&packageVersion=${encodeURIComponent(packageVersion)}` : "";
  const url = `${api.getBaseUrl()}/channelstore/teams/${seg(id)}/app-package?version=${version}${query}`;
  const res = await fetch(url, { headers: api.getAuthHeader() });
  if (!res.ok) {
    throw new TeamsAppPackageError(res.status);
  }
  const blob = await res.blob();
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = `teams-app-${id}.zip`;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(a.href);
}

/**
 * The Interactions Endpoint URL of a Discord application: one per application,
 * shared by its integrations (one per channel).
 */
export function discordInteractionsEndpointUrl(origin: string, applicationId: string): string {
  return `${origin}/integrations/discord/interactions/${seg(applicationId)}`;
}

/** The Webhook Events URL of a Discord application. */
export function discordEventsEndpointUrl(origin: string, applicationId: string): string {
  return `${origin}/integrations/discord/events/${seg(applicationId)}`;
}

/** What registering a Discord integration's slash command did in one server. */
export interface DiscordGuildRegistration {
  guildId: string;
  status: number;
  commandId?: string | null;
  error?: string | null;
}

export interface DiscordCommandRegistration {
  commandName: string;
  guilds: DiscordGuildRegistration[];
}

/**
 * Creates or updates the integration's slash command in each allowed server,
 * one command at a time (never Discord's replace-all PUT). With
 * `expectedVersion`, the backend registers only while that is the current
 * version and answers 409 otherwise, so a version saved after the page's own
 * check cannot be registered from a page showing an older one.
 */
export async function registerDiscordCommands(id: string, expectedVersion?: number): Promise<DiscordCommandRegistration> {
  const query = expectedVersion !== undefined ? `?version=${encodeURIComponent(String(expectedVersion))}` : "";
  return api.post<DiscordCommandRegistration>(`/channelstore/discord/${seg(id)}/commands${query}`, {});
}

/**
 * What a target starts. `AGENT` and `GROUP` have their own editors; any other
 * value (a newer backend's) is shown as it is and saved back unchanged.
 */
/** `BACKLOG` (watch only): one task per item in the backlog of the group `targetId`. */
export type KnownTargetType = "AGENT" | "GROUP" | "BACKLOG";
export type TargetType = KnownTargetType | (string & {});

/**
 * Observe mode configuration — controls when a passive observer target
 * should respond. Schema-ready (backend deferred).
 */
export interface ObserveConfig {
  triggerKeywords: string[];
  triggerMimeTypes: string[];
  cooldownSeconds: number;
  maxDailyResponses: number;
  maxCostPerDay: number;
}

export const DEFAULT_OBSERVE_CONFIG: ObserveConfig = {
  triggerKeywords: [],
  triggerMimeTypes: [],
  cooldownSeconds: 60,
  maxDailyResponses: 50,
  maxCostPerDay: 5.0,
};

/**
 * The email approval gate of an email target, in strictness order: `none` (the
 * agent's own toolApprovals only), `actions` (every tool call not in
 * `readOnlyTools` waits for approval), `firstContact` (as actions, and a
 * sender's first mail waits before the agent runs), `everyTurn` (every mail
 * waits before the agent runs). Email AGENT targets only.
 */
export const APPROVAL_POLICIES = ["none", "actions", "firstContact", "everyTurn"] as const;
export type ApprovalPolicy = (typeof APPROVAL_POLICIES)[number];

/** What the Manager preselects for a new email target. */
export const DEFAULT_EMAIL_APPROVAL_POLICY: ApprovalPolicy = "actions";

export interface ChannelTarget {
  name: string;
  triggers: string[];
  type: TargetType;
  targetId: string;
  observeMode: boolean;
  observeConfig: ObserveConfig | null;
  /** Email only: handles that address this target as `@handle` in the sender's own text. */
  mentions?: string[];
  /** Email only: aliases or plus-addresses of the mailbox that address this target in To or Cc. */
  addresses?: string[];
  /** Email only: sender patterns; when set, only matching authenticated senders reach this target. */
  allowedSenders?: string[];
  /** Email only: names of other AGENT targets this target's agent may consult when a mail names them. */
  consultable?: string[];
  /** Email AGENT targets only; absent means `none`. */
  approvalPolicy?: ApprovalPolicy;
  /** Email only: tool-approval patterns a mail turn may call without the email gate. */
  readOnlyTools?: string[];
  /** Email only: what a sender is told when an approver rejects a held mail. */
  rejectedReply?: string;
  /** Email AGENT targets only: this target's agent gets `sendMail` (send-out to third parties). */
  sendOutTarget?: boolean;
}

/**
 * The target without the email approval fields — what a GROUP target, or a
 * target of another channel type, must be saved as (the backend refuses them).
 */
export function withoutEmailApproval(target: ChannelTarget): ChannelTarget {
  const copy: ChannelTarget = { ...target };
  delete copy.approvalPolicy;
  delete copy.readOnlyTools;
  delete copy.rejectedReply;
  delete copy.sendOutTarget;
  return copy;
}

/** `drop` (the default) or `review`: what happens to a mail refused for a reviewable reason. */
export type EmailRefusalAction = "drop" | "review";

/** `emailControl.smime.sign`: on (the default), required, or off. */
export type EmailSmimeSign = true | false | "required";

/**
 * Which replies of a conversation-mode email integration wait for review before
 * they are sent: `never` (the default), `always`, `firstContact` (the reply to
 * a sender's first mail to the target), `external` (a reply whose recipient is
 * outside `internalDomains`; with none, every reply).
 */
export const REPLY_REVIEW_MODES = ["never", "always", "firstContact", "external"] as const;
export type ReplyReviewMode = (typeof REPLY_REVIEW_MODES)[number];

/**
 * The typed settings of an email integration that the flat `platformConfig`
 * cannot hold. Email integrations only — the backend refuses it on any other
 * channel type. Sections later phases add are kept as they are (round-tripped).
 */
export interface EmailControl {
  smime?: {
    sign?: EmailSmimeSign;
    /** Name of an `SMIME_SIGNING` connection. */
    connection?: string;
  };
  /** Sender roles, first match wins; carried through every save. */
  senderRoles?: EmailSenderRole[];
  /** What each role may do; carried through every save. */
  rolePolicies?: Record<string, EmailRolePolicy>;
  /** Which replies wait for review before they are sent (conversation mode only). */
  replyReview?: ReplyReviewMode;
  /** Send-out to third parties (email plan v3 §10); absent: off. */
  sendOut?: EmailSendOutSettings;
  /** Domains whose addresses count as internal: for `replyReview: external` and for send-out approval. */
  internalDomains?: string[];
  /** What happens to a mail refused for a reviewable reason (email channel v3 section 7). */
  onRefused?: { notAllowlisted?: EmailRefusalAction; unauthenticated?: EmailRefusalAction; notAddressed?: EmailRefusalAction };
  review?: { expiry?: string; maxHeldPerDay?: number; maxHeldPerSenderDomainPerDay?: number; reviewers?: string[] };
  [section: string]: unknown;
}

/** `contoso.com` or `*.contoso.com`, as `emailControl.internalDomains` takes them. */
const INTERNAL_DOMAIN = /^(\*\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/;

export function isInternalDomainPattern(value: string): boolean {
  const v = value.trim().toLowerCase();
  // A numeric top-level label (192.0.2.1) is an IP address, which no mail recipient matches.
  // The backend's AddressNormalizer allows 253 characters, without the optional "*." prefix.
  const host = v.startsWith("*.") ? v.slice(2) : v;
  return INTERNAL_DOMAIN.test(v) && !/\.\d+$/.test(v) && host.length <= 253;
}

export interface ChannelIntegrationConfiguration {
  name: string;
  channelType: string;
  platformConfig: Record<string, string>;
  /** Email integrations only; absent means every default. */
  emailControl?: EmailControl | null;
  /** `watch` integrations only: the feeds and how they are delivered. */
  watch?: WatchSettings;
  targets: ChannelTarget[];
  defaultTargetName: string;
}

export type ChannelDescriptor = AgentDescriptor;

// ─── CRUD ───────────────────────────────────────────────────────

export function getChannelDescriptors(
  limit = 20,
  index = 0,
  filter = "",
): Promise<ChannelDescriptor[]> {
  const params = new URLSearchParams({
    limit: String(limit),
    index: String(index),
  });
  if (filter) params.set("filter", filter);
  return api.get<ChannelDescriptor[]>(
    `/channelstore/channels/descriptors?${params.toString()}`,
  );
}

/** The channel's current (newest) version — `GET /channelstore/channels/{id}/currentversion`. */
export function getChannelCurrentVersion(id: string): Promise<number> {
  return api.get<number>(`/channelstore/channels/${seg(id)}/currentversion`);
}

export function getChannel(
  id: string,
  version?: number,
): Promise<ChannelIntegrationConfiguration> {
  const suffix = version !== undefined ? `?version=${version}` : "";
  return api.get<ChannelIntegrationConfiguration>(
    `/channelstore/channels/${seg(id)}${suffix}`,
  );
}

/** The current (latest) version of a channel integration. */
/**
 * The response header a channel-integration save carries advice in. The save
 * succeeded (201 / 200); the value is a comma-separated list of stable codes,
 * absent when there are none — e.g. `email.open-trigger`,
 * `email.tools-without-approvals`.
 */
export const CHANNEL_WARNINGS_HEADER = "X-Eddi-Warnings";

/** The codes in an `X-Eddi-Warnings` value: trimmed, blanks and repeats dropped. */
export function parseChannelWarnings(value: string | null | undefined): string[] {
  if (!value) return [];
  const codes: string[] = [];
  for (const raw of value.split(",")) {
    const code = raw.trim();
    if (code && !codes.includes(code)) codes.push(code);
  }
  return codes;
}

/** What a channel save answers: where the new version lives, and any save-time warnings. */
export interface ChannelSaveResult {
  location: string;
  warnings: string[];
}

function toSaveResult(response: {
  data: { location?: string } | undefined;
  headers: Headers;
}): ChannelSaveResult {
  return {
    location: response.data?.location ?? "",
    warnings: parseChannelWarnings(response.headers.get(CHANNEL_WARNINGS_HEADER)),
  };
}

export async function createChannel(
  config: ChannelIntegrationConfiguration,
): Promise<ChannelSaveResult> {
  return toSaveResult(
    await api.postWithResponse<{ location?: string } | undefined>("/channelstore/channels", config),
  );
}

/**
 * Saves a whole integration. `confirmOpen` confirms that the save empties a
 * non-empty email sender allowlist, which opens the integration to every sender:
 * the backend refuses such a save without it.
 */
export async function updateChannel(
  id: string,
  version: number,
  config: ChannelIntegrationConfiguration,
  confirmOpen = false,
): Promise<ChannelSaveResult> {
  const params = new URLSearchParams({ version: String(version) });
  if (confirmOpen) params.set("confirmOpen", "true");
  return toSaveResult(
    await api.putWithResponse<{ location?: string } | undefined>(
      `/channelstore/channels/${seg(id)}?${params}`,
      config,
    ),
  );
}

export function deleteChannel(
  id: string,
  version: number,
  permanent = true,
): Promise<void> {
  const params = new URLSearchParams({
    version: String(version),
    permanent: String(permanent),
  });
  return api.delete(`/channelstore/channels/${seg(id)}?${params}`);
}

export function duplicateChannel(
  id: string,
  version: number,
): Promise<{ location: string }> {
  return api.post<{ location: string }>(
    `/channelstore/channels/${seg(id)}?version=${version}`,
  );
}

// ─── Email sender lists ─────────────────────────────────────────

/** An email integration's sender lists, as of one version. */
export interface EmailSenderLists {
  version: number;
  allow: string[];
  block: string[];
}

/** Entries for one direction of a sender-list change. */
export interface EmailSenderEntries {
  allow?: string[];
  block?: string[];
}

/** The body of `POST /channelstore/channels/{id}/email-senders`. */
export interface EmailSenderChange {
  /** The version the lists were read from; another current version is a 409. */
  expectedVersion: number;
  add?: EmailSenderEntries;
  remove?: EmailSenderEntries;
  /** Why — recorded in the audit ledger. */
  reason?: string;
  /** Required to remove the last allowlist entry, which allows every sender. */
  confirmOpen?: boolean;
}

/** What a sender-list change answers. Entries are `allow:<entry>` / `block:<entry>`. */
export interface EmailSenderChangeResult {
  previousVersion: number;
  version: number;
  changed: boolean;
  allow: string[];
  block: string[];
  added: string[];
  removed: string[];
  unchanged: string[];
  warnings: string[];
}

/** The current sender lists of an email integration. */
export function getEmailSenders(id: string): Promise<EmailSenderLists> {
  return api.get<EmailSenderLists>(`/channelstore/channels/${seg(id)}/email-senders`);
}

/**
 * Adds and removes sender-list entries without rewriting the integration: the
 * backend stores a new version, exactly as a save would. A stale
 * `expectedVersion` is refused with 409 and the current lists in the error body.
 */
export function updateEmailSenders(id: string, change: EmailSenderChange): Promise<EmailSenderChangeResult> {
  return api.post<EmailSenderChangeResult>(`/channelstore/channels/${seg(id)}/email-senders`, change);
}

// ─── Email self-test ────────────────────────────────────────────

export type EmailSelfTestStatus = "waiting" | "done" | "expired" | "send_failed";
export type EmailSelfTestLevel = "ok" | "warning" | "problem" | "inconclusive";

export interface EmailSelfTestFinding {
  /** Stable, e.g. `dkim.unaligned`, `smime.verified`, `dmarc.absent`. */
  code: string;
  level: EmailSelfTestLevel;
  /** The finding in plain English, with what to do. */
  text: string;
}

export interface EmailSelfTestResult {
  status: EmailSelfTestStatus;
  /** Only in the answer that started the test. */
  token?: string;
  expiresAt?: string;
  signed?: boolean;
  checks?: Record<string, unknown>;
  findings?: EmailSelfTestFinding[];
}

/**
 * Starts the sending-health self-test: one mail from the integration to its
 * own address, through its SMTP relay. 429 when five ran in the last hour.
 */
export function startEmailSelfTest(id: string): Promise<EmailSelfTestResult> {
  return api.post<EmailSelfTestResult>(`/channelstore/channels/${seg(id)}/email-self-test`);
}

/** Where a self-test stands, once its mail was (or was not) read back. */
export function getEmailSelfTest(id: string, token: string): Promise<EmailSelfTestResult> {
  return api.get<EmailSelfTestResult>(`/channelstore/channels/${seg(id)}/email-self-test/${seg(token)}`);
}

// ─── Email sender roles ─────────────────────────────────────────

/** One role and the authenticated senders it is given to (first match wins). */
export interface EmailSenderRole {
  role: string;
  senders: string[];
}

/** What a role may do. Every field narrows; an absent one inherits. */
export interface EmailRolePolicy {
  /** Target names, or `["*"]` / absent for all of them. */
  targets?: string[];
  /** The only tool names the role's turns may call; absent for no restriction. */
  tools?: string[];
  /** The email approval gate the role asks for at least; the stricter of it and the target's applies. */
  approvalPolicy?: string;
  /** Whether the role's mail may have a send-out target mail a third party; never for `anonymous`. */
  sendOut?: boolean;
  /** At most the integration's `maxTurnsPerSenderPerDay`; absent inherits it. */
  maxTurnsPerSenderPerDay?: number;
}

// ─── Email send-out ──────────────────────────────────────────────

/** `emailControl.sendOut` (email plan v3 §10.2). Every field but `outboundRecipients` has a default. */
export interface EmailSendOutSettings {
  enabled?: boolean;
  /** The only addresses a send-out agent may mail: user@domain, *@domain, *@*.domain. */
  outboundRecipients?: string[];
  /** Fixed at `every`. */
  approveExternal?: "every";
  approveInternal?: "every" | "new" | "never";
  maxPerDay?: number;
  copyRequester?: boolean;
  allowReplies?: boolean;
  /** ISO-8601 duration, at most P90D. */
  replyWindow?: string;
}

/** An email integration's send-out settings, as of one version. */
export interface EmailSendOutView {
  version: number;
  sendOut: EmailSendOutSettings | null;
  internalDomains: string[];
}

/** The body of `PUT /channelstore/channels/{id}/email-send-out`: replaces both; the roles are kept. */
export interface EmailSendOutChange {
  expectedVersion: number;
  sendOut: EmailSendOutSettings | null;
  internalDomains: string[] | null;
  reason?: string;
}

/** What a send-out change answers. */
export interface EmailSendOutChangeResult {
  previousVersion: number;
  version: number;
  changed: boolean;
  sendOut: EmailSendOutSettings | null;
  internalDomains: string[];
  changes: string[];
  warnings: string[];
}

/** The current send-out settings of an email integration. */
export function getEmailSendOut(id: string): Promise<EmailSendOutView> {
  return api.get<EmailSendOutView>(`/channelstore/channels/${seg(id)}/email-send-out`);
}

/**
 * Replaces the send-out settings without rewriting the integration: a new
 * version, audited. A stale `expectedVersion` is refused with 409.
 */
export function updateEmailSendOut(id: string, change: EmailSendOutChange): Promise<EmailSendOutChangeResult> {
  return api.put<EmailSendOutChangeResult>(`/channelstore/channels/${seg(id)}/email-send-out`, change);
}

/**
 * One sentence of an email integration's policy summary. `code` is stable and
 * names an i18n key (`mailControl.policy.statement.<code>`); `params` are the
 * names it mentions (role, target, tool names — never translated) or a number
 * `n`; `text` is the English sentence, the fallback.
 */
export interface EmailPolicyStatement {
  code: string;
  params: Record<string, string | number | string[]>;
  text: string;
}

/** A target's approval gate as the runtime reads it; `approvalPolicy` is absent for a GROUP target. */
export interface EmailPolicyTarget {
  name: string;
  type?: "AGENT" | "GROUP";
  approvalPolicy?: "none" | "actions" | "firstContact" | "everyTurn";
  readOnlyTools: string[];
  allowedSenders: string[];
  sendOutTarget: boolean;
  defaultTarget: boolean;
}

/** `GET /channelstore/channels/{id}/email-policy`: derived from one version, never stored. */
export interface EmailPolicyView {
  version: number;
  mode: "trigger" | "conversation" | null;
  emailControl: Record<string, unknown> | null;
  effective: {
    requireAuthentication: boolean;
    senderAllowlist: string[];
    senderBlocklist: string[];
    notAllowlisted: "review" | "drop";
    unauthenticated: "review" | "drop" | "anonymous";
    rolesActive: boolean;
    replyReview: string;
    sendOut: {
      enabled: boolean;
      outboundRecipients: string[];
      approveInternal: string;
      maxPerDay: number;
      copyRequester: boolean;
      allowReplies: boolean;
      replyWindow: string;
      internalDomains: string[];
      reachable: boolean;
    };
  };
  targets: EmailPolicyTarget[];
  summary: { text: string; statements: EmailPolicyStatement[] };
}

/** The policy of an email integration's current version, in plain words. */
export function getEmailPolicy(id: string): Promise<EmailPolicyView> {
  return api.get<EmailPolicyView>(`/channelstore/channels/${seg(id)}/email-policy`);
}

/** An email integration's sender roles, as of one version. */
export interface EmailSenderRoles {
  version: number;
  senderRoles: EmailSenderRole[];
  rolePolicies: Record<string, EmailRolePolicy>;
}

/** The body of `PUT /channelstore/channels/{id}/email-roles`: replaces both, as a whole. */
export interface EmailRolesChange {
  expectedVersion: number;
  senderRoles: EmailSenderRole[];
  rolePolicies: Record<string, EmailRolePolicy>;
  reason?: string;
}

/** What a sender-role change answers. */
export interface EmailRolesChangeResult {
  previousVersion: number;
  version: number;
  changed: boolean;
  senderRoles: EmailSenderRole[];
  rolePolicies: Record<string, EmailRolePolicy>;
  changes: string[];
  warnings: string[];
}

/** The current sender roles of an email integration. */
export function getEmailRoles(id: string): Promise<EmailSenderRoles> {
  return api.get<EmailSenderRoles>(`/channelstore/channels/${seg(id)}/email-roles`);
}

/**
 * Replaces the sender roles without rewriting the integration: a new version,
 * audited. A stale `expectedVersion` is refused with 409.
 */
export function updateEmailRoles(id: string, change: EmailRolesChange): Promise<EmailRolesChangeResult> {
  return api.put<EmailRolesChangeResult>(`/channelstore/channels/${seg(id)}/email-roles`, change);
}

// ─── Held mail (email channel v3 §7) ────────────────────────────

/** A mail held for review instead of dropped. No content: open a preview for that. */
export interface HeldEmailItem {
  rowId: string;
  integrationId: string;
  sender: string | null;
  authVerdict: string | null;
  /** `not_allowlisted`, `unauthenticated`. */
  heldFor: string[];
  heldAt: string;
  expiresAt: string | null;
  /** Only for an aligned DKIM pass: a forged From may not be allowed. */
  runAndAllowOffered: boolean;
  /** A release runs anonymously, with read-only tools only, and sends no mail. */
  runsAnonymously: boolean;
}

export interface HeldEmailQueue {
  integrationId: string;
  integrationName: string | null;
  items: HeldEmailItem[];
  truncated: boolean;
}

/** A live preview, re-read from the mailbox; never stored. */
export interface HeldEmailPreview {
  item: HeldEmailItem;
  fromName: string | null;
  subject: string | null;
  text: string;
  textTruncated: boolean;
  attachments: string[];
}

export type HeldEmailDecision = "discard" | "runOnce" | "runAndAllow";

export interface HeldEmailDecisionResult {
  rowId: string;
  decision: HeldEmailDecision;
  state: string;
  allowlistVersion: number | null;
  warnings: string[];
}

/**
 * The held mail of every email integration the caller may review — the queues
 * that hold any. An `eddi-approver`, the default reviewer, cannot list the
 * integrations themselves, so the approvals page reads this.
 */
export function getAllHeldEmail(limit = 50): Promise<HeldEmailQueue[]> {
  return api.get<HeldEmailQueue[]>(`/channelstore/channels/email-held?limit=${limit}`);
}
export function getHeldEmail(id: string, limit = 50): Promise<HeldEmailQueue> {
  return api.get<HeldEmailQueue>(`/channelstore/channels/${seg(id)}/email-held?limit=${limit}`);
}

export function getHeldEmailPreview(id: string, rowId: string): Promise<HeldEmailPreview> {
  return api.get<HeldEmailPreview>(`/channelstore/channels/${seg(id)}/email-held/${seg(rowId)}`);
}

export function decideHeldEmail(
  id: string,
  rowId: string,
  decision: HeldEmailDecision,
  note?: string,
): Promise<HeldEmailDecisionResult> {
  return api.post<HeldEmailDecisionResult>(`/channelstore/channels/${seg(id)}/email-held/${seg(rowId)}/decision`, {
    decision,
    note: note?.trim() || undefined,
  });
}

// ─── Helpers ────────────────────────────────────────────────────

/**
 * Parse both eddi:// resource URIs and plain Location header paths.
 *
 * Accepted formats:
 *   - `eddi://ai.labs.channel/channelstore/channels/ID?version=VERSION`
 *   - `/channelstore/channels/ID?version=VERSION`
 */
export function parseChannelResourceUri(resource: string): {
  id: string;
  version: number;
} {
  const normalised = resource.startsWith("eddi://")
    ? resource.replace("eddi://", "http://")
    : resource;
  const url = new URL(normalised, "http://dummy");
  const parts = url.pathname.split("/").filter(Boolean);
  const id = parts[parts.length - 1] ?? resource;
  const parsedVersion = parseInt(url.searchParams.get("version") || "1", 10);
  const version = isNaN(parsedVersion) ? 1 : parsedVersion;
  return { id, version };
}

/** Enriched descriptor with config-level data */
export type EnrichedChannelDescriptor = ChannelDescriptor & {
  id: string;
  version: number;
  channelType: string;
  targetCount: number;
  channelId?: string;
};

/**
 * Fetch channel descriptors and enrich them with data from full configs.
 * Deduplicates by ID (keeps latest version), then batch-fetches configs.
 */
export async function getEnrichedChannelDescriptors(
  limit = 20,
  index = 0,
  filter = "",
): Promise<EnrichedChannelDescriptor[]> {
  return enrichChannelDescriptors(await getChannelDescriptors(limit, index, filter));
}

const ALL_PAGE_SIZE = 100;
/** A stop for a server that never ends its pages; far past any picker. */
const ALL_MAX_PAGES = 100;
/** Configs read at once while enriching every integration. */
const ENRICH_BATCH = 20;

/**
 * Every integration the caller may list, for a picker that must be able to
 * reach all of them. Pages end at an empty page or one that repeats what was
 * already read.
 */
export async function getAllEnrichedChannelDescriptors(): Promise<EnrichedChannelDescriptor[]> {
  const all: ChannelDescriptor[] = [];
  const seen = new Set<string>();
  for (let page = 0; page < ALL_MAX_PAGES; page++) {
    const fresh = (await getChannelDescriptors(ALL_PAGE_SIZE, page)).filter((d) => !seen.has(d.resource));
    if (fresh.length === 0) break;
    for (const d of fresh) seen.add(d.resource);
    all.push(...fresh);
  }
  const enriched: EnrichedChannelDescriptor[] = [];
  for (let from = 0; from < all.length; from += ENRICH_BATCH) {
    enriched.push(...(await enrichChannelDescriptors(all.slice(from, from + ENRICH_BATCH))));
  }
  // A version listed on two pages was enriched once per batch: keep the latest.
  const latest = new Map<string, EnrichedChannelDescriptor>();
  for (const d of enriched) {
    const known = latest.get(d.id);
    if (!known || d.version > known.version) latest.set(d.id, d);
  }
  return [...latest.values()];
}

async function enrichChannelDescriptors(descriptors: ChannelDescriptor[]): Promise<EnrichedChannelDescriptor[]> {
  // Deduplicate by ID (keep latest version)
  const grouped = new Map<
    string,
    ChannelDescriptor & { id: string; version: number }
  >();
  for (const d of descriptors) {
    const { id, version } = parseChannelResourceUri(d.resource);
    const existing = grouped.get(id);
    if (!existing || version > existing.version) {
      grouped.set(id, { ...d, id, version });
    }
  }

  // Enrich with config data
  return Promise.all(
    Array.from(grouped.values())
      .sort((a, b) => b.lastModifiedOn - a.lastModifiedOn)
      .map(async (d) => {
        try {
          const config = await getChannel(d.id, d.version);
          return {
            ...d,
            name: config.name || d.name,
            channelType: config.channelType,
            targetCount: config.targets?.length ?? 0,
            channelId: config.platformConfig?.channelId,
          };
        } catch {
          return { ...d, channelType: "unknown", targetCount: 0 };
        }
      }),
  );
}

/**
 * Create an empty default target. An email target starts on the
 * `actions` approval policy: mail is untrusted input, so its tool calls wait
 * for approval unless the admin chooses otherwise.
 */
export function createDefaultTarget(agentId = "", email = false): ChannelTarget {
  return {
    name: "default",
    type: "AGENT",
    targetId: agentId,
    triggers: [],
    observeMode: false,
    observeConfig: null,
    ...(email ? { approvalPolicy: DEFAULT_EMAIL_APPROVAL_POLICY } : {}),
  };
}
