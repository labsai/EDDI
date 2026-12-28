import type { TFunction } from "i18next";
import { toast } from "sonner";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import {
  EMAIL_MAX_ALIASES,
  EMAIL_MAX_CONSULTABLE_PER_TARGET,
  EMAIL_MAX_MENTIONS_PER_TARGET,
  EMAIL_MAX_AI_DISCLOSURE_CHARS,
  EMAIL_MAX_FROM_NAME_CHARS,
  EMAIL_MAX_OWNER_ADDRESSES,
  EMAIL_MAX_REPLY_RECIPIENT_PATTERNS,
  EMAIL_MAX_REPLY_TEMPLATE_CHARS,
  EMAIL_MAX_TEMPLATE_CHARS,
  type EmailControlProblem,
  type EmailProblem,
} from "./email-channel";
import type { PolicyConflict, PolicyField } from "./channel-platform-config";

/** "support – Approval before acting, Read-only tools; billing – …", with the labels of the policy fields. */
export function approvalConflictList(conflicts: readonly PolicyConflict[], t: TFunction): string {
  const label: Record<PolicyField, string> = {
    approvalPolicy: t("emailChannel.approval.policyLabel", "Approval before acting"),
    readOnlyTools: t("emailChannel.approval.readOnlyLabel", "Read-only tools"),
    rejectedReply: t("emailChannel.approval.rejectedReplyLabel", "Reply when rejected"),
    sendOutTarget: t("emailChannel.approval.sendOutTarget", "Send-out target (this agent gets sendMail)"),
    allowedSenders: t("emailChannel.targetAllowedSenders", "Allowed senders for this target"),
  };
  return conflicts.map(({ name, fields }) => `${name} – ${fields.map((field) => label[field]).join(", ")}`).join("; ");
}

/** The translated sentence for one `emailControl` problem. */
export function emailControlProblemMessage(problem: EmailControlProblem, t: TFunction): string {
  switch (problem) {
    case "smimeConnectionRequired":
      return t(
        "emailChannel.problem.smimeConnectionRequired",
        "Signing 'required' needs a signing connection: without one every outgoing mail would be held.",
      );
    case "smimeConnectionInvalid":
      return t(
        "emailChannel.problem.smimeConnectionInvalid",
        "A connection name has letters, digits, '.', '_' and '-' only.",
      );
    case "smimeNeedsSmtpHost":
      return t(
        "emailChannel.problem.smimeNeedsSmtpHost",
        "Signing applies to mail sent through the SMTP relay: set an SMTP host, or switch signing off.",
      );
  }
}

/** The title of a self-test finding, by its stable code; unknown codes get none (the text stands alone). */
export function selfTestFindingTitle(code: string, t: TFunction): string | null {
  switch (code) {
    case "dkim.aligned":
      return t("emailChannel.selfTest.finding.dkimAligned", "DKIM signs for your domain");
    case "dkim.unaligned":
      return t("emailChannel.selfTest.finding.dkimUnaligned", "DKIM signs for another domain");
    case "dkim.missing":
      return t("emailChannel.selfTest.finding.dkimMissing", "No DKIM signature");
    case "dkim.inconclusive":
      return t("emailChannel.selfTest.finding.dkimInconclusive", "DKIM: inconclusive inside Microsoft 365");
    case "dkim.failed":
      return t("emailChannel.selfTest.finding.dkimFailed", "DKIM signature does not verify");
    case "dkim.dns-temporary":
      return t("emailChannel.selfTest.finding.dkimDnsTemporary", "DNS lookup failed");
    case "smime.verified":
      return t("emailChannel.selfTest.finding.smimeVerified", "S/MIME signature verified");
    case "smime.missing":
      return t("emailChannel.selfTest.finding.smimeMissing", "Expected an S/MIME signature, none arrived");
    case "smime.off":
      return t("emailChannel.selfTest.finding.smimeOff", "Not S/MIME-signed");
    case "smime.invalid":
      return t("emailChannel.selfTest.finding.smimeInvalid", "S/MIME signature does not verify");
    case "smime.wrong-signer":
      return t("emailChannel.selfTest.finding.smimeWrongSigner", "S/MIME certificate is for another address");
    case "smime.untrusted-root":
      return t("emailChannel.selfTest.finding.smimeUntrustedRoot", "S/MIME signature verified; the root is not publicly trusted");
    case "smime.chain-broken":
      return t("emailChannel.selfTest.finding.smimeChainBroken", "S/MIME signature verified, but the certificate chain is broken");
    case "dmarc.present":
      return t("emailChannel.selfTest.finding.dmarcPresent", "DMARC record published");
    case "dmarc.absent":
      return t("emailChannel.selfTest.finding.dmarcAbsent", "No DMARC record");
    case "dmarc.unknown":
      return t("emailChannel.selfTest.finding.dmarcUnknown", "DMARC could not be checked");
    case "send.failed":
      return t("emailChannel.selfTest.finding.sendFailed", "The test mail could not be sent");
    case "test.expired":
      return t("emailChannel.selfTest.finding.testExpired", "The test mail did not come back");
    default:
      return null;
  }
}

