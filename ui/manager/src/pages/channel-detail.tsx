import { useState, useEffect, useCallback, useRef, useId } from "react";
import { isolateReferences } from "@eddi/app-kit/components/shared/isolate-references";
import { isImeComposing } from "@eddi/app-kit/lib/ime";
import { useParams, useSearchParams, useNavigate } from "react-router-dom";
import { toast } from "sonner";
import {
  downloadTeamsAppPackage,
  TEAMS_PACKAGE_VERSION,
  TeamsAppPackageError,
  getChannelCurrentVersion,
  parseChannelResourceUri,
  teamsMessagingEndpointUrl,
  webhookEndpointUrl,
} from "@/lib/api/channels";
import { SlackWorkspaceField } from "@/components/channels/slack-settings";
import { DiscordPlatformFields, DiscordSetup } from "@/components/channels/discord-settings";
import { ChangeHistoryPanel } from "@/components/changes/change-history-panel";
import { useResolvedVersion } from "@/hooks/use-resolved-version";
import { TeamsPlatformFields } from "@/components/channels/teams-settings";
import { getErrorMessage } from "@eddi/app-kit/lib/api-client";
import { useTranslation } from "react-i18next";
import { ErrorState } from "@/components/shared/error-state";
import { RefetchErrorNotice } from "@/components/shared/refetch-error-notice";
import {
  Cable, Save, Trash2, ArrowLeft, Plus, X, Copy, Check,
  Bot, Users, ListTodo, ChevronDown, ChevronUp, Hash,
  ExternalLink, Star, AlertTriangle, ShieldCheck, Inbox,
} from "lucide-react";
import { Button } from "@eddi/ui";
import { Input } from "@eddi/app-kit/components/ui/input";
import { Badge } from "@eddi/ui";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { SecretKeyPicker } from "@eddi/app-kit/components/shared/secret-key-picker";
import { plaintextSecretFields, redactPlaintextSecrets } from "@/lib/channel-secrets";
import { AgentPicker } from "@eddi/app-kit/components/shared/agent-picker";
import { useEnrichedGroupDescriptors } from "@eddi/app-kit/hooks/use-groups";
import { allowNextNavigation, useUnsavedChangesGuard } from "@eddi/app-kit/hooks/use-unsaved-changes-guard";
import { useChannel, useChannelCurrentVersion, useUpdateChannel, useDeleteChannel, useChannelDescriptors } from "@/hooks/use-channels";
import { accessForDetail } from "@/lib/access";
import { useSpaces } from "@/hooks/use-spaces";
import { useHasRole } from "@eddi/app-kit/hooks/use-auth";
import { WebhookPlatformFields, WebhookSigningInstructions } from "@/components/channels/webhook-settings";
import { webhookDeliveryProblems, webhookDeliveryProblemText } from "@/lib/webhook-channel";
import { WatchSettingsFields } from "@/components/channels/watch-settings";
import { WatchStatusPanel } from "@/components/channels/watch-status";
import { WatchItemsPanel } from "@/components/channels/watch-items";
import { WatchBacklogAccept } from "@/components/channels/watch-backlog-accept";
import { backlogProblems, newWatchSettings, watchProblems } from "@/lib/watch-channel";
import { watchProblemText } from "@/lib/watch-problem-text";
import { EmailPlatformFields, EmailSecurityNotes, EmailTargetRules } from "@/components/channels/email-settings";
import { EmailMailLog } from "@/components/channels/email-mail-log";
import { MailControlTab } from "@/components/channels/mail-control/mail-control-tab";
import { EmailApprovalFields } from "@/components/channels/email-approval-fields";
import {
  EMAIL_TARGET_RULE_FIELDS,
  emailConfigProblems,
  emailControlProblems,
  emailRelayHost,
  emailTransport,
  emailMode,
  emailTargetProblems,
  withEmailFixedKeys,
  withoutEmailTargetRules,
} from "@/lib/email-channel";
import { EmailReplyReviewSection } from "@/components/channels/email-reply-review";
import { EmailHeldMailFields } from "@/components/channels/email-held-settings";
import { platformConfigForType, adoptStoredVersion, adoptionConflicts, carriedBaseKeys, emptiesSenderAllowlist } from "@/lib/channel-platform-config";
import { approvalConflictList, channelErrorMessage, emailControlProblemMessage, emailProblemMessage, isSlackWorkspaceNeeded, toastChannelWarnings } from "@/lib/email-channel-messages";
import { EmailSelfTestPanel } from "@/components/channels/email-self-test";
import {
  CHANNEL_TYPES, DEFAULT_EMAIL_APPROVAL_POLICY, withoutEmailApproval,
  type ChannelIntegrationConfiguration, type ChannelTarget,
} from "@/lib/api/channels";

// NOTE: ObserveConfigForm removed — backend defers observeMode implementation
// (RestChannelIntegrationStore rejects observeMode=true). Re-add when backend
// ships observe mode support. See git history for the full component.

/* ─── Target Card ─────────────────────────────────────────────── */

let targetKeySeq = 0;
/** A React key for a target card, unique for the page's lifetime. */
function nextTargetKey(): string {
  targetKeySeq += 1;
  return `target-${targetKeySeq}`;
}

/**
 * Keys for the cards of a re-seeded draft: a target already on screen keeps its
 * key, and with it its card's local state (a half-typed trigger, collapsed or
 * not).
 */
function keysFor(shown: ChannelTarget[], keys: string[], next: ChannelTarget[]): string[] {
  const free = new Set(shown.map((_, i) => i));
  const claim = (matches: (target: ChannelTarget) => boolean) => {
    const found = [...free].find((i) => matches(shown[i]!));
    if (found === undefined) return undefined;
    free.delete(found);
    return keys[found];
  };
  const exact = next.map((target) => claim((other) => JSON.stringify(other) === JSON.stringify(target)));
  return next.map((target, i) => exact[i] ?? claim((other) => !!target.name && other.name === target.name) ?? nextTargetKey());
}

