import { useId, useMemo, useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle, Info, ShieldCheck } from "lucide-react";
import { Input } from "@eddi/app-kit/components/ui/input";
import { useConnectionDescriptors } from "@eddi/app-kit/hooks/use-connections";
import {
  EMAIL_TARGET_RULE_FIELDS,
  EMAIL_ACT_WHEN,
  EMAIL_ATTACHMENT_MODES,
  EMAIL_DEFAULTS,
  EMAIL_DEFAULT_AI_DISCLOSURE,
  EMAIL_DEFAULT_INPUT_TEMPLATE,
  EMAIL_DEFAULT_REPLY_TEMPLATE,
  EMAIL_GRAPH_DEFAULT_MOVE,
  EMAIL_IDENTITY_MODES,
  EMAIL_MODES,
  EMAIL_PORTS,
  EMAIL_REPLY_AUDIENCES,
  EMAIL_REPLY_TEMPLATE_VARIABLES,
  EMAIL_SMTP_PORTS,
  EMAIL_TEMPLATE_VARIABLES,
  EMAIL_THREAD_PARTICIPANTS,
  EMAIL_TRANSPORTS,
  aiDisclosureEnabled,
  emailConfigProblems,
  emailControlProblems,
  emailRelayHost,
  emailMode,
  emailTransport,
  isOpenTrigger,
  repliesToThread,
  smimeSign,
  splitList,
  withEmailFixedKeys,
  withSmime,
  type EmailControlLike,
  type EmailControlProblem,
  type EmailProblem,
} from "@/lib/email-channel";
import { emailControlProblemMessage, emailProblemMessage } from "@/lib/email-channel-messages";
import { useMailboxGrants } from "@/hooks/use-mailbox-grants";
import { useHasRole } from "@eddi/app-kit/hooks/use-auth";

const selectClass =
  "flex h-9 w-full rounded-lg border border-border bg-background px-3 text-sm text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary";
const hintClass = "text-[10px] text-muted-foreground";
const labelClass = "text-xs font-medium";

/** The connection auth types an IMAP login can use. */
const MAIL_AUTH_TYPES = new Set(["BASIC", "OAUTH2_CLIENT_CREDENTIALS", "OAUTH2_JWT_BEARER"]);
/** The connection auth type a Graph mailbox can use: client credentials (certificate or secret). */
const GRAPH_AUTH_TYPES = new Set(["OAUTH2_CLIENT_CREDENTIALS"]);

/**
 * Platform settings of an `email` channel integration: EDDI polls the mailbox
 * and every new mail starts an agent turn. In trigger mode nothing is ever sent
 * back; in conversation mode the agent replies in the thread, to the
 * authenticated sender only.
 *
 * Only keys the user set are written (a blank field removes its key, so the
 * backend default applies). The one exception is `aiDisclosure`, whose empty
 * value is how the disclosure is switched off. The other mode's and the other
 * transport's keys are dropped at save time by `withEmailFixedKeys`; switching
 * the mode or the transport drops them at once. The backend validates
 * everything again.
 */