/**
 * The translated sentence for one email-settings problem. Literal keys on
 * purpose — `npm run i18n:check` reads `t()` calls statically.
 */
export function emailProblemMessage(problem: EmailProblem, t: TFunction): string {
  switch (problem) {
    case "connectionRequired":
      return t("emailChannel.problem.connectionRequired", "Name the connection that holds the mailbox credential.");
    case "connectionReference":
      return t("emailChannel.problem.connectionReference", "Enter the connection's name only, not a ${…} reference.");
    case "hostRequired":
      return t("emailChannel.problem.hostRequired", "Enter the IMAP server's host name.");
    case "hostIpLiteral":
      return t("emailChannel.problem.hostIpLiteral", "Use a DNS name, not an IP address: the TLS certificate is checked against it.");
    case "hostInvalid":
      return t("emailChannel.problem.hostInvalid", "This is not a valid host name.");
    case "addressRequired":
      return t("emailChannel.problem.addressRequired", "Enter the mailbox address.");
    case "addressInvalid":
      return t("emailChannel.problem.addressInvalid", "This is not a valid email address.");
    case "port":
      return t("emailChannel.problem.port", "The port must be 993 (TLS) or 143 (STARTTLS).");
    case "moveFolderRequired":
      return t("emailChannel.problem.moveFolderRequired", "Name the folder processed mail is moved to.");
    case "pollSeconds":
      return t("emailChannel.problem.pollSeconds", "Poll every 60 to 86400 seconds (whole seconds).");
    case "senderAllowlist":
      return t("emailChannel.problem.senderAllowlist", "Each allowed sender must be user@domain, *@domain or *@*.domain.");
    case "senderBlocklist":
      return t("emailChannel.problem.senderBlocklist", "Each blocked sender must be user@domain, *@domain or *@*.domain.");
    case "mimeTypesRequired":
      return t("emailChannel.problem.mimeTypesRequired", "Storing attachments needs at least one allowed MIME type.");
    case "mimeTypesInvalid":
      return t("emailChannel.problem.mimeTypesInvalid", "Each MIME type must be type/subtype or type/*.");
    case "maxMessageBytes":
      return t("emailChannel.problem.maxMessageBytes", "The size limit must be a whole number from 1024 to 52428800 bytes.");
    case "inputTemplateTooLong":
      return t("emailChannel.problem.inputTemplateTooLong", {
        max: EMAIL_MAX_TEMPLATE_CHARS,
        defaultValue: "The input template may be at most {{max}} characters.",
      });
    case "maxTurnsPerSenderPerDay":
      return t("emailChannel.problem.maxTurnsPerSenderPerDay", "The daily turn limit must be a whole number from 0 to 100000.");
    case "maxTurnsPerDay":
      return t("emailChannel.problem.maxTurnsPerDay", "The daily limit must be a whole number from 0 to 1000000.");
    case "acceptedRecipientsInvalid":
      return t("emailChannel.problem.acceptedRecipientsInvalid", "At most 50 entries, each a plain email address.");
    case "trustedBounceDomainsInvalid":
      return t("emailChannel.problem.trustedBounceDomainsInvalid", "At most 20 entries, each a domain name such as relay.example.com.");
    case "signedRecipientNeedsAuthentication":
      return t("emailChannel.problem.signedRecipientNeedsAuthentication", "Only mail written to this mailbox needs sender authentication: switch that on first.");
    case "dailyCostBudgetUsd":
      return t("emailChannel.problem.dailyCostBudgetUsd", "The daily budget must be a number above 0, or empty for no budget.");
    case "ownerNotifyTooMany":
      return t("emailChannel.problem.ownerNotifyTooMany", {
        max: EMAIL_MAX_OWNER_ADDRESSES,
        defaultValue: "Name at most {{max}} owner addresses.",
      });
    case "ownerNotifyInvalid":
      return t("emailChannel.problem.ownerNotifyInvalid", "Each owner address must be a valid email address.");
    case "smtpHostRequired":
      return t("emailChannel.problem.smtpHostRequired", "Enter the SMTP server's host name: replies are sent through it.");
    case "smtpHostIpLiteral":
      return t("emailChannel.problem.smtpHostIpLiteral", "Use a DNS name for the SMTP server, not an IP address: the TLS certificate is checked against it.");
    case "smtpHostInvalid":
      return t("emailChannel.problem.smtpHostInvalid", "This is not a valid SMTP host name.");
    case "smtpPort":
      return t("emailChannel.problem.smtpPort", "The SMTP port must be 587 (STARTTLS) or 465 (TLS).");
    case "fromNameInvalid":
      return t("emailChannel.problem.fromNameInvalid", {
        max: EMAIL_MAX_FROM_NAME_CHARS,
        defaultValue: "The sender name may be at most {{max}} characters, without line breaks.",
      });
    case "replyTemplateTooLong":
      return t("emailChannel.problem.replyTemplateTooLong", {
        max: EMAIL_MAX_REPLY_TEMPLATE_CHARS,
        defaultValue: "The reply template may be at most {{max}} characters.",
      });
    case "aiDisclosureTooLong":
      return t("emailChannel.problem.aiDisclosureTooLong", {
        max: EMAIL_MAX_AI_DISCLOSURE_CHARS,
        defaultValue: "The AI disclosure may be at most {{max}} characters.",
      });
    case "maxRepliesPerThreadPerHour":
      return t("emailChannel.problem.maxRepliesPerThreadPerHour", "The reply limit must be a whole number from 1 to 1000.");
    case "graphMoveRequired":
      return t("emailChannel.problem.graphMoveRequired", "Microsoft Graph moves processed mail to a folder: choose one.");
    case "mailboxInvalid":
      return t("emailChannel.problem.mailboxInvalid", "Enter the mailbox's address or its Entra object id.");
    case "canaryInvalid":
      return t("emailChannel.problem.canaryInvalid", "Enter the canary mailbox's address or its Entra object id.");
    case "canarySameMailbox":
      return t("emailChannel.problem.canarySameMailbox", "The canary must be another mailbox: one the app must not be able to read.");
    case "replyAudienceNeedsAddressed":
      return t(
        "emailChannel.problem.replyAudienceNeedsAddressed",
        "Replying to the thread needs Act on: only mail that addresses {{productName}} — it must not answer a whole thread it was only copied on.",
      );
    case "replyAllowedRecipientsRequired":
      return t("emailChannel.problem.replyAllowedRecipientsRequired", "Name who may be copied on a reply, e.g. *@example.com: only those recipients are.");
    case "replyAllowedRecipientsInvalid":
      return t("emailChannel.problem.replyAllowedRecipientsInvalid", {
        max: EMAIL_MAX_REPLY_RECIPIENT_PATTERNS,
        defaultValue: "At most {{max}} entries, each user@domain, *@domain or *@*.domain (not *@*).",
      });
    case "listAddressesInvalid":
      return t("emailChannel.problem.listAddressesInvalid", {
        max: EMAIL_MAX_REPLY_RECIPIENT_PATTERNS,
        defaultValue: "At most {{max}} entries, each user@domain, *@domain or *@*.domain.",
      });
    case "maxReplyRecipients":
      return t("emailChannel.problem.maxReplyRecipients", "The copy limit must be a whole number from 1 to 50.");
    case "replyAudienceIdentityMode":
      return t(
        "emailChannel.problem.replyAudienceIdentityMode",
        "With replies to the thread, every conversation runs as the thread's own identity: set Identity back to one per sender.",
      );
    case "aliasesTooMany":
      return t("emailChannel.problem.aliasesTooMany", {
        max: EMAIL_MAX_ALIASES,
        defaultValue: "Name at most {{max}} aliases.",
      });
    case "aliasesInvalid":
      return t("emailChannel.problem.aliasesInvalid", "Each alias must be a valid email address.");
    case "aliasIsAddress":
      return t("emailChannel.problem.aliasIsAddress", "The mailbox address itself is not an alias; list only additional addresses.");
    case "mentionInvalid":
      return t("emailChannel.problem.mentionInvalid", "A mention is 1–40 letters, digits, _ or -, starting with a letter or digit, written without the @.");
    case "mentionsTooMany":
      return t("emailChannel.problem.mentionsTooMany", {
        max: EMAIL_MAX_MENTIONS_PER_TARGET,
        defaultValue: "A target can have at most {{max}} mentions.",
      });
    case "mentionDuplicate":
      return t("emailChannel.problem.mentionDuplicate", "Each mention can address one target only.");
    case "targetAddressInvalid":
      return t("emailChannel.problem.targetAddressInvalid", "Each target address must be a valid email address.");
    case "targetAddressNotReceived":
      return t(
        "emailChannel.problem.targetAddressNotReceived",
        "A target address must be one of the aliases or a plus-address of the mailbox address, so the mailbox receives it.",
      );
    case "targetAddressDuplicate":
      return t("emailChannel.problem.targetAddressDuplicate", "Each target address can address one target only.");
    case "targetAllowedSendersInvalid":
      return t("emailChannel.problem.targetAllowedSendersInvalid", "Each allowed sender of a target must be user@domain, *@domain or *@*.domain.");
    case "consultableUnknown":
      return t("emailChannel.problem.consultableUnknown", "Each target a target can consult must be the name of another target of this integration.");
    case "consultableSelf":
      return t("emailChannel.problem.consultableSelf", "A target cannot consult its own agent.");
    case "consultableNotAgent":
      return t("emailChannel.problem.consultableNotAgent", "Only agent targets can consult or be consulted; a group discussion consults its own members.");
    case "consultableTooMany":
      return t("emailChannel.problem.consultableTooMany", {
        max: EMAIL_MAX_CONSULTABLE_PER_TARGET,
        defaultValue: "A target can consult at most {{max}} other targets.",
      });
    case "consultableDuplicate":
      return t("emailChannel.problem.consultableDuplicate", "Each target a target can consult can be listed once only.");
    case "consultableObserver":
      return t("emailChannel.problem.consultableObserver", "An observer cannot be consulted; only an addressable target can.");
  }
}