function TargetCard({
  target, index, isDefault, onUpdate, onRemove, onSetDefault, eventTriggers = false, mailTriggers = false, feedTriggers = false,
}: {
  target: ChannelTarget; index: number; isDefault: boolean;
  onUpdate: (t: ChannelTarget) => void; onRemove: () => void; onSetDefault: () => void;
  /** Webhook integrations route by event type: triggers are event types, not "keyword:" prefixes. */
  eventTriggers?: boolean;
  /** Email integrations route by the recipient's plus-tag or a word of the subject. */
  mailTriggers?: boolean;
  /** Source watches route like webhooks, by the event type of a delivery. */
  feedTriggers?: boolean;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const [triggerInput, setTriggerInput] = useState("");
  /** Why the last Add did nothing — it used to refuse "help" without a word. */
  const [triggerNote, setTriggerNote] = useState<"reserved" | "duplicate" | null>(null);
  const [expanded, setExpanded] = useState(true);

  const addTrigger = () => {
    const tr = triggerInput.trim().toLowerCase();
    if (!tr) return;
    if (tr === "help") {
      setTriggerNote("reserved");
      return;
    }
    if (target.triggers.includes(tr)) {
      setTriggerNote("duplicate");
      return;
    }
    setTriggerNote(null);
    onUpdate({ ...target, triggers: [...target.triggers, tr] });
    setTriggerInput("");
  };

  return (
    <div data-testid={`target-card-${index}`} className="rounded-xl border border-border/50 bg-card overflow-hidden">
      {/* A button, not a clickable div: the card could not be opened from the keyboard. */}
      <button
        type="button"
        className="flex w-full items-center gap-3 px-4 py-3 bg-muted/30 cursor-pointer text-start"
        onClick={() => setExpanded(!expanded)}
        data-testid={`target-header-${index}`}
        aria-expanded={expanded}
        aria-controls={`${uid}-target-content`}
      >
        <div className={`flex h-8 w-8 shrink-0 items-center justify-center rounded-lg ${target.type === "GROUP" ? "bg-secondary text-secondary-foreground ring-1 ring-border" : "bg-primary/10 text-primary"}`}>
          {target.type === "BACKLOG" ? <ListTodo className="h-4 w-4" /> : target.type === "GROUP" ? <Users className="h-4 w-4" /> : <Bot className="h-4 w-4" />}
        </div>
        <div className="flex-1 min-w-0">
          <span className="font-medium text-sm truncate">{target.name || t("channelDetail.targetFallback", { number: index + 1, defaultValue: "Target {{number}}" })}</span>
        </div>
        <div className="flex items-center gap-1.5">
          {isDefault && <Badge className="text-xs bg-primary/10 text-primary border-primary/20">{t("channelDetail.isDefault", "default")}</Badge>}

          {target.triggers.length > 0 && <Badge variant="secondary" className="text-xs">{t("channelDetail.triggerCount", { count: target.triggers.length, defaultValue: "{{count}} triggers" })}</Badge>}
          {expanded ? <ChevronUp className="h-4 w-4 text-muted-foreground" aria-hidden="true" /> : <ChevronDown className="h-4 w-4 text-muted-foreground" aria-hidden="true" />}
        </div>
      </button>

      {expanded && (
        <div id={`${uid}-target-content`} className="p-4 space-y-4 border-t border-border/30">
          <div className="grid grid-cols-2 gap-3">
            <div className="space-y-1">
              <label htmlFor={`${uid}-name`} className="text-xs font-medium">{t("channelDetail.targetName", "Name")}</label>
              <Input id={`${uid}-name`} data-testid={`target-name-${index}`} className="h-8 text-sm" value={target.name} onChange={(e) => onUpdate({ ...target, name: e.target.value })} placeholder="e.g. support" />
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-type`} className="text-xs font-medium">{t("channelDetail.targetType", "Type")}</label>
              <select
                id={`${uid}-type`}
                data-testid={`target-type-${index}`}
                className="flex h-8 w-full rounded-lg border border-border bg-background px-2 text-sm"
                value={target.type}
                onChange={(e) => {
                  // The id space is per-type: an agent id is not a group id, so
                  // carrying one across the switch leaves the target pointing at
                  // something that does not exist under the new type.
                  const type = e.target.value;
                  // GROUP and BACKLOG both name a group, so the id survives that switch.
                  const isGroupId = (v: string) => v === "GROUP" || v === "BACKLOG";
                  const keepId = type === target.type || (isGroupId(type) && isGroupId(target.type));
                  const switched = { ...target, type, targetId: keepId ? target.targetId : "" };
                  // A GROUP target cannot carry the email approval gate (the backend
                  // refuses it); an agent target of an email integration starts on actions.
                  onUpdate(type === "GROUP" || type === "BACKLOG"
                    ? withoutEmailApproval(switched)
                    : mailTriggers && type !== target.type ? { ...switched, approvalPolicy: DEFAULT_EMAIL_APPROVAL_POLICY } : switched);
                }}
              >
                <option value="AGENT">{t("channelDetail.typeAgent", "Agent")}</option>
                <option value="GROUP">{t("channelDetail.typeGroup", "Agent team")}</option>
                {(feedTriggers || target.type === "BACKLOG") && <option value="BACKLOG">{t("channelDetail.typeBacklog", "Team backlog")}</option>}
                {!["AGENT", "GROUP", "BACKLOG"].includes(target.type) && <option value={target.type}>{target.type}</option>}
              </select>
            </div>
          </div>

          <div className="space-y-1">
            <label
              className="text-xs font-medium"
              htmlFor={`target-id-${index}`}
            >
              {target.type === "GROUP" || target.type === "BACKLOG"
                ? t("channelDetail.groupId", "Agent team ID")
                : target.type === "AGENT"
                  ? t("channelDetail.agentId", "Agent ID")
                  : t("channelDetail.targetId", "Target ID")}
            </label>
            {/* Both id spaces are UUIDs the user has no way to know by heart,
                and nothing validated what was typed — a channel could route to
                an id that does not exist and only fail at message time. The
                same pickers the wizards use resolve them by name. */}
            {target.type === "GROUP" || target.type === "BACKLOG" ? (
              <GroupTargetPicker
                id={`target-id-${index}`}
                testId={`target-id-${index}`}
                value={target.targetId}
                onChange={(targetId) => onUpdate({ ...target, targetId })}
              />
            ) : target.type === "AGENT" ? (
              <AgentPicker
                id={`target-id-${index}`}
                value={target.targetId}
                onChange={(targetId) => onUpdate({ ...target, targetId })}
              />
            ) : (
              <Input id={`target-id-${index}`} data-testid={`target-id-${index}`} className="h-8 text-sm font-mono" value={target.targetId ?? ""} onChange={(e) => onUpdate({ ...target, targetId: e.target.value })} />
            )}
          </div>

          <div className="space-y-1">
            <label htmlFor={`${uid}-trigger`} className="text-xs font-medium">{mailTriggers ? t("emailChannel.triggerLabel", "Plus-tags or subject words") : feedTriggers ? t("sourceWatch.triggerLabel", "Event types") : eventTriggers ? t("webhook.triggerLabel", "Event types") : t("channelDetail.triggerKeywords", "Trigger Keywords")}</label>
            <p className="text-xs text-muted-foreground" data-testid={`target-trigger-hint-${index}`}>{mailTriggers ? t("emailChannel.triggerHint", "Mail sent to invoices+urgent@… matches the trigger urgent; so does a subject containing the word. No match goes to the default target.") : feedTriggers ? t("sourceWatch.triggerHint", "Deliveries are routed by type, such as ai.labs.eddi.watch.items or ai.labs.eddi.watch.item.* (prefix). No match goes to the default target.") : eventTriggers ? t("webhook.triggerHint", 'Event types routed to this target — exact, or a prefix ending in "*" (e.g. com.github.*)') : t("channelDetail.triggerHint", 'Users type "keyword: message" to route to this target')}</p>
            <div className="flex gap-1.5 flex-wrap">
              {target.triggers.map((tr) => (
                <Badge key={tr} variant="secondary" className="text-xs gap-1 font-mono">{tr}{eventTriggers || mailTriggers || feedTriggers ? "" : ":"}<button aria-label={t("common.removeItem", { item: tr, defaultValue: "Remove {{item}}" })} onClick={() => onUpdate({ ...target, triggers: target.triggers.filter((x) => x !== tr) })} className="hover:text-destructive"><X className="h-3 w-3" /></button></Badge>
              ))}
            </div>
            <div className="flex gap-1">
              <Input id={`${uid}-trigger`} data-testid={`target-trigger-input-${index}`} className="h-7 text-xs" value={triggerInput} onChange={(e) => { setTriggerInput(e.target.value); setTriggerNote(null); }} placeholder={t("channelDetail.addTrigger", "Add trigger...")} onKeyDown={(e) => { if (isImeComposing(e)) return; if (e.key === "Enter") { e.preventDefault(); addTrigger(); } }} />
              <Button size="sm" variant="outline" className="h-7 text-xs" onClick={addTrigger}>{t("common.add", "Add")}</Button>
            </div>
            {triggerNote && (
              <p className="text-xs text-warn-700 dark:text-warn-300" role="status" data-testid={`target-trigger-note-${index}`}>
                {triggerNote === "reserved"
                  ? t("channelDetail.triggerReserved", "\"help\" is reserved: the bot answers it with the list of targets, so it cannot be a trigger.")
                  : t("channelDetail.triggerDuplicate", "This trigger is already on this target.")}
              </p>
            )}
          </div>

          {mailTriggers && (
            <EmailTargetRules
              target={target}
              index={index}
              onChange={(rules) => onUpdate({ ...withoutEmailTargetRules(target), ...rules })}
            />
          )}

          {mailTriggers && target.type === "AGENT" && (
            <EmailApprovalFields target={target} index={index} onUpdate={onUpdate} />
          )}

          {/* Observe Mode — hidden until backend implements support */}

          <div className="flex items-center gap-2 pt-2 border-t border-border/30">
            {!isDefault && (
              <Button variant="outline" size="sm" className="text-xs gap-1" onClick={onSetDefault}>
                <Star className="h-3 w-3" />{t("channelDetail.setDefault", "Set as Default")}
              </Button>
            )}
            <Button variant="ghost" size="sm" className="text-xs text-destructive hover:text-destructive ms-auto gap-1" onClick={onRemove} data-testid={`remove-target-${index}`}>
              <Trash2 className="h-3 w-3" />{t("channelDetail.removeTarget", "Remove")}
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}

/**
 * Choose a group by name.
 *
 * A plain `<select>` rather than the combobox `AgentPicker` is: a deployment
 * has far fewer groups than agents, and the descriptor list already carries
 * their names. A group id already saved but no longer in the list is kept as
 * its own option, so opening an old channel never silently repoints it.
 */
function GroupTargetPicker({
  id,
  testId,
  value,
  onChange,
}: {
  id: string;
  testId: string;
  value: string;
  onChange: (value: string) => void;
}) {
  const { t } = useTranslation();
  const { data: groups, isLoading } = useEnrichedGroupDescriptors(100);
  const known = (groups ?? []).some((g) => g.id === value);

  return (
    <select
      id={id}
      data-testid={testId}
      className="flex h-8 w-full rounded-lg border border-border bg-background px-2 text-sm"
      value={value}
      onChange={(e) => onChange(e.target.value)}
    >
      <option value="">
        {isLoading
          ? t("common.loading", "Loading…")
          : t("channelDetail.selectGroup", "Select an agent team…")}
      </option>
      {value && !known && (
        // The group this channel already points at, which the list does not
        // carry — deleted, or past the first hundred. Dropping it would rewrite
        // the target the moment someone opened the page.
        <option value={value}>
          {t("channelDetail.unknownGroup", "{{id}} (not found)", { id: value })}
        </option>
      )}
      {(groups ?? []).map((group) => (
        <option key={group.id} value={group.id}>
          {group.name || group.id}
        </option>
      ))}
    </select>
  );
}

/**
 * Where a discussion started by a watch opens: only when the integration has
 * exactly one group target, because an item does not name its group.
 */
function groupDiscussionHref(targets: ChannelTarget[]): ((conversation: string) => string) | null {
  const groups = targets.filter((t) => t.type === "GROUP" && t.targetId);
  if (groups.length !== 1) return null;
  const groupId = encodeURIComponent(groups[0]!.targetId);
  return (conversation) => `/manage/groups/${groupId}?conversation=${encodeURIComponent(conversation)}`;
}

/* ─── Main Page ───────────────────────────────────────────────── */

type ChannelTab = "settings" | "mail-control";


export function ChannelDetailPage() {
  const { t } = useTranslation();
  const uid = useId();
  const { id } = useParams<{ id: string }>();
  const [searchParams, setSearchParams] = useSearchParams();
  const navigate = useNavigate();
  // A bare link (no ?version) opens the CURRENT version, not version 1 — saving
  // from version 1 of a resource that has moved on is a conflict.
  const {
    version: resolvedVersion,
    lookupFailed: versionLookupFailed,
    retry: retryVersionLookup,
  } = useResolvedVersion(["channels"], id, searchParams.get("version"), getChannelCurrentVersion);
  const version = resolvedVersion ?? 1;

  const { data: config, isError, error, refetch } = useChannel(resolvedVersion !== undefined ? id! : "", version);
  // Edit access, for the targeted edits (sender roles) that need it: the backend
  // refuses them anyway, this only keeps a viewer from being offered them.
  const {
    data: channelDescriptors,
    isLoading: descriptorsLoading,
    isError: descriptorsFailed,
    refetch: refetchDescriptors,
  } = useChannelDescriptors(50, 0, config?.name ?? "", resolvedVersion !== undefined && config !== undefined);
  const workspacesEnforced = useSpaces().enforcement;
  const access = accessForDetail(channelDescriptors, id, workspacesEnforced);
  const hasAdminRole = useHasRole("eddi-admin");
  const hasApproverRole = useHasRole("eddi-approver");
  const isApprover = hasAdminRole || hasApproverRole;
  // An administrator may change every integration, so the Mail control tab never
  // waits for (or depends on) the descriptor's level for one.
  const freshMailAccess = hasAdminRole
    ? { canView: true, canEdit: true, isApprover }
    : { canView: access.canView, canEdit: access.canEdit, isApprover };
  const freshMailAccessState: "known" | "loading" | "unknown" = freshMailAccess.canView
    ? "known"
    : descriptorsLoading || (!descriptorsFailed && (channelDescriptors === undefined || workspacesEnforced === undefined))
      ? "loading"
      : "unknown";
  // The descriptor lookup is keyed by the integration's name and restarts while a new version
  // loads. The access last known for this integration stands meanwhile: dropping it would unmount
  // the sections and lose another section's unapplied edit.
  const lastMailAccess = useRef<{ id: string | undefined; access: typeof freshMailAccess } | null>(null);
  if (freshMailAccessState === "known") lastMailAccess.current = { id, access: freshMailAccess };
  const lastKnown = lastMailAccess.current;
  const keptMailAccess = freshMailAccessState === "loading" && lastKnown !== null && lastKnown.id === id ? lastKnown.access : null;
  const mailAccess = keptMailAccess ?? freshMailAccess;
  const mailAccessState: "known" | "loading" | "unknown" = keptMailAccess ? "known" : freshMailAccessState;
  // The Mail control tab of a saved email integration (email plan v3 §11). Kept in
  // the URL, and carried along whenever a save moves the page to a new version.
  const tab: ChannelTab = searchParams.get("tab") === "mail-control" ? "mail-control" : "settings";
  const withTab = (params: Record<string, string>): Record<string, string> =>
    tab === "mail-control" ? { ...params, tab } : params;
  const updateMutation = useUpdateChannel();
  const deleteMutation = useDeleteChannel();

  const [draft, setDraft] = useState<ChannelIntegrationConfiguration | null>(null);
  // Which `${id}@${version}` the draft was seeded from. Moving to another channel
  // (or version) keeps the old draft in state until the new one loads; the
  // editor, Save and Delete must never act on it under the new identity.
  const [draftKey, setDraftKey] = useState<string | null>(null);
  // React keys for the target cards, parallel to `draft.targets`. Not on the
  // targets themselves, which are saved verbatim. The cards keep local state
  // (a half-typed trigger, collapsed or not); keyed by index, removing one
  // card handed its state to the card that slid into its place.
  const [targetKeys, setTargetKeys] = useState<string[]>([]);
  // The card keys at the last seed, and the current ones for an effect that must not depend on them:
  // what tells a renamed target from a removed and re-added one when a newer version is adopted.
  const baseTargetKeys = useRef<string[]>([]);
  const targetKeysRef = useRef<string[]>([]);
  targetKeysRef.current = targetKeys;
  // The integration whose last save was refused because its Slack workspace ID is missing.
  const [teamIdNeededFor, setTeamIdNeededFor] = useState<string | null>(null);
  const [deleteOpen, setDeleteOpen] = useState(false);
  // The Save that would empty the email sender allowlist, waiting for confirmation.
  const [confirmOpenSave, setConfirmOpenSave] = useState(false);
  // The reply-review domain field holds text that is not a valid domain yet.
  const [replyReviewPendingInvalid, setReplyReviewPendingInvalid] = useState(false);
  const [rawOpen, setRawOpen] = useState(false);
  const [copied, setCopied] = useState(false);
  const [packageVersion, setPackageVersion] = useState("1.0.0");
  const packageVersionValid = TEAMS_PACKAGE_VERSION.test(packageVersion.trim());
  // The stored configuration the draft was seeded from (or last saved as), as
  // JSON. The draft differing from it is what "unsaved changes" means here.
  const [baseline, setBaselineState] = useState<string | null>(null);
  // The same value, readable inside the seed effect without re-running it.
  const baselineRef = useRef<string | null>(null);
  const setBaseline = (json: string | null) => {
    baselineRef.current = json;
    setBaselineState(json);
  };
  // A sender-list change was stored and the page has not yet adopted the version
  // it wrote: saving now would send the old lists with the new version.
  // It belongs to that channel only: this page instance is reused across ids.
  const [pendingSender, setPendingSender] = useState<{ id: string; version: number } | null>(null);
  const pendingSenderVersion = pendingSender !== null && pendingSender.id === id ? pendingSender.version : null;
  const isDirty =
    draft !== null && baseline !== null && JSON.stringify(draft) !== baseline;
  // A section of the Mail control tab with an edit not yet applied. The tab stays
  // mounted (hidden) once opened, so switching to Settings keeps those edits; the
  // guard covers leaving the page with them.
  const [mailControlDirty, setMailControlDirty] = useState(false);
  const [mailControlBlocksSave, setMailControlBlocksSave] = useState(false);
  const reportMailControl = useCallback((dirty: boolean, blocksSave = dirty) => {
    setMailControlDirty(dirty);
    setMailControlBlocksSave(blocksSave);
  }, []);
  useUnsavedChangesGuard(isDirty || mailControlDirty);
  // Mounted on first visit and kept, so its section drafts outlive a tab switch.
  const [mailControlMounted, setMailControlMounted] = useState(false);
  // The last stored document the page loaded, kept while the next version loads:
  // a section's save moves the page on, and the tab (with every other section's
  // unapplied edit) must not unmount meanwhile.
  const [loaded, setLoaded] = useState<{ id: string; version: number; config: ChannelIntegrationConfiguration } | null>(null);
  useEffect(() => {
    if (config && id) setLoaded({ id, version, config });
  }, [config, id, version]);
  const shown = config && id ? { version, config } : loaded && loaded.id === id ? loaded : null;
  const tabParam = searchParams.get("tab");
  useEffect(() => {
    if (tabParam === "mail-control") setMailControlMounted(true);
  }, [tabParam]);

  /*
   * Seed the draft once per channel version — not on every `config` object.
   * A refetch (window focus, the list invalidation after any channel save)
   * hands back a new object with the stored values, and copying it over the
   * draft threw away whatever the operator was in the middle of typing. A new
   * version (this page's own save moves the URL on) or another channel does
   * reseed.
   */
  const seededFor = useRef<string | null>(null);
  // For the seed effect, which must not run again on a language change.
  const tRef = useRef(t);
  tRef.current = t;
  // The latest draft, readable after an await: a save compares it with what it sent.
  const draftRef = useRef<ChannelIntegrationConfiguration | null>(null);
  draftRef.current = draft;
  // The route the form shows now, and how many times it has been seeded. A save
  // records both when it is sent; if either moved before the reply (the guard
  // lets a query-only navigation to another version through), the form now
  // belongs to that other version and the reply must not touch it.
  const routeRef = useRef(`${id}@${version}`);
  routeRef.current = `${id}@${version}`;
  const seedGeneration = useRef(0);
  // The version this page's own save wrote while the draft equalled what it sent:
  // the form stays editable while that version loads, so its seed must keep what
  // was typed meanwhile.
  const savedVersionKey = useRef<string | null>(null);
  useEffect(() => {
    const key = `${id}@${version}`;
    // Not while a versionless link resolves: `version` is a placeholder 1 then.
    // Seeding from it would replace the draft, and the resolved version reseed it
    // again from the stored configuration, losing an unsaved edit.
    if (resolvedVersion !== undefined && config && seededFor.current !== key) {
      const sameChannel = seededFor.current?.startsWith(`${id}@`) ?? false;
      seededFor.current = key;
      setDraftKey(key);
      // A newer version than the one the sender change wrote contains that change too.
      const adopts = pendingSenderVersion !== null && version >= pendingSenderVersion;
      if (!sameChannel || adopts) setPendingSender(null);
      // Either way the form is seeded again: a save sent before this must not touch it,
      // unless the seed is the load of the version this page's own save wrote: that is the
      // same document, and a later save in flight must still follow its returned version.
      if (savedVersionKey.current !== key) seedGeneration.current += 1;
      const previous = baselineRef.current;
      // The version this page just saved, and something was typed while it loaded.
      const editedWhileLoading =
        savedVersionKey.current === key && previous !== null && draftRef.current !== null && JSON.stringify(draftRef.current) !== previous;
      const ownSave = savedVersionKey.current === key;
      // Cleared on every seed: a marker left from a version never seeded would else merge
      // edits made on another version into it when the user returns.
      savedVersionKey.current = null;
      // The cards on screen, for the keys of the seeded ones: kept only when this page's own
      // save or sender change wrote the version, never across channels or a version switch.
      const onScreen = sameChannel && (ownSave || adopts) ? (draftRef.current?.targets ?? []) : [];
      if (sameChannel && (adopts || editedWhileLoading) && previous !== null) {
        // The version a sender-list change wrote, or the one this page's save wrote
        // while the user kept typing: every field takes its stored value, except one
        // the user edited on this page since it was seeded (or saved). The baseline is
        // the stored version, so those edits stay unsaved for the guard.
        const base = JSON.parse(previous) as typeof config;
        const prev = draftRef.current;
        const oldBaseKeys = baseTargetKeys.current;
        const adopted = prev
          ? adoptStoredVersion(prev, base, config, { draftKeys: targetKeysRef.current, baseKeys: oldBaseKeys })
          : { ...config };
        // Said, not decided: no policy is replaced or written back without being named.
        const conflicts =
          prev && JSON.stringify([prev.targets, prev.defaultTargetName]) !== JSON.stringify([base.targets, base.defaultTargetName])
            ? adoptionConflicts(
                prev.targets,
                base.targets,
                config.targets,
                { draftKeys: targetKeysRef.current, baseKeys: oldBaseKeys },
                (adopted.channelType ?? "email").toLowerCase() === "email",
              )
            : { removed: [], replaced: [], kept: [] };
        if (conflicts.removed.length > 0) {
          toast.warning(
            tRef.current("mailControl.targetsRemoved", {
              targets: conflicts.removed.join(", "),
              defaultValue:
                "Removed, renamed or given another agent in the stored version, but still in your unsaved Settings: {{targets}}. Saving writes your version back; check them first.",
            }),
            { duration: 20_000, testId: "channel-adoption-removed" },
          );
        }
        if (conflicts.replaced.length > 0) {
          toast.warning(
            tRef.current("mailControl.approvalReplaced", {
              targets: approvalConflictList(conflicts.replaced, tRef.current),
              defaultValue:
                "A rule stored meanwhile replaced the one in your unsaved Settings for: {{targets}}. Check it before you save.",
            }),
            { duration: 20_000, testId: "channel-adoption-replaced" },
          );
        }
        if (conflicts.kept.length > 0) {
          toast.warning(
            tRef.current("mailControl.policyKept", {
              targets: approvalConflictList(conflicts.kept, tRef.current),
              defaultValue:
                "Kept from your unsaved Settings although the stored version has different rules: {{targets}}. Saving writes yours back; compare them first.",
            }),
            { duration: 20_000, testId: "channel-adoption-kept" },
          );
        }
        setDraft(adopted);
        setBaseline(JSON.stringify(config));
        // The stored cards keep the key of the seeded card they are (same name, type and agent,
        // wherever it stands now); the draft keeps its own keys unless its routing is the stored one.
        const newBaseKeys = carriedBaseKeys(
          base.targets, oldBaseKeys, config.targets, nextTargetKey,
          prev ? { targets: prev.targets, keys: targetKeysRef.current } : undefined,
        );
        if (JSON.stringify(adopted.targets) !== JSON.stringify(config.targets)) {
          // The draft keeps its own routing, so its cards keep their keys.
          baseTargetKeys.current = newBaseKeys;
          setTargetKeys(adopted.targets.map((_, i) => targetKeysRef.current[i] ?? nextTargetKey()));
        } else {
          // The stored routing: a card already on screen keeps its key (and local state),
          // and the baseline's cards are the same ones.
          const keys = keysFor(onScreen, targetKeysRef.current, config.targets);
          baseTargetKeys.current = keys;
          setTargetKeys(keys);
        }
        return;
      }
      setDraft({ ...config });
      setBaseline(JSON.stringify(config));
      const seededKeys = keysFor(onScreen, targetKeysRef.current, config.targets);
      baseTargetKeys.current = seededKeys;
      setTargetKeys(seededKeys);
    }
  }, [config, id, version, resolvedVersion, pendingSenderVersion]);

  // The server matches channel types case-insensitively and stores what it was
  // given, so a REST-created "DISCORD" must still pick the Discord settings.
  const draftType = draft?.channelType?.toLowerCase();
  const isWebhook = draftType === "webhook";
  const isEmail = draftType === "email";
  const isDiscord = draftType === "discord";
  // The mail log belongs to the saved version: an unsaved switch to email has
  // no log yet (and a switch away still has one).
  // Case-insensitive, as the server's own check is.
  // The log belongs to the integration as it is NOW: the server checks the
  // current version's type, so an older email version of a channel that is no
  // longer email has no log. Case-insensitive, as the server's check is.
  // Asked only once the page's own version is known: while that lookup fails the
  // page shows its retry state and reads no channel version at all.
  const latest = useChannelCurrentVersion(id!, "latest", resolvedVersion !== undefined);
  const latestConfig = useChannel(id!, latest.data, latest.data !== undefined && latest.data !== version);
  // If the latest version cannot be resolved, fall back to the loaded version's
  // type rather than hiding the section the owner digest links to.
  const currentType = latest.isError
    ? config?.channelType
    : latest.data === undefined
      ? undefined
      : latest.data === version
        ? config?.channelType
        : latestConfig.data?.channelType;
  const savedIsEmail = currentType?.toLowerCase() === "email";
  const isTeams = draftType === "teams";
  const isWatch = draftType === "watch";
  const webhookUrl = isWebhook && id
    ? webhookEndpointUrl(window.location.origin, id)
    : isTeams
    ? teamsMessagingEndpointUrl(window.location.origin)
    : `${window.location.origin}/integrations/slack/events`;

  // Which seeding of the form this render shows; a callback created now keeps it.
  const renderedGeneration = seedGeneration.current;

  const handleSave = async (confirmOpen = false) => {
    if (!draft || !id || pendingSenderVersion !== null) return;
    if (mailControlBlocksSave && isEmail) {
      toast.error(
        t(
          "mailControl.unappliedBlocksSave",
          "Apply or discard your changes in the Mail control tab first: saving the integration would not carry them.",
        ),
      );
      return;
    }
    // Bot token and signing secret are references only. A plaintext value is
    // returned verbatim by GET /channelstore/channels/{id} to anyone who can
    // read the channel and travels into every export; the backend only logs a
    // warning, so the Manager is where it gets refused.
    const literal = plaintextSecretFields(draft.platformConfig);
    if (literal.length > 0) {
      toast.error(
        isolateReferences(t("channelDetail.plaintextSecret", {
          fields: literal.join(", "),
          defaultValue: `Store ${literal.join(", ")} in the secrets vault and reference it as \${vault:…} — plaintext credentials are not saved.`,
        })),
      );
      return;
    }
    if (!isWatch && draft.targets.some((target) => target.type === "BACKLOG")) {
      toast.error(t("sourceWatch.backlogOnlyWatch", "A team backlog target works for source watches only."));
      return;
    }
    const watchProblem = isWatch
      ? [...watchProblems(draft.watch ?? {}), ...backlogProblems(draft.watch ?? {}, draft.targets)][0]
      : undefined;
    if (watchProblem) {
      toast.error(watchProblemText(t, watchProblem));
      return;
    }
    const deliveryProblem = isWebhook ? webhookDeliveryProblems(draft.platformConfig)[0] : undefined;
    if (deliveryProblem) {
      toast.error(webhookDeliveryProblemText(t, deliveryProblem));
      return;
    }
    // An email integration's rules are checked again by the backend; this only
    // spares the round trip. Its fixed keys are written whatever was loaded.
    let toSave = draft;
    if (isEmail) {
      const problems = [...emailConfigProblems(draft.platformConfig), ...emailTargetProblems(draft.targets, draft.platformConfig)];
      if (problems.length > 0) {
        toast.error(emailProblemMessage(problems[0]!, t));
        return;
      }
      // A domain typed but not valid never reached the draft: saving now would drop it
      // and, with no internal domain left, send every reply to review.
      if (replyReviewPendingInvalid) {
        toast.error(t("emailChannel.replyReview.internalDomainInvalid", "Enter a domain such as contoso.com, or *.contoso.com for its subdomains."));
        return;
      }
      const controlProblems = emailControlProblems(draft.emailControl, emailRelayHost(draft.platformConfig));
      if (controlProblems.length > 0) {
        toast.error(emailControlProblemMessage(controlProblems[0]!, t));
        return;
      }
      toSave = { ...draft, platformConfig: withEmailFixedKeys(draft.platformConfig) };
      // Trigger mode never replies: the backend refuses a reply review there, so a
      // mode left over from conversation mode is dropped rather than saved.
      if (emailMode(toSave.platformConfig) !== "conversation" && toSave.emailControl?.replyReview) {
        const emailControl = { ...toSave.emailControl };
        delete emailControl.replyReview;
        toSave = { ...toSave, emailControl: Object.keys(emailControl).length > 0 ? emailControl : undefined };
        if (!toSave.emailControl) delete toSave.emailControl;
      }
      // Emptying a non-empty allowlist opens the integration to every sender: the
      // backend refuses that save unless it is confirmed, so ask first.
      // Compared with the baseline, not `config`: that is undefined while the version the
      // last save wrote loads, and the form can be saved again meanwhile.
      const saved = baselineRef.current ? (JSON.parse(baselineRef.current) as ChannelIntegrationConfiguration) : config;
      if (!confirmOpen && emptiesSenderAllowlist(saved?.platformConfig, toSave.platformConfig)) {
        setConfirmOpenSave(true);
        return;
      }
    } else if (draft.targets.some((target) => EMAIL_TARGET_RULE_FIELDS.some((field) => target[field] !== undefined))) {
      // Email-only target rules left over from a switch of the channel type: the
      // backend refuses them on any other type.
      toSave = { ...draft, targets: draft.targets.map(withoutEmailTargetRules) };
    }
    const sentDraft = JSON.stringify(draft);
    const sentKeys = targetKeysRef.current;
    const sentRoute = routeRef.current;
    const sentGeneration = seedGeneration.current;
    setTeamIdNeededFor(null);
    try {
      const result = await updateMutation.mutateAsync({ id, version, config: toSave, confirmOpen });
      // Navigated away while the PUT ran: the form and the URL show another
      // version now. Its draft is not an edit to what was sent, so neither the
      // version switch nor the baseline may follow this save.
      const ownsForm =
        routeRef.current === sentRoute && seedGeneration.current === sentGeneration;
      if (!ownsForm) {
        toast.success(t("channelDetail.saveSuccess", "Channel saved"));
        toastChannelWarnings(result?.warnings ?? [], t);
        return;
      }
      // The fields stay editable during the PUT. Whatever was typed meanwhile
      // is not part of what was stored: it stays on screen, unsaved against the
      // new baseline, instead of being reseeded away by the version switch.
      const editedSinceSent = JSON.stringify(draftRef.current) !== sentDraft;
      // Update URL to new version so subsequent saves don't conflict
      const location = (result as { location?: string })?.location;
      if (location) {
        const { version: newVersion } = parseChannelResourceUri(location);
        // Following this save's own version is the same document, not another
        // one: mark it seeded so the effect above leaves the newer edit alone.
        // The draft then belongs to that version too, or the page would wait for a
        // reseed that never comes.
        if (editedSinceSent) {
          seededFor.current = `${id}@${newVersion}`;
          // No reseed will consume an earlier save's marker: a later visit to that version must not merge.
          savedVersionKey.current = null;
        } else {
          savedVersionKey.current = `${id}@${newVersion}`;
        }
        // Either way the draft on screen IS the new version: keep the form up
        // while that version loads, and a failed load of it shows the refetch
        // notice over the form instead of replacing the page with an error. When
        // nothing was typed during the PUT, the effect above still reseeds the
        // form from the stored document once that version arrives, as before.
        setDraftKey(`${id}@${newVersion}`);
        setSearchParams(withTab({ version: String(newVersion) }), { replace: true });
      }
      if (!editedSinceSent && toSave !== draft) setDraft(toSave);
      setBaseline(JSON.stringify(toSave));
      // The cards of what was stored, not those of an edit made meanwhile: the baseline's
      // targets and their keys describe the same list.
      baseTargetKeys.current = sentKeys;
      toast.success(t("channelDetail.saveSuccess", "Channel saved"), {
        // The router reads the integrations on a timer, not on every save.
        description: t("channelDetail.routerRefreshNote", "The message router picks up changes within about a minute."),
      });
      toastChannelWarnings(result?.warnings ?? [], t);
    } catch (err) {
      // Backend rejects duplicate/reserved triggers, missing targetId, a
      // defaultTargetName mismatch, channelId conflicts, etc. with a 400 — surface
      // it instead of letting Save silently do nothing.
      // At its field, unless the type was changed meanwhile and there is none.
      if (isSlackWorkspaceNeeded(err) && routeRef.current === sentRoute && draftRef.current?.channelType?.toLowerCase() === "slack") {
        setTeamIdNeededFor(id);
        return;
      }
      toast.error(channelErrorMessage(err, t));
    }
  };
  const handleDelete = async () => {
    if (!id) return;
    try {
      await deleteMutation.mutateAsync({ id, version });
      // Gone: nothing left to lose, so leaving must not ask.
      setBaseline(JSON.stringify(draft));
      // `setBaseline` has not re-rendered yet, so the guard would still block.
      allowNextNavigation();
      navigate("/manage/channels");
    } catch (err) {
      toast.error(getErrorMessage(err));
    }
  };

  const updateTarget = useCallback((index: number, target: ChannelTarget) => {
    setDraft((prev) => {
      if (!prev) return prev;
      const targets = [...prev.targets];
      const old = targets[index];
      targets[index] = target;
      // Renaming the default target must move the pointer, else the backend
      // rejects the save (defaultTargetName no longer matches any target).
      let { defaultTargetName } = prev;
      if (old && old.name === defaultTargetName && target.name !== old.name) {
        defaultTargetName = target.name;
      }
      return { ...prev, targets, defaultTargetName };
    });
  }, []);

  const removeTarget = useCallback((index: number) => {
    setDraft((prev) => {
      if (!prev) return prev;
      const removed = prev.targets[index];
      const remaining = prev.targets.filter((_, i) => i !== index);
      // If removing the default target, fall back to first remaining target
      let { defaultTargetName } = prev;
      if (removed && removed.name === defaultTargetName) {
        defaultTargetName = remaining[0]?.name ?? "";
      }
      return { ...prev, targets: remaining, defaultTargetName };
    });
    setTargetKeys((keys) => keys.filter((_, i) => i !== index));
  }, []);

  const setDefaultTarget = useCallback((name: string) => {
    setDraft((prev) => prev ? { ...prev, defaultTargetName: name } : prev);
  }, []);

  const addTarget = useCallback(() => {
    setDraft((prev) => {
      if (!prev) return prev;
      const newTarget: ChannelTarget = {
        name: "",
        type: "AGENT",
        targetId: "",
        triggers: [],
        observeMode: false,
        observeConfig: null,
        // Mail is untrusted input: a new email target's tool calls wait for approval.
        ...(prev.channelType?.toLowerCase() === "email" ? { approvalPolicy: DEFAULT_EMAIL_APPROVAL_POLICY } : {}),
      };
      return { ...prev, targets: [...prev.targets, newTarget] };
    });
    setTargetKeys((keys) => [...keys, nextTargetKey()]);
  }, []);

  const copyWebhookUrl = async () => {
    try {
      await navigator.clipboard.writeText(webhookUrl);
    } catch {
      toast.error(t("common.copyFailed", "Failed to copy to clipboard"));
      return;
    }
    setCopied(true);
    setTimeout(() => setCopied(false), 2000);
  };

  if (versionLookupFailed) {
    return (
      <div data-testid="channel-version-error">
        <ErrorState
          message={t("common.versionLookupFailed", "Could not find the current version.")}
          onRetry={retryVersionLookup}
          retryLabel={t("common.retry")}
        />
      </div>
    );
  }
  const savedConfig = baseline ? (JSON.parse(baseline) as ChannelIntegrationConfiguration) : undefined;
  const savedType = savedConfig?.channelType?.toLowerCase();
  // Only a saved email integration has the Mail control tab: its sections read
  // and write the stored integration.
  const showTabs = isEmail && shown?.config.channelType?.toLowerCase() === "email" && !!id;
  const selectTab = (next: ChannelTab, focus = false) => {
    const params = new URLSearchParams(searchParams);
    if (next === "mail-control") {
      params.set("tab", next);
      setMailControlMounted(true);
    } else params.delete("tab");
    setSearchParams(params, { replace: true });
    if (focus) document.getElementById(`channel-tab-${next}`)?.focus();
  };
  // Kept mounted while the draft's type is switched away from email and back, so a section's
  // unapplied edits (queued sender entries, a role edit) survive; hidden meanwhile.
  const shownIsEmail = !!id && !!shown && shown.config.channelType?.toLowerCase() === "email";
  const mailControlRendered = shownIsEmail && (mailControlMounted || tab === "mail-control");
  const tabList = (
    <div role="tablist" aria-label={t("mailControl.views", "Integration views")} className="flex gap-1 border-b border-border">
      {(
        [
          ["settings", t("mailControl.tabSettings", "Settings")],
          ["mail-control", t("mailControl.tabMailControl", "Mail control")],
        ] as const
      ).map(([key, label]) => (
        <button
          key={key}
          type="button"
          role="tab"
          id={`channel-tab-${key}`}
          aria-selected={tab === key}
          aria-controls={key === "settings" || mailControlRendered ? `channel-panel-${key}` : undefined}
          tabIndex={tab === key ? 0 : -1}
          onClick={() => selectTab(key)}
          onKeyDown={(e) => {
            const next: ChannelTab | null =
              e.key === "ArrowRight" || e.key === "ArrowLeft"
                ? key === "settings" ? "mail-control" : "settings"
                : e.key === "Home" ? "settings" : e.key === "End" ? "mail-control" : null;
            if (next) {
              e.preventDefault();
              selectTab(next, true);
            }
          }}
          className={`-mb-px border-b-2 px-3 py-2 text-sm font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring ${
            tab === key ? "border-primary text-foreground" : "border-transparent text-muted-foreground hover:text-foreground"
          }`}
          data-testid={`channel-tab-${key}`}
        >
          {label}
          {key === "mail-control" && mailControlDirty && (
            <span className="ms-1.5 inline-block h-1.5 w-1.5 rounded-full bg-primary align-middle" data-testid="channel-tab-mail-control-dirty">
              <span className="sr-only">{t("mailControl.unapplied", "unapplied changes")}</span>
            </span>
          )}
        </button>
      ))}
    </div>
  );

  // A missing channel or bad version previously left the skeleton spinning
  // forever, because only `isLoading` was consulted.
  //
  // Gated on `!draft` deliberately: this must only replace the page on an INITIAL
  // load failure. TanStack Query also sets isError for a *background* refetch
  // failure, and returning early then would throw away a form the user is part way
  // through editing — trading a stuck skeleton for silent data loss. Once a draft
  // exists the form stays mounted and a refetch failure is surfaced by the banner
  // below instead.
  // The one exception: the version a sender-list change of this same channel
  // wrote, while it loads. Save is blocked until it is adopted (pendingSender),
  // so the draft cannot write the old lists back, and a failed load keeps the form.
  const awaitingSenderVersion =
    pendingSenderVersion !== null && version === pendingSenderVersion && (draftKey?.startsWith(`${id}@`) ?? false);
  const draftIsCurrent = resolvedVersion !== undefined && (draftKey === `${id}@${version}` || awaitingSenderVersion);

  // A background error for the channel already on screen keeps its draft.
  if (isError && !draftIsCurrent) {
    return (
      <div data-testid="channel-detail-error">
        <ErrorState
          error={error}
          message={t("common.error")}
          onRetry={() => refetch()}
          retryLabel={t("common.retry")}
        />
      </div>
    );
  }

  // Not `isLoading`: after this page's own save the draft already belongs to the
  // new version, whose first fetch is still loading, and the form stays up. A
  // first load has no draft yet, and another channel or version is not current.
  if (!draft || !draftIsCurrent) {
    return (
      <div className="space-y-6" data-testid="channel-detail-loading">
        <div className="h-8 w-48 bg-muted rounded animate-pulse" />
        <div className="h-64 bg-muted rounded-xl animate-pulse" />
      </div>
    );
  }

  return (
    <div className="flex flex-col gap-6 max-w-4xl">
      {/* A refetch failed while the form was already open. Non-blocking on
          purpose: the user's in-progress edits stay intact and saveable, but the
          failure is not swallowed either. Uses the shared notice like the sibling
          pages — the previous hand-rolled banner was styled `destructive`/red,
          which read as a severe error for what is a still-editable state. */}
      {isError && draft && (
        <div data-testid="channel-detail-refetch-error">
          <RefetchErrorNotice onRetry={() => refetch()} />
        </div>
      )}

      {/* A channel saved before credentials became reference-only still holds
          them in plaintext — returned by every read of it and in exports — until
          it is re-saved. Say so rather than leave it for the next save to find. */}
      {config && plaintextSecretFields(config.platformConfig).length > 0 && (
        <div
          className="flex items-start gap-2 rounded-lg border border-warning/40 bg-warning/5 px-4 py-3 text-sm"
          role="alert"
          data-testid="channel-plaintext-warning"
        >
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
          <span>
            {t("channelDetail.plaintextStored", {
              fields: plaintextSecretFields(config.platformConfig).join(", "),
              defaultValue: `This channel stores {{fields}} in plaintext. Move it to the secrets vault and save to replace it with a reference.`,
            })}
          </span>
        </div>
      )}

      {/* Header */}
      <div className="flex flex-wrap items-center gap-3">
        <Button variant="ghost" size="icon" onClick={() => navigate("/manage/channels")} aria-label={t("common.back", "Back")}><ArrowLeft className="h-4 w-4 rtl:rotate-180" /></Button>
        <div className="min-w-0 flex-1 basis-48">
          <h1 className="text-xl font-bold tracking-tight truncate">{draft.name || t("channelDetail.untitledChannel", "Untitled Channel")}</h1>
          <p className="text-xs text-muted-foreground" data-testid="channel-version">v{version} · {draft.channelType}</p>
        </div>
        <Button variant="outline" size="sm" className="text-destructive" onClick={() => setDeleteOpen(true)} data-testid="delete-channel-btn">
          <Trash2 className="h-4 w-4 me-1" /> {t("common.delete")}
        </Button>
        <Button size="sm" onClick={() => void handleSave()} disabled={updateMutation.isPending || pendingSenderVersion !== null} data-testid="save-channel-btn">
          <Save className="h-4 w-4 me-1" /> {updateMutation.isPending ? t("common.saving") : t("common.save")}
        </Button>
      </div>

      {showTabs && tabList}

      {mailControlRendered && id && shown && (
        <div role="tabpanel" id="channel-panel-mail-control" aria-labelledby="channel-tab-mail-control" hidden={!showTabs || tab !== "mail-control"}>
          <MailControlTab
            key={id}
            ctx={{
              integrationId: id,
              config: shown.config,
              version: shown.version,
              access: mailAccess,
              accessState: mailAccessState,
              onRetryAccess: () => void refetchDescriptors(),
              // Also while the version this page's own save wrote loads: a section would still
              // write against the version before it and be refused as someone else's change.
              disabled: isDirty || pendingSenderVersion !== null || shown.version !== version,
              versionLoading: !isDirty && (shown.version !== version || (pendingSenderVersion === version && !config)),
              onChanged: (newVersion) => {
                // This closure is from when the section applied; the page may show something else now.
                // The generation also catches a trip to another version and back.
                if (routeRef.current !== `${id}@${version}` || seedGeneration.current !== renderedGeneration) return;
                if (newVersion === version) {
                  void refetch();
                  return;
                }
                setPendingSender({ id, version: newVersion });
                setSearchParams(withTab({ version: String(newVersion) }), { replace: true });
              },
              onDirtyChange: reportMailControl,
            }}
          />
        </div>
      )}

      <div className="flex flex-col gap-6" role={showTabs ? "tabpanel" : undefined} id={showTabs ? "channel-panel-settings" : undefined} aria-labelledby={showTabs ? "channel-tab-settings" : undefined} hidden={showTabs && tab !== "settings"}>
      {/* General */}
      <section className="rounded-xl border border-border/50 p-5 space-y-4">
        <h2 className="text-sm font-semibold flex items-center gap-2"><Cable className="h-4 w-4 text-primary" />{t("channelDetail.general", "General")}</h2>
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor={`${uid}-name`} className="text-xs font-medium">{t("channelDetail.name", "Name")}</label>
            <Input id={`${uid}-name`} data-testid="channel-name-input" value={draft.name} onChange={(e) => setDraft({ ...draft, name: e.target.value })} />
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-type`} className="text-xs font-medium">{t("channelDetail.type", "Channel Type")}</label>
            <select id={`${uid}-type`} data-testid="channel-type-select" className="flex h-9 w-full rounded-lg border border-border bg-background px-3 text-sm" value={draftType} onChange={(e) => {
              const channelType = e.target.value;
              if (channelType === draftType) return;
              // Keys of the old type must not reach the new type's save: the
              // email backend refuses unknown keys outright.
              // Approval fields and emailControl belong to email only; the backend refuses them elsewhere.
              setDraft({
                ...draft,
                channelType,
                platformConfig: platformConfigForType(channelType, draft.channelType, draft.platformConfig),
                emailControl: channelType === "email" ? draft.emailControl : undefined,
                // The backend refuses a watch block on any other type.
                watch: channelType === "watch" ? (draft.watch ?? newWatchSettings()) : undefined,
                ...(channelType !== "email" && draft.targets ? { targets: draft.targets.map(withoutEmailApproval) } : {}),
              });
            }}>
              {CHANNEL_TYPES.map((ct) => (<option key={ct} value={ct}>{ct.charAt(0).toUpperCase() + ct.slice(1)}</option>))}
            </select>
          </div>
        </div>
      </section>

      {/* Platform Config */}
      <section className="rounded-xl border border-border/50 p-5 space-y-4">
        <h2 className="text-sm font-semibold flex items-center gap-2"><Hash className="h-4 w-4 text-primary" />{t("channelDetail.platformConfig", "Platform Configuration")}</h2>
        {isEmail ? (
          <EmailPlatformFields
            advancedOpen
            platformConfig={draft.platformConfig}
            onChange={(platformConfig) => setDraft((prev) => prev ? { ...prev, platformConfig } : prev)}
            senderLists={
              // What was last stored (the baseline), not `config`: while a saved version loads the plain
              // sender inputs must not stand in for the pointer, their text would be dropped when it
              // arrives. That includes the first save of a channel just switched to email.
              id && savedType === "email" ? (
                // Sender lists, roles and send-out are applied on their own, in the Mail control tab.
                <p className="text-xs text-muted-foreground sm:col-span-2" data-testid="email-mail-control-pointer">
                  {t("mailControl.pointer", "Sender lists, roles, approvals and send-out are in the Mail control tab.")}{" "}
                  {showTabs && (
                    <button type="button" className="font-medium text-primary hover:underline" onClick={() => selectTab("mail-control", true)}>
                      {t("mailControl.open", "Open Mail control")}
                    </button>
                  )}
                </p>
              ) : undefined
            }
            emailControl={draft.emailControl}
            onEmailControlChange={(emailControl) =>
              setDraft((prev) => {
                if (!prev) return prev;
                if (emailControl) return { ...prev, emailControl };
                // Back at every default: drop the key rather than store null, so an
                // integration saved without emailControl is not "changed" against its
                // baseline (the backend omits null fields).
                const next = { ...prev };
                delete next.emailControl;
                return next;
              })
            }
          />
        ) : null}
        {isEmail && (
          <EmailHeldMailFields
            emailControl={draft.emailControl}
            onChange={(emailControl) => setDraft((prev) => (prev ? { ...prev, emailControl } : prev))}
          />
        )}
        {isEmail ? null : isWatch ? (
          <WatchSettingsFields
            targets={draft.targets}
            key={id}
            watch={draft.watch ?? {}}
            onChange={(watch) => setDraft((prev) => (prev ? { ...prev, watch } : prev))}
          />
        ) : isWebhook ? (
          <WebhookPlatformFields draft={draft} onChange={(platformConfig) => setDraft((prev) => prev ? { ...prev, platformConfig } : prev)} />
        ) : isDiscord ? (
          <DiscordPlatformFields platformConfig={draft.platformConfig} onChange={(platformConfig) => setDraft((prev) => prev ? { ...prev, platformConfig } : prev)} />
        ) : isTeams ? (
          <TeamsPlatformFields platformConfig={draft.platformConfig} onChange={(platformConfig) => setDraft((prev) => prev ? { ...prev, platformConfig } : prev)} />
        ) : (
        <div className="space-y-3">
          <div className="space-y-1">
            <label htmlFor={`${uid}-channelid`} className="text-xs font-medium">{t("channelDetail.channelId", "Slack Channel ID")}</label>
            <Input id={`${uid}-channelid`} data-testid="channel-id-input" value={draft.platformConfig.channelId ?? ""} onChange={(e) => setDraft({ ...draft, platformConfig: { ...draft.platformConfig, channelId: e.target.value } })} placeholder="C0123ABCDEF" aria-invalid={!draft.platformConfig.channelId?.trim() || undefined} />
            {!draft.platformConfig.channelId?.trim() && (
              <p className="text-xs text-warn-700 dark:text-warn-300" role="status" data-testid="channel-id-empty-warning">
                {t("channelDetail.channelIdEmpty", "Without a channel ID the router ignores this integration: no Slack message reaches it.")}
              </p>
            )}
          </div>
          <SlackWorkspaceField
            compact
            testId="channel-workspace-id"
            value={draft.platformConfig.teamId ?? ""}
            needed={teamIdNeededFor === id}
            onChange={(teamId) => setDraft((prev) => {
              if (!prev) return prev;
              const platformConfig = { ...prev.platformConfig };
              if (teamId) platformConfig.teamId = teamId;
              else delete platformConfig.teamId;
              return { ...prev, platformConfig };
            })}
          />
          <div className="space-y-1">
            <label htmlFor={`${uid}-bot`} className="text-xs font-medium">{t("channelDetail.botToken", "Bot Token")}</label>
            <SecretKeyPicker key={`${id}-bot-token`} id={`${uid}-bot`} referenceOnly usage="channel" testId="channel-bot-token" value={draft.platformConfig.botToken ?? ""} onChange={(v) => setDraft((prev) => prev ? { ...prev, platformConfig: { ...prev.platformConfig, botToken: v } } : prev)} placeholder="${vault:slack-bot-token}" />
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-signing`} className="text-xs font-medium">{t("channelDetail.signingSecret", "Signing Secret")}</label>
            <SecretKeyPicker key={`${id}-signing-secret`} id={`${uid}-signing`} referenceOnly usage="signing" testId="channel-signing-secret" value={draft.platformConfig.signingSecret ?? ""} onChange={(v) => setDraft((prev) => prev ? { ...prev, platformConfig: { ...prev.platformConfig, signingSecret: v } } : prev)} placeholder="${vault:slack-signing-secret}" />
          </div>

          {/* Human-in-the-Loop approvals (optional) — routes HITL approval cards
              to Slack and gates who may decide via buttons (fail-closed). */}
          <div className="space-y-3 border-t border-border/50 pt-3">
            <p className="text-xs font-semibold text-muted-foreground">{t("channelDetail.hitlSection", "Human-in-the-Loop Approvals (optional)")}</p>
            <div className="space-y-1">
              <label htmlFor={`${uid}-hitlchan`} className="text-xs font-medium">{t("channelDetail.hitlApprovalChannel", "Approval Channel ID")}</label>
              <Input
                id={`${uid}-hitlchan`}
                data-testid="hitl-approval-channel-input"
                value={draft.platformConfig.hitlApprovalChannel ?? ""}
                onChange={(e) => setDraft({ ...draft, platformConfig: { ...draft.platformConfig, hitlApprovalChannel: e.target.value } })}
                placeholder="C0123ABCDEF"
              />
              <p className="text-[10px] text-muted-foreground">{t("channelDetail.hitlApprovalChannelHint", "Slack channel that receives an approval card when a conversation pauses.")}</p>
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-hitlusers`} className="text-xs font-medium">{t("channelDetail.hitlApproverUserIds", "Approver User IDs")}</label>
              <Input
                id={`${uid}-hitlusers`}
                data-testid="hitl-approver-ids-input"
                value={draft.platformConfig.hitlApproverUserIds ?? ""}
                onChange={(e) => setDraft({ ...draft, platformConfig: { ...draft.platformConfig, hitlApproverUserIds: e.target.value } })}
                placeholder="U012ABC,U345DEF"
              />
              <p className="text-[10px] text-muted-foreground">{t("channelDetail.hitlApproverUserIdsHint", "Comma-separated Slack user IDs allowed to approve via buttons. Without this list, buttons are not rendered (fail-closed).")}</p>
            </div>
          </div>
        </div>
        )}
      </section>

      {isEmail && (
        <EmailReplyReviewSection
          emailControl={draft.emailControl}
          conversation={emailMode(draft.platformConfig ?? {}) === "conversation"}
          onPendingInvalidChange={setReplyReviewPendingInvalid}
          onChange={(emailControl) => setDraft((prev) => {
            if (!prev) return prev;
            const next = { ...prev, emailControl };
            if (emailControl === undefined) delete next.emailControl;
            return next;
          })}
        />
      )}

      {/* Email: no endpoint to show — EDDI polls the mailbox. */}
      {isEmail && (
        <section className="rounded-xl border border-primary/20 bg-primary/5 p-5 space-y-3" data-testid="email-setup-section">
          <h2 className="text-sm font-semibold flex items-center gap-2"><ShieldCheck className="h-4 w-4 text-primary" />{t("emailChannel.setupTitle", "Setup and security")}</h2>
          <EmailSecurityNotes conversation={emailMode(draft?.platformConfig ?? {}) === "conversation"} />
        </section>
      )}

      {isDiscord && (
        <section className="rounded-xl border border-primary/20 bg-primary/5 p-5 space-y-3" data-testid="discord-setup-section">
          <h2 className="text-sm font-semibold flex items-center gap-2"><ExternalLink className="h-4 w-4 text-primary" />{t("discordChannel.setupTitle", "Discord setup")}</h2>
          <DiscordSetup
            key={`${id}:${version ?? ""}`}
            integrationId={id}
            platformConfig={draft.platformConfig}
            dirty={isDirty}
            version={version}
            onOpenVersion={(current) => setSearchParams({ version: String(current) })}
          />
        </section>
      )}

      {/* Email: the mail log — why a mail was or was not acted on. The owner digest links here (#mail-log). */}
      {savedIsEmail && id && (
        <section id="mail-log" className="rounded-xl border border-border bg-card p-5 space-y-3 scroll-mt-4" data-testid="email-mail-log-section">
          <h2 className="text-sm font-semibold flex items-center gap-2"><Inbox className="h-4 w-4 text-primary" />{t("emailLog.title", "Mail log")}</h2>
          <EmailMailLog key={id} channelId={id} />
        </section>
      )}

      {/* Email: the sending-health self-test of the saved integration. It tests an SMTP relay, which Graph has not. */}
      {isEmail && id && emailTransport(draft.platformConfig) !== "graph" && (
        <section className="rounded-xl border border-border/50 p-5 space-y-3" data-testid="email-self-test-section">
          <h2 className="text-sm font-semibold flex items-center gap-2"><ShieldCheck className="h-4 w-4 text-primary" />{t("emailChannel.selfTest.title", "Sending-health self-test")}</h2>
          <EmailSelfTestPanel
            key={`${id}@${version}`}
            integrationId={id}
            hasSmtp={!!(baseline ? (JSON.parse(baseline) as { platformConfig?: Record<string, string> }).platformConfig?.smtpHost : draft.platformConfig.smtpHost)}
            dirty={isDirty}
          />
        </section>
      )}

      {/* Webhook URL */}
      {/* The saved watch: state and item history. */}
      {isWatch && savedType === "watch" && id && (
        <>
          <WatchBacklogAccept integrationId={id} targets={savedConfig?.targets ?? []} />
          <section className="rounded-xl border border-border/50 p-5 space-y-3" data-testid="watch-status-section">
            <h2 className="text-sm font-semibold">{t("sourceWatch.statusTitle", "Status")}</h2>
            <WatchStatusPanel integrationId={id} canEdit={mailAccess.canEdit} dirty={isDirty} />
          </section>
          <section className="rounded-xl border border-border/50 p-5 space-y-3" data-testid="watch-items-section">
            <h2 className="text-sm font-semibold">{t("sourceWatch.itemsTitle", "Items")}</h2>
            <WatchItemsPanel
              key={id}
              integrationId={id}
              canEdit={mailAccess.canEdit}
              sources={(savedConfig?.watch?.sources ?? []).map((s) => ({ id: s.id, label: s.label || s.id }))}
              groupHref={groupDiscussionHref(savedConfig?.targets ?? [])}
            />
          </section>
        </>
      )}

      {!isEmail && !isDiscord && !isWatch && (
      <section className="rounded-xl border border-primary/20 bg-primary/5 p-5 space-y-3">
        <h2 className="text-sm font-semibold flex items-center gap-2"><ExternalLink className="h-4 w-4 text-primary" />{t("channelDetail.webhookUrl", "Webhook URL")}</h2>
        <p className="text-xs text-muted-foreground">{isWebhook ? t("webhook.endpointHint", "Send signed events to this URL with POST.") : isTeams ? t("teamsChannel.endpointHint", "Paste this URL into the Azure Bot's Configuration → Messaging endpoint field. Every Teams integration shares it.") : t("channelDetail.webhookHint", "Paste this URL into your Slack App's Event Subscriptions → Request URL field.")}</p>
        <div className="flex items-center gap-2">
          <code className="flex-1 rounded-lg bg-background border border-border px-3 py-2 text-xs font-mono truncate">{webhookUrl}</code>
          <Button size="sm" variant="outline" className="gap-1 shrink-0" onClick={copyWebhookUrl}>
            {copied ? <Check className="h-3.5 w-3.5 text-green-500" /> : <Copy className="h-3.5 w-3.5" />}
            {copied ? t("common.copied") : t("common.copy")}
          </Button>
        </div>
        {isWebhook ? (
          <WebhookSigningInstructions scheme={draft.platformConfig.signatureScheme || "eddi-v1"} platformConfig={draft.platformConfig} />
        ) : isTeams ? (
          <div className="text-xs text-muted-foreground space-y-2">
            <p>{t("teamsChannel.appPackageHint", "Upload the app package in Teams (Apps → Manage your apps → Upload an app) or in the Teams admin center.")}</p>
            <div className="space-y-1">
              <label htmlFor="teams-package-version" className="text-xs font-medium text-foreground">
                {t("teamsChannel.packageVersion", "Package version")}
              </label>
              <Input
                id="teams-package-version"
                data-testid="teams-package-version"
                className="h-8 w-32 font-mono text-xs"
                value={packageVersion}
                aria-invalid={!packageVersionValid}
                onChange={(e) => setPackageVersion(e.target.value)}
              />
              <p>{t("teamsChannel.packageVersionHint", "Raise it for every update of an installed app: Teams refuses an update whose version did not increase. Three numbers, e.g. 1.0.1.")}</p>
            </div>
            <Button
              size="sm"
              variant="outline"
              data-testid="teams-app-package-download"
              disabled={!id || config?.channelType?.toLowerCase() !== "teams" || !packageVersionValid}
              onClick={() => {
                if (!id) return;
                downloadTeamsAppPackage(id, version, packageVersion.trim()).catch((err) =>
                  toast.error(
                    err instanceof TeamsAppPackageError
                      ? t("teamsChannel.downloadFailed", "Could not download the app package (HTTP {{status}}).", { status: err.status })
                      : getErrorMessage(err),
                  ),
                );
              }}
            >
              {t("teamsChannel.downloadAppPackage", "Download app package")}
            </Button>
            {config?.channelType?.toLowerCase() !== "teams" && (
              <p data-testid="teams-app-package-save-first">
                {t("teamsChannel.saveBeforeDownload", "Save the channel as a Teams integration to download its app package.")}
              </p>
            )}
          </div>
        ) : (
        <div className="text-xs text-muted-foreground space-y-1">
          <p className="font-medium">{t("channelDetail.requiredScopes", "Required Bot Token Scopes:")}</p>
          <div className="flex flex-wrap gap-1">
            {["app_mentions:read", "chat:write", "im:history", "channels:history", "groups:history"].map((s) => (
              <Badge key={s} variant="outline" className="text-xs font-mono">{s}</Badge>
            ))}
          </div>
          <p className="font-medium mt-2">{t("channelDetail.requiredEvents", "Required Event Subscriptions:")}</p>
          <div className="flex flex-wrap gap-1">
            {["app_mention", "message.channels", "message.groups", "message.im"].map((e) => (
              <Badge key={e} variant="outline" className="text-xs font-mono">{e}</Badge>
            ))}
          </div>
        </div>
        )}
      </section>
      )}

      {/* Targets */}
      <section className="space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <h2 className="min-w-0 text-sm font-semibold flex items-center gap-2"><Bot className="h-4 w-4 text-primary" />{t("channelDetail.targets", "Message Routing Targets")}</h2>
          <Button size="sm" variant="outline" className="gap-1" onClick={addTarget} data-testid="add-target-btn">
            <Plus className="h-3.5 w-3.5" /> {t("channelDetail.addTarget", "Add Target")}
          </Button>
        </div>
        <div className="space-y-3">
          {draft.targets.map((target, i) => (
            <TargetCard key={targetKeys[i] ?? `index-${i}`} target={target} index={i} isDefault={draft.defaultTargetName === target.name}
              onUpdate={(t) => updateTarget(i, t)} onRemove={() => removeTarget(i)} onSetDefault={() => { if (target.name) setDefaultTarget(target.name); }} eventTriggers={isWebhook} mailTriggers={isEmail} feedTriggers={isWatch} />
          ))}
        </div>
      </section>

      <ChangeHistoryPanel
        key={`history-${id}`}
        collection={{ store: "channelstore", plural: "channels" }}
        resourceId={id!}
        currentVersion={version}
        latestVersion={version}
      />

      {/* Raw JSON */}
      <section className="rounded-xl border border-border/50 overflow-hidden">
        <button className="w-full flex items-center justify-between px-5 py-3 text-sm font-medium hover:bg-muted/30 transition-colors" onClick={() => setRawOpen(!rawOpen)}>
          {t("channelDetail.rawConfig", "Raw Configuration")}
          {rawOpen ? <ChevronUp className="h-4 w-4" /> : <ChevronDown className="h-4 w-4" />}
        </button>
        {rawOpen && (
          <div className="border-t border-border/30 p-4">
            <pre className="text-xs font-mono bg-muted/30 p-4 rounded-lg overflow-auto max-h-96">{JSON.stringify(redactPlaintextSecrets(draft), null, 2)}</pre>
          </div>
        )}
      </section>

      </div>

      {/* Delete confirm */}
      <AlertDialog
        open={deleteOpen}
        onOpenChange={setDeleteOpen}
        title={t("channels.confirmDelete", "Delete channel?")}
        description={t("channels.confirmDeleteDesc", "This will permanently remove this channel integration.")}
        onConfirm={handleDelete}
        confirmLabel={t("common.delete")}
        cancelLabel={t("common.cancel")}
        isPending={deleteMutation.isPending}
      />

      {/* Emptying the email sender allowlist */}
      <AlertDialog
        open={confirmOpenSave}
        onOpenChange={setConfirmOpenSave}
        title={t("channelDetail.confirmOpenTitle", "Remove the last allowed sender?")}
        description={t(
          "channelDetail.confirmOpenDesc",
          "With an empty allowlist every sender can make the agent run, limited only by sender authentication, and only when it is enabled. The change is recorded in the audit log.",
        )}
        onConfirm={() => {
          setConfirmOpenSave(false);
          void handleSave(true);
        }}
        confirmLabel={t("channelDetail.confirmOpenConfirm", "Save and open")}
        cancelLabel={t("common.cancel")}
        isPending={updateMutation.isPending}
      />
    </div>
  );
}