export function EmailPlatformFields({
  platformConfig: pc,
  onChange,
  emailControl,
  onEmailControlChange,
  advancedOpen = false,
  senderLists,
}: {
  platformConfig: Record<string, string>;
  onChange: (platformConfig: Record<string, string>) => void;
  /** The integration's `emailControl` (S/MIME signing); null when unset. */
  emailControl?: EmailControlLike | null;
  /** Omitted: the S/MIME settings are not shown. */
  onEmailControlChange?: (emailControl: EmailControlLike | null) => void;
  /** Whether the advanced section starts expanded (the detail page), or collapsed (the create dialog). */
  advancedOpen?: boolean;
  /**
   * Shown instead of the two comma-separated sender fields — the detail page's
   * targeted editor (`EmailSenderListsEditor`), which stores each change as its
   * own version. The create dialog has no integration yet and keeps the fields.
   */
  senderLists?: ReactNode;
}) {
  const { t } = useTranslation();
  const uid = useId();
  const set = (key: string, value: string) => {
    const next = { ...pc };
    if (value === "") delete next[key];
    else next[key] = value;
    onChange(next);
  };

  // Offering the existing mail-capable connections by name is a convenience
  // only: the list is eddi-admin-only, and anyone else simply types the name.
  const { data: connections } = useConnectionDescriptors(100);
  const transport = emailTransport(pc);
  const graph = transport === "graph";
  const connectionNames = useMemo(
    () =>
      (connections ?? [])
        .filter((c) =>
          graph
            ? GRAPH_AUTH_TYPES.has(c.authType)
            : MAIL_AUTH_TYPES.has(c.authType) || (c.authType === "OAUTH2_AUTHORIZATION_CODE" && c.binding === "MAILBOX"),
        )
        .map((c) => c.connectionName)
        .filter((n): n is string => !!n),
    [connections, graph],
  );
  // A dedicated-mailbox (MAILBOX) connection: is this integration's address
  // linked? Known only to an administrator (the grant list is eddi-admin) and
  // only when the connection list could be read; otherwise the save warning
  // email.mailbox-not-linked says it.
  const mailboxConnection = (connections ?? []).find(
    (c) => c.connectionName === pc.connection && c.binding === "MAILBOX",
  );
  // eddi-admin only: an editor would get a 403 (an audited admin-endpoint denial)
  // on every render; it learns the state from the save warning instead.
  const isAdmin = useHasRole("eddi-admin");
  const mailboxGrants = useMailboxGrants(pc.connection, !!mailboxConnection && isAdmin);
  const mailboxAddress = (pc.address ?? "").trim().toLowerCase();
  const mailboxGrant = mailboxGrants.data?.find((g) => g.address === mailboxAddress);

  const smimeConnectionNames = useMemo(
    () =>
      (connections ?? [])
        .filter((c) => c.authType === "SMIME_SIGNING")
        .map((c) => c.connectionName)
        .filter((n): n is string => !!n),
    [connections],
  );
  const sign = smimeSign(emailControl);
  const smimeConnection = emailControl?.smime?.connection ?? "";
  const setSmime = (patch: { sign?: true | false | "required"; connection?: string }) =>
    onEmailControlChange?.(withSmime(emailControl, { sign, connection: smimeConnection, ...patch }));
  const controlProblems = new Set(emailControlProblems(emailControl, emailRelayHost(pc)));
  const controlProblemFor = (...codes: EmailControlProblem[]) => {
    const code = codes.find((c) => controlProblems.has(c));
    return code ? (
      <p className="text-[10px] text-destructive" data-testid={`email-problem-${code}`}>
        {emailControlProblemMessage(code, t)}
      </p>
    ) : null;
  };

  const problems = new Set(emailConfigProblems(pc));
  const problemFor = (...codes: EmailProblem[]) => {
    const code = codes.find((c) => problems.has(c));
    return code ? (
      <p className="text-[10px] text-destructive" data-testid={`email-problem-${code}`}>
        {emailProblemMessage(code, t)}
      </p>
    ) : null;
  };

  const processedAction = pc.processedAction || EMAIL_DEFAULTS.processedAction;
  const isMove = processedAction.startsWith("move:");
  const attachments = pc.attachments || EMAIL_DEFAULTS.attachments;
  const mode = emailMode(pc);
  const conversation = mode === "conversation";
  const requireAuthentication = conversation || (pc.requireAuthentication || EMAIL_DEFAULTS.requireAuthentication) !== "false";
  const disclosureOn = aiDisclosureEnabled(pc);
  const honorReplyTo = (pc.honorReplyTo || EMAIL_DEFAULTS.honorReplyTo) === "true";
  const threadAudience = repliesToThread(pc);
  // Choosing the thread audience preselects what it requires (actWhen
  // addressed); going back to the sender drops the keys only the thread reads,
  // which the backend refuses otherwise.
  const setAudience = (next: string) => {
    const updated: Record<string, string> = { ...pc, replyAudience: next };
    if (next === "thread") updated.actWhen = "addressed";
    onChange(withEmailFixedKeys(updated));
  };
  // The other mode's keys go at once: the backend refuses them, and a hidden
  // field must not keep a value the user can no longer see.
  const setMode = (next: string) => onChange(withEmailFixedKeys({ ...pc, mode: next }));
  // The other transport's keys go at once, and Graph always moves processed mail.
  // S/MIME goes with the relay it signs for: Graph hides it and the backend refuses it.
  const setTransport = (next: string) => {
    const switched: Record<string, string> = { ...pc, transport: next };
    if (next === "graph" && !(pc.processedAction ?? "").startsWith("move:")) switched.processedAction = EMAIL_GRAPH_DEFAULT_MOVE;
    onChange(withEmailFixedKeys(switched));
    if (next === "graph" && emailControl?.smime) onEmailControlChange?.(withSmime(emailControl, {}));
  };
  const setDisclosure = (on: boolean) => {
    const next = { ...pc };
    if (on) delete next.aiDisclosure;
    else next.aiDisclosure = "";
    onChange(next);
  };
  const correlateThreads = (pc.correlateThreads || EMAIL_DEFAULTS.correlateThreads) === "true";
  const stripQuotedHistory = (pc.stripQuotedHistory || EMAIL_DEFAULTS.stripQuotedHistory) !== "false";

  return (
    <div className="space-y-4" data-testid="email-platform-fields">
      <div className="space-y-1">
        <label htmlFor={`${uid}-mode`} className={labelClass}>{t("emailChannel.mode", "Mode")}</label>
        <select id={`${uid}-mode`} data-testid="email-mode" className={selectClass} value={mode} onChange={(e) => setMode(e.target.value)}>
          {EMAIL_MODES.map((m) => (
            <option key={m} value={m}>
              {m === "trigger" ? t("emailChannel.modeTrigger", "Trigger: mail starts agent turns, nothing is sent back") : t("emailChannel.modeConversation", "Conversation: the agent replies in the thread")}
            </option>
          ))}
        </select>
      </div>
      <div className="flex items-start gap-2 rounded-lg border border-primary/20 bg-primary/5 p-3 text-xs" data-testid="email-mode-note">
        <Info className="mt-0.5 h-4 w-4 shrink-0 text-primary" aria-hidden="true" />
        <div className="space-y-0.5">
          <p>
            {conversation && threadAudience
              ? t("emailChannel.modeNoteConversationThread", "Conversation mode: the agent replies in the mail thread over SMTP, to the sender whose address DKIM/DMARC authenticated (with Reply to the Reply-To address switched on: to the mail's single Reply-To instead, which DMARC does not cover). With the thread audience, the answered mail's other To and Cc recipients that match the allowed recipients are copied — never anyone the model names.")
              : conversation
              ? t(
                  "emailChannel.modeNoteConversation",
                  "Conversation mode: the agent replies in the mail thread over SMTP, to the sender whose address DKIM/DMARC authenticated (with Reply to the Reply-To address switched on: to the mail's single Reply-To instead, which DMARC does not cover) — never to Cc, never to anyone the model names.",
                )
              : t("emailChannel.modeNote", "Trigger mode: mail starts agent turns; no reply is ever sent.")}
          </p>
          <p className="font-mono text-muted-foreground">mode: {mode} · transport: {transport}</p>
        </div>
      </div>

      {isOpenTrigger(pc) && (
        <div
          className="flex items-start gap-2 rounded-lg border border-warning/40 bg-warning/5 p-3 text-xs"
          role="alert"
          data-testid="email-open-trigger-warning"
        >
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
          <span>
            {t(
              "emailChannel.openTriggerWarning",
              "Anyone on the internet can make this agent run: there is no sender allowlist, and mail that fails DKIM/DMARC alignment is processed. Add allowed senders or require authentication.",
            )}
          </span>
        </div>
      )}

      {/* Mailbox */}
      <div className="space-y-1">
        <label htmlFor={`${uid}-transport`} className={labelClass}>{t("emailChannel.transport", "Transport")}</label>
        <select id={`${uid}-transport`} data-testid="email-transport" className={selectClass} value={transport} onChange={(e) => setTransport(e.target.value)}>
          {EMAIL_TRANSPORTS.map((tr) => (
            <option key={tr} value={tr}>
              {tr === "imap"
                ? t("emailChannel.transportImap", "IMAP and SMTP")
                : t("emailChannel.transportGraph", "Microsoft Graph (Exchange Online)")}
            </option>
          ))}
        </select>
      </div>
      <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
        <div className="space-y-1">
          <label htmlFor={`${uid}-connection`} className={labelClass}>{t("emailChannel.connection", "Connection")}</label>
          <Input
            id={`${uid}-connection`}
            data-testid="email-connection"
            list={`${uid}-connection-names`}
            value={pc.connection ?? ""}
            onChange={(e) => set("connection", e.target.value)}
            placeholder="exchange-mailbox"
          />
          <datalist id={`${uid}-connection-names`}>
            {connectionNames.map((n) => (<option key={n} value={n} />))}
          </datalist>
          <p className={hintClass}>
            {graph
              ? t("emailChannel.graphConnectionHint", "Required. The name of an OAUTH2_CLIENT_CREDENTIALS connection to Microsoft Graph (a certificate, or a client secret) whose allowlist contains https://graph.microsoft.com.")
              : t("emailChannel.connectionHint", "Required. The name of an OAUTH2_CLIENT_CREDENTIALS (XOAUTH2) or BASIC (app password) connection, or of a MAILBOX-bound OAUTH2_AUTHORIZATION_CODE connection on which this address is linked (Google Workspace). Its allowlist must contain imaps://<host> or imap://<host>:143.")}
          </p>
          {problemFor("connectionRequired", "connectionReference")}
          {mailboxConnection && mailboxGrants.isSuccess && mailboxAddress && (
            <p
              className={`text-[10px] ${mailboxGrant?.usable ? "text-muted-foreground" : "text-warning"}`}
              data-testid={mailboxGrant?.usable ? "email-mailbox-linked" : "email-mailbox-not-linked"}
            >
              {mailboxGrant?.usable
                ? t("emailChannel.mailboxLinked", "This mailbox is linked to the connection.")
                : t(
                    "emailChannel.mailboxNotLinked",
                    "This mailbox is not linked to the connection yet, so it cannot be read. Link it under Connections → Mailbox grants.",
                  )}
            </p>
          )}
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-address`} className={labelClass}>{t("emailChannel.address", "Mailbox address")}</label>
          <Input id={`${uid}-address`} data-testid="email-address" value={pc.address ?? ""} onChange={(e) => set("address", e.target.value)} placeholder="invoices@example.com" />
          <p className={hintClass}>{t("emailChannel.addressHint", "Required. Each mailbox can belong to one integration only.")}</p>
          {problemFor("addressRequired", "addressInvalid")}
        </div>
        {graph ? (
          <>
            <div className="space-y-1">
              <label htmlFor={`${uid}-mailbox`} className={labelClass}>{t("emailChannel.mailbox", "Graph mailbox")}</label>
              <Input id={`${uid}-mailbox`} data-testid="email-mailbox" value={pc.mailbox ?? ""} onChange={(e) => set("mailbox", e.target.value)} placeholder={pc.address || "invoices@example.com"} />
              <p className={hintClass}>{t("emailChannel.mailboxHint", "Optional. The user principal name or object id to read, when it differs from the mailbox address.")}</p>
              {problemFor("mailboxInvalid")}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-canary`} className={labelClass}>{t("emailChannel.canaryMailbox", "Canary mailbox")}</label>
              <Input id={`${uid}-canary`} data-testid="email-canary-mailbox" value={pc.canaryMailbox ?? ""} onChange={(e) => set("canaryMailbox", e.target.value)} placeholder="ceo@example.com" />
              <p className={hintClass}>{t("emailChannel.canaryMailboxHint", "Recommended. A mailbox the app must not be able to read; saving warns if it can.")}</p>
              {problemFor("canaryInvalid", "canarySameMailbox")}
            </div>
          </>
        ) : (
          <>
        <div className="space-y-1">
          <label htmlFor={`${uid}-host`} className={labelClass}>{t("emailChannel.host", "IMAP host")}</label>
          <Input id={`${uid}-host`} data-testid="email-host" value={pc.host ?? ""} onChange={(e) => set("host", e.target.value)} placeholder="outlook.office365.com" />
          {problemFor("hostRequired", "hostIpLiteral", "hostInvalid")}
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-port`} className={labelClass}>{t("emailChannel.port", "Port")}</label>
          <select id={`${uid}-port`} data-testid="email-port" className={selectClass} value={pc.port || EMAIL_DEFAULTS.port} onChange={(e) => set("port", e.target.value)}>
            {EMAIL_PORTS.map((p) => (
              <option key={p} value={p}>
                {p === "993" ? "993 (TLS)" : "143 (STARTTLS)"}
              </option>
            ))}
          </select>
          {problemFor("port")}
        </div>
          </>
        )}
        <div className="space-y-1">
          <label htmlFor={`${uid}-folder`} className={labelClass}>{t("emailChannel.folder", "Folder")}</label>
          <Input id={`${uid}-folder`} data-testid="email-folder" value={pc.folder ?? ""} onChange={(e) => set("folder", e.target.value)} placeholder={EMAIL_DEFAULTS.folder} />
        </div>
        <div className="space-y-1">
          <label htmlFor={`${uid}-processed`} className={labelClass}>{t("emailChannel.processedAction", "After processing")}</label>
          <div className="flex gap-2">
            <select
              id={`${uid}-processed`}
              data-testid="email-processed-action"
              className={selectClass}
              value={isMove ? "move" : "flag"}
              onChange={(e) => set("processedAction", e.target.value === "move" ? "move:" : "flag")}
            >
              {!graph && <option value="flag">{t("emailChannel.processedFlag", "Flag it ($EddiProcessed)")}</option>}
              <option value="move">{t("emailChannel.processedMove", "Move it to a folder")}</option>
            </select>
            {isMove && (
              <Input
                aria-label={t("emailChannel.moveFolder", "Target folder")}
                data-testid="email-move-folder"
                value={processedAction.slice("move:".length)}
                onChange={(e) => set("processedAction", `move:${e.target.value}`)}
                placeholder="Processed"
              />
            )}
          </div>
          <p className={hintClass}>{t("emailChannel.processedHint", "Mail is never deleted.")}</p>
          {problemFor("moveFolderRequired", "graphMoveRequired")}
        </div>
      </div>

      {/* Who may trigger */}
      <div className="space-y-3 border-t border-border/50 pt-3">
        <p className="text-xs font-semibold text-muted-foreground">{t("emailChannel.sendersSection", "Senders")}</p>
        <label className="flex items-start gap-2 text-xs">
          <input
            type="checkbox"
            data-testid="email-require-authentication"
            className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
            checked={requireAuthentication}
            disabled={conversation}
            onChange={(e) => set("requireAuthentication", e.target.checked ? "true" : "false")}
          />
          <span>
            <span className="font-medium">{t("emailChannel.requireAuthentication", "Require authenticated senders (DKIM/DMARC)")}</span>
            <span className="block text-[10px] text-muted-foreground">
              {conversation
                ? t("emailChannel.requireAuthenticationConversationHint", "Always on in conversation mode: {{productName}} never answers a sender whose address may be forged.")
                : t("emailChannel.requireAuthenticationHint", "When off, mail that fails DKIM/DMARC alignment still runs a turn, under a one-off anonymous identity with no memory.")}
            </span>
          </span>
        </label>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          {senderLists ?? (
            <>
              <div className="space-y-1">
                <label htmlFor={`${uid}-allow`} className={labelClass}>{t("emailChannel.senderAllowlist", "Allowed senders")}</label>
                <Input id={`${uid}-allow`} data-testid="email-sender-allowlist" value={pc.senderAllowlist ?? ""} onChange={(e) => set("senderAllowlist", e.target.value)} placeholder="*@example.com, ap@partner.com" />
                <p className={hintClass}>{t("emailChannel.senderAllowlistHint", "Recommended. Comma-separated: user@domain, *@domain or *@*.domain.")}</p>
                {problemFor("senderAllowlist")}
              </div>
              <div className="space-y-1">
                <label htmlFor={`${uid}-block`} className={labelClass}>{t("emailChannel.senderBlocklist", "Blocked senders")}</label>
                <Input id={`${uid}-block`} data-testid="email-sender-blocklist" value={pc.senderBlocklist ?? ""} onChange={(e) => set("senderBlocklist", e.target.value)} placeholder="*@*.spam.example" />
                {problemFor("senderBlocklist")}
              </div>
            </>
          )}
          <div className="space-y-1">
            <label htmlFor={`${uid}-identity`} className={labelClass}>{t("emailChannel.identityMode", "Identity")}</label>
            <select id={`${uid}-identity`} data-testid="email-identity-mode" className={selectClass} value={pc.identityMode || EMAIL_DEFAULTS.identityMode} onChange={(e) => set("identityMode", e.target.value)}>
              {EMAIL_IDENTITY_MODES.map((m) => (
                <option key={m} value={m}>
                  {m === "perSender" ? t("emailChannel.identityPerSender", "One user per sender") : t("emailChannel.identityIntegration", "One user for the whole integration")}
                </option>
              ))}
            </select>
          </div>
          {!conversation && (
          <label className="flex items-start gap-2 text-xs sm:pt-5">
            <input
              type="checkbox"
              data-testid="email-correlate-threads"
              className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
              checked={correlateThreads}
              onChange={(e) => set("correlateThreads", e.target.checked ? "true" : "false")}
            />
            <span>
              <span className="font-medium">{t("emailChannel.correlateThreads", "Continue threads")}</span>
              <span className="block text-[10px] text-muted-foreground">
                {t("emailChannel.correlateThreadsHint", "A reply in a thread from the same authenticated sender continues that sender's conversation; anyone else starts their own.")}
              </span>
            </span>
          </label>
          )}
        </div>
      </div>

      {/* When a mail runs at all */}
      <div className="space-y-3 border-t border-border/50 pt-3" data-testid="email-addressing-section">
        <p className="text-xs font-semibold text-muted-foreground">{t("emailChannel.addressingSection", "Addressing")}</p>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div className="space-y-1">
            <label htmlFor={`${uid}-act-when`} className={labelClass}>{t("emailChannel.actWhen", "Act on")}</label>
            <select
              id={`${uid}-act-when`}
              data-testid="email-act-when"
              className={selectClass}
              value={pc.actWhen?.trim().toLowerCase() || EMAIL_DEFAULTS.actWhen}
              onChange={(e) => set("actWhen", e.target.value)}
            >
              {EMAIL_ACT_WHEN.map((m) => (
                <option key={m} value={m}>
                  {m === "addressed"
                    ? t("emailChannel.actWhenAddressed", "Only mail that addresses {{productName}}")
                    : t("emailChannel.actWhenAlways", "Every mail")}
                </option>
              ))}
            </select>
            <p className={hintClass}>
              {t(
                "emailChannel.actWhenHint",
                "Addressed: a reply to a mail {{productName}} sent, a mention of a target (@finance) in the sender's own text, or the mailbox newly in To. Anything else — the mailbox only in Cc of someone's thread — is recorded as not addressed and runs nothing. A noise filter: who may make an agent act is still decided by the sender settings. Only the To a sender's mail provider signs counts: where a provider does not sign To, a first mail to the mailbox is not addressed and gets no answer.",
              )}
            </p>
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-aliases`} className={labelClass}>{t("emailChannel.aliases", "Aliases")}</label>
            <Input
              id={`${uid}-aliases`}
              data-testid="email-aliases"
              value={pc.aliases ?? ""}
              onChange={(e) => set("aliases", e.target.value)}
              placeholder="ap@example.com, finance-list@example.com"
            />
            <p className={hintClass}>
              {t(
                "emailChannel.aliasesHint",
                "Other addresses that deliver to this mailbox (an alias, a distribution list), comma-separated, at most 20. They count as the mailbox's own: mail to them addresses it, mail from them is ignored.",
              )}
            </p>
            {problemFor("aliasesTooMany", "aliasesInvalid", "aliasIsAddress")}
          </div>
        </div>
      </div>

      {/* Sending: the SMTP relay (replies in conversation mode, the self-test in both) and S/MIME signing. */}
      <div className="space-y-3 border-t border-border/50 pt-3" data-testid="email-sending-section">
        <p className="text-xs font-semibold text-muted-foreground">{t("emailChannel.sendingSection", "Sending (SMTP)")}</p>
        {!conversation && !graph && (
          <p className={hintClass} data-testid="email-smtp-trigger-hint">
            {t(
              "emailChannel.smtpTriggerHint",
              "Optional in trigger mode, which never replies: the relay is used only for the sending-health self-test.",
            )}
          </p>
        )}
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          {!graph && (
          <>
          <div className="space-y-1">
            <label htmlFor={`${uid}-smtp-host`} className={labelClass}>{t("emailChannel.smtpHost", "SMTP host")}</label>
            <Input id={`${uid}-smtp-host`} data-testid="email-smtp-host" value={pc.smtpHost ?? ""} onChange={(e) => set("smtpHost", e.target.value)} placeholder="smtp.office365.com" />
            <p className={hintClass}>
              {conversation
                ? t("emailChannel.smtpHostHint", "Required. The connection's allowlist must also contain smtp://<host>:587 or smtps://<host>; the same credential logs in.")
                : t("emailChannel.smtpHostHintOptional", "The connection's allowlist must also contain smtp://<host>:587 or smtps://<host>; the same credential logs in.")}
            </p>
            {problemFor("smtpHostRequired", "smtpHostIpLiteral", "smtpHostInvalid")}
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-smtp-port`} className={labelClass}>{t("emailChannel.smtpPort", "SMTP port")}</label>
            <select id={`${uid}-smtp-port`} data-testid="email-smtp-port" className={selectClass} value={pc.smtpPort || EMAIL_DEFAULTS.smtpPort} onChange={(e) => set("smtpPort", e.target.value)}>
              {EMAIL_SMTP_PORTS.map((p) => (
                <option key={p} value={p}>
                  {p === "587" ? "587 (STARTTLS)" : "465 (TLS)"}
                </option>
              ))}
            </select>
            {problemFor("smtpPort")}
          </div>
          </>
          )}
          <div className="space-y-1">
            <label htmlFor={`${uid}-from-name`} className={labelClass}>{t("emailChannel.fromName", "Sender name")}</label>
            <Input id={`${uid}-from-name`} data-testid="email-from-name" value={pc.fromName ?? ""} onChange={(e) => set("fromName", e.target.value)} placeholder="Contoso Support" />
            <p className={hintClass}>{t("emailChannel.fromNameHint", "Shown next to the mailbox address on every reply.")}</p>
            {problemFor("fromNameInvalid")}
          </div>
        </div>
        {onEmailControlChange && !graph && (
          <div className="space-y-3" data-testid="email-smime-section">
            <p className="text-xs font-semibold text-muted-foreground">{t("emailChannel.smimeSection", "S/MIME signing")}</p>
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div className="space-y-1">
                <label htmlFor={`${uid}-smime-sign`} className={labelClass}>{t("emailChannel.smimeSign", "Sign outgoing mail")}</label>
                <select
                  id={`${uid}-smime-sign`}
                  data-testid="email-smime-sign"
                  className={selectClass}
                  value={String(sign)}
                  onChange={(e) =>
                    setSmime({ sign: e.target.value === "required" ? "required" : e.target.value === "false" ? false : true })
                  }
                >
                  <option value="true">{t("emailChannel.smimeSignOn", "On — sign when a certificate is configured (default)")}</option>
                  <option value="required">{t("emailChannel.smimeSignRequired", "Required — never send unsigned mail")}</option>
                  <option value="false">{t("emailChannel.smimeSignOff", "Off")}</option>
                </select>
                <p className={hintClass}>
                  {sign === "required"
                    ? t("emailChannel.smimeSignRequiredHint", "A missing, expired or mismatched certificate holds outgoing mail and tells the owners; nothing goes out unsigned.")
                    : t("emailChannel.smimeSignHint", "Recipients' mail clients show signed mail as coming from this mailbox. Mail the system mailer sends (owner notices) is not signed.")}
                </p>
              </div>
              <div className="space-y-1">
                <label htmlFor={`${uid}-smime-connection`} className={labelClass}>{t("emailChannel.smimeConnection", "Signing certificate connection")}</label>
                <Input
                  id={`${uid}-smime-connection`}
                  data-testid="email-smime-connection"
                  list={`${uid}-smime-connection-names`}
                  value={smimeConnection}
                  disabled={sign === false}
                  onChange={(e) => setSmime({ connection: e.target.value })}
                  placeholder="mailbox-smime"
                />
                <datalist id={`${uid}-smime-connection-names`}>
                  {smimeConnectionNames.map((n) => (<option key={n} value={n} />))}
                </datalist>
                <p className={hintClass}>
                  {t("emailChannel.smimeConnectionHint", "The name of an SMIME_SIGNING connection holding a certificate issued to the mailbox address; its allowlist must contain the SMTP origin.")}
                </p>
                {controlProblemFor("smimeConnectionRequired", "smimeConnectionInvalid", "smimeNeedsSmtpHost")}
              </div>
            </div>
          </div>
        )}
      </div>

      {conversation && (
        <div className="space-y-3 border-t border-border/50 pt-3" data-testid="email-replies-section">
          <p className="text-xs font-semibold text-muted-foreground">{t("emailChannel.repliesSection", "Replies")}</p>
          {graph && (
            <p className={hintClass} data-testid="email-graph-send-note">
              {t("emailChannel.graphSendNote", "Replies are sent from the mailbox through Microsoft Graph (sendMail) and kept in its Sent Items; no SMTP server is involved.")}
            </p>
          )}
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1">
              <label htmlFor={`${uid}-participants`} className={labelClass}>{t("emailChannel.threadParticipants", "Who may continue a thread")}</label>
              <select
                id={`${uid}-participants`}
                data-testid="email-thread-participants"
                className={selectClass}
                value={pc.threadParticipants || EMAIL_DEFAULTS.threadParticipants}
                onChange={(e) => set("threadParticipants", e.target.value)}
              >
                {EMAIL_THREAD_PARTICIPANTS.map((m) => (
                  <option key={m} value={m}>
                    {m === "originalSenderOnly"
                      ? t("emailChannel.participantsOriginal", "Only the sender who started it")
                      : t("emailChannel.participantsAny", "Also authenticated addresses its replies went to")}
                  </option>
                ))}
              </select>
              <p className={hintClass}>
                {t("emailChannel.threadParticipantsHint", "Anyone else who answers with the thread's Message-ID (they travel in every forward) starts a conversation of their own.")}
              </p>
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-max-replies`} className={labelClass}>{t("emailChannel.maxRepliesPerThreadPerHour", "Replies per thread per hour")}</label>
              <Input
                id={`${uid}-max-replies`}
                data-testid="email-max-replies"
                inputMode="numeric"
                value={pc.maxRepliesPerThreadPerHour ?? ""}
                onChange={(e) => set("maxRepliesPerThreadPerHour", e.target.value)}
                placeholder={EMAIL_DEFAULTS.maxRepliesPerThreadPerHour}
              />
              <p className={hintClass}>{t("emailChannel.maxRepliesHint", "A loop brake: once a thread has had this many replies in the last hour, further replies are not sent (they are dropped, not delayed), and the owners are told.")}</p>
              {problemFor("maxRepliesPerThreadPerHour")}
            </div>
          </div>
          <label className="flex items-start gap-2 text-xs">
            <input
              type="checkbox"
              data-testid="email-honor-reply-to"
              className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
              checked={honorReplyTo}
              onChange={(e) => set("honorReplyTo", e.target.checked ? "true" : "")}
            />
            <span>
              <span className="font-medium">{t("emailChannel.honorReplyTo", "Reply to the Reply-To address")}</span>
              <span className="block text-[10px] text-muted-foreground">
                {t("emailChannel.honorReplyToHint", "Only for a web form that sends on behalf of its visitors. Otherwise replies always go to the authenticated From.")}
              </span>
            </span>
          </label>
          {honorReplyTo && (
            <div className="flex items-start gap-2 rounded-lg border border-warning/40 bg-warning/5 p-3 text-xs" role="alert" data-testid="email-honor-reply-to-warning">
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
              <span>
                {t(
                  "emailChannel.honorReplyToWarning",
                  "DMARC does not authenticate the Reply-To: anyone who can send authenticated mail from an allowed domain decides where the agent's reply goes.",
                )}
              </span>
            </div>
          )}
          <div className="space-y-3 rounded-lg border border-border/50 p-3" data-testid="email-reply-audience-section">
            <div className="space-y-1">
              <label htmlFor={`${uid}-reply-audience`} className={labelClass}>{t("emailChannel.replyAudience", "Who reads a reply")}</label>
              <select
                id={`${uid}-reply-audience`}
                data-testid="email-reply-audience"
                className={selectClass}
                value={threadAudience ? "thread" : "sender"}
                onChange={(e) => setAudience(e.target.value)}
              >
                {EMAIL_REPLY_AUDIENCES.map((a) => (
                  <option key={a} value={a}>
                    {a === "thread"
                      ? t("emailChannel.replyAudienceThread", "The sender, and the thread's internal recipients")
                      : t("emailChannel.replyAudienceSender", "The sender only")}
                  </option>
                ))}
              </select>
              <p className={hintClass}>
                {t(
                  "emailChannel.replyAudienceHint",
                  "The reply goes To the authenticated sender, or to the single Reply-To address when “Reply to the Reply-To address” is on. With the thread, the answered mail's other To and Cc recipients that match the allowed recipients are copied — never an address the model names.",
                )}
              </p>
            </div>
            {threadAudience && (
              <>
                <div className="flex items-start gap-2 rounded-lg border border-warning/40 bg-warning/5 p-3 text-xs" role="note" data-testid="email-reply-audience-warning">
                  <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
                  <span>
                    {t(
                      "emailChannel.replyAudienceWarning",
                      "Everyone copied reads what the agent answers, including what its tools looked up. These conversations run without long-term memory, so nothing one person told the agent in an earlier conversation reaches their colleagues. Within the thread, though, the agent answers from the shared conversation, so a reply copied to a colleague can include what an earlier message said.",
                    )}
                  </span>
                </div>
                <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                  <div className="space-y-1">
                    <label htmlFor={`${uid}-reply-allowed`} className={labelClass}>{t("emailChannel.replyAllowedRecipients", "Allowed recipients")}</label>
                    <Input
                      id={`${uid}-reply-allowed`}
                      data-testid="email-reply-allowed-recipients"
                      value={pc.replyAllowedRecipients ?? ""}
                      onChange={(e) => set("replyAllowedRecipients", e.target.value)}
                      placeholder="*@example.com, *@*.example.com"
                    />
                    <p className={hintClass}>
                      {t("emailChannel.replyAllowedRecipientsHint", "Required. Only recipients matching one of these are copied — keep it to your own domains.")}
                    </p>
                    {problemFor("replyAllowedRecipientsRequired", "replyAllowedRecipientsInvalid")}
                  </div>
                  <div className="space-y-1">
                    <label htmlFor={`${uid}-list-addresses`} className={labelClass}>{t("emailChannel.listAddresses", "Never copy")}</label>
                    <Input
                      id={`${uid}-list-addresses`}
                      data-testid="email-list-addresses"
                      value={pc.listAddresses ?? ""}
                      onChange={(e) => set("listAddresses", e.target.value)}
                      placeholder="all-staff@example.com"
                    />
                    <p className={hintClass}>
                      {t("emailChannel.listAddressesHint", "Distribution lists and groups: never copied, even when they match the allowed recipients.")}
                    </p>
                    {problemFor("listAddressesInvalid")}
                  </div>
                  <div className="space-y-1">
                    <label htmlFor={`${uid}-max-reply-recipients`} className={labelClass}>{t("emailChannel.maxReplyRecipients", "Most copies")}</label>
                    <Input
                      id={`${uid}-max-reply-recipients`}
                      data-testid="email-max-reply-recipients"
                      inputMode="numeric"
                      value={pc.maxReplyRecipients ?? ""}
                      onChange={(e) => set("maxReplyRecipients", e.target.value)}
                      placeholder={EMAIL_DEFAULTS.maxReplyRecipients}
                    />
                    <p className={hintClass}>
                      {t("emailChannel.maxReplyRecipientsHint", "1–50. A mail with more allowed recipients than this is answered to the sender alone.")}
                    </p>
                    {problemFor("maxReplyRecipients")}
                  </div>
                </div>
                {problemFor("replyAudienceNeedsAddressed")}
                {problemFor("replyAudienceIdentityMode")}
              </>
            )}
          </div>
          <label className="flex items-start gap-2 text-xs">
            <input
              type="checkbox"
              data-testid="email-ai-disclosure-enabled"
              className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
              checked={disclosureOn}
              onChange={(e) => setDisclosure(e.target.checked)}
            />
            <span className="font-medium">{t("emailChannel.aiDisclosureEnabled", "Say in every reply that an AI wrote it")}</span>
          </label>
          {disclosureOn ? (
            <div className="space-y-1">
              <label htmlFor={`${uid}-disclosure`} className={labelClass}>{t("emailChannel.aiDisclosure", "AI disclosure")}</label>
              <Input
                id={`${uid}-disclosure`}
                data-testid="email-ai-disclosure"
                value={pc.aiDisclosure ?? ""}
                onChange={(e) => set("aiDisclosure", e.target.value)}
                placeholder={EMAIL_DEFAULT_AI_DISCLOSURE}
              />
              <p className={hintClass}>{t("emailChannel.aiDisclosureHint", "Appended after the reply. Empty uses the default shown.")}</p>
              {problemFor("aiDisclosureTooLong")}
            </div>
          ) : (
            <div className="flex items-start gap-2 rounded-lg border border-warning/40 bg-warning/5 p-3 text-xs" role="alert" data-testid="email-ai-disclosure-warning">
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
              <span>
                {t(
                  "emailChannel.aiDisclosureWarning",
                  "Replies will not say that an AI wrote them. Transparency rules such as the EU AI Act expect people to know they are talking to an AI.",
                )}
              </span>
            </div>
          )}
          <div className="space-y-1">
            <label htmlFor={`${uid}-reply-template`} className={labelClass}>{t("emailChannel.replyTemplate", "Reply template")}</label>
            <textarea
              id={`${uid}-reply-template`}
              data-testid="email-reply-template"
              rows={3}
              className="w-full rounded-lg border border-border bg-background px-3 py-2 font-mono text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary"
              value={pc.replyTemplate ?? ""}
              onChange={(e) => set("replyTemplate", e.target.value)}
              placeholder={EMAIL_DEFAULT_REPLY_TEMPLATE}
            />
            <p className={hintClass}>
              {t("emailChannel.replyTemplateHint", "Wraps the agent's answer, which is inserted as text and never run as a template. Variables:")}{" "}
              <span className="font-mono">{EMAIL_REPLY_TEMPLATE_VARIABLES.map((v) => `{${v}}`).join(" ")}</span>
            </p>
            {problemFor("replyTemplateTooLong")}
          </div>
        </div>
      )}

      <details open={advancedOpen} className="group space-y-3 border-t border-border/50 pt-3" data-testid="email-advanced">
        <summary className="cursor-pointer text-xs font-semibold text-muted-foreground">{t("emailChannel.advancedSection", "Content, attachments and limits")}</summary>
        <div className="mt-3 space-y-3">
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1">
              <label htmlFor={`${uid}-attachments`} className={labelClass}>{t("emailChannel.attachments", "Attachments")}</label>
              <select id={`${uid}-attachments`} data-testid="email-attachments" className={selectClass} value={attachments} onChange={(e) => set("attachments", e.target.value)}>
                {EMAIL_ATTACHMENT_MODES.map((m) => (
                  <option key={m} value={m}>
                    {m === "drop"
                      ? t("emailChannel.attachmentsDrop", "Drop them")
                      : m === "metadata"
                        ? t("emailChannel.attachmentsMetadata", "Pass name, type and size only")
                        : t("emailChannel.attachmentsStore", "Store them")}
                  </option>
                ))}
              </select>
              <p className={hintClass}>{t("emailChannel.attachmentsHint", "Executables are never stored and archives are never expanded.")}</p>
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-mime`} className={labelClass}>{t("emailChannel.attachmentMimeTypes", "Allowed attachment types")}</label>
              <Input id={`${uid}-mime`} data-testid="email-attachment-mime-types" value={pc.attachmentMimeTypes ?? ""} onChange={(e) => set("attachmentMimeTypes", e.target.value)} placeholder="application/pdf, image/*" />
              <p className={hintClass}>{t("emailChannel.attachmentMimeTypesHint", "Comma-separated type/subtype or type/*. Required when attachments are stored.")}</p>
              {problemFor("mimeTypesRequired", "mimeTypesInvalid")}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-maxbytes`} className={labelClass}>{t("emailChannel.maxMessageBytes", "Maximum message size (bytes)")}</label>
              <Input id={`${uid}-maxbytes`} data-testid="email-max-message-bytes" inputMode="numeric" value={pc.maxMessageBytes ?? ""} onChange={(e) => set("maxMessageBytes", e.target.value)} placeholder={EMAIL_DEFAULTS.maxMessageBytes} />
              {problemFor("maxMessageBytes")}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-poll`} className={labelClass}>{t("emailChannel.pollSeconds", "Poll interval (seconds)")}</label>
              <Input id={`${uid}-poll`} data-testid="email-poll-seconds" inputMode="numeric" value={pc.pollSeconds ?? ""} onChange={(e) => set("pollSeconds", e.target.value)} placeholder={EMAIL_DEFAULTS.pollSeconds} />
              {problemFor("pollSeconds")}
            </div>
          </div>
          <label className="flex items-start gap-2 text-xs">
            <input
              type="checkbox"
              data-testid="email-strip-quoted-history"
              className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
              checked={stripQuotedHistory}
              onChange={(e) => set("stripQuotedHistory", e.target.checked ? "true" : "false")}
            />
            <span className="font-medium">{t("emailChannel.stripQuotedHistory", "Remove quoted earlier messages from the text")}</span>
          </label>
          <div className="space-y-1">
            <label htmlFor={`${uid}-template`} className={labelClass}>{t("emailChannel.inputTemplate", "Input template")}</label>
            <textarea
              id={`${uid}-template`}
              data-testid="email-input-template"
              rows={5}
              className="w-full rounded-lg border border-border bg-background px-3 py-2 font-mono text-xs text-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-primary"
              value={pc.inputTemplate ?? ""}
              onChange={(e) => set("inputTemplate", e.target.value)}
              placeholder={EMAIL_DEFAULT_INPUT_TEMPLATE}
            />
            <p className={hintClass}>
              {t("emailChannel.inputTemplateHint", "The turn's input text; empty uses the default shown. Variables:")}{" "}
              <span className="font-mono">{EMAIL_TEMPLATE_VARIABLES.map((v) => `{${v}}`).join(" ")}</span>
            </p>
            {problemFor("inputTemplateTooLong")}
          </div>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="space-y-1">
              <label htmlFor={`${uid}-turns`} className={labelClass}>{t("emailChannel.maxTurnsPerSenderPerDay", "Turns per sender per day")}</label>
              <Input id={`${uid}-turns`} data-testid="email-max-turns" inputMode="numeric" value={pc.maxTurnsPerSenderPerDay ?? ""} onChange={(e) => set("maxTurnsPerSenderPerDay", e.target.value)} placeholder={EMAIL_DEFAULTS.maxTurnsPerSenderPerDay} />
              <p className={hintClass}>{t("emailChannel.maxTurnsHint", "0 means no limit.")}</p>
              {problemFor("maxTurnsPerSenderPerDay")}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-budget`} className={labelClass}>{t("emailChannel.dailyCostBudgetUsd", "Daily cost budget (USD)")}</label>
              <Input id={`${uid}-budget`} data-testid="email-daily-budget" inputMode="decimal" value={pc.dailyCostBudgetUsd ?? ""} onChange={(e) => set("dailyCostBudgetUsd", e.target.value)} placeholder="5.00" />
              <p className={hintClass}>{t("emailChannel.dailyCostBudgetHint", "Empty means no budget. Mail over budget stays in the mailbox for the next day.")}</p>
              {problemFor("dailyCostBudgetUsd")}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-turns-all`} className={labelClass}>{t("emailChannel.maxTurnsPerDay", "Turns per day, all senders")}</label>
              <Input id={`${uid}-turns-all`} data-testid="email-max-turns-per-day" inputMode="numeric" value={pc.maxTurnsPerDay ?? ""} onChange={(e) => set("maxTurnsPerDay", e.target.value)} placeholder="1000" />
              <p className={hintClass}>{t("emailChannel.maxTurnsPerDayHint", "Mail beyond it waits in the mailbox for the next UTC day and the owners are told. 0 means no limit. Empty: 1000 in conversation mode without an allowlist, otherwise no limit.")}</p>
              {problemFor("maxTurnsPerDay")}
            </div>
            <div className="space-y-1">
              <label htmlFor={`${uid}-bounce-domains`} className={labelClass}>{t("emailChannel.trustedBounceDomains", "Domains trusted for delivery reports")}</label>
              <Input id={`${uid}-bounce-domains`} data-testid="email-trusted-bounce-domains" value={pc.trustedBounceDomains ?? ""} onChange={(e) => set("trustedBounceDomains", e.target.value)} placeholder="relay.example.com" />
              <p className={hintClass}>{t("emailChannel.trustedBounceDomainsHint", "Comma-separated, for example the domain of a mail relay. Delivery reports from the recipient's own domain, this mailbox's domain and its SMTP provider's own domain are always believed; add the domain of a relay whose reports come from other servers.")}</p>
              {problemFor("trustedBounceDomainsInvalid")}
            </div>
          </div>
          <div className="space-y-1">
            <label className="flex items-start gap-2 text-xs">
              <input
                type="checkbox"
                data-testid="email-require-signed-recipient"
                className="mt-0.5 h-3.5 w-3.5 rounded border-input accent-primary"
                checked={(pc.requireSignedRecipient ?? "").trim().toLowerCase() === "true"}
                onChange={(e) => set("requireSignedRecipient", e.target.checked ? "true" : "")}
              />
              <span className="font-medium">{t("emailChannel.requireSignedRecipient", "Only mail written to this mailbox")}</span>
            </label>
            <p className={hintClass}>{t("emailChannel.requireSignedRecipientHint", "On: a mail runs only when the To or Cc its sender signed names this mailbox, one of its aliases or an address below. Leave it off if mail reaches this mailbox by Bcc or through a list you have not named. Off: such mail runs, but without the extra rights of a sender role.")}</p>
            {problemFor("signedRecipientNeedsAuthentication")}
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-accepted`} className={labelClass}>{t("emailChannel.acceptedRecipients", "Other addresses that deliver here")}</label>
            <Input id={`${uid}-accepted`} data-testid="email-accepted-recipients" value={pc.acceptedRecipients ?? ""} onChange={(e) => set("acceptedRecipients", e.target.value)} placeholder="team@example.com" />
            <p className={hintClass}>{t("emailChannel.acceptedRecipientsHint", "Comma-separated: mailing lists or forwarding addresses whose mail ends up in this mailbox. They count as this mailbox in To and Cc.")}</p>
            {problemFor("acceptedRecipientsInvalid")}
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-owners`} className={labelClass}>{t("emailChannel.ownerNotifyAddresses", "Owner notification addresses")}</label>
            <Input id={`${uid}-owners`} data-testid="email-owner-notify" value={pc.ownerNotifyAddresses ?? ""} onChange={(e) => set("ownerNotifyAddresses", e.target.value)} placeholder="ops@example.com" />
            <p className={hintClass}>{t("emailChannel.ownerNotifyHint", "Up to 5, comma-separated. They get one email a day when the integration stops on a budget, if the system mailer is configured.")}</p>
            {problemFor("ownerNotifyTooMany", "ownerNotifyInvalid")}
          </div>
          <div className="space-y-1">
            <label htmlFor={`${uid}-digest`} className={labelClass}>{t("emailChannel.ownerDigest", "Daily mail digest")}</label>
            <select id={`${uid}-digest`} data-testid="email-owner-digest" className={selectClass} value={String(pc.ownerDigest ?? "").trim().toLowerCase() === "daily" ? "daily" : "off"} onChange={(e) => set("ownerDigest", e.target.value === "daily" ? "daily" : "")}>
              <option value="off">{t("emailChannel.ownerDigestOff", "Off")}</option>
              <option value="daily">{t("emailChannel.ownerDigestDaily", "Daily")}</option>
            </select>
            <p className={hintClass}>{t("emailChannel.ownerDigestHint", "Daily: allowed owner addresses get one email a day with the previous UTC day's inbound mail counts by outcome (no addresses or content). Sent only if the system mailer is configured, an owner address passes the recipient domain policy, and the previous day had inbound mail other than loop refusals.")}</p>
          </div>
        </div>
      </details>
    </div>
  );
}

/** Setup and security guidance for an email integration, shown on its detail page. */
export function EmailSecurityNotes({ conversation = false }: { conversation?: boolean }) {
  const { t } = useTranslation();
  return (
    <div className="space-y-2 text-xs text-muted-foreground" data-testid="email-security-notes">
      {conversation && (
        <p className="flex items-start gap-2" data-testid="email-dkim-note">
          <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" aria-hidden="true" />
          <span>
            {t(
              "emailChannel.noteDkim",
              "Replies need a mail server that signs outgoing mail with DKIM for the mailbox's domain, and a DMARC record for that domain — {{productName}} does not sign. Without them replies land in spam or are rejected. Exchange Online and most hosters sign submitted mail once DKIM is enabled for the domain.",
            )}
          </span>
        </p>
      )}
      {conversation && (
        <p className="flex items-start gap-2" data-testid="email-bounce-note">
          <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" aria-hidden="true" />
          <span>
            {t(
              "emailChannel.noteBounces",
              "A reply that bounces permanently puts the address on this integration's suppression list, and {{productName}} sends it nothing more until an administrator clears it (POST /channelstore/channels/<id>/email-suppressions/clear).",
            )}
          </span>
        </p>
      )}
      <p className="flex items-start gap-2">
        <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" aria-hidden="true" />
        <span>{t("emailChannel.noteAllowlist", "Use a sender allowlist. Without one, and with authentication not required, anyone who can send mail can make the agent run.")}</span>
      </p>
      <p className="flex items-start gap-2" data-testid="email-exchange-note">
        <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" aria-hidden="true" />
        <span>
          {t(
            "emailChannel.noteExchange",
            "Exchange Online: use an OAUTH2_CLIENT_CREDENTIALS connection with scope https://outlook.office365.com/.default and allowlist imaps://outlook.office365.com, and grant the app's service principal access to this mailbox only (Add-MailboxPermission). The IMAP.AccessAsApp permission alone does not limit which mailboxes the app can open; the per-mailbox permission is the restriction. Other hosts: a BASIC connection with an app password.",
          )}
        </span>
      </p>
      <p className="flex items-start gap-2">
        <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" aria-hidden="true" />
        <span>{t("emailChannel.noteToolApprovals", "Mail content is untrusted input. If the target agent has tools that change things, require approval for them (hitlConfig.toolApprovals).")}</span>
      </p>
    </div>
  );
}

/** The rule fields of an email target, as the target editor holds them. */
export interface EmailTargetRuleValues {
  mentions?: string[];
  addresses?: string[];
  allowedSenders?: string[];
  consultable?: string[];
}

/**
 * The email-only rules of one target (email v2 plan §7.1): the handles that
 * mention it, the aliases or plus-addresses that address it, and the senders
 * allowed to reach it. Each is a comma-separated list; an emptied field removes
 * the key. The backend normalises and validates them again.
 */
export function EmailTargetRules({
  target,
  index,
  onChange,
}: {
  target: EmailTargetRuleValues;
  index: number;
  onChange: (rules: EmailTargetRuleValues) => void;
}) {
  const { t } = useTranslation();
  const uid = useId();
  // The text as typed: re-joining the parsed list on every keystroke would eat
  // the comma the user is about to follow with the next entry.
  const [text, setText] = useState(() => ({
    mentions: (target.mentions ?? []).join(", "),
    addresses: (target.addresses ?? []).join(", "),
    allowedSenders: (target.allowedSenders ?? []).join(", "),
    consultable: (target.consultable ?? []).join(", "),
  }));
  // A handle is stored without its "@"; people type it with one.
  const entriesOf = (field: keyof EmailTargetRuleValues, value: string) =>
    splitList(field === "mentions" ? value.replace(/(^|[\s,])@/g, "$1") : value);
  // A newer stored version can change a list under this card (a revoked sender). The text then
  // follows it: the old one would show the wrong rule, and the next keystroke would save it back.
  const lists = JSON.stringify(EMAIL_TARGET_RULE_FIELDS.map((field) => target[field] ?? []));
  const [seenLists, setSeenLists] = useState(lists);
  if (lists !== seenLists) {
    setSeenLists(lists);
    setText((prev) => {
      const next = { ...prev };
      for (const field of EMAIL_TARGET_RULE_FIELDS) {
        const stored = target[field] ?? [];
        if (JSON.stringify(entriesOf(field, prev[field])) !== JSON.stringify(stored)) {
          // A separator just typed stays, or the next entry would run into the last one.
          next[field] = stored.join(", ") + (stored.length > 0 && /,\s*$/.test(prev[field]) ? ", " : "");
        }
      }
      return next;
    });
  }
  const update = (field: keyof EmailTargetRuleValues, value: string) => {
    setText((prev) => ({ ...prev, [field]: value }));
    const entries = entriesOf(field, value);
    const next: EmailTargetRuleValues = { ...target };
    if (entries.length === 0) delete next[field];
    else next[field] = entries;
    onChange(next);
  };

  return (
    <div className="space-y-3" data-testid={`email-target-rules-${index}`}>
      <div className="space-y-1">
        <label htmlFor={`${uid}-mentions`} className={labelClass}>{t("emailChannel.targetMentions", "Mentions")}</label>
        <Input
          id={`${uid}-mentions`}
          data-testid={`email-target-mentions-${index}`}
          className="h-8 text-sm"
          value={text.mentions}
          onChange={(e) => update("mentions", e.target.value)}
          placeholder="finance, ap-team"
        />
        <p className={hintClass}>
          {t(
            "emailChannel.targetMentionsHint",
            "Writing @finance in the sender's own text routes the mail here — never in quoted history, a forwarded mail or a signature. Up to 10 per target, unique across targets.",
          )}
        </p>
      </div>
      <div className="space-y-1">
        <label htmlFor={`${uid}-addresses`} className={labelClass}>{t("emailChannel.targetAddresses", "Addresses")}</label>
        <Input
          id={`${uid}-addresses`}
          data-testid={`email-target-addresses-${index}`}
          className="h-8 text-sm"
          value={text.addresses}
          onChange={(e) => update("addresses", e.target.value)}
          placeholder="finance-agent@example.com"
        />
        <p className={hintClass}>
          {t(
            "emailChannel.targetAddressesHint",
            "Mail to one of these in To or Cc routes here first. Each must be an alias of the integration or a plus-address of its mailbox (invoices+finance@…).",
          )}
        </p>
      </div>
      <div className="space-y-1">
        <label htmlFor={`${uid}-allowed`} className={labelClass}>{t("emailChannel.targetAllowedSenders", "Allowed senders for this target")}</label>
        <Input
          id={`${uid}-allowed`}
          data-testid={`email-target-allowed-senders-${index}`}
          className="h-8 text-sm"
          value={text.allowedSenders}
          onChange={(e) => update("allowedSenders", e.target.value)}
          placeholder="*@example.com"
        />
        <p className={hintClass}>
          {t(
            "emailChannel.targetAllowedSendersHint",
            "When set, only authenticated senders matching one of these reach this target, however the mail was routed. Anyone else is refused, never sent to the default target instead. A send-out recipient's answer is exempt.",
          )}
        </p>
      </div>
      <div className="space-y-1">
        <label htmlFor={`${uid}-consultable`} className={labelClass}>{t("emailChannel.targetConsultable", "Can consult")}</label>
        <Input
          id={`${uid}-consultable`}
          data-testid={`email-target-consultable-${index}`}
          className="h-8 text-sm"
          value={text.consultable}
          onChange={(e) => update("consultable", e.target.value)}
          placeholder="legal"
        />
        <p className={hintClass}>
          {t(
            "emailChannel.targetConsultableHint",
            "Names of other agent targets. When a mail this agent answers also names one of them (@legal), the agent may ask it and answer the thread itself. The consulted agent sees only the question, no memory of the sender, and the email channel sends no reply from its conversation. The agent needs converse_with_agent in its built-in tools.",
          )}
        </p>
      </div>
    </div>
  );
}