/** A hint, not a problem: given for every save without a workspace ID by somebody who is no administrator. */
const SLACK_WORKSPACE_FROM_TOKEN = "slack-workspace-from-token";

/** Whether a refused save asks for the workspace ID of a Slack integration. */
export function isSlackWorkspaceNeeded(err: unknown): boolean {
  return isApiError(err) && (err as { code?: string }).code === "SLACK_TEAM_ID_NEEDED";
}

/** What to say about a refused channel save: a translated sentence where the code has one, else the server's. */
export function channelErrorMessage(err: unknown, t: TFunction): string {
  if (isSlackWorkspaceNeeded(err)) {
    return t(
      "channels.workspaceIdNeeded",
      "Please enter the workspace ID. It is needed because there are other Slack integrations that you may not edit, and this one must not serve the same workspace. Nothing was saved yet.",
    );
  }
  if (isApiError(err) && (err as { code?: string }).code === "SLACK_IDENTITY_NOT_YOURS") {
    return t(
      "channels.slackIdentityNotYours",
      "The Slack workspace, the bot token or the signing secret already belongs to another Slack integration or agent that you may not edit. Ask its owner to share it with you for editing, or ask an administrator to save this one.",
    );
  }
  return getErrorMessage(err);
}

/** The translated text of one `X-Eddi-Warnings` code; an unknown code is shown as it is. */
export function channelWarningMessage(code: string, t: TFunction): string {
  switch (code) {
    case "slack-workspace-unconfirmed":
      return t(
        "channels.warning.slackWorkspaceUnconfirmed",
        "Saved, but this Slack integration cannot receive messages yet: Slack did not confirm a workspace for its bot token. Enter the workspace ID (it starts with T) or correct the token, and save again.",
      );
    case SLACK_WORKSPACE_FROM_TOKEN:
      return t(
        "channels.warning.slackWorkspaceFromToken",
        "Saved. The workspace is taken from the bot token: messages arrive once Slack confirms it. You can also enter the workspace ID (it starts with T); the bot token has to be valid either way.",
      );
    case "email.open-trigger":
      return t(
        "emailChannel.warning.openTrigger",
        "Saved, but anyone on the internet can make this agent run: there is no sender allowlist and unauthenticated mail is processed.",
      );
    case "email.tools-without-approvals":
      return t(
        "emailChannel.warning.toolsWithoutApprovals",
        "Saved, but an agent this integration targets has tools and no tool approvals. Mail content is untrusted input: add hitlConfig.toolApprovals for tools that change things.",
      );
    case "email.ai-disclosure-disabled":
      return t(
        "emailChannel.warning.aiDisclosureDisabled",
        "Saved, but replies no longer say that an AI wrote them. Transparency rules such as the EU AI Act expect people to know they are talking to an AI.",
      );
    case "email.honor-reply-to":
      return t(
        "emailChannel.warning.honorReplyTo",
        "Saved, but replies go to the Reply-To address, which DMARC does not authenticate: whoever can send authenticated mail from an allowed domain decides where the reply goes.",
      );
    case "email.graph-canary-readable":
      return t(
        "emailChannel.warning.graphCanaryReadable",
        "Saved, but the app can read the canary mailbox: its mail permission is not limited to this mailbox. Remove any Entra Mail.* consent and scope the Exchange role to this mailbox; role changes take up to 2 hours to apply.",
      );
    case "email.graph-canary-unchecked":
      return t(
        "emailChannel.warning.graphCanaryUnchecked",
        "Saved, but the canary mailbox could not be checked (it was not found, or Graph failed), so the mailbox scoping was not tested.",
      );
    case "email.graph-no-canary":
      return t(
        "emailChannel.warning.graphNoCanary",
        "Saved. Name a canary mailbox to test that the app can read only this mailbox: without one, nothing checks the scoping.",
      );
    case "email.reply-audience-thread":
      return t(
        "emailChannel.warning.replyAudienceThread",
        "Saved. Replies are copied to the thread's allowed recipients: whatever the agent looks up reaches them too, and this integration keeps no long-term memory per person.",
      );
    case "email.allowlist-emptied":
      return t(
        "emailChannel.warning.allowlistEmptied",
        "Saved, but the allowlist is now empty: every sender can make the agent run, limited only by sender authentication, and only when it is enabled.",
      );
    case "email.open-without-daily-limit":
      return t("emailChannel.warning.openWithoutDailyLimit", "Saved, but any sender can start conversations and nothing limits what that costs in a day. Set turns per day or a daily cost budget, or name the allowed senders.");
    case "email.allowlist-broad":
      return t(
        "emailChannel.warning.allowlistBroad",
        "Saved, but an allowlist entry admits a whole public suffix (such as *@*.co.uk) or this integration's own domain. Prefer exact addresses.",
      );
    case "email.addressed-needs-signed-to":
      return t(
        "emailChannel.warning.addressedNeedsSignedTo",
        "Saved, but \"Only mail that addresses {{productName}}\" reads only the To a sender's mail provider signs. A first mail to the mailbox from a sender whose provider does not sign To is recorded as not addressed and gets no answer.",
      );
    case "email.guarded-path-foreign-host":
      return t(
        "emailChannel.warning.guardedPathForeignHost",
        "Saved, but an agent this integration targets has an HTTP call that writes to a path the email escalation guard protects, on another system's host. A turn started by a mail is refused that call when it runs.",
      );
    case "email.approval-policy-none":
      return t(
        "emailChannel.warning.approvalPolicyNone",
        "Saved, but a target whose agent can act has no approval policy: mail runs its tools under the agent's own tool approvals only. Consider \"Approve every action\".",
      );
    case "email.reply-review-no-internal-domains":
      return t(
        "emailChannel.warning.replyReviewNoInternalDomains",
        "Saved. Reply review is set to external replies, but no internal domain is listed: every reply waits for review.",
      );
    case "email.rule-calls-refused":
      return t(
        "emailChannel.warning.ruleCallsRefused",
        "Saved. A target with an approval policy has rule-driven HTTP or MCP calls: a mail turn refuses them unless Read-only tools names them.",
      );
    case "email.anonymous-tools":
      return t(
        "emailChannel.warning.anonymousTools",
        "Saved. Unauthenticated mail is processed: it runs anonymously with every tool the target's agent has. Unauthenticated mail released from review never does — it is limited to Read-only tools.",
      );
    case "email.read-only-everything":
      return t(
        "emailChannel.warning.readOnlyEverything",
        "Saved, but a Read-only tools pattern of a target with an approval policy matches every tool (such as *): no tool call of a mail turn waits for the email gate's approval. The agent's own tool approvals still apply. Name the read-only tools instead.",
      );
    case "email.reply-window-exceeds-retention":
      return t(
        "emailChannel.warning.replyWindowExceedsRetention",
        "Saved, but answers are accepted for longer than {{productName}} keeps the record of a sent mail. An answer that arrives after the record is deleted is treated as an ordinary mail. Shorten the reply window, or raise eddi.email.ledger-retention.",
      );
    case "email.mailbox-not-linked":
      return t(
        "emailChannel.warning.mailboxNotLinked",
        "Saved, but the mailbox is not linked to its dedicated-mailbox connection yet, so it cannot be read. An administrator links it under Connections → Mailbox grants.",
      );
    case "email.consult-not-enabled":
      return t(
        "emailChannel.warning.consultNotEnabled",
        "Saved, but a target lists targets it can consult while its agent cannot delegate: turn on built-in tools and add converse_with_agent to the agent's built-in tools whitelist.",
      );
    case "email.consult-owner-cannot-use":
      return t(
        "emailChannel.warning.consultOwnerCannotUse",
        "Saved, but the integration's owner may not use the agent of a target it can consult, so that consultation is refused. An admin role or a team share does not count for mail; share the agent with the owner directly.",
      );
    case "email.smime-no-certificate":
      return t(
        "emailChannel.warning.smimeNoCertificate",
        "Saved, but mail goes out unsigned: S/MIME signing is on, and no SMIME_SIGNING connection is named. Add one under S/MIME signing, or switch signing off.",
      );
    case "email.smime-certificate-unusable":
      return t(
        "emailChannel.warning.smimeCertificateUnusable",
        "Saved, but the S/MIME certificate cannot sign this mailbox's mail (wrong address, missing key usage, expired, or an incomplete chain), so mail goes out unsigned.",
      );
    case "email.smime-certificate-expiring":
      return t(
        "emailChannel.warning.smimeCertificateExpiring",
        "Saved. The S/MIME certificate expires within 30 days: renew it and update the SMIME_SIGNING connection.",
      );
    case "email.smime-untrusted-chain":
      return t(
        "emailChannel.warning.smimeUntrustedChain",
        "Saved, but the S/MIME certificate does not lead to a publicly trusted root, so recipients' mail clients will show the signature as untrusted.",
      );
    default:
      return code;
  }
}

/** One toast per save-time warning code: a warning, or an info for what is only a hint. */
export function toastChannelWarnings(warnings: readonly string[], t: TFunction): void {
  for (const code of warnings) {
    const id = `channel-warning-${code}`;
    if (code === SLACK_WORKSPACE_FROM_TOKEN) {
      toast.info(channelWarningMessage(code, t), { id, duration: 12_000, closeButton: true });
    } else {
      toast.warning(channelWarningMessage(code, t), { id });
    }
  }
}
